package com.example.fabdispatch.quality;

import com.example.fabdispatch.common.Actor;
import com.example.fabdispatch.common.ApiException;
import com.example.fabdispatch.common.Ids;
import com.example.fabdispatch.data.MasterDataDao;
import com.example.fabdispatch.data.Views;
import com.example.fabdispatch.domain.Lot;
import com.example.fabdispatch.todo.TodoService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;

@Service
public class QualityService {

    private final MasterDataDao dao;
    private final TodoService todoService;
    private final Ids ids;

    public QualityService(MasterDataDao dao, TodoService todoService, Ids ids) {
        this.dao = dao;
        this.todoService = todoService;
        this.ids = ids;
    }

    public record FreezeRequest(String reason) {
    }

    public record PauseRequest(String reason) {
    }

    public record DispositionRequest(String decision, String note) {
    }

    @Transactional
    public Map<String, Object> freeze(String lotNo, FreezeRequest req, Actor actor) {
        if (req == null || req.reason() == null || req.reason().isBlank()) {
            throw ApiException.badRequest("REASON_REQUIRED", "冻结必须填写 reason");
        }
        Lot lot = lockLot(lotNo);
        if ("IN_RUN".equals(lot.dispatchStatus()) || "PAUSED_HELD".equals(lot.dispatchStatus())) {
            throw ApiException.conflict("USE_IN_RUN_PAUSE",
                    "批次已在炉内，冻结请改用 /api/quality/lots/" + lotNo + "/pause（炉内暂停）");
        }
        String holdNo = ids.next("QH");
        dao.jdbc().update("INSERT INTO quality_hold(hold_no, lot_id, hold_type, reason, created_by) " +
                        "VALUES (?, ?, 'PRE_START_FREEZE', ?, ?)",
                holdNo, lot.id(), req.reason(), actor.displayName());
        dao.jdbc().update("UPDATE lot SET quality_state='FROZEN', open_hold_count=open_hold_count+1, " +
                "qual_version=qual_version+1, updated_at=now() WHERE id=?", lot.id());
        String todoNo = todoService.record("QUALITY_FROZEN", "WARN",
                "批次质量冻结，等待质量处置",
                "批次 " + lotNo + " 被 " + actor.displayName() + " 冻结：" + req.reason()
                        + "。已确认未开工的旧炉次将在开工时被拒绝。",
                "HOLD", holdNo);
        return Map.of("holdNo", holdNo, "todoNo", todoNo, "lot", Views.lot(dao.requireLot(lotNo), dao));
    }

    @Transactional
    public Map<String, Object> pauseInRun(String lotNo, PauseRequest req, Actor actor) {
        if (req == null || req.reason() == null || req.reason().isBlank()) {
            throw ApiException.badRequest("REASON_REQUIRED", "炉内暂停必须填写 reason");
        }
        Lot lot = lockLot(lotNo);
        if (!"IN_RUN".equals(lot.dispatchStatus())) {
            throw ApiException.conflict("LOT_NOT_IN_RUN",
                    "只有 IN_RUN（运行中）批次可以炉内暂停，当前状态: " + lot.dispatchStatus()
                            + "；开工前质量问题请用 freeze");
        }
        var bindings = dao.jdbc().queryForList(
                "SELECT frl.id AS frl_id, frl.run_id, fr.run_no FROM furnace_run_lot frl " +
                        "JOIN furnace_run fr ON fr.id=frl.run_id " +
                        "WHERE frl.lot_id=? AND frl.binding_active=TRUE AND fr.status='RUNNING'",
                lot.id());
        if (bindings.isEmpty()) {
            throw ApiException.conflict("ACTIVE_BINDING_NOT_FOUND", "未找到该批次运行中的炉次绑定");
        }
        var b = bindings.get(0);
        String holdNo = ids.next("QH");
        dao.jdbc().update("INSERT INTO quality_hold(hold_no, lot_id, run_id, run_lot_id, hold_type, " +
                        "reason, created_by) VALUES (?, ?, ?, ?, 'IN_RUN_PAUSE', ?, ?)",
                holdNo, lot.id(), b.get("run_id"), b.get("frl_id"), req.reason(), actor.displayName());
        dao.jdbc().update("UPDATE lot SET dispatch_status='PAUSED_HELD', " +
                "open_hold_count=open_hold_count+1, qual_version=qual_version+1, updated_at=now() WHERE id=?",
                lot.id());
        dao.jdbc().update("UPDATE furnace_run_lot SET status='PAUSED_HELD' WHERE id=?", b.get("frl_id"));

        String todoNo = todoService.record("LOT_PAUSED_IN_FURNACE", "ERROR",
                "批次运行中被质量暂停，保留炉内等待处置",
                "批次 " + lotNo + " 在炉次 " + b.get("run_no") + " 内暂停：" + req.reason()
                        + "。批次仍占用炉管，不会出现在可派工列表；处置前完工回执将被拒绝。",
                "HOLD", holdNo);
        return Map.of("holdNo", holdNo, "todoNo", todoNo, "runNo", b.get("run_no"),
                "lot", Views.lot(dao.requireLot(lotNo), dao));
    }

    @Transactional
    public Map<String, Object> disposition(String holdNo, DispositionRequest req, Actor actor) {
        if (req == null || req.decision() == null) {
            throw ApiException.badRequest("DECISION_REQUIRED",
                    "必须提供 decision: RELEASE / CONCESSION / REWORK / SCRAP");
        }
        String decision = req.decision().trim().toUpperCase();
        if (!List.of("RELEASE", "CONCESSION", "REWORK", "SCRAP").contains(decision)) {
            throw ApiException.badRequest("BAD_DECISION",
                    "decision 仅支持 RELEASE / CONCESSION / REWORK / SCRAP");
        }
        var rows = dao.jdbc().queryForList("SELECT * FROM quality_hold WHERE hold_no=? FOR UPDATE", holdNo);
        if (rows.isEmpty()) {
            throw ApiException.notFound("HOLD_NOT_FOUND", "质量单不存在: " + holdNo);
        }
        var hold = rows.get(0);
        if (!"OPEN".equals(hold.get("status"))) {
            throw ApiException.conflict("HOLD_ALREADY_RESOLVED", "质量单已处置，不能重复处置");
        }
        long lotId = ((Number) hold.get("lot_id")).longValue();
        Lot lot = dao.jdbc().queryForObject("SELECT * FROM lot WHERE id=? FOR UPDATE", Lot.MAPPER, lotId);
        String holdType = (String) hold.get("hold_type");

        if ("PRE_START_FREEZE".equals(holdType) && "REWORK".equals(decision)) {
            throw ApiException.badRequest("DECISION_UNSUPPORTED",
                    "开工前冻结单不支持 REWORK；请使用 RELEASE/CONCESSION 或 SCRAP");
        }

        dao.jdbc().update("UPDATE quality_hold SET status='RESOLVED', disposition=?, resolved_by=?, " +
                        "resolved_at=now(), resolution_note=? WHERE hold_no=?",
                decision, actor.displayName(), req.note(), holdNo);
        dao.jdbc().update("UPDATE lot SET open_hold_count=greatest(open_hold_count-1,0), " +
                "qual_version=qual_version+1, updated_at=now() WHERE id=?", lotId);

        Long remaining = dao.jdbc().queryForObject(
                "SELECT count(*) FROM quality_hold WHERE lot_id=? AND status='OPEN'", Long.class, lotId);

        if ("PRE_START_FREEZE".equals(holdType)) {
            if ("SCRAP".equals(decision)) {
                dao.jdbc().update("UPDATE lot SET dispatch_status='SCRAPPED', quality_state='OK' WHERE id=?", lotId);
            } else {
                // RELEASE / CONCESSION
                if (remaining == null || remaining == 0) {
                    dao.jdbc().update("UPDATE lot SET quality_state='OK' WHERE id=?", lotId);
                }
            }
        } else {
            // IN_RUN_PAUSE
            Long runLotId = hold.get("run_lot_id") == null
                    ? null : ((Number) hold.get("run_lot_id")).longValue();
            if ("RELEASE".equals(decision) || "CONCESSION".equals(decision)) {
                if (remaining == null || remaining == 0) {
                    dao.jdbc().update("UPDATE lot SET dispatch_status='IN_RUN' WHERE id=? " +
                            "AND dispatch_status='PAUSED_HELD'", lotId);
                    if (runLotId != null) {
                        dao.jdbc().update("UPDATE furnace_run_lot SET status='PROCESSING' WHERE id=?", runLotId);
                    }
                }
            } else if ("REWORK".equals(decision)) {
                // 保持 PAUSED_HELD/在炉，完工回执时为同一工序新建返工履历
                if (runLotId != null) {
                    dao.jdbc().update("UPDATE furnace_run_lot SET disposition='REWORK' WHERE id=?", runLotId);
                }
            } else if ("SCRAP".equals(decision)) {
                if (runLotId != null) {
                    dao.jdbc().update("UPDATE furnace_run_lot SET disposition='SCRAP' WHERE id=?", runLotId);
                }
            }
        }

        todoService.resolveOpenByRef("HOLD", holdNo, actor.displayName(),
                "处置结论 " + decision + (req.note() == null ? "" : "：" + req.note()));

        return Map.of("holdNo", holdNo, "decision", decision,
                "lot", Views.lot(dao.requireLot(lot.lotNo()), dao));
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> holds(String status) {
        String cols = "hold_no AS \"holdNo\", lot_id AS \"lotId\", hold_type AS \"holdType\", " +
                "reason, status, disposition, created_by AS \"createdBy\", created_at AS \"createdAt\", " +
                "resolved_by AS \"resolvedBy\", resolved_at AS \"resolvedAt\", " +
                "resolution_note AS \"resolutionNote\"";
        if (status == null || status.isBlank() || "ALL".equalsIgnoreCase(status)) {
            return dao.jdbc().queryForList(
                    "SELECT " + cols + " FROM quality_hold ORDER BY id DESC LIMIT 200");
        }
        return dao.jdbc().queryForList(
                "SELECT " + cols + " FROM quality_hold WHERE status=? ORDER BY id DESC LIMIT 200",
                status.toUpperCase());
    }

    private Lot lockLot(String lotNo) {
        List<Lot> lots = dao.lockLotsByNosOrdered(List.of(lotNo));
        if (lots.isEmpty()) {
            throw ApiException.notFound("LOT_NOT_FOUND", "批次不存在: " + lotNo);
        }
        return lots.get(0);
    }
}

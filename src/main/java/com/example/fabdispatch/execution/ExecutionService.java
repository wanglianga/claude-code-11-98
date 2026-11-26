package com.example.fabdispatch.execution;

import com.example.fabdispatch.common.Times;
import com.example.fabdispatch.common.Actor;
import com.example.fabdispatch.common.ApiException;
import com.example.fabdispatch.data.MasterDataDao;
import com.example.fabdispatch.data.RunQueries;
import com.example.fabdispatch.domain.Furnace;
import com.example.fabdispatch.domain.Lot;
import com.example.fabdispatch.domain.RouteStep;
import com.example.fabdispatch.scheduling.SchedulingService;
import com.example.fabdispatch.todo.TodoService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Service
public class ExecutionService {

    private final MasterDataDao dao;
    private final RunQueries runQueries;
    private final TodoService todoService;
    private final com.example.fabdispatch.common.Ids ids;

    public ExecutionService(MasterDataDao dao, RunQueries runQueries, TodoService todoService,
                            com.example.fabdispatch.common.Ids ids) {
        this.dao = dao;
        this.runQueries = runQueries;
        this.todoService = todoService;
        this.ids = ids;
    }

    public record ClaimRequest(String equipmentNo, String operatorName) {
    }

    public record StartRequest(String receiptNo, OffsetDateTime actualStartAt) {
    }

    public record LotResult(String lotNo, String disposition, String note) {
    }

    public record CompleteRequest(String receiptNo, OffsetDateTime actualEndAt,
                                  List<LotResult> lotResults) {
    }

    // ================================================================== 领取

    @Transactional
    public Map<String, Object> claim(String runNo, ClaimRequest req, Actor actor) {
        Map<String, Object> run = lockRun(runNo);
        String status = (String) run.get("status");
        long furnaceId = ((Number) run.get("furnace_id")).longValue();

        // 锁炉管，串行化同一炉管的领取动作
        Furnace furnace = lockFurnace(furnaceId);

        if ("CLAIMED".equals(status) || "RUNNING".equals(status)) {
            throw ApiException.conflict("RUN_ALREADY_CLAIMED",
                    "炉次 " + runNo + " 当前状态 " + status + "，已被领取/开工，不能重复领取");
        }
        if (!"CONFIRMED".equals(status)) {
            throw ApiException.conflict("RUN_NOT_CLAIMABLE",
                    "炉次 " + runNo + " 状态为 " + status + "，只有 CONFIRMED 炉次可领取");
        }

        // 缺完工回执不得腾出设备：该炉管存在其它 CLAIMED/RUNNING 炉次时拒绝领取下一炉
        Long occupied = dao.jdbc().queryForObject(
                "SELECT count(*) FROM furnace_run WHERE furnace_id=? AND id<>? " +
                        "AND status IN ('CLAIMED','RUNNING')",
                Long.class, furnaceId, ((Number) run.get("id")).longValue());
        if (occupied != null && occupied > 0) {
            String current = dao.jdbc().queryForObject(
                    "SELECT run_no FROM furnace_run WHERE furnace_id=? AND status IN ('CLAIMED','RUNNING') LIMIT 1",
                    String.class, furnaceId);
            todoService.record("EQUIPMENT_NOT_RELEASED", "ERROR",
                    "上一炉未回执完工，设备仍被占用",
                    "炉管 " + furnace.furnaceNo() + " 仍有炉次 " + current
                            + " 处于 CLAIMED/RUNNING（缺少完工回执），不能领取 " + runNo,
                    "FURNACE", furnace.furnaceNo());
            throw ApiException.conflict("FURNACE_STILL_OCCUPIED",
                    "炉管 " + furnace.furnaceNo() + " 仍被炉次 " + current
                            + " 占用（未收到完工回执），不能领取新炉次");
        }

        Map<String, Object> equipment;
        if (req != null && req.equipmentNo() != null && !req.equipmentNo().isBlank()) {
            equipment = dao.requireEquipment(req.equipmentNo());
            if (((Number) equipment.get("furnace_id")).longValue() != furnaceId) {
                throw ApiException.badRequest("EQUIPMENT_FURNACE_MISMATCH",
                        "设备 " + req.equipmentNo() + " 不绑定炉管 " + furnace.furnaceNo());
            }
        } else {
            equipment = dao.defaultEquipmentForFurnace(furnaceId);
        }
        String opName = req != null && req.operatorName() != null && !req.operatorName().isBlank()
                ? req.operatorName() : actor.displayName();

        dao.jdbc().update("UPDATE furnace_run SET status='CLAIMED', equipment_id=?, equipment_no=?, " +
                        "claimed_by=?, claimed_at=now() WHERE id=?",
                equipment.get("id"), equipment.get("equipment_no"), opName, run.get("id"));
        Map<String, Object> result = new HashMap<>();
        result.put("duplicate", false);
        result.put("message", "炉次已领取，可以开工");
        result.put("run", runQueries.detail(runNo));
        return result;
    }

    // ================================================================== 开工（回执，幂等）

    @Transactional(noRollbackFor = ApiException.class)
    public Map<String, Object> start(String runNo, StartRequest req, Actor actor) {
        if (req == null || req.receiptNo() == null || req.receiptNo().isBlank()) {
            throw ApiException.badRequest("RECEIPT_NO_REQUIRED", "开工回执必须带 receiptNo（用于重传幂等）");
        }
        String receiptNo = req.receiptNo().trim();

        // 幂等重传：同一 receiptNo 已成功处理过 → 原样返回，不产生第二次效果
        List<Map<String, Object>> receiptRows = dao.jdbc().queryForList(
                "SELECT run_no FROM furnace_run WHERE start_receipt_no=?", receiptNo);
        if (!receiptRows.isEmpty()) {
            String owner = (String) receiptRows.get(0).get("run_no");
            if (!owner.equals(runNo)) {
                throw ApiException.conflict("RECEIPT_NO_CONFLICT",
                        "开工回执号 " + receiptNo + " 已用于另一炉次 " + owner);
            }
            Map<String, Object> result = new HashMap<>();
            result.put("duplicate", true);
            result.put("message", "重复的开工回执，已返回首次处理结果，未重复推进");
            result.put("run", runQueries.detail(runNo));
            return result;
        }

        Map<String, Object> run = lockRun(runNo);
        String status = (String) run.get("status");
        long furnaceId = ((Number) run.get("furnace_id")).longValue();
        Furnace furnace = lockFurnace(furnaceId);

        if ("RUNNING".equals(status) || "COMPLETED".equals(status)) {
            throw ApiException.conflict("RUN_ALREADY_STARTED",
                    "炉次 " + runNo + " 已开工/完工，但回执号不同；重复回执请使用原 receiptNo");
        }
        if (!"CLAIMED".equals(status)) {
            throw ApiException.conflict("RUN_NOT_STARTABLE",
                    "炉次 " + runNo + " 状态为 " + status
                            + "，需先由设备领取（CLAIMED）且资格有效才能开工");
        }

        List<Lot> lots = lockRunLots(((Number) run.get("id")).longValue());

        // 1) 当前资格的显式校验（给出精确原因）
        for (Lot l : lots) {
            if (l.openHoldCount() > 0 || "FROZEN".equals(l.qualityState())) {
                invalidate(run, "QUALITY_CHANGED",
                        "开工前复核发现批次 " + l.lotNo() + " 存在质量冻结/暂停，旧确认指令作废");
                String todoNo = todoService.record("STALE_INSTRUCTION", "ERROR",
                        "确认后质量状态变化，开工指令被拒绝",
                        "炉次 " + runNo + " 批次 " + l.lotNo() + " 存在未解除质量单",
                        "RUN", runNo);
                throw ApiException.conflict("QUALITY_CHANGED",
                        "批次 " + l.lotNo() + " 质量资格已变化，旧开工指令被拒绝，炉次已作废，请重新试排确认（待办 "
                                + todoNo + "）");
            }
        }
        OffsetDateTime actualStart = req.actualStartAt() != null ? req.actualStartAt() : OffsetDateTime.now();
        RecipeDur dur = recipeDuration((String) run.get("recipe_code"));
        OffsetDateTime actualEnd = actualStart.plusMinutes(dur.minutes());

        var mts = dao.jdbc().queryForList(
                "SELECT maint_no FROM maintenance_window WHERE furnace_id=? " +
                        "AND status IN ('SCHEDULED','IN_PROGRESS') AND start_at < ? AND end_at > ? LIMIT 1",
                furnaceId, java.sql.Timestamp.from(actualEnd.toInstant()),
                java.sql.Timestamp.from(actualStart.toInstant()));
        if (!mts.isEmpty()) {
            invalidate(run, "MAINTENANCE_CHANGED",
                    "开工时刻落入维护窗 " + mts.get(0).get("maint_no") + "，旧确认指令作废");
            String todoNo = todoService.record("STALE_INSTRUCTION", "ERROR",
                    "确认后维护生效，开工指令被拒绝",
                    "炉次 " + runNo + " 实际开工 " + actualStart + " 落入维护窗 "
                            + mts.get(0).get("maint_no"), "RUN", runNo);
            throw ApiException.conflict("MAINTENANCE_CHANGED",
                    "炉管维护在试排/确认后生效，当前开工时刻冲突，旧指令已拒绝（待办 " + todoNo + "）");
        }

        // 2) 资格指纹：确认到开工之间任一资格变化（即使现已恢复）都拒绝旧指令
        String expectedToken = SchedulingService.qualToken(furnace, lots);
        if (!expectedToken.equals(run.get("qual_token"))) {
            invalidate(run, "QUALIFICATION_VERSION_CHANGED",
                    "确认后炉管/批次资格版本发生变化（维护、质量或人工状态变更），旧指令必须重新确认");
            String todoNo = todoService.record("STALE_INSTRUCTION", "ERROR",
                    "确认到开工之间资格变化，旧指令被拒绝",
                    "炉次 " + runNo + " 的资格指纹不符：确认时 " + run.get("qual_token")
                            + "，当前 " + expectedToken + "。炉次已 INVALIDATED，批次释放为 READY。",
                    "RUN", runNo);
            throw ApiException.conflict("STALE_INSTRUCTION",
                    "炉次 " + runNo + " 确认后资格已发生变化，旧开工指令拒绝执行，请重新试排确认（待办 "
                            + todoNo + "）");
        }

        // 3) 正式开工
        dao.jdbc().update("UPDATE furnace_run SET status='RUNNING', actual_start=?, started_by=?, " +
                        "started_at=now(), start_receipt_no=? WHERE id=?",
                java.sql.Timestamp.from(actualStart.toInstant()), actor.displayName(),
                receiptNo, run.get("id"));
        dao.jdbc().update("UPDATE furnace_run_lot SET status='PROCESSING' WHERE run_id=?", run.get("id"));
        for (Lot l : lots) {
            dao.jdbc().update("UPDATE lot SET dispatch_status='IN_RUN', updated_at=now() WHERE id=?", l.id());
            dao.jdbc().update(
                    "UPDATE lot_history SET status='IN_PROCESS', actual_start_at=?, " +
                            "planned_start_at=?, furnace_run_no=?, start_receipt_no=? " +
                            "WHERE id=(SELECT max(id) FROM lot_history WHERE lot_id=? AND status IN ('ENTERED','IN_PROCESS'))",
                    java.sql.Timestamp.from(actualStart.toInstant()),
                    (java.sql.Timestamp) run.get("planned_start"), runNo, receiptNo, l.id());
        }

        Map<String, Object> result = new HashMap<>();
        result.put("duplicate", false);
        result.put("message", "开工成功，批次进入炉内加工");
        result.put("actualStart", actualStart);
        result.put("run", runQueries.detail(runNo));
        return result;
    }

    // ================================================================== 完工（回执，幂等，推进路由）

    @Transactional(noRollbackFor = ApiException.class)
    public Map<String, Object> complete(String runNo, CompleteRequest req, Actor actor) {
        if (req == null || req.receiptNo() == null || req.receiptNo().isBlank()) {
            throw ApiException.badRequest("RECEIPT_NO_REQUIRED", "完工回执必须带 receiptNo（用于重传幂等）");
        }
        String receiptNo = req.receiptNo().trim();

        List<Map<String, Object>> receiptRows = dao.jdbc().queryForList(
                "SELECT run_no FROM furnace_run WHERE complete_receipt_no=?", receiptNo);
        if (!receiptRows.isEmpty()) {
            String owner = (String) receiptRows.get(0).get("run_no");
            if (!owner.equals(runNo)) {
                throw ApiException.conflict("RECEIPT_NO_CONFLICT",
                        "完工回执号 " + receiptNo + " 已用于另一炉次 " + owner);
            }
            Map<String, Object> result = new HashMap<>();
            result.put("duplicate", true);
            result.put("message", "重复的完工回执，已返回首次处理结果，未重复推进路由/释放设备");
            result.put("run", runQueries.detail(runNo));
            return result;
        }

        Map<String, Object> run = lockRun(runNo);
        String status = (String) run.get("status");
        if ("COMPLETED".equals(status)) {
            throw ApiException.conflict("RUN_ALREADY_COMPLETED",
                    "炉次 " + runNo + " 已完工，但回执号不同；重复回执请使用原 receiptNo");
        }
        if (!"RUNNING".equals(status)) {
            throw ApiException.conflict("RUN_NOT_COMPLETABLE",
                    "炉次 " + runNo + " 状态为 " + status + "，只有 RUNNING 炉次可回报完工");
        }

        long runId = ((Number) run.get("id")).longValue();
        List<Map<String, Object>> bindings = dao.jdbc().queryForList(
                "SELECT frl.id AS frl_id, frl.lot_id, frl.disposition, l.lot_no " +
                        "FROM furnace_run_lot frl JOIN lot l ON l.id=frl.lot_id " +
                        "WHERE frl.run_id=? AND frl.binding_active=TRUE ORDER BY l.lot_no", runId);

        // 质量暂停未处置完的批次阻塞整炉完工
        List<String> blocked = new ArrayList<>();
        for (Map<String, Object> b : bindings) {
            Long openHolds = dao.jdbc().queryForObject(
                    "SELECT count(*) FROM quality_hold WHERE lot_id=? AND status='OPEN'",
                    Long.class, b.get("lot_id"));
            if (openHolds != null && openHolds > 0) {
                blocked.add((String) b.get("lot_no"));
            }
        }
        if (!blocked.isEmpty()) {
            String todoNo = todoService.record("COMPLETION_BLOCKED_QUALITY", "ERROR",
                    "完工回执被拒：炉内批次尚有质量处置未完成",
                    "炉次 " + runNo + " 的批次 " + blocked + " 存在 OPEN 质量单，"
                            + "暂停批次保留炉内，须质量处置后才能完工",
                    "RUN", runNo);
            throw ApiException.conflict("QUALITY_DISPOSITION_PENDING",
                    "批次 " + blocked + " 仍有未完结质量处置，不能完工推进（待办 " + todoNo + "）");
        }

        OffsetDateTime actualEnd = req.actualEndAt() != null ? req.actualEndAt() : OffsetDateTime.now();
        OffsetDateTime actualStart = Times.odt(run.get("actual_start"));
        if (actualStart != null && actualEnd.isBefore(actualStart)) {
            throw ApiException.badRequest("BAD_ACTUAL_END", "实际完工时刻不能早于实际开工时刻");
        }

        Map<String, String> requestDispositions = new HashMap<>();
        Map<String, String> requestNotes = new HashMap<>();
        if (req.lotResults() != null) {
            for (LotResult lr : req.lotResults()) {
                if (lr != null && lr.lotNo() != null) {
                    requestDispositions.put(lr.lotNo(), lr.disposition());
                    requestNotes.put(lr.lotNo(), lr.note());
                }
            }
        }

        List<Map<String, Object>> advanced = new ArrayList<>();
        for (Map<String, Object> b : bindings) {
            long lotId = ((Number) b.get("lot_id")).longValue();
            String lotNo = (String) b.get("lot_no");
            Lot lot = dao.requireLot(lotNo);

            String disposition = requestDispositions.getOrDefault(lotNo, (String) b.get("disposition"));
            closeCurrentHistory(lotId, runNo, receiptNo, actualEnd, requestNotes.get(lotNo));

            if ("SCRAP".equals(disposition)) {
                dao.jdbc().update("UPDATE lot SET dispatch_status='SCRAPPED', completed_at=?, updated_at=now() WHERE id=?",
                        java.sql.Timestamp.from(actualEnd.toInstant()), lotId);
                dao.jdbc().update("UPDATE furnace_run_lot SET status='COMPLETED', binding_active=FALSE, " +
                        "disposition='SCRAP' WHERE id=?", b.get("frl_id"));
                advanced.add(Map.of("lotNo", lotNo, "outcome", "SCRAPPED"));
            } else if ("REWORK".equals(disposition)) {
                // 同名返工：不推进 seq，而是为同一工序新建一条独立履历（attempt+1, rework=true）
                RouteStep step = dao.requireCurrentStep(lot);
                int nextAttempt = nextAttempt(lotId, lot.currentStepSeq()) + 1;
                String historyNo = ids.next("HIS");
                dao.jdbc().update("INSERT INTO lot_history(history_no, lot_id, attempt_no, step_seq, " +
                                "step_code, step_name, rework, status) VALUES (?,?,?,?,?,?,TRUE,'ENTERED')",
                        historyNo, lotId, nextAttempt, step.seq(), step.stepCode(), step.stepName());
                dao.jdbc().update("UPDATE lot SET dispatch_status='READY', rework_count=rework_count+1, " +
                                "prev_actual_end_at=?, updated_at=now() WHERE id=?",
                        java.sql.Timestamp.from(actualEnd.toInstant()), lotId);
                dao.jdbc().update("UPDATE furnace_run_lot SET status='COMPLETED', binding_active=FALSE, " +
                        "disposition='REWORK' WHERE id=?", b.get("frl_id"));
                advanced.add(Map.of("lotNo", lotNo, "outcome", "REWORK_ENTERED_SAME_STEP",
                        "newHistoryNo", historyNo, "stepName", step.stepName()));
            } else {
                // 正常推进到路线下一工序，并产生新的独立履历标识
                RouteStep next = lot.routeId() == null ? null
                        : dao.nextStep(lot.routeId(), lot.currentStepSeq()).orElse(null);
                if (next == null) {
                    dao.jdbc().update("UPDATE lot SET dispatch_status='COMPLETED', completed_at=?, " +
                                    "updated_at=now() WHERE id=?",
                            java.sql.Timestamp.from(actualEnd.toInstant()), lotId);
                    dao.jdbc().update("UPDATE furnace_run_lot SET status='COMPLETED', binding_active=FALSE " +
                            "WHERE id=?", b.get("frl_id"));
                    advanced.add(Map.of("lotNo", lotNo, "outcome", "ORDER_ROUTE_COMPLETED"));
                } else {
                    String historyNo = ids.next("HIS");
                    dao.jdbc().update("INSERT INTO lot_history(history_no, lot_id, attempt_no, step_seq, " +
                                    "step_code, step_name, rework, status) VALUES (?, ?, 1, ?, ?, ?, FALSE, 'ENTERED')",
                            historyNo, lotId, next.seq(), next.stepCode(), next.stepName());
                    dao.jdbc().update("UPDATE lot SET current_step_seq=?, wait_limit_minutes=?, " +
                                    "prev_actual_end_at=?, dispatch_status='READY', updated_at=now() WHERE id=?",
                            next.seq(), next.waitLimitMinutes(),
                            java.sql.Timestamp.from(actualEnd.toInstant()), lotId);
                    dao.jdbc().update("UPDATE furnace_run_lot SET status='COMPLETED', binding_active=FALSE " +
                            "WHERE id=?", b.get("frl_id"));
                    advanced.add(Map.of("lotNo", lotNo, "outcome", "ADVANCED",
                            "newStepSeq", next.seq(), "newStepName", next.stepName(),
                            "newHistoryNo", historyNo,
                            "newDeadline", actualEnd.plusMinutes(next.waitLimitMinutes()).toString()));
                }
            }
        }

        dao.jdbc().update("UPDATE furnace_run SET status='COMPLETED', actual_end=?, completed_by=?, " +
                        "completed_at=now(), complete_receipt_no=? WHERE id=?",
                java.sql.Timestamp.from(actualEnd.toInstant()), actor.displayName(),
                receiptNo, runId);

        refreshOrderProgress();

        Map<String, Object> result = new HashMap<>();
        result.put("duplicate", false);
        result.put("message", "完工回执已处理：各批次路由已推进，炉管占用已释放");
        result.put("actualEnd", actualEnd);
        result.put("advanced", advanced);
        result.put("run", runQueries.detail(runNo));
        return result;
    }

    // ================================================================== helpers

    private void closeCurrentHistory(long lotId, String runNo, String receiptNo,
                                     OffsetDateTime end, String note) {
        dao.jdbc().update(
                "UPDATE lot_history SET status='COMPLETED', actual_end_at=?, complete_receipt_no=?, " +
                        "result_note=COALESCE(?, result_note) " +
                        "WHERE id=(SELECT max(id) FROM lot_history WHERE lot_id=? AND furnace_run_no=?)",
                java.sql.Timestamp.from(end.toInstant()), receiptNo, note, lotId, runNo);
    }

    private int nextAttempt(long lotId, int seq) {
        Integer n = dao.jdbc().queryForObject(
                "SELECT coalesce(max(attempt_no),0) FROM lot_history WHERE lot_id=? AND step_seq=?",
                Integer.class, lotId, seq);
        return n == null ? 0 : n;
    }

    /** 订单进度兜底刷新：有批次推进即 IN_PROGRESS；全部终态即 COMPLETED。 */
    private void refreshOrderProgress() {
        List<Map<String, Object>> orders = dao.jdbc().queryForList(
                "SELECT DISTINCT o.id, o.order_no FROM production_order o " +
                        "JOIN lot l ON l.order_id=o.id WHERE o.status <> 'COMPLETED'");
        for (Map<String, Object> o : orders) {
            long oid = ((Number) o.get("id")).longValue();
            Long total = dao.jdbc().queryForObject("SELECT count(*) FROM lot WHERE order_id=?",
                    Long.class, oid);
            Long terminal = dao.jdbc().queryForObject(
                    "SELECT count(*) FROM lot WHERE order_id=? AND dispatch_status IN ('COMPLETED','SCRAPPED')",
                    Long.class, oid);
            if (total != null && total > 0 && terminal != null && terminal.equals(total)) {
                dao.jdbc().update("UPDATE production_order SET status='COMPLETED', completed_at=now() WHERE id=?",
                        oid);
            } else {
                dao.jdbc().update("UPDATE production_order SET status='IN_PROGRESS' WHERE id=? AND status='RELEASED'",
                        oid);
            }
        }
    }

    private Map<String, Object> lockRun(String runNo) {
        var rows = dao.jdbc().queryForList("SELECT * FROM furnace_run WHERE run_no=? FOR UPDATE", runNo);
        if (rows.isEmpty()) {
            throw ApiException.notFound("RUN_NOT_FOUND", "炉次不存在: " + runNo);
        }
        return rows.get(0);
    }

    private Furnace lockFurnace(long furnaceId) {
        return dao.jdbc().queryForObject("SELECT * FROM furnace WHERE id=? FOR UPDATE",
                Furnace.MAPPER, furnaceId);
    }

    private List<Lot> lockRunLots(long runId) {
        List<String> nos = dao.jdbc().queryForList(
                "SELECT l.lot_no FROM furnace_run_lot frl JOIN lot l ON l.id=frl.lot_id " +
                        "WHERE frl.run_id=? AND frl.binding_active=TRUE ORDER BY l.id FOR UPDATE",
                String.class, runId);
        return dao.lockLotsByNosOrdered(nos);
    }

    private void invalidate(Map<String, Object> run, String reasonCode, String reason) {
        long runId = ((Number) run.get("id")).longValue();
        dao.jdbc().update("UPDATE furnace_run SET status='INVALIDATED', invalid_reason=? WHERE id=?",
                reasonCode + ": " + reason, runId);
        List<Long> lotIds = dao.jdbc().queryForList(
                "SELECT lot_id FROM furnace_run_lot WHERE run_id=? AND binding_active=TRUE",
                Long.class, runId);
        dao.jdbc().update("UPDATE furnace_run_lot SET binding_active=FALSE, status='RELEASED' " +
                "WHERE run_id=? AND binding_active=TRUE", runId);
        for (Long lotId : lotIds) {
            dao.jdbc().update("UPDATE lot SET dispatch_status='READY', updated_at=now() " +
                    "WHERE id=? AND dispatch_status='CONFIRMED'", lotId);
        }
    }

    private RecipeDur recipeDuration(String recipeCode) {
        Integer d = dao.jdbc().queryForObject("SELECT duration_minutes FROM recipe WHERE recipe_code=?",
                Integer.class, recipeCode);
        if (d == null) {
            throw ApiException.badRequest("RECIPE_NOT_FOUND", "配方不存在: " + recipeCode);
        }
        return new RecipeDur(d);
    }

    private record RecipeDur(int minutes) {
    }
}

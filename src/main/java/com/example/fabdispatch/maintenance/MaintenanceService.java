package com.example.fabdispatch.maintenance;

import com.example.fabdispatch.common.Actor;
import com.example.fabdispatch.common.ApiException;
import com.example.fabdispatch.common.Ids;
import com.example.fabdispatch.data.MasterDataDao;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

@Service
public class MaintenanceService {

    private final MasterDataDao dao;
    private final Ids ids;

    public MaintenanceService(MasterDataDao dao, Ids ids) {
        this.dao = dao;
        this.ids = ids;
    }

    public record MaintenanceRequest(String furnaceNo, OffsetDateTime startAt, OffsetDateTime endAt,
                                    String reason) {
    }

    @Transactional
    public Map<String, Object> create(MaintenanceRequest req, Actor actor) {
        if (req == null || req.furnaceNo() == null || req.startAt() == null || req.endAt() == null) {
            throw ApiException.badRequest("INVALID_MAINTENANCE", "furnaceNo/startAt/endAt 均必填");
        }
        if (!req.endAt().isAfter(req.startAt())) {
            throw ApiException.badRequest("BAD_TIME_RANGE", "endAt 必须晚于 startAt");
        }
        var f = dao.requireFurnace(req.furnaceNo());
        String maintNo = ids.next("MT");
        dao.jdbc().update("INSERT INTO maintenance_window(maint_no, furnace_id, start_at, end_at, reason, " +
                        "status, created_by) VALUES (?,?,?,?,?, 'SCHEDULED', ?)",
                maintNo, f.id(),
                java.sql.Timestamp.from(req.startAt().toInstant()),
                java.sql.Timestamp.from(req.endAt().toInstant()),
                req.reason(), actor.displayName());
        // 炉管侧资格版本 +1：试排后新增维护，会使已确认指令的 qual_token 失效
        dao.jdbc().update("UPDATE furnace SET qual_version=qual_version+1 WHERE id=?", f.id());
        return detail(maintNo);
    }

    @Transactional
    public Map<String, Object> changeStatus(String maintNo, String targetStatus) {
        String status = targetStatus == null ? "" : targetStatus.trim().toUpperCase();
        if (!List.of("SCHEDULED", "IN_PROGRESS", "COMPLETED", "CANCELLED").contains(status)) {
            throw ApiException.badRequest("BAD_STATUS",
                    "status 仅支持 SCHEDULED / IN_PROGRESS / COMPLETED / CANCELLED");
        }
        var rows = dao.jdbc().queryForList("SELECT * FROM maintenance_window WHERE maint_no=?", maintNo);
        if (rows.isEmpty()) {
            throw ApiException.notFound("MAINT_NOT_FOUND", "维护单不存在: " + maintNo);
        }
        long furnaceId = ((Number) rows.get(0).get("furnace_id")).longValue();
        dao.jdbc().update("UPDATE maintenance_window SET status=? WHERE maint_no=?", status, maintNo);
        dao.jdbc().update("UPDATE furnace SET qual_version=qual_version+1 WHERE id=?", furnaceId);
        return detail(maintNo);
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> list(String furnaceNo) {
        if (furnaceNo != null && !furnaceNo.isBlank()) {
            return dao.jdbc().queryForList(
                    "SELECT m.maint_no AS \"maintNo\", f.furnace_no AS \"furnaceNo\", " +
                            "m.start_at AS \"startAt\", m.end_at AS \"endAt\", m.reason, m.status, " +
                            "m.created_by AS \"createdBy\", m.created_at AS \"createdAt\" " +
                            "FROM maintenance_window m JOIN furnace f ON f.id=m.furnace_id " +
                            "WHERE f.furnace_no=? ORDER BY m.start_at", furnaceNo);
        }
        return dao.jdbc().queryForList(
                "SELECT m.maint_no AS \"maintNo\", f.furnace_no AS \"furnaceNo\", " +
                        "m.start_at AS \"startAt\", m.end_at AS \"endAt\", m.reason, m.status, " +
                        "m.created_by AS \"createdBy\", m.created_at AS \"createdAt\" " +
                        "FROM maintenance_window m JOIN furnace f ON f.id=m.furnace_id " +
                        "ORDER BY m.start_at DESC LIMIT 200");
    }

    public Map<String, Object> detail(String maintNo) {
        return dao.jdbc().queryForMap(
                "SELECT m.maint_no AS \"maintNo\", f.furnace_no AS \"furnaceNo\", " +
                        "m.start_at AS \"startAt\", m.end_at AS \"endAt\", m.reason, m.status, " +
                        "m.created_by AS \"createdBy\" " +
                        "FROM maintenance_window m JOIN furnace f ON f.id=m.furnace_id " +
                        "WHERE m.maint_no=?", maintNo);
    }
}

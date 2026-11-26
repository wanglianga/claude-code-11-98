package com.example.fabdispatch.data;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 炉次详情/列表视图，供调度、设备执行、查询接口复用。
 */
@Component
public class RunQueries {

    private final JdbcTemplate jdbc;

    public RunQueries(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Map<String, Object> requireRunRow(String runNo) {
        var rows = jdbc.queryForList("SELECT * FROM furnace_run WHERE run_no=?", runNo);
        if (rows.isEmpty()) {
            throw com.example.fabdispatch.common.ApiException.notFound("RUN_NOT_FOUND", "炉次不存在: " + runNo);
        }
        return rows.get(0);
    }

    public Map<String, Object> detail(String runNo) {
        Map<String, Object> r = requireRunRow(runNo);
        return detailFromRow(r);
    }

    public Map<String, Object> detailFromRow(Map<String, Object> r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("runNo", r.get("run_no"));
        m.put("furnaceNo", furnaceNo(((Number) r.get("furnace_id")).longValue()));
        m.put("recipeCode", r.get("recipe_code"));
        m.put("plannedStart", r.get("planned_start"));
        m.put("plannedEnd", r.get("planned_end"));
        m.put("actualStart", r.get("actual_start"));
        m.put("actualEnd", r.get("actual_end"));
        m.put("status", r.get("status"));
        m.put("strategy", r.get("strategy"));
        m.put("schedulerActorNo", r.get("scheduler_actor_no"));
        m.put("schedulerName", r.get("scheduler_name"));
        m.put("confirmedAt", r.get("confirmed_at"));
        m.put("equipmentNo", r.get("equipment_no"));
        m.put("claimedBy", r.get("claimed_by"));
        m.put("claimedAt", r.get("claimed_at"));
        m.put("startedBy", r.get("started_by"));
        m.put("startedAt", r.get("started_at"));
        m.put("startReceiptNo", r.get("start_receipt_no"));
        m.put("completedBy", r.get("completed_by"));
        m.put("completedAt", r.get("completed_at"));
        m.put("completeReceiptNo", r.get("complete_receipt_no"));
        m.put("replacedByRunNo", r.get("replaced_by_run_no"));
        m.put("invalidReason", r.get("invalid_reason"));
        m.put("note", r.get("note"));
        m.put("lots", runLots(((Number) r.get("id")).longValue()));
        return m;
    }

    public List<Map<String, Object>> runLots(long runId) {
        return jdbc.queryForList(
                "SELECT frl.lot_id, l.lot_no AS \"lotNo\", frl.wafer_count AS \"waferCount\", " +
                        "frl.lot_deadline AS \"deadline\", frl.wait_margin_minutes AS \"waitMarginMinutes\", " +
                        "frl.status, frl.disposition " +
                        "FROM furnace_run_lot frl JOIN lot l ON l.id=frl.lot_id " +
                        "WHERE frl.run_id=? ORDER BY l.lot_no", runId);
    }

    public String furnaceNo(long furnaceId) {
        return jdbc.queryForObject("SELECT furnace_no FROM furnace WHERE id=?", String.class, furnaceId);
    }

    public List<Map<String, Object>> listRuns(String status) {
        List<Map<String, Object>> rows;
        if (status == null || status.isBlank() || "ALL".equalsIgnoreCase(status)) {
            rows = jdbc.queryForList("SELECT * FROM furnace_run ORDER BY id DESC LIMIT 200");
        } else {
            rows = jdbc.queryForList("SELECT * FROM furnace_run WHERE status=? ORDER BY id DESC LIMIT 200",
                    status.toUpperCase());
        }
        return rows.stream().map(this::listItem).toList();
    }

    private Map<String, Object> listItem(Map<String, Object> r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("runNo", r.get("run_no"));
        m.put("furnaceNo", furnaceNo(((Number) r.get("furnace_id")).longValue()));
        m.put("recipeCode", r.get("recipe_code"));
        m.put("plannedStart", r.get("planned_start"));
        m.put("plannedEnd", r.get("planned_end"));
        m.put("actualStart", r.get("actual_start"));
        m.put("actualEnd", r.get("actual_end"));
        m.put("status", r.get("status"));
        m.put("strategy", r.get("strategy"));
        m.put("equipmentNo", r.get("equipment_no"));
        Long runId = ((Number) r.get("id")).longValue();
        m.put("lotCount", jdbc.queryForObject("SELECT count(*) FROM furnace_run_lot WHERE run_id=?",
                Integer.class, runId));
        m.put("totalWafers", jdbc.queryForObject(
                "SELECT coalesce(sum(wafer_count),0) FROM furnace_run_lot WHERE run_id=?",
                Integer.class, runId));
        return m;
    }
}

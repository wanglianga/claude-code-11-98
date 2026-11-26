package com.example.fabdispatch.query;

import com.example.fabdispatch.common.Times;
import com.example.fabdispatch.common.ApiException;
import com.example.fabdispatch.data.MasterDataDao;
import com.example.fabdispatch.data.Views;
import com.example.fabdispatch.domain.Furnace;
import com.example.fabdispatch.domain.Lot;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class QueryService {

    private final MasterDataDao dao;

    public QueryService(MasterDataDao dao) {
        this.dao = dao;
    }

    // ------------------------------------------------------------ 批次 / 履历

    public List<Map<String, Object>> lots(String dispatchStatus, String qualityState) {
        StringBuilder sql = new StringBuilder("SELECT * FROM lot WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (dispatchStatus != null && !dispatchStatus.isBlank() && !"ALL".equalsIgnoreCase(dispatchStatus)) {
            sql.append(" AND dispatch_status=?");
            args.add(dispatchStatus.toUpperCase());
        }
        if (qualityState != null && !qualityState.isBlank() && !"ALL".equalsIgnoreCase(qualityState)) {
            sql.append(" AND quality_state=?");
            args.add(qualityState.toUpperCase());
        }
        sql.append(" ORDER BY id");
        return dao.jdbc().query(sql.toString(), (rs, i) -> Views.lot(Lot.MAPPER.mapRow(rs, i), dao),
                args.toArray());
    }

    public Map<String, Object> lot(String lotNo) {
        return Views.lot(dao.requireLot(lotNo), dao);
    }

    public List<Map<String, Object>> history(String lotNo) {
        Lot lot = dao.requireLot(lotNo);
        List<Map<String, Object>> rows = dao.jdbc().queryForList(
                "SELECT history_no AS \"historyNo\", attempt_no AS \"attemptNo\", step_seq AS \"stepSeq\", " +
                        "step_code AS \"stepCode\", step_name AS \"stepName\", rework, status, " +
                        "furnace_run_no AS \"furnaceRunNo\", planned_start_at AS \"plannedStartAt\", " +
                        "actual_start_at AS \"actualStartAt\", actual_end_at AS \"actualEndAt\", " +
                        "start_receipt_no AS \"startReceiptNo\", complete_receipt_no AS \"completeReceiptNo\", " +
                        "result_note AS \"resultNote\", created_at AS \"createdAt\" " +
                        "FROM lot_history WHERE lot_id=? ORDER BY id", lot.id());
        return rows;
    }

    // ------------------------------------------------------------ 订单进度

    public List<Map<String, Object>> orders() {
        List<Map<String, Object>> orders = dao.jdbc().queryForList(
                "SELECT order_no AS \"orderNo\", product_code AS \"productCode\", " +
                        "product_name AS \"productName\", total_wafers AS \"totalWafers\", status, " +
                        "due_at AS \"dueAt\", created_at AS \"createdAt\", completed_at AS \"completedAt\" " +
                        "FROM production_order ORDER BY id DESC LIMIT 100");
        for (Map<String, Object> o : orders) {
            String no = (String) o.get("orderNo");
            o.put("progressPct", orderProgressPct(no));
            o.put("lotSummary", lotStatusCounts(no));
        }
        return orders;
    }

    public Map<String, Object> orderProgress(String orderNo) {
        var rows = dao.jdbc().queryForList("SELECT * FROM production_order WHERE order_no=?", orderNo);
        if (rows.isEmpty()) {
            throw ApiException.notFound("ORDER_NOT_FOUND", "订单不存在: " + orderNo);
        }
        Map<String, Object> raw = rows.get(0);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("orderNo", raw.get("order_no"));
        out.put("productCode", raw.get("product_code"));
        out.put("productName", raw.get("product_name"));
        out.put("totalWafers", raw.get("total_wafers"));
        out.put("status", raw.get("status"));
        out.put("dueAt", raw.get("due_at"));
        out.put("completedAt", raw.get("completed_at"));

        Long routeId = dao.jdbc().queryForObject(
                "SELECT route_id FROM lot WHERE order_id=? AND route_id IS NOT NULL LIMIT 1",
                Long.class, raw.get("id"));
        Integer totalSteps = routeId == null ? null : dao.jdbc().queryForObject(
                "SELECT count(*) FROM route_step WHERE route_id=?", Integer.class, routeId);
        out.put("routeTotalSteps", totalSteps);

        List<Lot> orderLots = dao.jdbc().query("SELECT * FROM lot WHERE order_id=? ORDER BY id",
                Lot.MAPPER, raw.get("id"));
        List<Map<String, Object>> lotProgress = new ArrayList<>();
        double sumPct = 0;
        for (Lot lot : orderLots) {
            int steps = totalSteps == null || totalSteps == 0 ? 1 : totalSteps;
            Long distinctDone = dao.jdbc().queryForObject(
                    "SELECT count(DISTINCT step_seq) FROM lot_history WHERE lot_id=? AND status='COMPLETED'",
                    Long.class, lot.id());
            int done = distinctDone == null ? 0 : distinctDone.intValue();
            int pct = "COMPLETED".equals(lot.dispatchStatus()) ? 100
                    : Math.min(99, (int) Math.round(100.0 * done / steps));
            sumPct += pct;
            Map<String, Object> lp = new LinkedHashMap<>();
            lp.put("lotNo", lot.lotNo());
            lp.put("waferCount", lot.waferCount());
            lp.put("dispatchStatus", lot.dispatchStatus());
            lp.put("qualityState", lot.qualityState());
            lp.put("currentStepSeq", lot.currentStepSeq());
            lp.put("completedDistinctSteps", done);
            lp.put("totalSteps", steps);
            lp.put("reworkCount", lot.reworkCount());
            lp.put("progressPct", pct);
            lotProgress.add(lp);
        }
        out.put("lots", lotProgress);
        out.put("lotCount", lotProgress.size());
        out.put("progressPct", lotProgress.isEmpty() ? 0 : (int) Math.round(sumPct / lotProgress.size()));
        return out;
    }

    private int orderProgressPct(String orderNo) {
        try {
            return (int) orderProgress(orderNo).get("progressPct");
        } catch (Exception e) {
            return 0;
        }
    }

    private Map<String, Long> lotStatusCounts(String orderNo) {
        Map<String, Long> counts = new LinkedHashMap<>();
        dao.jdbc().query("SELECT l.dispatch_status, count(*) c FROM lot l JOIN production_order o ON o.id=l.order_id " +
                "WHERE o.order_no=? GROUP BY l.dispatch_status", rs -> {
            counts.put(rs.getString(1), rs.getLong(2));
        }, orderNo);
        return counts;
    }

    // ------------------------------------------------------------ 炉管占用

    public Map<String, Object> occupancy(String furnaceNo, OffsetDateTime from, OffsetDateTime to) {
        Furnace f = dao.requireFurnace(furnaceNo);
        OffsetDateTime qFrom = from != null ? from : OffsetDateTime.now().minusDays(3);
        OffsetDateTime qTo = to != null ? to : OffsetDateTime.now().plusDays(14);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("furnaceNo", f.furnaceNo());
        out.put("name", f.name());
        out.put("capacityWafers", f.capacityWafers());
        out.put("horizon", Map.of("from", qFrom, "to", qTo));

        // 当前是否被实际占用：CLAIMED/RUNNING 存在即占用，缺完工回执也不释放
        var active = dao.jdbc().queryForList(
                "SELECT run_no, status FROM furnace_run WHERE furnace_id=? " +
                        "AND status IN ('CLAIMED','RUNNING') ORDER BY id LIMIT 1", f.id());
        out.put("occupiedNow", !active.isEmpty());
        out.put("currentRunNo", active.isEmpty() ? null : active.get(0).get("run_no"));
        out.put("currentRunStatus", active.isEmpty() ? null : active.get(0).get("status"));

        List<Map<String, Object>> intervals = new ArrayList<>();
        var runs = dao.jdbc().queryForList(
                "SELECT run_no, status, strategy, planned_start, planned_end, actual_start, actual_end, " +
                        "complete_receipt_no, recipe_code FROM furnace_run " +
                        "WHERE furnace_id=? AND status NOT IN ('CANCELLED') " +
                        "AND planned_start < ? AND planned_end > ? ORDER BY planned_start",
                f.id(), java.sql.Timestamp.from(qTo.toInstant()),
                java.sql.Timestamp.from(qFrom.toInstant()));
        for (var r : runs) {
            Map<String, Object> iv = new LinkedHashMap<>();
            iv.put("type", "RUN");
            iv.put("refNo", r.get("run_no"));
            iv.put("status", r.get("status"));
            iv.put("strategy", r.get("strategy"));
            iv.put("recipeCode", r.get("recipe_code"));
            iv.put("start", r.get("actual_start") != null ? r.get("actual_start") : r.get("planned_start"));
            iv.put("end", r.get("actual_end") != null ? r.get("actual_end") : r.get("planned_end"));
            iv.put("plannedStart", r.get("planned_start"));
            iv.put("plannedEnd", r.get("planned_end"));
            boolean receiptMissing = "RUNNING".equals(r.get("status")) && r.get("complete_receipt_no") == null;
            iv.put("completionReceiptMissing", receiptMissing);
            intervals.add(iv);
        }
        var mts = dao.jdbc().queryForList(
                "SELECT maint_no, status, reason, start_at, end_at FROM maintenance_window " +
                        "WHERE furnace_id=? AND start_at < ? AND end_at > ? ORDER BY start_at",
                f.id(), java.sql.Timestamp.from(qTo.toInstant()),
                java.sql.Timestamp.from(qFrom.toInstant()));
        for (var m : mts) {
            Map<String, Object> iv = new LinkedHashMap<>();
            iv.put("type", "MAINTENANCE");
            iv.put("refNo", m.get("maint_no"));
            iv.put("status", m.get("status"));
            iv.put("title", m.get("reason"));
            iv.put("start", m.get("start_at"));
            iv.put("end", m.get("end_at"));
            intervals.add(iv);
        }
        intervals.sort((a, b) -> (Times.odt(a.get("start"))).compareTo(Times.odt(b.get("start"))));
        out.put("intervals", intervals);
        return out;
    }

    public List<Map<String, Object>> occupancyAll(OffsetDateTime from, OffsetDateTime to) {
        List<Map<String, Object>> all = new ArrayList<>();
        for (Furnace f : dao.allFurnaces()) {
            all.add(occupancy(f.furnaceNo(), from, to));
        }
        return all;
    }

    // ------------------------------------------------------------ 看板

    public Map<String, Object> dashboard() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("lotCountsByStatus", groupCount("SELECT dispatch_status k, count(*) c FROM lot GROUP BY 1"));
        m.put("runCountsByStatus", groupCount("SELECT status k, count(*) c FROM furnace_run GROUP BY 1"));
        m.put("openTodos", dao.jdbc().queryForObject(
                "SELECT count(*) FROM exception_todo WHERE status='OPEN'", Integer.class));
        m.put("openQualityHolds", dao.jdbc().queryForObject(
                "SELECT count(*) FROM quality_hold WHERE status='OPEN'", Integer.class));
        m.put("occupiedFurnaces", dao.jdbc().queryForList(
                "SELECT DISTINCT f.furnace_no AS \"furnaceNo\" FROM furnace f " +
                        "JOIN furnace_run r ON r.furnace_id=f.id WHERE r.status IN ('CLAIMED','RUNNING')"));
        return m;
    }

    private Map<String, Object> groupCount(String sql) {
        Map<String, Object> m = new LinkedHashMap<>();
        dao.jdbc().query(sql, rs -> {
            m.put(rs.getString(1), rs.getLong(2));
        });
        return m;
    }
}

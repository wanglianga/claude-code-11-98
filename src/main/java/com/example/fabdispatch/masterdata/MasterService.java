package com.example.fabdispatch.masterdata;

import com.example.fabdispatch.common.ApiException;
import com.example.fabdispatch.common.Ids;
import com.example.fabdispatch.data.MasterDataDao;
import com.example.fabdispatch.data.Views;
import com.example.fabdispatch.domain.Lot;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class MasterService {

    private final MasterDataDao dao;
    private final Ids ids;

    public MasterService(MasterDataDao dao, Ids ids) {
        this.dao = dao;
        this.ids = ids;
    }

    // ============================ 查询 ============================

    public List<Map<String, Object>> recipes() {
        return dao.jdbc().queryForList(
                "SELECT recipe_code AS \"recipeCode\", name, duration_minutes AS \"durationMinutes\", " +
                        "description FROM recipe ORDER BY id");
    }

    public List<Map<String, Object>> furnaces() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (var f : dao.allFurnaces()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("furnaceNo", f.furnaceNo());
            m.put("name", f.name());
            m.put("capacityWafers", f.capacityWafers());
            m.put("enabled", f.enabled());
            m.put("qualVersion", f.qualVersion());
            m.put("supportedRecipes", dao.supportedRecipeCodes(f.id()));
            var eqs = dao.jdbc().queryForList(
                    "SELECT equipment_no AS \"equipmentNo\", name FROM equipment WHERE furnace_id=? AND enabled=TRUE",
                    f.id());
            m.put("equipments", eqs);
            out.add(m);
        }
        return out;
    }

    public List<Map<String, Object>> equipments() {
        return dao.jdbc().queryForList(
                "SELECT e.equipment_no AS \"equipmentNo\", e.name, e.enabled, f.furnace_no AS \"furnaceNo\" " +
                        "FROM equipment e LEFT JOIN furnace f ON f.id=e.furnace_id ORDER BY e.id");
    }

    // ============================ 写入 ============================

    public record StepSpec(Integer seq, String stepCode, String stepName,
                           String requiredRecipeCode, Integer waitLimitMinutes) {
    }

    public record CreateOrderRequest(
            String orderNo, String productCode, String productName, Integer totalWafers,
            OffsetDateTime dueAt, String routeNo, String routeName, List<StepSpec> steps) {
    }

    @Transactional
    public Map<String, Object> createOrder(CreateOrderRequest req) {
        String orderNo = nz(req.orderNo, ids.next("MO"));
        String productCode = nz(req.productCode, "P-AUTO");
        Integer totalWafers = req.totalWafers == null ? 0 : req.totalWafers;
        Long orderId = dao.jdbc().queryForObject(
                "INSERT INTO production_order(order_no, product_code, product_name, total_wafers, due_at) " +
                        "VALUES (?,?,?,?,?) RETURNING id",
                Long.class, orderNo, productCode, nz(req.productName, "自动创建订单"),
                totalWafers, req.dueAt());

        String routeNo = null;
        if (req.steps != null && !req.steps.isEmpty()) {
            routeNo = nz(req.routeNo, ids.next("RT"));
            Long routeId = dao.jdbc().queryForObject(
                    "INSERT INTO route(route_no, product_code, name) VALUES (?,?,?) RETURNING id",
                    Long.class, routeNo, productCode, nz(req.routeName, orderNo + " 路线"));
            int autoSeq = 10;
            for (StepSpec s : req.steps) {
                int seq = s.seq() == null ? autoSeq : s.seq();
                autoSeq = seq + 10;
                dao.jdbc().update("INSERT INTO route_step(route_id, seq, step_code, step_name, " +
                                "required_recipe_code, wait_limit_minutes) VALUES (?,?,?,?,?,?)",
                        routeId, seq, nz(s.stepCode(), "OP" + seq), nz(s.stepName(), "工序" + seq),
                        s.requiredRecipeCode(), s.waitLimitMinutes() == null ? 1440 : s.waitLimitMinutes());
            }
        }
        return getOrder(orderNo);
    }

    public Map<String, Object> getOrder(String orderNo) {
        var rows = dao.jdbc().queryForList("SELECT * FROM production_order WHERE order_no=?", orderNo);
        if (rows.isEmpty()) {
            throw ApiException.notFound("ORDER_NOT_FOUND", "订单不存在: " + orderNo);
        }
        Map<String, Object> o = new LinkedHashMap<>(rows.get(0));
        o.put("orderNo", o.remove("order_no"));
        o.put("productCode", o.remove("product_code"));
        o.put("productName", o.remove("product_name"));
        o.put("totalWafers", o.remove("total_wafers"));
        o.put("dueAt", o.remove("due_at"));
        o.put("createdAt", o.remove("created_at"));
        o.put("completedAt", o.remove("completed_at"));
        o.put("status", o.get("status"));
        return o;
    }

    public record CreateLotRequest(
            String lotNo,
            String orderNo,
            String routeNo,
            String recipeCode,
            Integer waferCount,
            Integer currentStepSeq,
            OffsetDateTime readyAt,
            OffsetDateTime prevActualEndAt,
            Integer waitLimitMinutes,
            String stepName
    ) {
    }

    @Transactional
    public Map<String, Object> createLot(CreateLotRequest req) {
        if (req.waferCount() == null || req.waferCount() <= 0) {
            throw ApiException.badRequest("INVALID_WAFER_COUNT", "waferCount 必须为正整数");
        }
        OffsetDateTime ready = req.prevActualEndAt() != null ? req.prevActualEndAt() : req.readyAt();
        if (ready == null) {
            throw ApiException.badRequest("READY_TIME_REQUIRED",
                    "必须提供 readyAt 或 prevActualEndAt（批次就绪/前序实际结束时刻）");
        }
        int wait = req.waitLimitMinutes() == null ? 120 : req.waitLimitMinutes();

        // 路线：显式 routeNo > 按 recipeCode 找/建单工序路线
        Long routeId = null;
        int stepSeq = req.currentStepSeq() == null ? 10 : req.currentStepSeq();
        if (req.routeNo() != null && !req.routeNo().isBlank()) {
            var r = dao.jdbc().queryForList("SELECT id FROM route WHERE route_no=?", req.routeNo());
            if (r.isEmpty()) {
                throw ApiException.badRequest("ROUTE_NOT_FOUND", "路线不存在: " + req.routeNo());
            }
            routeId = (Long) r.get(0).get("id");
        } else if (req.recipeCode() != null && !req.recipeCode().isBlank()) {
            dao.requireRecipe(req.recipeCode());
            String autoRouteNo = "RT-AUTO-" + req.recipeCode();
            var r = dao.jdbc().queryForList("SELECT id FROM route WHERE route_no=?", autoRouteNo);
            if (r.isEmpty()) {
                routeId = dao.jdbc().queryForObject(
                        "INSERT INTO route(route_no, product_code, name) VALUES (?,?,?) RETURNING id",
                        Long.class, autoRouteNo, "P-AUTO", "自动路线-" + req.recipeCode());
                dao.jdbc().update("INSERT INTO route_step(route_id, seq, step_code, step_name, " +
                                "required_recipe_code, wait_limit_minutes) VALUES (?, 10, ?, ?, ?, ?)",
                        routeId, "OP-" + req.recipeCode(),
                        req.stepName() == null ? req.recipeCode() + "加工" : req.stepName(),
                        req.recipeCode(), wait);
            } else {
                routeId = (Long) r.get(0).get("id");
            }
        } else {
            throw ApiException.badRequest("ROUTE_OR_RECIPE_REQUIRED",
                    "必须提供 routeNo 或 recipeCode 以确定当前工序");
        }

        Long orderId = null;
        if (req.orderNo() != null && !req.orderNo().isBlank()) {
            var o = dao.jdbc().queryForList("SELECT id FROM production_order WHERE order_no=?", req.orderNo());
            if (o.isEmpty()) {
                orderId = dao.jdbc().queryForObject(
                        "INSERT INTO production_order(order_no, product_code, product_name, total_wafers) " +
                                "VALUES (?, 'P-AUTO', '自动创建订单', ?) RETURNING id",
                        Long.class, req.orderNo(), req.waferCount());
            } else {
                orderId = (Long) o.get(0).get("id");
            }
        }

        String lotNo = nz(req.lotNo(), ids.next("LOT"));
        Long lotId = dao.jdbc().queryForObject(
                "INSERT INTO lot(lot_no, order_id, route_id, wafer_count, current_step_seq, " +
                        "prev_actual_end_at, wait_limit_minutes) VALUES (?,?,?,?,?,?,?) RETURNING id",
                Long.class, lotNo, orderId, routeId, req.waferCount(), stepSeq, ready, wait);

        var stepRows = dao.jdbc().queryForList(
                "SELECT step_code, step_name FROM route_step WHERE route_id=? AND seq=?", routeId, stepSeq);
        if (stepRows.isEmpty()) {
            throw ApiException.badRequest("STEP_NOT_FOUND", "路线中不存在 seq=" + stepSeq + " 的工序");
        }
        String historyNo = ids.next("HIS");
        dao.jdbc().update("INSERT INTO lot_history(history_no, lot_id, attempt_no, step_seq, step_code, " +
                        "step_name, rework, status) VALUES (?, ?, 1, ?, ?, ?, FALSE, 'ENTERED')",
                historyNo, lotId, stepSeq,
                stepRows.get(0).get("step_code"), stepRows.get(0).get("step_name"));

        Lot lot = dao.requireLot(lotNo);
        return Views.lot(lot, dao);
    }

    public record CreateFurnaceRequest(String furnaceNo, String name, Integer capacityWafers,
                                       List<String> supportedRecipes) {
    }

    @Transactional
    public Map<String, Object> createFurnace(CreateFurnaceRequest req) {
        if (req.capacityWafers() == null || req.capacityWafers() <= 0) {
            throw ApiException.badRequest("INVALID_CAPACITY", "capacityWafers 必须为正整数");
        }
        String no = nz(req.furnaceNo(), ids.next("F"));
        Long id = dao.jdbc().queryForObject(
                "INSERT INTO furnace(furnace_no, name, capacity_wafers) VALUES (?,?,?) RETURNING id",
                Long.class, no, nz(req.name(), no), req.capacityWafers());
        if (req.supportedRecipes() != null) {
            for (String rc : req.supportedRecipes()) {
                dao.requireRecipe(rc);
                dao.jdbc().update("INSERT INTO furnace_recipe(furnace_id, recipe_id) " +
                        "SELECT ?, id FROM recipe WHERE recipe_code=?", id, rc);
            }
        }
        // 自动配一个模拟操作终端
        dao.jdbc().update("INSERT INTO equipment(equipment_no, name, furnace_id) VALUES (?,?,?)",
                "EQ-" + no, no + "模拟操作终端", id);
        return furnaces().stream().filter(f -> no.equals(f.get("furnaceNo"))).findFirst().orElseThrow();
    }

    private static String nz(String s, String fallback) {
        return (s == null || s.isBlank()) ? fallback : s;
    }
}

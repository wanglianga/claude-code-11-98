package com.example.fabdispatch.data;

import com.example.fabdispatch.common.ApiException;
import com.example.fabdispatch.domain.Furnace;
import com.example.fabdispatch.domain.Lot;
import com.example.fabdispatch.domain.Recipe;
import com.example.fabdispatch.domain.RouteStep;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * 主数据/核心聚合的查询与行锁集中入口。
 */
@Repository
public class MasterDataDao {

    private final JdbcTemplate jdbc;

    public MasterDataDao(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public JdbcTemplate jdbc() {
        return jdbc;
    }

    // ---------------- Recipe ----------------

    public Optional<Recipe> findRecipe(String code) {
        List<Recipe> list = jdbc.query(
                "SELECT id, recipe_code, name, duration_minutes, description FROM recipe WHERE recipe_code=?",
                (rs, i) -> new Recipe(rs.getLong(1), rs.getString(2), rs.getString(3),
                        rs.getInt(4), rs.getString(5)), code);
        return list.stream().findFirst();
    }

    public Recipe requireRecipe(String code) {
        return findRecipe(code).orElseThrow(() ->
                ApiException.badRequest("RECIPE_NOT_FOUND", "配方不存在: " + code));
    }

    public Map<String, Recipe> allRecipes() {
        Map<String, Recipe> m = new LinkedHashMap<>();
        jdbc.query("SELECT id, recipe_code, name, duration_minutes, description FROM recipe ORDER BY id",
                rs -> {
                    Recipe r = new Recipe(rs.getLong(1), rs.getString(2), rs.getString(3),
                            rs.getInt(4), rs.getString(5));
                    m.put(r.recipeCode(), r);
                });
        return m;
    }

    // ---------------- Furnace ----------------

    public Optional<Furnace> findFurnace(String no) {
        List<Furnace> l = jdbc.query("SELECT * FROM furnace WHERE furnace_no=?", Furnace.MAPPER, no);
        return l.stream().findFirst();
    }

    public Furnace requireFurnace(String no) {
        return findFurnace(no).orElseThrow(() ->
                ApiException.notFound("FURNACE_NOT_FOUND", "炉管不存在: " + no));
    }

    public List<Furnace> allFurnaces() {
        return jdbc.query("SELECT * FROM furnace ORDER BY id", Furnace.MAPPER);
    }

    public boolean supportsRecipe(long furnaceId, String recipeCode) {
        Long cnt = jdbc.queryForObject(
                "SELECT count(*) FROM furnace_recipe fr JOIN recipe r ON r.id=fr.recipe_id " +
                        "WHERE fr.furnace_id=? AND r.recipe_code=?", Long.class, furnaceId, recipeCode);
        return cnt != null && cnt > 0;
    }

    public List<String> supportedRecipeCodes(long furnaceId) {
        return jdbc.queryForList(
                "SELECT r.recipe_code FROM furnace_recipe fr JOIN recipe r ON r.id=fr.recipe_id " +
                        "WHERE fr.furnace_id=? ORDER BY r.recipe_code", String.class, furnaceId);
    }

    /**
     * 按 id 排序后对炉管加行锁，保证多炉次/多调度事务的加锁顺序一致，避免死锁。
     */
    public List<Furnace> lockFurnacesByNosOrdered(Collection<String> nos) {
        if (nos == null || nos.isEmpty()) {
            return List.of();
        }
        String in = nos.stream().map(x -> "?").collect(Collectors.joining(","));
        return jdbc.query("SELECT * FROM furnace WHERE furnace_no IN (" + in + ") ORDER BY id FOR UPDATE",
                Furnace.MAPPER, nos.toArray());
    }

    // ---------------- Lot ----------------

    public Optional<Lot> findLot(String lotNo) {
        List<Lot> l = jdbc.query("SELECT * FROM lot WHERE lot_no=?", Lot.MAPPER, lotNo);
        return l.stream().findFirst();
    }

    public Lot requireLot(String lotNo) {
        return findLot(lotNo).orElseThrow(() ->
                ApiException.notFound("LOT_NOT_FOUND", "批次不存在: " + lotNo));
    }

    /**
     * 按 id 排序对批次加行锁。并发确认同一批次时，后到事务阻塞，提交后读到新状态并拒绝。
     */
    public List<Lot> lockLotsByNosOrdered(Collection<String> lotNos) {
        if (lotNos == null || lotNos.isEmpty()) {
            return List.of();
        }
        List<String> distinct = new ArrayList<>(new java.util.LinkedHashSet<>(lotNos));
        String in = distinct.stream().map(x -> "?").collect(Collectors.joining(","));
        return jdbc.query("SELECT * FROM lot WHERE lot_no IN (" + in + ") ORDER BY id FOR UPDATE",
                Lot.MAPPER, distinct.toArray());
    }

    public Map<String, Object> lotOrderInfo(long lotId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT o.order_no AS \"orderNo\", o.product_code AS \"productCode\", " +
                        "o.product_name AS \"productName\" " +
                        "FROM lot l JOIN production_order o ON o.id=l.order_id WHERE l.id=?", lotId);
        return rows.isEmpty() ? new HashMap<>() : rows.get(0);
    }

    // ---------------- Route / Step ----------------

    public Optional<RouteStep> findStep(long routeId, int seq) {
        List<RouteStep> l = jdbc.query(
                "SELECT id, route_id, seq, step_code, step_name, required_recipe_code, wait_limit_minutes " +
                        "FROM route_step WHERE route_id=? AND seq=?",
                (rs, i) -> new RouteStep(rs.getLong(1), rs.getLong(2), rs.getInt(3),
                        rs.getString(4), rs.getString(5), rs.getString(6), rs.getInt(7)),
                routeId, seq);
        return l.stream().findFirst();
    }

    public RouteStep requireCurrentStep(Lot lot) {
        if (lot.routeId() == null) {
            throw ApiException.badRequest("ROUTE_MISSING", "批次 " + lot.lotNo() + " 未关联工艺路线");
        }
        return findStep(lot.routeId(), lot.currentStepSeq()).orElseThrow(() ->
                ApiException.badRequest("STEP_MISSING",
                        "批次 " + lot.lotNo() + " 当前工序 seq=" + lot.currentStepSeq() + " 在路线中不存在"));
    }

    public Optional<RouteStep> nextStep(long routeId, int currentSeq) {
        List<RouteStep> l = jdbc.query(
                "SELECT id, route_id, seq, step_code, step_name, required_recipe_code, wait_limit_minutes " +
                        "FROM route_step WHERE route_id=? AND seq>? ORDER BY seq ASC LIMIT 1",
                (rs, i) -> new RouteStep(rs.getLong(1), rs.getLong(2), rs.getInt(3),
                        rs.getString(4), rs.getString(5), rs.getString(6), rs.getInt(7)),
                routeId, currentSeq);
        return l.stream().findFirst();
    }

    // ---------------- Equipment ----------------

    public Map<String, Object> requireEquipment(String equipmentNo) {
        var rows = jdbc.queryForList("SELECT * FROM equipment WHERE equipment_no=? AND enabled=TRUE",
                equipmentNo);
        if (rows.isEmpty()) {
            throw ApiException.notFound("EQUIPMENT_NOT_FOUND", "设备不存在或未启用: " + equipmentNo);
        }
        return rows.get(0);
    }

    public Map<String, Object> defaultEquipmentForFurnace(long furnaceId) {
        var rows = jdbc.queryForList(
                "SELECT * FROM equipment WHERE furnace_id=? AND enabled=TRUE ORDER BY id LIMIT 1", furnaceId);
        if (rows.isEmpty()) {
            throw ApiException.badRequest("EQUIPMENT_MISSING", "该炉管没有可用的绑定设备（设备模拟端）");
        }
        return rows.get(0);
    }
}

package com.example.fabdispatch.scheduling;

import com.example.fabdispatch.common.Actor;
import com.example.fabdispatch.common.ApiException;
import com.example.fabdispatch.common.Ids;
import com.example.fabdispatch.data.MasterDataDao;
import com.example.fabdispatch.data.RunQueries;
import com.example.fabdispatch.domain.Furnace;
import com.example.fabdispatch.domain.Lot;
import com.example.fabdispatch.domain.Recipe;
import com.example.fabdispatch.domain.RouteStep;
import com.example.fabdispatch.todo.TodoService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@Service
public class SchedulingService {

    private final MasterDataDao dao;
    private final SchedulePlanner planner;
    private final RunQueries runQueries;
    private final TodoService todoService;
    private final Ids ids;
    private final ObjectMapper objectMapper;
    private final int defaultHorizonHours;

    public SchedulingService(MasterDataDao dao, SchedulePlanner planner, RunQueries runQueries,
                             TodoService todoService, Ids ids, ObjectMapper objectMapper,
                             @Value("${app.scheduling.default-horizon-hours:72}") int horizon) {
        this.dao = dao;
        this.planner = planner;
        this.runQueries = runQueries;
        this.todoService = todoService;
        this.ids = ids;
        this.objectMapper = objectMapper;
        this.defaultHorizonHours = horizon;
    }

    // ================================================================== 试排

    @Transactional
    public Map<String, Object> trial(SchedulingDtos.TrialRequest req, Actor actor) {
        SchedulePlanner.TrialPlan plan = planner.plan(req, defaultHorizonHours);
        String trialNo = ids.next("TRL");

        List<Map<String, Object>> proposalMaps = new ArrayList<>();
        for (SchedulePlanner.Proposal p : plan.proposals()) {
            Map<String, Object> pm = new LinkedHashMap<>();
            pm.put("proposalKey", p.proposalKey());
            pm.put("furnaceNo", p.furnace().furnaceNo());
            pm.put("furnaceName", p.furnace().name());
            pm.put("capacityWafers", p.furnace().capacityWafers());
            pm.put("recipeCode", p.recipeCode());
            pm.put("durationMinutes", p.durationMinutes());
            pm.put("plannedStart", p.plannedStart());
            pm.put("plannedEnd", p.plannedEnd());
            pm.put("strategy", p.strategy());
            pm.put("totalWafers", p.totalWafers());
            pm.put("utilizationPct", Math.round(100.0 * p.totalWafers() / p.furnace().capacityWafers()));
            List<Map<String, Object>> lotMaps = new ArrayList<>();
            for (Lot l : p.lots()) {
                Map<String, Object> lm = new LinkedHashMap<>();
                lm.put("lotNo", l.lotNo());
                lm.put("waferCount", l.waferCount());
                lm.put("readyAt", l.prevActualEndAt());
                lm.put("deadline", l.deadline());
                lm.put("waitLimitMinutes", l.waitLimitMinutes());
                lm.put("consumedWaitMinutes",
                        Duration.between(l.prevActualEndAt(), p.plannedStart()).toMinutes());
                lm.put("waitMarginMinutes",
                        Duration.between(p.plannedStart(), l.deadline()).toMinutes());
                lotMaps.add(lm);
            }
            pm.put("lots", lotMaps);
            pm.put("rationale", p.rationale());
            proposalMaps.add(pm);
        }

        List<Map<String, Object>> unscheduled = plan.unscheduled().stream()
                .map(SchedulePlanner.Unscheduled::toMap).toList();

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("trialNo", trialNo);
        result.put("mode", req.mode() == null ? "WAIT_COMPATIBLE" : req.mode());
        result.put("asOf", req.asOf() == null ? OffsetDateTime.now() : req.asOf());
        result.put("scheduler", actor.displayName());
        result.put("proposals", proposalMaps);
        result.put("unscheduled", unscheduled);
        result.put("summary", Map.of(
                "proposalRuns", proposalMaps.size(),
                "scheduledLots", proposalMaps.stream().mapToInt(x -> ((List<?>) x.get("lots")).size()).sum(),
                "unscheduledLots", unscheduled.size()));

        try {
            dao.jdbc().update(
                    "INSERT INTO schedule_trial(trial_no, scheduler_actor_no, mode, request_json, result_json) " +
                            "VALUES (?,?,?,?,?)",
                    trialNo, actor.actorNo(), result.get("mode"),
                    objectMapper.writeValueAsString(req), objectMapper.writeValueAsString(result));
        } catch (Exception e) {
            throw new IllegalStateException("试排结果序列化失败", e);
        }
        return result;
    }

    public List<Map<String, Object>> listRuns(String status) {
        return runQueries.listRuns(status);
    }

    public Map<String, Object> runDetail(String runNo) {
        return runQueries.detail(runNo);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> getTrial(String trialNo) {        var rows = dao.jdbc().queryForList("SELECT result_json FROM schedule_trial WHERE trial_no=?", trialNo);
        if (rows.isEmpty()) {
            throw ApiException.notFound("TRIAL_NOT_FOUND", "试排单号不存在: " + trialNo);
        }
        try {
            return objectMapper.readValue((String) rows.get(0).get("result_json"), Map.class);
        } catch (Exception e) {
            throw new IllegalStateException("试排结果反序列化失败", e);
        }
    }

    // ================================================================== 确认

    @Transactional
    public Map<String, Object> confirm(SchedulingDtos.ConfirmRequest req, Actor actor) {
        List<SchedulingDtos.ConfirmRunSpec> specs = new ArrayList<>();
        if (req.runs() != null && !req.runs().isEmpty()) {
            specs.addAll(req.runs());
        }
        if (req.trialNo() != null && (req.runs() == null || req.runs().isEmpty())) {
            specs.addAll(specsFromTrial(req.trialNo()));
        }
        if (specs.isEmpty()) {
            throw ApiException.badRequest("EMPTY_CONFIRMATION",
                    "确认内容为空：请传 runs，或传已存在的 trialNo");
        }
        List<String> runNos = confirmSpecs(specs, req.note(), actor);
        return Map.of(
                "confirmed", true,
                "runNos", runNos,
                "runs", runNos.stream().map(runQueries::detail).toList());
    }

    private List<SchedulingDtos.ConfirmRunSpec> specsFromTrial(String trialNo) {
        String json;
        try {
            json = dao.jdbc().queryForObject("SELECT result_json FROM schedule_trial WHERE trial_no=?",
                    String.class, trialNo);
        } catch (Exception e) {
            throw ApiException.notFound("TRIAL_NOT_FOUND", "试排单号不存在: " + trialNo);
        }
        if (json == null) {
            throw ApiException.notFound("TRIAL_NOT_FOUND", "试排单号不存在: " + trialNo);
        }
        try {
            JsonNode root = objectMapper.readTree(json);
            List<SchedulingDtos.ConfirmRunSpec> specs = new ArrayList<>();
            for (JsonNode p : root.path("proposals")) {
                List<String> lotNos = new ArrayList<>();
                p.path("lots").forEach(l -> lotNos.add(l.path("lotNo").asText()));
                specs.add(new SchedulingDtos.ConfirmRunSpec(
                        p.path("furnaceNo").asText(),
                        OffsetDateTime.parse(p.path("plannedStart").asText()),
                        p.path("recipeCode").asText(),
                        lotNos,
                        p.path("strategy").asText(),
                        "由试排 " + trialNo + " 确认"));
            }
            return specs;
        } catch (Exception e) {
            throw new IllegalStateException("试排内容解析失败: " + e.getMessage(), e);
        }
    }

    /**
     * 统一确认入口：先按固定顺序锁全部批次，再按固定顺序锁全部炉管，
     * 保证并发事务加锁顺序一致、无死锁；随后逐炉做资格/冲突复核并落库。
     */
    public List<String> confirmSpecs(List<SchedulingDtos.ConfirmRunSpec> specs,
                                     String note, Actor actor) {
        Set<String> allLotNos = new LinkedHashSet<>();
        Set<String> allFurnaceNos = new LinkedHashSet<>();
        for (var s : specs) {
            if (s.lotNos() == null || s.lotNos().isEmpty()) {
                throw ApiException.badRequest("RUN_WITHOUT_LOTS", "每一炉至少包含一个批次");
            }
            if (s.plannedStart() == null) {
                throw ApiException.badRequest("PLANNED_START_REQUIRED", "必须提供 plannedStart");
            }
            allLotNos.addAll(s.lotNos());
            if (s.furnaceNo() == null || s.furnaceNo().isBlank()) {
                throw ApiException.badRequest("FURNACE_REQUIRED", "必须提供 furnaceNo");
            }
            allFurnaceNos.add(s.furnaceNo());
        }

        // 1) 批次行锁（按 id 排序）
        List<Lot> lockedLots = dao.lockLotsByNosOrdered(allLotNos);
        Map<String, Lot> lotMap = new HashMap<>();
        for (Lot l : lockedLots) {
            lotMap.put(l.lotNo(), l);
        }
        for (String no : allLotNos) {
            if (!lotMap.containsKey(no)) {
                throw ApiException.notFound("LOT_NOT_FOUND", "批次不存在: " + no);
            }
        }
        // 2) 炉管行锁（按 id 排序）
        List<Furnace> lockedFurnaces = dao.lockFurnacesByNosOrdered(allFurnaceNos);
        Map<String, Furnace> furnaceMap = new HashMap<>();
        lockedFurnaces.forEach(f -> furnaceMap.put(f.furnaceNo(), f));
        for (String no : allFurnaceNos) {
            if (!furnaceMap.containsKey(no)) {
                throw ApiException.notFound("FURNACE_NOT_FOUND", "炉管不存在: " + no);
            }
        }

        List<String> runNos = new ArrayList<>();
        for (SchedulingDtos.ConfirmRunSpec spec : specs) {
            runNos.add(insertOneRun(spec, note, actor, lotMap, furnaceMap));
        }
        return runNos;
    }

    private String insertOneRun(SchedulingDtos.ConfirmRunSpec spec, String note, Actor actor,
                                Map<String, Lot> lotMap, Map<String, Furnace> furnaceMap) {
        Furnace furnace = furnaceMap.get(spec.furnaceNo());
        if (!furnace.enabled()) {
            throw ApiException.badRequest("FURNACE_DISABLED", "炉管已停用: " + furnace.furnaceNo());
        }
        // 同炉次内批次不可重复
        Set<String> specLotNos = new LinkedHashSet<>(spec.lotNos());
        if (specLotNos.size() != spec.lotNos().size()) {
            throw ApiException.badRequest("DUPLICATE_LOT_IN_RUN", "同一炉次中批次重复: " + spec.lotNos());
        }
        List<Lot> specLots = specLotNos.stream().map(lotMap::get).toList();

        // 配方以首批当前工序为准，并校验全组一致
        Lot first = specLots.get(0);
        RouteStep firstStep = dao.requireCurrentStep(first);
        String recipeCode = spec.recipeCode() != null ? spec.recipeCode() : firstStep.requiredRecipeCode();
        Recipe recipe = dao.requireRecipe(recipeCode);
        for (Lot l : specLots) {
            RouteStep st = dao.requireCurrentStep(l);
            if (!recipeCode.equals(st.requiredRecipeCode())) {
                throw ApiException.badRequest("RECIPE_MISMATCH",
                        "批次 " + l.lotNo() + " 当前工序要求 " + st.requiredRecipeCode()
                                + "，与本炉配方 " + recipeCode + " 不一致，不能合炉");
            }
            if (!dao.supportsRecipe(furnace.id(), recipeCode)) {
                throw conflictWithTodo("FURNACE_RECIPE_UNSUPPORTED", "炉管不支持配方",
                        "炉管 " + furnace.furnaceNo() + " 不支持配方 " + recipeCode,
                        "FURNACE", furnace.furnaceNo());
            }
            // 批次状态：只有 READY 可确认。并发热点下，后来事务会在这里看到 CONFIRMED。
            if (!l.dispatchable()) {
                if ("CONFIRMED".equals(l.dispatchStatus())) {
                    throw conflictWithTodo("LOT_DOUBLE_BOOKED", "一个批次被尝试装进两炉",
                            "批次 " + l.lotNo() + " 当前状态 " + l.dispatchStatus()
                                    + "，已被某确认炉次占用，本次确认被拒绝",
                            "LOT", l.lotNo());
                }
                throw ApiException.conflict("LOT_NOT_DISPATCHABLE",
                        "批次 " + l.lotNo() + " 当前状态 " + l.dispatchStatus() + "，不能确认装炉");
            }
            if (l.openHoldCount() > 0 || "FROZEN".equals(l.qualityState())) {
                throw conflictWithTodo("QUALITY_FROZEN_BLOCK", "质量冻结批次不能排产",
                        "批次 " + l.lotNo() + " 存在未解除质量冻结", "LOT", l.lotNo());
            }
            if (l.waferCount() > furnace.capacityWafers()) {
                throw ApiException.badRequest("LOT_EXCEEDS_CAPACITY",
                        "批次 " + l.lotNo() + " " + l.waferCount() + " 片超过炉管容量 "
                                + furnace.capacityWafers());
            }
            if (spec.plannedStart().isAfter(l.deadline())) {
                throw ApiException.conflict("LOT_DEADLINE_VIOLATION",
                        "计划开工 " + spec.plannedStart() + " 晚于批次 " + l.lotNo()
                                + " 最晚开工 " + l.deadline());
            }
        }
        int totalWafers = specLots.stream().mapToInt(Lot::waferCount).sum();
        if (totalWafers > furnace.capacityWafers()) {
            throw ApiException.badRequest("CAPACITY_EXCEEDED",
                    "合计 " + totalWafers + " 片超过炉管 " + furnace.furnaceNo()
                            + " 容量 " + furnace.capacityWafers() + " 片");
        }

        OffsetDateTime start = spec.plannedStart();
        OffsetDateTime end = start.plusMinutes(recipe.durationMinutes());

        // 炉管时段冲突（行锁已持有，并发确认在此串行后可见对方炉次）
        planner.findActiveRunConflict(furnace.id(), start, end).ifPresent(busy -> {
            throw conflictWithTodo("FURNACE_SLOT_CONFLICT", "两位调度争抢同一炉时段",
                    "炉管 " + furnace.furnaceNo() + " 在 " + start + "~" + end
                            + " 与活跃炉次 " + busy + " 时间重叠，本次确认被拒绝",
                    "FURNACE", furnace.furnaceNo());
        });

        // 维护窗冲突
        var maint = dao.jdbc().queryForList(
                "SELECT maint_no, start_at, end_at FROM maintenance_window " +
                        "WHERE furnace_id=? AND status IN ('SCHEDULED','IN_PROGRESS') " +
                        "AND start_at < ? AND end_at > ?",
                furnace.id(), java.sql.Timestamp.from(end.toInstant()),
                java.sql.Timestamp.from(start.toInstant()));
        if (!maint.isEmpty()) {
            throw conflictWithTodo("MAINTENANCE_CONFLICT", "维护窗与确认炉次冲突",
                    "炉管 " + furnace.furnaceNo() + " 计划 " + start + "~" + end
                            + " 落在维护窗 " + maint.get(0).get("maint_no") + " 内",
                    "FURNACE", furnace.furnaceNo());
        }

        String qualToken = qualToken(furnace, specLots);
        String runNo = ids.next("RUN");
        dao.jdbc().update(
                "INSERT INTO furnace_run(run_no, furnace_id, recipe_code, planned_start, planned_end, " +
                        "status, strategy, scheduler_actor_no, scheduler_name, confirmed_at, qual_token, note) " +
                        "VALUES (?,?,?,?,?, 'CONFIRMED', ?, ?, ?, now(), ?, ?)",
                runNo, furnace.id(), recipeCode,
                java.sql.Timestamp.from(start.toInstant()), java.sql.Timestamp.from(end.toInstant()),
                spec.strategy() == null ? "MANUAL" : spec.strategy(),
                actor.actorNo(), actor.displayName(), qualToken,
                note != null ? note : spec.note());

        Long runId = dao.jdbc().queryForObject("SELECT id FROM furnace_run WHERE run_no=?",
                Long.class, runNo);
        for (Lot l : specLots) {
            long margin = Duration.between(start, l.deadline()).toMinutes();
            dao.jdbc().update(
                    "INSERT INTO furnace_run_lot(run_id, lot_id, wafer_count, lot_deadline, " +
                            "wait_margin_minutes, status, binding_active) " +
                            "VALUES (?,?,?,?,?, 'BOUND', TRUE)",
                    runId, l.id(), l.waferCount(),
                    java.sql.Timestamp.from(l.deadline().toInstant()), margin);
            dao.jdbc().update("UPDATE lot SET dispatch_status='CONFIRMED', updated_at=now() WHERE id=?",
                    l.id());
        }
        return runNo;
    }

    // ================================================================== 改排 / 取消

    @Transactional
    public Map<String, Object> reschedule(String runNo, SchedulingDtos.RescheduleRequest req, Actor actor) {
        Map<String, Object> row = runQueries.requireRunRow(runNo);
        String status = (String) row.get("status");
        if (!"CONFIRMED".equals(status)) {
            throw ApiException.conflict("RESCHEDULE_NOT_ALLOWED",
                    "仅 CONFIRMED（已确认未领取/未开工）炉次可人工改排，当前状态: " + status
                            + "；运行中炉次请走质量处置/完工回执");
        }
        if (req.newPlannedStart() == null) {
            throw ApiException.badRequest("NEW_START_REQUIRED", "改排必须提供 newPlannedStart");
        }
        long runId = ((Number) row.get("id")).longValue();
        String oldFurnaceNo = runQueries.furnaceNo(((Number) row.get("furnace_id")).longValue());
        String newFurnaceNo = req.newFurnaceNo() == null || req.newFurnaceNo().isBlank()
                ? oldFurnaceNo : req.newFurnaceNo();

        List<String> lotNos = req.lotNos();
        if (lotNos == null || lotNos.isEmpty()) {
            lotNos = dao.jdbc().queryForList(
                    "SELECT l.lot_no FROM furnace_run_lot frl JOIN lot l ON l.id=frl.lot_id " +
                            "WHERE frl.run_id=? AND frl.binding_active=TRUE ORDER BY l.lot_no",
                    String.class, runId);
        }

        // 作废旧炉次并释放其批次绑定（同事务内随后按新方案重新确认）
        dao.jdbc().update("UPDATE furnace_run SET status='RESCHEDULED' WHERE run_no=?", runNo);
        releaseBindings(runId);

        var spec = new SchedulingDtos.ConfirmRunSpec(newFurnaceNo, req.newPlannedStart(),
                (String) row.get("recipe_code"), lotNos, "MANUAL", "人工改排自 " + runNo);
        List<String> newRunNos = confirmSpecs(List.of(spec), "人工改排: " + req.reason(), actor);
        String newRunNo = newRunNos.get(0);

        dao.jdbc().update("UPDATE furnace_run SET replaced_by_run_no=? WHERE run_no=?", newRunNo, runNo);
        String changeNo = ids.next("RC");
        dao.jdbc().update("INSERT INTO reschedule_record(change_no, old_run_no, new_run_no, furnace_no, " +
                        "change_detail, reason, created_by) VALUES (?,?,?,?,?,?,?)",
                changeNo, runNo, newRunNo, newFurnaceNo,
                "改排至 " + req.newPlannedStart() + "，组成: " + String.join(",", lotNos),
                req.reason(), actor.displayName());

        return Map.of("changeNo", changeNo, "oldRunNo", runNo, "newRunNo", newRunNo,
                "run", runQueries.detail(newRunNo));
    }

    @Transactional
    public Map<String, Object> cancel(String runNo, String reason, Actor actor) {
        Map<String, Object> row = runQueries.requireRunRow(runNo);
        String status = (String) row.get("status");
        if (!"CONFIRMED".equals(status) && !"CLAIMED".equals(status)) {
            throw ApiException.conflict("CANCEL_NOT_ALLOWED",
                    "仅 CONFIRMED/CLAIMED 且未实际开工的炉次可取消，当前: " + status);
        }
        long runId = ((Number) row.get("id")).longValue();
        dao.jdbc().update("UPDATE furnace_run SET status='CANCELLED', invalid_reason=? WHERE run_no=?",
                "人工取消: " + reason, runNo);
        releaseBindings(runId);
        return Map.of("cancelled", true, "runNo", runNo, "run", runQueries.detail(runNo));
    }

    /** 释放某炉次的有效绑定，批次回到 READY（完工/作废/改排共用）。 */
    public void releaseBindings(long runId) {
        List<Long> lotIds = dao.jdbc().queryForList(
                "SELECT lot_id FROM furnace_run_lot WHERE run_id=? AND binding_active=TRUE",
                Long.class, runId);
        dao.jdbc().update("UPDATE furnace_run_lot SET binding_active=FALSE, status='RELEASED' " +
                "WHERE run_id=? AND binding_active=TRUE", runId);
        for (Long lotId : lotIds) {
            dao.jdbc().update("UPDATE lot SET dispatch_status='READY', updated_at=now() " +
                    "WHERE id=? AND dispatch_status IN ('CONFIRMED')", lotId);
        }
    }

    /** 确认时刻的资格指纹：炉管资格版本 + 各批资格版本/冻结计数。 */
    public static String qualToken(Furnace furnace, List<Lot> lots) {
        String raw = furnace.id() + "#" + furnace.qualVersion() + "|"
                + lots.stream()
                .sorted(java.util.Comparator.comparingLong(Lot::id))
                .map(l -> l.id() + ":" + l.qualVersion() + ":" + l.openHoldCount() + ":" + l.qualityState())
                .collect(Collectors.joining(","));
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.substring(0, 32);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private ApiException conflictWithTodo(String type, String title, String detail,
                                          String refType, String refNo) {
        String todoNo = todoService.record(type, "ERROR", title, detail, refType, refNo);
        return ApiException.conflict(type, detail + "（异常待办 " + todoNo + "）");
    }
}

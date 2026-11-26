package com.example.fabdispatch.scheduling;

import com.example.fabdispatch.common.Times;
import com.example.fabdispatch.data.MasterDataDao;
import com.example.fabdispatch.domain.Furnace;
import com.example.fabdispatch.domain.Lot;
import com.example.fabdispatch.domain.RouteStep;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 可解释合炉/派工策略（试排，不落业务数据）。
 *
 * <h3>资格条件</h3>
 * 批次可合炉当且仅当：当前工序配方与炉管兼容、前序已完成、无未解除质量冻结/暂停、
 * 在候选开工时刻已就绪（prevActualEnd &lt;= start）且未超过最晚开工截止
 * （start &lt;= prevActualEnd + waitLimit），总晶圆数不超过炉管容量，且炉管在该时段
 * 无已确认/运行炉次与维护窗冲突。
 *
 * <h3>两种策略</h3>
 * <ul>
 *   <li>IMMEDIATE：炉管一有空且锚定批次就绪就开，允许不足满载 —— 首批早完成，但可能多开炉；</li>
 *   <li>WAIT_COMPATIBLE：以最早截止批次为锚，在不突破其截止的前提下，枚举兼容批次的就绪
 *       时刻作为候选开工点，选择装载晶圆数最多（利用率最高）的一炉 —— 减少炉次，但消耗等候余量。</li>
 * </ul>
 * 不追求唯一最优，所有选择都输出 rationale。
 */
@Component
public class SchedulePlanner {

    private final MasterDataDao dao;

    public SchedulePlanner(MasterDataDao dao) {
        this.dao = dao;
    }

    // ------------------------------------------------------------------ 结果类型

    public record Unscheduled(String lotNo, String reasonCode, String reason, String detail) {
        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("lotNo", lotNo);
            m.put("reasonCode", reasonCode);
            m.put("reason", reason);
            m.put("detail", detail);
            return m;
        }
    }

    public record Proposal(
            String proposalKey,
            Furnace furnace,
            String recipeCode,
            int durationMinutes,
            OffsetDateTime plannedStart,
            OffsetDateTime plannedEnd,
            String strategy,
            List<Lot> lots,
            List<String> rationale
    ) {
        int totalWafers() {
            return lots.stream().mapToInt(Lot::waferCount).sum();
        }
    }

    public record TrialPlan(List<Proposal> proposals, List<Unscheduled> unscheduled) {
    }

    private record Candidate(Lot lot, RouteStep step) {
        String recipe() {
            return step.requiredRecipeCode();
        }
    }

    private record LoadChoice(OffsetDateTime start, List<Lot> loads, int totalWafers) {
    }

    // ------------------------------------------------------------------ 时间日历

    public static final class Calendar {
        private final List<Interval> busy = new ArrayList<>();

        public Calendar add(OffsetDateTime s, OffsetDateTime e) {
            if (s != null && e != null && e.isAfter(s)) {
                busy.add(new Interval(s, e));
            }
            return this;
        }

        /** 从 notBefore 起，寻找能放下 durationMinutes 的最早起点。 */
        public OffsetDateTime earliestFree(int durationMinutes, OffsetDateTime notBefore) {
            OffsetDateTime start = notBefore;
            List<Interval> sorted = busy.stream()
                    .sorted(Comparator.comparing(Interval::start)).toList();
            for (Interval iv : sorted) {
                if (!iv.end().isAfter(start)) {
                    continue; // 已在 start 之前结束
                }
                OffsetDateTime candidateEnd = start.plusMinutes(durationMinutes);
                if (!iv.start().isBefore(candidateEnd)) {
                    return start; // 该忙段开始时，炉次已结束，放得下
                }
                if (iv.end().isAfter(start)) {
                    start = iv.end(); // 冲突，推到忙段结束
                }
            }
            return start;
        }
    }

    private record Interval(OffsetDateTime start, OffsetDateTime end) {
    }

    // ------------------------------------------------------------------ 主入口

    public TrialPlan plan(SchedulingDtos.TrialRequest req, int defaultHorizonHours) {
        OffsetDateTime asOf = req.asOf() != null ? req.asOf() : OffsetDateTime.now();
        String mode = req.mode() == null || req.mode().isBlank()
                ? "WAIT_COMPATIBLE" : req.mode().trim().toUpperCase();
        if (!"IMMEDIATE".equals(mode) && !"WAIT_COMPATIBLE".equals(mode)) {
            throw com.example.fabdispatch.common.ApiException.badRequest("BAD_MODE",
                    "mode 仅支持 IMMEDIATE 或 WAIT_COMPATIBLE，收到: " + mode);
        }

        // 1) 载入批次
        List<Lot> requestedLots = loadLots(req.lotNos());

        // 2) 静态资格检查
        List<Candidate> candidates = new ArrayList<>();
        List<Unscheduled> unscheduled = new ArrayList<>();
        Furnace restricted = null;
        if (req.furnaceNo() != null && !req.furnaceNo().isBlank()) {
            restricted = dao.requireFurnace(req.furnaceNo());
            if (!restricted.enabled()) {
                throw com.example.fabdispatch.common.ApiException.badRequest("FURNACE_DISABLED",
                        "炉管已停用: " + restricted.furnaceNo());
            }
        }

        for (Lot lot : requestedLots) {
            String block = staticBlocker(lot);
            if (block != null) {
                unscheduled.add(new Unscheduled(lot.lotNo(), block, blockerText(block),
                        blockerDetail(block, lot)));
                continue;
            }
            RouteStep step = dao.requireCurrentStep(lot);
            if (step.requiredRecipeCode() == null || step.requiredRecipeCode().isBlank()) {
                unscheduled.add(new Unscheduled(lot.lotNo(), "RECIPE_NOT_SPECIFIED",
                        "当前工序未指定炉管配方", "step=" + step.stepName()));
                continue;
            }
            if (restricted != null) {
                String fb = furnaceBlocker(restricted, lot, step.requiredRecipeCode());
                if (fb != null) {
                    unscheduled.add(new Unscheduled(lot.lotNo(), fb, blockerText(fb),
                            "指定炉管 " + restricted.furnaceNo()));
                    continue;
                }
            }
            candidates.add(new Candidate(lot, step));
        }

        // 3) 预载每台炉的占用日历（已有炉次 + 维护窗）
        Map<Long, Calendar> calendars = new LinkedHashMap<>();
        Map<Long, Calendar> noMaintCalendars = new LinkedHashMap<>();
        List<Furnace> furnaces = restricted != null ? List.of(restricted) : dao.allFurnaces();
        for (Furnace f : furnaces) {
            calendars.put(f.id(), loadCalendar(f.id(), true));
            noMaintCalendars.put(f.id(), loadCalendar(f.id(), false));
        }

        // 4) EDF 锚定循环
        List<Candidate> remaining = new ArrayList<>(candidates);
        List<Proposal> proposals = new ArrayList<>();
        int keySeq = 1;

        while (!remaining.isEmpty()) {
            // 锚 = 最晚开工截止最早者
            Candidate anchor = remaining.stream()
                    .min(Comparator.comparing((Candidate c) -> c.lot().deadline())
                            .thenComparing(c -> c.lot().id()))
                    .orElseThrow();
            String recipe = anchor.recipe();
            int duration = dao.requireRecipe(recipe).durationMinutes();

            List<Furnace> candidateFurnaces = furnaces.stream()
                    .filter(Furnace::enabled)
                    .filter(f -> dao.supportsRecipe(f.id(), recipe))
                    .filter(f -> f.capacityWafers() >= anchor.lot().waferCount())
                    .toList();

            if (candidateFurnaces.isEmpty()) {
                String code = req.furnaceNo() != null ? "FURNACE_INCOMPATIBLE" : "NO_CAPABLE_FURNACE";
                unscheduled.add(new Unscheduled(anchor.lot().lotNo(), code,
                        "没有可加工该配方且容量足够的炉管",
                        "recipe=" + recipe + ", wafers=" + anchor.lot().waferCount()));
                remaining.remove(anchor);
                continue;
            }

            // 在各炉管上求最佳开炉方案，再选全局最早开工（并列取装载更多者）
            Proposal best = null;
            Furnace bestFurnace = null;
            LoadChoice bestChoice = null;
            for (Furnace f : candidateFurnaces) {
                Calendar cal = calendars.get(f.id());
                OffsetDateTime lower = max(asOf, anchor.lot().prevActualEndAt());
                OffsetDateTime sImm = cal.earliestFree(duration, lower);

                LoadChoice immediate = selectLoad(f, sImm, recipe, anchor, remaining);
                LoadChoice chosen;
                List<String> compareNotes = new ArrayList<>();

                if ("IMMEDIATE".equals(mode)) {
                    chosen = immediate;
                } else {
                    Set<OffsetDateTime> starts = new LinkedHashSet<>();
                    starts.add(sImm);
                    for (Candidate c : remaining) {
                        if (!recipe.equals(c.recipe())) {
                            continue;
                        }
                        OffsetDateTime t = c.lot().prevActualEndAt();
                        if (t.isBefore(lower)) {
                            continue;
                        }
                        if (t.isAfter(anchor.lot().deadline())) {
                            continue; // 等它会突破锚批次截止，不允许
                        }
                        starts.add(cal.earliestFree(duration, max(lower, t)));
                    }
                    List<LoadChoice> choices = new ArrayList<>();
                    for (OffsetDateTime s : starts) {
                        if (!s.isAfter(anchor.lot().deadline())) {
                            choices.add(selectLoad(f, s, recipe, anchor, remaining));
                        }
                    }
                    chosen = choices.stream()
                            .max(Comparator.comparingInt(LoadChoice::totalWafers)
                                    .thenComparingInt(c2 -> c2.loads().size())
                                    .thenComparing(LoadChoice::start, Comparator.reverseOrder()))
                            .orElse(immediate);
                    if (choices.size() > 1) {
                        compareNotes.add(describeCandidates(choices, f));
                    }
                }

                if (chosen == null || chosen.start().isAfter(anchor.lot().deadline())) {
                    continue; // 该炉无法在锚截止前开
                }

                if (bestChoice == null
                        || chosen.start().isBefore(bestChoice.start())
                        || (chosen.start().isEqual(bestChoice.start())
                            && chosen.totalWafers() > bestChoice.totalWafers())) {
                    best = buildProposal("P" + keySeq, f, recipe, duration, chosen, mode,
                            anchor, compareNotes);
                    bestFurnace = f;
                    bestChoice = chosen;
                }
            }

            if (best == null) {
                // 所有炉管都无法满足锚截止：给出最早可能起点与归因
                Unscheduled u = explainInfeasible(anchor, candidateFurnaces, calendars,
                        noMaintCalendars, duration, asOf, req, defaultHorizonHours);
                unscheduled.add(u);
                remaining.remove(anchor);
                continue;
            }

            proposals.add(best);
            keySeq++;
            calendars.get(bestFurnace.id()).add(best.plannedStart(), best.plannedEnd());
            Set<Long> chosenIds = new LinkedHashSet<>();
            bestChoice.loads().forEach(l -> chosenIds.add(l.id()));
            remaining.removeIf(c -> chosenIds.contains(c.lot().id()));
        }

        return new TrialPlan(proposals, unscheduled);
    }

    // ------------------------------------------------------------------ 资格检查

    private List<Lot> loadLots(List<String> lotNos) {
        if (lotNos != null && !lotNos.isEmpty()) {
            List<Lot> out = new ArrayList<>();
            for (String no : lotNos) {
                out.add(dao.requireLot(no));
            }
            return out;
        }
        return dao.jdbc().query(
                "SELECT * FROM lot WHERE dispatch_status='READY' " +
                        "ORDER BY prev_actual_end_at + make_interval(mins => wait_limit_minutes)",
                Lot.MAPPER);
    }

    private String staticBlocker(Lot lot) {
        return switch (lot.dispatchStatus()) {
            case "CONFIRMED" -> "LOT_ALREADY_CONFIRMED";
            case "IN_RUN" -> "LOT_IN_FURNACE";
            case "PAUSED_HELD" -> "LOT_PAUSED_IN_FURNACE";
            case "COMPLETED" -> "LOT_COMPLETED";
            case "SCRAPPED" -> "LOT_SCRAPPED";
            case "READY" -> {
                if (lot.openHoldCount() > 0 || "FROZEN".equals(lot.qualityState())) {
                    yield "QUALITY_FROZEN";
                }
                // 前序完成校验：首道工序豁免；否则必须存在已完成履历
                if (lot.routeId() != null && lot.currentStepSeq() > firstSeq(lot.routeId())) {
                    Long done = dao.jdbc().queryForObject(
                            "SELECT count(*) FROM lot_history WHERE lot_id=? AND status='COMPLETED'",
                            Long.class, lot.id());
                    if (done == null || done == 0) {
                        yield "PREDECESSOR_NOT_DONE";
                    }
                }
                yield null;
            }
            default -> "LOT_NOT_DISPATCHABLE";
        };
    }

    private Integer firstSeq(Long routeId) {
        return dao.jdbc().queryForObject(
                "SELECT min(seq) FROM route_step WHERE route_id=?", Integer.class, routeId);
    }

    private String furnaceBlocker(Furnace f, Lot lot, String recipe) {
        if (!dao.supportsRecipe(f.id(), recipe)) {
            return "FURNACE_RECIPE_UNSUPPORTED";
        }
        if (f.capacityWafers() < lot.waferCount()) {
            return "LOT_EXCEEDS_FURNACE_CAPACITY";
        }
        return null;
    }

    private String blockerText(String code) {
        return switch (code) {
            case "LOT_ALREADY_CONFIRMED" -> "批次已确认排入某炉次，不能重复派工";
            case "LOT_IN_FURNACE" -> "批次已在炉加工，不能再次派工";
            case "LOT_PAUSED_IN_FURNACE" -> "批次运行中被质量暂停，保留在炉内等待处置，不能再次派工";
            case "LOT_COMPLETED" -> "批次已完成全部工序";
            case "LOT_SCRAPPED" -> "批次已报废";
            case "QUALITY_FROZEN" -> "批次存在未解除的质量冻结/暂停";
            case "PREDECESSOR_NOT_DONE" -> "前序工序尚未取得实际完工回执";
            case "RECIPE_NOT_SPECIFIED" -> "当前工序未指定炉管配方";
            case "NO_CAPABLE_FURNACE" -> "没有配方兼容且容量足够的炉管";
            case "FURNACE_INCOMPATIBLE", "FURNACE_RECIPE_UNSUPPORTED" -> "指定炉管不支持该批次当前工序配方";
            case "LOT_EXCEEDS_CAPACITY", "LOT_EXCEEDS_FURNACE_CAPACITY" -> "单批晶圆数超过炉管容量";
            default -> "当前不可排入";
        };
    }

    private String blockerDetail(String code, Lot lot) {
        if ("QUALITY_FROZEN".equals(code)) {
            var holds = dao.jdbc().queryForList(
                    "SELECT hold_no, hold_type, reason FROM quality_hold WHERE lot_id=? AND status='OPEN'",
                    lot.id());
            return holds.isEmpty() ? "qualityState=FROZEN" : holds.toString();
        }
        return "dispatchStatus=" + lot.dispatchStatus() + ", qualityState=" + lot.qualityState();
    }

    // ------------------------------------------------------------------ 装载选择

    /**
     * 在候选时刻 s 选择同配方、已就绪、未过截止的批次。
     * 锚批次强制装入；其余按截止升序贪心，再用小批填充剩余产能。
     */
    private LoadChoice selectLoad(Furnace f, OffsetDateTime s, String recipe,
                                  Candidate anchor, List<Candidate> remaining) {
        List<Lot> loads = new ArrayList<>();
        loads.add(anchor.lot());
        int total = anchor.lot().waferCount();

        List<Lot> others = remaining.stream()
                .filter(c -> c != anchor)
                .filter(c -> recipe.equals(c.recipe()))
                .map(Candidate::lot)
                .filter(l -> !l.prevActualEndAt().isAfter(s))
                .filter(l -> !l.deadline().isBefore(s))
                .filter(l -> l.waferCount() <= f.capacityWafers())
                .sorted(Comparator.comparing(Lot::deadline).thenComparingLong(Lot::id))
                .toList();

        List<Lot> skipped = new ArrayList<>();
        for (Lot l : others) {
            if (total + l.waferCount() <= f.capacityWafers()) {
                loads.add(l);
                total += l.waferCount();
            } else {
                skipped.add(l);
            }
        }
        // 填充轮：小批次优先塞剩余空间
        skipped.sort(Comparator.comparingInt(Lot::waferCount));
        for (Lot l : skipped) {
            if (!loads.contains(l) && total + l.waferCount() <= f.capacityWafers()) {
                loads.add(l);
                total += l.waferCount();
            }
        }
        loads.sort(Comparator.comparing(Lot::lotNo));
        return new LoadChoice(s, loads, total);
    }

    private String describeCandidates(List<LoadChoice> choices, Furnace f) {
        return choices.stream()
                .sorted(Comparator.comparing(LoadChoice::start))
                .map(c -> c.start() + " 开炉装 " + c.loads().size() + " 批/" + c.totalWafers() + " 片")
                .reduce((a, b) -> a + "；候选 " + b)
                .map(x -> "炉管 " + f.furnaceNo() + " 候选：" + x)
                .orElse("");
    }

    // ------------------------------------------------------------------ 方案解释

    private Proposal buildProposal(String key, Furnace f, String recipe, int duration,
                                   LoadChoice choice, String mode, Candidate anchor,
                                   List<String> extraNotes) {
        OffsetDateTime s = choice.start();
        OffsetDateTime e = s.plusMinutes(duration);
        List<String> why = new ArrayList<>();
        why.add("锚定最早截止批次 " + anchor.lot().lotNo() + "（最晚 "
                + anchor.lot().deadline() + " 实际开工），按截止优先排程");
        why.add("炉管 " + f.furnaceNo() + " 支持配方 " + recipe + "，容量 "
                + f.capacityWafers() + " 片，本炉 " + choice.totalWafers() + " 片，利用率 "
                + Math.round(100.0 * choice.totalWafers() / f.capacityWafers()) + "%");
        if ("IMMEDIATE".equals(mode)) {
            why.add("策略 IMMEDIATE：在资格满足的最早时刻 " + s + " 立即开炉，允许不足满载");
        } else {
            why.add("策略 WAIT_COMPATIBLE：在锚批次截止内选择装载最多的候选时刻 " + s
                    + "，以减少炉次（等待会消耗各批等候余量）");
        }
        why.addAll(extraNotes);
        for (Lot l : choice.loads()) {
            long margin = Duration.between(s, l.deadline()).toMinutes();
            long consumed = Duration.between(l.prevActualEndAt(), s).toMinutes();
            why.add("批次 " + l.lotNo() + "：就绪 " + l.prevActualEndAt()
                    + "，允许等候 " + l.waitLimitMinutes() + " 分钟，计划开工消耗 "
                    + consumed + " 分钟，开工后剩余等候余量 " + margin + " 分钟");
        }
        return new Proposal(key, f, recipe, duration, s, e, mode,
                List.copyOf(choice.loads()), List.copyOf(why));
    }

    private Unscheduled explainInfeasible(Candidate anchor, List<Furnace> furnaces,
                                          Map<Long, Calendar> calendars,
                                          Map<Long, Calendar> noMaint,
                                          int duration, OffsetDateTime asOf,
                                          SchedulingDtos.TrialRequest req, int horizonHours) {
        OffsetDateTime lower = max(asOf, anchor.lot().prevActualEndAt());
        OffsetDateTime earliest = null;
        boolean maintDrives = false;
        for (Furnace f : furnaces) {
            OffsetDateTime s = calendars.get(f.id()).earliestFree(duration, lower);
            OffsetDateTime sNoMaint = noMaint.get(f.id()).earliestFree(duration, lower);
            if (earliest == null || s.isBefore(earliest)) {
                earliest = s;
                maintDrives = s.isAfter(anchor.lot().deadline()) && !sNoMaint.isAfter(anchor.lot().deadline());
            }
        }
        String code;
        String reason;
        if (earliest != null && earliest.isAfter(asOf.plusHours(req.horizonHours() == null ? horizonHours : req.horizonHours()))) {
            code = "OUTSIDE_HORIZON";
            reason = "最早可排时刻超出计划展望期";
        } else if (maintDrives) {
            code = "MAINTENANCE_CONFLICT";
            reason = "炉管维护窗占用导致无法在最晚开工前开炉";
        } else {
            code = "MISSED_DEADLINE";
            reason = "受已确认/运行炉次占用，最早可开时刻晚于批次最晚开工时间";
        }
        String detail = "lot=" + anchor.lot().lotNo() + ", deadline=" + anchor.lot().deadline()
                + ", earliestFeasibleStart=" + earliest;
        return new Unscheduled(anchor.lot().lotNo(), code, reason, detail);
    }

    // ------------------------------------------------------------------ 日历装载

    public Calendar loadCalendar(long furnaceId, boolean includeMaintenance) {
        Calendar cal = new Calendar();
        List<Map<String, Object>> runs = dao.jdbc().queryForList(
                "SELECT fr.status, fr.planned_start, fr.planned_end, fr.actual_start, r.duration_minutes " +
                        "FROM furnace_run fr JOIN recipe r ON r.recipe_code = fr.recipe_code " +
                        "WHERE fr.furnace_id=? AND fr.status IN ('CONFIRMED','CLAIMED','RUNNING')",
                furnaceId);
        for (Map<String, Object> r : runs) {
            String st = (String) r.get("status");
            OffsetDateTime ps = Times.odt(r.get("planned_start"));
            OffsetDateTime pe = Times.odt(r.get("planned_end"));
            if ("RUNNING".equals(st)) {
                OffsetDateTime as = Times.odt(r.get("actual_start"));
                OffsetDateTime s = as != null ? as : ps;
                int dur = ((Number) r.get("duration_minutes")).intValue();
                cal.add(s, s.plusMinutes(dur));
            } else {
                cal.add(ps, pe);
            }
        }
        if (includeMaintenance) {
            List<Map<String, Object>> mts = dao.jdbc().queryForList(
                    "SELECT start_at, end_at FROM maintenance_window " +
                            "WHERE furnace_id=? AND status IN ('SCHEDULED','IN_PROGRESS')", furnaceId);
            for (Map<String, Object> m : mts) {
                cal.add(Times.odt(m.get("start_at")), Times.odt(m.get("end_at")));
            }
        }
        return cal;
    }

    private static OffsetDateTime max(OffsetDateTime a, OffsetDateTime b) {
        return a.isAfter(b) ? a : b;
    }

    /** 供确认/执行复用：区间是否与该炉活跃炉次冲突（Java 侧判定）。 */
    public Optional<String> findActiveRunConflict(long furnaceId, OffsetDateTime s, OffsetDateTime e) {
        List<Map<String, Object>> runs = dao.jdbc().queryForList(
                "SELECT fr.run_no, fr.status, fr.planned_start, fr.planned_end, fr.actual_start, " +
                        "r.duration_minutes " +
                        "FROM furnace_run fr JOIN recipe r ON r.recipe_code=fr.recipe_code " +
                        "WHERE fr.furnace_id=? AND fr.status IN ('CONFIRMED','CLAIMED','RUNNING')",
                furnaceId);
        for (Map<String, Object> r : runs) {
            String no = (String) r.get("run_no");
            String st = (String) r.get("status");
            OffsetDateTime bs;
            OffsetDateTime be;
            OffsetDateTime ps = Times.odt(r.get("planned_start"));
            OffsetDateTime pe = Times.odt(r.get("planned_end"));
            if ("RUNNING".equals(st)) {
                OffsetDateTime as = Times.odt(r.get("actual_start"));
                bs = as != null ? as : ps;
                be = bs.plusMinutes(((Number) r.get("duration_minutes")).intValue());
            } else {
                bs = ps;
                be = pe;
            }
            if (bs.isBefore(e) && be.isAfter(s)) {
                return Optional.of(no + "(" + st + " " + bs + "~" + be + ")");
            }
        }
        return Optional.empty();
    }
}

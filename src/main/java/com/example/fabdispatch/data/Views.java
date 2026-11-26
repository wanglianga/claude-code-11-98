package com.example.fabdispatch.data;

import com.example.fabdispatch.domain.Lot;
import com.example.fabdispatch.domain.RouteStep;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 对外 Map 视图组装：统一补充截止时间、当前工序、订单号等派生字段。
 */
public final class Views {

    private Views() {
    }

    public static Map<String, Object> lot(Lot lot, MasterDataDao dao) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("lotNo", lot.lotNo());
        m.put("waferCount", lot.waferCount());
        m.put("currentStepSeq", lot.currentStepSeq());
        m.put("prevActualEndAt", lot.prevActualEndAt());
        m.put("readyAt", lot.prevActualEndAt());
        m.put("waitLimitMinutes", lot.waitLimitMinutes());
        m.put("deadline", lot.deadline());
        m.put("latestStartAt", lot.deadline());
        m.put("dispatchStatus", lot.dispatchStatus());
        m.put("qualityState", lot.qualityState());
        m.put("qualVersion", lot.qualVersion());
        m.put("openHoldCount", lot.openHoldCount());
        m.put("reworkCount", lot.reworkCount());
        m.put("completedAt", lot.completedAt());

        if (lot.routeId() != null) {
            dao.findStep(lot.routeId(), lot.currentStepSeq()).ifPresent(s -> {
                m.put("stepCode", s.stepCode());
                m.put("stepName", s.stepName());
                m.put("requiredRecipeCode", s.requiredRecipeCode());
            });
        }
        if (lot.orderId() != null) {
            m.putAll(dao.lotOrderInfo(lot.id()));
        }
        return m;
    }

    public static Map<String, Object> step(RouteStep s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("seq", s.seq());
        m.put("stepCode", s.stepCode());
        m.put("stepName", s.stepName());
        m.put("requiredRecipeCode", s.requiredRecipeCode());
        m.put("waitLimitMinutes", s.waitLimitMinutes());
        return m;
    }
}

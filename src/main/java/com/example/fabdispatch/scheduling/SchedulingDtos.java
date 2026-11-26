package com.example.fabdispatch.scheduling;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * 调度相关请求 DTO 集合。
 */
public final class SchedulingDtos {

    private SchedulingDtos() {
    }

    public record TrialRequest(
            OffsetDateTime asOf,
            String furnaceNo,
            List<String> lotNos,
            // IMMEDIATE（立即开不足满载） / WAIT_COMPATIBLE（截止时间内等兼容批次合炉）
            String mode,
            Integer horizonHours,
            String schedulerNote
    ) {
    }

    public record ConfirmRunSpec(
            String furnaceNo,
            OffsetDateTime plannedStart,
            String recipeCode,
            List<String> lotNos,
            String strategy,
            String note
    ) {
    }

    public record ConfirmRequest(
            // 可引用试排单号；不传 runs 时默认确认该试排的全部建议炉次
            String trialNo,
            List<ConfirmRunSpec> runs,
            String idempotencyKey,
            String note
    ) {
    }

    public record RescheduleRequest(
            OffsetDateTime newPlannedStart,
            String newFurnaceNo,
            // 不传则保持原组成；传入则以新组成为准
            List<String> lotNos,
            String reason
    ) {
    }
}

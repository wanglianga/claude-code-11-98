package com.example.fabdispatch.scheduling;

import com.example.fabdispatch.common.ActorContext;
import com.example.fabdispatch.common.RequireRoles;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@Tag(name = "03-调度：试排/确认/改排/取消")
@RestController
@RequestMapping("/api/scheduling")
public class SchedulingController {

    private final SchedulingService schedulingService;

    public SchedulingController(SchedulingService schedulingService) {
        this.schedulingService = schedulingService;
    }

    @Operation(summary = "试排：输出每炉组成、起止、等待余量与未排入原因（不产生确认炉次）")
    @RequireRoles({"SCHEDULER", "ADMIN"})
    @PostMapping("/trials")
    public Map<String, Object> trial(@RequestBody SchedulingDtos.TrialRequest req) {
        return schedulingService.trial(req, ActorContext.require());
    }

    @Operation(summary = "查看某次试排的完整结果")
    @GetMapping("/trials/{trialNo}")
    public Map<String, Object> getTrial(@PathVariable String trialNo) {
        return schedulingService.getTrial(trialNo);
    }

    @Operation(summary = "确认排程：可直接传 runs，或传 trialNo 确认整份试排；并发争抢由行锁+冲突校验拒绝")
    @RequireRoles({"SCHEDULER", "ADMIN"})
    @PostMapping("/confirmations")
    public Map<String, Object> confirm(@RequestBody SchedulingDtos.ConfirmRequest req) {
        return schedulingService.confirm(req, ActorContext.require());
    }

    @Operation(summary = "人工改排已确认未开工炉次（旧炉次 RESCHEDULED，生成新炉次并留痕）")
    @RequireRoles({"SCHEDULER", "ADMIN"})
    @PostMapping("/runs/{runNo}/reschedule")
    public Map<String, Object> reschedule(@PathVariable String runNo,
                                          @RequestBody SchedulingDtos.RescheduleRequest req) {
        return schedulingService.reschedule(runNo, req, ActorContext.require());
    }

    public record CancelRequest(String reason) {
    }

    @Operation(summary = "取消已确认/已领取但未开工的炉次，释放批次与炉时段")
    @RequireRoles({"SCHEDULER", "ADMIN"})
    @PostMapping("/runs/{runNo}/cancel")
    public Map<String, Object> cancel(@PathVariable String runNo,
                                     @RequestBody(required = false) CancelRequest req) {
        String reason = req == null ? "未填写原因" : req.reason();
        return schedulingService.cancel(runNo, reason, ActorContext.require());
    }

    @Operation(summary = "炉次列表（status=CONFIRMED/CLAIMED/RUNNING/COMPLETED/...，默认全部）")
    @GetMapping("/runs")
    public Object runs(@RequestParam(required = false) String status) {
        return schedulingService.listRuns(status);
    }

    @Operation(summary = "炉次详情（含组成批次与各自等待余量）")
    @GetMapping("/runs/{runNo}")
    public Map<String, Object> run(@PathVariable String runNo) {
        return schedulingService.runDetail(runNo);
    }
}

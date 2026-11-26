package com.example.fabdispatch.quality;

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

import java.util.List;
import java.util.Map;

@Tag(name = "05-质量：冻结/炉内暂停/处置")
@RestController
@RequestMapping("/api/quality")
public class QualityController {

    private final QualityService qualityService;

    public QualityController(QualityService qualityService) {
        this.qualityService = qualityService;
    }

    @Operation(summary = "开工前质量冻结（确认过的炉次在开工时会因资格变化被拒绝）")
    @RequireRoles({"QUALITY", "ADMIN"})
    @PostMapping("/lots/{lotNo}/freeze")
    public Map<String, Object> freeze(@PathVariable String lotNo,
                                      @RequestBody QualityService.FreezeRequest req) {
        return qualityService.freeze(lotNo, req, ActorContext.require());
    }

    @Operation(summary = "运行中暂停：批次保留在炉内，状态 PAUSED_HELD，不可再次派工")
    @RequireRoles({"QUALITY", "ADMIN"})
    @PostMapping("/lots/{lotNo}/pause")
    public Map<String, Object> pause(@PathVariable String lotNo,
                                     @RequestBody QualityService.PauseRequest req) {
        return qualityService.pauseInRun(lotNo, req, ActorContext.require());
    }

    @Operation(summary = "质量处置：RELEASE 放行 / CONCESSION 让步 / REWORK 返工 / SCRAP 报废")
    @RequireRoles({"QUALITY", "ADMIN"})
    @PostMapping("/holds/{holdNo}/disposition")
    public Map<String, Object> disposition(@PathVariable String holdNo,
                                           @RequestBody QualityService.DispositionRequest req) {
        return qualityService.disposition(holdNo, req, ActorContext.require());
    }

    @Operation(summary = "质量单列表（status=OPEN/RESOLVED/ALL，默认 OPEN）")
    @GetMapping("/holds")
    public List<Map<String, Object>> holds(@RequestParam(required = false, defaultValue = "OPEN") String status) {
        return qualityService.holds(status);
    }
}

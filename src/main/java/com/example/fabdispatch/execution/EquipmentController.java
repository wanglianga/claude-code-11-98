package com.example.fabdispatch.execution;

import com.example.fabdispatch.common.ActorContext;
import com.example.fabdispatch.common.RequireRoles;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@Tag(name = "04-设备执行：领取/开工回执/完工回执")
@RestController
@RequestMapping("/api/equipment")
@RequireRoles({"EQUIPMENT", "ADMIN"})
public class EquipmentController {

    private final ExecutionService executionService;

    public EquipmentController(ExecutionService executionService) {
        this.executionService = executionService;
    }

    @Operation(summary = "设备领取已确认炉次（上一炉未完工回执则拒绝，设备不自动腾出）")
    @PostMapping("/runs/{runNo}/claim")
    public Map<String, Object> claim(@PathVariable String runNo,
                                     @RequestBody(required = false) ExecutionService.ClaimRequest req) {
        return executionService.claim(runNo, req, ActorContext.require());
    }

    @Operation(summary = "开工回执；相同 receiptNo 重传幂等返回。确认后资格变化将拒绝旧指令并作废炉次")
    @PostMapping("/runs/{runNo}/start")
    public Map<String, Object> start(@PathVariable String runNo,
                                     @RequestBody ExecutionService.StartRequest req) {
        return executionService.start(runNo, req, ActorContext.require());
    }

    @Operation(summary = "完工回执；相同 receiptNo 重传幂等。推进各批路由/返工履历并释放炉管")
    @PostMapping("/runs/{runNo}/complete")
    public Map<String, Object> complete(@PathVariable String runNo,
                                         @RequestBody ExecutionService.CompleteRequest req) {
        return executionService.complete(runNo, req, ActorContext.require());
    }
}

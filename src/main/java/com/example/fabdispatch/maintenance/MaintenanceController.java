package com.example.fabdispatch.maintenance;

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

@Tag(name = "07-机台维护窗")
@RestController
@RequestMapping("/api/maintenances")
public class MaintenanceController {

    private final MaintenanceService maintenanceService;

    public MaintenanceController(MaintenanceService maintenanceService) {
        this.maintenanceService = maintenanceService;
    }

    @Operation(summary = "维护窗列表（可按 furnaceNo 过滤）")
    @GetMapping
    public List<Map<String, Object>> list(@RequestParam(required = false) String furnaceNo) {
        return maintenanceService.list(furnaceNo);
    }

    @Operation(summary = "新增维护窗（会提升炉管资格版本，试排后新增可阻止旧确认/开工）")
    @RequireRoles({"SCHEDULER", "ADMIN"})
    @PostMapping
    public Map<String, Object> create(@RequestBody MaintenanceService.MaintenanceRequest req) {
        return maintenanceService.create(req, ActorContext.require());
    }

    public record StatusRequest(String status) {
    }

    @Operation(summary = "维护单状态流转：SCHEDULED/IN_PROGRESS/COMPLETED/CANCELLED")
    @RequireRoles({"SCHEDULER", "EQUIPMENT", "ADMIN"})
    @PostMapping("/{maintNo}/status")
    public Map<String, Object> status(@PathVariable String maintNo, @RequestBody StatusRequest req) {
        return maintenanceService.changeStatus(maintNo, req == null ? null : req.status());
    }
}

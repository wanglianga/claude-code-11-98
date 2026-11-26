package com.example.fabdispatch.masterdata;

import com.example.fabdispatch.common.RequireRoles;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@Tag(name = "02-主数据（订单/路线/批次/炉管/配方/设备）")
@RestController
@RequestMapping("/api/master")
public class MasterController {

    private final MasterService masterService;

    public MasterController(MasterService masterService) {
        this.masterService = masterService;
    }

    @Operation(summary = "全部配方")
    @GetMapping("/recipes")
    public List<Map<String, Object>> recipes() {
        return masterService.recipes();
    }

    @Operation(summary = "全部炉管（含支持配方与模拟设备）")
    @GetMapping("/furnaces")
    public List<Map<String, Object>> furnaces() {
        return masterService.furnaces();
    }

    @Operation(summary = "全部设备（模拟操作端）")
    @GetMapping("/equipments")
    public List<Map<String, Object>> equipments() {
        return masterService.equipments();
    }

    @Operation(summary = "查询单个订单基础信息")
    @GetMapping("/orders/{orderNo}")
    public Map<String, Object> order(@PathVariable String orderNo) {
        return masterService.getOrder(orderNo);
    }

    @Operation(summary = "新建订单（可同时给出多道工艺路线工序）")
    @RequireRoles({"SCHEDULER", "ADMIN"})
    @PostMapping("/orders")
    public Map<String, Object> createOrder(@RequestBody @Valid MasterService.CreateOrderRequest req) {
        return masterService.createOrder(req);
    }

    @Operation(summary = "新建批次并自动产生首条工序履历（可传 recipeCode 自动建单工序路线）")
    @RequireRoles({"SCHEDULER", "ADMIN"})
    @PostMapping("/lots")
    public Map<String, Object> createLot(@RequestBody MasterService.CreateLotRequest req) {
        return masterService.createLot(req);
    }

    @Operation(summary = "新建炉管（自动配套模拟设备终端）")
    @RequireRoles({"ADMIN"})
    @PostMapping("/furnaces")
    public Map<String, Object> createFurnace(@RequestBody MasterService.CreateFurnaceRequest req) {
        return masterService.createFurnace(req);
    }
}

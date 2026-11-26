package com.example.fabdispatch.query;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

@Tag(name = "08-查询：批次/履历/订单进度/炉管占用/看板")
@RestController
@RequestMapping("/api")
public class QueryController {

    private final QueryService queryService;

    public QueryController(QueryService queryService) {
        this.queryService = queryService;
    }

    @Operation(summary = "批次列表（可按 dispatchStatus / qualityState 过滤；READY 即可派工）")
    @GetMapping("/lots")
    public List<Map<String, Object>> lots(@RequestParam(required = false) String dispatchStatus,
                                          @RequestParam(required = false) String qualityState) {
        return queryService.lots(dispatchStatus, qualityState);
    }

    @Operation(summary = "批次当前状态与截止时间")
    @GetMapping("/lots/{lotNo}")
    public Map<String, Object> lot(@PathVariable String lotNo) {
        return queryService.lot(lotNo);
    }

    @Operation(summary = "批次工序履历：每次进入工序（含同名返工）一条独立 historyNo")
    @GetMapping("/lots/{lotNo}/history")
    public List<Map<String, Object>> history(@PathVariable String lotNo) {
        return queryService.history(lotNo);
    }

    @Operation(summary = "订单列表与总进度")
    @GetMapping("/orders")
    public List<Map<String, Object>> orders() {
        return queryService.orders();
    }

    @Operation(summary = "订单进度：逐批次完成工序数/百分比/返工次数")
    @GetMapping("/orders/{orderNo}/progress")
    public Map<String, Object> orderProgress(@PathVariable String orderNo) {
        return queryService.orderProgress(orderNo);
    }

    @Operation(summary = "全部炉管占用（活跃炉次 + 维护窗 + occupiedNow 未完工不释放）")
    @GetMapping("/furnaces/occupancy")
    public List<Map<String, Object>> occupancyAll(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime to) {
        return queryService.occupancyAll(from, to);
    }

    @Operation(summary = "单炉管占用时间线")
    @GetMapping("/furnaces/{furnaceNo}/occupancy")
    public Map<String, Object> occupancy(
            @PathVariable String furnaceNo,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime to) {
        return queryService.occupancy(furnaceNo, from, to);
    }

    @Operation(summary = "调度看板：各状态批次/炉次计数、未结待办、占用炉管")
    @GetMapping("/dashboard")
    public Map<String, Object> dashboard() {
        return queryService.dashboard();
    }
}

package com.ai.daily.controller;

import com.ai.daily.dto.Result;
import com.ai.daily.security.SecurityUtils;
import com.ai.daily.service.AiUsageTracker;
import com.ai.daily.warehouse.WarehouseHealthService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 管理员零外呼数据仓健康度、风控冷却与 AI 用量成本监控接口。
 */
@RestController
@RequestMapping("/api/admin")
public class WarehouseHealthController {

    private final WarehouseHealthService warehouseHealthService;
    private final AiUsageTracker aiUsageTracker;

    public WarehouseHealthController(WarehouseHealthService warehouseHealthService) {
        this(warehouseHealthService, null);
    }

    @Autowired
    public WarehouseHealthController(
            WarehouseHealthService warehouseHealthService,
            AiUsageTracker aiUsageTracker) {
        this.warehouseHealthService = warehouseHealthService;
        this.aiUsageTracker = aiUsageTracker;
    }

    @GetMapping("/warehouse-health")
    public Result<WarehouseHealthService.HealthSummary> health() {
        if (!SecurityUtils.isAdmin()) {
            return Result.error(403, "仅管理员可查看数据仓健康状态");
        }
        return Result.ok(warehouseHealthService.summarize());
    }

    @GetMapping("/ai-usage")
    public Result<AiUsageTracker.UsageReport> aiUsage(
            @RequestParam(name = "days", defaultValue = "7") int days) {
        if (!SecurityUtils.isAdmin()) {
            return Result.error(403, "仅管理员可查看 AI 用量与成本统计");
        }
        if (aiUsageTracker == null) {
            return Result.error(503, "AI 用量统计组件未就绪");
        }
        return Result.ok(aiUsageTracker.summarize(days));
    }
}

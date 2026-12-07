package com.ai.daily.controller;

import com.ai.daily.dto.Result;
import com.ai.daily.security.SecurityUtils;
import com.ai.daily.warehouse.WarehouseHealthService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 管理员零外呼数据仓健康度与风控冷却监控接口。
 */
@RestController
@RequestMapping("/api/admin")
@RequiredArgsConstructor
public class WarehouseHealthController {

    private final WarehouseHealthService warehouseHealthService;

    @GetMapping("/warehouse-health")
    public Result<WarehouseHealthService.HealthSummary> health() {
        if (!SecurityUtils.isAdmin()) {
            return Result.error(403, "仅管理员可查看数据仓健康状态");
        }
        return Result.ok(warehouseHealthService.summarize());
    }
}

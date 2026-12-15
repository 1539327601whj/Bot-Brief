package com.ai.daily.config;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 启动时自动幂等检查并补建成交与资金流账本三张表（{@code market_flow_daily}、
 * {@code etf_share_flow_daily}、{@code market_sector_flow_daily}）。
 */
@Slf4j
@Component
@Order(-5)
@RequiredArgsConstructor
public class MarketFlowSchemaRepairRunner implements ApplicationRunner {

    private final JdbcTemplate jdbcTemplate;

    @Override
    public void run(ApplicationArguments args) {
        try {
            List<String> existing = jdbcTemplate.queryForList(
                    "SELECT TABLE_NAME FROM information_schema.TABLES "
                            + "WHERE TABLE_SCHEMA = DATABASE() "
                            + "AND TABLE_NAME IN ('market_flow_daily','etf_share_flow_daily','market_sector_flow_daily')",
                    String.class);
            List<String> missing = MarketFlowSchemaRepair.missingTables(existing);
            for (String table : missing) {
                log.warn("补建成交与资金流账本表: {}", table);
                jdbcTemplate.execute(MarketFlowSchemaRepair.createSql(table));
            }
            if (!missing.isEmpty()) {
                log.info("成交与资金流账本表已补齐 {}", missing);
            }
        } catch (Exception e) {
            log.warn("成交与资金流账本表自愈检查异常（不阻断启动）: {}", e.getMessage());
        }
    }
}

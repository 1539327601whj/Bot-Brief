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
 * 启动时自动幂等检查并补建 {@code quant_strategy} 与 {@code quant_backtest_run} 表。
 */
@Slf4j
@Component
@Order(-5)
@RequiredArgsConstructor
public class BacktestSchemaRepairRunner implements ApplicationRunner {

    private final JdbcTemplate jdbcTemplate;

    @Override
    public void run(ApplicationArguments args) {
        List<String> existing = jdbcTemplate.queryForList(
                "SELECT TABLE_NAME FROM information_schema.TABLES "
                        + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME IN ('quant_strategy','quant_backtest_run')",
                String.class);
        List<String> missing = BacktestSchemaRepair.missingTables(existing);
        for (String table : missing) {
            log.warn("补建 ETF 量化策略回测表: {}", table);
            jdbcTemplate.execute(BacktestSchemaRepair.createSql(table));
        }
        if (!missing.isEmpty()) {
            log.info("ETF 量化策略回测表已补齐 {}", missing);
        }
    }
}

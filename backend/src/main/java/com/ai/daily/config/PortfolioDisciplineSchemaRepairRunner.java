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
 * 启动时自动幂等检查并补建 V33 个人实盘交易纪律与已实现盈亏账本表。
 */
@Slf4j
@Component
@Order(-2)
@RequiredArgsConstructor
public class PortfolioDisciplineSchemaRepairRunner implements ApplicationRunner {

    private final JdbcTemplate jdbcTemplate;

    @Override
    public void run(ApplicationArguments args) {
        List<String> existing = jdbcTemplate.queryForList(
                "SELECT TABLE_NAME FROM information_schema.TABLES "
                        + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME IN "
                        + "('user_portfolio_holding_plan','user_portfolio_cashflow_ledger')",
                String.class);
        List<String> missing = PortfolioDisciplineSchemaRepair.missingTables(existing);
        for (String table : missing) {
            log.warn("补建 V33 实盘交易纪律/账本表: {}", table);
            jdbcTemplate.execute(PortfolioDisciplineSchemaRepair.createSql(table));
        }
        if (!missing.isEmpty()) {
            log.info("V33 实盘交易纪律/账本表已补齐 {}", missing);
        }
    }
}

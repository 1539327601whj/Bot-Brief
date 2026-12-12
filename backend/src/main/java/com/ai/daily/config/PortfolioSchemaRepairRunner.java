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
 * 启动时自动幂等检查并补建个人持仓监控三张表：
 * {@code user_portfolio_account}、{@code user_portfolio_holding}、{@code user_portfolio_sync_log}。
 */
@Slf4j
@Component
@Order(-5)
@RequiredArgsConstructor
public class PortfolioSchemaRepairRunner implements ApplicationRunner {

    private final JdbcTemplate jdbcTemplate;

    @Override
    public void run(ApplicationArguments args) {
        List<String> existing = jdbcTemplate.queryForList(
                "SELECT TABLE_NAME FROM information_schema.TABLES "
                        + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME IN "
                        + "('user_portfolio_account','user_portfolio_holding','user_portfolio_sync_log','user_portfolio_briefing',"
                        + "'user_portfolio_daily_snapshot','user_portfolio_trade_log','user_portfolio_price_alert')",
                String.class);
        List<String> missing = PortfolioSchemaRepair.missingTables(existing);
        for (String table : missing) {
            log.warn("补建个人持仓监控表: {}", table);
            jdbcTemplate.execute(PortfolioSchemaRepair.createSql(table));
        }
        if (!missing.isEmpty()) {
            log.info("个人持仓监控表已补齐 {}", missing);
        }
    }
}

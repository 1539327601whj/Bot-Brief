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
 * 启动时自动幂等检查并补建 V24 投研闭环增强表（自选云端观察池、巨潮官方公告库、模拟盘样本外净值账本、自定义关键词雷达）
 * 及 {@code user_portfolio_account} 夜间免打扰增量列（ADR-034）。
 */
@Slf4j
@Component
@Order(-3)
@RequiredArgsConstructor
public class InvestClosedLoopSchemaRepairRunner implements ApplicationRunner {

    private final JdbcTemplate jdbcTemplate;

    @Override
    public void run(ApplicationArguments args) {
        List<String> existing = jdbcTemplate.queryForList(
                "SELECT TABLE_NAME FROM information_schema.TABLES "
                        + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME IN "
                        + "('user_watchlist_item','market_cninfo_announcement','quant_paper_nav_daily','user_news_keyword_watch')",
                String.class);
        List<String> missing = InvestClosedLoopSchemaRepair.missingTables(existing);
        for (String table : missing) {
            log.warn("补建 V24 投研闭环表: {}", table);
            jdbcTemplate.execute(InvestClosedLoopSchemaRepair.createSql(table));
        }

        List<String> accCols = jdbcTemplate.queryForList(
                "SELECT COLUMN_NAME FROM information_schema.COLUMNS "
                        + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'user_portfolio_account'",
                String.class);
        if (!accCols.isEmpty()) {
            List<String> missingCols = InvestClosedLoopSchemaRepair.missingAccountColumns(accCols);
            for (String col : missingCols) {
                log.warn("补建 user_portfolio_account 免打扰列: {}", col);
                jdbcTemplate.execute(InvestClosedLoopSchemaRepair.addAccountColumnSql(col));
            }
        }
        if (!missing.isEmpty()) {
            log.info("V24 投研闭环表结构已补齐 {}", missing);
        }
    }
}

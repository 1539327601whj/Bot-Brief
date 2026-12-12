package com.ai.daily.config;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class PortfolioSchemaRepairTest {

    @Test
    void detectsMissingTablesCaseInsensitivelyAndProvidesCreateSql() {
        assertThat(PortfolioSchemaRepair.requiredTables())
                .containsExactly("user_portfolio_account", "user_portfolio_holding",
                        "user_portfolio_sync_log", "user_portfolio_briefing",
                        "user_portfolio_daily_snapshot", "user_portfolio_trade_log",
                        "user_portfolio_price_alert");

        assertThat(PortfolioSchemaRepair.missingTables(List.of("USER_PORTFOLIO_ACCOUNT")))
                .containsExactly("user_portfolio_holding", "user_portfolio_sync_log",
                        "user_portfolio_briefing", "user_portfolio_daily_snapshot",
                        "user_portfolio_trade_log", "user_portfolio_price_alert");

        assertThat(PortfolioSchemaRepair.missingTables(PortfolioSchemaRepair.requiredTables()))
                .isEmpty();

        for (String table : PortfolioSchemaRepair.requiredTables()) {
            assertThat(PortfolioSchemaRepair.createSql(table))
                    .containsIgnoringCase("CREATE TABLE IF NOT EXISTS " + table);
        }
    }
}

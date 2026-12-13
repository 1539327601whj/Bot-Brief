package com.ai.daily.config;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class InvestClosedLoopSchemaRepairTest {

    @Test
    void detectsMissingTablesAndAccountColumnsCaseInsensitively() {
        assertThat(InvestClosedLoopSchemaRepair.requiredTables())
                .containsExactly(
                        "user_watchlist_item",
                        "market_cninfo_announcement",
                        "quant_paper_nav_daily",
                        "user_news_keyword_watch");

        assertThat(InvestClosedLoopSchemaRepair.missingTables(List.of("USER_WATCHLIST_ITEM")))
                .containsExactly("market_cninfo_announcement", "quant_paper_nav_daily", "user_news_keyword_watch");
        assertThat(InvestClosedLoopSchemaRepair.missingTables(InvestClosedLoopSchemaRepair.requiredTables()))
                .isEmpty();

        assertThat(InvestClosedLoopSchemaRepair.missingAccountColumns(List.of("QUIET_HOURS_ENABLED")))
                .containsExactly("quiet_start_hour", "quiet_end_hour");
        assertThat(InvestClosedLoopSchemaRepair.missingAccountColumns(
                List.of("quiet_hours_enabled", "quiet_start_hour", "quiet_end_hour")))
                .isEmpty();
    }

    @Test
    void createSqlMatchesV24MigrationFile() throws Exception {
        String migration = Files.readString(Path.of("sql/V24__invest_closed_loop_upgrade.sql"));
        for (String table : InvestClosedLoopSchemaRepair.requiredTables()) {
            String ddl = InvestClosedLoopSchemaRepair.createSql(table).trim();
            assertThat(ddl).startsWith("CREATE TABLE IF NOT EXISTS " + table);
            assertThat(migration).contains(ddl);
        }
    }
}

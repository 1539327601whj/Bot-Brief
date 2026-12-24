package com.ai.daily.config;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 市场行情全历史前复权日 K 持久化表自愈与 V30 / init.sql 一致性校验（ADR-041）。
 */
class MarketQuotesSchemaRepairTest {

    @Test
    void detectsMissingTablesAndGeneratesExpectedDdl() {
        assertThat(MarketQuotesSchemaRepair.missingTables(List.of()))
                .containsExactly(MarketQuotesSchemaRepair.TABLE_KLINE_DAILY);
        assertThat(MarketQuotesSchemaRepair.missingTables(List.of("MARKET_QUOTES_KLINE_DAILY")))
                .isEmpty();
        assertThat(MarketQuotesSchemaRepair.missingTables(MarketQuotesSchemaRepair.allTables()))
                .isEmpty();
    }

    @Test
    void createSqlMatchesV30MigrationAndInitSql() throws Exception {
        String v30 = Files.readString(Path.of("sql", "V30__market_quotes_kline_daily.sql"), StandardCharsets.UTF_8)
                .replace("\r\n", "\n");
        String init = Files.readString(Path.of("sql", "init.sql"), StandardCharsets.UTF_8)
                .replace("\r\n", "\n");
        for (String table : MarketQuotesSchemaRepair.allTables()) {
            String ddl = MarketQuotesSchemaRepair.createSql(table).trim().replace("\r\n", "\n");
            assertThat(v30).contains(ddl);
            assertThat(init).contains(ddl);
        }
    }
}

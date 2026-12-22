package com.ai.daily.config;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 盘前 ETF 作战简报表结构自愈与 V27 / init.sql 一致性校验。
 */
class PreMarketSchemaRepairTest {

    @Test
    void detectsMissingTablesAndGeneratesExpectedDdl() {
        assertThat(PreMarketSchemaRepair.missingTables(List.of()))
                .containsExactly(PreMarketSchemaRepair.TABLE_BRIEFING, PreMarketSchemaRepair.TABLE_PICK_TRACK);
        assertThat(PreMarketSchemaRepair.missingTables(List.of("PRE_MARKET_ETF_BRIEFING")))
                .containsExactly(PreMarketSchemaRepair.TABLE_PICK_TRACK);
        assertThat(PreMarketSchemaRepair.missingTables(PreMarketSchemaRepair.allTables())).isEmpty();
    }

    @Test
    void createSqlMatchesV27MigrationAndInitSql() throws Exception {
        String v27 = Files.readString(Path.of("sql", "V27__pre_market_etf_briefing.sql"), StandardCharsets.UTF_8)
                .replace("\r\n", "\n");
        String init = Files.readString(Path.of("sql", "init.sql"), StandardCharsets.UTF_8)
                .replace("\r\n", "\n");
        for (String table : PreMarketSchemaRepair.allTables()) {
            String ddl = PreMarketSchemaRepair.createSql(table).trim().replace("\r\n", "\n");
            assertThat(v27).contains(ddl);
            assertThat(init).contains(ddl);
        }
    }
}

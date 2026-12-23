package com.ai.daily.config;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 盘中实时作战简报表结构自愈与 V29 / init.sql 一致性校验（ADR-041）。
 */
class IntradaySchemaRepairTest {

    @Test
    void detectsMissingTablesCorrectly() {
        assertThat(IntradaySchemaRepair.missingTables(List.of()))
                .containsExactly(IntradaySchemaRepair.TABLE_INTRADAY_BRIEFING);
        assertThat(IntradaySchemaRepair.missingTables(List.of("INTRADAY_ETF_BRIEFING"))).isEmpty();
        assertThat(IntradaySchemaRepair.missingTables(IntradaySchemaRepair.allTables())).isEmpty();
    }

    @Test
    void createSqlMatchesV29AndInitSql() throws Exception {
        String v29 = Files.readString(Path.of("sql", "V29__intraday_etf_briefing.sql"), StandardCharsets.UTF_8)
                .replace("\r\n", "\n");
        String init = Files.readString(Path.of("sql", "init.sql"), StandardCharsets.UTF_8)
                .replace("\r\n", "\n");
        for (String table : IntradaySchemaRepair.allTables()) {
            String ddl = IntradaySchemaRepair.createSql(table).trim().replace("\r\n", "\n");
            assertThat(v29).contains(ddl);
            assertThat(init).contains(ddl);
        }
    }
}

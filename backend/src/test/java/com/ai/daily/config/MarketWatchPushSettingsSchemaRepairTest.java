package com.ai.daily.config;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 市场观察推送开关表自愈与 V32 / init.sql DDL 一致性校验。
 */
class MarketWatchPushSettingsSchemaRepairTest {

    @Test
    void detectsMissingTablesCaseInsensitively() {
        assertThat(MarketWatchPushSettingsSchemaRepair.missingTables(List.of()))
                .containsExactly(MarketWatchPushSettingsSchemaRepair.TABLE_PUSH_SETTINGS);
        assertThat(MarketWatchPushSettingsSchemaRepair.missingTables(List.of("MARKET_WATCH_PUSH_SETTINGS")))
                .isEmpty();
        assertThat(MarketWatchPushSettingsSchemaRepair.missingTables(MarketWatchPushSettingsSchemaRepair.allTables()))
                .isEmpty();
    }

    @Test
    void createSqlMatchesV32AndInitSql() throws Exception {
        String v32 = Files.readString(Path.of("sql", "V32__market_watch_push_settings.sql"), StandardCharsets.UTF_8)
                .replace("\r\n", "\n");
        String init = Files.readString(Path.of("sql", "init.sql"), StandardCharsets.UTF_8)
                .replace("\r\n", "\n");
        for (String table : MarketWatchPushSettingsSchemaRepair.allTables()) {
            String ddl = MarketWatchPushSettingsSchemaRepair.createSql(table).trim().replace("\r\n", "\n");
            assertThat(v32).contains(ddl);
            assertThat(init).contains(ddl);
        }
    }
}

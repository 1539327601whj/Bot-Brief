package com.ai.daily.config;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class BacktestSchemaRepairTest {

    @Test
    void detectsMissingTablesCaseInsensitively() {
        assertThat(BacktestSchemaRepair.requiredTables())
                .containsExactly("quant_strategy", "quant_backtest_run");
        assertThat(BacktestSchemaRepair.missingTables(List.of("QUANT_STRATEGY")))
                .containsExactly("quant_backtest_run");
        assertThat(BacktestSchemaRepair.missingTables(List.of("quant_strategy", "quant_backtest_run")))
                .isEmpty();
    }

    @Test
    void createSqlMatchesV17MigrationFile() throws Exception {
        String migration = Files.readString(Path.of("sql/V17__etf_strategy_backtest.sql"));
        for (String table : BacktestSchemaRepair.requiredTables()) {
            String ddl = BacktestSchemaRepair.createSql(table).trim();
            assertThat(ddl).startsWith("CREATE TABLE IF NOT EXISTS " + table);
            assertThat(migration).contains(ddl);
        }
    }
}

package com.ai.daily.config;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 全球跨市场风向历史日 K 表结构自愈与 V28 / init.sql 一致性校验。
 */
class GlobalBenchmarkSchemaRepairTest {

    @Test
    void detectsMissingTablesAndGeneratesExpectedDdl() {
        assertThat(GlobalBenchmarkSchemaRepair.missingTables(List.of()))
                .containsExactly(GlobalBenchmarkSchemaRepair.TABLE_DAILY);
        assertThat(GlobalBenchmarkSchemaRepair.missingTables(List.of("GLOBAL_BENCHMARK_DAILY")))
                .isEmpty();
        assertThat(GlobalBenchmarkSchemaRepair.missingTables(GlobalBenchmarkSchemaRepair.allTables()))
                .isEmpty();
    }

    @Test
    void createSqlMatchesV28MigrationAndInitSql() throws Exception {
        String v28 = Files.readString(Path.of("sql", "V28__global_benchmark_kline.sql"), StandardCharsets.UTF_8)
                .replace("\r\n", "\n");
        String init = Files.readString(Path.of("sql", "init.sql"), StandardCharsets.UTF_8)
                .replace("\r\n", "\n");
        for (String table : GlobalBenchmarkSchemaRepair.allTables()) {
            String ddl = GlobalBenchmarkSchemaRepair.createSql(table).trim().replace("\r\n", "\n");
            assertThat(v28).contains(ddl);
            assertThat(init).contains(ddl);
        }
    }
}

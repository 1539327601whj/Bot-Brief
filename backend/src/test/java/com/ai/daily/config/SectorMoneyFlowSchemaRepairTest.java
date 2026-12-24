package com.ai.daily.config;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 行业板块每日资金流向表自愈与 V31 / init.sql DDL 一致性校验。
 */
class SectorMoneyFlowSchemaRepairTest {

    @Test
    void detectsMissingTablesCaseInsensitively() {
        assertThat(SectorMoneyFlowSchemaRepair.missingTables(List.of()))
                .containsExactly(SectorMoneyFlowSchemaRepair.TABLE_SECTOR_MONEYFLOW);
        assertThat(SectorMoneyFlowSchemaRepair.missingTables(List.of("MARKET_SECTOR_MONEYFLOW_DAILY")))
                .isEmpty();
        assertThat(SectorMoneyFlowSchemaRepair.missingTables(SectorMoneyFlowSchemaRepair.allTables()))
                .isEmpty();
    }

    @Test
    void createSqlMatchesV31AndInitSql() throws Exception {
        String v31 = Files.readString(Path.of("sql", "V31__sector_moneyflow_daily.sql"), StandardCharsets.UTF_8)
                .replace("\r\n", "\n");
        String init = Files.readString(Path.of("sql", "init.sql"), StandardCharsets.UTF_8)
                .replace("\r\n", "\n");
        for (String table : SectorMoneyFlowSchemaRepair.allTables()) {
            String ddl = SectorMoneyFlowSchemaRepair.createSql(table).trim().replace("\r\n", "\n");
            assertThat(v31).contains(ddl);
            assertThat(init).contains(ddl);
        }
    }
}

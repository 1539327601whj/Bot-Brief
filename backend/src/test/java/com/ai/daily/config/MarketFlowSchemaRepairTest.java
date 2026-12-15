package com.ai.daily.config;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MarketFlowSchemaRepairTest {

    @Test
    void detectsMissingTablesCaseInsensitivelyAndProvidesIdempotentDdl() {
        assertThat(MarketFlowSchemaRepair.missingTables(List.of()))
                .containsExactly(
                        MarketFlowSchemaRepair.TABLE_MARKET_FLOW_DAILY,
                        MarketFlowSchemaRepair.TABLE_ETF_SHARE_FLOW_DAILY,
                        MarketFlowSchemaRepair.TABLE_MARKET_SECTOR_FLOW_DAILY
                );

        assertThat(MarketFlowSchemaRepair.missingTables(List.of("MARKET_FLOW_DAILY", "etf_share_flow_daily")))
                .containsExactly(MarketFlowSchemaRepair.TABLE_MARKET_SECTOR_FLOW_DAILY);

        assertThat(MarketFlowSchemaRepair.missingTables(MarketFlowSchemaRepair.allTables())).isEmpty();

        for (String table : MarketFlowSchemaRepair.allTables()) {
            String ddl = MarketFlowSchemaRepair.createSql(table);
            assertThat(ddl).contains("CREATE TABLE IF NOT EXISTS " + table);
        }

        assertThatThrownBy(() -> MarketFlowSchemaRepair.createSql("unknown_table"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}

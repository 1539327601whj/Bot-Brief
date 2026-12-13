package com.ai.daily.config;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NewsRadarSchemaRepairTest {

    @Test
    void detectsMissingTableAndProvidesIdempotentDdl() {
        assertEquals(List.of("market_news_item", "macro_calendar_event"), NewsRadarSchemaRepair.missingTables(List.of()));
        assertTrue(NewsRadarSchemaRepair.missingTables(List.of("MARKET_NEWS_ITEM", "MACRO_CALENDAR_EVENT")).isEmpty());
        String ddl = NewsRadarSchemaRepair.createSql("market_news_item");
        assertTrue(ddl.contains("CREATE TABLE IF NOT EXISTS market_news_item"));
        assertTrue(ddl.contains("uk_market_news_fingerprint"));

        String calDdl = NewsRadarSchemaRepair.createSql("macro_calendar_event");
        assertTrue(calDdl.contains("CREATE TABLE IF NOT EXISTS macro_calendar_event"));
        assertTrue(calDdl.contains("uk_macro_cal_event_key"));
        assertTrue(calDdl.contains("etf_impacts_json"));
    }
}

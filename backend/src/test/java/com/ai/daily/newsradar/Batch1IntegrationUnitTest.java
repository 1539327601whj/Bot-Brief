package com.ai.daily.newsradar;

import com.ai.daily.screener.ChinaTradingCalendar;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Batch1IntegrationUnitTest {

    @Test
    void chinaTradingCalendarDetectsWeekendsAndStatutoryHolidays() {
        assertFalse(ChinaTradingCalendar.isTradingDay(LocalDate.of(2026, 12, 12))); // 周六
        assertFalse(ChinaTradingCalendar.isTradingDay(LocalDate.of(2026, 10, 1)));  // 国庆
        assertFalse(ChinaTradingCalendar.isTradingDay(LocalDate.of(2026, 2, 18)));  // 春节
        assertTrue(ChinaTradingCalendar.isTradingDay(LocalDate.of(2026, 12, 14)));  // 正常周一
        assertNotNull(ChinaTradingCalendar.nonTradingReason(LocalDate.of(2026, 10, 1)));
        assertEquals(LocalDate.of(2026, 12, 11), ChinaTradingCalendar.previousTradingDay(LocalDate.of(2026, 12, 14)));
    }

    @Test
    void macroCalendarParsesWscnPayloadAndMapsAffectedEtfs() {
        String sample = """
                {"code":20000,"data":{"items":[
                  {"id":101,"public_date":1797246000,"country":"美国","country_id":"US",
                   "title":"美国11月CPI年率","importance":4,"forecast":"2.7%","previous":"2.6%","unit":"%","actual":"",
                   "foresight":"<p>前瞻：通胀数据将影响美联储降息预期。</p>"},
                  {"id":102,"public_date":1797250000,"country":"瑞士","country_id":"CH",
                   "title":"瑞士小型情绪调查","importance":1,"forecast":"","previous":"","unit":"","actual":"","foresight":""}
                ]}}
                """;
        var events = MacroCalendarService.parseWscnCalendarJson(sample);
        assertEquals(1, events.size());
        assertEquals("美国11月CPI年率", events.get(0).title());
        assertTrue(events.get(0).affectedCodes().contains("518880"));
        assertTrue(events.get(0).affectedCodes().contains("513100"));
        assertFalse(events.get(0).foresight().contains("<p>"));
    }

    @Test
    void aiRefinerParsesStructuredJsonAndFiltersInvalidCodes() {
        String reply = """
                {"items":[
                  {"id":88,"polarity":"MIXED","validityHours":72,
                   "note":"降准释放流动性利好蓝筹与券商，但汇率承压对海外资产略有扰动",
                   "impacts":[
                     {"code":"510300","direction":"BULLISH","reason":"流动性改善直接提振权重蓝筹"},
                     {"code":"999999","direction":"BULLISH","reason":"不存在代码应被忽略"}
                   ]}
                ]}
                """;
        var parsed = NewsRadarAiRefiner.parseAiJson(reply);
        assertEquals(1, parsed.size());
        assertTrue(parsed.containsKey(88L));
    }

    @Test
    void schemaRepairDetectsV21ExtraColumns() {
        List<String> missing = com.ai.daily.config.NewsRadarSchemaRepair.missingColumns(List.of("id", "title", "ai_refined"));
        assertTrue(missing.contains("ai_note"));
        assertTrue(missing.contains("stock_codes"));
        assertTrue(missing.contains("t1_return_pct"));
        assertFalse(missing.contains("ai_refined"));
    }
}

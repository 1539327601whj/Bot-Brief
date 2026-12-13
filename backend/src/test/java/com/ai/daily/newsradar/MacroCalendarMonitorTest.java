package com.ai.daily.newsradar;

import com.ai.daily.newsradar.MacroCalendarRepository.StoredCalendarRow;
import com.ai.daily.newsradar.MacroCalendarRuleEngine.EvaluatedOutcome;
import com.ai.daily.newsradar.MacroCalendarRuleEngine.EvidenceNews;
import com.ai.daily.newsradar.NewsRadarDTO.ImpactTarget;
import com.ai.daily.newsradar.NewsRadarDTO.MacroCalendarResponse;
import com.ai.daily.newsradar.NewsRadarDTO.OccurredCalendarEvent;
import com.ai.daily.screener.ScreenerCache;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MacroCalendarMonitorTest {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    @Test
    void upcomingEventsStrictlyExcludesAlreadyOccurredAndPublishedEvents() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 13, 14, 0);
        Clock fixedClock = Clock.fixed(now.atZone(SHANGHAI).toInstant(), SHANGHAI);

        long pastEpoch = now.minusMinutes(30).atZone(SHANGHAI).toEpochSecond();
        long futureEpoch = now.plusHours(12).atZone(SHANGHAI).toEpochSecond();
        long earlyPublishedEpoch = now.plusHours(2).atZone(SHANGHAI).toEpochSecond();

        String payload = """
                {"code":20000,"data":{"items":[
                  {"id":1,"public_date":%d,"country":"美国","country_id":"US","calendar_type":"FD",
                   "title":"美国11月CPI同比","importance":4,"actual":"3.7","forecast":"3.7","previous":"4.0","unit":"%%","foresight":""},
                  {"id":2,"public_date":%d,"country":"中国","country_id":"CH","calendar_type":"FD",
                   "title":"中国11月M2同比","importance":4,"actual":"7.5","forecast":"7.2","previous":"7.1","unit":"%%","foresight":""},
                  {"id":3,"public_date":%d,"country":"美国","country_id":"US","calendar_type":"FE",
                   "title":"2026年迈阿密G20领导人峰会","importance":4,"actual":"","forecast":"","previous":"","unit":"","foresight":"前瞻"}
                ]}}
                """.formatted(pastEpoch, earlyPublishedEpoch, futureEpoch);

        RestTemplate rt = mock(RestTemplate.class);
        when(rt.exchange(any(), eq(HttpMethod.GET), any(), eq(byte[].class)))
                .thenReturn(ResponseEntity.ok(payload.getBytes(StandardCharsets.UTF_8)));

        ScreenerCache cache = new ScreenerCache(15, 20, 60, 10);
        MacroCalendarService svc = new MacroCalendarService(rt, cache, null, fixedClock);
        MacroCalendarResponse resp = svc.upcomingEvents(7, Map.of("518880", "黄金ETF"));

        assertEquals(1, resp.events().size(), "事前预警必须严格仅展示未来且未公布的事件");
        assertEquals("2026年迈阿密G20领导人峰会", resp.events().get(0).title());
        assertEquals(2, resp.occurredCount(), "已过时或已公布事件应计入已发生监督计数");
        assertTrue(resp.events().get(0).hitsUserHolding());
    }

    @Test
    void numericMacroDataProducesClearStockPolarityAndBullishBearishEtfs() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 13, 14, 0);

        // 1. 美联储如期加息 25bp（actual > previous）-> 利空股市 + 明确利空海外与黄金 ETF
        StoredCalendarRow fedHike = baseRow(
                "wscn:1001", "FD", now.minusDays(3), "美国", "US",
                "FOMC利率决策(上限)", 4, "4.25", "4.25", "4.00", "%", "");
        EvaluatedOutcome hikeOut = MacroCalendarRuleEngine.evaluateOccurredEvent(fedHike, List.of(), now);
        assertEquals(MacroCalendarRepository.STATUS_SETTLED, hikeOut.monitorStatus());
        assertEquals(NewsRadarDTO.POLARITY_BEARISH, hikeOut.stockPolarity());
        assertEquals("利空股市", hikeOut.stockPolarityLabel());
        assertTrue(hikeOut.resultSummary().contains("4.25%"));
        assertTrue(hikeOut.etfImpacts().stream().anyMatch(i -> "513100".equals(i.code()) && "BEARISH".equals(i.direction())));
        assertTrue(hikeOut.etfImpacts().stream().anyMatch(i -> "518880".equals(i.code()) && "BEARISH".equals(i.direction())));

        // 2. 中国 LPR 调降（actual < previous）-> 利好股市 + 同时拆出利好宽基/券商/地产 ETF 与利空银行净息差 ETF
        StoredCalendarRow cnCut = baseRow(
                "wscn:1002", "FD", now.minusDays(2), "中国", "CH",
                "1年期贷款市场报价利率(LPR)", 4, "3.00", "3.00", "3.10", "%", "");
        EvaluatedOutcome cutOut = MacroCalendarRuleEngine.evaluateOccurredEvent(cnCut, List.of(), now);
        assertEquals(MacroCalendarRepository.STATUS_SETTLED, cutOut.monitorStatus());
        assertEquals(NewsRadarDTO.POLARITY_BULLISH, cutOut.stockPolarity());
        assertTrue(cutOut.etfImpacts().stream().anyMatch(i -> "510300".equals(i.code()) && "BULLISH".equals(i.direction())));
        assertTrue(cutOut.etfImpacts().stream().anyMatch(i -> "512000".equals(i.code()) && "BULLISH".equals(i.direction())));
        assertTrue(cutOut.etfImpacts().stream().anyMatch(i -> "159253".equals(i.code()) && "BEARISH".equals(i.direction())));

        // 3. 尚未公布实际值且无佐证快讯 -> 诚实标记 PENDING_RESULT，不编造结果
        StoredCalendarRow pendingM2 = baseRow(
                "wscn:1003", "FD", now.minusDays(1), "中国", "CH",
                "11月M2货币供应同比", 3, "", "", "7.1", "%", "");
        EvaluatedOutcome pendOut = MacroCalendarRuleEngine.evaluateOccurredEvent(pendingM2, List.of(), now);
        assertEquals(MacroCalendarRepository.STATUS_PENDING_RESULT, pendOut.monitorStatus());
        assertEquals("待出结果", pendOut.stockPolarityLabel());
        assertTrue(pendOut.etfImpacts().isEmpty());
    }

    @Test
    void majorEventWithEvidenceAndPostForesightPartitionsBullishAndBearishEtfs() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 13, 14, 0);
        StoredCalendarRow cecc = baseRow(
                "wscn:15966", "FE", now.minusDays(4), "中国", "CH",
                "中央经济工作会议在北京举行", 4, "", "", "", "",
                "前瞻 | 据新华社12月10日报道，中央经济工作会议12月9日至10日在北京举行，会议提出实施更加积极有效的财政政策、适度宽松的货币政策，把扩大内需战略摆在突出位置，努力稳住房地产市场。");

        EvaluatedOutcome out = MacroCalendarRuleEngine.evaluateOccurredEvent(cecc, List.of(), now);
        assertEquals(MacroCalendarRepository.STATUS_SETTLED, out.monitorStatus());
        assertEquals(NewsRadarDTO.POLARITY_BULLISH, out.stockPolarity());
        assertFalse(NewsRadarRuleEngine.containsBannedAdviceWord(out.resultSummary()));
        assertFalse(NewsRadarRuleEngine.containsBannedAdviceWord(out.stockImpactReason()));

        StoredCalendarRow settledRow = new StoredCalendarRow(
                9L, cecc.eventKey(), "15966", "FE", cecc.eventTime(), cecc.eventDate(),
                cecc.country(), cecc.countryCode(), cecc.title(), cecc.importance(),
                "", "", "", "", cecc.foresight(),
                out.monitorStatus(), out.resultSummary(), out.resultSource(), out.resultUrl(), out.relatedNews(),
                out.stockPolarity(), out.stockPolarityLabel(), out.stockImpactReason(), out.etfImpacts(),
                List.of("510300", "159672"), false, now, now);

        OccurredCalendarEvent view = MacroCalendarRuleEngine.toOccurredView(
                settledRow, now, Map.of("510300", "沪深300ETF", "513180", "恒生科技ETF"));
        assertTrue(view.hitsUserHolding());
        assertTrue(view.matchedHoldingNames().contains("沪深300ETF"));
        assertFalse(view.bullishEtfs().isEmpty());
        assertTrue(view.bullishEtfs().stream().anyMatch(e -> "510300".equals(e.code())));
        assertTrue(view.bullishEtfs().stream().anyMatch(e -> "159672".equals(e.code())));
    }

    @Test
    void parsesWscnArticleSearchWithinTimeWindowAndAiVerdictJson() {
        LocalDateTime eventTime = LocalDateTime.of(2026, 12, 10, 5, 0);
        StoredCalendarRow broadcom = baseRow(
                "wscn:2001", "FE", eventTime, "美国", "US",
                "博通公布第四财季财报", 4, "", "", "", "", "");

        long inWin = eventTime.plusHours(4).atZone(SHANGHAI).toEpochSecond();
        long oldQuarter = eventTime.minusDays(90).atZone(SHANGHAI).toEpochSecond();
        String articleJson = """
                {"code":20000,"data":{"items":[
                  {"display_time":%d,"title":"<em>博通</em>上季营收接近翻倍、AI芯片收入增超两倍，本季指引超预期","content":"博通第四财季业绩强劲。","uri":"https://wallstreetcn.com/articles/3787735"},
                  {"display_time":%d,"title":"<em>博通</em>上季旧季度财报","content":"旧数据","uri":"https://wallstreetcn.com/articles/3780939"}
                ]}}
                """.formatted(inWin, oldQuarter);

        List<EvidenceNews> found = MacroCalendarService.parseWscnArticleSearchJson(articleJson, broadcom);
        assertEquals(1, found.size(), "必须严格过滤 90 天前的旧季度报道，只保留当次事件时间窗内报道");
        assertFalse(found.get(0).title().contains("<em>"));

        String aiReply = """
                {"items":[{
                  "eventKey":"wscn:2001",
                  "resultSummary":"博通第四财季营收与AI芯片收入大增且下季指引超预期。",
                  "stockPolarity":"MIXED",
                  "stockImpactReason":"AI算力需求景气利好芯片与科技板块，但市场关注芯片份额竞争格局。",
                  "bullishEtfs":[{"code":"512480","reason":"AI定制芯片景气度提振半导体板块"},{"code":"513100","reason":"龙头财报超预期提振纳斯达克科技情绪"}],
                  "bearishEtfs":[{"code":"512890","reason":"风险偏好抬升时防御红利板块相对跑输"},{"code":"999999","reason":"无效代码应过滤"}]
                }]}
                """;
        var parsed = MacroCalendarMonitorService.parseAiOutcomeJson(aiReply);
        assertEquals(1, parsed.size());
        var verdict = parsed.get("wscn:2001");
        assertNotNull(verdict);
        assertEquals("MIXED", verdict.stockPolarity());
        assertEquals(3, verdict.impacts().size());
        assertEquals(2, verdict.impacts().stream().filter(i -> "BULLISH".equals(i.direction())).count());
        assertEquals(1, verdict.impacts().stream().filter(i -> "BEARISH".equals(i.direction())).count());
    }

    @Test
    void filtersOccurredEventsByEtfAliasPolarityKeywordAndComputesEtfOptions() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 13, 14, 0);

        // 事件 1：中国 LPR 下调（利好 510300 沪深300ETF、利空 159253 中证银行ETF）
        StoredCalendarRow lprRow = baseRow(
                "wscn:3001", "FD", LocalDateTime.of(2026, 12, 10, 9, 15), "中国", "CH",
                "1年期贷款市场报价利率(LPR)", 4, "3.00", "3.00", "3.10", "%", "");
        EvaluatedOutcome lprOut = MacroCalendarRuleEngine.evaluateOccurredEvent(lprRow, List.of(), now);
        OccurredCalendarEvent lprView = MacroCalendarRuleEngine.toOccurredView(
                settledFrom(lprRow, lprOut, List.of("510300", "159253"), now),
                now, Map.of("510300", "沪深300ETF"));

        // 事件 2：待出结果事件（事前关联 518880 黄金ETF）
        StoredCalendarRow pendingGold = new StoredCalendarRow(
                2L, "wscn:3002", "3002", "FD", LocalDateTime.of(2026, 12, 11, 12, 2),
                LocalDate.of(2026, 12, 11), "中国", "CH", "11月黄金储备", 3,
                "", "", "", "", "", MacroCalendarRepository.STATUS_PENDING_RESULT,
                "持续监督中", "持续监督中", null, List.of(),
                NewsRadarDTO.POLARITY_NEUTRAL, "待出结果", "", List.of(),
                List.of("518880"), false, now, null);
        OccurredCalendarEvent pendingView = MacroCalendarRuleEngine.toOccurredView(
                pendingGold, now, Map.of("518800", "黄金ETF基金"));

        // 验证待出结果事件自动带出事前关联 ETF，按姐妹代码 518800（规范化为 518880）可精准命中
        var goldCodes = MacroCalendarRuleEngine.resolveSelectedCanonicalCodes(
                List.of("518800"), Map.of("518800", "黄金ETF基金"));
        assertTrue(goldCodes.contains("518880"));
        assertTrue(MacroCalendarRuleEngine.matchesTargets(pendingView, goldCodes));
        assertFalse(MacroCalendarRuleEngine.matchesTargets(lprView, goldCodes));

        // 验证同事件对不同 ETF 的独立方向判定：LPR 下调对 510300 为利好，对 159253 为利空
        assertEquals(NewsRadarDTO.POLARITY_BULLISH,
                MacroCalendarRuleEngine.effectivePolarityForTargets(lprView, java.util.Set.of("510300")));
        assertEquals(NewsRadarDTO.POLARITY_BEARISH,
                MacroCalendarRuleEngine.effectivePolarityForTargets(lprView, java.util.Set.of("159253")));

        // 验证关键词与 ETF 选项聚合（持仓优先）
        assertTrue(MacroCalendarRuleEngine.matchesKeyword(lprView, "LPR"));
        assertTrue(MacroCalendarRuleEngine.matchesKeyword(lprView, "沪深300"));
        assertFalse(MacroCalendarRuleEngine.matchesKeyword(lprView, "博通"));

        var options = MacroCalendarRuleEngine.computeEtfOptions(
                List.of(lprView, pendingView), Map.of("518800", "黄金ETF基金"));
        assertTrue(options.stream().anyMatch(o -> "518880".equals(o.code()) && o.inUserPortfolio() && o.totalCount() == 1));
        assertTrue(options.stream().anyMatch(o -> "510300".equals(o.code()) && o.bullishCount() == 1));
        assertTrue(options.stream().anyMatch(o -> "159253".equals(o.code()) && o.bearishCount() == 1));
    }

    private static StoredCalendarRow settledFrom(
            StoredCalendarRow base, EvaluatedOutcome out, List<String> affected, LocalDateTime now) {
        return new StoredCalendarRow(
                base.id(), base.eventKey(), base.wscnId(), base.calendarType(), base.eventTime(), base.eventDate(),
                base.country(), base.countryCode(), base.title(), base.importance(),
                base.actual(), base.forecast(), base.previous(), base.unit(), base.foresight(),
                out.monitorStatus(), out.resultSummary(), out.resultSource(), out.resultUrl(), out.relatedNews(),
                out.stockPolarity(), out.stockPolarityLabel(), out.stockImpactReason(), out.etfImpacts(),
                affected, false, now, now);
    }

    private static StoredCalendarRow baseRow(
            String key, String type, LocalDateTime time, String country, String countryCode,
            String title, int imp, String actual, String forecast, String previous, String unit, String foresight) {
        return new StoredCalendarRow(
                1L, key, key.replace("wscn:", ""), type, time, time.toLocalDate(),
                country, countryCode, title, imp, actual, forecast, previous, unit, foresight,
                MacroCalendarRepository.STATUS_PENDING_RESULT, "", "", null, List.of(),
                NewsRadarDTO.POLARITY_NEUTRAL, "中性影响", "", List.of(), List.of(),
                false, null, null);
    }
}

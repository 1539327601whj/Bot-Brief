package com.ai.daily.portfolio;

import com.ai.daily.backtest.PaperNavRepository;
import com.ai.daily.backtest.PaperTradingService;
import com.ai.daily.portfolio.CninfoAnnouncementClient.OrgInfo;
import com.ai.daily.portfolio.CninfoAnnouncementClient.RawAnnouncement;
import com.ai.daily.portfolio.CninfoAnnouncementService.ClassifiedAnnouncement;
import com.ai.daily.portfolio.PortfolioAnalyticsDTO.PriceAlertView;
import com.ai.daily.portfolio.PortfolioAnalyticsRepository.PriceAlertRow;
import com.ai.daily.portfolio.PortfolioDTO.HoldingView;
import com.ai.daily.portfolio.PortfolioLookthroughService.LookthroughResponse;
import com.ai.daily.portfolio.PortfolioLookthroughService.UnderlyingStockExposure;
import com.ai.daily.screener.MarketDataClient;
import com.ai.daily.service.ChatMarketFactsRetriever;
import com.ai.daily.warehouse.WarehouseRows;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InvestClosedLoopUnitTest {

    @Test
    void quietHoursChecksOvernightAndDaytimeWindowsAccurately() {
        assertTrue(PortfolioRules.isWithinQuietHours(LocalDateTime.of(2026, 12, 13, 23, 15), true, 22, 7));
        assertTrue(PortfolioRules.isWithinQuietHours(LocalDateTime.of(2026, 12, 14, 2, 30), true, 22, 7));
        assertFalse(PortfolioRules.isWithinQuietHours(LocalDateTime.of(2026, 12, 14, 8, 40), true, 22, 7));
        assertFalse(PortfolioRules.isWithinQuietHours(LocalDateTime.of(2026, 12, 14, 14, 15), true, 22, 7));
        assertFalse(PortfolioRules.isWithinQuietHours(LocalDateTime.of(2026, 12, 13, 23, 15), false, 22, 7));
    }

    @Test
    void chatMarketFactsRetrieverInjectsUserPortfolioContextZeroNetwork() {
        PortfolioRepository pfRepo = Mockito.mock(PortfolioRepository.class);
        Mockito.when(pfRepo.listHoldings(7L)).thenReturn(List.of(
                new PortfolioRepository.HoldingRow(
                        1L, 7L, "ETF:513180", "513180", "ETF", "SH", "恒生科技ETF", "overseas",
                        8000L, 8000L, new BigDecimal("0.6500"), new BigDecimal("5200.00"),
                        null, "THS_CSV", null, LocalDateTime.of(2026, 12, 13, 10, 0))));
        Mockito.when(pfRepo.findAccount(7L)).thenReturn(Optional.of(
                new PortfolioRepository.AccountRow(
                        1L, 7L, "中国银河证券（同花顺）", new BigDecimal("2000.00"), null,
                        new BigDecimal("25"), new BigDecimal("40"), new BigDecimal("1.5"),
                        new BigDecimal("-12"), new BigDecimal("25"), true, null,
                        "THS_CSV", LocalDateTime.of(2026, 12, 13, 10, 0), null)));

        ChatMarketFactsRetriever retriever = new ChatMarketFactsRetriever(
                null, null, null, null, null, pfRepo, null);

        assertTrue(ChatMarketFactsRetriever.isPortfolioRelatedQuery("今天美联储消息对我持仓有什么影响？"));
        List<ChatMarketFactsRetriever.FactPassage> passages = retriever.retrieve("今天的消息对我持仓有什么影响？", 7L);
        assertEquals(1, passages.size());
        assertEquals("PORTFOLIO", passages.get(0).lookupCode());
        assertTrue(passages.get(0).body().contains("恒生科技ETF"));
        assertTrue(passages.get(0).body().contains("513180"));
    }

    @Test
    void lookthroughAggregatesOverlappingStocksAcrossMultipleEtfs() {
        HoldingView h1 = new HoldingView(1L, "ETF:513180", "513180", "ETF", "SH", "恒生科技ETF", "overseas",
                "海外/港股", 10000L, 10000L, new BigDecimal("1.0"), new BigDecimal("10000"),
                new BigDecimal("1.0"), new BigDecimal("1.0"), BigDecimal.ZERO, null, null,
                new BigDecimal("10000.00"), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                new BigDecimal("50.0"), "MANUAL", null, null, null);
        HoldingView h2 = new HoldingView(2L, "ETF:513050", "513050", "ETF", "SH", "中概互联ETF", "overseas",
                "海外/港股", 10000L, 10000L, new BigDecimal("1.0"), new BigDecimal("10000"),
                new BigDecimal("1.0"), new BigDecimal("1.0"), BigDecimal.ZERO, null, null,
                new BigDecimal("10000.00"), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                new BigDecimal("50.0"), "MANUAL", null, null, null);

        LocalDate today = LocalDate.of(2026, 12, 13);
        Map<String, List<WarehouseRows.IndexConstituent>> cons = Map.of(
                "513180", List.of(
                        new WarehouseRows.IndexConstituent("HSTECH", today, "00700", "腾讯控股", new BigDecimal("8.50"), "test", today.atStartOfDay()),
                        new WarehouseRows.IndexConstituent("HSTECH", today, "09988", "阿里巴巴", new BigDecimal("7.50"), "test", today.atStartOfDay())),
                "513050", List.of(
                        new WarehouseRows.IndexConstituent("H30533", today, "00700", "腾讯控股", new BigDecimal("10.00"), "test", today.atStartOfDay()),
                        new WarehouseRows.IndexConstituent("H30533", today, "PDD", "拼多多", new BigDecimal("9.00"), "test", today.atStartOfDay())));

        LookthroughResponse res = PortfolioLookthroughService.computeLookthrough(
                new BigDecimal("20000.00"), List.of(h1, h2), cons);

        assertEquals(2, res.penetratedHoldingsCount());
        assertEquals(new BigDecimal("100.0"), res.penetratedAssetsPct());
        assertEquals(new BigDecimal("17.50"), res.identifiedAssetsPct());
        assertEquals(1, res.overlapStockCount());
        UnderlyingStockExposure top = res.topUnderlyings().get(0);
        assertEquals("腾讯控股", top.stockName());
        assertTrue(top.overlapped());
        assertEquals(2, top.sourceCount());
        assertEquals(new BigDecimal("1850.00"), top.effectiveValueYuan());
        assertEquals(new BigDecimal("9.25"), top.portfolioWeightPct());
    }

    @Test
    void watchlistAlertsEvaluateLiveQuotesEvenWhenNotHeld() {
        PriceAlertRow row = new PriceAlertRow(
                10L, 1L, "510300", "沪深300ETF",
                PortfolioAnalyticsDTO.COND_PRICE_BELOW, new BigDecimal("3.8000"),
                "击球价", true, null, 0);
        MarketDataClient.EtfQuote liveQuote = new MarketDataClient.EtfQuote(
                "510300", "沪深300ETF", new BigDecimal("3.7500"), new BigDecimal("-1.57"),
                null, null, null, null, null, new BigDecimal("3.7480"), new BigDecimal("0.05"), "tencent");

        List<PriceAlertView> evaluated = PortfolioAnalyticsService.evaluateAlertRows(
                List.of(row), null, Map.of("sh510300", liveQuote));
        assertEquals(1, evaluated.size());
        assertTrue(evaluated.get(0).currentlyTriggered());
        assertTrue(evaluated.get(0).statusText().contains("已触发"));
    }

    @Test
    void cninfoParserAndClassifierIdentifyRiskAndFilterNoise() {
        String orgJson = """
                [{"code":"600519","orgId":"gssh0600519","zwjc":"贵州茅台","type":"shj"}]
                """;
        OrgInfo org = CninfoAnnouncementClient.parseOrgSearchJson(orgJson, "600519");
        assertNotNull(org);
        assertEquals("gssh0600519", org.orgId());
        assertEquals("sse", org.column());

        String annJson = """
                {"announcements":[
                  {"secCode":"600519","secName":"贵州茅台","announcementId":"1225720858",
                   "announcementTitle":"贵州茅台2026年中期权益分派实施公告",
                   "announcementTime":1797004800000,"adjunctUrl":"finalpage/2026-12-12/1225720858.PDF"}
                ]}
                """;
        List<RawAnnouncement> parsed = CninfoAnnouncementClient.parseAnnouncementsJson(annJson, "600519", "贵州茅台");
        assertEquals(1, parsed.size());
        assertEquals("https://static.cninfo.com.cn/finalpage/2026-12-12/1225720858.PDF", parsed.get(0).pdfUrl());

        ClassifiedAnnouncement div = CninfoAnnouncementService.classifyImportantAnnouncement("贵州茅台2026年中期权益分派实施公告");
        assertNotNull(div);
        assertEquals("分红派息", div.category());
        assertEquals("BULLISH", div.polarity());

        ClassifiedAnnouncement risk = CninfoAnnouncementService.classifyImportantAnnouncement("某公司关于收到中国证监会立案告知书的公告");
        assertNotNull(risk);
        assertEquals("监管风险", risk.category());
        assertEquals("BEARISH", risk.polarity());

        ClassifiedAnnouncement reduce = CninfoAnnouncementService.classifyImportantAnnouncement("某公司持股5%以上股东减持股份计划公告");
        assertNotNull(reduce);
        assertEquals("减持提示", reduce.category());
        assertEquals("BEARISH", reduce.polarity());

        assertNull(CninfoAnnouncementService.classifyImportantAnnouncement("关于使用部分闲置募集资金进行现金管理的公告"));
        assertNull(CninfoAnnouncementService.classifyImportantAnnouncement("关于2026年第二次临时股东大会的法律意见书"));
    }

    @Test
    void paperNavCurveNormalizesOutOfSampleReturnsCorrectly() {
        List<PaperNavRepository.PaperNavRow> rows = List.of(
                new PaperNavRepository.PaperNavRow(1L, 5L, 1L, LocalDate.of(2026, 12, 10),
                        new BigDecimal("1.100000"), new BigDecimal("1.000000"),
                        new BigDecimal("110000.00"), BigDecimal.ZERO, "沪深300ETF(100%)"),
                new PaperNavRepository.PaperNavRow(2L, 5L, 1L, LocalDate.of(2026, 12, 11),
                        new BigDecimal("1.155000"), new BigDecimal("1.020000"),
                        new BigDecimal("115500.00"), new BigDecimal("5.0000"), "沪深300ETF(100%)"));

        var curve = invokeBuildPaperNavCurve(5L, "轮动测试", "510300", rows);
        assertEquals(2, curve.trackedDays());
        assertEquals(new BigDecimal("5.00"), curve.latestReturnPct());
        assertEquals(new BigDecimal("2.00"), curve.latestBenchmarkReturnPct());
        assertEquals(new BigDecimal("3.00"), curve.latestExcessReturnPct());
    }

    private static PaperTradingService.PaperNavCurveView invokeBuildPaperNavCurve(
            Long strategyId, String name, String benchmark, List<PaperNavRepository.PaperNavRow> rows) {
        try {
            var m = PaperTradingService.class.getDeclaredMethod(
                    "buildPaperNavCurveView", Long.class, String.class, String.class, List.class);
            m.setAccessible(true);
            return (PaperTradingService.PaperNavCurveView) m.invoke(null, strategyId, name, benchmark, rows);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}

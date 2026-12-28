package com.ai.daily.portfolio;

import com.ai.daily.config.PortfolioSchemaRepair;
import com.ai.daily.portfolio.PortfolioAnalyticsDTO.DailySnapshotPoint;
import com.ai.daily.portfolio.PortfolioAnalyticsRepository.DailySnapshotRow;
import com.ai.daily.portfolio.PortfolioAnalyticsRepository.PriceAlertRow;
import com.ai.daily.portfolio.PortfolioAnalyticsRepository.TradeLogRow;
import com.ai.daily.portfolio.PortfolioDTO.HoldingView;
import com.ai.daily.portfolio.PortfolioDTO.PortfolioOverviewView;
import com.ai.daily.portfolio.PortfolioRepository.HoldingRow;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PortfolioAnalyticsServiceTest {

    @Test
    void computesAutoTradeDiffsForBuyAddReduceAndSellAll() {
        LocalDate d = LocalDate.of(2026, 12, 12);
        LocalDateTime now = d.atTime(15, 0);
        List<HoldingRow> before = List.of(
                new HoldingRow(1L, 1L, "ETF:510300", "510300", "ETF", "SH", "沪深300ETF", "csi300",
                        1000L, 1000L, new BigDecimal("4.0000"), new BigDecimal("4000.00"), null, "THS", null, now),
                new HoldingRow(2L, 1L, "ETF:159915", "159915", "ETF", "SZ", "创业板ETF", "chinext",
                        2000L, 2000L, new BigDecimal("2.5000"), new BigDecimal("5000.00"), null, "THS", null, now),
                new HoldingRow(3L, 1L, "ETF:518880", "518880", "ETF", "SH", "黄金ETF", "gold",
                        500L, 500L, new BigDecimal("6.0000"), new BigDecimal("3000.00"), null, "THS", null, now));

        List<HoldingRow> after = List.of(
                new HoldingRow(1L, 1L, "ETF:510300", "510300", "ETF", "SH", "沪深300ETF", "csi300",
                        1500L, 1500L, new BigDecimal("4.1000"), new BigDecimal("6150.00"), null, "THS", null, now),
                new HoldingRow(2L, 1L, "ETF:159915", "159915", "ETF", "SZ", "创业板ETF", "chinext",
                        1200L, 1200L, new BigDecimal("2.5000"), new BigDecimal("3000.00"), null, "THS", null, now),
                new HoldingRow(4L, 1L, "ETF:512890", "512890", "ETF", "SH", "红利低波ETF", "dividend",
                        3000L, 3000L, new BigDecimal("1.1000"), new BigDecimal("3300.00"), null, "THS", null, now));

        List<TradeLogRow> diffs = PortfolioAnalyticsService.computeTradeDiffs(1L, d, before, after, "THS_CSV");
        assertEquals(4, diffs.size());
        assertTrue(diffs.stream().anyMatch(x -> "510300".equals(x.rawCode()) && "ADD".equals(x.actionType()) && x.deltaShares() == 500L));
        assertTrue(diffs.stream().anyMatch(x -> "159915".equals(x.rawCode()) && "REDUCE".equals(x.actionType()) && x.deltaShares() == -800L));
        assertTrue(diffs.stream().anyMatch(x -> "512890".equals(x.rawCode()) && "BUY_NEW".equals(x.actionType()) && x.deltaShares() == 3000L));
        assertTrue(diffs.stream().anyMatch(x -> "518880".equals(x.rawCode()) && "SELL_ALL".equals(x.actionType()) && x.deltaShares() == -500L));
    }

    @Test
    void computesMaxDrawdownAndConditionAlertTrigger() {
        List<DailySnapshotPoint> curve = List.of(
                new DailySnapshotPoint("2026-12-01", BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, 1, 80),
                new DailySnapshotPoint("2026-12-02", BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, new BigDecimal("10.00"), BigDecimal.ZERO, BigDecimal.ZERO, 1, 80),
                new DailySnapshotPoint("2026-12-03", BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, new BigDecimal("-1.00"), BigDecimal.ZERO, BigDecimal.ZERO, 1, 80));
        BigDecimal dd = PortfolioAnalyticsService.computeMaxDrawdownPct(curve);
        assertEquals(new BigDecimal("-10.00"), dd);

        HoldingView h = new HoldingView(1L, "ETF:513050", "513050", "ETF", "SH", "中概互联", "overseas", "海外",
                1000L, 1000L, new BigDecimal("0.90"), new BigDecimal("900"), new BigDecimal("0.84"),
                new BigDecimal("0.85"), new BigDecimal("-1.18"), new BigDecimal("0.838"), new BigDecimal("0.24"),
                new BigDecimal("840"), new BigDecimal("-60"), new BigDecimal("-6.67"), new BigDecimal("-10"),
                new BigDecimal("100"), "THS", null, null, null);
        PortfolioOverviewView ov = new PortfolioOverviewView(false, false, null, BigDecimal.TEN, BigDecimal.TEN,
                BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                BigDecimal.ZERO, 1, 1, null, null, null, List.of(), List.of(), List.of(h), List.of(), List.of(), null, null);
        PriceAlertRow below = new PriceAlertRow(1L, 1L, "513050", "中概互联", "PRICE_BELOW", new BigDecimal("0.85"), "补底仓", true, null, 0);
        PriceAlertRow above = new PriceAlertRow(2L, 1L, "513050", "中概互联", "PRICE_ABOVE", new BigDecimal("1.00"), "止盈", true, null, 0);

        var evaluated = PortfolioAnalyticsService.evaluateAlertRows(List.of(below, above), ov);
        assertTrue(evaluated.get(0).currentlyTriggered());
        assertFalse(evaluated.get(1).currentlyTriggered());
        assertEquals(7, PortfolioSchemaRepair.requiredTables().size());
    }

    @Test
    void timeWeightedNavCurve_isImmuneToCashDepositsAndWithdrawals() {
        // Day 1: 30,000 元起始
        // Day 2: 银证转入 +50,000 元，当日持仓真实盈利 +800 元（实际市场收益 +800 / 80,000 = +1.00%，绝非 +169%！）
        // Day 3: 提现 -20,000 元，当日持仓亏损 -608 元（实际市场收益 -608 / 60,800 = -1.00%）
        List<DailySnapshotRow> rows = List.of(
                new DailySnapshotRow(1L, 1L, LocalDate.of(2026, 12, 10),
                        new BigDecimal("30000"), new BigDecimal("30000"), BigDecimal.ZERO,
                        new BigDecimal("30000"), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                        new BigDecimal("4.000"), 3, 85),
                new DailySnapshotRow(2L, 1L, LocalDate.of(2026, 12, 11),
                        new BigDecimal("80800"), new BigDecimal("80800"), BigDecimal.ZERO,
                        new BigDecimal("80000"), new BigDecimal("800"), new BigDecimal("1.00"), new BigDecimal("800"),
                        new BigDecimal("4.040"), 4, 88),
                new DailySnapshotRow(3L, 1L, LocalDate.of(2026, 12, 14),
                        new BigDecimal("60192"), new BigDecimal("60192"), BigDecimal.ZERO,
                        new BigDecimal("60000"), new BigDecimal("192"), new BigDecimal("0.32"), new BigDecimal("-608"),
                        new BigDecimal("4.000"), 4, 86)
        );
        List<DailySnapshotPoint> curve = PortfolioAnalyticsService.buildNavCurve(rows);
        assertEquals(3, curve.size());
        assertEquals(new BigDecimal("0.00"), curve.get(0).portfolioCumReturnPct());
        assertEquals(new BigDecimal("1.00"), curve.get(1).portfolioCumReturnPct(), "大额银证转入后收益率应仅反映真实 +1.00% 市场盈利");
        // (1 + 0.01) * (1 - 0.01) - 1 = -0.01%
        assertEquals(new BigDecimal("-0.01"), curve.get(2).portfolioCumReturnPct(), "大额提现后收益率应准确反映复利净值");
    }

    @Test
    void weekendsNeverCompoundAndMissingBenchmarkNeverMeansZero() {
        var rows = java.util.stream.IntStream.rangeClosed(10,13).mapToObj(d ->
                new DailySnapshotRow((long)d,1L,LocalDate.of(2026,12,d), BigDecimal.valueOf(d==10?10000:10100),
                        null,null,null,null,null,BigDecimal.valueOf(d==10?0:100),
                        d==10?BigDecimal.ONE:null,1,90)).toList();
        var curve = PortfolioAnalyticsService.buildNavCurve(rows);
        assertEquals(2,curve.size());
        assertEquals(new BigDecimal("1.00"),curve.get(1).portfolioCumReturnPct());
        assertEquals(null,curve.get(1).csi300CumReturnPct());
        assertEquals(null,curve.get(1).excessReturnPct());
    }

    @Test
    void changedHoldingsWithoutFillsStartNewBaseline() {
        var rows = java.util.stream.IntStream.rangeClosed(9,11).mapToObj(d ->
                new DailySnapshotRow((long)d,1L,LocalDate.of(2026,12,d), BigDecimal.valueOf(10100),
                        null,null,null,null,null,d==10?null:BigDecimal.valueOf(100),BigDecimal.ONE,1,90)).toList();
        var curve = PortfolioAnalyticsService.buildNavCurve(rows);
        assertEquals("2026-12-10",curve.get(0).tradeDate());
        assertEquals(new BigDecimal("1.00"),curve.get(1).portfolioCumReturnPct());
    }

    @Test
    void benchmarkUsesRawCodeAndRejectsStaleQuotes() {
        var source = org.mockito.Mockito.mock(com.ai.daily.screener.AltQuoteSource.class);
        var service = new PortfolioAnalyticsService(null,null,null,source,null,null,null,null,java.time.Clock.systemUTC());
        var date = LocalDate.of(2026,12,11);
        var quote = new com.ai.daily.screener.MarketDataClient.EtfQuote("510300","benchmark",BigDecimal.TEN,
                null,null,null,null,null,null,null,null,"tencent",date.atTime(15,0));
        org.mockito.Mockito.when(source.fetchTencentQuotesBySymbols(List.of("sh510300")))
                .thenReturn(java.util.Map.of("510300",quote));
        assertEquals(new BigDecimal("10.0000"),service.fetchCsi300Price(date));
        assertEquals(null,service.fetchCsi300Price(date.plusDays(3)));
    }

    @Test
    void deleteTradeLogsValidatesArgumentsAndDelegatesToRepository() {
        var repo = org.mockito.Mockito.mock(PortfolioAnalyticsRepository.class);
        var service = new PortfolioAnalyticsService(repo, null, null, null, null, null, null, null, java.time.Clock.systemUTC());
        org.mockito.Mockito.when(repo.deleteTradeLog(1L, 10L)).thenReturn(1);
        org.mockito.Mockito.when(repo.deleteTradeLogsByIds(1L, List.of(10L, 11L))).thenReturn(2);
        org.mockito.Mockito.when(repo.deleteTradeLogsByDate(1L, LocalDate.of(2026, 12, 23))).thenReturn(6);
        org.mockito.Mockito.when(repo.deleteAllTradeLogs(1L)).thenReturn(27);

        assertEquals(1, service.deleteTradeLog(1L, 10L));
        assertEquals(2, service.deleteTradeLogs(1L, List.of(10L, 11L, 10L), null, false));
        assertEquals(6, service.deleteTradeLogs(1L, null, LocalDate.of(2026, 12, 23), false));
        assertEquals(27, service.deleteTradeLogs(1L, null, null, true));

        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> service.deleteTradeLog(1L, 0L));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> service.deleteTradeLogs(1L, null, null, false));
    }

    @Test
    void confirmImportSkipsAutoTradeDiffWhenSkipTradeLogEnabled() {
        PortfolioRepository repo = org.mockito.Mockito.mock(PortfolioRepository.class);
        PortfolioAnalyticsRepository analyticsRepo = org.mockito.Mockito.mock(PortfolioAnalyticsRepository.class);
        com.ai.daily.warehouse.InstrumentResolver resolver = org.mockito.Mockito.mock(com.ai.daily.warehouse.InstrumentResolver.class);
        com.ai.daily.screener.IndexFundPool pool = org.mockito.Mockito.mock(com.ai.daily.screener.IndexFundPool.class);
        java.time.LocalDateTime now = java.time.LocalDateTime.of(2026, 12, 23, 15, 0);

        HoldingRow oldWrongCode = new HoldingRow(1L, 1L, "ETF:159206", "159206", "ETF", "SZ", "卫星ETF", "technology",
                2100L, 2100L, new BigDecimal("0.9120"), new BigDecimal("1915.20"), null, "SCREENSHOT_OCR", null, now);
        HoldingRow fixedCode = new HoldingRow(2L, 1L, "ETF:563230", "563230", "ETF", "SH", "卫星ETF", "technology",
                2100L, 2100L, new BigDecimal("0.9120"), new BigDecimal("1915.20"), null, "SCREENSHOT_OCR", null, now);

        org.mockito.Mockito.when(repo.loadWarehouseInstrumentsForLookup()).thenReturn(List.of());
        org.mockito.Mockito.when(repo.findAccount(1L)).thenReturn(java.util.Optional.empty());
        org.mockito.Mockito.when(repo.listHoldings(1L))
                .thenReturn(List.of(oldWrongCode))
                .thenReturn(List.of(fixedCode))
                .thenReturn(List.of(oldWrongCode))
                .thenReturn(List.of(fixedCode));
        org.mockito.Mockito.when(repo.insertSyncLog(org.mockito.ArgumentMatchers.any())).thenReturn(99L);
        org.mockito.Mockito.when(pool.funds()).thenReturn(List.of());
        org.mockito.Mockito.when(resolver.resolve("563230"))
                .thenReturn(com.ai.daily.warehouse.InstrumentCode.etf("563230", "SH"));

        PortfolioService service = new PortfolioService(
                repo, resolver, pool,
                org.mockito.Mockito.mock(com.ai.daily.screener.AltQuoteSource.class),
                org.mockito.Mockito.mock(com.ai.daily.warehouse.WarehouseRepository.class),
                org.mockito.Mockito.mock(com.ai.daily.service.MarketValuationHistoryService.class),
                org.mockito.Mockito.mock(com.ai.daily.service.EtfPriceHistoryService.class),
                null, null,
                org.mockito.Mockito.mock(PortfolioVisionOcrClient.class),
                org.mockito.Mockito.mock(com.ai.daily.service.PushChannelService.class),
                org.mockito.Mockito.mock(com.ai.daily.service.push.PushDispatcher.class),
                null, null, null, analyticsRepo,
                java.time.Clock.fixed(java.time.Instant.parse("2026-12-23T07:00:00Z"), java.time.ZoneId.of("Asia/Shanghai")));

        PortfolioDTO.ImportConfirmRow row = new PortfolioDTO.ImportConfirmRow(
                "563230", "卫星ETF", "technology", 2100L, 2100L,
                new BigDecimal("0.912"), null, null, null);

        // 1. skipTradeLog = true：仅校准代码，绝不写入假清仓/假开仓流水
        PortfolioDTO.ImportConfirmResponse resSkip = service.confirmImport(1L, new PortfolioDTO.ImportConfirmRequest(
                "SCREENSHOT_OCR", "REPLACE", false, null, List.of(row), true));
        assertTrue(resSkip.summary().contains("未计入自动交易流水"));
        org.mockito.Mockito.verify(analyticsRepo, org.mockito.Mockito.never())
                .insertTradeLog(org.mockito.ArgumentMatchers.any());

        // 2. skipTradeLog = false：正常记录 diff 流水
        service.confirmImport(1L, new PortfolioDTO.ImportConfirmRequest(
                "SCREENSHOT_OCR", "REPLACE", false, null, List.of(row), false));
        org.mockito.Mockito.verify(analyticsRepo, org.mockito.Mockito.times(2))
                .insertTradeLog(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void reclaimMa20AlertTriggersOnlyWhenRecoveringFromBelowMa20() {
        LocalDate today = LocalDate.of(2026, 12, 24);
        // 构造 20 根历史收盘（前 19 根 1.00，第 20 根昨日 0.90 -> 昨日 MA20=0.995，昨日收盘 0.90 < 0.995）
        List<com.ai.daily.screener.PricePositionCalculator.Bar> bars = new java.util.ArrayList<>();
        LocalDate d = LocalDate.of(2026, 12, 1);
        for (int i = 0; i < 19; i++) {
            bars.add(new com.ai.daily.screener.PricePositionCalculator.Bar(d.plusDays(i), new BigDecimal("1.00")));
        }
        bars.add(new com.ai.daily.screener.PricePositionCalculator.Bar(d.plusDays(19), new BigDecimal("0.90")));

        // 1. 今日现价仍在 MA20 下方（0.95 < ~0.9925）-> 不触发
        var stillBelow = PortfolioAnalyticsService.evaluateMa20Reclaim(
                new BigDecimal("0.95"), bars, today, BigDecimal.ZERO);
        assertNotNull(stillBelow);
        assertFalse(stillBelow.reclaimed());

        // 2. 今日现价放量拉回 1.02 >= ~0.996 -> 精准触发重新站上 MA20！
        var reclaimed = PortfolioAnalyticsService.evaluateMa20Reclaim(
                new BigDecimal("1.02"), bars, today, BigDecimal.ZERO);
        assertNotNull(reclaimed);
        assertTrue(reclaimed.reclaimed());

        // 3. 若昨日本来就在 MA20 上方（第 20 根 1.10 > MA20）-> 不重复触发突破
        List<com.ai.daily.screener.PricePositionCalculator.Bar> alreadyAboveBars = new java.util.ArrayList<>(bars.subList(0, 19));
        alreadyAboveBars.add(new com.ai.daily.screener.PricePositionCalculator.Bar(d.plusDays(19), new BigDecimal("1.10")));
        var noRepeat = PortfolioAnalyticsService.evaluateMa20Reclaim(
                new BigDecimal("1.12"), alreadyAboveBars, today, BigDecimal.ZERO);
        assertNotNull(noRepeat);
        assertFalse(noRepeat.reclaimed());
    }

    @Test
    void lookthroughFlagsHiddenOverlapForUnpenetratedHkChinaInternetEtfs() {
        PortfolioDTO.HoldingView kweb = new PortfolioDTO.HoldingView(
                1L, "ETF:513050", "513050", "ETF", "SH", "中概互联网ETF易方达", "overseas", "海外/港股",
                4300L, 4300L, new BigDecimal("0.912"), new BigDecimal("3921.60"), new BigDecimal("0.867"),
                new BigDecimal("0.867"), BigDecimal.ZERO, null, null, new BigDecimal("3728.10"),
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, new BigDecimal("10.1"),
                "SCREENSHOT_OCR", null, null, null);
        PortfolioDTO.HoldingView hstech = new PortfolioDTO.HoldingView(
                2L, "ETF:513180", "513180", "ETF", "SH", "恒生科技ETF华夏", "overseas", "海外/港股",
                8500L, 8500L, new BigDecimal("0.468"), new BigDecimal("3978.00"), new BigDecimal("0.445"),
                new BigDecimal("0.445"), BigDecimal.ZERO, null, null, new BigDecimal("3782.50"),
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, new BigDecimal("10.3"),
                "SCREENSHOT_OCR", null, null, null);

        PortfolioLookthroughService.LookthroughResponse res = PortfolioLookthroughService.computeLookthrough(
                new BigDecimal("36769.77"), List.of(kweb, hstech), Map.of(), Map.of());

        assertFalse(res.hiddenOverlaps().isEmpty());
        assertEquals("港股/中概互联网同源重叠", res.hiddenOverlaps().get(0).groupLabel());
        assertTrue(res.hiddenOverlaps().get(0).combinedWeightPct().compareTo(new BigDecimal("20.0")) > 0);
        assertFalse(res.summaryNote().contains("未发现重叠"));
    }

    @Test
    void tradeDiffCalculatesImpliedAddPriceAndUsesLivePriceForReduceAndSellAll() {
        LocalDate d = LocalDate.of(2026, 12, 24);
        LocalDateTime now = d.atTime(15, 0);
        List<HoldingRow> before = List.of(
                new HoldingRow(1L, 1L, "ETF:510300", "510300", "ETF", "SH", "沪深300ETF", "csi300",
                        1000L, 1000L, new BigDecimal("4.0000"), new BigDecimal("4000.00"), null, "THS", null, now),
                new HoldingRow(2L, 1L, "ETF:159915", "159915", "ETF", "SZ", "创业板ETF", "chinext",
                        2000L, 2000L, new BigDecimal("2.0000"), new BigDecimal("4000.00"), null, "THS", null, now));
        // 510300 加仓 500 份，新总成本 6200 -> 本次隐含买入价 = (6200 - 4000) / 500 = 4.4000（而非摊薄均价 4.1333）
        // 159915 清仓，现价 2.65 -> 参考卖出价 2.6500
        List<HoldingRow> after = List.of(
                new HoldingRow(1L, 1L, "ETF:510300", "510300", "ETF", "SH", "沪深300ETF", "csi300",
                        1500L, 1500L, new BigDecimal("4.1333"), new BigDecimal("6200.00"), null, "THS", null, now));

        List<TradeLogRow> diffs = PortfolioAnalyticsService.computeTradeDiffs(
                1L, d, before, after, "THS_CSV", Map.of("159915", new BigDecimal("2.65")));
        TradeLogRow addRow = diffs.stream().filter(x -> "ADD".equals(x.actionType())).findFirst().orElseThrow();
        TradeLogRow sellRow = diffs.stream().filter(x -> "SELL_ALL".equals(x.actionType())).findFirst().orElseThrow();
        assertEquals(0, new BigDecimal("4.4000").compareTo(addRow.refPrice()));
        assertEquals(0, new BigDecimal("2200.00").compareTo(addRow.estAmount()));
        assertEquals(0, new BigDecimal("2.6500").compareTo(sellRow.refPrice()));
        assertEquals(0, new BigDecimal("5300.00").compareTo(sellRow.estAmount()));
    }

    @Test
    void recordDailySnapshotKeepsContinuityOn1459CloseAndIntradayAdd() {
        var analyticsRepo = org.mockito.Mockito.mock(PortfolioAnalyticsRepository.class);
        LocalDate tradeDate = LocalDate.of(2026, 12, 24);
        var fixedClock = java.time.Clock.fixed(
                tradeDate.atTime(15, 25).atZone(java.time.ZoneId.of("Asia/Shanghai")).toInstant(),
                java.time.ZoneId.of("Asia/Shanghai"));
        var service = new PortfolioAnalyticsService(analyticsRepo, null, null, null, null, null, null, null, fixedClock);

        // 模拟今日 510300 原持 1000 份，盘中加仓至 1500 份，昨收 4.00 -> 今收 4.10（存量份额日盈亏应保守记 +100，而非 +150，且不置 null 断档！）
        org.mockito.Mockito.when(analyticsRepo.hasTradesOn(1L, tradeDate)).thenReturn(true);
        org.mockito.Mockito.when(analyticsRepo.listTradeLogs(1L, 80)).thenReturn(List.of(
                new TradeLogRow(1L, 1L, tradeDate, "ETF:510300", "510300", "ETF", "沪深300ETF",
                        "ADD", 500L, 1000L, 1500L, new BigDecimal("4.05"), new BigDecimal("2025"),
                        new BigDecimal("4.00"), new BigDecimal("4.0167"), "MANUAL", "加仓", null)));

        HoldingView h = new HoldingView(1L, "ETF:510300", "510300", "ETF", "SH", "沪深300ETF", "csi300", "宽基",
                1500L, 1500L, new BigDecimal("4.0167"), new BigDecimal("6025"), new BigDecimal("4.10"),
                new BigDecimal("4.00"), new BigDecimal("2.50"), null, null,
                new BigDecimal("6150"), new BigDecimal("125"), new BigDecimal("2.07"), new BigDecimal("150"),
                new BigDecimal("100"), "MANUAL", null, null, null);
        // 尾盘冷门 14:59 最后一笔成交同样应允许记录收盘快照
        PortfolioOverviewView ov = new PortfolioOverviewView(false, false, null, new BigDecimal("6150"),
                new BigDecimal("6150"), new BigDecimal("6025"), BigDecimal.ZERO, new BigDecimal("100"),
                new BigDecimal("125"), new BigDecimal("2.07"), new BigDecimal("150"), new BigDecimal("2.50"),
                1, 1, "腾讯", "2026-12-24 14:59", null, List.of(), List.of(), List.of(h), List.of(), List.of(), null, null);

        assertTrue(service.recordDailySnapshot(1L, ov));
        var captor = org.mockito.ArgumentCaptor.forClass(DailySnapshotRow.class);
        org.mockito.Mockito.verify(analyticsRepo).upsertDailySnapshot(captor.capture());
        assertEquals(0, new BigDecimal("100.00").compareTo(captor.getValue().dayPnl()));
    }

    @Test
    void cninfoClassifierRetainsImportantResolutionsAbnormalTradingAndGuarantees() {
        var r1 = CninfoAnnouncementService.classifyImportantAnnouncement("关于董事会审议重大资产重组方案的决议公告");
        assertNotNull(r1);
        assertEquals("并购重组", r1.category());

        var r2 = CninfoAnnouncementService.classifyImportantAnnouncement("某公司股票交易异常波动公告");
        assertNotNull(r2);
        assertEquals("BEARISH", r2.polarity());

        var r3 = CninfoAnnouncementService.classifyImportantAnnouncement("关于子公司违规担保事项的提示性公告");
        assertNotNull(r3);
        assertEquals("BEARISH", r3.polarity());
    }
}

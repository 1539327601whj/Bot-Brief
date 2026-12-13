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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
}

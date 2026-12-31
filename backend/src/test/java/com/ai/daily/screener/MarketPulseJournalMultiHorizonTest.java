package com.ai.daily.screener;

import com.ai.daily.config.MarketPulseSchemaRepair;
import com.ai.daily.screener.MarketPulseDTO.HorizonPerformanceCell;
import com.ai.daily.screener.MarketPulseDTO.SignalTrackingDashboardView;
import com.ai.daily.screener.MarketPulseDTO.ValuationQuadrantView;
import com.ai.daily.screener.MarketPulseDTO.ValuationZoneBreakdown;
import com.ai.daily.screener.MarketPulseJournalService.JournalRow;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 行业/ETF 利好利空多周期（T+1/3/5/10/20/60）结算、相对沪深300超额收益与估值/板块拆解看板单测。
 */
class MarketPulseJournalMultiHorizonTest {

    @Test
    void repairsAllThirteenV34ColumnsIdempotently() {
        List<String> missing = MarketPulseSchemaRepair.missingColumns(List.of(
                "id", "signal_date", "etf_code", "t1_return_pct", "t3_return_pct", "t5_return_pct"
        ));
        assertThat(missing).containsExactly(
                "t10_return_pct", "t20_return_pct", "t60_return_pct",
                "t1_excess_pct", "t3_excess_pct", "t5_excess_pct",
                "t10_excess_pct", "t20_excess_pct", "t60_excess_pct",
                "valuation_zone", "valuation_basis", "valuation_percentile", "sector_name"
        );
        for (String col : missing) {
            assertThat(MarketPulseSchemaRepair.addColumnSql(col)).contains("ALTER TABLE market_pulse_signal_journal ADD COLUMN " + col);
        }
        assertThat(MarketPulseSchemaRepair.missingColumns(missing)).isEmpty();
    }

    @Test
    void settlesAllSixHorizonsAndHs300ExcessAcrossHolidaysWithoutFabricatingMissingData() {
        // 构造连续 75 个真实 A 股交易日（跨越 2026 清明与五一假期），检验 T+60 交易日推进不被旧 guard=40 截断
        LocalDate start = LocalDate.of(2026, 3, 2);
        List<LocalDate> tradingDays = new ArrayList<>();
        LocalDate cursor = start;
        while (tradingDays.size() < 75) {
            if (ChinaTradingCalendar.isTradingDay(cursor)) {
                tradingDays.add(cursor);
            }
            cursor = cursor.plusDays(1);
        }

        // 验证 addTradingDays(start, 60) 精确命中第 61 个交易日（索引 60）
        assertThat(MarketPulseJournalService.addTradingDays(start, 60)).isEqualTo(tradingDays.get(60));

        // ETF 每日线性上涨 +0.5%/天（基准 1.000），沪深300 每日线性上涨 +0.2%/天（基准 4.000）
        List<PricePositionCalculator.Bar> etfBars = new ArrayList<>();
        List<PricePositionCalculator.Bar> hs300Bars = new ArrayList<>();
        for (int i = 0; i < tradingDays.size(); i++) {
            LocalDate d = tradingDays.get(i);
            etfBars.add(new PricePositionCalculator.Bar(d, BigDecimal.valueOf(1.000 + i * 0.005)));
            hs300Bars.add(new PricePositionCalculator.Bar(d, BigDecimal.valueOf(4.000 + i * 0.008))); // +0.2% per day of 4.0
        }

        JournalRow semiRow = new JournalRow(
                10L, start, "512480", "半导体ETF", MarketPulseDTO.SIGNAL_BULLISH, 55,
                new BigDecimal("1.000"), "半导体利好", "L1", "LOW", MarketPulseDTO.METRIC_BASIS_PE,
                new BigDecimal("18.5"), "科技与AI",
                null, null, null, null, null, null,
                null, null, null, null, null, null);

        JournalRow settled = MarketPulseJournalService.trySettleRow(semiRow, etfBars, hs300Bars);
        // T+1: ETF +0.50%, HS300 +0.20% -> excess +0.30%
        assertThat(settled.t1ReturnPct()).isEqualByComparingTo("0.50");
        assertThat(settled.t1ExcessPct()).isEqualByComparingTo("0.30");
        // T+10: ETF +5.00%, HS300 +2.00% -> excess +3.00%
        assertThat(settled.t10ReturnPct()).isEqualByComparingTo("5.00");
        assertThat(settled.t10ExcessPct()).isEqualByComparingTo("3.00");
        // T+20: ETF +10.00%, HS300 +4.00% -> excess +6.00%
        assertThat(settled.t20ReturnPct()).isEqualByComparingTo("10.00");
        assertThat(settled.t20ExcessPct()).isEqualByComparingTo("6.00");
        // T+60: ETF +30.00%, HS300 +12.00% -> excess +18.00%
        assertThat(settled.t60ReturnPct()).isEqualByComparingTo("30.00");
        assertThat(settled.t60ExcessPct()).isEqualByComparingTo("18.00");

        // 沪深300ETF 自身作为基准，超额收益恒为 0.00
        JournalRow hs300Self = new JournalRow(
                11L, start, "510300", "沪深300ETF", MarketPulseDTO.SIGNAL_BULLISH, 40,
                new BigDecimal("4.000"), null, null, "MID", MarketPulseDTO.METRIC_BASIS_PE,
                new BigDecimal("45.0"), "核心宽基",
                null, null, null, null, null, null,
                null, null, null, null, null, null);
        JournalRow hs300Settled = MarketPulseJournalService.trySettleRow(hs300Self, hs300Bars, hs300Bars);
        assertThat(hs300Settled.t20ReturnPct()).isEqualByComparingTo("4.00");
        assertThat(hs300Settled.t20ExcessPct()).isEqualByComparingTo("0.00");

        // 基准序列缺少 T+20 对应日期时，绝不造假 0，超额列保持 null，但绝对收益正常结算
        List<PricePositionCalculator.Bar> hs300MissingT20 = new ArrayList<>(hs300Bars);
        hs300MissingT20.remove(20);
        JournalRow partialBench = MarketPulseJournalService.trySettleRow(semiRow, etfBars, hs300MissingT20);
        assertThat(partialBench.t20ReturnPct()).isEqualByComparingTo("10.00");
        assertThat(partialBench.t20ExcessPct()).isNull();
        assertThat(partialBench.t60ExcessPct()).isEqualByComparingTo("18.00");
    }

    @Test
    void buildsDashboardWithCleanIsolationValuationZoneSplitAndSectorBreakdown() {
        LocalDate cutoff = MarketPulseJournalService.CLEAN_JOURNAL_CUTOFF_DATE;

        List<JournalRow> rows = List.of(
                // 门禁前旧记录（includeLegacy=false 时应被隔离）
                row(1L, cutoff.minusDays(5), "512480", "半导体ETF", "科技与AI",
                        MarketPulseDTO.SIGNAL_BULLISH, "HIGH", "-5.00", "-4.00", "-3.00", "-2.00", "-1.00", "-0.50",
                        "-6.00", "-5.00", "-4.00", "-3.00", "-2.00", "-1.50"),
                // 门禁后：低估区利好 2 笔（高胜率 + 正超额）
                row(2L, cutoff, "512000", "券商ETF", "金融与红利",
                        MarketPulseDTO.SIGNAL_BULLISH, "LOW", "2.00", "3.50", "5.00", "8.00", "12.00", "18.00",
                        "1.20", "2.10", "3.00", "5.00", "7.50", "10.00"),
                row(3L, cutoff.plusDays(1), "512480", "半导体ETF", "科技与AI",
                        MarketPulseDTO.SIGNAL_BULLISH, "LOW", "1.00", "2.50", "4.00", "6.00", "10.00", null,
                        "0.50", "1.50", "2.00", "3.00", "5.00", null),
                // 门禁后：高估区利好 1 笔（见光死负收益 + 负超额）
                row(4L, cutoff.plusDays(1), "515070", "人工智能ETF", "科技与AI",
                        MarketPulseDTO.SIGNAL_BULLISH, "HIGH", "-1.50", "-2.50", "-3.00", "-4.00", "-6.00", null,
                        "-2.00", "-3.00", "-3.50", "-4.50", "-7.00", null),
                // 门禁后：高估区利空 1 笔（真实下跌且跑输沪深300 -> 方向命中 100%、跑输确认 100%）
                row(5L, cutoff.plusDays(2), "512890", "红利低波ETF", "金融与红利",
                        MarketPulseDTO.SIGNAL_BEARISH, "HIGH", "-1.20", "-2.00", "-2.80", "-3.50", "-4.20", null,
                        "-0.80", "-1.50", "-2.20", "-2.80", "-3.20", null)
        );

        SignalTrackingDashboardView cleanView =
                MarketPulseJournalService.buildTrackingDashboard(rows, cutoff, false);

        assertThat(cleanView.cleanRowsCount()).isEqualTo(4);
        assertThat(cleanView.legacyRowsCount()).isEqualTo(1);
        assertThat(cleanView.totalRowsInScope()).isEqualTo(4);
        assertThat(cleanView.benchmarkCode()).isEqualTo("510300");
        assertThat(cleanView.overallBullish().triggerCount()).isEqualTo(3);
        assertThat(cleanView.overallBearish().triggerCount()).isEqualTo(1);

        // 检查 6 个验证周期顺序：T+1, T+3, T+5, T+10, T+20, T+60
        assertThat(cleanView.overallBullish().horizons())
                .extracting(HorizonPerformanceCell::tradingDays)
                .containsExactly(1, 3, 5, 10, 20, 60);

        // T+20 利好：3 笔里 2 涨 1 跌 -> 方向命中率 66.7%，中位绝对 +10.00%，中位超额 +5.00%
        HorizonPerformanceCell bullT20 = cleanView.overallBullish().horizons().get(4);
        assertThat(bullT20.settledCount()).isEqualTo(3);
        assertThat(bullT20.directionHitRatePct()).isEqualByComparingTo("66.7");
        assertThat(bullT20.medianReturnPct()).isEqualByComparingTo("10.00");
        assertThat(bullT20.medianExcessPct()).isEqualByComparingTo("5.00");
        assertThat(bullT20.sampleReliable()).isFalse(); // 3 < 20 诚实标小样本

        // T+20 利空：1 笔跌 -4.20%，超额 -3.20% -> 方向命中 100.0%，相对确认 100.0%
        HorizonPerformanceCell bearT20 = cleanView.overallBearish().horizons().get(4);
        assertThat(bearT20.directionHitRatePct()).isEqualByComparingTo("100.0");
        assertThat(bearT20.beatBenchmarkRatePct()).isEqualByComparingTo("100.0");
        assertThat(bearT20.medianReturnPct()).isEqualByComparingTo("-4.20");
        assertThat(bearT20.medianExcessPct()).isEqualByComparingTo("-3.20");

        // 估值区间拆解：低估区利好 T+20 中位 +11.00% vs 高估区利好 T+20 中位 -6.00%
        ValuationZoneBreakdown lowZone = cleanView.valuationBreakdowns().stream()
                .filter(v -> "LOW".equals(v.zoneKey())).findFirst().orElseThrow();
        ValuationZoneBreakdown highZone = cleanView.valuationBreakdowns().stream()
                .filter(v -> "HIGH".equals(v.zoneKey())).findFirst().orElseThrow();
        assertThat(lowZone.bullish().horizons().get(4).medianReturnPct()).isEqualByComparingTo("11.00");
        assertThat(highZone.bullish().horizons().get(4).medianReturnPct()).isEqualByComparingTo("-6.00");

        // 板块汇总包含「科技与AI」与「金融与红利」
        assertThat(cleanView.sectorBreakdowns())
                .extracting(MarketPulseDTO.SectorTrackBreakdown::sectorName)
                .containsExactlyInAnyOrder("科技与AI", "金融与红利");

        // includeLegacy=true 时纳入全部 5 条
        SignalTrackingDashboardView allView =
                MarketPulseJournalService.buildTrackingDashboard(rows, cutoff, true);
        assertThat(allView.totalRowsInScope()).isEqualTo(5);
        assertThat(allView.overallBullish().triggerCount()).isEqualTo(4);

        // 估值元数据提取（PE 口径 vs 1年价格口径）
        ValuationQuadrantView priceOnly = new ValuationQuadrantView(
                "LOW_BULLISH", "价格低位", "UNKNOWN", null, null, null,
                new BigDecimal("21.5"), "提示", MarketPulseDTO.METRIC_BASIS_PRICE_1Y, "LOW");
        var meta = MarketPulseJournalService.extractValuationMeta(priceOnly);
        assertThat(meta.zone()).isEqualTo("LOW");
        assertThat(meta.basis()).isEqualTo(MarketPulseDTO.METRIC_BASIS_PRICE_1Y);
        assertThat(meta.percentile()).isEqualByComparingTo("21.5");
    }

    private static JournalRow row(
            Long id, LocalDate date, String code, String name, String sector,
            String signal, String zone,
            String t1, String t3, String t5, String t10, String t20, String t60,
            String e1, String e3, String e5, String e10, String e20, String e60) {
        return new JournalRow(
                id, date, code, name, signal, 30, new BigDecimal("1.000"),
                "测试行业催化标题", "L2", zone, MarketPulseDTO.METRIC_BASIS_PE,
                new BigDecimal("25.0"), sector,
                bd(t1), bd(t3), bd(t5), bd(t10), bd(t20), bd(t60),
                bd(e1), bd(e3), bd(e5), bd(e10), bd(e20), bd(e60)
        );
    }

    private static BigDecimal bd(String v) {
        return v == null ? null : new BigDecimal(v);
    }
}

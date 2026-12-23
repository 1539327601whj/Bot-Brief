package com.ai.daily.screener;

import com.ai.daily.entity.MarketValuationHistory;
import com.ai.daily.screener.GlobalBenchmarkKlineDTO.PeHorizonWindow;
import com.ai.daily.screener.GlobalBenchmarkKlineDTO.PeValuationSummary;
import com.ai.daily.service.MarketValuationHistoryService;
import com.ai.daily.warehouse.InstrumentCode;
import com.ai.daily.warehouse.WarehouseRepository;
import com.ai.daily.warehouse.WarehouseRows;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * K 线终端多周期（1/3/5/10 年）PE 估值与分位纯函数及多资产同源解析单测。
 */
class KlinePeValuationResolverTest {

    @Test
    void computesExact1y3y5y10yPePercentilesAndStatsMatchingRollingPercentile() {
        // 构造 11 年日频升序 PE 序列：前 6 年低位（12~18），近 5 年逐步抬升到 30，近 1 年回落到 22
        LocalDate end = LocalDate.of(2026, 12, 22);
        LocalDate start = end.minusYears(11);
        List<RollingPercentile.Point> points = new ArrayList<>();
        int idx = 0;
        for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(2)) {
            BigDecimal pe;
            if (d.isBefore(end.minusYears(5))) {
                pe = BigDecimal.valueOf(12.0 + (idx % 60) * 0.1); // 12.0 ~ 17.9
            } else if (d.isBefore(end.minusYears(1))) {
                pe = BigDecimal.valueOf(20.0 + (idx % 100) * 0.1); // 20.0 ~ 29.9
            } else {
                pe = BigDecimal.valueOf(24.0 + (idx % 60) * 0.1); // 24.0 ~ 29.9
            }
            points.add(new RollingPercentile.Point(d, pe));
            idx++;
        }
        // 最后一天 PE 设为 22.00：近 1 年最低（极低分位），近 3/5 年中下位，近 10 年偏高（高于前 6 年的 12~18）
        points.set(points.size() - 1, new RollingPercentile.Point(end, new BigDecimal("22.00")));

        PeValuationSummary summary = GlobalBenchmarkKlineRules.buildPeValuation(
                points, "SH000905", "中证500",
                IndexFundPool.SOURCE_CSINDEX, "中证官网（中证口径）", "daily", null);

        assertThat(summary.available()).isTrue();
        assertThat(summary.hasHistory()).isTrue();
        assertThat(summary.currentPe()).isEqualByComparingTo("22.00");
        assertThat(summary.asOfDate()).isEqualTo("2026-12-22");
        assertThat(summary.targetIndexName()).isEqualTo("中证500");
        assertThat(summary.windows()).hasSize(4);

        for (PeHorizonWindow w : summary.windows()) {
            assertThat(w.covered()).isTrue();
            assertThat(w.percentile()).isNotNull();
            assertThat(w.medianPe()).isNotNull();
            assertThat(w.minPe()).isNotNull();
            assertThat(w.maxPe()).isNotNull();
            assertThat(w.minPe()).isLessThanOrEqualTo(w.medianPe());
            assertThat(w.medianPe()).isLessThanOrEqualTo(w.maxPe());

            // 与项目权威 RollingPercentile 算法逐点对齐
            BigDecimal expected = RollingPercentile.latest(points, w.years())
                    .orElseThrow()
                    .setScale(1, java.math.RoundingMode.HALF_UP);
            assertThat(w.percentile()).isEqualByComparingTo(expected);
        }

        // 近 1 年 22.00 是全区间最低 -> 分位应 < 5%
        assertThat(summary.windows().get(0).percentile()).isLessThan(new BigDecimal("5.0"));
        // 近 10 年高于前 5 年 12~18 区间 -> 分位明显高于近 1 年
        assertThat(summary.windows().get(3).percentile()).isGreaterThan(new BigDecimal("50.0"));
    }

    @Test
    void handlesPartialAndShortHistoriesHonestlyWithoutDuplicatingHorizons() {
        // 1) 模拟约 6.4 年历史（如科创 50）：1/3/5 年完整覆盖，10 年标 partial（covered=false，actualSpanYears≈6.4）
        LocalDate end = LocalDate.of(2026, 12, 22);
        List<RollingPercentile.Point> sixYears = new ArrayList<>();
        for (LocalDate d = end.minusMonths(77); !d.isAfter(end); d = d.plusDays(3)) {
            sixYears.add(new RollingPercentile.Point(d, new BigDecimal("42.50")));
        }
        PeValuationSummary partial = GlobalBenchmarkKlineRules.buildPeValuation(
                sixYears, "SH000688", "科创50",
                IndexFundPool.SOURCE_CSINDEX, "中证官网（中证口径）", "daily", null);
        assertThat(partial.windows().get(0).covered()).isTrue();
        assertThat(partial.windows().get(1).covered()).isTrue();
        assertThat(partial.windows().get(2).covered()).isTrue();
        assertThat(partial.windows().get(3).covered()).isFalse();
        assertThat(partial.windows().get(3).percentile()).isNotNull();
        assertThat(partial.windows().get(3).actualSpanYears()).isGreaterThan(new BigDecimal("6.0"));

        // 2) 模拟仅 2.2 年历史：1 年完整，3 年 partial，5 年和 10 年必须为 null，绝不静默复制 3 年数字
        List<RollingPercentile.Point> twoYears = new ArrayList<>();
        for (LocalDate d = end.minusMonths(26); !d.isAfter(end); d = d.plusDays(3)) {
            twoYears.add(new RollingPercentile.Point(d, new BigDecimal("18.00")));
        }
        PeValuationSummary shortSummary = GlobalBenchmarkKlineRules.buildPeValuation(
                twoYears, "TEST", "测试指数",
                IndexFundPool.SOURCE_CSINDEX, "中证官网（中证口径）", "daily", null);
        assertThat(shortSummary.windows().get(0).covered()).isTrue();
        assertThat(shortSummary.windows().get(0).percentile()).isNotNull();
        assertThat(shortSummary.windows().get(1).covered()).isFalse();
        assertThat(shortSummary.windows().get(1).percentile()).isNotNull();
        assertThat(shortSummary.windows().get(2).percentile()).isNull();
        assertThat(shortSummary.windows().get(3).percentile()).isNull();
    }

    @Test
    void usesLocalDbDirectlyWhenFull10YAndBackfillsLiveWithCacheWhenThin() {
        IndexFundPool pool = new IndexFundPool(new ClassPathResource("screener/index-pool.json"));
        MarketValuationHistoryService valSvc = mock(MarketValuationHistoryService.class);
        WarehouseRepository repo = mock(WarehouseRepository.class);
        OffPoolIndexClient offPool = mock(OffPoolIndexClient.class);
        ScreenerCache cache = new ScreenerCache(15, 20, 60, 10);

        KlinePeValuationResolver resolver = new KlinePeValuationResolver(pool, valSvc, repo, offPool, cache);

        // 场景 A：510500（中证500ETF）本地 DB 已有 10.5 年历史 -> 零外呼直出
        LocalDate today = LocalDate.now();
        List<MarketValuationHistory> fullDb = new ArrayList<>();
        for (LocalDate d = today.minusYears(10).minusMonths(6); !d.isAfter(today); d = d.plusDays(5)) {
            MarketValuationHistory h = new MarketValuationHistory();
            h.setIndexCode("SH000905");
            h.setTradeDate(d);
            h.setPeTtm(new BigDecimal("24.50"));
            h.setPePercentile(new BigDecimal("50.0"));
            fullDb.add(h);
        }
        when(valSvc.historyBetween(eq("SH000905"), eq(IndexFundPool.METHOD_CSINDEX_ROLLING_10Y), any(), any()))
                .thenReturn(fullDb);

        PeValuationSummary csi500 = resolver.resolveForInstrument(InstrumentCode.etf("510500", "SH"), null, null);
        assertThat(csi500.available()).isTrue();
        assertThat(csi500.hasHistory()).isTrue();
        assertThat(csi500.targetIndexCode()).isEqualTo("SH000905");
        assertThat(csi500.windows()).allMatch(PeHorizonWindow::covered);
        verify(offPool, never()).fetch(any());

        // 场景 B：159915（创业板ETF，蛋卷口径）本地仅 6 个月 -> 拉取蛋卷周频长历史并命中 30 分钟缓存
        List<MarketValuationHistory> thinDb = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            MarketValuationHistory h = new MarketValuationHistory();
            h.setIndexCode("SZ399006");
            h.setTradeDate(today.minusDays(90 - i * 3L));
            h.setPeTtm(new BigDecimal("31.20"));
            h.setPePercentile(new BigDecimal("40.0"));
            thinDb.add(h);
        }
        when(valSvc.historyBetween(eq("SZ399006"), eq(IndexFundPool.METHOD_DANJUAN), any(), any()))
                .thenReturn(thinDb);

        List<RollingPercentile.Point> danjuanWeekly = new ArrayList<>();
        for (LocalDate d = today.minusYears(10).minusDays(14); !d.isAfter(today); d = d.plusWeeks(1)) {
            danjuanWeekly.add(new RollingPercentile.Point(d, new BigDecimal("32.00")));
        }
        OffPoolIndexClient.Result djRes = OffPoolIndexClient.Result.ok(
                IndexFundPool.SOURCE_DANJUAN, "蛋卷口径", IndexFundPool.METHOD_DANJUAN, "创业板",
                new BigDecimal("32.00"), new BigDecimal("45.0"), today, danjuanWeekly);
        when(offPool.fetchDanjuanHistory("SZ399006")).thenReturn(djRes);

        PeValuationSummary cyb1 = resolver.resolveForInstrument(InstrumentCode.etf("159915", "SZ"), null, null);
        PeValuationSummary cyb2 = resolver.resolveForInstrument(InstrumentCode.etf("159915", "SZ"), null, null);
        assertThat(cyb1.available()).isTrue();
        assertThat(cyb1.frequency()).isEqualTo("weekly");
        assertThat(cyb1.windows()).allMatch(PeHorizonWindow::covered);
        assertThat(cyb2.currentPe()).isEqualByComparingTo("32.00");
        // 第二次调用命中进程内缓存，仅调用一次外网
        verify(offPool, times(1)).fetchDanjuanHistory("SZ399006");

        // 场景 C：518880（黄金ETF）客观无 PE -> 清晰返回 unavailable 说明
        MarketDataClient.EtfQuote goldQuote = new MarketDataClient.EtfQuote(
                "518880", "黄金ETF华安", new BigDecimal("6.100"), BigDecimal.ZERO,
                null, null, null, null, null, null, null, AltQuoteSource.PROVIDER_TENCENT, LocalDateTime.now());
        PeValuationSummary gold = resolver.resolveForInstrument(InstrumentCode.etf("518880", "SH"), null, goldQuote);
        assertThat(gold.available()).isFalse();
        assertThat(gold.note()).contains("商品、黄金");

        // 场景 D：A 股个股 600519 读本地 md_valuation_daily，零外呼；本地空时回退腾讯实时 PE 快照
        List<WarehouseRows.ValuationPoint> stockRows = new ArrayList<>();
        for (LocalDate d = today.minusYears(8); !d.isAfter(today); d = d.plusDays(4)) {
            stockRows.add(new WarehouseRows.ValuationPoint(
                    "STOCK:600519", d, new BigDecimal("25.40"), new BigDecimal("8.1"),
                    null, null, null, null, CodeLookupService.SOURCE_VALUEANALYSIS, LocalDateTime.now()));
        }
        when(repo.valuationSeries(eq("STOCK:600519"), eq(CodeLookupService.SOURCE_VALUEANALYSIS), any()))
                .thenReturn(stockRows);
        PeValuationSummary maotai = resolver.resolveForInstrument(InstrumentCode.stock("600519", "SH"), null, null);
        assertThat(maotai.available()).isTrue();
        assertThat(maotai.hasHistory()).isTrue();
        assertThat(maotai.windows().get(0).covered()).isTrue();
        assertThat(maotai.windows().get(2).covered()).isTrue();
        assertThat(maotai.windows().get(3).covered()).isFalse(); // 8 年不足 10 年，显式标 partial
        assertThat(maotai.windows().get(3).percentile()).isNotNull();

        when(repo.valuationSeries(eq("STOCK:300750"), eq(CodeLookupService.SOURCE_VALUEANALYSIS), any()))
                .thenReturn(List.of());
        MarketDataClient.EtfQuote catlQuote = new MarketDataClient.EtfQuote(
                "300750", "宁德时代", new BigDecimal("260.00"), BigDecimal.ONE,
                null, null, new BigDecimal("21.85"), new BigDecimal("4.2"), null,
                null, null, AltQuoteSource.PROVIDER_TENCENT, LocalDateTime.now());
        PeValuationSummary catl = resolver.resolveForInstrument(InstrumentCode.stock("300750", "SZ"), null, catlQuote);
        assertThat(catl.available()).isTrue();
        assertThat(catl.hasHistory()).isFalse();
        assertThat(catl.currentPe()).isEqualByComparingTo("21.85");

        // 场景 E：全球指标 纽约黄金 无 PE，标普 500 映射 SP500
        PeValuationSummary gc = resolver.resolveForGlobalSymbol("hf_GC");
        assertThat(gc.available()).isFalse();
        assertThat(gc.note()).contains("商品、外汇");
    }
}

package com.ai.daily.screener;

import com.ai.daily.entity.MarketValuationHistory;
import com.ai.daily.screener.GlobalBenchmarkKlineDTO.PeHorizonWindow;
import com.ai.daily.screener.GlobalBenchmarkKlineDTO.PeValuationSummary;
import com.ai.daily.screener.OffPoolIndexClient.CsindexMatch;
import com.ai.daily.screener.v2.FactsSnapshot;
import com.ai.daily.screener.v2.FundProfileClient;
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
import java.util.Map;
import java.util.Optional;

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
        assertThat(gold.note()).contains("黄金");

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

        // 场景 E：全球指标 纽约黄金 无 PE，纳斯达克综合提示右侧纳指ETF
        PeValuationSummary gc = resolver.resolveForGlobalSymbol("hf_GC");
        assertThat(gc.available()).isFalse();
        assertThat(gc.note()).contains("商品、外汇");

        PeValuationSummary ixic = resolver.resolveForGlobalSymbol("usIXIC");
        assertThat(ixic.available()).isFalse();
        assertThat(ixic.note()).contains("纳指ETF");
    }

    @Test
    void resolvesOffPoolEtfsViaTrackingTargetAndGlobalHangSengViaDanjuan() {
        IndexFundPool pool = new IndexFundPool(new ClassPathResource("screener/index-pool.json"));
        MarketValuationHistoryService valSvc = mock(MarketValuationHistoryService.class);
        WarehouseRepository repo = mock(WarehouseRepository.class);
        OffPoolIndexClient offPool = mock(OffPoolIndexClient.class);
        ScreenerCache cache = new ScreenerCache(15, 20, 60, 10);
        FundProfileClient profileClient = mock(FundProfileClient.class);
        EtfObservationStore obsStore = mock(EtfObservationStore.class);

        KlinePeValuationResolver resolver = new KlinePeValuationResolver(
                pool, valSvc, repo, offPool, cache, profileClient, obsStore);
        LocalDate today = LocalDate.now();

        // 1) 159928（消费ETF汇添富）不在 47 池内，但通过跟踪标的「中证主要消费指数」精确命中池内 SH000932
        when(obsStore.findTargetName("159928")).thenReturn(Optional.of("中证主要消费指数"));
        List<MarketValuationHistory> consDb = new ArrayList<>();
        for (LocalDate d = today.minusYears(10).minusMonths(3); !d.isAfter(today); d = d.plusDays(5)) {
            MarketValuationHistory h = new MarketValuationHistory();
            h.setIndexCode("SH000932");
            h.setTradeDate(d);
            h.setPeTtm(new BigDecimal("23.70"));
            h.setPePercentile(new BigDecimal("22.0"));
            consDb.add(h);
        }
        when(valSvc.historyBetween(eq("SH000932"), eq(IndexFundPool.METHOD_CSINDEX_ROLLING_10Y), any(), any()))
                .thenReturn(consDb);

        PeValuationSummary cons = resolver.resolveForInstrument(InstrumentCode.etf("159928", "SZ"), null, null);
        assertThat(cons.available()).isTrue();
        assertThat(cons.targetIndexCode()).isEqualTo("SH000932");
        assertThat(cons.windows()).allMatch(PeHorizonWindow::covered);
        verify(offPool, never()).searchCsindexByName(any());

        // 2) 159865（养殖ETF国泰）通过旗舰目录直连中证 930707 → 完整 10 年日频 PE（无需抓取基金页和名称搜索）
        List<RollingPercentile.Point> pigPe = new ArrayList<>();
        for (LocalDate d = today.minusYears(10).minusMonths(4); !d.isAfter(today); d = d.plusDays(3)) {
            pigPe.add(new RollingPercentile.Point(d, new BigDecimal("24.47")));
        }
        when(offPool.fetch(new OffPoolIndexResolver.Route(OffPoolIndexResolver.Source.CSINDEX, "930707", "中证口径")))
                .thenReturn(OffPoolIndexClient.Result.ok(
                        IndexFundPool.SOURCE_CSINDEX, "中证口径", IndexFundPool.METHOD_CSINDEX_ROLLING_10Y,
                        "中证畜牧养殖指数", new BigDecimal("24.47"), new BigDecimal("40.0"), today, pigPe));

        PeValuationSummary pig = resolver.resolveForInstrument(InstrumentCode.etf("159865", "SZ"), null, null);
        assertThat(pig.available()).isTrue();
        assertThat(pig.targetIndexCode()).isEqualTo("930707");
        assertThat(pig.currentPe()).isEqualByComparingTo("24.47");
        assertThat(pig.windows()).allMatch(PeHorizonWindow::covered);
        verify(offPool, never()).searchCsindexByName("中证畜牧养殖指数");

        // 2b) 513120（港股创新药ETF广发）直连中证 931787，不再因「港币」尾缀缺失 PE
        List<RollingPercentile.Point> hkBioPe = new ArrayList<>();
        for (LocalDate d = today.minusYears(5); !d.isAfter(today); d = d.plusDays(3)) {
            hkBioPe.add(new RollingPercentile.Point(d, new BigDecimal("28.50")));
        }
        when(offPool.fetch(new OffPoolIndexResolver.Route(OffPoolIndexResolver.Source.CSINDEX, "931787", "中证口径")))
                .thenReturn(OffPoolIndexClient.Result.ok(
                        IndexFundPool.SOURCE_CSINDEX, "中证口径", IndexFundPool.METHOD_CSINDEX_ROLLING_10Y,
                        "中证香港创新药", new BigDecimal("28.50"), new BigDecimal("45.0"), today, hkBioPe));
        PeValuationSummary hkBio = resolver.resolveForInstrument(InstrumentCode.etf("513120", "SH"), null, null);
        assertThat(hkBio.available()).isTrue();
        assertThat(hkBio.targetIndexCode()).isEqualTo("931787");

        // 3) 159530（机器人ETF，跟踪国证机器人产业）绝不误查中证；未注入国证客户端时诚实降级
        PeValuationSummary robot = resolver.resolveForInstrument(InstrumentCode.etf("159530", "SZ"), null, null);
        assertThat(robot.available()).isFalse();
        assertThat(robot.note()).contains("国证机器人产业");
        verify(offPool, never()).searchCsindexByName(any());

        // 3a) 513330（恒生互联网ETF华夏）客观无免费公开历史 PE 源时诚实说明跟踪标的
        PeValuationSummary hsiii = resolver.resolveForInstrument(InstrumentCode.etf("513330", "SH"), null, null);
        assertThat(hsiii.available()).isFalse();
        assertThat(hsiii.note()).contains("恒生互联网科技业指数");

        // 3b) 池外任意未入精选目录的 ETF 仍通过基金档案 + 港币清洗走动态中证检索
        when(obsStore.findTargetName("519999")).thenReturn(Optional.of("中证香港创新药港币指数"));
        assertThat(OffPoolIndexClient.cleanIndexName("中证香港创新药港币指数")).isEqualTo("中证香港创新药");
        assertThat(OffPoolIndexClient.cleanIndexName("中证港股通高股息投资港元指数")).isEqualTo("中证港股通高股息投资");
        when(offPool.searchCsindexByName("中证香港创新药港币指数"))
                .thenReturn(Optional.of(new CsindexMatch("931787", "港股创新药")));
        PeValuationSummary offCatalog = resolver.resolveForInstrument(InstrumentCode.etf("519999", "SH"), null, null);
        assertThat(offCatalog.available()).isTrue();
        assertThat(offCatalog.targetIndexCode()).isEqualTo("931787");

        // 4) 全球指标 hkHSI（恒生指数）命中蛋卷 HKHSI 10 年周频 PE
        List<RollingPercentile.Point> hsiPe = new ArrayList<>();
        for (LocalDate d = today.minusYears(10).minusDays(7); !d.isAfter(today); d = d.plusWeeks(1)) {
            hsiPe.add(new RollingPercentile.Point(d, new BigDecimal("10.06")));
        }
        when(offPool.fetchDanjuanHistory("HKHSI")).thenReturn(OffPoolIndexClient.Result.ok(
                IndexFundPool.SOURCE_DANJUAN, "蛋卷口径", IndexFundPool.METHOD_DANJUAN,
                "恒生指数", new BigDecimal("10.06"), new BigDecimal("35.0"), today, hsiPe));
        PeValuationSummary hsi = resolver.resolveForGlobalSymbol("hkHSI");
        assertThat(hsi.available()).isTrue();
        assertThat(hsi.targetIndexCode()).isEqualTo("HKHSI");
        assertThat(hsi.windows()).allMatch(PeHorizonWindow::covered);
    }

    @Test
    void labelsLongLowShortHighDivergenceInsteadOfMisleadingLow() {
        // 复现消费ETF场景：前 7 年 PE 高达 30~47，近 3 年回落到 17~22，最近反弹至 23.70
        // 10年分位约 28%（低），但近 1 年约 99%、近 3 年约 90%（高）-> 必须判为 DIVERGE / 长低短高，绝不能标「估值偏低」
        LocalDate end = LocalDate.of(2026, 12, 22);
        List<RollingPercentile.Point> pts = new ArrayList<>();
        int idx = 0;
        for (LocalDate d = end.minusYears(10).minusMonths(6); !d.isAfter(end); d = d.plusDays(3)) {
            BigDecimal pe;
            if (d.isBefore(end.minusYears(3))) {
                pe = BigDecimal.valueOf(28.0 + (idx % 180) * 0.1); // 28.0 ~ 45.9
            } else {
                pe = BigDecimal.valueOf(17.5 + (idx % 45) * 0.1);  // 17.5 ~ 21.9
            }
            pts.add(new RollingPercentile.Point(d, pe));
            idx++;
        }
        pts.set(pts.size() - 1, new RollingPercentile.Point(end, new BigDecimal("23.70")));

        PeValuationSummary summary = GlobalBenchmarkKlineRules.buildPeValuation(
                pts, "SH000932", "主要消费",
                IndexFundPool.SOURCE_CSINDEX, "中证官网（中证口径）", "daily", null);

        assertThat(summary.windows().get(0).percentile()).isGreaterThan(new BigDecimal("90.0"));
        assertThat(summary.windows().get(1).percentile()).isGreaterThan(new BigDecimal("90.0"));
        assertThat(summary.windows().get(3).percentile()).isLessThan(new BigDecimal("35.0"));
        assertThat(summary.valuationZone()).isEqualTo("DIVERGE");
        assertThat(summary.valuationLabel()).isEqualTo("长低短高");
        assertThat(summary.note()).contains("短期高位");
    }

    @Test
    void validatesEveryCatalogPoolAndCsindexPeRoute() {
        IndexFundPool pool = new IndexFundPool(new ClassPathResource("screener/index-pool.json"));
        long withPe = 0;
        for (MarketQuotesEtfCatalog.Entry e : MarketQuotesEtfCatalog.ALL) {
            if (MarketQuotesEtfCatalog.PE_POOL.equals(e.peSource())) {
                assertThat(pool.byIndexCode(e.peIndexCode()))
                        .as("pool index %s for ETF %s must exist", e.peIndexCode(), e.code())
                        .isNotNull();
                withPe++;
            } else if (MarketQuotesEtfCatalog.PE_CSINDEX.equals(e.peSource())) {
                assertThat(e.peIndexCode()).matches("[0-9A-Za-z]{6}");
                withPe++;
            } else if (MarketQuotesEtfCatalog.PE_DANJUAN.equals(e.peSource())) {
                assertThat(e.peIndexCode()).isNotBlank();
                withPe++;
            } else if (MarketQuotesEtfCatalog.PE_CNINDEX.equals(e.peSource())) {
                assertThat(e.peIndexCode()).matches("[0-9A-Za-z]{6}");
                withPe++;
            } else if (MarketQuotesEtfCatalog.PE_NIKKEI.equals(e.peSource())) {
                assertThat(e.peIndexCode()).isEqualTo(NikkeiValuationClient.INDEX_CODE_N225);
                withPe++;
            }
        }
        assertThat(withPe).isGreaterThanOrEqualTo(120L);
    }

    @Test
    void backfillsStockValuationOnDemandPersistsAndHandlesLossMakingOrCooldown() {
        IndexFundPool pool = new IndexFundPool(new ClassPathResource("screener/index-pool.json"));
        MarketValuationHistoryService valSvc = mock(MarketValuationHistoryService.class);
        WarehouseRepository repo = mock(WarehouseRepository.class);
        OffPoolIndexClient offPool = mock(OffPoolIndexClient.class);
        ScreenerCache cache = new ScreenerCache(15, 20, 60, 10);
        StockValuationClient stockClient = mock(StockValuationClient.class);

        KlinePeValuationResolver resolver = new KlinePeValuationResolver(
                pool, valSvc, repo, offPool, cache, null, null, stockClient, null, null);
        LocalDate today = LocalDate.now();

        // 1) 本地数仓为空 -> 按需拉取东财估值分析并落库，立即输出 1/3/5/10 年 PE 分位
        when(repo.valuationSeries(eq("STOCK:002475"), eq(CodeLookupService.SOURCE_VALUEANALYSIS), any()))
                .thenReturn(List.of());
        List<StockValuationClient.Point> fetchedPts = new ArrayList<>();
        for (LocalDate d = today.minusYears(8); !d.isAfter(today); d = d.plusDays(4)) {
            fetchedPts.add(new StockValuationClient.Point(d, new BigDecimal("20.50"), new BigDecimal("3.10"), new BigDecimal("47.00")));
        }
        when(stockClient.fetchHistory("002475"))
                .thenReturn(StockValuationClient.History.ok("002475", "立讯精密", fetchedPts, fetchedPts.size()));

        PeValuationSummary lux = resolver.resolveForInstrument(InstrumentCode.stock("002475", "SZ"), null, null);
        assertThat(lux.available()).isTrue();
        assertThat(lux.hasHistory()).isTrue();
        assertThat(lux.currentPe()).isEqualByComparingTo("20.50");
        assertThat(lux.windows().get(0).covered()).isTrue();
        assertThat(lux.windows().get(2).covered()).isTrue();
        verify(stockClient, times(1)).fetchHistory("002475");
        verify(repo, times(1)).upsertValuations(any());

        // 2) 最新财报持续亏损（最近 60 天 PE 全为 null）-> 不应把半年前的盈利 PE 当作当前 PE 误导展示
        List<WarehouseRows.ValuationPoint> lossRows = List.of(
                new WarehouseRows.ValuationPoint("STOCK:688001", today.minusDays(180), new BigDecimal("50.00"),
                        new BigDecimal("4.0"), null, null, null, null, CodeLookupService.SOURCE_VALUEANALYSIS, LocalDateTime.now()),
                new WarehouseRows.ValuationPoint("STOCK:688001", today.minusDays(170), new BigDecimal("48.00"),
                        new BigDecimal("3.9"), null, null, null, null, CodeLookupService.SOURCE_VALUEANALYSIS, LocalDateTime.now()),
                new WarehouseRows.ValuationPoint("STOCK:688001", today.minusDays(1), null,
                        new BigDecimal("3.5"), null, null, null, null, CodeLookupService.SOURCE_VALUEANALYSIS, LocalDateTime.now())
        );
        when(repo.valuationSeries(eq("STOCK:688001"), eq(CodeLookupService.SOURCE_VALUEANALYSIS), any()))
                .thenReturn(lossRows);
        PeValuationSummary loss = resolver.resolveForInstrument(InstrumentCode.stock("688001", "SH"), null, null);
        assertThat(loss.available()).isFalse();
        assertThat(loss.note()).contains("亏损");

        // 3) 触发东财限流 -> 进入冷却且优雅回退腾讯实时 PE 快照
        when(repo.valuationSeries(eq("STOCK:300308"), eq(CodeLookupService.SOURCE_VALUEANALYSIS), any()))
                .thenReturn(List.of());
        when(stockClient.fetchHistory("300308"))
                .thenThrow(new MarketDataException.MarketDataRateLimitedException("429", null));
        MarketDataClient.EtfQuote tcQuote = new MarketDataClient.EtfQuote(
                "300308", "中际旭创", new BigDecimal("140.00"), BigDecimal.ONE,
                null, null, new BigDecimal("17.10"), new BigDecimal("6.2"), null,
                null, null, AltQuoteSource.PROVIDER_TENCENT, LocalDateTime.now());
        PeValuationSummary cpo = resolver.resolveForInstrument(InstrumentCode.stock("300308", "SZ"), null, tcQuote);
        assertThat(cache.inCooldown(MarketDataClient.PROVIDER_EASTMONEY_DATACENTER)).isTrue();
        assertThat(cache.inCooldown(MarketDataClient.PROVIDER_EASTMONEY)).isFalse();
        assertThat(cpo.available()).isTrue();
        assertThat(cpo.hasHistory()).isFalse();
        assertThat(cpo.currentPe()).isEqualByComparingTo("17.10");
        assertThat(cpo.note()).contains("冷却");
    }

    @Test
    void parsesAndResolvesCnindexGuozhengAndNikkeiOfficialPer() {
        // 1) 国证官网 UTC queryDay 转上海交易日 & 目录解析
        LocalDate cniDate = CnindexValuationClient.parseQueryDay(Map.of("data", "2026-12-23T16:00:00.000+00:00"));
        assertThat(cniDate).isEqualTo(LocalDate.of(2026, 12, 24));
        Map<String, Object> cniJson = Map.of("data", Map.of("rows", List.of(
                Map.of("indexcode", "980022", "indexname", "机器人产业", "indexfullcname", "国证机器人产业指数",
                        "peDynamic", 47.969, "peStatic", 51.6932, "pb", 4.37, "closeingPoint", 2370.2357),
                Map.of("indexcode", "980017", "indexname", "国证芯片", "indexfullcname", "国证半导体芯片指数",
                        "peDynamic", 45.4836, "peStatic", 105.3236, "pb", 6.71, "closeingPoint", 12032.7199)
        )));
        Map<String, CnindexValuationClient.IndexValuation> cniCatalog = CnindexValuationClient.parseCatalog(cniJson, cniDate);
        assertThat(cniCatalog).containsKeys("980022", "980017");
        assertThat(cniCatalog.get("980022").peDynamic()).isEqualByComparingTo("47.969");
        assertThat(CnindexValuationClient.matchByName(cniCatalog.values(), "国证机器人产业指数"))
                .isNotNull()
                .extracting(CnindexValuationClient.IndexValuation::indexCode)
                .isEqualTo("980022");

        // 2) 日经官网月度 HTML 表格解析
        String nkHtml = "<table><tr><th>Date</th><th>Market Cap Basis</th><th>Index Weight Basis</th></tr>"
                + "<tr><td>Dec/23/2026</td><td>15.40</td><td>18.54</td></tr>"
                + "<tr><td>Dec/24/2026</td><td>15.49</td><td>18.67</td></tr></table>";
        List<NikkeiValuationClient.DailyPer> nkRows = NikkeiValuationClient.parseMonthlyPerHtml(nkHtml);
        assertThat(nkRows).hasSize(2);
        assertThat(nkRows.get(1).tradeDate()).isEqualTo(LocalDate.of(2026, 12, 24));
        assertThat(nkRows.get(1).indexWeightPer()).isEqualByComparingTo("18.67");

        // 3) 端到端路由：159530 国证机器人返回 47.97 并按日落库；513000 & znb_NKY 返回日经 10 年官方分位
        IndexFundPool pool = new IndexFundPool(new ClassPathResource("screener/index-pool.json"));
        MarketValuationHistoryService valSvc = mock(MarketValuationHistoryService.class);
        WarehouseRepository repo = mock(WarehouseRepository.class);
        OffPoolIndexClient offPool = mock(OffPoolIndexClient.class);
        ScreenerCache cache = new ScreenerCache(15, 20, 60, 10);
        CnindexValuationClient cniClient = mock(CnindexValuationClient.class);
        NikkeiValuationClient nkClient = mock(NikkeiValuationClient.class);

        when(cniClient.fetchCatalog()).thenReturn(cniCatalog);
        when(repo.valuationSeries(eq("INDEX:CNI980022"), eq(CnindexValuationClient.WAREHOUSE_SOURCE_CNINDEX), any()))
                .thenReturn(List.of());

        LocalDate today = LocalDate.now();
        List<WarehouseRows.ValuationPoint> nk10y = new ArrayList<>();
        for (LocalDate d = today.minusYears(10).minusMonths(2); !d.isAfter(today); d = d.plusDays(4)) {
            nk10y.add(new WarehouseRows.ValuationPoint(
                    NikkeiValuationClient.WAREHOUSE_KEY_N225, d, new BigDecimal("18.67"),
                    null, null, null, null, "NIKKEI_INDEX_WEIGHT_ROLLING_10Y",
                    NikkeiValuationClient.WAREHOUSE_SOURCE_NIKKEI, LocalDateTime.now()));
        }
        when(repo.valuationSeries(eq(NikkeiValuationClient.WAREHOUSE_KEY_N225), eq(NikkeiValuationClient.WAREHOUSE_SOURCE_NIKKEI), any()))
                .thenReturn(nk10y);

        KlinePeValuationResolver resolver = new KlinePeValuationResolver(
                pool, valSvc, repo, offPool, cache, null, null, null, cniClient, nkClient);

        PeValuationSummary robot = resolver.resolveForInstrument(InstrumentCode.etf("159530", "SZ"), null, null);
        assertThat(robot.available()).isTrue();
        assertThat(robot.currentPe()).isEqualByComparingTo("47.97");
        assertThat(robot.asOfDate()).isEqualTo("2026-12-24");
        assertThat(robot.targetIndexCode()).isEqualTo("980022");
        assertThat(robot.note()).contains("PB 4.37");
        verify(repo, times(1)).upsertValuations(any());

        PeValuationSummary n225Etf = resolver.resolveForInstrument(InstrumentCode.etf("513000", "SH"), null, null);
        assertThat(n225Etf.available()).isTrue();
        assertThat(n225Etf.hasHistory()).isTrue();
        assertThat(n225Etf.currentPe()).isEqualByComparingTo("18.67");
        assertThat(n225Etf.windows()).allMatch(PeHorizonWindow::covered);

        PeValuationSummary n225Global = resolver.resolveForGlobalSymbol("znb_NKY");
        assertThat(n225Global.available()).isTrue();
        assertThat(n225Global.hasHistory()).isTrue();
        assertThat(n225Global.targetIndexCode()).isEqualTo("N225");
    }

    @Test
    void picksExactCsindexEquityMatchAndRejectsBondsAndFalsePositives() {
        // 中证国防指数不能被中证国安截胡
        List<Map<String, Object>> defenseRows = List.of(
                Map.of("indexCode", "399813", "indexName", "中证国安", "assetsClassify", "股票", "currency", "人民币"),
                Map.of("indexCode", "399973", "indexName", "中证国防", "assetsClassify", "股票", "currency", "人民币")
        );
        assertThat(OffPoolIndexClient.pickBestCsindexMatch("中证国防指数", defenseRows))
                .contains(new CsindexMatch("399973", "中证国防"));

        // 科创板前缀规范化匹配 950125 科创半导体材料设备，且过滤固定收益债指
        List<Map<String, Object>> starSemiRows = List.of(
                Map.of("indexCode", "932229", "indexName", "科创半导体信用债", "assetsClassify", "固定收益", "currency", "人民币"),
                Map.of("indexCode", "950125", "indexName", "科创半导体材料设备", "assetsClassify", "股票", "currency", "人民币")
        );
        assertThat(OffPoolIndexClient.pickBestCsindexMatch("上证科创板半导体材料设备主题指数", starSemiRows))
                .contains(new CsindexMatch("950125", "科创半导体材料设备"));

        // 无关名称不得误匹配
        List<Map<String, Object>> unrelated = List.of(
                Map.of("indexCode", "399813", "indexName", "中证国安", "assetsClassify", "股票", "currency", "人民币")
        );
        assertThat(OffPoolIndexClient.pickBestCsindexMatch("中证国防指数", unrelated)).isEmpty();
    }

    @Test
    void enrichesStockAndEtfWithPbWindowsRoeValuationAnchorAndDivergenceSignal() {
        IndexFundPool pool = new IndexFundPool(new ClassPathResource("screener/index-pool.json"));
        MarketValuationHistoryService valSvc = mock(MarketValuationHistoryService.class);
        WarehouseRepository repo = mock(WarehouseRepository.class);
        OffPoolIndexClient offPool = mock(OffPoolIndexClient.class);
        ScreenerCache cache = new ScreenerCache(15, 20, 60, 10);
        EtfResearch etfResearch = mock(EtfResearch.class);

        KlinePeValuationResolver resolver = new KlinePeValuationResolver(
                pool, valSvc, repo, offPool, cache, null, null, null, null, null, etfResearch);
        LocalDate today = LocalDate.now();

        // 1) 券商ETF（512880 -> SZ399975）：PE 来自中证且处于高位（90%+），PB 来自蛋卷周频历史处于低位（<20%）
        //    -> 主锚 PB_ROE + pbWindows 完整 + ROE + PE高·PB低 背离提示
        List<MarketValuationHistory> secPeDb = new ArrayList<>();
        int idx = 0;
        for (LocalDate d = today.minusYears(10).minusMonths(3); !d.isAfter(today); d = d.plusDays(4)) {
            MarketValuationHistory h = new MarketValuationHistory();
            h.setIndexCode("SZ399975");
            h.setTradeDate(d);
            h.setPeTtm(BigDecimal.valueOf(14.0 + (idx % 120) * 0.1));
            secPeDb.add(h);
            idx++;
        }
        secPeDb.get(secPeDb.size() - 1).setPeTtm(new BigDecimal("35.00"));
        when(valSvc.historyBetween(eq("SZ399975"), eq(IndexFundPool.METHOD_CSINDEX_ROLLING_10Y), any(), any()))
                .thenReturn(secPeDb);

        when(offPool.fetchDanjuanCatalog()).thenReturn(List.of(
                new OffPoolIndexClient.DanjuanCatalogEntry(
                        "SZ399975", "证券公司",
                        new BigDecimal("1.12"), new BigDecimal("8.5"),
                        new BigDecimal("9.29"), new BigDecimal("2.43"), today)
        ));
        List<RollingPercentile.Point> secPbHist = new ArrayList<>();
        int pbIdx = 0;
        for (LocalDate d = today.minusYears(10).minusDays(7); !d.isAfter(today); d = d.plusWeeks(1)) {
            secPbHist.add(new RollingPercentile.Point(d, BigDecimal.valueOf(1.20 + (pbIdx % 100) * 0.01)));
            pbIdx++;
        }
        secPbHist.set(secPbHist.size() - 1, new RollingPercentile.Point(today, new BigDecimal("1.12")));
        when(offPool.fetchDanjuanPbHistory("SZ399975")).thenReturn(OffPoolIndexClient.Result.ok(
                IndexFundPool.SOURCE_DANJUAN, "蛋卷口径", IndexFundPool.METHOD_DANJUAN,
                "证券公司", new BigDecimal("1.12"), new BigDecimal("1.0"), today, secPbHist));

        PeValuationSummary broker = resolver.resolveForInstrument(InstrumentCode.etf("512880", "SH"), null, null);
        assertThat(broker.valuationAnchorCode()).isEqualTo(ValuationAnchorRules.ANCHOR_PB_ROE);
        assertThat(broker.valuationAnchorLabel()).isEqualTo("主看 PB+ROE");
        assertThat(broker.currentPb()).isEqualByComparingTo("1.12");
        assertThat(broker.pbWindows()).hasSize(4);
        assertThat(broker.pbPercentile()).isLessThan(new BigDecimal("10.0"));
        assertThat(broker.currentRoe()).isEqualByComparingTo("9.29");
        assertThat(broker.pePbSignalCode()).isEqualTo(ValuationAnchorRules.SIGNAL_PE_HIGH_PB_LOW);
        assertThat(broker.pePbSignalLabel()).isEqualTo("PE高·PB低");

        // 2) 亏损周期个股：最新无正值 PE，但本地 md_valuation_daily 有 8 年 PB 历史 + 财报低 ROE -> 依然返回 pbWindows 与 低PB·低ROE 提示
        List<WarehouseRows.ValuationPoint> lossCycleRows = new ArrayList<>();
        int sIdx = 0;
        for (LocalDate d = today.minusYears(8); !d.isAfter(today); d = d.plusDays(4)) {
            lossCycleRows.add(new WarehouseRows.ValuationPoint(
                    "STOCK:600019", d,
                    d.isAfter(today.minusDays(90)) ? null : new BigDecimal("15.0"),
                    BigDecimal.valueOf(0.85 + (sIdx % 80) * 0.01),
                    null, null, null, null, CodeLookupService.SOURCE_VALUEANALYSIS, LocalDateTime.now()));
            sIdx++;
        }
        lossCycleRows.set(lossCycleRows.size() - 1, new WarehouseRows.ValuationPoint(
                "STOCK:600019", today, null, new BigDecimal("0.72"),
                null, null, null, null, CodeLookupService.SOURCE_VALUEANALYSIS, LocalDateTime.now()));
        when(repo.valuationSeries(eq("STOCK:600019"), eq(CodeLookupService.SOURCE_VALUEANALYSIS), any()))
                .thenReturn(lossCycleRows);
        when(repo.financialsAvailableAsOf(eq("600019"), any(), eq(8))).thenReturn(List.of(
                new WarehouseRows.FinancialReport(
                        "600019", LocalDate.of(2025, 12, 31), "A", LocalDate.of(2026, 3, 28), LocalDate.of(2026, 3, 28),
                        null, null, null, null, new BigDecimal("3.80"), null, null, null,
                        null, null, null, null, null, null, null, null, null, "eastmoney-f10", LocalDateTime.now())
        ));
        WarehouseRows.Instrument steelMeta = new WarehouseRows.Instrument(
                "STOCK:600019", "STOCK", "SH", "600019", "宝钢股份", null,
                "钢铁", null, null, null, "ACTIVE", "eastmoney", LocalDateTime.now());

        PeValuationSummary steel = resolver.resolveForInstrument(InstrumentCode.stock("600019", "SH"), steelMeta, null);
        assertThat(steel.available()).isFalse();
        assertThat(steel.valuationAnchorCode()).isEqualTo(ValuationAnchorRules.ANCHOR_PB_ROE);
        assertThat(steel.currentPb()).isEqualByComparingTo("0.72");
        assertThat(steel.pbWindows()).hasSize(4);
        assertThat(steel.pbPercentile()).isLessThan(new BigDecimal("10.0"));
        assertThat(steel.currentRoe()).isEqualByComparingTo("3.80");
        assertThat(steel.roeSourceLabel()).isEqualTo("东财财报(年报)");
        assertThat(steel.pePbSignalCode()).isEqualTo(ValuationAnchorRules.SIGNAL_LOW_PB_LOW_ROE);

        // 3) 蛋卷未覆盖的 ETF（如 159865 养殖ETF -> 930707）通过本地 EtfResearch 零外呼回退成分股加权 ROE
        when(etfResearch.earnings(any(), any())).thenReturn(Map.of(
                "930707", new EtfResearch.Earnings(
                        "SUPPORTED", today.minusDays(5), LocalDate.of(2026, 9, 30),
                        10, new BigDecimal("72.0"), new BigDecimal("85.0"),
                        new BigDecimal("8.0"), new BigDecimal("12.0"), new BigDecimal("70.0"),
                        "ok", null, new BigDecimal("11.45"), new BigDecimal("72.0"))
        ));
        PeValuationSummary pig = resolver.resolveForInstrument(InstrumentCode.etf("159865", "SZ"), null, null);
        assertThat(pig.valuationAnchorCode()).isEqualTo(ValuationAnchorRules.ANCHOR_PB_ROE);
        assertThat(pig.currentRoe()).isEqualByComparingTo("11.45");
        assertThat(pig.roeSourceLabel()).contains("成分股加权");

        // 4) 黄金 ETF 归类 NON_EQUITY，不返回 PB/ROE/交叉信号
        PeValuationSummary gold = resolver.resolveForInstrument(InstrumentCode.etf("518880", "SH"), null, null);
        assertThat(gold.valuationAnchorCode()).isEqualTo(ValuationAnchorRules.ANCHOR_NON_EQUITY);
        assertThat(gold.currentPb()).isNull();
        assertThat(gold.currentRoe()).isNull();
        assertThat(gold.pePbSignalCode()).isNull();
    }

    @Test
    void parsesCsindexCnindexTopConstituentsAndBatchRoeAndComputesWeightedHarmonicPbRoe() {
        // 1) 中证 top10new 解析：保留 6 位 A 股权重、过滤 .HK 港股
        Map<String, Object> csiBody = Map.of(
                "code", "200",
                "success", true,
                "data", Map.of(
                        "updateDate", "2026-12-30",
                        "weightList", List.of(
                                Map.of("securityCode", "300498", "securityName", "温氏股份", "weight", 10.08, "tradeDate", "20261230"),
                                Map.of("securityCode", "002714", "securityName", "牧原股份", "preciseWeight", 9.88, "tradeDate", "20261230"),
                                Map.of("securityCode", "1919.HK", "securityName", "中远海控H", "weight", 5.0, "tradeDate", "20261230")
                        )
                )
        );
        List<OffPoolIndexClient.ConstituentWeight> parsedCsi = OffPoolIndexClient.parseCsindexTop10(csiBody);
        assertThat(parsedCsi).hasSize(2);
        assertThat(parsedCsi).extracting(OffPoolIndexClient.ConstituentWeight::stockCode)
                .containsExactly("300498", "002714");

        // 2) 国证 sample-detail 解析：按权重降序截前 limit 只
        Map<String, Object> cniBody = Map.of(
                "code", 200,
                "data", Map.of(
                        "rows", List.of(
                                Map.of("seccode", "300750", "secname", "宁德时代", "weight", "14.20", "dateStr", "2026-12-30"),
                                Map.of("seccode", "002594", "secname", "比亚迪", "weight", "15.39", "dateStr", "2026-12-30"),
                                Map.of("seccode", "002050", "secname", "三花智控", "weight", "7.12", "dateStr", "2026-12-30")
                        )
                )
        );
        List<OffPoolIndexClient.ConstituentWeight> parsedCni = CnindexValuationClient.parseTopConstituents(cniBody, 2);
        assertThat(parsedCni).extracting(OffPoolIndexClient.ConstituentWeight::stockCode)
                .containsExactly("002594", "300750");

        // 3) 批量 RPT_LICO_FN_CPD 解析：按代码分组倒序，忽略未来公告期
        Map<String, Object> roeBody = Map.of(
                "success", true,
                "result", Map.of(
                        "data", List.of(
                                Map.of("SECURITY_CODE", "300498", "REPORTDATE", "2026-09-30 00:00:00",
                                        "NOTICE_DATE", "2026-10-25 00:00:00", "WEIGHTAVG_ROE", -12.87),
                                Map.of("SECURITY_CODE", "300498", "REPORTDATE", "2025-12-31 00:00:00",
                                        "NOTICE_DATE", "2026-04-15 00:00:00", "WEIGHTAVG_ROE", 8.10),
                                Map.of("SECURITY_CODE", "002714", "REPORTDATE", "2026-09-30 00:00:00",
                                        "NOTICE_DATE", "2026-10-28 00:00:00", "WEIGHTAVG_ROE", -11.60)
                        )
                )
        );
        Map<String, List<StockFinancialClient.StockRoeSnapshot>> parsedRoe =
                StockFinancialClient.parseBatchLatestRoe(roeBody, LocalDate.of(2026, 12, 30));
        assertThat(parsedRoe.get("300498")).hasSize(2);
        assertThat(parsedRoe.get("300498").get(0).reportDate()).isEqualTo(LocalDate.of(2026, 9, 30));
        assertThat(parsedRoe.get("300498").get(0).roe()).isEqualByComparingTo("-12.87");

        // 4) 金融学标准调和平均 PB 验证：权 20(PB=2.0) + 权 20(PB=4.0) + 权 10(PB=1.0)
        //    sum(w)=50, sum(w/pb)=10+5+10=25 -> harmonic PB = 50/25 = 2.00（而非算术均值 2.60）
        List<OffPoolIndexClient.ConstituentWeight> cons = List.of(
                new OffPoolIndexClient.ConstituentWeight("300498", "温氏股份", new BigDecimal("20"), LocalDate.of(2026, 12, 30)),
                new OffPoolIndexClient.ConstituentWeight("002714", "牧原股份", new BigDecimal("20"), LocalDate.of(2026, 12, 30)),
                new OffPoolIndexClient.ConstituentWeight("002311", "海大集团", new BigDecimal("10"), LocalDate.of(2026, 12, 30))
        );
        KlinePeValuationResolver.WeightedPbEstimate pbEst = KlinePeValuationResolver.computeWeightedHarmonicPb(
                cons, Map.of(
                        "300498", new BigDecimal("2.0"),
                        "002714", new BigDecimal("4.0"),
                        "002311", new BigDecimal("1.0")
                ));
        assertThat(pbEst).isNotNull();
        assertThat(pbEst.pb()).isEqualByComparingTo("2.00");
        assertThat(pbEst.coveredWeightPct()).isEqualByComparingTo("50.0");
    }

    @Test
    void resolvesOffDanjuanCyclicalEtfPbHistoryLiveFallbackAndBatchRoe() {
        IndexFundPool pool = new IndexFundPool(new ClassPathResource("screener/index-pool.json"));
        MarketValuationHistoryService valSvc = mock(MarketValuationHistoryService.class);
        WarehouseRepository repo = mock(WarehouseRepository.class);
        OffPoolIndexClient offPool = mock(OffPoolIndexClient.class);
        ScreenerCache cache = new ScreenerCache(15, 20, 60, 10);
        CnindexValuationClient cniClient = mock(CnindexValuationClient.class);
        AltQuoteSource altQuote = mock(AltQuoteSource.class);
        StockFinancialClient finClient = mock(StockFinancialClient.class);

        KlinePeValuationResolver resolver = new KlinePeValuationResolver(
                pool, valSvc, repo, offPool, cache,
                null, null, null, cniClient, null, null, altQuote, finClient);
        LocalDate today = LocalDate.now();
        when(offPool.fetchDanjuanCatalog()).thenReturn(List.of());

        // 场景 1：159865 养殖ETF国泰（中证 930707，蛋卷未收录）
        //   - 本地 md_valuation_daily 已有前 3 大龙头 5 年日频 pb_mrq -> 直接合成 1/3/5 年 PB 分位
        //   - 批量 RPT_LICO_FN_CPD 返回 2026Q3 负 ROE -> 年化加权 ROE < 0，且触发 低PB·低ROE 或 PE高·PB低 信号
        List<RollingPercentile.Point> pigPe = new ArrayList<>();
        for (LocalDate d = today.minusYears(5); !d.isAfter(today); d = d.plusDays(4)) {
            pigPe.add(new RollingPercentile.Point(d, new BigDecimal("20.00")));
        }
        pigPe.set(pigPe.size() - 1, new RollingPercentile.Point(today, new BigDecimal("42.00")));
        when(offPool.fetch(new OffPoolIndexResolver.Route(OffPoolIndexResolver.Source.CSINDEX, "930707", "中证口径")))
                .thenReturn(OffPoolIndexClient.Result.ok(
                        IndexFundPool.SOURCE_CSINDEX, "中证口径", IndexFundPool.METHOD_CSINDEX_ROLLING_10Y,
                        "中证畜牧养殖", new BigDecimal("42.00"), new BigDecimal("95.0"), today, pigPe));

        List<OffPoolIndexClient.ConstituentWeight> pigCons = List.of(
                new OffPoolIndexClient.ConstituentWeight("300498", "温氏股份", new BigDecimal("25.0"), today),
                new OffPoolIndexClient.ConstituentWeight("002714", "牧原股份", new BigDecimal("25.0"), today),
                new OffPoolIndexClient.ConstituentWeight("002311", "海大集团", new BigDecimal("20.4"), today)
        );
        when(offPool.fetchCsindexTop10("930707")).thenReturn(pigCons);

        List<WarehouseRows.ValuationPoint> pigPbRows = new ArrayList<>();
        int k = 0;
        for (LocalDate d = today.minusYears(5); d.isBefore(today); d = d.plusDays(5)) {
            BigDecimal pbVal = BigDecimal.valueOf(2.60 + (k % 60) * 0.03);
            for (String sc : List.of("300498", "002714", "002311")) {
                pigPbRows.add(new WarehouseRows.ValuationPoint(
                        "STOCK:" + sc, d, null, pbVal, null, null, null, null,
                        CodeLookupService.SOURCE_VALUEANALYSIS, LocalDateTime.now()));
            }
            k++;
        }
        for (String sc : List.of("300498", "002714", "002311")) {
            pigPbRows.add(new WarehouseRows.ValuationPoint(
                    "STOCK:" + sc, today, null, new BigDecimal("2.10"), null, null, null, null,
                    CodeLookupService.SOURCE_VALUEANALYSIS, LocalDateTime.now()));
        }
        when(repo.valuationSeriesBatch(
                eq(List.of("STOCK:300498", "STOCK:002714", "STOCK:002311")),
                eq(CodeLookupService.SOURCE_VALUEANALYSIS), any()))
                .thenReturn(pigPbRows);
        when(repo.financialsAvailableAsOfBatch(any(), any(), any())).thenReturn(List.of());
        when(finClient.fetchBatchLatestRoe(eq(List.of("300498", "002714", "002311")))).thenReturn(Map.of(
                "300498", List.of(new StockFinancialClient.StockRoeSnapshot("300498", LocalDate.of(2026, 9, 30), LocalDate.of(2026, 10, 25), new BigDecimal("-12.00"))),
                "002714", List.of(new StockFinancialClient.StockRoeSnapshot("002714", LocalDate.of(2026, 9, 30), LocalDate.of(2026, 10, 28), new BigDecimal("-12.00"))),
                "002311", List.of(new StockFinancialClient.StockRoeSnapshot("002311", LocalDate.of(2026, 9, 30), LocalDate.of(2026, 10, 24), new BigDecimal("9.00")))
        ));

        PeValuationSummary pig = resolver.resolveForInstrument(InstrumentCode.etf("159865", "SZ"), null, null);
        assertThat(pig.valuationAnchorCode()).isEqualTo(ValuationAnchorRules.ANCHOR_PB_ROE);
        assertThat(pig.currentPb()).isEqualByComparingTo("2.10");
        assertThat(pig.pbWindows()).hasSize(4);
        assertThat(pig.pbPercentile()).isLessThan(new BigDecimal("10.0"));
        assertThat(pig.pbSourceLabel()).contains("前3大成分加权").contains("70%").contains("现权重回溯");
        assertThat(pig.currentRoe()).isLessThan(BigDecimal.ZERO);
        assertThat(pig.roeSourceLabel()).contains("前3大成分加权").contains("70%");
        assertThat(pig.roeReportDate()).isEqualTo("2026-09-30");
        assertThat(pig.pePbSignalCode()).isEqualTo(ValuationAnchorRules.SIGNAL_PE_HIGH_PB_LOW);

        // 场景 2：冷启动（本地无 md_valuation_daily）的 516970 基建ETF（中证 399995）-> 立即走腾讯实时 PB + 批量 ROE 出数
        when(offPool.fetchCsindexTop10("399995")).thenReturn(List.of(
                new OffPoolIndexClient.ConstituentWeight("601668", "中国建筑", new BigDecimal("25.0"), today),
                new OffPoolIndexClient.ConstituentWeight("601390", "中国中铁", new BigDecimal("20.0"), today),
                new OffPoolIndexClient.ConstituentWeight("601669", "中国电建", new BigDecimal("15.6"), today)
        ));
        when(repo.valuationSeriesBatch(
                eq(List.of("STOCK:601668", "STOCK:601390", "STOCK:601669")),
                eq(CodeLookupService.SOURCE_VALUEANALYSIS), any()))
                .thenReturn(List.of());
        when(altQuote.fetchTencentQuotesBySymbols(eq(List.of("sh601668", "sh601390", "sh601669")))).thenReturn(Map.of(
                "sh601668", new MarketDataClient.EtfQuote("601668", "中国建筑", BigDecimal.TEN, BigDecimal.ZERO,
                        null, null, new BigDecimal("5.5"), new BigDecimal("0.50"), null, null, null, AltQuoteSource.PROVIDER_TENCENT, LocalDateTime.now()),
                "sh601390", new MarketDataClient.EtfQuote("601390", "中国中铁", BigDecimal.TEN, BigDecimal.ZERO,
                        null, null, new BigDecimal("6.0"), new BigDecimal("0.50"), null, null, null, AltQuoteSource.PROVIDER_TENCENT, LocalDateTime.now()),
                "sh601669", new MarketDataClient.EtfQuote("601669", "中国电建", BigDecimal.TEN, BigDecimal.ZERO,
                        null, null, new BigDecimal("7.0"), new BigDecimal("0.50"), null, null, null, AltQuoteSource.PROVIDER_TENCENT, LocalDateTime.now())
        ));
        when(finClient.fetchBatchLatestRoe(eq(List.of("601668", "601390", "601669")))).thenReturn(Map.of(
                "601668", List.of(new StockFinancialClient.StockRoeSnapshot("601668", LocalDate.of(2025, 12, 31), LocalDate.of(2026, 4, 20), new BigDecimal("8.00"))),
                "601390", List.of(new StockFinancialClient.StockRoeSnapshot("601390", LocalDate.of(2025, 12, 31), LocalDate.of(2026, 4, 20), new BigDecimal("7.00"))),
                "601669", List.of(new StockFinancialClient.StockRoeSnapshot("601669", LocalDate.of(2025, 12, 31), LocalDate.of(2026, 4, 20), new BigDecimal("6.00")))
        ));
        PeValuationSummary infra = resolver.resolveForInstrument(InstrumentCode.etf("516970", "SH"), null, null);
        assertThat(infra.valuationAnchorCode()).isEqualTo(ValuationAnchorRules.ANCHOR_PB_ROE);
        assertThat(infra.currentPb()).isEqualByComparingTo("0.50");
        assertThat(infra.pbSourceLabel()).contains("前3大成分加权").contains("61%");
        assertThat(infra.currentRoe()).isGreaterThan(new BigDecimal("6.50"));

        // 场景 3：国证 ETF（159755 国证电池 980032）-> 保留国证官网官方 PB，同时通过国证成分股补齐年化加权 ROE
        when(cniClient.fetchCatalog()).thenReturn(Map.of(
                "980032", new CnindexValuationClient.IndexValuation(
                        "980032", "国证电池", "国证新能源车电池指数",
                        new BigDecimal("25.50"), new BigDecimal("26.00"),
                        new BigDecimal("2.42"), new BigDecimal("3500"), today)
        ));
        when(cniClient.fetchTopConstituents("980032", 10)).thenReturn(List.of(
                new OffPoolIndexClient.ConstituentWeight("002594", "比亚迪", new BigDecimal("15.39"), today),
                new OffPoolIndexClient.ConstituentWeight("300750", "宁德时代", new BigDecimal("14.20"), today),
                new OffPoolIndexClient.ConstituentWeight("002050", "三花智控", new BigDecimal("7.12"), today)
        ));
        when(finClient.fetchBatchLatestRoe(eq(List.of("002594", "300750", "002050")))).thenReturn(Map.of(
                "002594", List.of(new StockFinancialClient.StockRoeSnapshot("002594", LocalDate.of(2025, 12, 31), LocalDate.of(2026, 3, 25), new BigDecimal("22.00"))),
                "300750", List.of(new StockFinancialClient.StockRoeSnapshot("300750", LocalDate.of(2025, 12, 31), LocalDate.of(2026, 3, 25), new BigDecimal("24.00"))),
                "002050", List.of(new StockFinancialClient.StockRoeSnapshot("002050", LocalDate.of(2025, 12, 31), LocalDate.of(2026, 3, 25), new BigDecimal("16.00")))
        ));
        PeValuationSummary battery = resolver.resolveForInstrument(InstrumentCode.etf("159755", "SZ"), null, null);
        assertThat(battery.currentPb()).isEqualByComparingTo("2.42");
        assertThat(battery.pbSourceLabel()).isEqualTo("国证官网");
        assertThat(battery.currentRoe()).isGreaterThan(new BigDecimal("20.00"));
        assertThat(battery.roeSourceLabel()).contains("前3大成分加权");
    }

    @Test
    void parsesFundHoldingsHkPbHkRoeAndResolvesHkEtfAndOffPoolStockValuation() {
        // 1) 天天基金 F10 季报持仓解析：精确按表头定位「占净值比例」，不被「涨跌幅」% 干扰，支持 5 位港股与 6 位 A 股
        String fundHtml = "var apidata={ content:\"<div class='box'><h4>截止至：<font class='px12'>2026-09-30</font></h4>"
                + "<table class='w782 comm tzxq'><thead><tr>"
                + "<th>序号</th><th>股票代码</th><th>股票名称</th><th>最新价</th><th>涨跌幅</th><th>相关资讯</th><th>占净值比例</th><th>持股数</th><th>持仓市值</th>"
                + "</tr></thead><tbody>"
                + "<tr><td>1</td><td><a>01919</a></td><td><a>中远海控</a></td><td>14.20</td><td>+2.50%</td><td>变动</td><td>10.00%</td><td>890</td><td>12655</td></tr>"
                + "<tr><td>2</td><td><a>03877</a></td><td><a>中国船舶租赁</a></td><td>2.10</td><td>-1.10%</td><td>变动</td><td>10.00%</td><td>500</td><td>1050</td></tr>"
                + "<tr><td>3</td><td><a>00998</a></td><td><a>中信银行</a></td><td>6.30</td><td>+0.80%</td><td>变动</td><td>10.00%</td><td>700</td><td>4410</td></tr>"
                + "</tbody></table></div>\"};";
        List<OffPoolIndexClient.ConstituentWeight> parsedHoldings = OffPoolIndexClient.parseFundTop10Holdings(fundHtml);
        assertThat(parsedHoldings).hasSize(3);
        assertThat(parsedHoldings).extracting(OffPoolIndexClient.ConstituentWeight::stockCode)
                .containsExactly("01919", "03877", "00998");
        assertThat(parsedHoldings.get(0).weightPct()).isEqualByComparingTo("10.00");
        assertThat(parsedHoldings.get(0).tradeDate()).isEqualTo(LocalDate.of(2026, 9, 30));

        // 2) 腾讯港股 PB 解析（字段 [58] PB + [30] 日期）
        String[] fields = new String[60];
        java.util.Arrays.fill(fields, "");
        fields[1] = "中远海控";
        fields[30] = "2026/12/31 12:00:00";
        fields[58] = "0.76";
        String hkBody = "v_hk01919=\"" + String.join("~", fields) + "\";";
        Map<String, AltQuoteSource.HkPbQuote> parsedHkPb = new java.util.LinkedHashMap<>();
        AltQuoteSource.parseTencentHkPbQuotes(hkBody, parsedHkPb);
        assertThat(parsedHkPb).containsKey("01919");
        assertThat(parsedHkPb.get("01919").pb()).isEqualByComparingTo("0.76");
        assertThat(parsedHkPb.get("01919").asOfDate()).isEqualTo(LocalDate.of(2026, 12, 31));

        // 3) 东财港股 RPT_HKF10_FN_MAININDICATOR 批量年化 ROE 解析
        Map<String, Object> hkRoeBody = Map.of(
                "success", true,
                "result", Map.of(
                        "data", List.of(
                                Map.of("SECURITY_CODE", "01919", "REPORT_DATE", "2026-06-30 00:00:00",
                                        "ROE_YEARLY", 14.50, "ROE_AVG", 7.25),
                                Map.of("SECURITY_CODE", "01919", "REPORT_DATE", "2025-12-31 00:00:00",
                                        "ROE_YEARLY", 11.00, "ROE_AVG", 11.00),
                                Map.of("SECURITY_CODE", "03877", "REPORT_DATE", "2025-12-31 00:00:00",
                                        "ROE_AVG", 12.00)
                        )
                )
        );
        Map<String, StockFinancialClient.StockRoeSnapshot> parsedHkRoe =
                StockFinancialClient.parseBatchHkLatestRoe(hkRoeBody, LocalDate.of(2026, 12, 31));
        assertThat(parsedHkRoe.get("01919").roe()).isEqualByComparingTo("14.50");
        assertThat(parsedHkRoe.get("03877").roe()).isEqualByComparingTo("12.00");

        // 4) 端到端：港股通央企红利ETF（513920）通过前十大港股持仓兜底输出加权调和 PB 与官方年化 ROE
        IndexFundPool pool = new IndexFundPool(new ClassPathResource("screener/index-pool.json"));
        MarketValuationHistoryService valSvc = mock(MarketValuationHistoryService.class);
        WarehouseRepository repo = mock(WarehouseRepository.class);
        OffPoolIndexClient offPool = mock(OffPoolIndexClient.class);
        ScreenerCache cache = new ScreenerCache(15, 20, 60, 10);
        AltQuoteSource altQuote = mock(AltQuoteSource.class);
        StockFinancialClient finClient = mock(StockFinancialClient.class);

        KlinePeValuationResolver resolver = new KlinePeValuationResolver(
                pool, valSvc, repo, offPool, cache,
                null, null, null, null, null, null, altQuote, finClient);
        LocalDate today = LocalDate.now();
        when(offPool.fetchDanjuanCatalog()).thenReturn(List.of());
        when(offPool.fetchFundTop10Holdings("513920")).thenReturn(parsedHoldings);
        when(altQuote.fetchTencentHkPbMap(eq(List.of("01919", "03877", "00998")))).thenReturn(Map.of(
                "01919", new AltQuoteSource.HkPbQuote("01919", new BigDecimal("1.00"), today),
                "03877", new AltQuoteSource.HkPbQuote("03877", new BigDecimal("0.50"), today),
                "00998", new AltQuoteSource.HkPbQuote("00998", new BigDecimal("1.00"), today)
        ));
        when(finClient.fetchBatchHkLatestRoe(eq(List.of("01919", "03877", "00998")))).thenReturn(Map.of(
                "01919", new StockFinancialClient.StockRoeSnapshot("01919", LocalDate.of(2026, 6, 30), null, new BigDecimal("14.00")),
                "03877", new StockFinancialClient.StockRoeSnapshot("03877", LocalDate.of(2026, 6, 30), null, new BigDecimal("12.00")),
                "00998", new StockFinancialClient.StockRoeSnapshot("00998", LocalDate.of(2026, 6, 30), null, new BigDecimal("10.00"))
        ));

        // 调和 PB = 30 / (10/1 + 10/0.5 + 10/1) = 30 / 40 = 0.75；加权 ROE = (14+12+10)/3 = 12.00%
        PeValuationSummary hkDivEtf = resolver.resolveForInstrument(InstrumentCode.etf("513920", "SH"), null, null);
        assertThat(hkDivEtf.currentPb()).isEqualByComparingTo("0.75");
        assertThat(hkDivEtf.pbSourceLabel()).contains("前3大港股持仓加权").contains("30%");
        assertThat(hkDivEtf.currentRoe()).isEqualByComparingTo("12.00");
        assertThat(hkDivEtf.roeSourceLabel()).contains("前3大港股持仓加权").contains("30%");

        // 5) 端到端：未入仓 A 股个股（002156）本地无估值/财报且无 liveQuote.pb -> 腾讯 PB 兜底 + 按需单次拉取官方 ROE 且命中缓存
        when(repo.valuationSeries(eq("STOCK:002156"), eq(CodeLookupService.SOURCE_VALUEANALYSIS), any()))
                .thenReturn(List.of());
        when(repo.financialsAvailableAsOf(eq("002156"), any(), eq(8))).thenReturn(List.of());
        when(altQuote.fetchTencentQuotesBySymbols(eq(List.of("sz002156")))).thenReturn(Map.of(
                "sz002156", new MarketDataClient.EtfQuote("002156", "通富微电", new BigDecimal("28.50"), BigDecimal.ONE,
                        null, null, new BigDecimal("42.00"), new BigDecimal("2.85"), null, null, null,
                        AltQuoteSource.PROVIDER_TENCENT, LocalDateTime.now())
        ));
        when(finClient.fetchBatchLatestRoe(eq(List.of("002156")))).thenReturn(Map.of(
                "002156", List.of(new StockFinancialClient.StockRoeSnapshot(
                        "002156", LocalDate.of(2025, 12, 31), LocalDate.of(2026, 4, 20), new BigDecimal("9.65")))
        ));
        PeValuationSummary stock1 = resolver.resolveForInstrument(InstrumentCode.stock("002156", "SZ"), null, null);
        PeValuationSummary stock2 = resolver.resolveForInstrument(InstrumentCode.stock("002156", "SZ"), null, null);
        assertThat(stock1.currentPb()).isEqualByComparingTo("2.85");
        assertThat(stock1.pbSourceLabel()).isEqualTo("腾讯实时行情");
        assertThat(stock1.currentRoe()).isEqualByComparingTo("9.65");
        assertThat(stock1.roeSourceLabel()).isEqualTo("东财财报(年报)");
        assertThat(stock2.currentRoe()).isEqualByComparingTo("9.65");
        verify(finClient, times(1)).fetchBatchLatestRoe(eq(List.of("002156")));
    }
}

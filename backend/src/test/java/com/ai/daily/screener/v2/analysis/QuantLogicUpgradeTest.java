package com.ai.daily.screener.v2.analysis;

import com.ai.daily.screener.AltQuoteSource;
import com.ai.daily.screener.EtfResearch;
import com.ai.daily.screener.IndexFundPool;
import com.ai.daily.screener.MarketDataClient;
import com.ai.daily.screener.PricePosition;
import com.ai.daily.screener.ScreenerCache;
import com.ai.daily.screener.ScreenerParams;
import com.ai.daily.screener.ScreeningRules;
import com.ai.daily.screener.StockFinancialClient;
import com.ai.daily.screener.StockProspectRules;
import com.ai.daily.screener.StockRow;
import com.ai.daily.screener.StockValuationClient;
import com.ai.daily.screener.v2.DataStatus;
import com.ai.daily.screener.v2.FactsSnapshot;
import com.ai.daily.screener.v2.OnDemandSyncService;
import com.ai.daily.warehouse.InstrumentCode;
import com.ai.daily.warehouse.WarehouseProperties;
import com.ai.daily.warehouse.WarehouseRepository;
import com.ai.daily.warehouse.WarehouseRows;
import com.ai.daily.warehouse.WarehouseSchemaGuard;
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
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 第一站 & 第二站核心量化逻辑与防风控升级专项回归测试（ADR-023）。
 */
class QuantLogicUpgradeTest {

    // ==================================================================
    // 1. 前复权（QFQ）除权断层检测与自动全量修正
    // ==================================================================

    @Test
    void qfqDriftDetectorIdentifiesExDividendShiftAndIgnoresNormalNoise() {
        LocalDate d1 = LocalDate.of(2026, 10, 10);
        LocalDate d2 = LocalDate.of(2026, 10, 11);
        List<WarehouseRows.PriceBar> local = List.of(
                bar("STOCK:600519", d1, "100.00"),
                bar("STOCK:600519", d2, "101.00")
        );
        // 正常同口径无漂移（偏差 0.02% < 0.1%）
        List<MarketDataClient.KlineRow> normal = List.of(
                kline(d1, "100.01"),
                kline(d2, "101.00")
        );
        assertThat(OnDemandSyncService.hasQfqAdjustmentDrift(local, normal)).isFalse();

        // 分红除权导致旧前复权收盘价整体下调 5%
        List<MarketDataClient.KlineRow> exDividend = List.of(
                kline(d1, "95.00"),
                kline(d2, "95.95")
        );
        assertThat(OnDemandSyncService.hasQfqAdjustmentDrift(local, exDividend)).isTrue();
    }

    @Test
    void onDemandSyncUpgradesToFullKlineFetchWhenIncrementalDetectsQfqDrift() {
        MarketDataClient marketDataClient = mock(MarketDataClient.class);
        AltQuoteSource altQuoteSource = mock(AltQuoteSource.class);
        StockValuationClient valuationClient = mock(StockValuationClient.class);
        StockFinancialClient financialClient = mock(StockFinancialClient.class);
        WarehouseRepository repo = mock(WarehouseRepository.class);
        ScreenerCache cache = new ScreenerCache(15, 20, 60, 10);
        WarehouseProperties props = new WarehouseProperties();
        props.setOnDemandEnabled(true);
        props.setCoreBudgetMs(3500);
        IndexFundPool pool = new IndexFundPool(new ClassPathResource("screener/index-pool.json"));

        LocalDate today = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"));
        LocalDate tenDaysAgo = today.minusDays(10);

        StockRow quote = new StockRow();
        quote.setCode("600519");
        quote.setName("贵州茅台");
        quote.setPrice(new BigDecimal("1480.00"));
        when(marketDataClient.fetchQuotes(List.of("1.600519"))).thenReturn(Map.of("600519", quote));

        when(repo.latestPriceDate("STOCK:600519")).thenReturn(tenDaysAgo.toString());
        when(repo.latestPriceDate("ETF:510300")).thenReturn(today.toString());
        when(repo.countPrices("STOCK:600519")).thenReturn(1500L);
        when(repo.existingPriceSources("STOCK:600519", "QFQ")).thenReturn(List.of("eastmoney-kline"));
        // 本地重叠交易日收盘价是除权前的 1550.00
        when(repo.latestPrices(eq("STOCK:600519"), eq("QFQ"), anyInt()))
                .thenReturn(List.of(bar("STOCK:600519", tenDaysAgo, "1550.00")));
        // 增量 90 根返回的新前复权收盘价因 5% 分红下调为 1472.50 → 触发漂移检测
        when(marketDataClient.fetchKlineRows("1.600519", 90))
                .thenReturn(MarketDataClient.KlineRowsOutcome.ok(List.of(
                        kline(tenDaysAgo, "1472.50"),
                        kline(today, "1480.00"))));
        // 升级全量 2600 根
        when(marketDataClient.fetchKlineRows("1.600519", 2600))
                .thenReturn(MarketDataClient.KlineRowsOutcome.ok(List.of(
                        kline(tenDaysAgo.minusYears(3), "900.00"),
                        kline(tenDaysAgo, "1472.50"),
                        kline(today, "1480.00"))));

        when(repo.latestValuation(eq("STOCK:600519"), anyString()))
                .thenReturn(Optional.of(new WarehouseRows.ValuationPoint(
                        "STOCK:600519", today, new BigDecimal("21.0"), new BigDecimal("7.5"),
                        null, null, new BigDecimal("1480"), null,
                        StockProspectRules.VALUATION_SOURCE, LocalDateTime.now())));
        when(repo.financialsAvailableAsOf(eq("600519"), any(), anyInt())).thenReturn(List.of(
                fin("600519", today.minusMonths(2), "Q3", "100", "20", "25", "20", "100", "15")));
        when(repo.moneyflow("600519", 1)).thenReturn(List.of());

        OnDemandSyncService svc = new OnDemandSyncService(
                marketDataClient, altQuoteSource, valuationClient, financialClient, repo, cache, props, pool);

        OnDemandSyncService.SyncReport report = svc.sync(InstrumentCode.stock("600519", "SH"), null);

        verify(marketDataClient).fetchKlineRows("1.600519", 90);
        verify(marketDataClient).fetchKlineRows("1.600519", 2600);
        assertThat(report.notes()).anyMatch(n -> n.contains("除权除息"));
    }

    // ==================================================================
    // 2. DecisionEngine 位置与趋势解耦 & 海外 ETF 豁免 + 高溢价拦截
    // ==================================================================

    @Test
    void bubbleRallyWithHighValuationAndHighPriceMustBeClassifiedAsHighNotNeutral() {
        // 估值分位 95% + 一年价格分位 99% + 主升浪站上 MA250 暴涨（趋势 +1）
        // 旧逻辑会把 (-1) + (-1) + (+1) = -1 误判为 NEUTRAL/HOLD；新逻辑必须稳判 HIGH / WAIT_PULLBACK
        FactsSnapshot base = AnalysisFixtures.healthyStock();
        List<WarehouseRows.PriceBar> rising = new ArrayList<>();
        LocalDate start = AnalysisFixtures.PRICE_AS_OF.minusDays(400);
        for (int i = 0; i < 300; i++) {
            BigDecimal close = BigDecimal.valueOf(50 + i * 0.5);
            rising.add(bar("600519", start.plusDays(i), close.toPlainString()));
        }
        List<WarehouseRows.ValuationPoint> highVals = new ArrayList<>();
        for (int i = 0; i < 946; i++) {
            BigDecimal pe = i == 945 ? BigDecimal.valueOf(29.8)
                    : BigDecimal.valueOf(10 + (i % 100) * 0.2);
            highVals.add(new WarehouseRows.ValuationPoint("600519",
                    AnalysisFixtures.PRICE_AS_OF.minusDays(2L * (945 - i)),
                    pe, BigDecimal.valueOf(3), null, null, BigDecimal.valueOf(199.5),
                    null, "eastmoney-valueanalysis", LocalDateTime.of(2026, 10, 16, 18, 0)));
        }
        FactsSnapshot.Quote q = base.quote().data();
        FactsSnapshot bubble = new FactsSnapshot(base.inputCode(), base.instrument(), base.identity(),
                FactsSnapshot.Domain.ok(new FactsSnapshot.Quote(q.provider(), q.providerLabel(),
                        BigDecimal.valueOf(199.5), BigDecimal.ONE, q.amount(), q.turnoverRate(),
                        q.totalMarketCap(), BigDecimal.valueOf(29.8), BigDecimal.valueOf(3),
                        q.dividendYield(), q.asOf()), AnalysisFixtures.PRICE_AS_OF.toString()),
                base.fundProfile(),
                FactsSnapshot.Domain.ok(rising, AnalysisFixtures.PRICE_AS_OF.toString()),
                FactsSnapshot.Domain.ok(highVals, AnalysisFixtures.PRICE_AS_OF.toString()),
                base.indexValuation(), base.financials(), base.moneyflow(),
                base.indexProfile(), base.industry(), base.events(),
                false, 0, true, "bubble1", "2026-10-18T10:00:00", null);

        AnalysisResult res = InvestmentAnalysisService.analyze(bubble, AnalysisFixtures.TODAY);
        Decision decision = DecisionEngine.evaluate(bubble, res.score(), res.verdict(), res.buyZone());

        assertThat(decision.position().key()).isEqualTo("HIGH");
        assertThat(decision.timing().key()).isEqualTo("WAIT_PULLBACK");
        assertThat(decision.action().key()).isEqualTo("WAIT");
    }

    @Test
    void overseasEtfExemptsAShareEarningsGateAndBlocksHighQdiiPremium() {
        FactsSnapshot lowNdx = overseasEtfLowStabilizing(new BigDecimal("0.30"));
        AnalysisResult resLow = InvestmentAnalysisService.analyze(lowNdx, AnalysisFixtures.TODAY);
        Decision decLow = DecisionEngine.evaluate(lowNdx, resLow.score(), resLow.verdict(), resLow.buyZone());

        assertThat(DecisionEngine.isOverseasEtf(lowNdx)).isTrue();
        assertThat(decLow.position().key()).isEqualTo("LOW");
        assertThat(decLow.timing().key()).isEqualTo("ACCUMULATE");
        assertThat(decLow.action().key()).isEqualTo("BUILD_GRADUALLY");

        // 同一只纳指 ETF 当实时溢价率高达 +5.2% 时，硬阻断场内建仓并提示高溢价风险
        FactsSnapshot highPremiumNdx = overseasEtfLowStabilizing(new BigDecimal("5.20"));
        AnalysisResult resPrem = InvestmentAnalysisService.analyze(highPremiumNdx, AnalysisFixtures.TODAY);
        Decision decPrem = DecisionEngine.evaluate(highPremiumNdx, resPrem.score(), resPrem.verdict(), resPrem.buyZone());

        assertThat(decPrem.timing().key()).isEqualTo("WAIT_PULLBACK");
        assertThat(decPrem.action().key()).isEqualTo("WAIT");
        assertThat(decPrem.risks()).extracting(Reason::text).anyMatch(t -> t.contains("溢价率"));
    }

    // ==================================================================
    // 3. TTM / 年报财务口径修复（消除 Q1 季报 4 倍应收与季节性 OCF 误杀）
    // ==================================================================

    @Test
    void q1SeasonalNegativeOcfAndStockVsFlowReceivableUseExactTtm() {
        List<WarehouseRows.FinancialReport> reports = List.of(
                // 2026 Q1：单季营收 250、单季净利 50、单季 OCF -20（季节性流出）、期末应收 150、单季 ROE 7%、净资产 750
                fin("600888", LocalDate.of(2026, 3, 31), "Q1", "250", "50", "-20", "7.0", "750", "150"),
                // 2025 年报：全年营收 1000、全年净利 200、全年 OCF 240、年报 ROE 28%、净资产 720
                fin("600888", LocalDate.of(2025, 12, 31), "ANNUAL", "1000", "200", "240", "28.0", "720", "140"),
                // 2025 Q1：上年一季营收 220、净利 45、OCF -15、净资产 680
                fin("600888", LocalDate.of(2025, 3, 31), "Q1", "220", "45", "-15", "6.6", "680", "130"),
                // 2022 年报用于 3 年 CAGR
                fin("600888", LocalDate.of(2022, 12, 31), "ANNUAL", "650", "120", "150", "24.0", "500", "90")
        );

        FinancialMetricsMath.AnnualizedMetrics m = FinancialMetricsMath.compute(reports);
        // TTM 营收 = 250 + 1000 - 220 = 1030 → 应收/TTM 营收 = 150/1030 ≈ 14.56%（绝不是 150/250 = 60%！）
        assertThat(m.receivableToRevenuePct()).isBetween(new BigDecimal("14"), new BigDecimal("15"));
        // TTM OCF = -20 + 240 - (-15) = 235；TTM 净利 = 50 + 200 - 45 = 205 → OCF/净利 ≈ 1.15x
        assertThat(m.ocfToNetProfit()).isBetween(new BigDecimal("1.10"), new BigDecimal("1.20"));
        assertThat(m.ocfFullYear()).isTrue();
        // TTM ROE = 205 / ((750 + 680)/2) ≈ 28.67%（绝不是单季 7%！）
        assertThat(m.roe()).isBetween(new BigDecimal("27"), new BigDecimal("30"));

        // 传入 StockProspectRules 不应因为 Q1 单季负 OCF 或单季营收小被误杀为 WATCH_RISK
        StockRow row = new StockRow();
        row.setCode("600888");
        row.setName("测试优质蓝筹");
        row.setPeTtm(new BigDecimal("14.0"));
        row.setRevenueGrowth(new BigDecimal("13.6"));
        row.setProfitGrowth(new BigDecimal("11.1"));
        row.setRoe(new BigDecimal("28.0"));
        row.setGrossMargin(new BigDecimal("40.0"));
        row.setDividendYield(new BigDecimal("3.0"));
        PricePosition pos = new PricePosition();
        pos.setAvailable(true);
        pos.setPricePercentile(new BigDecimal("25"));
        pos.setThreeYearCagr(new BigDecimal("10"));
        pos.setFiveYearCagr(new BigDecimal("12"));
        pos.setMaxDrawdownThreeYear(new BigDecimal("20"));
        pos.setThreeYearDrawdownRecovered(true);

        StockProspectRules.StockProspect prospect = StockProspectRules.assess(
                row, ScreeningRules.Bucket.STEADY, pos, new EtfResearch.StockWarehouseData(reports, List.of()));
        assertThat(prospect.verdict()).isNotEqualTo("WATCH_RISK");
        assertThat(prospect.receivableRatio()).isLessThan(new BigDecimal("20"));
        assertThat(prospect.ocfToNetProfit()).isGreaterThan(BigDecimal.ONE);
    }

    // ==================================================================
    // 4. 接通六维评分 3 个已有数据维度（个股同行 / ETF 折溢价 / 指数盈利与景气）
    // ==================================================================

    @Test
    void sixDimensionScoreActivatesPeersPremiumAndIndexEarningsIndustryWhenPresent() {
        // (a) 个股行业同行维度激活
        FactsSnapshot baseStock = AnalysisFixtures.healthyStock();
        FactsSnapshot withPeers = new FactsSnapshot(
                baseStock.inputCode(), baseStock.instrument(), baseStock.identity(),
                baseStock.quote(), baseStock.fundProfile(), baseStock.prices(), baseStock.valuations(),
                baseStock.indexValuation(), baseStock.financials(), baseStock.moneyflow(),
                baseStock.indexProfile(), baseStock.industry(), baseStock.events(),
                false, 0, true, "stock-peers", "2026-10-18T10:00:00", null,
                new FactsSnapshot.PeerContext("酿酒行业", 18, new BigDecimal("78"), new BigDecimal("82"),
                        new BigDecimal("90"), new BigDecimal("8.5"), new BigDecimal("65"),
                        "EXPANDING", "当期扩张", AnalysisFixtures.PRICE_AS_OF),
                null);
        ScoreResult stockScore = InvestmentScoreModel.evaluate(withPeers, AnalysisFixtures.TODAY);
        assertThat(stockScore.dimension("peers").status()).isEqualTo("OK");
        assertThat(stockScore.dimension("peers").score()).isNotNull().isGreaterThan(BigDecimal.valueOf(60));

        // (b) ETF 实时折溢价接入跟踪质量（覆盖率从 0.6 提升到 1.0）
        FactsSnapshot baseEtf = AnalysisFixtures.etfWithFundProfile();
        FactsSnapshot etfWithLowPrem = new FactsSnapshot(
                baseEtf.inputCode(), baseEtf.instrument(), baseEtf.identity(),
                FactsSnapshot.Domain.ok(baseEtf.quote().data().withIopv(new BigDecimal("3.998"), new BigDecimal("0.05")),
                        AnalysisFixtures.PRICE_AS_OF.toString()),
                baseEtf.fundProfile(), baseEtf.prices(), baseEtf.valuations(), baseEtf.indexValuation(),
                baseEtf.financials(), baseEtf.moneyflow(), baseEtf.indexProfile(), baseEtf.industry(),
                baseEtf.events(), false, 0, true, "etf-prem", "2026-10-18T10:00:00", null);
        ScoreResult etfScore = InvestmentScoreModel.evaluate(etfWithLowPrem, AnalysisFixtures.TODAY);
        assertThat(etfScore.dimension("tracking").status()).isEqualTo("OK");
        assertThat(etfScore.dimension("tracking").coverage()).isEqualByComparingTo("1.0");

        // (c) 指数成份盈利 + 行业景气维度激活
        FactsSnapshot baseIdx = AnalysisFixtures.index();
        EtfResearch.Earnings supportedEarnings = new EtfResearch.Earnings(
                "SUPPORTED", LocalDate.of(2026, 9, 30), LocalDate.of(2026, 6, 30),
                10, new BigDecimal("42"), new BigDecimal("50"),
                new BigDecimal("12.5"), new BigDecimal("16.0"), new BigDecimal("78.0"),
                "成份股盈利有支撑", new EtfResearch.Growth(
                LocalDate.of(2023, 6, 30), LocalDate.of(2026, 6, 30), 8,
                new BigDecimal("35"), new BigDecimal("10.2"), new BigDecimal("13.4")));
        FactsSnapshot idxWithContext = new FactsSnapshot(
                baseIdx.inputCode(), baseIdx.instrument(), baseIdx.identity(),
                baseIdx.quote(), baseIdx.fundProfile(), baseIdx.prices(), baseIdx.valuations(),
                baseIdx.indexValuation(), baseIdx.financials(), baseIdx.moneyflow(),
                baseIdx.indexProfile(), baseIdx.industry(), baseIdx.events(),
                false, 0, true, "idx-full", "2026-10-18T10:00:00", null,
                null,
                new FactsSnapshot.IndexResearchContext(supportedEarnings, new BigDecimal("6.5"),
                        new BigDecimal("58.0"), new BigDecimal("60.0"), AnalysisFixtures.PRICE_AS_OF,
                        "按指数行业权重匹配本地快照"));
        ScoreResult idxScore = InvestmentScoreModel.evaluate(idxWithContext, AnalysisFixtures.TODAY);
        assertThat(idxScore.dimension("earnings").status()).isEqualTo("OK");
        assertThat(idxScore.dimension("industry").status()).isEqualTo("OK");
        assertThat(idxScore.dimension("earnings").score()).isGreaterThan(BigDecimal.valueOf(60));
        assertThat(idxScore.dimension("industry").score()).isGreaterThan(BigDecimal.valueOf(55));
    }

    // ==================================================================
    // 5. ScreeningRules 稳健档权重总和严格 1.00
    // ==================================================================

    @Test
    void steadyBucketNominalWeightsSumToExactlyOne() {
        StockRow row = new StockRow();
        row.setCode("600519");
        row.setName("贵州茅台");
        row.setMarket(1);
        row.setIndustry("酿酒行业");
        row.setPrice(new BigDecimal("15"));
        row.setAmount(new BigDecimal("500000000"));
        row.setTurnoverRate(new BigDecimal("2"));
        row.setTotalMarketCap(new BigDecimal("50000000000"));
        row.setPb(new BigDecimal("1.5"));
        row.setPeTtm(new BigDecimal("12"));
        row.setRoe(new BigDecimal("15"));
        row.setRevenueGrowth(new BigDecimal("10"));
        row.setProfitGrowth(new BigDecimal("12"));
        row.setGrossMargin(new BigDecimal("35"));
        row.setDebtRatio(new BigDecimal("30"));
        row.setDividendYield(new BigDecimal("3.5"));
        row.setListDate(LocalDate.of(2010, 1, 1));

        StockRow weaker = new StockRow();
        weaker.setCode("600001");
        weaker.setName("对照个股");
        weaker.setMarket(1);
        weaker.setIndustry("化工行业");
        weaker.setPrice(new BigDecimal("10"));
        weaker.setAmount(new BigDecimal("80000000"));
        weaker.setTurnoverRate(new BigDecimal("4"));
        weaker.setTotalMarketCap(new BigDecimal("8000000000"));
        weaker.setPb(new BigDecimal("4.2"));
        weaker.setPeTtm(new BigDecimal("24"));
        weaker.setRoe(new BigDecimal("7"));
        weaker.setRevenueGrowth(new BigDecimal("2"));
        weaker.setProfitGrowth(new BigDecimal("2"));
        weaker.setGrossMargin(new BigDecimal("15"));
        weaker.setDebtRatio(new BigDecimal("60"));
        weaker.setDividendYield(new BigDecimal("0.6"));
        weaker.setListDate(LocalDate.of(2012, 1, 1));

        PricePosition pos = new PricePosition();
        pos.setAvailable(true);
        pos.setPricePercentile(new BigDecimal("20"));
        pos.setDrawdownFromHigh(new BigDecimal("10"));
        pos.setAnnualizedVolatility(new BigDecimal("20"));

        PricePosition weakerPos = new PricePosition();
        weakerPos.setAvailable(true);
        weakerPos.setPricePercentile(new BigDecimal("82"));
        weakerPos.setDrawdownFromHigh(new BigDecimal("35"));
        weakerPos.setAnnualizedVolatility(new BigDecimal("45"));

        ScreeningRules.Selection sel = ScreeningRules.select(
                List.of(row, weaker), ScreeningRules.Bucket.STEADY, ScreenerParams.defaults(),
                Map.of("600519", pos, "600001", weakerPos), Map.of(),
                new ScreeningRules.Constraints(5, java.util.Set.of(), Map.of(), 1, 2));
        assertThat(sel.picked()).isNotEmpty();
        assertThat(sel.picked().get(0).row().getCode()).isEqualTo("600519");
        List<Double> weights = sel.picked().get(0).dimensions().stream()
                .map(ScreeningRules.DimensionScore::weight).toList();
        double sum = weights.stream().mapToDouble(Double::doubleValue).sum();
        assertThat(sum).isCloseTo(1.0, org.assertj.core.data.Offset.offset(0.0001));
        assertThat(weights).containsExactly(0.35, 0.30, 0.20, 0.15);
    }

    // ------------------------------------------------------------------
    // 辅助构造
    // ------------------------------------------------------------------

    private static FactsSnapshot overseasEtfLowStabilizing(BigDecimal premiumRatePct) {
        FactsSnapshot base = AnalysisFixtures.etfWithFundProfile();
        List<WarehouseRows.PriceBar> prices = new ArrayList<>();
        LocalDate start = AnalysisFixtures.PRICE_AS_OF.minusDays(400);
        for (int i = 0; i < 300; i++) {
            BigDecimal close = i < 200
                    ? BigDecimal.valueOf(2.0).subtract(BigDecimal.valueOf(i).multiply(new BigDecimal("0.005")))
                    : BigDecimal.valueOf(1.0);
            prices.add(bar("ETF:513100", start.plusDays(i), close.toPlainString()));
        }
        FactsSnapshot.Quote q = new FactsSnapshot.Quote("tencent", "腾讯",
                BigDecimal.ONE, new BigDecimal("0.5"), new BigDecimal("500000000"),
                new BigDecimal("3.0"), new BigDecimal("10000000000"),
                null, null, null, AnalysisFixtures.PRICE_AS_OF,
                new BigDecimal("0.997"), premiumRatePct);
        FactsSnapshot.Identity id = new FactsSnapshot.Identity(
                "513100", "ETF", "SH", "纳指ETF", null, null, "NDX",
                LocalDate.of(2013, 5, 15), "ACTIVE", "GENERAL");
        FactsSnapshot.IndexValuation val = new FactsSnapshot.IndexValuation(
                "danjuan", "蛋卷基金", "DANJUAN_PE_TTM_PROVIDER",
                new BigDecimal("22.0"), new BigDecimal("18.0"),
                new BigDecimal("20.0"), new BigDecimal("24.0"), new BigDecimal("27.0"),
                null, AnalysisFixtures.PRICE_AS_OF, 2500, LocalDate.of(2016, 1, 4), AnalysisFixtures.PRICE_AS_OF);
        // 故意给 UNCONFIRMED A 股成分股财报，验证海外 ETF 豁免
        EtfResearch.View research = EtfResearch.View.of(
                true, EtfResearch.missing("暂无成分股盈利数据"), null, null, null);
        return new FactsSnapshot("513100", InstrumentCode.etf("513100", "SH"), id,
                FactsSnapshot.Domain.ok(q, AnalysisFixtures.PRICE_AS_OF.toString()),
                base.fundProfile(),
                FactsSnapshot.Domain.ok(prices, AnalysisFixtures.PRICE_AS_OF.toString()),
                FactsSnapshot.Domain.notApplicable("指数/ETF 估值在指数估值域"),
                FactsSnapshot.Domain.ok(val, AnalysisFixtures.PRICE_AS_OF.toString()),
                FactsSnapshot.Domain.notApplicable("ETF 没有公司财务报表"),
                FactsSnapshot.Domain.notApplicable("ETF 不提供个股资金流"),
                base.indexProfile(), base.industry(), base.events(),
                false, 0, true, "ndx-1", "2026-10-18T10:00:00", research);
    }

    private static WarehouseRows.PriceBar bar(String code, LocalDate date, String close) {
        BigDecimal c = new BigDecimal(close);
        return new WarehouseRows.PriceBar(code, date, "QFQ", c, c, c, c,
                BigDecimal.valueOf(1_000_000), BigDecimal.valueOf(200_000_000),
                BigDecimal.valueOf(2), BigDecimal.ZERO, "eastmoney-kline",
                LocalDateTime.of(2026, 10, 16, 18, 0));
    }

    private static MarketDataClient.KlineRow kline(LocalDate date, String close) {
        BigDecimal c = new BigDecimal(close);
        return new MarketDataClient.KlineRow(date, c, c, c, c,
                BigDecimal.valueOf(1_000_000), BigDecimal.valueOf(200_000_000),
                BigDecimal.valueOf(2), BigDecimal.ZERO);
    }

    private static WarehouseRows.FinancialReport fin(
            String code, LocalDate reportDate, String type,
            String rev, String prof, String ocf, String roe, String equity, String rec) {
        return new WarehouseRows.FinancialReport(
                code, reportDate, type, reportDate.plusDays(25), reportDate.plusDays(25),
                new BigDecimal(rev), new BigDecimal("12"),
                new BigDecimal(prof), new BigDecimal("15"),
                new BigDecimal(roe), new BigDecimal("35"), new BigDecimal("20"),
                new BigDecimal(ocf), new BigDecimal("1500"), new BigDecimal(equity),
                new BigDecimal("600"), new BigDecimal("700"), new BigDecimal("350"),
                null, null, new BigDecimal("30"), new BigDecimal(rec),
                StockFinancialClient.SOURCE_FINANCIAL, LocalDateTime.of(2026, 5, 1, 10, 0));
    }
}

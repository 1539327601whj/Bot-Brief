package com.ai.daily.screener;

import com.ai.daily.marketflow.MarketFlowDTO;
import com.ai.daily.marketflow.MarketFlowRepository;
import com.ai.daily.marketflow.MarketFlowService;
import com.ai.daily.screener.GlobalBenchmarkKlineDTO.GlobalBenchmarkKlineView;
import com.ai.daily.screener.MarketQuotesDTO.QuoteSearchHit;
import com.ai.daily.service.EtfPriceHistoryService;
import com.ai.daily.warehouse.InstrumentCode;
import com.ai.daily.warehouse.InstrumentResolver;
import com.ai.daily.warehouse.WarehouseRepository;
import com.ai.daily.warehouse.WarehouseRows;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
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
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 全市场行情与通用 K 线服务（个股 / ETF / 指数 / 全球风向）单测（ADR-040）。
 */
class MarketQuotesServiceTest {

    @Test
    void convertsInstrumentCodesToTencentSymbolsAccurately() {
        assertThat(MarketQuotesService.toTencentSymbol(InstrumentCode.stock("600519", "SH"))).isEqualTo("sh600519");
        assertThat(MarketQuotesService.toTencentSymbol(InstrumentCode.stock("300750", "SZ"))).isEqualTo("sz300750");
        assertThat(MarketQuotesService.toTencentSymbol(InstrumentCode.stock("920982", "BJ"))).isEqualTo("bj920982");
        assertThat(MarketQuotesService.toTencentSymbol(InstrumentCode.etf("510300", "SH"))).isEqualTo("sh510300");
        assertThat(MarketQuotesService.toTencentSymbol(InstrumentCode.etf("159915", "SZ"))).isEqualTo("sz159915");
        assertThat(MarketQuotesService.toTencentSymbol(InstrumentCode.index("SH000001", "SH"))).isEqualTo("sh000001");
        assertThat(MarketQuotesService.toTencentSymbol(InstrumentCode.index("SZ399006", "SZ"))).isEqualTo("sz399006");
        assertThat(MarketQuotesService.toTencentSymbol(InstrumentCode.index("BJ899050", "BJ"))).isEqualTo("bj899050");
    }

    @Test
    void delegatesGlobalBenchmarkSymbolsDirectlyAndFetchesStockEtfViaLocalOrTencent() {
        GlobalBenchmarkKlineService globalSvc = mock(GlobalBenchmarkKlineService.class);
        IndexFundPool pool = new IndexFundPool(new ClassPathResource("screener/index-pool.json"));
        InstrumentResolver resolver = new InstrumentResolver(pool);
        WarehouseRepository repo = mock(WarehouseRepository.class);
        EtfPriceHistoryService etfHist = mock(EtfPriceHistoryService.class);
        AltQuoteSource altQuote = mock(AltQuoteSource.class);
        TencentInstrumentSearchClient searchClient = mock(TencentInstrumentSearchClient.class);
        ScreenerCache cache = new ScreenerCache(15, 20, 60, 10);
        MarketPulseClient pulseClient = mock(MarketPulseClient.class);

        GlobalBenchmarkKlineView mockGlobal = mock(GlobalBenchmarkKlineView.class);
        when(globalSvc.getKline("usHXC", "all", true)).thenReturn(mockGlobal);

        // 构造个股 600519 腾讯日线返回（300 根前复权 OHLCV）
        List<MarketDataClient.KlineRow> krows = new ArrayList<>();
        LocalDate baseDate = LocalDate.now().minusDays(320);
        for (int i = 0; i < 300; i++) {
            BigDecimal c = BigDecimal.valueOf(1400 + i * 0.5);
            krows.add(new MarketDataClient.KlineRow(
                    baseDate.plusDays(i), c.subtract(BigDecimal.ONE), c.add(BigDecimal.TEN),
                    c.subtract(BigDecimal.TEN), c, BigDecimal.valueOf(25000),
                    BigDecimal.valueOf(3_500_000_000L), BigDecimal.valueOf(0.2), BigDecimal.valueOf(0.3)));
        }
        when(repo.findInstrument(anyString())).thenReturn(Optional.of(
                new WarehouseRows.Instrument("STOCK:600519", "STOCK", "SH", "600519", "贵州茅台",
                        null, "白酒", null, null, null, "ACTIVE", "test", LocalDateTime.now())));
        when(repo.pricesBetween(anyString(), eq("QFQ"), any(), any())).thenReturn(List.of());
        when(altQuote.fetchTencentQuotesBySymbols(List.of("sh600519"))).thenReturn(Map.of(
                "600519", new MarketDataClient.EtfQuote("600519", "贵州茅台", new BigDecimal("1560.00"),
                        new BigDecimal("0.65"), new BigDecimal("4200000000"), new BigDecimal("1950000000000"),
                        new BigDecimal("21.5"), new BigDecimal("8.2"), new BigDecimal("0.22"),
                        null, null, AltQuoteSource.PROVIDER_TENCENT, LocalDateTime.now())));
        when(altQuote.fetchTencentKlineRowsBySymbol(eq("sh600519"), any(), anyInt()))
                .thenReturn(MarketDataClient.KlineRowsOutcome.ok(krows, AltQuoteSource.PROVIDER_TENCENT));

        MarketQuotesService service = new MarketQuotesService(
                globalSvc, resolver, pool, repo, etfHist, altQuote, searchClient, cache, pulseClient, null, null);

        // 1. 全球指标直通 GlobalBenchmarkKlineService
        assertThat(service.getKline("usHXC", "all", true)).isSameAs(mockGlobal);
        verify(globalSvc).getKline("usHXC", "all", true);

        // 2. A 股个股 600519 拉取全历史日 K + 实时价叠合 + 2 位小数精度
        GlobalBenchmarkKlineView stockView = service.getKline("600519", "all", false);
        assertThat(stockView.symbol()).isEqualTo("600519");
        assertThat(stockView.name()).isEqualTo("贵州茅台");
        assertThat(stockView.priceScale()).isEqualTo(2);
        assertThat(stockView.bars()).hasSizeGreaterThanOrEqualTo(300);
        assertThat(stockView.latestPrice()).isEqualByComparingTo("1560.00");
        assertThat(stockView.diagnosis().percentile1Y()).isNotNull();
        assertThat(stockView.relatedEtfs()).isNotEmpty();

        // 3. 搜索同时命中全球风向、核心指数、ETF、本地个股与直达 6 位代码
        when(repo.searchInstruments(anyString(), anyInt())).thenReturn(List.of());
        when(searchClient.search(anyString(), anyInt())).thenReturn(List.of(
                new TencentInstrumentSearchClient.Hint("sh", "600519", "贵州茅台", "gzmt", "GP-A")));
        List<QuoteSearchHit> hits = service.search("600519", 10);
        assertThat(hits).extracting(QuoteSearchHit::code).contains("600519");

        List<QuoteSearchHit> globalHits = service.search("金龙", 10);
        assertThat(globalHits).extracting(QuoteSearchHit::code).contains("usHXC");

        List<QuoteSearchHit> etfHits = service.search("510300", 10);
        assertThat(etfHits).extracting(QuoteSearchHit::code).contains("510300");
    }

    @Test
    void attachesPeValuationSummaryWhenResolverIsWired() {
        GlobalBenchmarkKlineService globalSvc = mock(GlobalBenchmarkKlineService.class);
        IndexFundPool pool = new IndexFundPool(new ClassPathResource("screener/index-pool.json"));
        InstrumentResolver resolver = new InstrumentResolver(pool);
        WarehouseRepository repo = mock(WarehouseRepository.class);
        EtfPriceHistoryService etfHist = mock(EtfPriceHistoryService.class);
        AltQuoteSource altQuote = mock(AltQuoteSource.class);
        TencentInstrumentSearchClient searchClient = mock(TencentInstrumentSearchClient.class);
        ScreenerCache cache = new ScreenerCache(15, 20, 60, 10);
        MarketPulseClient pulseClient = mock(MarketPulseClient.class);
        KlinePeValuationResolver peResolver = mock(KlinePeValuationResolver.class);

        when(repo.findInstrument(anyString())).thenReturn(Optional.empty());
        when(repo.pricesBetween(anyString(), eq("QFQ"), any(), any())).thenReturn(List.of());
        when(altQuote.fetchTencentQuotesBySymbols(List.of("sh510500"))).thenReturn(Map.of());
        when(altQuote.fetchTencentKlineRowsBySymbol(eq("sh510500"), any(), anyInt()))
                .thenReturn(MarketDataClient.KlineRowsOutcome.ok(List.of(
                        new MarketDataClient.KlineRow(LocalDate.of(2026, 12, 22),
                                new BigDecimal("6.400"), new BigDecimal("6.500"),
                                new BigDecimal("6.380"), new BigDecimal("6.458"),
                                BigDecimal.valueOf(100000), null, null, null)),
                        AltQuoteSource.PROVIDER_TENCENT));

        var stubPe = GlobalBenchmarkKlineRules.peSnapshotOnly(
                new BigDecimal("27.85"), "2026-12-22", "SH000905", "中证500",
                IndexFundPool.SOURCE_CSINDEX, "中证官网（中证口径）", "stub");
        when(peResolver.resolveForInstrument(any(), any(), any())).thenReturn(stubPe);

        MarketQuotesService service = new MarketQuotesService(
                globalSvc, resolver, pool, repo, etfHist, altQuote, searchClient, cache, pulseClient, null, peResolver);

        GlobalBenchmarkKlineView view = service.getKline("510500", "all", false);
        assertThat(view.peValuation()).isNotNull();
        assertThat(view.peValuation().currentPe()).isEqualByComparingTo("27.85");
        assertThat(view.peValuation().targetIndexCode()).isEqualTo("SH000905");
        verify(peResolver).resolveForInstrument(any(), any(), any());
    }

    @Test
    void exposes134FlagshipSectorEtfsSortedByMarketCapAndLiquidity() {
        // 1) 校验 134 只全行业旗舰 ETF 目录结构：无重复代码、交易所前缀严格合规、覆盖全部 8 大板块
        assertThat(MarketQuotesEtfCatalog.ALL).hasSizeGreaterThanOrEqualTo(120);
        assertThat(MarketQuotesEtfCatalog.ALL)
                .extracting(MarketQuotesEtfCatalog.Entry::sector)
                .containsAll(MarketQuotesEtfCatalog.SECTOR_ORDER);
        for (MarketQuotesEtfCatalog.Entry e : MarketQuotesEtfCatalog.ALL) {
            assertThat(e.code()).matches("(5|1)\\d{5}");
            assertThat(e.market()).isEqualTo(e.code().startsWith("5") ? "SH" : "SZ");
            assertThat(MarketQuotesEtfCatalog.byCode(e.code())).isSameAs(e);
        }
        assertThat(MarketQuotesEtfCatalog.ALL)
                .extracting(MarketQuotesEtfCatalog.Entry::code)
                .contains("510300", "510310", "159338", "588170", "159928", "512170",
                        "512800", "512880", "512690", "512400", "159865", "516970", "511090", "159941");

        // 2) 验证 getBoard() 透出 marketCapYi 并按市值规模降序、成交额次序排列
        GlobalBenchmarkKlineService globalSvc = mock(GlobalBenchmarkKlineService.class);
        IndexFundPool pool = new IndexFundPool(new ClassPathResource("screener/index-pool.json"));
        InstrumentResolver resolver = new InstrumentResolver(pool);
        WarehouseRepository repo = mock(WarehouseRepository.class);
        EtfPriceHistoryService etfHist = mock(EtfPriceHistoryService.class);
        AltQuoteSource altQuote = mock(AltQuoteSource.class);
        TencentInstrumentSearchClient searchClient = mock(TencentInstrumentSearchClient.class);
        ScreenerCache cache = new ScreenerCache(15, 20, 60, 10);
        MarketPulseClient pulseClient = mock(MarketPulseClient.class);

        when(pulseClient.fetchGlobalBenchmarks()).thenReturn(Map.of());
        when(altQuote.fetchTencentQuotesBySymbols(anyList())).thenReturn(Map.of(
                "159928", new MarketDataClient.EtfQuote("159928", "消费ETF汇添富", new BigDecimal("0.731"),
                        new BigDecimal("-0.55"), new BigDecimal("453000000"), new BigDecimal("16930000000"),
                        null, null, null, null, null, AltQuoteSource.PROVIDER_TENCENT, LocalDateTime.now()),
                "510300", new MarketDataClient.EtfQuote("510300", "沪深300ETF华泰柏瑞", new BigDecimal("4.003"),
                        new BigDecimal("-0.72"), new BigDecimal("5832000000"), new BigDecimal("269540000000"),
                        null, null, null, null, null, AltQuoteSource.PROVIDER_TENCENT, LocalDateTime.now()),
                "588170", new MarketDataClient.EtfQuote("588170", "科创半导体ETF华夏", new BigDecimal("0.730"),
                        new BigDecimal("-3.45"), new BigDecimal("11425000000"), new BigDecimal("69160000000"),
                        null, null, null, null, null, AltQuoteSource.PROVIDER_TENCENT, LocalDateTime.now())
        ));

        MarketQuotesService service = new MarketQuotesService(
                globalSvc, resolver, pool, repo, etfHist, altQuote, searchClient, cache, pulseClient, null, null);
        MarketQuotesDTO.MarketQuotesBoardView board = service.getBoard();

        assertThat(board.etfs()).hasSize(MarketQuotesEtfCatalog.ALL.size());
        assertThat(board.etfs().get(0).code()).isEqualTo("510300");
        assertThat(board.etfs().get(0).marketCapYi()).isEqualByComparingTo("2695.4");
        assertThat(board.etfs().get(1).code()).isEqualTo("588170");
        assertThat(board.etfs().get(2).code()).isEqualTo("159928");
        assertThat(board.etfs().get(2).groupTag()).isEqualTo(MarketQuotesEtfCatalog.SEC_CONSUMER);

        // 3) 检索行业词「光伏」直接命中旗舰 ETF 515790
        when(repo.searchInstruments(anyString(), anyInt())).thenReturn(List.of());
        when(searchClient.search(anyString(), anyInt())).thenReturn(List.of());
        assertThat(service.search("光伏", 10)).extracting(QuoteSearchHit::code).contains("515790");
    }

    @Test
    void prefersFresherTencentOrPrefetchedSeriesOverStaleWarehouseHistoryAndNeverBridgesLongLiveGap() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 23, 15, 30);
        // 1) 构造 2,600 根停更在 2026-10-21 的陈旧 eastmoney-kline 本地序列
        List<GlobalBenchmarkKlineRepository.DailyBarRow> staleLocal = new ArrayList<>();
        LocalDate d = LocalDate.of(2026, 10, 21).minusDays(2599);
        for (int i = 0; i < 2600; i++) {
            staleLocal.add(new GlobalBenchmarkKlineRepository.DailyBarRow(
                    "159915", d.plusDays(i), new BigDecimal("2.750"), new BigDecimal("2.780"),
                    new BigDecimal("2.740"), new BigDecimal("2.756"), BigDecimal.valueOf(10_000_000L),
                    BigDecimal.ZERO, "eastmoney-kline", now.minusDays(60)));
        }

        // 2) 构造 801 根更新至 2026-12-23 的新鲜腾讯日线（虽然根数 < 2600，但新鲜度领先 2 个月，必须胜出）
        List<GlobalBenchmarkKlineRepository.DailyBarRow> freshTencent = new ArrayList<>();
        LocalDate td = LocalDate.of(2026, 12, 23).minusDays(800);
        for (int i = 0; i < 801; i++) {
            freshTencent.add(new GlobalBenchmarkKlineRepository.DailyBarRow(
                    "159915", td.plusDays(i), new BigDecimal("2.300"), new BigDecimal("2.310"),
                    new BigDecimal("2.240"), new BigDecimal("2.243"), BigDecimal.valueOf(37_000_000L),
                    new BigDecimal("-2.48"), "tencent-qfq-kline", now));
        }

        // 3) 构造 1,500 根更新至 2026-12-22 的本地 etf_price_history 预取序列（无成交量）
        List<GlobalBenchmarkKlineRepository.DailyBarRow> freshPrefetched = new ArrayList<>();
        LocalDate pd = LocalDate.of(2026, 12, 22).minusDays(1499);
        for (int i = 0; i < 1500; i++) {
            freshPrefetched.add(new GlobalBenchmarkKlineRepository.DailyBarRow(
                    "159915", pd.plusDays(i), new BigDecimal("2.370"), new BigDecimal("2.390"),
                    new BigDecimal("2.300"), new BigDecimal("2.300"), null,
                    new BigDecimal("-2.10"), "腾讯前复权日线", now));
        }

        // 场景 A：腾讯现取即使只有 801 根，也必须击败 2,600 根停更两个月的东财旧数据
        List<GlobalBenchmarkKlineRepository.DailyBarRow> chosenA =
                MarketQuotesService.selectBestSeries(staleLocal, freshTencent, freshPrefetched, true);
        assertThat(chosenA.get(chosenA.size() - 1).source()).isEqualTo("tencent-qfq-kline");
        assertThat(chosenA.get(chosenA.size() - 1).tradeDate()).isEqualTo(LocalDate.of(2026, 12, 23));

        // 场景 B：腾讯冷却失败为空时，ETF 预取库（12-22）必须击败停更两个月的本地数仓（10-21）
        List<GlobalBenchmarkKlineRepository.DailyBarRow> chosenB =
                MarketQuotesService.selectBestSeries(staleLocal, List.of(), freshPrefetched, true);
        assertThat(chosenB.get(chosenB.size() - 1).source()).isEqualTo("腾讯前复权日线");
        assertThat(chosenB.get(chosenB.size() - 1).tradeDate()).isEqualTo(LocalDate.of(2026, 12, 22));

        // 场景 C：本地序列尾部混入 2 个月断档（10-21 直跳 12-22）时，必须优先选连续无断档序列
        List<GlobalBenchmarkKlineRepository.DailyBarRow> gappedLocal = new ArrayList<>(staleLocal);
        gappedLocal.add(new GlobalBenchmarkKlineRepository.DailyBarRow(
                "159915", LocalDate.of(2026, 12, 22), new BigDecimal("2.370"), new BigDecimal("2.390"),
                new BigDecimal("2.300"), new BigDecimal("2.300"), BigDecimal.valueOf(40_000_000L),
                new BigDecimal("-2.10"), "eastmoney-kline", now));
        assertThat(MarketQuotesService.hasRecentDateGap(gappedLocal, 15, 250)).isTrue();
        List<GlobalBenchmarkKlineRepository.DailyBarRow> chosenC =
                MarketQuotesService.selectBestSeries(gappedLocal, List.of(), freshPrefetched, true);
        assertThat(chosenC.get(chosenC.size() - 1).source()).isEqualTo("腾讯前复权日线");

        // 场景 D：即便极端情况下只剩停更到 10-21 的历史日 K，绝不允许把 12-23 实时价强拼在 10-21 右侧伪造 -18.61% 单日长阴线
        MarketPulseDTO.GlobalBenchmarkCard liveToday = new MarketPulseDTO.GlobalBenchmarkCard(
                "159915", "创业板ETF易方达", "ETF", new BigDecimal("2.243"), new BigDecimal("-2.48"),
                "2026-12-23 16:14:15");
        GlobalBenchmarkKlineView gappedView = GlobalBenchmarkKlineRules.buildInstrumentView(
                "159915", "创业板ETF易方达", "ETF", "all", 3,
                staleLocal, liveToday, false, false, null, List.of(), null);
        assertThat(gappedView.bars()).hasSize(2600);
        assertThat(gappedView.latestDate()).isEqualTo("2026-10-21");
        assertThat(gappedView.bars().get(gappedView.bars().size() - 1).tradeDate()).isEqualTo("2026-10-21");
        assertThat(gappedView.latestPrice()).isEqualByComparingTo("2.243");
        assertThat(gappedView.diagnosis().summary()).contains("存在较长断档");

        // 场景 E：正常相邻交易日（12-22 -> 12-23，间隔 1 天 ≤ 14 天）仍正常拼装当日实时预览柱
        GlobalBenchmarkKlineView adjacentView = GlobalBenchmarkKlineRules.buildInstrumentView(
                "159915", "创业板ETF易方达", "ETF", "all", 3,
                freshPrefetched, liveToday, false, false, null, List.of(), null);
        assertThat(adjacentView.bars()).hasSize(1501);
        assertThat(adjacentView.latestDate()).isEqualTo("2026-12-23");
        assertThat(adjacentView.bars().get(adjacentView.bars().size() - 1).close()).isEqualByComparingTo("2.243");
    }

    @Test
    void persistsHistorySeparatesIntradayLiveOverlayAndDetectsQfqDrift() {
        // 1) 盘中/盘后边界与已收盘日 K 过滤
        LocalDateTime intraday = LocalDateTime.of(2026, 12, 23, 10, 30);
        LocalDateTime postClose = LocalDateTime.of(2026, 12, 23, 15, 15);
        LocalDateTime weekend = LocalDateTime.of(2026, 12, 26, 10, 0);
        assertThat(MarketQuotesService.isIntradaySession(intraday)).isTrue();
        assertThat(MarketQuotesService.isIntradaySession(postClose)).isFalse();
        assertThat(MarketQuotesService.isIntradaySession(weekend)).isFalse();
        assertThat(MarketQuotesService.expectedPersistedDate(intraday)).isEqualTo(LocalDate.of(2026, 12, 22));
        assertThat(MarketQuotesService.expectedPersistedDate(postClose)).isEqualTo(LocalDate.of(2026, 12, 23));

        List<GlobalBenchmarkKlineRepository.DailyBarRow> mixed = List.of(
                new GlobalBenchmarkKlineRepository.DailyBarRow("510300", LocalDate.of(2026, 12, 22),
                        new BigDecimal("4.020"), new BigDecimal("4.050"), new BigDecimal("4.010"), new BigDecimal("4.032"),
                        BigDecimal.valueOf(12_000_000L), BigDecimal.ZERO, "tencent-qfq-kline", intraday),
                new GlobalBenchmarkKlineRepository.DailyBarRow("510300", LocalDate.of(2026, 12, 23),
                        new BigDecimal("4.028"), new BigDecimal("4.041"), new BigDecimal("3.993"), new BigDecimal("4.003"),
                        BigDecimal.valueOf(14_516_112L), new BigDecimal("-0.72"), "tencent-qfq-kline", intraday));
        // 盘中绝不把未收盘的 12-23 半成品写入收盘账本；盘后 15:15 允许落库 12-23
        assertThat(MarketQuotesService.closedBarsOnly(mixed, intraday)).hasSize(1);
        assertThat(MarketQuotesService.closedBarsOnly(mixed, postClose)).hasSize(2);

        // 2) 除权前复权漂移检测（>= 0.1% 触发全量重写）
        List<GlobalBenchmarkKlineRepository.DailyBarRow> drifted = List.of(
                new GlobalBenchmarkKlineRepository.DailyBarRow("510300", LocalDate.of(2026, 12, 22),
                        new BigDecimal("3.920"), new BigDecimal("3.950"), new BigDecimal("3.910"), new BigDecimal("3.932"),
                        BigDecimal.valueOf(12_000_000L), BigDecimal.ZERO, "tencent-qfq-kline", postClose));
        assertThat(MarketQuotesService.hasQfqDrift(mixed, mixed)).isFalse();
        assertThat(MarketQuotesService.hasQfqDrift(mixed, drifted)).isTrue();

        // 3) 命中本地持久化表 market_quotes_kline_daily 时零外部日 K 请求，且叠加真实盘中 OHLCV 实时柱
        GlobalBenchmarkKlineService globalSvc = mock(GlobalBenchmarkKlineService.class);
        IndexFundPool pool = new IndexFundPool(new ClassPathResource("screener/index-pool.json"));
        InstrumentResolver resolver = new InstrumentResolver(pool);
        WarehouseRepository repo = mock(WarehouseRepository.class);
        EtfPriceHistoryService etfHist = mock(EtfPriceHistoryService.class);
        AltQuoteSource altQuote = mock(AltQuoteSource.class);
        TencentInstrumentSearchClient searchClient = mock(TencentInstrumentSearchClient.class);
        ScreenerCache cache = new ScreenerCache(15, 20, 60, 10);
        MarketPulseClient pulseClient = mock(MarketPulseClient.class);
        MarketQuotesKlineRepository klineRepo = mock(MarketQuotesKlineRepository.class);

        LocalDate expectedClosed = MarketQuotesService.expectedPersistedDate(
                LocalDateTime.now(ZoneId.of("Asia/Shanghai")));
        LocalDate liveDay = expectedClosed.plusDays(1);
        List<GlobalBenchmarkKlineRepository.DailyBarRow> persistedHistory = new ArrayList<>();
        for (int i = 99; i >= 0; i--) {
            persistedHistory.add(new GlobalBenchmarkKlineRepository.DailyBarRow(
                    "510300", expectedClosed.minusDays(i),
                    new BigDecimal("4.000"), new BigDecimal("4.060"), new BigDecimal("3.980"), new BigDecimal("4.032"),
                    BigDecimal.valueOf(11_000_000L), BigDecimal.ZERO, "tencent-qfq-kline", LocalDateTime.now()));
        }
        when(repo.findInstrument(anyString())).thenReturn(Optional.empty());
        when(klineRepo.findAllAsc("sh510300", "510300")).thenReturn(persistedHistory);
        when(altQuote.fetchTencentQuotesBySymbols(List.of("sh510300"))).thenReturn(Map.of(
                "510300", new MarketDataClient.EtfQuote(
                        "510300", "沪深300ETF华泰柏瑞", new BigDecimal("4.003"), new BigDecimal("-0.72"),
                        new BigDecimal("5832410000"), new BigDecimal("269540000000"),
                        null, null, null, new BigDecimal("4.001"), new BigDecimal("0.05"),
                        AltQuoteSource.PROVIDER_TENCENT, liveDay.atTime(14, 30),
                        new BigDecimal("4.028"), new BigDecimal("4.041"), new BigDecimal("3.993"),
                        BigDecimal.valueOf(14_516_112L))));

        MarketQuotesService service = new MarketQuotesService(
                globalSvc, resolver, pool, repo, etfHist, altQuote, searchClient,
                cache, pulseClient, null, null, klineRepo, false);

        GlobalBenchmarkKlineView view = service.getKline("510300", "all", false);
        // 零外部日 K 翻页请求！直接从 MySQL 持久化表秒出
        org.mockito.Mockito.verify(altQuote, org.mockito.Mockito.never())
                .fetchTencentKlineRowsBySymbol(anyString(), any(), anyInt());
        var lastBar = view.bars().get(view.bars().size() - 1);
        assertThat(lastBar.open()).isEqualByComparingTo("4.028");
        assertThat(lastBar.high()).isEqualByComparingTo("4.041");
        assertThat(lastBar.low()).isEqualByComparingTo("3.993");
        assertThat(lastBar.close()).isEqualByComparingTo("4.003");
        assertThat(lastBar.volume()).isEqualByComparingTo("14516112");
    }

    @Test
    void attachesCapitalFlowForEtfStockAndIndexWithoutFabricatingMissingDays() {
        GlobalBenchmarkKlineService globalSvc = mock(GlobalBenchmarkKlineService.class);
        IndexFundPool pool = new IndexFundPool(new ClassPathResource("screener/index-pool.json"));
        InstrumentResolver resolver = new InstrumentResolver(pool);
        WarehouseRepository repo = mock(WarehouseRepository.class);
        EtfPriceHistoryService etfHist = mock(EtfPriceHistoryService.class);
        AltQuoteSource altQuote = mock(AltQuoteSource.class);
        TencentInstrumentSearchClient searchClient = mock(TencentInstrumentSearchClient.class);
        ScreenerCache cache = new ScreenerCache(15, 20, 60, 10);
        MarketPulseClient pulseClient = mock(MarketPulseClient.class);
        MarketQuotesKlineRepository klineRepo = mock(MarketQuotesKlineRepository.class);
        MarketFlowRepository flowRepo = mock(MarketFlowRepository.class);
        MarketFlowService flowSvc = mock(MarketFlowService.class);

        LocalDate expectedClosed = MarketQuotesService.expectedPersistedDate(
                LocalDateTime.now(ZoneId.of("Asia/Shanghai")));
        LocalDate d1 = expectedClosed.minusDays(2);
        LocalDate d2 = expectedClosed.minusDays(1);
        LocalDate d3 = expectedClosed;

        List<GlobalBenchmarkKlineRepository.DailyBarRow> etfBars = List.of(
                new GlobalBenchmarkKlineRepository.DailyBarRow("159915", d1,
                        new BigDecimal("2.300"), new BigDecimal("2.350"), new BigDecimal("2.280"), new BigDecimal("2.320"),
                        BigDecimal.valueOf(30_000_000L), BigDecimal.ZERO, "tencent-qfq-kline", LocalDateTime.now()),
                new GlobalBenchmarkKlineRepository.DailyBarRow("159915", d2,
                        new BigDecimal("2.310"), new BigDecimal("2.340"), new BigDecimal("2.260"), new BigDecimal("2.280"),
                        BigDecimal.valueOf(32_000_000L), new BigDecimal("-1.72"), "tencent-qfq-kline", LocalDateTime.now()),
                new GlobalBenchmarkKlineRepository.DailyBarRow("159915", d3,
                        new BigDecimal("2.270"), new BigDecimal("2.290"), new BigDecimal("2.240"), new BigDecimal("2.243"),
                        BigDecimal.valueOf(35_000_000L), new BigDecimal("-1.62"), "tencent-qfq-kline", LocalDateTime.now())
        );
        when(repo.findInstrument(anyString())).thenReturn(Optional.empty());
        when(klineRepo.findAllAsc("sz159915", "159915")).thenReturn(etfBars);
        when(altQuote.fetchTencentQuotesBySymbols(anyList())).thenReturn(Map.of());

        // 仅 d2/d3 有官方净申赎，d1 缺失应严格保持 null 而不伪造 0
        when(flowRepo.findEtfShareFlowHistoryBetween(eq("159915"), any(), any())).thenReturn(List.of(
                new MarketFlowDTO.EtfShareFlowRow("159915", d2, "SZSE", "创业板ETF易方达",
                        new BigDecimal("63100000000"), new BigDecimal("500000000"), new BigDecimal("2.280"),
                        new BigDecimal("1140000000"), null, "szse-official"),
                new MarketFlowDTO.EtfShareFlowRow("159915", d3, "SZSE", "创业板ETF易方达",
                        new BigDecimal("63700000000"), new BigDecimal("600000000"), new BigDecimal("2.243"),
                        new BigDecimal("1345800000"), null, "szse-official")
        ));

        // 个股 600519 主力资金流（仅 d3 有记录）
        List<GlobalBenchmarkKlineRepository.DailyBarRow> stockBars = List.of(
                new GlobalBenchmarkKlineRepository.DailyBarRow("600519", d2,
                        new BigDecimal("1500"), new BigDecimal("1510"), new BigDecimal("1490"), new BigDecimal("1505"),
                        BigDecimal.valueOf(20_000L), BigDecimal.ZERO, "tencent-qfq-kline", LocalDateTime.now()),
                new GlobalBenchmarkKlineRepository.DailyBarRow("600519", d3,
                        new BigDecimal("1506"), new BigDecimal("1530"), new BigDecimal("1500"), new BigDecimal("1525"),
                        BigDecimal.valueOf(25_000L), new BigDecimal("1.33"), "tencent-qfq-kline", LocalDateTime.now())
        );
        when(klineRepo.findAllAsc("sh600519", "600519")).thenReturn(stockBars);
        when(repo.moneyflowBetween(eq("600519"), any(), any())).thenReturn(List.of(
                new WarehouseRows.MoneyFlow("600519", d3,
                        new BigDecimal("185000000"), new BigDecimal("110000000"),
                        new BigDecimal("75000000"), new BigDecimal("-90000000"),
                        new BigDecimal("-95000000"), new BigDecimal("4.20"),
                        "eastmoney-fflow", LocalDateTime.now())
        ));

        // 指数 SH000001 沪深两融净买入
        List<GlobalBenchmarkKlineRepository.DailyBarRow> idxBars = List.of(
                new GlobalBenchmarkKlineRepository.DailyBarRow("SH000001", d2,
                        new BigDecimal("3400"), new BigDecimal("3420"), new BigDecimal("3390"), new BigDecimal("3410"),
                        BigDecimal.valueOf(400_000_000L), BigDecimal.ZERO, "tencent-qfq-kline", LocalDateTime.now()),
                new GlobalBenchmarkKlineRepository.DailyBarRow("SH000001", d3,
                        new BigDecimal("3412"), new BigDecimal("3435"), new BigDecimal("3405"), new BigDecimal("3430"),
                        BigDecimal.valueOf(420_000_000L), new BigDecimal("0.59"), "tencent-qfq-kline", LocalDateTime.now())
        );
        when(klineRepo.findAllAsc("sh000001", "SH000001")).thenReturn(idxBars);
        when(flowRepo.findRecentMarketDays(600)).thenReturn(List.of(
                new MarketFlowDTO.MarketFlowRow(
                        d3,
                        null, null, null, null,
                        null, null, null,
                        null, null, null, null,
                        null, null, null,
                        null,
                        new BigDecimal("2200000000000"), null, null,
                        null, null, new BigDecimal("5200000000"),
                        null, null, null, null,
                        null, null, "test", null)
        ));

        MarketQuotesService service = new MarketQuotesService(
                globalSvc, resolver, pool, repo, etfHist, altQuote, searchClient,
                cache, pulseClient, null, null, klineRepo, flowRepo, flowSvc, false);

        // 1) ETF：官方真实净申赎 + 份额变动，缺失日严格为 null，历史薄时触发后台异步补深市历史
        GlobalBenchmarkKlineView etfView = service.getKline("159915", "all", false);
        assertThat(etfView.capitalFlow()).isNotNull();
        assertThat(etfView.capitalFlow().supported()).isTrue();
        assertThat(etfView.capitalFlow().hasData()).isTrue();
        assertThat(etfView.capitalFlow().kind()).isEqualTo("ETF_SHARE_FLOW");
        assertThat(etfView.capitalFlow().validBars()).isEqualTo(2);
        assertThat(etfView.bars().get(0).netFlowYuan()).isNull();
        assertThat(etfView.bars().get(1).netFlowYuan()).isEqualByComparingTo("1140000000");
        assertThat(etfView.bars().get(1).flowAuxValue()).isEqualByComparingTo("500000000");
        assertThat(etfView.bars().get(2).netFlowYuan()).isEqualByComparingTo("1345800000");
        verify(flowSvc).ensureSymbolFlowAsync("ETF", "159915");

        // 2) 个股：东财主力净流入 + 超大单，缺失日严格为 null
        GlobalBenchmarkKlineView stockView = service.getKline("600519", "all", false);
        assertThat(stockView.capitalFlow()).isNotNull();
        assertThat(stockView.capitalFlow().kind()).isEqualTo("STOCK_MAIN_FLOW");
        assertThat(stockView.capitalFlow().validBars()).isEqualTo(1);
        assertThat(stockView.bars().get(0).netFlowYuan()).isNull();
        assertThat(stockView.bars().get(1).netFlowYuan()).isEqualByComparingTo("185000000");
        assertThat(stockView.bars().get(1).flowAuxValue()).isEqualByComparingTo("110000000");

        // 3) 核心指数：两市融资净买入，flowAuxValue 为 null
        GlobalBenchmarkKlineView idxView = service.getKline("SH000001", "all", false);
        assertThat(idxView.capitalFlow()).isNotNull();
        assertThat(idxView.capitalFlow().kind()).isEqualTo("INDEX_MARGIN_FLOW");
        assertThat(idxView.capitalFlow().validBars()).isEqualTo(1);
        assertThat(idxView.bars().get(0).netFlowYuan()).isNull();
        assertThat(idxView.bars().get(1).netFlowYuan()).isEqualByComparingTo("5200000000");
        assertThat(idxView.bars().get(1).flowAuxValue()).isNull();

        // 4) 沪市 ETF 516970 存在近期断档（如缺 12 月）或历史不足 60 日时，也应触发后台按需补齐
        when(klineRepo.findAllAsc("sh516970", "516970")).thenReturn(List.of(
                new GlobalBenchmarkKlineRepository.DailyBarRow("516970", d2,
                        new BigDecimal("0.980"), new BigDecimal("0.995"), new BigDecimal("0.975"), new BigDecimal("0.990"),
                        BigDecimal.valueOf(1_500_000L), BigDecimal.ZERO, "tencent-qfq-kline", LocalDateTime.now()),
                new GlobalBenchmarkKlineRepository.DailyBarRow("516970", d3,
                        new BigDecimal("0.990"), new BigDecimal("0.995"), new BigDecimal("0.970"), new BigDecimal("0.973"),
                        BigDecimal.valueOf(1_600_000L), new BigDecimal("-1.72"), "tencent-qfq-kline", LocalDateTime.now())
        ));
        when(flowRepo.findEtfShareFlowHistoryBetween(eq("516970"), any(), any())).thenReturn(List.of());
        GlobalBenchmarkKlineView sseEtfView = service.getKline("516970", "all", false);
        assertThat(sseEtfView.capitalFlow()).isNotNull();
        assertThat(sseEtfView.capitalFlow().supported()).isTrue();
        verify(flowSvc).ensureSymbolFlowAsync("ETF", "516970");
    }
}

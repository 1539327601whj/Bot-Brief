package com.ai.daily.screener;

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
}

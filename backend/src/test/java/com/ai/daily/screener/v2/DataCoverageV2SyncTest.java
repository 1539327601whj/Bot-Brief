package com.ai.daily.screener.v2;

import com.ai.daily.screener.AltQuoteSource;
import com.ai.daily.screener.EtfResearch;
import com.ai.daily.screener.IndexFundPool;
import com.ai.daily.screener.MarketDataClient;
import com.ai.daily.screener.OffPoolIndexClient;
import com.ai.daily.screener.ScreenerCache;
import com.ai.daily.screener.StockFinancialClient;
import com.ai.daily.screener.StockRow;
import com.ai.daily.screener.StockValuationClient;
import com.ai.daily.service.EtfPriceHistoryService;
import com.ai.daily.service.MarketValuationHistoryService;
import com.ai.daily.warehouse.InstrumentCode;
import com.ai.daily.warehouse.InstrumentResolver;
import com.ai.daily.warehouse.WarehouseProperties;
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
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DataCoverageV2SyncTest {

    @Test
    void eastmoneyKlineCooldownDoesNotBlockQuoteValuationOrFinancialsAndUsesTencentStockKline() {
        MarketDataClient marketDataClient = mock(MarketDataClient.class);
        AltQuoteSource altQuoteSource = mock(AltQuoteSource.class);
        StockValuationClient valuationClient = mock(StockValuationClient.class);
        StockFinancialClient financialClient = mock(StockFinancialClient.class);
        WarehouseRepository repository = mock(WarehouseRepository.class);
        ScreenerCache cache = new ScreenerCache(15, 20, 60, 10);
        WarehouseProperties props = new WarehouseProperties();
        props.setOnDemandEnabled(true);
        props.setCoreBudgetMs(3500);
        IndexFundPool pool = new IndexFundPool(new ClassPathResource("screener/index-pool.json"));

        // 模拟东财 push2his 子域已处于冷却，但 push2 与 datacenter-web 正常可用
        cache.enterCooldown(MarketDataClient.PROVIDER_EASTMONEY_KLINE);

        StockRow quoteRow = new StockRow();
        quoteRow.setCode("300750");
        quoteRow.setName("宁德时代");
        quoteRow.setPrice(new BigDecimal("248.50"));
        quoteRow.setPctChange(new BigDecimal("1.45"));
        quoteRow.setPeTtm(new BigDecimal("19.8"));
        quoteRow.setPb(new BigDecimal("4.2"));
        quoteRow.setListDate(LocalDate.of(2018, 6, 11));
        when(marketDataClient.fetchQuotes(List.of("0.300750")))
                .thenReturn(Map.of("300750", quoteRow));

        List<MarketDataClient.KlineRow> txRows = new ArrayList<>();
        LocalDate base = LocalDate.of(2024, 1, 2);
        for (int i = 0; i < 300; i++) {
            BigDecimal close = BigDecimal.valueOf(180 + i * 0.2);
            txRows.add(new MarketDataClient.KlineRow(
                    base.plusDays(i), close, close.add(BigDecimal.ONE), close.subtract(BigDecimal.ONE),
                    close, BigDecimal.valueOf(100000), null, null, null));
        }
        when(repository.existingPriceSources("STOCK:300750", "QFQ")).thenReturn(List.of());
        when(repository.latestPriceDate("STOCK:300750")).thenReturn(null);
        when(repository.countPrices("STOCK:300750")).thenReturn(0L);
        when(repository.latestPrice("STOCK:300750", "QFQ")).thenReturn(Optional.empty());
        when(altQuoteSource.fetchTencentKlineRowsBySymbol(eq("sz300750"), any(), anyInt()))
                .thenReturn(MarketDataClient.KlineRowsOutcome.ok(txRows, AltQuoteSource.PROVIDER_TENCENT));

        when(repository.latestValuation(eq("STOCK:300750"), any())).thenReturn(Optional.empty());
        when(valuationClient.fetchHistory("300750")).thenReturn(new StockValuationClient.History(
                "300750", "宁德时代",
                List.of(new StockValuationClient.Point(LocalDate.of(2026, 12, 5),
                        new BigDecimal("19.8"), new BigDecimal("4.2"), new BigDecimal("248.5"))),
                1, null));

        WarehouseRows.FinancialReport report = new WarehouseRows.FinancialReport(
                "300750", LocalDate.of(2026, 9, 30), "Q3",
                LocalDate.of(2026, 10, 22), LocalDate.of(2026, 10, 22),
                new BigDecimal("259000000000"), new BigDecimal("12.0"),
                new BigDecimal("36000000000"), new BigDecimal("15.5"),
                new BigDecimal("18.2"), new BigDecimal("24.5"), new BigDecimal("13.9"),
                new BigDecimal("67000000000"), new BigDecimal("730000000000"), new BigDecimal("230000000000"),
                new BigDecimal("500000000000"), new BigDecimal("440000000000"), new BigDecimal("290000000000"),
                null, null, new BigDecimal("800000000"), new BigDecimal("58000000000"),
                StockFinancialClient.SOURCE_FINANCIAL, LocalDateTime.of(2026, 12, 7, 20, 0));
        when(repository.financialsAvailableAsOf(eq("300750"), any(), anyInt())).thenReturn(List.of());
        when(financialClient.fetchReports("300750"))
                .thenReturn(new StockFinancialClient.Outcome(List.of(report), null));
        when(repository.moneyflow("300750", 1)).thenReturn(List.of());

        OnDemandSyncService service = new OnDemandSyncService(
                marketDataClient, altQuoteSource, valuationClient, financialClient,
                repository, cache, props, pool);

        OnDemandSyncService.SyncReport out = service.sync(InstrumentCode.stock("300750", "SZ"), null);

        verify(marketDataClient, never()).fetchKlineRows(any(), anyInt());
        verify(marketDataClient).fetchQuotes(List.of("0.300750"));
        verify(valuationClient).fetchHistory("300750");
        verify(financialClient).fetchReports("300750");
        verify(repository).upsertPrices(anyList());
        verify(repository).upsertValuations(anyList());
        verify(repository).upsertFinancials(List.of(report));
        assertThat(out.quoteStatus()).isEqualTo(DataStatus.OK);
        assertThat(out.priceStatus()).isEqualTo(DataStatus.OK);
        assertThat(out.valuationStatus()).isEqualTo(DataStatus.OK);
        // 核心财报已在首屏直连落库，仅缺辅助资金流时不阻塞首屏 syncPending
        assertThat(out.syncPending()).isFalse();
    }

    @Test
    void matchTrackingTargetResolvesCommonOffPoolEtfIndexAliases() {
        IndexFundPool pool = new IndexFundPool(new ClassPathResource("screener/index-pool.json"));
        InstrumentFactsService factsService = new InstrumentFactsService(
                mock(InstrumentResolver.class),
                mock(OnDemandSyncService.class),
                mock(WarehouseRepository.class),
                mock(MarketValuationHistoryService.class),
                pool,
                mock(EtfPriceHistoryService.class),
                mock(OffPoolIndexClient.class),
                mock(EtfLiveKlineService.class),
                mock(FundProfileClient.class),
                new ScreenerCache(15, 20, 60, 10),
                new WarehouseProperties(),
                mock(EtfResearch.class),
                mock(FredRates.class)
        );

        assertThat(factsService.matchTrackingTarget("中证全指证券公司指数")).isEqualTo("SZ399975");
        assertThat(factsService.matchTrackingTarget("上证科创板50成份指数")).isEqualTo("SH000688");
        assertThat(factsService.matchTrackingTarget("纳斯达克100指数（价格）")).isEqualTo("NDX");
        assertThat(factsService.matchTrackingTarget("中证科创创业50指数")).isEqualTo("CSI931643");
        assertThat(factsService.matchTrackingTarget("恒生中国企业指数")).isEqualTo("HKHSCEI");
    }
}

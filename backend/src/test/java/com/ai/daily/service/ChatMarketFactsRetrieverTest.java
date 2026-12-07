package com.ai.daily.service;

import com.ai.daily.entity.EtfPriceHistory;
import com.ai.daily.entity.MarketValuationHistory;
import com.ai.daily.screener.IndexFundPool;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ChatMarketFactsRetrieverTest {

    @Test
    void extractsStructuredValuationAndCagrForMentionedEtf() {
        IndexFundPool pool = new IndexFundPool(new ClassPathResource("screener/index-pool.json"));
        MarketValuationHistoryService valuationService = mock(MarketValuationHistoryService.class);
        EtfPriceHistoryService priceHistoryService = mock(EtfPriceHistoryService.class);

        MarketValuationHistory val = new MarketValuationHistory();
        val.setIndexCode("SH000300");
        val.setPeTtm(new BigDecimal("12.45"));
        val.setPePercentile(new BigDecimal("31.2"));
        val.setSource("中证指数官网");
        val.setTradeDate(LocalDate.of(2026, 12, 7));
        when(valuationService.latestForIndices(anyList())).thenReturn(Map.of("SH000300", val));

        List<EtfPriceHistory> rows = new ArrayList<>();
        LocalDate start = LocalDate.of(2023, 1, 3);
        for (int i = 0; i < 820; i++) {
            EtfPriceHistory row = new EtfPriceHistory();
            row.setFundCode("510300");
            row.setTradeDate(start.plusDays(i));
            row.setClose(BigDecimal.valueOf(3.50 + i * 0.001));
            row.setSource("腾讯前复权日线");
            row.setAdjustmentType("QFQ");
            rows.add(row);
        }
        when(priceHistoryService.latestBatch(eq(List.of("510300")), any(LocalDate.class), eq("QFQ")))
                .thenReturn(rows);

        ChatMarketFactsRetriever retriever = new ChatMarketFactsRetriever(
                pool, valuationService, priceHistoryService, null);

        List<ChatMarketFactsRetriever.FactPassage> passages =
                retriever.retrieve("沪深300ETF 现在估值分位和近三年年化是多少？");

        assertThat(passages).hasSize(1);
        ChatMarketFactsRetriever.FactPassage p = passages.get(0);
        assertThat(p.lookupCode()).isEqualTo("510300");
        assertThat(p.body())
                .contains("510300")
                .contains("PE(TTM)=12.45")
                .contains("历史 PE 分位=31.2%")
                .contains("近 3 年年化(CAGR)=");
    }

    @Test
    void extractsLocalWarehouseFactsForStockCode() {
        WarehouseRepository repo = mock(WarehouseRepository.class);
        when(repo.latestPrices(eq("STOCK:600519"), eq("QFQ"), anyInt())).thenReturn(List.of(
                new WarehouseRows.PriceBar("STOCK:600519", LocalDate.of(2026, 12, 7), "QFQ",
                        new BigDecimal("1500"), new BigDecimal("1520"), new BigDecimal("1490"),
                        new BigDecimal("1510"), new BigDecimal("1000"), new BigDecimal("150000000"),
                        new BigDecimal("0.4"), new BigDecimal("0.6"), "eastmoney-kline", LocalDateTime.now())
        ));
        when(repo.valuationSeries(eq("STOCK:600519"), eq("eastmoney-valueanalysis"), any()))
                .thenReturn(List.of(
                        new WarehouseRows.ValuationPoint("STOCK:600519", LocalDate.of(2026, 12, 1),
                                new BigDecimal("21.0"), new BigDecimal("6.8"), null, null,
                                new BigDecimal("1490"), null, "eastmoney-valueanalysis", LocalDateTime.now()),
                        new WarehouseRows.ValuationPoint("STOCK:600519", LocalDate.of(2026, 12, 7),
                                new BigDecimal("22.4"), new BigDecimal("7.1"), null, null,
                                new BigDecimal("1510"), null, "eastmoney-valueanalysis", LocalDateTime.now())
                ));
        when(repo.financialsAvailableAsOf(eq("600519"), any(), anyInt())).thenReturn(List.of());

        ChatMarketFactsRetriever retriever = new ChatMarketFactsRetriever(null, null, null, repo);
        List<ChatMarketFactsRetriever.FactPassage> passages = retriever.retrieve("帮我看看 600519 现在估值多少");

        assertThat(passages).hasSize(1);
        assertThat(passages.get(0).lookupCode()).isEqualTo("600519");
        assertThat(passages.get(0).body()).contains("PE(TTM)=22.40");
    }
}

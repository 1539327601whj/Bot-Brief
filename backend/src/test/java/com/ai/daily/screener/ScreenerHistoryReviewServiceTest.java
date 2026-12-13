package com.ai.daily.screener;

import com.ai.daily.entity.EtfPriceHistory;
import com.ai.daily.service.EtfPriceHistoryService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ScreenerHistoryReviewServiceTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void computesReturnsAndBenchmarkExcessFromLocalSnapshotWithoutNetwork() throws Exception {
        ScreenerHistoryService historyService = mock(ScreenerHistoryService.class);
        ScreenerPrefetchService prefetchService = mock(ScreenerPrefetchService.class);
        EtfPriceHistoryService etfPriceService = mock(EtfPriceHistoryService.class);

        String snapJson = """
                {
                  "steadyStocks": [
                    { "row": { "code": "600519", "name": "贵州茅台", "price": 1400.00 } },
                    { "row": { "code": "000333", "name": "美的集团", "price": 60.00 } }
                  ],
                  "growthStocks": [
                    { "row": { "code": "300750", "name": "宁德时代", "price": 200.00 } }
                  ],
                  "indexFunds": [
                    {
                      "indexCode": "SH000300",
                      "indexName": "沪深300",
                      "etfCode": "510300",
                      "etfName": "沪深300ETF",
                      "price": 4.000,
                      "qualification": "qualified"
                    }
                  ]
                }
                """;
        JsonNode resultNode = mapper.readTree(snapJson);
        ScreenerHistoryDTO.Item meta = new ScreenerHistoryDTO.Item(
                42L, "2026-10-10 16:00:00", "admin@brief.ai", "index_first", "both", 5,
                1000, 320, 120, 90, 30, 47, 1, List.of(), List.of(), List.of(), new ScreenerParams());
        when(historyService.detail(42L)).thenReturn(Optional.of(new ScreenerHistoryDTO.Detail(meta, resultNode)));

        StockRow s1 = new StockRow();
        s1.setCode("600519");
        s1.setPrice(new BigDecimal("1540.00")); // +10.00%
        StockRow s2 = new StockRow();
        s2.setCode("000333");
        s2.setPrice(new BigDecimal("57.00"));   // -5.00%
        StockRow g1 = new StockRow();
        g1.setCode("300750");
        g1.setPrice(new BigDecimal("230.00"));  // +15.00%

        when(prefetchService.latestSnapshotUpTo(any(LocalDate.class), anyInt()))
                .thenReturn(Optional.of(new MarketDataClient.UniverseSnapshot(
                        List.of(s1, s2, g1), 3, 0, LocalDate.of(2026, 12, 7), null)));

        EtfPriceHistory etfLatest = new EtfPriceHistory();
        etfLatest.setFundCode("510300");
        etfLatest.setTradeDate(LocalDate.of(2026, 12, 7));
        etfLatest.setClose(new BigDecimal("4.200")); // +5.00%
        when(etfPriceService.latestBatch(anyList(), any(LocalDate.class), eq("QFQ")))
                .thenReturn(List.of(etfLatest));

        ScreenerHistoryReviewService reviewService = new ScreenerHistoryReviewService(
                historyService, prefetchService, null, etfPriceService, null);

        ScreenerHistoryReviewService.ReviewView review = reviewService.review(42L).orElseThrow();

        assertThat(review.benchmarkReturnPct()).isEqualByComparingTo("5.00");
        assertThat(review.buckets()).hasSize(3);

        ScreenerHistoryReviewService.BucketSummary steady = review.buckets().get(0);
        assertThat(steady.group()).isEqualTo("STEADY");
        assertThat(steady.pricedCount()).isEqualTo(2);
        // (+10.00% + -5.00%) / 2 = +2.50%，1 只上涨 (50%)，1 只跑赢 +5.00% (50%)
        assertThat(steady.avgReturnPct()).isEqualByComparingTo("2.50");
        assertThat(steady.positiveRatioPct()).isEqualByComparingTo("50.0");
        assertThat(steady.beatBenchmarkRatioPct()).isEqualByComparingTo("50.0");

        ScreenerHistoryReviewService.CandidateOutcome catl = review.items().stream()
                .filter(i -> "300750".equals(i.code()))
                .findFirst().orElseThrow();
        assertThat(catl.returnPct()).isEqualByComparingTo("15.00");
        assertThat(catl.excessVsBenchmarkPct()).isEqualByComparingTo("10.00");
        etfLatest.setTradeDate(LocalDate.of(2026,12,8));
        var delayed = reviewService.review(42L).orElseThrow();
        assertThat(delayed.items().get(0).excessVsBenchmarkPct()).isNull();
        assertThat(delayed.buckets().get(0).beatBenchmarkRatioPct()).isNull();
        etfLatest.setTradeDate(LocalDate.of(2026,10,9));
        var stale = reviewService.review(42L).orElseThrow();
        assertThat(stale.benchmarkReturnPct()).isNull();
        assertThat(stale.items().get(3).returnPct()).isNull();
    }
}

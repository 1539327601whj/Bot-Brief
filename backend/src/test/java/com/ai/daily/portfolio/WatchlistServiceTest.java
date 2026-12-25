package com.ai.daily.portfolio;

import com.ai.daily.portfolio.WatchlistRepository.WatchlistRow;
import com.ai.daily.portfolio.WatchlistService.UpsertWatchlistRequest;
import com.ai.daily.portfolio.WatchlistService.WatchlistItemView;
import com.ai.daily.screener.AltQuoteSource;
import com.ai.daily.screener.MarketDataClient;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WatchlistServiceTest {

    @Test
    void upsertResolvesStockNameFromLiveQuoteWhenMissing() {
        WatchlistRepository repo = mock(WatchlistRepository.class);
        AltQuoteSource alt = mock(AltQuoteSource.class);

        when(repo.listByUser(7L))
                .thenReturn(List.of())
                .thenReturn(List.of(new WatchlistRow(
                        1L, 7L, "600519", "STOCK", "贵州茅台", null, null,
                        LocalDateTime.of(2026, 12, 25, 14, 30),
                        LocalDateTime.of(2026, 12, 25, 14, 30))));

        MarketDataClient.EtfQuote liveQuote = new MarketDataClient.EtfQuote(
                "600519", "贵州茅台", new BigDecimal("1488.50"), new BigDecimal("1.25"),
                null, null, null, null, null, null, null, "tencent");
        when(alt.fetchTencentQuotesBySymbols(anyList())).thenReturn(Map.of("600519", liveQuote));

        WatchlistService svc = new WatchlistService(repo, null, alt, null, null);
        List<WatchlistItemView> result = svc.upsert(
                7L, new UpsertWatchlistRequest("600519", null, null, null, null, false));

        verify(repo).upsert(eq(7L), eq("600519"), eq("STOCK"), eq("贵州茅台"), any(), any());
        assertThat(result).hasSize(1);
        assertThat(result.get(0).name()).isEqualTo("贵州茅台");
        assertThat(result.get(0).livePrice()).isEqualByComparingTo("1488.50");
    }

    @Test
    void upsertResolvesCatalogEtfNameAndAcceptsBseCodes() {
        WatchlistRepository repo = mock(WatchlistRepository.class);
        when(repo.listByUser(9L)).thenReturn(List.of());

        WatchlistService svc = new WatchlistService(repo, null, null, null, null);
        svc.upsert(9L, new UpsertWatchlistRequest("510300", null, null, "核心宽基", null, false));
        verify(repo).upsert(eq(9L), eq("510300"), eq("ETF"), eq("沪深300ETF华泰柏瑞"), eq("核心宽基"), any());

        svc.upsert(9L, new UpsertWatchlistRequest("430047", "STOCK", "诺思兰德", null, null, false));
        verify(repo).upsert(eq(9L), eq("430047"), eq("STOCK"), eq("诺思兰德"), any(), any());
    }

    @Test
    void rejectsNonSixDigitCodeAndSupportsDelete() {
        WatchlistRepository repo = mock(WatchlistRepository.class);
        when(repo.listByUser(9L)).thenReturn(List.of());
        WatchlistService svc = new WatchlistService(repo, null, null, null, null);

        assertThatThrownBy(() -> svc.upsert(9L, new UpsertWatchlistRequest("SH000001", "INDEX", "上证指数", null, null, false)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("6 位有效 A 股或 ETF 代码");

        List<WatchlistItemView> afterDelete = svc.delete(9L, "600519");
        verify(repo).delete(9L, "600519");
        assertThat(afterDelete).isEmpty();
    }
}

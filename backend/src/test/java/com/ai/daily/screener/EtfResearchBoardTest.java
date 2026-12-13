package com.ai.daily.screener;

import com.ai.daily.screener.EtfObservationStore.*;
import com.ai.daily.screener.MarketPulseRuleEngine.RawQuote;
import com.ai.daily.screener.v2.FundProfileClient;
import com.ai.daily.service.EtfPriceHistoryService;
import com.ai.daily.warehouse.WarehouseRepository;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class EtfResearchBoardTest {
    @Test
    void verifiesTrackingTargetInsteadOfMatchingNameAlone() {
        var pool = mock(IndexFundPool.class);
        when(pool.withEtf()).thenReturn(List.of(new IndexFundPool.Fund("SH000300","沪深300","broad",null,null,
                null,null,"510300",1,"沪深300ETF","沪深300")));
        var store = mock(EtfObservationStore.class);
        when(store.listings()).thenReturn(List.of(
                new Listing("510310","沪深300ETF",null),
                new Listing("510330","沪深300ETF","INDEX:SH000300"),
                new Listing("159919","沪深300ETF",null),
                new Listing("159998","沪深300增强ETF","INDEX:SH000300")));
        when(store.profiles()).thenReturn(Map.of("510310",new Profile("510310",null,"沪深300指数",null,null,
                null,null,null,null,LocalDateTime.now())));
        var board = new EtfResearchBoard(pool,mock(WarehouseRepository.class),mock(EtfPriceHistoryService.class),
                store,mock(MarketPulseClient.class),mock(FundProfileClient.class));
        assertThat(board.board().funds()).extracting(EtfResearchBoard.Product::code)
                .containsExactlyInAnyOrder("510300","510310","510330","518880");
        assertThatThrownBy(() -> board.prices(List.of("159919"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> board.refresh("600000")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void onlyFinalDatedQuotesWithValidIopvAreArchived() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        EtfObservationStore store = new EtfObservationStore(jdbc);
        LocalDate friday = LocalDate.of(2026,12,11);
        var closing = quote(friday.atTime(15,0),BigDecimal.TEN);
        assertThat(EtfObservationStore.premium(closing)).isEqualByComparingTo("-1");
        assertThat(EtfObservationStore.premium(quote(friday.atTime(15,0),null))).isNull();
        store.saveClosingQuotes(List.of(closing), friday.plusDays(1));
        store.saveClosingQuotes(List.of(closing), friday.plusDays(3));
        store.saveClosingQuotes(List.of(quote(friday.atTime(14,59),BigDecimal.TEN)),friday);
        verifyNoInteractions(jdbc);
        store.saveClosingQuotes(List.of(closing),friday);
        verify(jdbc).batchUpdate(anyString(),anyList());
        assertThat(EtfResearchBoard.completedDay(friday.plusDays(3).atTime(14,30))).isEqualTo(friday);
    }

    private RawQuote quote(LocalDateTime time, BigDecimal iopv) {
        return new RawQuote("sh510300","510300","test",new BigDecimal("9.90"),null,null,null,null,
                null,null,null,null,null,iopv,null,time,"tencent");
    }
}

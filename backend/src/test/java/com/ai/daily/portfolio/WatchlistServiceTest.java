package com.ai.daily.portfolio;

import com.ai.daily.entity.PushChannel;
import com.ai.daily.portfolio.PortfolioAnalyticsRepository.PriceAlertRow;
import com.ai.daily.portfolio.PortfolioRepository.AccountRow;
import com.ai.daily.portfolio.WatchlistRepository.WatchlistRow;
import com.ai.daily.portfolio.WatchlistService.UpsertWatchlistRequest;
import com.ai.daily.portfolio.WatchlistService.WatchlistItemView;
import com.ai.daily.screener.AltQuoteSource;
import com.ai.daily.screener.MarketDataClient;
import com.ai.daily.service.PushChannelService;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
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

    @Test
    void reportsRealPriceAlertOutcomesForDisabledActiveFailedAndPushSwitchState() {
        WatchlistRepository repo = mock(WatchlistRepository.class);
        PortfolioAnalyticsRepository analytics = mock(PortfolioAnalyticsRepository.class);
        PortfolioRepository pfRepo = mock(PortfolioRepository.class);
        PushChannelService chSvc = mock(PushChannelService.class);

        WatchlistRow row = new WatchlistRow(
                1L, 7L, "510300", "ETF", "沪深300ETF", "回踩观察", new BigDecimal("3.7500"),
                LocalDateTime.of(2026, 12, 29, 14, 0), LocalDateTime.of(2026, 12, 29, 14, 0));
        when(repo.listByUser(7L)).thenReturn(List.of(row));

        // 持仓总推送关闭：绝不自动修改用户开关，如实告知 externalPushReady=false
        AccountRow pushOffAcc = new AccountRow(
                1L, 7L, "THS", BigDecimal.ZERO, null,
                new BigDecimal("25"), new BigDecimal("40"), new BigDecimal("1.5"),
                new BigDecimal("-12"), new BigDecimal("25"),
                false, null, "MANUAL", null, null);
        when(pfRepo.findAccount(7L)).thenReturn(Optional.of(pushOffAcc));
        when(chSvc.listEnabledByUser(7L)).thenReturn(List.of());

        WatchlistService svc = new WatchlistService(repo, analytics, null, null, null, pfRepo, chSvc);
        UpsertWatchlistRequest req = new UpsertWatchlistRequest(
                "510300", "ETF", "沪深300ETF", "回踩观察", new BigDecimal("3.75"), true);

        // 1) 已停用同价提醒：不自动启用、不插重复行、明确返回 EXISTING_DISABLED 与原 alertId
        PriceAlertRow disabled = new PriceAlertRow(
                88L, 7L, "510300", "沪深300ETF", PortfolioAnalyticsDTO.COND_PRICE_BELOW,
                new BigDecimal("3.7500"), "旧提醒", false, null, 0);
        when(analytics.listPriceAlerts(7L)).thenReturn(List.of(disabled));

        List<WatchlistItemView> disabledRes = svc.upsert(7L, req);
        assertThat(disabledRes).hasSize(1);
        assertThat(disabledRes.get(0).priceAlertStatus()).isEqualTo(WatchlistService.ALERT_STATUS_EXISTING_DISABLED);
        assertThat(disabledRes.get(0).priceAlertId()).isEqualTo(88L);
        assertThat(disabledRes.get(0).externalPushReady()).isFalse();
        verify(analytics, never()).insertPriceAlert(any(), anyString(), anyString(), anyString(), any(), any());
        verify(analytics, never()).updateAlertEnabled(any(), any(), eq(true));

        // 2) 已有生效同价提醒：返回 ALREADY_ACTIVE
        PriceAlertRow active = new PriceAlertRow(
                89L, 7L, "510300", "沪深300ETF", PortfolioAnalyticsDTO.COND_PRICE_BELOW,
                new BigDecimal("3.7500"), "有效提醒", true, null, 0);
        when(analytics.listPriceAlerts(7L)).thenReturn(List.of(active));
        List<WatchlistItemView> activeRes = svc.upsert(7L, req);
        assertThat(activeRes.get(0).priceAlertStatus()).isEqualTo(WatchlistService.ALERT_STATUS_ALREADY_ACTIVE);
        assertThat(activeRes.get(0).externalPushReady()).isFalse();
        assertThat(activeRes.get(0).externalPushNote()).contains("总推送开关");

        // 3) 建提醒数据库异常：严禁吞异常假成功，必须返回 FAILED
        when(analytics.listPriceAlerts(7L)).thenReturn(List.of());
        doThrow(new RuntimeException("DB连接超时"))
                .when(analytics).insertPriceAlert(eq(7L), eq("510300"), anyString(), anyString(), any(), any());
        List<WatchlistItemView> failRes = svc.upsert(7L, req);
        assertThat(failRes.get(0).priceAlertStatus()).isEqualTo(WatchlistService.ALERT_STATUS_FAILED);
        assertThat(failRes.get(0).priceAlertMessage()).contains("DB连接超时");

        // 4) 新建成功且推送开启+有启用渠道：返回 CREATED 且 externalPushReady=true
        PortfolioAnalyticsRepository analyticsOk = mock(PortfolioAnalyticsRepository.class);
        when(analyticsOk.listPriceAlerts(7L)).thenReturn(List.of()).thenReturn(List.of(active));
        AccountRow pushOnAcc = new AccountRow(
                1L, 7L, "THS", BigDecimal.ZERO, null,
                new BigDecimal("25"), new BigDecimal("40"), new BigDecimal("1.5"),
                new BigDecimal("-12"), new BigDecimal("25"),
                true, null, "MANUAL", null, null);
        PushChannel ch = new PushChannel();
        ch.setId(10L);
        ch.setEnabled(true);
        when(pfRepo.findAccount(7L)).thenReturn(Optional.of(pushOnAcc));
        when(chSvc.listEnabledByUser(7L)).thenReturn(List.of(ch));
        WatchlistService svcOk = new WatchlistService(repo, analyticsOk, null, null, null, pfRepo, chSvc);
        List<WatchlistItemView> createdRes = svcOk.upsert(7L, req);
        assertThat(createdRes.get(0).priceAlertStatus()).isEqualTo(WatchlistService.ALERT_STATUS_CREATED);
        assertThat(createdRes.get(0).externalPushReady()).isTrue();
    }
}

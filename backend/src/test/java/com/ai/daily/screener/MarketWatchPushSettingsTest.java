package com.ai.daily.screener;

import com.ai.daily.dto.Result;
import com.ai.daily.dto.SubscriptionDTO;
import com.ai.daily.entity.PushChannel;
import com.ai.daily.entity.Subscription;
import com.ai.daily.entity.User;
import com.ai.daily.screener.MarketPulseDTO.PulseSnapshot;
import com.ai.daily.screener.MarketPulseRuleEngine.RawNews;
import com.ai.daily.screener.MarketWatchPushSettingsDTO.PushSettingsView;
import com.ai.daily.screener.MarketWatchPushSettingsDTO.UpdatePushSettingsRequest;
import com.ai.daily.security.UserPrincipal;
import com.ai.daily.service.PushChannelService;
import com.ai.daily.service.PushLogService;
import com.ai.daily.service.SubscriptionPreferences;
import com.ai.daily.service.SubscriptionService;
import com.ai.daily.service.push.PushDispatcher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MarketWatchPushSettingsTest {

    @AfterEach
    void clearSecurity() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @SuppressWarnings("unchecked")
    void serviceDefaultsToEnabledAndPersistsPartialUpdatesIntoCache() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        PushChannelService channelService = mock(PushChannelService.class);
        PushChannel ch = new PushChannel();
        ch.setId(9L);
        ch.setEnabled(true);
        when(channelService.listEnabledByUser(1L)).thenReturn(List.of(ch));
        when(jdbc.query(anyString(), any(RowMapper.class), eq(1L))).thenReturn(List.of());
        when(jdbc.update(anyString(), any(), any(), any(), any(), any(), any(), any())).thenReturn(1);

        MarketWatchPushSettingsService svc = new MarketWatchPushSettingsService(jdbc, channelService);

        PushSettingsView initial = svc.getForUser(1L, false);
        assertThat(initial.preMarketPushEnabled()).isTrue();
        assertThat(initial.auctionAlertPushEnabled()).isTrue();
        assertThat(initial.intradayMiddayPushEnabled()).isTrue();
        assertThat(initial.intradayLatePushEnabled()).isTrue();
        assertThat(initial.sentinelPushEnabled()).isTrue();
        assertThat(initial.enabledChannelCount()).isEqualTo(1);

        // 仅关闭盘前简报与盘中午间复盘，其余保持开启
        PushSettingsView updated = svc.updateForUser(1L, new UpdatePushSettingsRequest(
                false, null, false, null, false));
        assertThat(updated.preMarketPushEnabled()).isFalse();
        assertThat(updated.auctionAlertPushEnabled()).isTrue();
        assertThat(updated.intradayMiddayPushEnabled()).isFalse();
        assertThat(updated.intradayLatePushEnabled()).isTrue();
        assertThat(updated.sentinelPushEnabled()).isFalse();
        assertThat(updated.updatedAt()).isNotBlank();

        // 内存缓存即时生效
        assertThat(svc.isPreMarketPushEnabled(1L)).isFalse();
        assertThat(svc.isAuctionAlertPushEnabled(1L)).isTrue();
        assertThat(svc.isIntradayMiddayPushEnabled(1L)).isFalse();
        assertThat(svc.isIntradayLatePushEnabled(1L)).isTrue();
        assertThat(svc.isSentinelPushEnabled(1L)).isFalse();
    }

    @Test
    void sentinelSkipsUsersWhoManuallyDisabledSentinelPush() throws Exception {
        SubscriptionService subSvc = mock(SubscriptionService.class);
        SubscriptionPreferences prefs = mock(SubscriptionPreferences.class);
        PushChannelService chSvc = mock(PushChannelService.class);
        PushLogService logSvc = mock(PushLogService.class);
        PushDispatcher dispatcher = mock(PushDispatcher.class);
        MarketWatchPushSettingsService settingsSvc = mock(MarketWatchPushSettingsService.class);

        Subscription subOff = new Subscription();
        subOff.setUserId(1L);
        Subscription subOn = new Subscription();
        subOn.setUserId(2L);
        when(subSvc.listEnabled()).thenReturn(List.of(subOff, subOn));

        SubscriptionDTO.TopicScheduleItemDTO pulseTopic = new SubscriptionDTO.TopicScheduleItemDTO();
        pulseTopic.setTopic("ETF消息面");
        pulseTopic.setEnabled(true);
        when(prefs.enabledTopicItems(any())).thenReturn(List.of(pulseTopic));

        PushChannel ch1 = new PushChannel();
        ch1.setId(11L);
        ch1.setChannelType("wechat");
        PushChannel ch2 = new PushChannel();
        ch2.setId(22L);
        ch2.setChannelType("wechat");
        when(chSvc.listEnabledByUser(1L)).thenReturn(List.of(ch1));
        when(chSvc.listEnabledByUser(2L)).thenReturn(List.of(ch2));
        when(logSvc.claimScheduled(anyLong(), any(), anyLong(), anyString(), anyString())).thenReturn(100L);

        when(settingsSvc.isSentinelPushEnabled(1L)).thenReturn(false);
        when(settingsSvc.isSentinelPushEnabled(2L)).thenReturn(true);

        MarketPulseAlertSentinel sentinel = new MarketPulseAlertSentinel(
                subSvc, prefs, chSvc, logSvc, dispatcher, settingsSvc, true, 3, 2.5);

        LocalDateTime now = LocalDateTime.of(2026, 12, 24, 10, 30);
        List<RawNews> breaking = List.of(new RawNews(
                "", "【央行宣布降准0.5个百分点释放长期资金1万亿元】加大货币政策逆周期调节。",
                now.minusMinutes(10), "新浪财经 7x24", "https://example.com/1", List.of("宏观", "焦点")));
        PulseSnapshot snap = MarketPulseRuleEngine.evaluate(
                now, Map.of(), Map.of(), Map.of(), null, null, breaking, Map.of(),
                List.of(MarketPulseRuleEngine.DEFAULT_ETFS.get(0)), List.of(), null);

        sentinel.inspectAndDispatch(snap, now);

        // 用户 1 手动关闭哨兵推送 -> 跳过；用户 2 开启 -> 正常发送 1 次
        verify(dispatcher, never()).sendOne(eq(ch1), any());
        verify(dispatcher, times(1)).sendOne(eq(ch2), any());
    }

    @Test
    void controllerEnforcesPushSettingsPermissions() {
        MarketPulseService pulseSvc = mock(MarketPulseService.class);
        GlobalBenchmarkKlineService klineSvc = mock(GlobalBenchmarkKlineService.class);
        SectorMoneyFlowService flowSvc = mock(SectorMoneyFlowService.class);
        MarketWatchPushSettingsService settingsSvc = mock(MarketWatchPushSettingsService.class);

        PushSettingsView demoView = new PushSettingsView(true, true, true, true, true, true, 1, null);
        PushSettingsView userView = new PushSettingsView(false, true, true, true, false, false, 1, "2026-12-24 14:00:00");
        PushSettingsView adminView = new PushSettingsView(false, true, false, true, false, false, 1, "2026-12-24 14:00:00");
        when(settingsSvc.getForUser(20L, true)).thenReturn(demoView);
        when(settingsSvc.getForUser(10L, false)).thenReturn(userView);
        when(settingsSvc.updateForUser(eq(10L), any())).thenReturn(userView);
        when(settingsSvc.getForUser(1L, false)).thenReturn(adminView);
        when(settingsSvc.updateForUser(eq(1L), any())).thenReturn(adminView);

        MarketPulseController controller = new MarketPulseController(pulseSvc, klineSvc, flowSvc, settingsSvc);

        // 普通正式登录账号可读写自己的推送设置（P0-4）
        setPrincipal(10L, "USER", User.ACCOUNT_NORMAL);
        assertThat(controller.getPushSettings().getCode()).isEqualTo(200);
        assertThat(controller.updatePushSettings(new UpdatePushSettingsRequest(false, null, null, null, null)).getCode())
                .isEqualTo(200);

        // Demo 只读，禁止修改
        setPrincipal(20L, "USER", User.ACCOUNT_DEMO);
        Result<PushSettingsView> demoRes = controller.getPushSettings();
        assertThat(demoRes.getCode()).isEqualTo(200);
        assertThat(demoRes.getData().readOnly()).isTrue();
        assertThat(controller.updatePushSettings(new UpdatePushSettingsRequest(false, null, null, null, null)).getCode())
                .isEqualTo(403);

        // 管理员可读写
        setPrincipal(1L, "ADMIN", User.ACCOUNT_NORMAL);
        assertThat(controller.getPushSettings().getCode()).isEqualTo(200);
        assertThat(controller.updatePushSettings(new UpdatePushSettingsRequest(false, null, false, null, false)).getCode())
                .isEqualTo(200);
    }

    private static void setPrincipal(Long userId, String role, String accountType) {
        UserPrincipal principal = new UserPrincipal(
                userId, "test@example.com", role, accountType, "", true);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));
    }
}

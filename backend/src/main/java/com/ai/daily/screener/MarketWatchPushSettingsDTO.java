package com.ai.daily.screener;

/**
 * 「市场观察 · 盘前/盘中定时推送与突发哨兵手动开关」DTO。
 */
public final class MarketWatchPushSettingsDTO {

    private MarketWatchPushSettingsDTO() {
    }

    public record PushSettingsView(
            boolean preMarketPushEnabled,
            boolean auctionAlertPushEnabled,
            boolean intradayMiddayPushEnabled,
            boolean intradayLatePushEnabled,
            boolean sentinelPushEnabled,
            boolean readOnly,
            int enabledChannelCount,
            String updatedAt
    ) {
    }

    public record UpdatePushSettingsRequest(
            Boolean preMarketPushEnabled,
            Boolean auctionAlertPushEnabled,
            Boolean intradayMiddayPushEnabled,
            Boolean intradayLatePushEnabled,
            Boolean sentinelPushEnabled
    ) {
    }
}

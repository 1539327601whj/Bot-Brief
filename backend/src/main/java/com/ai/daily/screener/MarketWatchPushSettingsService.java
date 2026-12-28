package com.ai.daily.screener;

import com.ai.daily.entity.PushChannel;
import com.ai.daily.screener.MarketWatchPushSettingsDTO.PushSettingsView;
import com.ai.daily.screener.MarketWatchPushSettingsDTO.UpdatePushSettingsRequest;
import com.ai.daily.service.PushChannelService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 「市场观察 · 盘前/盘中推送与突发哨兵」用户级持久化开关服务。
 *
 * <p>核心原则：
 * <ul>
 *   <li>将「后台定时生成与历史归档」与「是否外发消息推送」彻底解耦；关闭开关后页面仍按时生成与归档，只是不再外推打扰；</li>
 *   <li>未显式配置过的老用户默认全开，平滑兼容原有行为；一旦在前端关闭，立即持久化落库并即时拦截对应定时推送；</li>
 *   <li>带进程内按 {@code userId} 缓存并在更新时同步刷新，避免定时巡检频繁查库。</li>
 * </ul>
 */
@Slf4j
@Service
public class MarketWatchPushSettingsService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private static final String SELECT_SQL = """
            SELECT pre_market_push_enabled, auction_alert_push_enabled,
                   intraday_midday_push_enabled, intraday_late_push_enabled,
                   sentinel_push_enabled, updated_at
            FROM market_watch_push_settings
            WHERE user_id = ?
            """;

    private static final String UPSERT_SQL = """
            INSERT INTO market_watch_push_settings (
                user_id,
                pre_market_push_enabled,
                auction_alert_push_enabled,
                intraday_midday_push_enabled,
                intraday_late_push_enabled,
                sentinel_push_enabled,
                updated_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?)
            ON DUPLICATE KEY UPDATE
                pre_market_push_enabled = VALUES(pre_market_push_enabled),
                auction_alert_push_enabled = VALUES(auction_alert_push_enabled),
                intraday_midday_push_enabled = VALUES(intraday_midday_push_enabled),
                intraday_late_push_enabled = VALUES(intraday_late_push_enabled),
                sentinel_push_enabled = VALUES(sentinel_push_enabled),
                updated_at = VALUES(updated_at)
            """;

    public record SettingsRow(
            boolean preMarketPushEnabled,
            boolean auctionAlertPushEnabled,
            boolean intradayMiddayPushEnabled,
            boolean intradayLatePushEnabled,
            boolean sentinelPushEnabled,
            @Nullable LocalDateTime updatedAt
    ) {
        public static final SettingsRow DEFAULT_ENABLED =
                new SettingsRow(true, true, true, true, true, null);
        public static final SettingsRow FAIL_CLOSED =
                new SettingsRow(false, false, false, false, false, null);
    }

    private final JdbcTemplate jdbcTemplate;
    @Nullable
    private final PushChannelService pushChannelService;
    private final Map<Long, SettingsRow> cache = new ConcurrentHashMap<>();

    @Autowired
    public MarketWatchPushSettingsService(
            JdbcTemplate jdbcTemplate,
            @Nullable PushChannelService pushChannelService) {
        this.jdbcTemplate = jdbcTemplate;
        this.pushChannelService = pushChannelService;
    }

    public PushSettingsView getForUser(@Nullable Long userId, boolean readOnly) {
        SettingsRow row = userId == null ? SettingsRow.DEFAULT_ENABLED : loadOrDefault(userId);
        int enabledChannels = countEnabledChannels(userId);
        return toView(row, readOnly, enabledChannels);
    }

    public PushSettingsView updateForUser(Long userId, @Nullable UpdatePushSettingsRequest req) {
        if (userId == null || userId <= 0) {
            throw new IllegalArgumentException("无效的用户标识");
        }
        SettingsRow current = loadOrDefault(userId);
        boolean preMarket = req != null && req.preMarketPushEnabled() != null
                ? req.preMarketPushEnabled() : current.preMarketPushEnabled();
        boolean auction = req != null && req.auctionAlertPushEnabled() != null
                ? req.auctionAlertPushEnabled() : current.auctionAlertPushEnabled();
        boolean midday = req != null && req.intradayMiddayPushEnabled() != null
                ? req.intradayMiddayPushEnabled() : current.intradayMiddayPushEnabled();
        boolean late = req != null && req.intradayLatePushEnabled() != null
                ? req.intradayLatePushEnabled() : current.intradayLatePushEnabled();
        boolean sentinel = req != null && req.sentinelPushEnabled() != null
                ? req.sentinelPushEnabled() : current.sentinelPushEnabled();

        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        jdbcTemplate.update(
                UPSERT_SQL,
                userId,
                preMarket ? 1 : 0,
                auction ? 1 : 0,
                midday ? 1 : 0,
                late ? 1 : 0,
                sentinel ? 1 : 0,
                Timestamp.valueOf(now)
        );
        SettingsRow saved = new SettingsRow(preMarket, auction, midday, late, sentinel, now);
        cache.put(userId, saved);
        log.info("用户更新市场观察推送开关 user={} preMarket={} auction={} midday={} late={} sentinel={}",
                userId, preMarket, auction, midday, late, sentinel);
        return toView(saved, false, countEnabledChannels(userId));
    }

    public boolean isPreMarketPushEnabled(@Nullable Long userId) {
        return userId == null || loadOrDefault(userId).preMarketPushEnabled();
    }

    public boolean isAuctionAlertPushEnabled(@Nullable Long userId) {
        return userId == null || loadOrDefault(userId).auctionAlertPushEnabled();
    }

    public boolean isIntradayMiddayPushEnabled(@Nullable Long userId) {
        return userId == null || loadOrDefault(userId).intradayMiddayPushEnabled();
    }

    public boolean isIntradayLatePushEnabled(@Nullable Long userId) {
        return userId == null || loadOrDefault(userId).intradayLatePushEnabled();
    }

    public boolean isSentinelPushEnabled(@Nullable Long userId) {
        return userId == null || loadOrDefault(userId).sentinelPushEnabled();
    }

    SettingsRow loadOrDefault(Long userId) {
        SettingsRow cached = cache.get(userId);
        if (cached != null) return cached;
        try {
            List<SettingsRow> rows = jdbcTemplate.query(SELECT_SQL, (rs, rowNum) -> {
                Timestamp ts = rs.getTimestamp("updated_at");
                return new SettingsRow(
                        rs.getBoolean("pre_market_push_enabled"),
                        rs.getBoolean("auction_alert_push_enabled"),
                        rs.getBoolean("intraday_midday_push_enabled"),
                        rs.getBoolean("intraday_late_push_enabled"),
                        rs.getBoolean("sentinel_push_enabled"),
                        ts == null ? null : ts.toLocalDateTime()
                );
            }, userId);
            SettingsRow resolved = rows.isEmpty() ? SettingsRow.DEFAULT_ENABLED : rows.get(0);
            cache.put(userId, resolved);
            return resolved;
        } catch (DataAccessException e) {
            // fail-closed：DB 短暂不可用时暂不放行自动推送，避免误打扰已关闭开关的用户（且不写入缓存，恢复即生效）
            log.warn("读取用户市场观察推送开关失败 user={}（fail-closed 暂停推送）：{}", userId, e.getMessage());
            return SettingsRow.FAIL_CLOSED;
        }
    }

    private int countEnabledChannels(@Nullable Long userId) {
        if (pushChannelService == null || userId == null || userId <= 0) return 0;
        try {
            List<PushChannel> list = pushChannelService.listEnabledByUser(userId);
            return list == null ? 0 : list.size();
        } catch (RuntimeException e) {
            return 0;
        }
    }

    private static PushSettingsView toView(SettingsRow row, boolean readOnly, int enabledChannelCount) {
        return new PushSettingsView(
                row.preMarketPushEnabled(),
                row.auctionAlertPushEnabled(),
                row.intradayMiddayPushEnabled(),
                row.intradayLatePushEnabled(),
                row.sentinelPushEnabled(),
                readOnly,
                enabledChannelCount,
                row.updatedAt() == null ? null : row.updatedAt().format(DT_FMT)
        );
    }
}

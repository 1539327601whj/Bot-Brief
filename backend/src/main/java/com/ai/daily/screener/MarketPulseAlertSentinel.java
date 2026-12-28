package com.ai.daily.screener;

import com.ai.daily.dto.SubscriptionDTO;
import com.ai.daily.entity.PushChannel;
import com.ai.daily.entity.Report;
import com.ai.daily.entity.Subscription;
import com.ai.daily.screener.MarketPulseDTO.EtfPulseCard;
import com.ai.daily.screener.MarketPulseDTO.PremiumRiskView;
import com.ai.daily.screener.MarketPulseDTO.PulseNewsItem;
import com.ai.daily.screener.MarketPulseDTO.PulseSnapshot;
import com.ai.daily.screener.MarketPulseDTO.SentinelStatusView;
import com.ai.daily.screener.MarketPulseDTO.ValuationQuadrantView;
import com.ai.daily.service.DigestTopics;
import com.ai.daily.service.PushChannelService;
import com.ai.daily.service.PushLogService;
import com.ai.daily.service.SubscriptionPreferences;
import com.ai.daily.service.SubscriptionService;
import com.ai.daily.service.push.PushDispatcher;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 功能 5：盘中「重磅突发快讯 + 核心 ETF 异动」即时推送哨兵（ADR-018）。
 *
 * <p>设计纪律：<b>高门槛、零骚扰、严格幂等</b>。
 * <ul>
 *   <li>仅在工作日盘中窗口（09:25–15:05）巡检触发外推；</li>
 *   <li>仅当出现 L1 最高级宏观政策突发，或核心 ETF 日内涨跌幅突破阈值（默认 ±2.5%）且同步伴随重点快讯时才触发；</li>
 *   <li>每日全站触发上限默认 3 次，且按 {@code 日期 + 事件键 + 用户 + 渠道} 走 {@link PushLogService#claimScheduled} CAS 原子防重。</li>
 * </ul>
 */
@Slf4j
@Service
public class MarketPulseAlertSentinel {

    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final DateTimeFormatter CLOCK_FMT = DateTimeFormatter.ofPattern("HH:mm");

    /** 触发盘中即时哨兵的最高级宏观重磅关键词（须同时满足 TIER_L1）。 */
    static final List<String> BREAKING_MACRO_WORDS = List.of(
            "降准", "降息", "政治局会议", "汇金增持", "中央汇金", "印花税",
            "互换便利", "特别国债", "平准", "美联储利率决议", "加征关税", "出口管制"
    );

    private final SubscriptionService subscriptionService;
    private final SubscriptionPreferences subscriptionPreferences;
    private final PushChannelService pushChannelService;
    private final PushLogService pushLogService;
    private final PushDispatcher pushDispatcher;
    @Nullable
    private final MarketWatchPushSettingsService pushSettingsService;

    private final boolean enabled;
    private final int dailyLimit;
    private final double etfMoveThresholdPct;

    private volatile LocalDate trackedDay;
    private final Set<String> triggeredKeysToday = ConcurrentHashMap.newKeySet();
    private volatile String lastAlertTime;
    private volatile String lastAlertTitle;

    @Autowired
    public MarketPulseAlertSentinel(
            SubscriptionService subscriptionService,
            SubscriptionPreferences subscriptionPreferences,
            PushChannelService pushChannelService,
            PushLogService pushLogService,
            PushDispatcher pushDispatcher,
            @Nullable MarketWatchPushSettingsService pushSettingsService,
            @Value("${market.pulse.sentinel-enabled:true}") boolean enabled,
            @Value("${market.pulse.sentinel-daily-limit:3}") int dailyLimit,
            @Value("${market.pulse.sentinel-move-pct:2.5}") double etfMoveThresholdPct) {
        this.subscriptionService = subscriptionService;
        this.subscriptionPreferences = subscriptionPreferences;
        this.pushChannelService = pushChannelService;
        this.pushLogService = pushLogService;
        this.pushDispatcher = pushDispatcher;
        this.pushSettingsService = pushSettingsService;
        this.enabled = enabled;
        this.dailyLimit = Math.max(1, Math.min(dailyLimit, 10));
        this.etfMoveThresholdPct = Math.max(1.2, etfMoveThresholdPct);
    }

    MarketPulseAlertSentinel(
            SubscriptionService subscriptionService,
            SubscriptionPreferences subscriptionPreferences,
            PushChannelService pushChannelService,
            PushLogService pushLogService,
            PushDispatcher pushDispatcher,
            boolean enabled,
            int dailyLimit,
            double etfMoveThresholdPct) {
        this(subscriptionService, subscriptionPreferences, pushChannelService,
                pushLogService, pushDispatcher, null, enabled, dailyLimit, etfMoveThresholdPct);
    }

    public record AlertCandidate(
            String alertKey,
            String title,
            String markdownBody,
            String summary
    ) {
    }

    public SentinelStatusView currentStatus(LocalDate today) {
        resetDayIfNeeded(today);
        return new SentinelStatusView(
                enabled,
                triggeredKeysToday.size(),
                dailyLimit,
                lastAlertTime,
                lastAlertTitle
        );
    }

    /**
     * 检查当前快照是否满足盘中突发条件；满足且未超每日上限时，向订阅了「ETF消息面」的启用渠道即时推送。
     */
    public SentinelStatusView inspectAndDispatch(PulseSnapshot snapshot, LocalDateTime now) {
        if (snapshot == null || now == null) {
            return currentStatus(LocalDate.now());
        }
        LocalDate today = now.toLocalDate();
        resetDayIfNeeded(today);

        if (!enabled || !isIntradayWatchWindow(now) || triggeredKeysToday.size() >= dailyLimit) {
            return currentStatus(today);
        }

        List<AlertCandidate> candidates = detectCandidates(snapshot, now, etfMoveThresholdPct);
        for (AlertCandidate candidate : candidates) {
            if (triggeredKeysToday.size() >= dailyLimit) break;
            if (triggeredKeysToday.contains(candidate.alertKey())) {
                continue;
            }
            int sent = dispatchToSubscribers(today, now, candidate);
            if (sent > 0) {
                triggeredKeysToday.add(candidate.alertKey());
                lastAlertTime = now.format(CLOCK_FMT);
                lastAlertTitle = candidate.title();
            }
        }
        return currentStatus(today);
    }

    static boolean isIntradayWatchWindow(LocalDateTime now) {
        if (!ChinaTradingCalendar.isTradingDay(now.toLocalDate())) return false;
        LocalTime t = now.toLocalTime();
        return !t.isBefore(LocalTime.of(9, 25)) && !t.isAfter(LocalTime.of(15, 5));
    }

    /**
     * 纯函数：从快照中识别达到高门槛的盘中突发事件。
     */
    static List<AlertCandidate> detectCandidates(
            PulseSnapshot snapshot, LocalDateTime now, double moveThresholdPct) {
        List<AlertCandidate> out = new ArrayList<>();
        if (snapshot == null) return out;

        // 1. 国家级 L1 重磅宏观突发（近 45 分钟内新发布，排除常规收评/午评）
        for (PulseNewsItem item : snapshot.liveFeed()) {
            if (!MarketPulseDTO.TIER_L1.equals(item.tier())) continue;
            if (item.title().contains("收评") || item.title().contains("午评")) continue;
            if (!isWithinMinutes(now, item.publishedAt(), 45)) continue;
            if (containsAny(item.title() + " " + item.content(), BREAKING_MACRO_WORDS)) {
                String title = "⚡【盘中重磅消息面】" + MarketPulseRuleEngine.truncateText(item.title(), 42);
                StringBuilder md = new StringBuilder();
                md.append("### ").append(item.title()).append("\n\n");
                md.append("- **等级与倾向**：").append(item.tierLabel()).append(" · ").append(item.polarityLabel()).append("\n");
                md.append("- **发布时间**：").append(item.source()).append(" ").append(item.publishedAt()).append("\n");
                md.append("- **核心内容**：").append(MarketPulseRuleEngine.truncateText(item.content(), 220)).append("\n");
                if (item.url() != null && !item.url().isBlank()) {
                    md.append("- [查看媒体原文](").append(item.url()).append(")\n");
                }
                md.append("\n> ").append(MarketPulseDTO.DISCLAIMER);
                out.add(new AlertCandidate(
                        "MACRO:" + item.id(),
                        title,
                        md.toString(),
                        item.title()
                ));
                break; // 单轮最多推 1 条宏观突发
            }
        }

        // 2. 核心 ETF 盘中剧烈异动（|涨跌幅| >= 阈值）+ 近 120 分钟内重要消息共振
        for (EtfPulseCard card : snapshot.etfs()) {
            if (card.pctChange() == null) continue;
            double absPct = Math.abs(card.pctChange().doubleValue());
            if (absPct < moveThresholdPct) continue;
            if (MarketPulseDTO.SIGNAL_WAIT.equals(card.signal())) continue;

            PulseNewsItem freshImpNews = null;
            for (PulseNewsItem n : card.news()) {
                if (n.important() && isWithinMinutes(now, n.publishedAt(), 120)) {
                    freshImpNews = n;
                    break;
                }
            }
            if (freshImpNews == null) continue;

            String pctStr = (card.pctChange().signum() > 0 ? "+" : "") + card.pctChange().toPlainString() + "%";
            String title = String.format("⚡【ETF 盘中异动·%s】%s(%s) %s",
                    card.signalLabel(), card.name(), card.code(), pctStr);

            StringBuilder md = new StringBuilder();
            md.append("### ").append(card.name()).append("（").append(card.code()).append("）盘中 ")
                    .append(pctStr).append(" · 消息面【").append(card.signalLabel()).append("】\n\n");
            md.append("- **核心研判**：").append(card.rationale()).append("\n");
            ValuationQuadrantView q = card.quadrant();
            if (q != null && !"UNAVAILABLE".equals(q.quadrantCode())) {
                md.append("- **估值四象限**：").append(q.quadrantLabel()).append("（").append(q.actionHint()).append("）\n");
            }
            PremiumRiskView pr = card.premiumRisk();
            if (pr != null && ("WARN".equals(pr.level()) || "DANGER".equals(pr.level()))) {
                md.append("- **溢价风控**：").append(pr.label()).append(" —— ").append(pr.advice()).append("\n");
            }
            md.append("- **触发快讯**：[").append(freshImpNews.tierLabel()).append("] ").append(freshImpNews.title());
            if (freshImpNews.url() != null && !freshImpNews.url().isBlank()) {
                md.append(" [查看原文](").append(freshImpNews.url()).append(")");
            }
            md.append("\n\n> ").append(MarketPulseDTO.DISCLAIMER);

            out.add(new AlertCandidate(
                    "ETF:" + card.code() + ":" + card.signal(),
                    title,
                    md.toString(),
                    card.headline()
            ));
        }
        return out;
    }

    private int dispatchToSubscribers(LocalDate today, LocalDateTime now, AlertCandidate candidate) {
        if (subscriptionService == null || subscriptionPreferences == null
                || pushChannelService == null || pushLogService == null || pushDispatcher == null) {
            return 0;
        }
        int sentCount = 0;
        try {
            List<Subscription> enabledSubs = subscriptionService.listEnabled();
            if (enabledSubs == null || enabledSubs.isEmpty()) return 0;

            Report virtualReport = new Report();
            virtualReport.setId(0L);
            virtualReport.setEdition("market_watch_pulse");
            virtualReport.setReportDate(today);
            virtualReport.setDisplayTime(now.toLocalTime().withSecond(0).withNano(0));
            virtualReport.setTitle(candidate.title());
            virtualReport.setSummary(candidate.summary());
            virtualReport.setContent(candidate.markdownBody());
            virtualReport.setCreatedAt(now);

            for (Subscription sub : enabledSubs) {
                if (sub.getUserId() == null) continue;
                if (pushSettingsService != null && !pushSettingsService.isSentinelPushEnabled(sub.getUserId())) {
                    log.info("用户 {} 已手动关闭盘中突发哨兵推送，跳过外发 key={}", sub.getUserId(), candidate.alertKey());
                    continue;
                }
                List<SubscriptionDTO.TopicScheduleItemDTO> pulseItems = subscriptionPreferences
                        .enabledTopicItems(sub).stream()
                        .filter(item -> DigestTopics.isMarketPulse(item.getTopic()))
                        .toList();
                if (pulseItems.isEmpty()) continue;

                Set<Long> boundChannelIds = new LinkedHashSet<>();
                for (SubscriptionDTO.TopicScheduleItemDTO item : pulseItems) {
                    if (item.getChannelIds() != null) {
                        boundChannelIds.addAll(item.getChannelIds());
                    }
                }

                List<PushChannel> userChannels = pushChannelService.listEnabledByUser(sub.getUserId());
                for (PushChannel ch : userChannels) {
                    if (!boundChannelIds.isEmpty() && !boundChannelIds.contains(ch.getId())) {
                        continue;
                    }
                    String dispatchKey = "pulse-sentinel:" + today + ":" + candidate.alertKey()
                            + ":" + sub.getUserId() + ":" + ch.getId();
                    Long logId = pushLogService.claimScheduled(
                            sub.getUserId(), null, ch.getId(), ch.getChannelType(), dispatchKey);
                    if (logId == null) continue;
                    try {
                        pushDispatcher.sendOne(ch, virtualReport);
                        pushLogService.markSuccess(logId);
                        sentCount++;
                        log.info("盘中哨兵突发推送成功 user={} channel={} key={}",
                                sub.getUserId(), ch.getId(), candidate.alertKey());
                    } catch (Exception ex) {
                        pushLogService.markFailed(logId, MarketDataClient.shortReason(ex));
                        log.warn("盘中哨兵突发推送失败 user={} channel={}：{}",
                                sub.getUserId(), ch.getId(), ex.getMessage());
                    }
                }
            }
        } catch (Exception e) {
            log.warn("盘中突发哨兵分发异常：{}", e.getMessage());
        }
        return sentCount;
    }

    private void resetDayIfNeeded(LocalDate today) {
        if (today == null) return;
        if (!today.equals(trackedDay)) {
            synchronized (this) {
                if (!today.equals(trackedDay)) {
                    trackedDay = today;
                    triggeredKeysToday.clear();
                    lastAlertTime = null;
                    lastAlertTitle = null;
                }
            }
        }
    }

    private static boolean containsAny(String text, List<String> words) {
        if (text == null || text.isBlank()) return false;
        for (String w : words) {
            if (text.contains(w)) return true;
        }
        return false;
    }

    private static boolean isWithinMinutes(LocalDateTime now, String pubText, long maxMinutes) {
        if (pubText == null || pubText.isBlank()) return false;
        try {
            LocalDateTime pub = LocalDateTime.parse(pubText, DT_FMT);
            long mins = Duration.between(pub, now).toMinutes();
            return mins >= -2 && mins <= maxMinutes;
        } catch (RuntimeException e) {
            return false;
        }
    }
}

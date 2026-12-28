package com.ai.daily.newsradar;

import com.ai.daily.entity.PushChannel;
import com.ai.daily.entity.Report;
import com.ai.daily.newsradar.NewsRadarDTO.ImpactTarget;
import com.ai.daily.newsradar.NewsRadarDTO.NewsItemView;
import com.ai.daily.newsradar.NewsRadarRepository.StoredNewsRow;
import com.ai.daily.portfolio.PortfolioDTO;
import com.ai.daily.portfolio.PortfolioRepository;
import com.ai.daily.portfolio.PortfolioRepository.AccountRow;
import com.ai.daily.portfolio.PortfolioRepository.HoldingRow;
import com.ai.daily.portfolio.PortfolioRules;
import com.ai.daily.screener.MarketDataClient;
import com.ai.daily.service.PushChannelService;
import com.ai.daily.service.PushLogService;
import com.ai.daily.service.push.PushDispatcher;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 持仓 L1 重磅突发新闻即时直推哨兵（ADR-027）。
 *
 * <p>高门槛零骚扰原则：
 * <ol>
 *   <li>仅针对开启持仓推送（{@code push_enabled=1}）的用户；</li>
 *   <li>仅触发 <b>L1 重磅 + 非中性 + （多源印证 ≥ 2 或 综合分 ≥ 82）+ 2 小时内发布</b> 且明确命中该用户实盘持仓的新闻；</li>
 *   <li>单用户每日上限 3 条 + 按 (userId, fingerprint) 内存防重，避免重复打扰。</li>
 * </ol>
 */
@Slf4j
@Service
public class NewsRadarBreakingAlertService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final int MAX_DAILY_ALERTS_PER_USER = 3;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final PortfolioRepository portfolioRepository;
    private final PushChannelService pushChannelService;
    private final PushDispatcher pushDispatcher;
    @Nullable
    private final PushLogService pushLogService;

    @Value("${news.radar.breaking-push-enabled:true}")
    private boolean enabled = true;

    private volatile LocalDate activeDate = LocalDate.now(SHANGHAI);
    private final Set<String> sentKeys = ConcurrentHashMap.newKeySet();
    private final Map<Long, AtomicInteger> dailyCountByUser = new ConcurrentHashMap<>();

    @Autowired
    public NewsRadarBreakingAlertService(
            PortfolioRepository portfolioRepository,
            PushChannelService pushChannelService,
            PushDispatcher pushDispatcher,
            @Nullable PushLogService pushLogService) {
        this.portfolioRepository = portfolioRepository;
        this.pushChannelService = pushChannelService;
        this.pushDispatcher = pushDispatcher;
        this.pushLogService = pushLogService;
    }

    NewsRadarBreakingAlertService(
            PortfolioRepository portfolioRepository,
            PushChannelService pushChannelService,
            PushDispatcher pushDispatcher) {
        this(portfolioRepository, pushChannelService, pushDispatcher, null);
    }

    public int inspectAndDispatch(List<StoredNewsRow> recentRows, LocalDateTime now) {
        if (!enabled || recentRows == null || recentRows.isEmpty()) return 0;
        resetIfNewDay(now.toLocalDate());

        // 1. 先筛选符合高门槛标准的突发新闻
        List<StoredNewsRow> breaking = recentRows.stream()
                .filter(r -> r.news() != null)
                .filter(r -> NewsRadarDTO.TIER_L1.equals(r.news().tier()))
                .filter(r -> !NewsRadarDTO.POLARITY_NEUTRAL.equals(r.news().polarity()))
                .filter(r -> r.news().corroboratedSources().size() >= 2 || r.news().importanceScore() >= 82)
                .filter(r -> r.news().publishedAt() != null && !r.news().publishedAt().isBefore(now.minusHours(2)))
                .toList();
        if (breaking.isEmpty()) return 0;

        List<AccountRow> accounts = portfolioRepository.findPushEnabledAccounts();
        if (accounts.isEmpty()) return 0;

        int dispatchedTotal = 0;
        for (AccountRow acc : accounts) {
            Long userId = acc.userId();
            // 夜间免打扰：处于用户设定的静默时段时跳过突发直推，避免半夜吵醒（隔夜重磅会在次日 08:40 盘前早报自动汇总）
            if (PortfolioRules.isWithinQuietHours(now, acc.quietHoursEnabled(), acc.quietStartHour(), acc.quietEndHour())) {
                log.debug("持仓 L1 突发直推命中夜间免打扰 userId={} window={}:00-{}:00",
                        userId, acc.quietStartHour(), acc.quietEndHour());
                continue;
            }
            AtomicInteger userCounter = dailyCountByUser.computeIfAbsent(userId, k -> new AtomicInteger(0));
            if (userCounter.get() >= MAX_DAILY_ALERTS_PER_USER) continue;

            List<HoldingRow> holdings = portfolioRepository.listHoldings(userId);
            if (holdings.isEmpty()) continue;
            Map<String, String> holdingMap = new LinkedHashMap<>();
            for (HoldingRow h : holdings) {
                if (h.shares() > 0 && h.rawCode() != null && !h.rawCode().isBlank()) {
                    holdingMap.put(h.rawCode().trim(), h.name());
                }
            }
            if (holdingMap.isEmpty()) continue;

            List<PushChannel> channels = resolveChannels(userId, acc.pushChannelIdsJson());
            if (channels.isEmpty()) continue;

            for (StoredNewsRow row : breaking) {
                if (userCounter.get() >= MAX_DAILY_ALERTS_PER_USER) break;
                String dedupKey = userId + "|" + row.news().fingerprint();
                if (sentKeys.contains(dedupKey)) continue;

                NewsItemView view = NewsRadarRuleEngine.toView(row.id(), row.news(), now, holdingMap);
                if (!view.hitsUserHolding()) continue;

                if (sentKeys.add(dedupKey)) {
                    String title = buildAlertTitle(view);
                    String md = buildAlertMarkdown(view);
                    Report virtualReport = new Report();
                    virtualReport.setId(0L);
                    virtualReport.setEdition("portfolio_breaking_news");
                    virtualReport.setReportDate(now.toLocalDate());
                    virtualReport.setDisplayTime(now.toLocalTime().withSecond(0).withNano(0));
                    virtualReport.setTitle(title);
                    virtualReport.setSummary(view.title());
                    virtualReport.setContent(md);
                    virtualReport.setCreatedAt(now);

                    int ok = 0;
                    String fpShort = row.news().fingerprint() != null && row.news().fingerprint().length() > 16
                            ? row.news().fingerprint().substring(0, 16)
                            : String.valueOf(row.news().fingerprint());
                    for (PushChannel ch : channels) {
                        Long logId = null;
                        if (pushLogService != null) {
                            String dispatchKey = "news-breaking:" + now.toLocalDate() + ":" + fpShort
                                    + ":" + userId + ":" + ch.getId();
                            logId = pushLogService.claimScheduled(
                                    userId, null, ch.getId(), ch.getChannelType(), dispatchKey);
                            if (logId == null) {
                                // 容器重启后已在 DB 推送过，跳过避免重复打扰
                                continue;
                            }
                        }
                        try {
                            pushDispatcher.sendOne(ch, virtualReport);
                            if (pushLogService != null && logId != null) {
                                pushLogService.markSuccess(logId);
                            }
                            ok++;
                        } catch (Exception e) {
                            if (pushLogService != null && logId != null) {
                                pushLogService.markFailed(logId, MarketDataClient.shortReason(e));
                            }
                            log.debug("持仓重磅突发推送单渠道跳过 userId={} ch={}: {}", userId, ch.getId(), e.getMessage());
                        }
                    }
                    if (ok > 0) {
                        userCounter.incrementAndGet();
                        dispatchedTotal++;
                        log.info("持仓 L1 突发直推成功 userId={} title={}", userId, view.title());
                    }
                }
            }
        }
        return dispatchedTotal;
    }

    private List<PushChannel> resolveChannels(Long userId, String channelIdsJson) {
        List<PushChannel> allEnabled = pushChannelService.listEnabledByUser(userId);
        if (allEnabled == null || allEnabled.isEmpty()) return List.of();
        if (channelIdsJson == null || channelIdsJson.isBlank()) return allEnabled;
        try {
            List<Long> ids = MAPPER.readValue(channelIdsJson, new TypeReference<>() {});
            if (ids == null || ids.isEmpty()) return allEnabled;
            return allEnabled.stream().filter(c -> ids.contains(c.getId())).toList();
        } catch (Exception e) {
            return allEnabled;
        }
    }

    private void resetIfNewDay(LocalDate today) {
        if (!today.equals(activeDate)) {
            activeDate = today;
            sentKeys.clear();
            dailyCountByUser.clear();
        }
    }

    private static String buildAlertTitle(NewsItemView v) {
        String hits = String.join("、", v.matchedHoldingNames().stream().limit(3).toList());
        String corr = v.corroboratedSources().size() >= 2 ? "·多源印证" : "";
        return "🚨【持仓重磅突发】" + v.polarityLabel() + " · 命中 " + hits + corr;
    }

    private static String buildAlertMarkdown(NewsItemView v) {
        StringBuilder md = new StringBuilder();
        md.append("### ").append(v.title()).append("\n\n");
        md.append("- **方向与级别**：").append(v.polarityLabel()).append(" · ").append(v.tierLabel())
                .append("（").append(v.validityBadge()).append("）\n");
        md.append("- **命中您的持仓**：").append(String.join("、", v.matchedHoldingNames())).append("\n");
        md.append("- **来源与时间**：").append(String.join(" / ", v.corroboratedSources()))
                .append(" · ").append(v.publishedAt()).append("\n");
        if (v.aiNote() != null && !v.aiNote().isBlank()) {
            md.append("- **AI 精标传导**：").append(v.aiNote()).append("\n");
        }
        if (!v.impacts().isEmpty()) {
            md.append("\n**受影响标的解析**：\n");
            for (ImpactTarget it : v.impacts()) {
                md.append("- 【").append(it.directionLabel()).append("】").append(it.name())
                        .append("（").append(it.code()).append("）：").append(it.reason()).append("\n");
            }
        }
        md.append("\n> ").append(PortfolioDTO.DISCLAIMER);
        return md.toString();
    }
}

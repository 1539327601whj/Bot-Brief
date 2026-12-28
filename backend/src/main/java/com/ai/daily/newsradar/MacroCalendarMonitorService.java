package com.ai.daily.newsradar;

import com.ai.daily.entity.PushChannel;
import com.ai.daily.entity.Report;
import com.ai.daily.newsradar.MacroCalendarRepository.StoredCalendarRow;
import com.ai.daily.newsradar.MacroCalendarRuleEngine.EvaluatedOutcome;
import com.ai.daily.newsradar.MacroCalendarRuleEngine.EvidenceNews;
import com.ai.daily.newsradar.MacroCalendarService.CachedCalendar;
import com.ai.daily.newsradar.NewsRadarDTO.CalendarMonitorResultResponse;
import com.ai.daily.newsradar.NewsRadarDTO.ImpactTarget;
import com.ai.daily.newsradar.NewsRadarDTO.OccurredCalendarEvent;
import com.ai.daily.newsradar.NewsRadarDTO.OccurredCalendarResponse;
import com.ai.daily.newsradar.NewsRadarDTO.TargetHeatItem;
import com.ai.daily.newsradar.NewsRadarRepository.StoredNewsRow;
import com.ai.daily.newsradar.NewsRadarRuleEngine.TargetSpec;
import com.ai.daily.portfolio.PortfolioDTO;
import com.ai.daily.portfolio.PortfolioRepository;
import com.ai.daily.portfolio.PortfolioRules;
import com.ai.daily.service.AiClientService;
import com.ai.daily.service.AiClientService.AiMessage;
import com.ai.daily.service.PushChannelService;
import com.ai.daily.service.PushLogService;
import com.ai.daily.service.push.PushDispatcher;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.lang.Nullable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 「事前预警」重磅财经日历事后自动监督与结果研判服务（ADR-032）。
 *
 * <p>核心闭环：
 * <ol>
 *   <li>定时（每 15 分钟）+ 手动触发同步未来/历史重磅日程至 {@code macro_calendar_event}；</li>
 *   <li>一旦日程越过预定时间或官方实际值落地，自动从「事前预警」流转进入「已发生重大事件」监督队列；</li>
 *   <li>三层零幻觉事实核验：官方公布值（actual/forecast/previous）→ 本地三源 7×24 快讯库匹配 → 华尔街见闻报道检索；</li>
 *   <li>纯函数规则引擎先输出客观结果 + 股市整体利好/利空 + 逐只利好/利空 ETF，再由 DeepSeek 按日配额精标润色。</li>
 * </ol>
 */
@Slf4j
@Service
public class MacroCalendarMonitorService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter DT_SEC_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int RETENTION_DAYS = 45;
    private static final int MAX_ARTICLE_SEARCH_PER_CYCLE = 6;
    private static final int MIN_MANUAL_MONITOR_GAP_SECONDS = 20;

    private final MacroCalendarService calendarService;
    private final MacroCalendarRepository calendarRepository;
    private final NewsRadarRepository newsRadarRepository;
    @Nullable
    private final AiClientService aiClientService;
    @Nullable
    private final PortfolioRepository portfolioRepository;
    @Nullable
    private final PushChannelService pushChannelService;
    @Nullable
    private final PushDispatcher pushDispatcher;
    @Nullable
    private final PushLogService pushLogService;
    private final Clock clock;
    private final boolean schedulerEnabled;
    private final int aiDailyLimit;
    private final int aiTimeoutMs;

    private final Object monitorLock = new Object();
    private volatile LocalDateTime lastMonitorTime;
    private volatile LocalDate quotaDay = LocalDate.now(SHANGHAI);
    private final AtomicInteger aiUsedToday = new AtomicInteger(0);

    @Autowired
    public MacroCalendarMonitorService(
            MacroCalendarService calendarService,
            MacroCalendarRepository calendarRepository,
            NewsRadarRepository newsRadarRepository,
            @Nullable AiClientService aiClientService,
            @Nullable PortfolioRepository portfolioRepository,
            @Nullable PushChannelService pushChannelService,
            @Nullable PushDispatcher pushDispatcher,
            @Nullable PushLogService pushLogService,
            @Value("${news.radar.scheduler-enabled:true}") boolean schedulerEnabled,
            @Value("${news.radar.calendar-ai-daily-limit:30}") int aiDailyLimit,
            @Value("${news.radar.ai-timeout-ms:25000}") int aiTimeoutMs) {
        this(calendarService, calendarRepository, newsRadarRepository, aiClientService,
                portfolioRepository, pushChannelService, pushDispatcher, pushLogService,
                Clock.system(SHANGHAI), schedulerEnabled, aiDailyLimit, aiTimeoutMs);
    }

    MacroCalendarMonitorService(
            MacroCalendarService calendarService,
            MacroCalendarRepository calendarRepository,
            NewsRadarRepository newsRadarRepository,
            @Nullable AiClientService aiClientService,
            Clock clock,
            boolean schedulerEnabled,
            int aiDailyLimit,
            int aiTimeoutMs) {
        this(calendarService, calendarRepository, newsRadarRepository, aiClientService,
                null, null, null, null,
                clock, schedulerEnabled, aiDailyLimit, aiTimeoutMs);
    }

    MacroCalendarMonitorService(
            MacroCalendarService calendarService,
            MacroCalendarRepository calendarRepository,
            NewsRadarRepository newsRadarRepository,
            @Nullable AiClientService aiClientService,
            @Nullable PortfolioRepository portfolioRepository,
            @Nullable PushChannelService pushChannelService,
            @Nullable PushDispatcher pushDispatcher,
            @Nullable PushLogService pushLogService,
            Clock clock,
            boolean schedulerEnabled,
            int aiDailyLimit,
            int aiTimeoutMs) {
        this.calendarService = calendarService;
        this.calendarRepository = calendarRepository;
        this.newsRadarRepository = newsRadarRepository;
        this.aiClientService = aiClientService;
        this.portfolioRepository = portfolioRepository;
        this.pushChannelService = pushChannelService;
        this.pushDispatcher = pushDispatcher;
        this.pushLogService = pushLogService;
        this.clock = clock;
        this.schedulerEnabled = schedulerEnabled;
        this.aiDailyLimit = Math.max(5, aiDailyLimit);
        this.aiTimeoutMs = Math.max(5000, aiTimeoutMs);
    }

    /** 每 15 分钟自动巡检事前预警日程：已到期自动转入事后监督、抓取落地结果并完成利好/利空研判。 */
    @Scheduled(cron = "${news.radar.calendar-monitor-cron:45 */15 * * * *}", zone = "Asia/Shanghai")
    public void scheduledSupervise() {
        if (!schedulerEnabled) return;
        try {
            CalendarMonitorResultResponse res = runSupervisionCycle(14, true, false, false);
            if (res.newlySettledCount() > 0 || res.aiRefinedCount() > 0) {
                log.info("财经日历自动监督巡检完成：扫描 {} 项，新出结果 {} 项，AI 精标 {} 项，待追踪 {} 项",
                        res.scannedOccurredCount(), res.newlySettledCount(), res.aiRefinedCount(), res.pendingCount());
            }
        } catch (Exception e) {
            log.debug("财经日历定时监督跳过：{}", e.getMessage());
        }
    }

    /** 每日凌晨 03:25 清理超过 45 天的历史财经日历归档记录。 */
    @Scheduled(cron = "${news.radar.calendar-cleanup-cron:0 25 3 * * *}", zone = "Asia/Shanghai")
    public void scheduledCleanup() {
        if (!schedulerEnabled) return;
        try {
            int removed = calendarRepository.deleteOlderThan(LocalDate.now(clock).minusDays(RETENTION_DAYS));
            if (removed > 0) {
                log.info("清理 {} 天前历史财经日历归档 {} 条", RETENTION_DAYS, removed);
            }
        } catch (Exception e) {
            log.debug("历史财经日历清理跳过：{}", e.getMessage());
        }
    }

    /** 查询近 N 天已经发生的重大事件及事后监督结果（兼容旧 5 参数签名）。 */
    public OccurredCalendarResponse queryOccurredEvents(
            int days,
            String polarityFilter,
            boolean onlyHoldings,
            boolean demoReadOnly,
            Map<String, String> userHoldings) {
        return queryOccurredEvents(days, null, List.of(), polarityFilter, onlyHoldings, null, demoReadOnly, userHoldings);
    }

    /**
     * 查询已经发生的重大事件及事后监督结果，支持按「指定某天 / 时间范围 + 单选或多选 ETF + 仅看持仓 + 方向 + 关键词」精准筛选。
     */
    public OccurredCalendarResponse queryOccurredEvents(
            int days,
            String dateStr,
            List<String> targetCodes,
            String polarityFilter,
            boolean onlyHoldings,
            String keyword,
            boolean demoReadOnly,
            Map<String, String> userHoldings) {
        int safeDays = Math.max(3, Math.min(30, days));
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDate exactDate = parseDateQuietly(dateStr);
        LocalDateTime since = now.minusDays(safeDays);

        List<StoredCalendarRow> rows = exactDate != null
                ? calendarRepository.findOccurredByDate(exactDate, now, 120)
                : calendarRepository.findOccurredSince(since, now, 200);

        // 首次打开或距离上次监督超过 20 分钟且存在待核查项时，仅正式登录态自动补跑一轮监督；Demo 严格只读库
        boolean needBootstrap = exactDate == null && rows.isEmpty();
        boolean staleCheck = lastMonitorTime == null || lastMonitorTime.plusMinutes(20).isBefore(now);
        if (!demoReadOnly && (needBootstrap || staleCheck)) {
            try {
                boolean hasPending = needBootstrap
                        || rows.stream().anyMatch(r -> !MacroCalendarRepository.STATUS_SETTLED.equals(r.monitorStatus()));
                if (hasPending) {
                    runSupervisionCycle(safeDays, true, false, false);
                    rows = exactDate != null
                            ? calendarRepository.findOccurredByDate(exactDate, now, 120)
                            : calendarRepository.findOccurredSince(since, now, 200);
                }
            } catch (Exception e) {
                log.debug("打开已发生事件列表时自动监督跳过：{}", e.getMessage());
            }
        }

        List<OccurredCalendarEvent> allViews = rows.stream()
                .map(r -> MacroCalendarRuleEngine.toOccurredView(r, now, userHoldings))
                .toList();

        // 1. 先应用关键词筛选
        List<OccurredCalendarEvent> kwScoped = allViews.stream()
                .filter(ev -> MacroCalendarRuleEngine.matchesKeyword(ev, keyword))
                .toList();

        // 2. 基于当前时间/关键词（与仅持仓开关）统计本范围涉及的所有 ETF 选项，切换 ETF 时列表保持完整便于多选
        List<OccurredCalendarEvent> etfFacetPool = onlyHoldings
                ? kwScoped.stream().filter(OccurredCalendarEvent::hitsUserHolding).toList()
                : kwScoped;
        List<TargetHeatItem> etfOptions = MacroCalendarRuleEngine.computeEtfOptions(etfFacetPool, userHoldings);

        // 3. 应用 ETF 标的精准筛选（支持姐妹 ETF 别名映射）
        Set<String> selectedCanonical = MacroCalendarRuleEngine.resolveSelectedCanonicalCodes(targetCodes, userHoldings);
        List<OccurredCalendarEvent> targetScoped = kwScoped.stream()
                .filter(ev -> MacroCalendarRuleEngine.matchesTargets(ev, selectedCanonical))
                .toList();

        // 4. 在当前日期 + ETF + 关键词范围内统计命中持仓数与各方向条数（当选定 ETF 时按该 ETF 自身利好/利空统计）
        int holdingHitCount = (int) targetScoped.stream().filter(OccurredCalendarEvent::hitsUserHolding).count();
        List<OccurredCalendarEvent> holdingScoped = onlyHoldings
                ? targetScoped.stream().filter(OccurredCalendarEvent::hitsUserHolding).toList()
                : targetScoped;

        int settledCount = 0;
        int pendingCount = 0;
        int bullishCount = 0;
        int bearishCount = 0;
        int mixedCount = 0;
        int neutralCount = 0;

        for (OccurredCalendarEvent ev : holdingScoped) {
            String effPol = MacroCalendarRuleEngine.effectivePolarityForTargets(ev, selectedCanonical);
            if ("PENDING".equals(effPol)) {
                pendingCount++;
            } else {
                settledCount++;
                switch (effPol) {
                    case NewsRadarDTO.POLARITY_BULLISH -> bullishCount++;
                    case NewsRadarDTO.POLARITY_BEARISH -> bearishCount++;
                    case NewsRadarDTO.POLARITY_MIXED -> mixedCount++;
                    default -> neutralCount++;
                }
            }
        }

        // 5. 应用多空/状态筛选
        String normPol = polarityFilter == null ? "ALL" : polarityFilter.trim().toUpperCase(Locale.ROOT);
        List<OccurredCalendarEvent> filtered = new ArrayList<>();
        for (OccurredCalendarEvent ev : holdingScoped) {
            if (!"ALL".equals(normPol) && !normPol.isEmpty()) {
                String effPol = MacroCalendarRuleEngine.effectivePolarityForTargets(ev, selectedCanonical);
                if (!normPol.equals(effPol)) continue;
            }
            filtered.add(ev);
        }

        List<String> availableDates = List.of();
        try {
            availableDates = calendarRepository.listOccurredDates(now, 365);
        } catch (Exception e) {
            log.debug("读取已发生事件可选日期列表跳过：{}", e.getMessage());
        }

        String lastMonStr = lastMonitorTime != null
                ? lastMonitorTime.format(DT_FMT)
                : allViews.stream()
                        .map(OccurredCalendarEvent::monitoredAt)
                        .filter(s -> s != null && !s.isBlank())
                        .findFirst()
                        .orElse(null);

        return new OccurredCalendarResponse(
                now.format(DT_SEC_FMT),
                safeDays,
                lastMonStr,
                demoReadOnly,
                holdingScoped.size(),
                settledCount,
                pendingCount,
                bullishCount,
                bearishCount,
                mixedCount,
                neutralCount,
                holdingHitCount,
                filtered,
                availableDates,
                etfOptions,
                NewsRadarDTO.DISCLAIMER);
    }

    private static LocalDate parseDateQuietly(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return LocalDate.parse(raw.trim());
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** 手动触发一轮完整的「事前预警 → 已发生事件」监督核查与 DeepSeek 精标。 */
    public CalendarMonitorResultResponse triggerManualMonitor(int lookbackDays, boolean aiRefine) {
        return runSupervisionCycle(lookbackDays, aiRefine, true, true);
    }

    CalendarMonitorResultResponse runSupervisionCycle(
            int lookbackDays,
            boolean allowAiRefine,
            boolean forceCalendarRefresh,
            boolean enforceGap) {
        int safeDays = Math.max(3, Math.min(30, lookbackDays));
        LocalDateTime now = LocalDateTime.now(clock);

        synchronized (monitorLock) {
            if (enforceGap && lastMonitorTime != null
                    && lastMonitorTime.plusSeconds(MIN_MANUAL_MONITOR_GAP_SECONDS).isAfter(now)) {
                return new CalendarMonitorResultResponse(
                        lastMonitorTime.format(DT_SEC_FMT),
                        0, 0, 0, 0, 0,
                        "刚刚已完成一轮事件监督核查，当前展示最新研判结果");
            }

            // 1. 拉取并幂等同步 [now - safeDays, now + 10d] 全量重磅财经日程
            CachedCalendar snap = calendarService.getOrRefresh(now, safeDays, forceCalendarRefresh);
            calendarService.syncRawEventsToRepo(snap.events(), now);
            int upcomingSynced = (int) snap.events().stream()
                    .filter(e -> e.eventTime().isAfter(now) && (e.actual() == null || e.actual().isBlank()))
                    .count();

            // 2. 查出已到期或已公布但尚未完成最终研判的事件，结合本地三源快讯 + 华尔街见闻报道核验结果
            LocalDateTime since = now.minusDays(safeDays);
            List<StoredCalendarRow> pendingRows = calendarRepository.findPendingSupervision(since, now, 60);
            List<StoredNewsRow> localNewsPool = List.of();
            if (!pendingRows.isEmpty()) {
                try {
                    localNewsPool = newsRadarRepository.queryByDateWindow(null, now.toLocalDate().minusDays(safeDays), 1000);
                } catch (Exception e) {
                    log.debug("监督核查读取本地快讯库跳过：{}", e.getMessage());
                }
            }

            int newlySettled = 0;
            int pendingAfter = 0;
            int articleSearches = 0;
            List<String> settledEventKeys = new ArrayList<>();

            for (StoredCalendarRow row : pendingRows) {
                List<EvidenceNews> evidence = new ArrayList<>(MacroCalendarRuleEngine.matchLocalNews(row, localNewsPool));

                boolean hasActual = row.actual() != null && !row.actual().isBlank();
                boolean hasPostForesight = MacroCalendarRuleEngine.hasPostEventForesight(row.foresight(), row.eventTime(), now);
                if (!hasActual && evidence.isEmpty() && !hasPostForesight
                        && articleSearches < MAX_ARTICLE_SEARCH_PER_CYCLE) {
                    List<EvidenceNews> wscnArticles = calendarService.searchWscnArticleEvidence(row);
                    articleSearches++;
                    if (!wscnArticles.isEmpty()) {
                        evidence.addAll(wscnArticles);
                    }
                    if (articleSearches < MAX_ARTICLE_SEARCH_PER_CYCLE) {
                        sleepQuietly(180);
                    }
                }

                EvaluatedOutcome outcome = MacroCalendarRuleEngine.evaluateOccurredEvent(row, evidence, now);
                boolean becameSettled = MacroCalendarRepository.STATUS_SETTLED.equals(outcome.monitorStatus());
                calendarRepository.updateSupervisionResult(
                        row.id(),
                        outcome.monitorStatus(),
                        outcome.resultSummary(),
                        outcome.resultSource(),
                        outcome.resultUrl(),
                        outcome.relatedNews(),
                        outcome.stockPolarity(),
                        outcome.stockPolarityLabel(),
                        outcome.stockImpactReason(),
                        outcome.etfImpacts(),
                        false,
                        now,
                        becameSettled ? now : null);
                if (becameSettled) {
                    newlySettled++;
                    settledEventKeys.add(row.eventKey());
                } else {
                    pendingAfter++;
                }
            }

            // 3. 按每日配额调用 DeepSeek 对已出结果的重大事件做精准利好/利空与逐只 ETF 传导精标
            int aiRefined = 0;
            if (allowAiRefine && aiClientService != null && remainingAiQuota() > 0) {
                aiRefined = refineSettledBatchWithAi(since, now, forceCalendarRefresh ? 6 : 4);
            }

            // 4. 新落地的高星重磅事件若命中开启推送用户的实盘持仓，自动推送落地速报（遵守免打扰与 CAS 防重）
            if (!settledEventKeys.isEmpty()) {
                dispatchSettledHoldingAlerts(settledEventKeys, now);
            }

            lastMonitorTime = now;
            String msg = String.format(
                    "监督核查完成：追踪未来日程 %d 项，扫描已发生事件 %d 项，新确认结果 %d 项%s，待公布追踪中 %d 项",
                    upcomingSynced,
                    pendingRows.size(),
                    newlySettled,
                    aiRefined > 0 ? ("，DeepSeek 精标 " + aiRefined + " 项") : "",
                    pendingAfter);
            return new CalendarMonitorResultResponse(
                    now.format(DT_SEC_FMT),
                    upcomingSynced,
                    pendingRows.size(),
                    newlySettled,
                    aiRefined,
                    pendingAfter,
                    msg);
        }
    }

    int remainingAiQuota() {
        LocalDate today = LocalDate.now(clock);
        if (!today.equals(quotaDay)) {
            quotaDay = today;
            aiUsedToday.set(0);
        }
        int dbUsed = 0;
        try {
            dbUsed = calendarRepository.countAiAnalyzedOnDate(today);
        } catch (Exception ignored) {}
        return Math.max(0, aiDailyLimit - Math.max(aiUsedToday.get(), dbUsed));
    }

    /** 对新落地的高星重大事件（>=3星且有实质方向），若命中用户实盘持仓则自动直推速报（ADR-034）。 */
    int dispatchSettledHoldingAlerts(List<String> settledEventKeys, LocalDateTime now) {
        if (settledEventKeys == null || settledEventKeys.isEmpty()
                || portfolioRepository == null || pushChannelService == null || pushDispatcher == null) {
            return 0;
        }
        try {
            List<StoredCalendarRow> worthy = new ArrayList<>();
            for (String key : settledEventKeys) {
                calendarRepository.findByEventKey(key).ifPresent(row -> {
                    boolean hasDirectionalEtf = row.etfImpacts() != null && row.etfImpacts().stream()
                            .anyMatch(it -> NewsRadarDTO.POLARITY_BULLISH.equals(it.direction())
                                    || NewsRadarDTO.POLARITY_BEARISH.equals(it.direction()));
                    boolean directionalStock = !NewsRadarDTO.POLARITY_NEUTRAL.equals(row.stockPolarity());
                    if (MacroCalendarRepository.STATUS_SETTLED.equals(row.monitorStatus())
                            && row.importance() >= 3
                            && (directionalStock || hasDirectionalEtf)) {
                        worthy.add(row);
                    }
                });
            }
            if (worthy.isEmpty()) return 0;

            List<PortfolioRepository.AccountRow> accounts = portfolioRepository.findPushEnabledAccounts();
            if (accounts.isEmpty()) return 0;

            int sentTotal = 0;
            for (PortfolioRepository.AccountRow acc : accounts) {
                if (PortfolioRules.isWithinQuietHours(now, acc.quietHoursEnabled(), acc.quietStartHour(), acc.quietEndHour())) {
                    continue;
                }
                Long userId = acc.userId();
                List<PortfolioRepository.HoldingRow> holdings = portfolioRepository.listHoldings(userId);
                if (holdings.isEmpty()) continue;
                Map<String, String> holdingMap = new LinkedHashMap<>();
                for (PortfolioRepository.HoldingRow h : holdings) {
                    if (h.shares() > 0 && h.rawCode() != null && !h.rawCode().isBlank()) {
                        holdingMap.put(h.rawCode().trim(), h.name());
                    }
                }
                if (holdingMap.isEmpty()) continue;
                List<PushChannel> channels = resolvePushChannels(userId, acc.pushChannelIdsJson());
                if (channels.isEmpty()) continue;

                for (StoredCalendarRow row : worthy) {
                    OccurredCalendarEvent view = MacroCalendarRuleEngine.toOccurredView(row, now, holdingMap);
                    if (!view.hitsUserHolding()) continue;

                    String title = "📌【重大事件落地 · " + view.stockPolarityLabel() + "】" + view.title();
                    String md = buildSettledPushMarkdown(view);
                    Report virtualReport = new Report();
                    virtualReport.setId(0L);
                    virtualReport.setEdition("macro_calendar_settled");
                    virtualReport.setReportDate(now.toLocalDate());
                    virtualReport.setDisplayTime(now.toLocalTime().withSecond(0).withNano(0));
                    virtualReport.setTitle(title);
                    virtualReport.setSummary(view.resultSummary());
                    virtualReport.setContent(md);
                    virtualReport.setCreatedAt(now);

                    String keyShort = row.eventKey().length() > 36 ? row.eventKey().substring(0, 36) : row.eventKey();
                    for (PushChannel ch : channels) {
                        Long logId = null;
                        if (pushLogService != null) {
                            String dispatchKey = "cal-settled:" + keyShort + ":" + userId + ":" + ch.getId();
                            logId = pushLogService.claimScheduled(
                                    userId, null, ch.getId(), ch.getChannelType(), dispatchKey);
                            if (logId == null) continue;
                        }
                        try {
                            pushDispatcher.sendOne(ch, virtualReport);
                            if (pushLogService != null && logId != null) pushLogService.markSuccess(logId);
                            sentTotal++;
                        } catch (Exception e) {
                            if (pushLogService != null && logId != null) pushLogService.markFailed(logId, e.getMessage());
                        }
                    }
                }
            }
            return sentTotal;
        } catch (Exception e) {
            log.debug("重大事件落地持仓推送跳过：{}", e.getMessage());
            return 0;
        }
    }

    private List<PushChannel> resolvePushChannels(Long userId, String channelIdsJson) {
        List<PushChannel> enabledList = pushChannelService.listEnabledByUser(userId);
        if (enabledList == null || enabledList.isEmpty()) return List.of();
        if (channelIdsJson == null || channelIdsJson.isBlank()) return enabledList;
        try {
            List<Long> ids = MAPPER.readValue(channelIdsJson, new TypeReference<>() {});
            if (ids == null || ids.isEmpty()) return enabledList;
            List<PushChannel> matched = enabledList.stream().filter(c -> ids.contains(c.getId())).toList();
            return matched.isEmpty() ? enabledList : matched;
        } catch (Exception e) {
            return enabledList;
        }
    }

    private static String buildSettledPushMarkdown(OccurredCalendarEvent ev) {
        StringBuilder sb = new StringBuilder();
        sb.append("### ").append(ev.title()).append("\n\n");
        sb.append("- **发生时间**：").append(ev.eventTime()).append("（").append(ev.country()).append("）\n");
        if (ev.actual() != null && !ev.actual().isBlank()) {
            sb.append("- **官方公布值**：实际 **").append(ev.actual()).append(ev.unit() == null ? "" : ev.unit()).append("**");
            if (ev.forecast() != null && !ev.forecast().isBlank()) sb.append("｜预期 ").append(ev.forecast()).append(ev.unit() == null ? "" : ev.unit());
            if (ev.previous() != null && !ev.previous().isBlank()) sb.append("｜前值 ").append(ev.previous()).append(ev.unit() == null ? "" : ev.unit());
            if (ev.surpriseLabel() != null && !ev.surpriseLabel().isBlank()) sb.append("（").append(ev.surpriseLabel()).append("）");
            sb.append("\n");
        }
        sb.append("- **落地结果**：").append(ev.resultSummary()).append("\n");
        sb.append("- **股市整体定性**：**").append(ev.stockPolarityLabel()).append("** — ").append(ev.stockImpactReason()).append("\n");
        sb.append("- **命中您实盘持仓**：").append(String.join("、", ev.matchedHoldingNames())).append("\n");
        if (ev.bullishEtfs() != null && !ev.bullishEtfs().isEmpty()) {
            sb.append("- **▲ 偏利好 ETF**：");
            for (ImpactTarget it : ev.bullishEtfs()) sb.append(it.name()).append("（").append(it.code()).append("）；");
            sb.append("\n");
        }
        if (ev.bearishEtfs() != null && !ev.bearishEtfs().isEmpty()) {
            sb.append("- **▼ 偏利空 ETF**：");
            for (ImpactTarget it : ev.bearishEtfs()) sb.append(it.name()).append("（").append(it.code()).append("）；");
            sb.append("\n");
        }
        sb.append("\n> ").append(PortfolioDTO.DISCLAIMER);
        return sb.toString();
    }

    private int refineSettledBatchWithAi(LocalDateTime since, LocalDateTime now, int maxBatch) {
        int avail = remainingAiQuota();
        if (avail <= 0 || aiClientService == null) return 0;
        int limit = Math.min(Math.max(1, Math.min(6, maxBatch)), avail);
        List<StoredCalendarRow> candidates = calendarRepository.findSettledUnrefined(since, limit);
        if (candidates.isEmpty()) return 0;

        try {
            String reply = aiClientService.chat(
                    List.of(
                            new AiMessage("system", buildAiSystemPrompt()),
                            new AiMessage("user", buildAiUserPayload(candidates))),
                    0.15, 2200, aiTimeoutMs);
            if (AiClientService.isErrorReply(reply)) {
                log.debug("已发生财经事件 DeepSeek 不可用，跳过本轮精标且不耗配额");
                return 0;
            }
            Map<String, AiCalendarVerdict> parsed = parseAiOutcomeJson(reply);
            int refined = 0;
            for (StoredCalendarRow row : candidates) {
                AiCalendarVerdict v = parsed.get(row.eventKey());
                if (v == null
                        || NewsRadarRuleEngine.containsBannedAdviceWord(v.resultSummary())
                        || NewsRadarRuleEngine.containsBannedAdviceWord(v.stockImpactReason())) {
                    // 标记 ai_analyzed=2 避免每 15 分钟重复送审死循环消耗额度
                    calendarRepository.markAiAttempted(row.id());
                    aiUsedToday.incrementAndGet();
                    continue;
                }
                List<ImpactTarget> finalImpacts = v.impacts() != null ? v.impacts() : row.etfImpacts();
                String pol = normalizeStockPolarity(v.stockPolarity(), finalImpacts, row.stockPolarity());
                String polLabel = MacroCalendarRuleEngine.stockPolarityLabel(pol);
                String summary = v.resultSummary().isBlank() ? row.resultSummary() : v.resultSummary();
                String reason = v.stockImpactReason().isBlank() ? row.stockImpactReason() : v.stockImpactReason();
                String src = row.resultSource().contains("AI")
                        ? row.resultSource()
                        : (row.resultSource().isBlank() ? "DeepSeek 结合多源事实研判" : row.resultSource() + " · AI 精标");

                calendarRepository.updateSupervisionResult(
                        row.id(),
                        MacroCalendarRepository.STATUS_SETTLED,
                        summary,
                        src,
                        row.resultUrl(),
                        row.relatedNews(),
                        pol,
                        polLabel,
                        reason,
                        finalImpacts,
                        true,
                        now,
                        row.settledAt() != null ? row.settledAt() : now);
                refined++;
                aiUsedToday.incrementAndGet();
            }
            return refined;
        } catch (Exception e) {
            log.warn("已发生财经事件 DeepSeek 精标跳过（保留纯规则结论）：{}", e.getMessage());
            return 0;
        }
    }

    record AiCalendarVerdict(
            String eventKey,
            String resultSummary,
            String stockPolarity,
            String stockImpactReason,
            List<ImpactTarget> impacts
    ) {}

    static Map<String, AiCalendarVerdict> parseAiOutcomeJson(String rawReply) {
        if (rawReply == null || rawReply.isBlank()) return Map.of();
        int start = rawReply.indexOf('{');
        int end = rawReply.lastIndexOf('}');
        if (start < 0 || end <= start) return Map.of();
        try {
            JsonNode root = MAPPER.readTree(rawReply.substring(start, end + 1));
            JsonNode items = root.path("items");
            if (!items.isArray()) return Map.of();
            Map<String, AiCalendarVerdict> out = new LinkedHashMap<>();

            for (JsonNode n : items) {
                String eventKey = n.path("eventKey").asText("").trim();
                if (eventKey.isEmpty()) continue;
                String summary = n.path("resultSummary").asText("").trim();
                if (summary.length() > 260) summary = summary.substring(0, 259) + "…";
                String pol = n.path("stockPolarity").asText("NEUTRAL").trim().toUpperCase(Locale.ROOT);
                String reason = n.path("stockImpactReason").asText("").trim();
                if (reason.length() > 240) reason = reason.substring(0, 239) + "…";

                List<ImpactTarget> impacts = new ArrayList<>();
                parseDirectionArray(n.path("bullishEtfs"), "BULLISH", "利好", impacts);
                parseDirectionArray(n.path("bearishEtfs"), "BEARISH", "利空", impacts);

                out.put(eventKey, new AiCalendarVerdict(eventKey, summary, pol, reason, impacts));
            }
            return out;
        } catch (Exception e) {
            return Map.of();
        }
    }

    private static void parseDirectionArray(JsonNode arr, String dir, String dirLabel, List<ImpactTarget> sink) {
        if (arr == null || !arr.isArray()) return;
        int added = 0;
        for (JsonNode item : arr) {
            String code = item.path("code").asText("").trim();
            TargetSpec spec = NewsRadarRuleEngine.findTarget(code);
            if (spec == null) continue;
            boolean dup = sink.stream().anyMatch(x -> x.code().equals(spec.code()));
            if (dup) continue;
            String reason = item.path("reason").asText("").trim();
            if (reason.isEmpty() || NewsRadarRuleEngine.containsBannedAdviceWord(reason)) {
                reason = "结合事件落地结果，对" + spec.name() + "构成" + dirLabel + "影响";
            }
            sink.add(new ImpactTarget(spec.code(), spec.name(), spec.groupLabel(), dir, dirLabel, reason, 95));
            added++;
            if (added >= 4) break;
        }
    }

    private static String normalizeStockPolarity(String aiPol, List<ImpactTarget> impacts, String fallback) {
        if ("BULLISH".equals(aiPol) || "BEARISH".equals(aiPol) || "MIXED".equals(aiPol) || "NEUTRAL".equals(aiPol)) {
            long bull = impacts.stream().filter(i -> "BULLISH".equals(i.direction())).count();
            long bear = impacts.stream().filter(i -> "BEARISH".equals(i.direction())).count();
            if (bull > 0 && bear > 0 && "NEUTRAL".equals(aiPol)) {
                return NewsRadarDTO.POLARITY_MIXED;
            }
            return aiPol;
        }
        return fallback == null ? NewsRadarDTO.POLARITY_NEUTRAL : fallback;
    }

    private static String buildAiSystemPrompt() {
        StringBuilder catalogStr = new StringBuilder();
        for (TargetSpec s : NewsRadarRuleEngine.TARGET_CATALOG) {
            catalogStr.append(s.code()).append("=").append(s.name()).append(", ");
        }
        return "你是 BriefMind 资深宏观与 ETF 投研分析师。请严格基于用户提供的已发生重大财经事件真实数据与落地报道，逐条完成客观复盘：\n"
                + "1. 用简练客观的一句话概括「事件结果」（严禁编造输入中不存在的数字或决议）；\n"
                + "2. 明确判断该事件结果对股票市场整体是 BULLISH（利好股市）、BEARISH（利空股市）、MIXED（多空交织）还是 NEUTRAL（中性影响）；\n"
                + "3. 分别列出具体利好哪些 ETF（bullishEtfs）和具体利空哪些 ETF（bearishEtfs），同一事件可以同时利好 A 类 ETF、利空 B 类 ETF（例如加息/关税/降息息差分化）；若仅单向影响则另一数组为空数组 []。\n"
                + "只输出严格合法 JSON，不要输出 Markdown 代码块或任何多余文字。\n"
                + "可选 ETF 代码字典（只能从以下 6 位代码中选择）：" + catalogStr + "\n"
                + "输出格式：\n"
                + "{\"items\":[{\"eventKey\":\"wscn:123\",\"resultSummary\":\"客观事件结果摘要(30~90字)\",\"stockPolarity\":\"BULLISH|BEARISH|MIXED|NEUTRAL\",\"stockImpactReason\":\"对股市利好/利空传导理由(20~60字)\",\"bullishEtfs\":[{\"code\":\"510300\",\"reason\":\"利好理由(12~35字)\"}],\"bearishEtfs\":[{\"code\":\"518880\",\"reason\":\"利空理由(12~35字)\"}]}]}\n"
                + "合规红线：严禁出现必涨、稳赚、保证收益、目标价、建议满仓、立即买入、推荐股票、上涨概率、下跌概率、翻倍、梭哈等违规词。";
    }

    private static String buildAiUserPayload(List<StoredCalendarRow> rows) {
        StringBuilder sb = new StringBuilder("待精标已发生重大事件事实清单：\n");
        for (StoredCalendarRow r : rows) {
            sb.append("- eventKey=").append(r.eventKey())
                    .append(" | 时间=").append(r.eventTime().format(DT_FMT))
                    .append(" | 国家/地区=").append(r.country())
                    .append(" | 标题=").append(r.title());
            if (!r.actual().isBlank() || !r.forecast().isBlank() || !r.previous().isBlank()) {
                sb.append(" | 数据[公布=").append(r.actual()).append(r.unit())
                        .append(", 预期=").append(r.forecast()).append(r.unit())
                        .append(", 前值=").append(r.previous()).append(r.unit()).append("]");
            }
            sb.append(" | 初步结果=").append(r.resultSummary());
            if (!r.relatedNews().isEmpty()) {
                sb.append(" | 关联快讯=");
                for (int i = 0; i < Math.min(2, r.relatedNews().size()); i++) {
                    sb.append("《").append(r.relatedNews().get(i).title()).append("》");
                }
            }
            sb.append("\n");
        }
        return sb.toString();
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}

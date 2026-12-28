package com.ai.daily.intraday;

import com.ai.daily.entity.EtfPriceHistory;
import com.ai.daily.entity.MarketValuationHistory;
import com.ai.daily.entity.PushChannel;
import com.ai.daily.entity.Report;
import com.ai.daily.entity.User;
import com.ai.daily.intraday.IntradayBriefingDTO.IntradayBriefingView;
import com.ai.daily.intraday.IntradayBriefingDTO.IntradayEtfItem;
import com.ai.daily.intraday.IntradayBriefingDTO.IntradayHistorySlot;
import com.ai.daily.intraday.IntradayBriefingDTO.IntradayMarketSnapshot;
import com.ai.daily.intraday.IntradayBriefingDTO.IntradayPushResponse;
import com.ai.daily.intraday.IntradayBriefingDTO.IntradayWindow;
import com.ai.daily.intraday.IntradayBriefingEngine.ComputedIntraday;
import com.ai.daily.intraday.IntradayBriefingEngine.EtfIntradayInput;
import com.ai.daily.intraday.IntradayBriefingRepository.IntradayRow;
import com.ai.daily.mapper.UserMapper;
import com.ai.daily.newsradar.NewsRadarRepository;
import com.ai.daily.newsradar.NewsRadarRepository.StoredNewsRow;
import com.ai.daily.newsradar.NewsRadarRuleEngine;
import com.ai.daily.newsradar.NewsRadarRuleEngine.AnalyzedNews;
import com.ai.daily.newsradar.NewsRadarRuleEngine.TargetSpec;
import com.ai.daily.newsradar.NewsRadarService;
import com.ai.daily.portfolio.PortfolioRepository;
import com.ai.daily.portfolio.PortfolioRepository.AccountRow;
import com.ai.daily.portfolio.PortfolioRepository.HoldingRow;
import com.ai.daily.portfolio.WatchlistRepository;
import com.ai.daily.portfolio.WatchlistRepository.WatchlistRow;
import com.ai.daily.premarket.PreMarketEtfDTO.OvernightEventItem;
import com.ai.daily.premarket.PreMarketEtfDTO.PreMarketBriefingView;
import com.ai.daily.premarket.PreMarketEtfDTO.PreMarketEtfDecision;
import com.ai.daily.premarket.PreMarketEtfEngine;
import com.ai.daily.premarket.PreMarketEtfService;
import com.ai.daily.screener.ChinaTradingCalendar;
import com.ai.daily.screener.EtfPriceSeriesSelector;
import com.ai.daily.screener.EtfResearch;
import com.ai.daily.screener.IndexFundPool;
import com.ai.daily.screener.MarketPulseClient;
import com.ai.daily.screener.MarketPulseDTO.GlobalBenchmarkCard;
import com.ai.daily.screener.MarketPulseDTO.IndexCard;
import com.ai.daily.screener.MarketPulseDTO.PulseSnapshot;
import com.ai.daily.screener.MarketPulseDTO.TurnoverView;
import com.ai.daily.screener.MarketPulseRuleEngine;
import com.ai.daily.screener.MarketPulseRuleEngine.IndexSpec;
import com.ai.daily.screener.MarketPulseRuleEngine.RawQuote;
import com.ai.daily.screener.MarketPulseService;
import com.ai.daily.screener.MarketWatchPushSettingsService;
import com.ai.daily.screener.PricePosition;
import com.ai.daily.screener.PricePositionCalculator;
import com.ai.daily.service.AiClientService;
import com.ai.daily.service.AiClientService.AiMessage;
import com.ai.daily.service.EtfPriceHistoryService;
import com.ai.daily.service.MarketValuationHistoryService;
import com.ai.daily.service.PushChannelService;
import com.ai.daily.service.push.PushDispatcher;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 交易日「盘中实时 ETF 作战简报（09:00 → 15:00）」核心编排服务（ADR-041）。
 *
 * <ul>
 *   <li>09:00–15:05 盘中读路径：2 分钟内存缓存零 AI 费用动态聚合「今日 09:00 → 此刻」五源快讯 + 实时大盘与 30 只 ETF 量价溢价 + 盘前预判兑现对照，
 *       若当日已有 11:35 / 14:25 / 手动刷新生成的 DeepSeek 策略则自动叠合保留；</li>
 *   <li>关键节点（11:35 午间复盘 / 14:25 尾盘决断）与手动点击「刷新今日盘中」：温和触发五源最新爬取 + DeepSeek 盘中策略生成并持久化归档；</li>
 *   <li>15:05 自动收盘静默归档，历史交易日纯读库零外呼回看。</li>
 * </ul>
 */
@Slf4j
@Service
public class IntradayBriefingService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final BigDecimal YI = BigDecimal.valueOf(100_000_000L);
    private static final long LIVE_CACHE_SECONDS = 120;
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private final IntradayBriefingRepository repository;
    private final NewsRadarRepository newsRadarRepository;
    @Nullable
    private final NewsRadarService newsRadarService;
    private final MarketPulseClient marketPulseClient;
    @Nullable
    private final MarketPulseService marketPulseService;
    @Nullable
    private final PreMarketEtfService preMarketEtfService;
    private final IndexFundPool indexFundPool;
    private final MarketValuationHistoryService valuationHistoryService;
    private final EtfPriceHistoryService etfPriceHistoryService;
    @Nullable
    private final EtfResearch etfResearch;
    @Nullable
    private final PortfolioRepository portfolioRepository;
    @Nullable
    private final WatchlistRepository watchlistRepository;
    @Nullable
    private final AiClientService aiClientService;
    @Nullable
    private final PushChannelService pushChannelService;
    @Nullable
    private final PushDispatcher pushDispatcher;
    @Nullable
    private final UserMapper userMapper;
    @Nullable
    private final MarketWatchPushSettingsService pushSettingsService;
    private final Clock clock;

    private record LiveCacheEntry(LocalDate date, ComputedIntraday computed, LocalDateTime computedAt) {}
    private volatile LiveCacheEntry liveCache;

    @Autowired
    public IntradayBriefingService(
            IntradayBriefingRepository repository,
            NewsRadarRepository newsRadarRepository,
            @Nullable NewsRadarService newsRadarService,
            MarketPulseClient marketPulseClient,
            @Nullable MarketPulseService marketPulseService,
            @Nullable PreMarketEtfService preMarketEtfService,
            IndexFundPool indexFundPool,
            MarketValuationHistoryService valuationHistoryService,
            EtfPriceHistoryService etfPriceHistoryService,
            @Nullable EtfResearch etfResearch,
            @Nullable PortfolioRepository portfolioRepository,
            @Nullable WatchlistRepository watchlistRepository,
            @Nullable AiClientService aiClientService,
            @Nullable PushChannelService pushChannelService,
            @Nullable PushDispatcher pushDispatcher,
            @Nullable UserMapper userMapper,
            @Nullable MarketWatchPushSettingsService pushSettingsService) {
        this(repository, newsRadarRepository, newsRadarService, marketPulseClient, marketPulseService,
                preMarketEtfService, indexFundPool, valuationHistoryService, etfPriceHistoryService,
                etfResearch, portfolioRepository, watchlistRepository, aiClientService,
                pushChannelService, pushDispatcher, userMapper, pushSettingsService, Clock.system(SHANGHAI));
    }

    IntradayBriefingService(
            IntradayBriefingRepository repository,
            NewsRadarRepository newsRadarRepository,
            @Nullable NewsRadarService newsRadarService,
            MarketPulseClient marketPulseClient,
            @Nullable MarketPulseService marketPulseService,
            @Nullable PreMarketEtfService preMarketEtfService,
            IndexFundPool indexFundPool,
            MarketValuationHistoryService valuationHistoryService,
            EtfPriceHistoryService etfPriceHistoryService,
            @Nullable EtfResearch etfResearch,
            @Nullable PortfolioRepository portfolioRepository,
            @Nullable WatchlistRepository watchlistRepository,
            @Nullable AiClientService aiClientService,
            @Nullable PushChannelService pushChannelService,
            @Nullable PushDispatcher pushDispatcher,
            @Nullable UserMapper userMapper,
            Clock clock) {
        this(repository, newsRadarRepository, newsRadarService, marketPulseClient, marketPulseService,
                preMarketEtfService, indexFundPool, valuationHistoryService, etfPriceHistoryService,
                etfResearch, portfolioRepository, watchlistRepository, aiClientService,
                pushChannelService, pushDispatcher, userMapper, null, clock);
    }

    IntradayBriefingService(
            IntradayBriefingRepository repository,
            NewsRadarRepository newsRadarRepository,
            @Nullable NewsRadarService newsRadarService,
            MarketPulseClient marketPulseClient,
            @Nullable MarketPulseService marketPulseService,
            @Nullable PreMarketEtfService preMarketEtfService,
            IndexFundPool indexFundPool,
            MarketValuationHistoryService valuationHistoryService,
            EtfPriceHistoryService etfPriceHistoryService,
            @Nullable EtfResearch etfResearch,
            @Nullable PortfolioRepository portfolioRepository,
            @Nullable WatchlistRepository watchlistRepository,
            @Nullable AiClientService aiClientService,
            @Nullable PushChannelService pushChannelService,
            @Nullable PushDispatcher pushDispatcher,
            @Nullable UserMapper userMapper,
            @Nullable MarketWatchPushSettingsService pushSettingsService,
            Clock clock) {
        this.repository = repository;
        this.newsRadarRepository = newsRadarRepository;
        this.newsRadarService = newsRadarService;
        this.marketPulseClient = marketPulseClient;
        this.marketPulseService = marketPulseService;
        this.preMarketEtfService = preMarketEtfService;
        this.indexFundPool = indexFundPool;
        this.valuationHistoryService = valuationHistoryService;
        this.etfPriceHistoryService = etfPriceHistoryService;
        this.etfResearch = etfResearch;
        this.portfolioRepository = portfolioRepository;
        this.watchlistRepository = watchlistRepository;
        this.aiClientService = aiClientService;
        this.pushChannelService = pushChannelService;
        this.pushDispatcher = pushDispatcher;
        this.userMapper = userMapper;
        this.pushSettingsService = pushSettingsService;
        this.clock = clock;
    }

    // =========================================================================
    // 1. 读路径：历史日零外呼读库；今日盘中 09:00–15:05 零 AI 费用动态实时滚动聚合
    // =========================================================================

    public IntradayBriefingView getBriefing(@Nullable Long userId, @Nullable LocalDate date, boolean demoMode) {
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDate today = now.toLocalDate();
        LocalDate target = date != null ? date : today;
        List<IntradayHistorySlot> history = listHistorySlots();
        UserMarkers markers = demoMode ? UserMarkers.EMPTY : loadUserMarkers(userId);

        // 查询历史交易日：严格零外呼读归档表
        if (date != null && !date.equals(today)) {
            Optional<IntradayRow> hist = repository.findByDate(date);
            if (hist.isPresent()) {
                return toView(hist.get(), markers, history, false);
            }
            return buildEmptyView(date, now, history);
        }

        Optional<IntradayRow> storedToday = repository.findByDate(today);
        boolean isTradingDay = ChinaTradingCalendar.isTradingDay(today);
        LocalTime lt = now.toLocalTime();
        boolean inLiveRollWindow = isTradingDay && !lt.isBefore(LocalTime.of(9, 0)) && !lt.isAfter(LocalTime.of(15, 10));

        // 盘中窗口：动态滚动实时聚合今日 09:00 → 此刻（2 分钟缓存，0 DeepSeek 费用），同时保留当日已生成的 AI 策略
        if (inLiveRollWindow) {
            ComputedIntraday live = computeLiveCached(today, now);
            String md = storedToday.filter(r -> r.aiGenerated() && r.summaryMarkdown() != null && !r.summaryMarkdown().isBlank())
                    .map(IntradayRow::summaryMarkdown)
                    .orElseGet(() -> IntradayBriefingEngine.buildRuleSummaryMarkdown(live));
            boolean aiGen = storedToday.map(IntradayRow::aiGenerated).orElse(false);
            String aiCp = storedToday.map(IntradayRow::aiCheckpoint).orElse("RULE_LIVE");
            boolean pushed = storedToday.map(IntradayRow::pushed).orElse(false);
            String lastPushed = storedToday.map(r -> r.lastPushedAt() == null ? null : r.lastPushedAt().format(DT_FMT)).orElse(null);

            List<IntradayEtfItem> markedItems = applyMarkers(live.etfItems(), markers);
            return new IntradayBriefingView(
                    today.toString(), true, true, live.marketSummary(), live.snapshot(),
                    live.catalystUpCount(), live.lowAbsorbCount(), live.overheatWarnCount(), live.defensiveCount(),
                    live.newNewsCount(), live.headlineEvents(), markedItems,
                    md, aiGen, aiCp, pushed, lastPushed, now.format(DT_FMT), history,
                    IntradayBriefingDTO.DISCLAIMER);
        }

        // 非盘中时段（15:10 后或非交易日 / 09:00 前）：优先读今日归档，其次读最近一个交易日归档
        Optional<IntradayRow> rowOpt = storedToday.or(repository::findLatest);
        if (rowOpt.isPresent()) {
            return toView(rowOpt.get(), markers, history, false);
        }

        // 若当日已是交易日收盘后且尚未归档，即时构建一份规则视图供查看
        if (isTradingDay && lt.isAfter(LocalTime.of(15, 0))) {
            ComputedIntraday live = computeLiveCached(today, now);
            return new IntradayBriefingView(
                    today.toString(), true, true, live.marketSummary(), live.snapshot(),
                    live.catalystUpCount(), live.lowAbsorbCount(), live.overheatWarnCount(), live.defensiveCount(),
                    live.newNewsCount(), live.headlineEvents(), applyMarkers(live.etfItems(), markers),
                    IntradayBriefingEngine.buildRuleSummaryMarkdown(live), false, "RULE_LIVE",
                    false, null, now.format(DT_FMT), history, IntradayBriefingDTO.DISCLAIMER);
        }

        return buildEmptyView(target, now, history);
    }

    // =========================================================================
    // 2. 强制实时刷新 / 定时关键节点（11:35 / 14:25 / 15:05）生成并归档
    // =========================================================================

    public IntradayBriefingView generate(
            @Nullable Long userId, @Nullable LocalDate targetDate,
            boolean allowAi, String checkpoint, boolean triggerLiveCrawl) {
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDate tradeDate = targetDate != null ? targetDate : now.toLocalDate();

        // 若是今日且允许触发最新抓取，先温和驱动五源 7×24 补抓一次（带 15 秒防重节流）
        if (triggerLiveCrawl && tradeDate.equals(now.toLocalDate()) && newsRadarService != null) {
            try {
                newsRadarService.crawlNow(null, false, true);
            } catch (Exception e) {
                log.debug("盘中刷新触发五源补抓跳过: {}", e.getMessage());
            }
        }

        ComputedIntraday computed = computeFresh(tradeDate, now);
        liveCache = new LiveCacheEntry(tradeDate, computed, now);

        String cpLabel = checkpointLabel(checkpoint);
        boolean aiGenerated = false;
        String summaryMd = null;

        if (allowAi && aiClientService != null) {
            try {
                String reply = aiClientService.chat(
                        List.of(
                                new AiMessage("system", IntradayBriefingEngine.buildAiSystemPrompt()),
                                new AiMessage("user", IntradayBriefingEngine.buildAiUserPrompt(computed, cpLabel))),
                        0.3, 1400, 35_000);
                if (!AiClientService.isErrorReply(reply)
                        && reply.trim().length() >= 80
                        && !IntradayBriefingEngine.containsBannedWord(reply)) {
                    aiGenerated = true;
                    summaryMd = reply.trim();
                }
            } catch (Exception e) {
                log.warn("DeepSeek 生成盘中实时策略失败，已自动降级规则版: {}", e.getMessage());
            }
        }
        if (summaryMd == null) {
            // 15:05 静默收盘归档若未调 AI，尽量保留当天 14:25 或 11:35 的 AI 总结
            Optional<IntradayRow> prevRow = repository.findByDate(tradeDate);
            if (!allowAi && prevRow.isPresent() && prevRow.get().aiGenerated()
                    && prevRow.get().summaryMarkdown() != null && !prevRow.get().summaryMarkdown().isBlank()) {
                aiGenerated = true;
                summaryMd = prevRow.get().summaryMarkdown();
                checkpoint = prevRow.get().aiCheckpoint();
            } else {
                summaryMd = IntradayBriefingEngine.buildRuleSummaryMarkdown(computed);
            }
        }

        IntradayWindow win = computed.snapshot().window();
        LocalDateTime winStart = LocalDateTime.parse(win.windowStart(), DT_FMT);
        LocalDateTime winEnd = LocalDateTime.parse(win.windowEnd(), DT_FMT);

        IntradayRow row = new IntradayRow(
                tradeDate,
                winStart,
                winEnd,
                win.sessionPhase(),
                computed.marketSummary(),
                writeJson(computed.snapshot()),
                writeJson(computed.headlineEvents()),
                writeJson(computed.etfItems()),
                summaryMd,
                aiGenerated,
                checkpoint,
                computed.newNewsCount(),
                false,
                null,
                now);
        repository.upsert(row);
        invalidateHistorySlotsCache();

        UserMarkers markers = loadUserMarkers(userId);
        List<IntradayHistorySlot> history = listHistorySlots();
        return toView(repository.findByDate(tradeDate).orElse(row), markers, history, false);
    }

    // =========================================================================
    // 3. 推送（手动一键推送 + 11:35 / 14:25 关键节点定时推送）
    // =========================================================================

    public IntradayPushResponse pushNow(Long userId, @Nullable LocalDate date) {
        LocalDate tradeDate = date != null ? date : LocalDate.now(clock);
        IntradayBriefingView view = getBriefing(userId, tradeDate, false);
        if (!view.available()) {
            view = generate(userId, tradeDate, true, "MANUAL", true);
        }
        if (pushChannelService == null || pushDispatcher == null) {
            throw new IllegalStateException("推送分发服务未初始化");
        }
        List<PushChannel> channels = resolveChannelsForUser(userId);
        if (channels.isEmpty()) {
            throw new IllegalArgumentException("您尚未配置或启用任何推送渠道，请先前往「推送渠道」配置企业微信、飞书、钉钉或邮箱");
        }
        LocalDateTime now = LocalDateTime.now(clock);
        String cpLabel = checkpointLabel(view.aiCheckpoint());
        String title = "⚡ " + tradeDate + " 盘中实时作战简报（" + cpLabel + "）";
        String md = IntradayBriefingEngine.buildCompactPushMarkdown(
                tradeDate, cpLabel, view.marketSummary(), view.headlineEvents(), view.etfItems(), view.summaryMarkdown());
        Report virtualReport = buildVirtualReport(tradeDate, now, title, view.marketSummary(), md);

        int sent = 0, failed = 0;
        for (PushChannel ch : channels) {
            try {
                pushDispatcher.sendOne(ch, virtualReport);
                sent++;
            } catch (Exception e) {
                failed++;
                log.warn("推送盘中实时作战简报失败 user={} channel={}: {}", userId, ch.getId(), e.getMessage());
            }
        }
        if (sent > 0) {
            repository.markPushed(tradeDate, now);
        }
        return new IntradayPushResponse(tradeDate.toString(), sent, failed, md);
    }

    /** 关键节点定时触发（11:35 午间复盘 / 14:25 尾盘决断 / 15:05 收盘静默归档）。 */
    public int runScheduledCheckpoint(String checkpoint, boolean allowAi, boolean autoPush) {
        LocalDate today = LocalDate.now(clock);
        LocalDateTime now = LocalDateTime.now(clock);
        IntradayBriefingView view = generate(null, today, allowAi, checkpoint, true);
        if (!autoPush || pushChannelService == null || pushDispatcher == null) {
            return 0;
        }
        Set<Long> targetUsers = collectScheduledRecipientUserIds();
        if (targetUsers.isEmpty()) {
            return 0;
        }
        String cpLabel = checkpointLabel(checkpoint);
        String title = "⚡ " + today + " 盘中实时作战简报（" + cpLabel + "）";
        String md = IntradayBriefingEngine.buildCompactPushMarkdown(
                today, cpLabel, view.marketSummary(), view.headlineEvents(), view.etfItems(), view.summaryMarkdown());
        Report virtualReport = buildVirtualReport(today, now, title, view.marketSummary(), md);

        int pushedUsers = 0;
        String dispatchEdition = "intraday_etf_" + checkpoint.toLowerCase(Locale.ROOT);
        for (Long uid : targetUsers) {
            if (!isIntradayPushEnabledForUser(uid, checkpoint)) {
                log.info("用户 {} 已手动关闭盘中简报（{}）定时推送，跳过外发", uid, checkpoint);
                continue;
            }
            List<PushChannel> channels = resolveChannelsForUser(uid);
            if (channels.isEmpty()) continue;
            try {
                Map<Long, Report> byChannel = new LinkedHashMap<>();
                for (PushChannel ch : channels) {
                    byChannel.put(ch.getId(), virtualReport);
                }
                // 走统一 CAS 调度分发链路，自动落 push_log 审计并防止多副本重复推送
                PushDispatcher.DispatchResult res = pushDispatcher.dispatchScheduledByChannel(
                        uid, byChannel, dispatchEdition, today);
                if (res.ok() > 0) pushedUsers++;
            } catch (Exception e) {
                log.warn("定时推送盘中简报失败 user={}: {}", uid, e.getMessage());
            }
        }
        if (pushedUsers > 0) {
            repository.markPushed(today, now);
        }
        return pushedUsers;
    }

    private boolean isIntradayPushEnabledForUser(Long uid, String checkpoint) {
        if (pushSettingsService == null) return true;
        if ("MIDDAY_1135".equals(checkpoint)) {
            return pushSettingsService.isIntradayMiddayPushEnabled(uid);
        }
        if ("LATE_1425".equals(checkpoint)) {
            return pushSettingsService.isIntradayLatePushEnabled(uid);
        }
        return pushSettingsService.isIntradayMiddayPushEnabled(uid)
                || pushSettingsService.isIntradayLatePushEnabled(uid);
    }

    // =========================================================================
    // 内部实时数据汇聚（严格锁定 09:00 → windowEnd，零东财风险）
    // =========================================================================

    private ComputedIntraday computeLiveCached(LocalDate tradeDate, LocalDateTime now) {
        LiveCacheEntry hit = liveCache;
        if (hit != null && tradeDate.equals(hit.date())
                && Duration.between(hit.computedAt(), now).getSeconds() < LIVE_CACHE_SECONDS) {
            return hit.computed();
        }
        ComputedIntraday fresh = computeFresh(tradeDate, now);
        liveCache = new LiveCacheEntry(tradeDate, fresh, now);
        return fresh;
    }

    private ComputedIntraday computeFresh(LocalDate tradeDate, LocalDateTime now) {
        IntradayWindow window = IntradayBriefingEngine.computeIntradayWindow(tradeDate, now);
        LocalDateTime winStart = LocalDateTime.parse(window.windowStart(), DT_FMT);
        LocalDateTime winEnd = LocalDateTime.parse(window.windowEnd(), DT_FMT);

        // 1. 严格拉取今日 [09:00, windowEnd] 内的五源高价值快讯（彻底剥离隔夜旧闻）
        List<OvernightEventItem> events = loadIntradayEvents(winStart, winEnd);

        // 2. 尽量零外呼复用 MarketPulseService 缓存的大盘指数、实时成交额与全球风向
        PulseSnapshot cachedPulse = marketPulseService == null
                ? null : marketPulseService.peekCachedSnapshot().orElse(null);

        List<IndexCard> indices = cachedPulse != null && cachedPulse.overview() != null
                && cachedPulse.overview().indices() != null && !cachedPulse.overview().indices().isEmpty()
                ? cachedPulse.overview().indices()
                : fetchCoreIndicesFallback();

        TurnoverView turnover = cachedPulse != null && cachedPulse.overview() != null
                ? cachedPulse.overview().turnover() : null;

        List<GlobalBenchmarkCard> globals = cachedPulse != null && cachedPulse.overview() != null
                && cachedPulse.overview().globalBenchmarks() != null
                && !cachedPulse.overview().globalBenchmarks().isEmpty()
                ? cachedPulse.overview().globalBenchmarks()
                : fetchGlobalsFallback();

        // 3. 零外呼读取今早真实归档盘前决策（绝不混入 Demo 假数据），供盘中逐只对照兑现/分化情况
        List<PreMarketEtfDecision> preDecisions = List.of();
        Map<String, PreMarketEtfDecision> preByCode = new HashMap<>();
        if (preMarketEtfService != null) {
            try {
                List<PreMarketEtfDecision> archived = preMarketEtfService.findDecisionsByDate(tradeDate);
                if (archived != null && !archived.isEmpty()) {
                    preDecisions = archived;
                    for (PreMarketEtfDecision d : preDecisions) {
                        preByCode.put(d.code(), d);
                    }
                }
            } catch (Exception e) {
                log.debug("盘中读取今早盘前对照跳过: {}", e.getMessage());
            }
        }

        // 4. 构建 30 只主流 ETF 实时底座（1 次腾讯批量报价 + 本地估值/1年分位）
        List<EtfIntradayInput> etfInputs = buildEtfInputs(tradeDate, preByCode);

        return IntradayBriefingEngine.compute(
                tradeDate, window, events, indices, turnover, globals, etfInputs, preDecisions);
    }

    private List<OvernightEventItem> loadIntradayEvents(LocalDateTime winStart, LocalDateTime winEnd) {
        if (newsRadarRepository == null || !winEnd.isAfter(winStart)) return List.of();
        try {
            List<StoredNewsRow> rows = newsRadarRepository.queryPublishedBetween(winStart, winEnd, 180);
            if (rows == null || rows.isEmpty()) return List.of();
            List<OvernightEventItem> out = new ArrayList<>(rows.size());
            for (StoredNewsRow r : rows) {
                AnalyzedNews n = r.news();
                if (n == null || NewsRadarRuleEngine.isHardNoise(n.title(), n.content())) continue;
                out.add(new OvernightEventItem(
                        n.fingerprint(),
                        n.title(),
                        n.source(),
                        n.corroboratedSources() == null ? List.of() : n.corroboratedSources(),
                        n.publishedAt() == null ? "" : n.publishedAt().format(DT_FMT),
                        n.tier(),
                        n.tierLabel(),
                        n.importanceScore(),
                        n.polarity(),
                        n.polarityLabel(),
                        n.aiRefined(),
                        n.aiNote(),
                        n.url(),
                        n.impacts() == null ? List.of() : n.impacts()));
            }
            return out;
        } catch (Exception e) {
            log.warn("读取今日盘中五源快讯失败: {}", e.getMessage());
            return List.of();
        }
    }

    private List<IndexCard> fetchCoreIndicesFallback() {
        try {
            List<String> syms = MarketPulseRuleEngine.CORE_INDICES.stream().map(IndexSpec::symbol).toList();
            Map<String, RawQuote> quotes = marketPulseClient.fetchQuotes(syms, new ArrayList<>());
            List<IndexCard> out = new ArrayList<>();
            for (IndexSpec spec : MarketPulseRuleEngine.CORE_INDICES) {
                RawQuote q = quotes.get(spec.symbol());
                if (q == null) continue;
                BigDecimal amtYi = q.amountYuan() == null ? null : q.amountYuan().divide(YI, 1, RoundingMode.HALF_UP);
                String idxName = q.name() != null && !q.name().isBlank() ? q.name() : spec.name();
                String quoteTimeStr = q.quoteTime() == null ? null : q.quoteTime().format(DT_FMT);
                out.add(new IndexCard(
                        spec.symbol(), spec.code(), idxName,
                        q.price(), q.changeAmount(), q.pctChange(), amtYi, quoteTimeStr));
            }
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }

    private List<GlobalBenchmarkCard> fetchGlobalsFallback() {
        try {
            Map<String, GlobalBenchmarkCard> map = marketPulseClient.fetchGlobalBenchmarks();
            List<GlobalBenchmarkCard> out = new ArrayList<>();
            for (MarketPulseRuleEngine.GlobalSpec gs : MarketPulseRuleEngine.GLOBAL_BENCHMARKS) {
                GlobalBenchmarkCard c = map.get(gs.symbol());
                if (c != null && c.price() != null) out.add(c);
            }
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }

    private List<EtfIntradayInput> buildEtfInputs(LocalDate tradeDate, Map<String, PreMarketEtfDecision> preByCode) {
        List<TargetSpec> specs = PreMarketEtfEngine.canonicalEtfCatalog();
        List<String> symbols = new ArrayList<>(specs.size());
        List<String> allCodes = new ArrayList<>(specs.size());
        List<MarketValuationHistoryService.Key> valKeys = new ArrayList<>();
        for (TargetSpec s : specs) {
            allCodes.add(s.code());
            String sym = MarketPulseRuleEngine.etfSymbolOf(s.code());
            if (sym != null) symbols.add(sym);
            IndexFundPool.Fund fund = resolvePoolFund(s);
            if (fund != null && fund.hasValuation() && fund.percentileMethod() != null) {
                valKeys.add(new MarketValuationHistoryService.Key(fund.indexCode(), fund.percentileMethod()));
            }
        }

        Map<String, RawQuote> quotes = Map.of();
        try {
            quotes = marketPulseClient.fetchQuotes(symbols, new ArrayList<>());
        } catch (Exception e) {
            log.debug("盘中批量拉取 ETF 实时报价跳过: {}", e.getMessage());
        }

        Map<String, MarketValuationHistory> valMap = Map.of();
        if (!valKeys.isEmpty() && valuationHistoryService != null) {
            try {
                valMap = valuationHistoryService.latestForIndices(valKeys);
            } catch (Exception ignored) {
                // optional
            }
        }

        Map<String, List<PricePositionCalculator.Bar>> seriesMap = loadLocalSeriesBatch(allCodes, tradeDate);

        List<EtfIntradayInput> out = new ArrayList<>(specs.size());
        for (TargetSpec spec : specs) {
            String sym = MarketPulseRuleEngine.etfSymbolOf(spec.code());
            RawQuote q = sym == null ? null : quotes.get(sym);

            IndexFundPool.Fund fund = resolvePoolFund(spec);
            MarketValuationHistory mv = (fund != null && fund.indexCode() != null) ? valMap.get(fund.indexCode()) : null;

            BigDecimal pricePct1Y = null;
            String trendKey = "UNKNOWN";
            List<PricePositionCalculator.Bar> bars = seriesMap.get(spec.code());
            if (bars != null && bars.size() >= 20) {
                List<PricePositionCalculator.Bar> last1Y = bars.size() > 260
                        ? bars.subList(bars.size() - 260, bars.size()) : bars;
                PricePosition pos = PricePositionCalculator.compute(last1Y);
                if (pos != null && pos.isAvailable()) pricePct1Y = pos.getPricePercentile();
                if (bars.size() >= 60) {
                    int n = bars.size();
                    BigDecimal last = (q != null && q.price() != null) ? q.price() : bars.get(n - 1).close();
                    BigDecimal ma20 = avgClose(bars, n - 20, n);
                    BigDecimal ma60 = avgClose(bars, n - 60, n);
                    if (last != null && ma20 != null && ma60 != null) {
                        if (last.compareTo(ma20) >= 0 && ma20.compareTo(ma60) >= 0) trendKey = "UP";
                        else if (last.compareTo(ma20) < 0 && ma20.compareTo(ma60) < 0) trendKey = "DOWN";
                        else trendKey = "SIDEWAYS";
                    }
                }
            }

            PreMarketEtfDecision pre = preByCode.get(spec.code());
            BigDecimal amtYi = (q != null && q.amountYuan() != null)
                    ? q.amountYuan().divide(YI, 2, RoundingMode.HALF_UP) : null;

            out.add(new EtfIntradayInput(
                    spec.code(),
                    spec.name(),
                    spec.groupKey(),
                    spec.groupLabel(),
                    PreMarketEtfEngine.QDII_CODES.contains(spec.code()),
                    false,
                    false,
                    q == null ? null : q.price(),
                    q == null ? null : q.pctChange(),
                    amtYi,
                    q == null ? null : q.premiumRatePct(),
                    mv == null ? null : mv.getPePercentile(),
                    pricePct1Y,
                    trendKey,
                    pre == null ? null : pre.horizon(),
                    pre == null ? null : pre.horizonLabel()));
        }
        return out;
    }

    private IndexFundPool.Fund resolvePoolFund(TargetSpec spec) {
        if (indexFundPool == null) return null;
        IndexFundPool.Fund direct = indexFundPool.byEtfCode(spec.code());
        if (direct != null) return direct;
        for (String alias : spec.aliasCodes()) {
            IndexFundPool.Fund f = indexFundPool.byEtfCode(alias);
            if (f != null) return f;
        }
        return null;
    }

    private Map<String, List<PricePositionCalculator.Bar>> loadLocalSeriesBatch(List<String> codes, LocalDate today) {
        Map<String, List<PricePositionCalculator.Bar>> out = new HashMap<>();
        if (codes == null || codes.isEmpty()) return out;
        LocalDate from = today.minusDays(420);
        if (etfResearch != null) {
            try {
                out.putAll(etfResearch.warehouseEtfBars(codes, from, 300));
            } catch (Exception ignored) {}
        }
        if (etfPriceHistoryService != null) {
            List<String> missing = codes.stream().filter(c -> !out.containsKey(c) || out.get(c).size() < 60).toList();
            if (!missing.isEmpty()) {
                try {
                    Map<String, List<EtfPriceSeriesSelector.Point>> grouped = new HashMap<>();
                    for (EtfPriceHistory h : etfPriceHistoryService.latestBatch(missing, from, EtfPriceHistoryService.QFQ)) {
                        if (h.getFundCode() == null || h.getTradeDate() == null || h.getClose() == null) continue;
                        grouped.computeIfAbsent(h.getFundCode(), k -> new ArrayList<>())
                                .add(new EtfPriceSeriesSelector.Point(h.getTradeDate(), h.getClose(), h.getSource(), h.getAdjustmentType()));
                    }
                    for (var e : grouped.entrySet()) {
                        var chosen = EtfPriceSeriesSelector.selectPoints(e.getValue(), 300);
                        if (!chosen.isEmpty()) {
                            out.put(e.getKey(), chosen.stream()
                                    .map(p -> new PricePositionCalculator.Bar(p.date(), p.close())).toList());
                        }
                    }
                } catch (Exception ignored) {}
            }
        }
        return out;
    }

    private static BigDecimal avgClose(List<PricePositionCalculator.Bar> bars, int from, int to) {
        if (from < 0 || to > bars.size() || from >= to) return null;
        BigDecimal sum = BigDecimal.ZERO;
        for (int i = from; i < to; i++) sum = sum.add(bars.get(i).close());
        return sum.divide(BigDecimal.valueOf(to - from), 6, RoundingMode.HALF_UP);
    }

    private record UserMarkers(Set<String> heldCodes, Set<String> watchedCodes) {
        static final UserMarkers EMPTY = new UserMarkers(Set.of(), Set.of());
    }

    private UserMarkers loadUserMarkers(@Nullable Long userId) {
        if (userId == null || userId <= 0) return UserMarkers.EMPTY;
        Set<String> held = new LinkedHashSet<>();
        Set<String> watched = new LinkedHashSet<>();
        if (portfolioRepository != null) {
            try {
                for (HoldingRow h : portfolioRepository.listHoldings(userId)) {
                    if (h.shares() <= 0) continue;
                    if (h.rawCode() != null) held.add(h.rawCode());
                    String canon = NewsRadarRuleEngine.canonicalTargetCode(h.rawCode(), h.name());
                    if (canon != null) held.add(canon);
                }
            } catch (Exception ignored) {}
        }
        if (watchlistRepository != null) {
            try {
                for (WatchlistRow w : watchlistRepository.listByUser(userId)) {
                    if (w.rawCode() != null) watched.add(w.rawCode());
                    String canon = NewsRadarRuleEngine.canonicalTargetCode(w.rawCode(), w.name());
                    if (canon != null) watched.add(canon);
                }
            } catch (Exception ignored) {}
        }
        return new UserMarkers(held, watched);
    }

    private static List<IntradayEtfItem> applyMarkers(List<IntradayEtfItem> items, UserMarkers markers) {
        if (items == null || items.isEmpty() || (markers.heldCodes().isEmpty() && markers.watchedCodes().isEmpty())) {
            return items == null ? List.of() : items;
        }
        List<IntradayEtfItem> out = new ArrayList<>(items.size());
        for (IntradayEtfItem it : items) {
            out.add(it.withUserFlags(markers.heldCodes().contains(it.code()), markers.watchedCodes().contains(it.code())));
        }
        return out;
    }

    private volatile List<IntradayHistorySlot> historySlotsCache;
    private volatile long historySlotsCachedAtMs;

    private void invalidateHistorySlotsCache() {
        historySlotsCache = null;
        historySlotsCachedAtMs = 0L;
    }

    private List<IntradayHistorySlot> listHistorySlots() {
        long nowMs = System.currentTimeMillis();
        List<IntradayHistorySlot> hit = historySlotsCache;
        if (hit != null && nowMs - historySlotsCachedAtMs < 60_000L) {
            return hit;
        }
        try {
            List<IntradayRow> rows = repository.findRecent(365);
            List<IntradayHistorySlot> out = new ArrayList<>(rows.size());
            for (IntradayRow r : rows) {
                List<IntradayEtfItem> items = readJson(r.etfSignalsJson(), new TypeReference<>() {}, List.of());
                int up = 0, warn = 0, def = 0;
                for (IntradayEtfItem it : items) {
                    if (IntradayBriefingDTO.STANCE_CATALYST_UP.equals(it.stance())) up++;
                    else if (IntradayBriefingDTO.STANCE_OVERHEAT_WARN.equals(it.stance())) warn++;
                    else if (IntradayBriefingDTO.STANCE_DEFENSIVE.equals(it.stance())) def++;
                }
                out.add(new IntradayHistorySlot(
                        r.tradeDate().toString(), r.sessionPhase(), r.aiGenerated(), r.aiCheckpoint(),
                        r.pushed(), r.newsCount(), up, warn, def, r.generatedAt().format(DT_FMT)));
            }
            List<IntradayHistorySlot> frozen = List.copyOf(out);
            historySlotsCache = frozen;
            historySlotsCachedAtMs = nowMs;
            return frozen;
        } catch (Exception e) {
            return hit != null ? hit : List.of();
        }
    }

    private IntradayBriefingView toView(
            IntradayRow row, UserMarkers markers, List<IntradayHistorySlot> history, boolean liveComputed) {
        IntradayMarketSnapshot snapshot = readJson(row.intradaySnapshotJson(), new TypeReference<>() {}, null);
        List<OvernightEventItem> events = readJson(row.headlineEventsJson(), new TypeReference<>() {}, List.of());
        List<IntradayEtfItem> items = applyMarkers(
                readJson(row.etfSignalsJson(), new TypeReference<>() {}, List.of()), markers);
        int up = 0, low = 0, warn = 0, def = 0;
        for (IntradayEtfItem it : items) {
            switch (it.stance()) {
                case IntradayBriefingDTO.STANCE_CATALYST_UP -> up++;
                case IntradayBriefingDTO.STANCE_LOW_ABSORB -> low++;
                case IntradayBriefingDTO.STANCE_OVERHEAT_WARN -> warn++;
                case IntradayBriefingDTO.STANCE_DEFENSIVE -> def++;
                default -> {}
            }
        }
        return new IntradayBriefingView(
                row.tradeDate().toString(), true, liveComputed, row.marketSummary(), snapshot,
                up, low, warn, def, row.newsCount(), events, items,
                row.summaryMarkdown(), row.aiGenerated(), row.aiCheckpoint(),
                row.pushed(), row.lastPushedAt() == null ? null : row.lastPushedAt().format(DT_FMT),
                row.generatedAt().format(DT_FMT), history, IntradayBriefingDTO.DISCLAIMER);
    }

    private IntradayBriefingView buildEmptyView(
            LocalDate date, LocalDateTime now, List<IntradayHistorySlot> history) {
        IntradayWindow win = IntradayBriefingEngine.computeIntradayWindow(date, now);
        IntradayMarketSnapshot snap = new IntradayMarketSnapshot(win, List.of(), null, List.of(), List.of());
        return new IntradayBriefingView(
                date.toString(), false, false, null, snap,
                0, 0, 0, 0, 0, List.of(), List.of(),
                null, false, null, false, null, null, history, IntradayBriefingDTO.DISCLAIMER);
    }

    private List<PushChannel> resolveChannelsForUser(Long userId) {
        if (pushChannelService == null || userId == null) return List.of();
        List<PushChannel> enabled = pushChannelService.listEnabledByUser(userId);
        if (enabled == null || enabled.isEmpty()) return List.of();
        if (portfolioRepository != null) {
            AccountRow acc = portfolioRepository.findAccount(userId).orElse(null);
            if (acc != null && acc.pushChannelIdsJson() != null && !acc.pushChannelIdsJson().isBlank()) {
                List<Long> bound = readJson(acc.pushChannelIdsJson(), new TypeReference<>() {}, List.of());
                if (!bound.isEmpty()) {
                    Set<Long> set = new LinkedHashSet<>(bound);
                    List<PushChannel> filtered = enabled.stream().filter(c -> set.contains(c.getId())).toList();
                    if (!filtered.isEmpty()) return filtered;
                }
            }
        }
        return enabled;
    }

    private Set<Long> collectScheduledRecipientUserIds() {
        Set<Long> ids = new LinkedHashSet<>();
        if (userMapper != null) {
            try {
                List<User> admins = userMapper.selectList(
                        new LambdaQueryWrapper<User>()
                                .eq(User::getRole, "ADMIN")
                                .eq(User::getEnabled, true));
                for (User u : admins) {
                    if (u.getId() != null && !User.ACCOUNT_DEMO.equals(u.getAccountType())) {
                        ids.add(u.getId());
                    }
                }
            } catch (Exception ignored) {}
        }
        if (portfolioRepository != null) {
            try {
                for (AccountRow acc : portfolioRepository.findPushEnabledAccounts()) {
                    if (acc.userId() != null) ids.add(acc.userId());
                }
            } catch (Exception ignored) {}
        }
        return ids;
    }

    private static Report buildVirtualReport(
            LocalDate tradeDate, LocalDateTime now, String title, String summary, String markdown) {
        Report r = new Report();
        r.setEdition("intraday_etf_briefing");
        r.setReportDate(tradeDate);
        r.setTitle(title);
        r.setSummary(summary == null ? title : summary);
        r.setContent(markdown);
        r.setCreatedAt(now);
        return r;
    }

    private static String checkpointLabel(String cp) {
        if (cp == null) return "盘中实时";
        return switch (cp) {
            case "MIDDAY_1135" -> "11:35 午间复盘";
            case "LATE_1425" -> "14:25 尾盘决断";
            case "CLOSE_1505" -> "15:05 收盘定稿";
            case "MANUAL" -> "实时手动刷新";
            default -> "盘中实时滚动";
        };
    }

    private static String writeJson(Object obj) {
        try {
            return MAPPER.writeValueAsString(obj);
        } catch (Exception e) {
            return null;
        }
    }

    private static <T> T readJson(String json, TypeReference<T> ref, T fallback) {
        if (json == null || json.isBlank()) return fallback;
        try {
            return MAPPER.readValue(json, ref);
        } catch (Exception e) {
            return fallback;
        }
    }
}

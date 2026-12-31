package com.ai.daily.premarket;

import com.ai.daily.entity.EtfPriceHistory;
import com.ai.daily.entity.MarketValuationHistory;
import com.ai.daily.entity.PushChannel;
import com.ai.daily.entity.Report;
import com.ai.daily.entity.User;
import com.ai.daily.mapper.UserMapper;
import com.ai.daily.marketflow.MarketFlowDTO.EtfShareFlowRow;
import com.ai.daily.marketflow.MarketFlowDTO.MarketFlowRow;
import com.ai.daily.marketflow.MarketFlowRepository;
import com.ai.daily.newsradar.MacroCalendarService;
import com.ai.daily.newsradar.NewsRadarDTO;
import com.ai.daily.newsradar.NewsRadarDTO.MacroCalendarEvent;
import com.ai.daily.newsradar.NewsRadarDTO.MacroCalendarResponse;
import com.ai.daily.newsradar.NewsRadarRepository;
import com.ai.daily.newsradar.NewsRadarRepository.StoredNewsRow;
import com.ai.daily.newsradar.NewsRadarRuleEngine;
import com.ai.daily.newsradar.NewsRadarRuleEngine.AnalyzedNews;
import com.ai.daily.newsradar.NewsRadarRuleEngine.TargetSpec;
import com.ai.daily.portfolio.PortfolioRepository;
import com.ai.daily.portfolio.PortfolioRepository.AccountRow;
import com.ai.daily.portfolio.PortfolioRepository.HoldingRow;
import com.ai.daily.portfolio.WatchlistRepository;
import com.ai.daily.portfolio.WatchlistRepository.WatchlistRow;
import com.ai.daily.premarket.PreMarketEtfDTO.AuctionCheckResponse;
import com.ai.daily.premarket.PreMarketEtfDTO.AuctionCheckView;
import com.ai.daily.premarket.PreMarketEtfDTO.CalendarAlertItem;
import com.ai.daily.premarket.PreMarketEtfDTO.OvernightEventItem;
import com.ai.daily.premarket.PreMarketEtfDTO.OvernightSnapshot;
import com.ai.daily.premarket.PreMarketEtfDTO.OvernightWindow;
import com.ai.daily.premarket.PreMarketEtfDTO.PickTrackItem;
import com.ai.daily.premarket.PreMarketEtfDTO.PreMarketBriefingView;
import com.ai.daily.premarket.PreMarketEtfDTO.PreMarketEtfDecision;
import com.ai.daily.premarket.PreMarketEtfDTO.PreMarketHistorySlot;
import com.ai.daily.premarket.PreMarketEtfDTO.PreMarketPushResponse;
import com.ai.daily.premarket.PreMarketEtfDTO.PreMarketTrackStats;
import com.ai.daily.premarket.PreMarketEtfDTO.YesterdayFlowContext;
import com.ai.daily.premarket.PreMarketEtfEngine.ComputedPreMarket;
import com.ai.daily.premarket.PreMarketEtfEngine.EtfFactsInput;
import com.ai.daily.premarket.PreMarketEtfRepository.BriefingRow;
import com.ai.daily.premarket.PreMarketEtfRepository.TrackRow;
import com.ai.daily.screener.ChinaTradingCalendar;
import com.ai.daily.screener.EtfPriceSeriesSelector;
import com.ai.daily.screener.EtfResearch;
import com.ai.daily.screener.IndexFundPool;
import com.ai.daily.screener.MarketPulseClient;
import com.ai.daily.screener.MarketPulseDTO;
import com.ai.daily.screener.MarketPulseDTO.GlobalBenchmarkCard;
import com.ai.daily.screener.MarketPulseRuleEngine;
import com.ai.daily.screener.MarketPulseRuleEngine.RawQuote;
import com.ai.daily.screener.MarketWatchPushSettingsService;
import com.ai.daily.screener.PricePosition;
import com.ai.daily.screener.PricePositionCalculator;
import com.ai.daily.service.AiClientService;
import com.ai.daily.service.AiClientService.AiMessage;
import com.ai.daily.service.EtfPriceHistoryService;
import com.ai.daily.service.MarketValuationHistoryService;
import com.ai.daily.service.PushChannelService;
import com.ai.daily.service.push.PushDispatcher;
import com.ai.daily.usovernight.UsOvernightDTO.PreMarketUsOvernightExcerpt;
import com.ai.daily.usovernight.UsOvernightService;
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
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 交易日「盘前 ETF 作战简报」全链路编排服务（ADR-038）。
 *
 * <p>零持仓门槛即可完整使用：
 * <ol>
 *   <li>读取「上一交易日 15:00 → 今日开盘前」五源持久化降噪/AI精标资讯、全球隔夜外盘、今日重磅财经日历、
 *       本地昨日成交量/ETF 份额净申赎与 47 池估值/3年日线；</li>
 *   <li>生成全市场 30 只主流 ETF 盘前作战决策（长短共振 / 短线波段 / 长线低估 / 避坑防守）+ DeepSeek 盘前总策略；</li>
 *   <li>支持 09:26 集合竞价防追高哨兵（单次腾讯批量报价回写）与 15:35 盘后零外呼 T+0/T+3/T+5 事后验证结算；</li>
 *   <li>自动为已登录用户叠加「我的持仓 / 我的自选」标识，支持企微 4096 字节防截断一键推送与 08:40 定时自动推送。</li>
 * </ol>
 */
@Slf4j
@Service
public class PreMarketEtfService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final BigDecimal YI = BigDecimal.valueOf(100_000_000L);
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private final PreMarketEtfRepository repository;
    private final NewsRadarRepository newsRadarRepository;
    @Nullable
    private final MacroCalendarService macroCalendarService;
    private final MarketPulseClient marketPulseClient;
    private final IndexFundPool indexFundPool;
    private final MarketValuationHistoryService valuationHistoryService;
    private final EtfPriceHistoryService etfPriceHistoryService;
    @Nullable
    private final EtfResearch etfResearch;
    @Nullable
    private final MarketFlowRepository marketFlowRepository;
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
    @Nullable
    private final UsOvernightService usOvernightService;
    private final Clock clock;

    @Autowired
    public PreMarketEtfService(
            PreMarketEtfRepository repository,
            NewsRadarRepository newsRadarRepository,
            @Nullable MacroCalendarService macroCalendarService,
            MarketPulseClient marketPulseClient,
            IndexFundPool indexFundPool,
            MarketValuationHistoryService valuationHistoryService,
            EtfPriceHistoryService etfPriceHistoryService,
            @Nullable EtfResearch etfResearch,
            @Nullable MarketFlowRepository marketFlowRepository,
            @Nullable PortfolioRepository portfolioRepository,
            @Nullable WatchlistRepository watchlistRepository,
            @Nullable AiClientService aiClientService,
            @Nullable PushChannelService pushChannelService,
            @Nullable PushDispatcher pushDispatcher,
            @Nullable UserMapper userMapper,
            @Nullable MarketWatchPushSettingsService pushSettingsService,
            @Nullable UsOvernightService usOvernightService) {
        this(repository, newsRadarRepository, macroCalendarService, marketPulseClient, indexFundPool,
                valuationHistoryService, etfPriceHistoryService, etfResearch, marketFlowRepository,
                portfolioRepository, watchlistRepository, aiClientService, pushChannelService,
                pushDispatcher, userMapper, pushSettingsService, usOvernightService, Clock.system(SHANGHAI));
    }

    PreMarketEtfService(
            PreMarketEtfRepository repository,
            NewsRadarRepository newsRadarRepository,
            @Nullable MacroCalendarService macroCalendarService,
            MarketPulseClient marketPulseClient,
            IndexFundPool indexFundPool,
            MarketValuationHistoryService valuationHistoryService,
            EtfPriceHistoryService etfPriceHistoryService,
            @Nullable EtfResearch etfResearch,
            @Nullable MarketFlowRepository marketFlowRepository,
            @Nullable PortfolioRepository portfolioRepository,
            @Nullable WatchlistRepository watchlistRepository,
            @Nullable AiClientService aiClientService,
            @Nullable PushChannelService pushChannelService,
            @Nullable PushDispatcher pushDispatcher,
            @Nullable UserMapper userMapper,
            Clock clock) {
        this(repository, newsRadarRepository, macroCalendarService, marketPulseClient, indexFundPool,
                valuationHistoryService, etfPriceHistoryService, etfResearch, marketFlowRepository,
                portfolioRepository, watchlistRepository, aiClientService, pushChannelService,
                pushDispatcher, userMapper, null, null, clock);
    }

    PreMarketEtfService(
            PreMarketEtfRepository repository,
            NewsRadarRepository newsRadarRepository,
            @Nullable MacroCalendarService macroCalendarService,
            MarketPulseClient marketPulseClient,
            IndexFundPool indexFundPool,
            MarketValuationHistoryService valuationHistoryService,
            EtfPriceHistoryService etfPriceHistoryService,
            @Nullable EtfResearch etfResearch,
            @Nullable MarketFlowRepository marketFlowRepository,
            @Nullable PortfolioRepository portfolioRepository,
            @Nullable WatchlistRepository watchlistRepository,
            @Nullable AiClientService aiClientService,
            @Nullable PushChannelService pushChannelService,
            @Nullable PushDispatcher pushDispatcher,
            @Nullable UserMapper userMapper,
            @Nullable MarketWatchPushSettingsService pushSettingsService,
            Clock clock) {
        this(repository, newsRadarRepository, macroCalendarService, marketPulseClient, indexFundPool,
                valuationHistoryService, etfPriceHistoryService, etfResearch, marketFlowRepository,
                portfolioRepository, watchlistRepository, aiClientService, pushChannelService,
                pushDispatcher, userMapper, pushSettingsService, null, clock);
    }

    PreMarketEtfService(
            PreMarketEtfRepository repository,
            NewsRadarRepository newsRadarRepository,
            @Nullable MacroCalendarService macroCalendarService,
            MarketPulseClient marketPulseClient,
            IndexFundPool indexFundPool,
            MarketValuationHistoryService valuationHistoryService,
            EtfPriceHistoryService etfPriceHistoryService,
            @Nullable EtfResearch etfResearch,
            @Nullable MarketFlowRepository marketFlowRepository,
            @Nullable PortfolioRepository portfolioRepository,
            @Nullable WatchlistRepository watchlistRepository,
            @Nullable AiClientService aiClientService,
            @Nullable PushChannelService pushChannelService,
            @Nullable PushDispatcher pushDispatcher,
            @Nullable UserMapper userMapper,
            @Nullable MarketWatchPushSettingsService pushSettingsService,
            @Nullable UsOvernightService usOvernightService,
            Clock clock) {
        this.repository = repository;
        this.newsRadarRepository = newsRadarRepository;
        this.macroCalendarService = macroCalendarService;
        this.marketPulseClient = marketPulseClient;
        this.indexFundPool = indexFundPool;
        this.valuationHistoryService = valuationHistoryService;
        this.etfPriceHistoryService = etfPriceHistoryService;
        this.etfResearch = etfResearch;
        this.marketFlowRepository = marketFlowRepository;
        this.portfolioRepository = portfolioRepository;
        this.watchlistRepository = watchlistRepository;
        this.aiClientService = aiClientService;
        this.pushChannelService = pushChannelService;
        this.pushDispatcher = pushDispatcher;
        this.userMapper = userMapper;
        this.pushSettingsService = pushSettingsService;
        this.usOvernightService = usOvernightService;
        this.clock = clock;
    }

    // =========================================================================
    // 1. 读侧（纯读库零外呼 + 动态叠加当前用户持仓/自选标识）
    // =========================================================================

    public PreMarketBriefingView getBriefing(@Nullable Long userId, @Nullable LocalDate date, boolean demoMode) {
        LocalDate today = LocalDate.now(clock);
        LocalDate effectiveDate = date != null ? date : today;
        List<PreMarketHistorySlot> history = listHistorySlots();
        PreMarketTrackStats trackStats = getTrackStats(30);

        Optional<BriefingRow> rowOpt = date != null
                ? repository.findByDate(effectiveDate)
                : repository.findByDate(today).or(repository::findLatest);

        if (rowOpt.isEmpty()) {
            if (demoMode) {
                return buildDemoBriefing(effectiveDate, history, trackStats);
            }
            OvernightWindow win = PreMarketEtfEngine.computeOvernightWindow(effectiveDate, LocalDateTime.now(clock));
            return new PreMarketBriefingView(
                    effectiveDate.toString(),
                    false,
                    null,
                    new OvernightSnapshot(win, List.of(), null, List.of()),
                    0, 0, 0, 0, 0,
                    List.of(),
                    List.of(),
                    null,
                    false,
                    false,
                    null,
                    false,
                    null,
                    history,
                    trackStats,
                    PreMarketEtfDTO.DISCLAIMER);
        }

        UserEtfMarkers markers = demoMode ? UserEtfMarkers.EMPTY : loadUserMarkers(userId);
        return toView(rowOpt.get(), markers, history, trackStats);
    }

    public PreMarketTrackStats getTrackStats(int lookbackDays) {
        int safeDays = Math.max(7, Math.min(90, lookbackDays));
        try {
            LocalDate from = LocalDate.now(clock).minusDays(safeDays);
            List<PickTrackItem> items = repository.findRecentTrackItems(from, 300);
            return PreMarketEtfEngine.aggregateTrackStats(safeDays, items);
        } catch (Exception e) {
            log.debug("读取盘前事后验证账本跳过: {}", e.getMessage());
            return PreMarketEtfEngine.aggregateTrackStats(safeDays, List.of());
        }
    }

    // =========================================================================
    // 2. 生成与归档全市场盘前 ETF 作战简报（不依赖用户是否持有持仓）
    // =========================================================================

    public PreMarketBriefingView generate(@Nullable Long userId, @Nullable LocalDate targetDate, boolean allowAi) {
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDate tradeDate = targetDate != null ? targetDate : now.toLocalDate();
        OvernightWindow window = PreMarketEtfEngine.computeOvernightWindow(tradeDate, now);

        // 1. 拉取隔夜窗口内五源/六源持久化降噪/精标资讯 [上一交易日 15:00, 今日开盘前]，并补读近 7 日高价值资讯用于多日赛道共振
        LocalDateTime winStart = LocalDateTime.parse(window.windowStart(), DT_FMT);
        LocalDateTime winEnd = LocalDateTime.parse(window.windowEnd(), DT_FMT);
        List<OvernightEventItem> events = loadOvernightEvents(winStart, winEnd, now, tradeDate);
        List<OvernightEventItem> recent7dEvents = loadRecent7dEvents(tradeDate.minusDays(7).atStartOfDay(), winEnd);

        // 2. 拉取全球隔夜外盘风向（美股/港股/A50期指/黄金/离岸人民币）
        Map<String, GlobalBenchmarkCard> globalMap = Map.of();
        try {
            globalMap = marketPulseClient.fetchGlobalBenchmarks();
        } catch (Exception e) {
            log.debug("盘前简报拉取全球隔夜外盘跳过: {}", e.getMessage());
        }
        List<GlobalBenchmarkCard> globals = new ArrayList<>();
        for (MarketPulseRuleEngine.GlobalSpec gs : MarketPulseRuleEngine.GLOBAL_BENCHMARKS) {
            GlobalBenchmarkCard card = globalMap.get(gs.symbol());
            if (card != null && card.price() != null) globals.add(card);
        }

        // 3. 零外呼读取昨日真实成交量、两融、南向与各 ETF 官方份额净申赎（来自 /market-flow）
        YesterdayFlowContext yesterdayFlow = loadYesterdayMarketFlow();
        Map<String, EtfFlowSummary> etfFlowMap = loadEtfShareFlows(tradeDate);

        // 4. 注入未来 24 小时重磅宏观财经日程（事前预警）
        List<CalendarAlertItem> todayCalendars = loadTodayMacroCalendars();

        // 5. 构建全市场主流 ETF 事实底座（1 次腾讯批量报价 + 本地估值/3年日线/资金流，零东财风险）
        List<EtfFactsInput> inputs = buildEtfFactsInputs(tradeDate, etfFlowMap);

        // 6. 执行纯函数盘前决策引擎（叠加近 7 日多日赛道共振 + 昨日 ETF 逆势资金吸筹）
        ComputedPreMarket computed = PreMarketEtfEngine.compute(
                tradeDate, window, events, recent7dEvents, globals, yesterdayFlow, todayCalendars, inputs);

        // 7. 调用 DeepSeek 生成盘前总策略（合规拦截 + 规则兜底）
        boolean aiGenerated = false;
        String summaryMd = null;
        if (allowAi && aiClientService != null) {
            try {
                String reply = aiClientService.chat(
                        List.of(
                                new AiMessage("system", PreMarketEtfEngine.buildAiSystemPrompt()),
                                new AiMessage("user", PreMarketEtfEngine.buildAiUserFactsPrompt(computed))),
                        0.3, 1500, 35_000);
                if (isUsableAiSummary(reply)) {
                    aiGenerated = true;
                    summaryMd = reply.trim();
                }
            } catch (Exception e) {
                log.warn("DeepSeek 生成盘前 ETF 作战总结失败，已自动降级规则版: {}", e.getMessage());
            }
        }
        if (summaryMd == null) {
            summaryMd = PreMarketEtfEngine.buildRuleSummaryMarkdown(computed);
        }

        // 8. 持久化盘前归档 + 写入事后验证账本（同步无侵入附带当日已冻结的美股隔夜 3-5 行摘要，不改现有评分）
        OvernightSnapshot snapshotToSave = computed.overnight();
        if (usOvernightService != null) {
            PreMarketUsOvernightExcerpt excerpt = usOvernightService.findPreMarketExcerpt(tradeDate).orElse(null);
            if (excerpt != null) {
                snapshotToSave = snapshotToSave.withUsOvernight(excerpt);
            }
        }
        BriefingRow row = new BriefingRow(
                tradeDate,
                winStart,
                winEnd,
                computed.marketSummary(),
                writeJson(snapshotToSave),
                writeJson(computed.headlineEvents()),
                writeJson(computed.etfDecisions()),
                summaryMd,
                aiGenerated,
                false,
                null,
                false,
                now);
        repository.upsertBriefing(row);
        invalidateHistorySlotsCache();
        recordPickTracks(tradeDate, computed.etfDecisions());

        UserEtfMarkers markers = loadUserMarkers(userId);
        return toView(repository.findByDate(tradeDate).orElse(row), markers, listHistorySlots(), getTrackStats(30));
    }

    /**
     * 仅供盘中作战简报只读对照使用：直接按交易日读取已归档的盘前决策列表，
     * 绝不返回 Demo 假数据，也不额外加载 365 天历史槽与胜率统计。
     */
    public List<PreMarketEtfDecision> findDecisionsByDate(LocalDate tradeDate) {
        if (tradeDate == null) return List.of();
        Optional<BriefingRow> rowOpt = repository.findByDate(tradeDate);
        if (rowOpt.isEmpty()) return List.of();
        return readJson(rowOpt.get().etfDecisionsJson(), new TypeReference<>() {}, List.of());
    }

    // =========================================================================
    // 3. P2-1：09:26 集合竞价防追高哨兵（仅针对今早进入共振/短线/长线榜的 ETF）
    // =========================================================================

    public AuctionCheckResponse runAuctionCheck(@Nullable LocalDate targetDate, boolean sendAlertPush) {
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDate today = now.toLocalDate();
        LocalDate tradeDate = targetDate != null ? targetDate : today;
        if (!tradeDate.equals(today)) {
            return new AuctionCheckResponse(
                    tradeDate.toString(), now.format(DT_FMT), 0, 0, 0, 0, List.of(),
                    "集合竞价防追高校验仅支持对当日（" + today + "）盘前简报执行，已保护历史归档不被今日实时行情覆写。");
        }
        Optional<BriefingRow> rowOpt = repository.findByDate(tradeDate);
        if (rowOpt.isEmpty()) {
            return new AuctionCheckResponse(
                    tradeDate.toString(), now.format(DT_FMT), 0, 0, 0, 0, List.of(),
                    "当日尚未生成盘前 ETF 简报，请先生成盘前简报后再执行集合竞价核验。");
        }
        BriefingRow row = rowOpt.get();
        List<PreMarketEtfDecision> decisions = readJson(row.etfDecisionsJson(), new TypeReference<>() {}, List.of());
        List<PreMarketEtfDecision> targets = decisions.stream()
                .filter(d -> PreMarketEtfDTO.HORIZON_RESONANCE.equals(d.horizon())
                        || PreMarketEtfDTO.HORIZON_SHORT.equals(d.horizon())
                        || PreMarketEtfDTO.HORIZON_LONG.equals(d.horizon()))
                .limit(12)
                .toList();
        if (targets.isEmpty()) {
            return new AuctionCheckResponse(
                    tradeDate.toString(), now.format(DT_FMT), 0, 0, 0, 0, List.of(),
                    "今日盘前简报无进入关注榜的 ETF，无需竞价防追高校验。");
        }

        List<String> symbols = new ArrayList<>();
        for (PreMarketEtfDecision d : targets) {
            String sym = MarketPulseRuleEngine.etfSymbolOf(d.code());
            if (sym != null) symbols.add(sym);
        }
        Map<String, RawQuote> liveQuotes = marketPulseClient.fetchQuotes(symbols, new ArrayList<>());

        Map<String, AuctionCheckView> checkByCode = new LinkedHashMap<>();
        int overheated = 0, warn = 0, rational = 0;
        List<PreMarketEtfDecision> checkedList = new ArrayList<>();

        for (PreMarketEtfDecision d : targets) {
            String sym = MarketPulseRuleEngine.etfSymbolOf(d.code());
            RawQuote q = sym == null ? null : liveQuotes.get(sym);
            BigDecimal prevClose = q != null && q.prevClose() != null && q.prevClose().signum() > 0
                    ? q.prevClose() : d.prevClose();
            BigDecimal openPrice = q == null ? null : (q.openPrice() != null ? q.openPrice() : q.price());
            BigDecimal prem = q != null ? q.premiumRatePct() : d.premiumRatePct();
            AuctionCheckView check = PreMarketEtfEngine.evaluateAuctionCheck(
                    now, prevClose, openPrice, prem, d.signal());
            checkByCode.put(d.code(), check);
            checkedList.add(d.withAuctionCheck(check));

            switch (check.verdictCode()) {
                case PreMarketEtfDTO.AUCTION_OVERHEATED -> overheated++;
                case PreMarketEtfDTO.AUCTION_GAP_WARN, PreMarketEtfDTO.AUCTION_GAP_DOWN -> warn++;
                default -> rational++;
            }
            try {
                repository.updateTrackAuction(
                        tradeDate, d.code(), check.openPrice(), check.gapPct(),
                        check.premiumRatePct(), check.verdictCode());
            } catch (Exception e) {
                log.debug("回写竞价核验到账本跳过 code={}: {}", d.code(), e.getMessage());
            }
        }

        // 将竞价结果回写至当日盘前简报快照
        List<PreMarketEtfDecision> updatedAll = new ArrayList<>(decisions.size());
        for (PreMarketEtfDecision d : decisions) {
            AuctionCheckView check = checkByCode.get(d.code());
            updatedAll.add(check == null ? d : d.withAuctionCheck(check));
        }
        repository.updateAuctionDecisions(tradeDate, writeJson(updatedAll), now);

        String summary = String.format("09:26 集合竞价防追高校验完成（共核验 %d 只）：理性开盘 %d 只，高开/低开提示 %d 只，大幅高开或高溢价预警 %d 只。",
                checkedList.size(), rational, warn, overheated);

        // 仅在出现「大幅高开透支 / 高溢价红灯」时发一条极简防追高预警，绝不日常刷屏
        if (sendAlertPush && overheated > 0) {
            dispatchAuctionOverheatAlert(tradeDate, now, checkedList, overheated);
        }

        return new AuctionCheckResponse(
                tradeDate.toString(), now.format(DT_FMT), checkedList.size(),
                overheated, warn, rational, List.copyOf(checkedList), summary);
    }

    // =========================================================================
    // 4. 推送（手动一键推送 + 08:40 定时自动推送，无持仓用户也可推送）
    // =========================================================================

    public PreMarketPushResponse pushNow(Long userId, @Nullable LocalDate date) {
        LocalDate tradeDate = date != null ? date : LocalDate.now(clock);
        PreMarketBriefingView view = getBriefing(userId, tradeDate, false);
        if (!view.available()) {
            view = generate(userId, tradeDate, true);
        }
        if (pushChannelService == null || pushDispatcher == null) {
            throw new IllegalStateException("推送分发服务未初始化");
        }
        List<PushChannel> targets = resolveChannelsForUser(userId);
        if (targets.isEmpty()) {
            throw new IllegalArgumentException("您尚未配置或启用任何推送渠道，请先前往「推送渠道」配置企业微信、飞书、钉钉或邮箱");
        }
        String title = PreMarketEtfEngine.buildPushTitle(view);
        String md = PreMarketEtfEngine.formatCompactPushMarkdown(view);
        LocalDateTime now = LocalDateTime.now(clock);
        Report virtualReport = buildVirtualReport(tradeDate, now, title, view.marketSummary(), md);

        int sent = 0, failed = 0;
        for (PushChannel ch : targets) {
            try {
                pushDispatcher.sendOne(ch, virtualReport);
                sent++;
            } catch (Exception e) {
                failed++;
                log.warn("手动推送盘前 ETF 简报失败 user={} channel={}: {}", userId, ch.getId(), e.getMessage());
            }
        }
        if (sent > 0) {
            repository.markPushed(tradeDate);
            recordUsOvernightPushTraceIfPresent(view);
        }
        return new PreMarketPushResponse(sent, failed, title, view.marketSummary(), md);
    }

    /** 交易日 08:40 定时生成全市场盘前 ETF 作战简报并向管理员及开启推送的用户 CAS 幂等推送。 */
    public int runScheduledPreMarket() {
        LocalDate today = LocalDate.now(clock);
        LocalDateTime now = LocalDateTime.now(clock);
        PreMarketBriefingView view = generate(null, today, true);
        if (pushChannelService == null || pushDispatcher == null) {
            return 0;
        }
        Set<Long> targetUsers = collectScheduledRecipientUserIds();
        if (targetUsers.isEmpty()) {
            log.info("交易日盘前 ETF 简报已归档（{}），当前无已配置推送渠道的接收账号", today);
            return 0;
        }
        String title = PreMarketEtfEngine.buildPushTitle(view);
        String md = PreMarketEtfEngine.formatCompactPushMarkdown(view);
        Report virtualReport = buildVirtualReport(today, now, title, view.marketSummary(), md);

        int pushedUsers = 0;
        for (Long uid : targetUsers) {
            if (pushSettingsService != null && !pushSettingsService.isPreMarketPushEnabled(uid)) {
                log.info("用户 {} 已手动关闭 08:40 盘前 ETF 作战简报定时推送，跳过外发", uid);
                continue;
            }
            try {
                List<PushChannel> channels = resolveChannelsForUser(uid);
                if (channels.isEmpty()) continue;
                Map<Long, Report> byChannel = new LinkedHashMap<>();
                for (PushChannel ch : channels) byChannel.put(ch.getId(), virtualReport);
                PushDispatcher.DispatchResult res = pushDispatcher.dispatchScheduledByChannel(
                        uid, byChannel, "pre_market_etf_briefing", today);
                if (res.ok() > 0) {
                    pushedUsers++;
                }
            } catch (Exception e) {
                log.warn("定时推送盘前 ETF 简报失败 user={}: {}", uid, e.getMessage());
            }
        }
        if (pushedUsers > 0) {
            repository.markPushed(today);
            recordUsOvernightPushTraceIfPresent(view);
        }
        return pushedUsers;
    }

    /**
     * 09:05 交易所官方 ETF 份额终值同步完成后静默刷新今日盘前归档中的资金流与逆势吸筹数据（绝不触发任何推送，零 DeepSeek 费用）。
     */
    public boolean refreshTodayFlowSilentlyIfArchived() {
        LocalDate today = LocalDate.now(clock);
        Optional<BriefingRow> existingOpt = repository.findByDate(today);
        if (existingOpt.isEmpty()) {
            return false;
        }
        BriefingRow existing = existingOpt.get();
        try {
            generate(null, today, false);
            // 若原归档已生成 AI 策略且原归档已推送，保留原有 AI 文案与推送标记避免覆盖回规则版
            if (existing.aiGenerated() && existing.summaryMarkdown() != null && !existing.summaryMarkdown().isBlank()) {
                repository.findByDate(today).ifPresent(fresh -> {
                    BriefingRow merged = new BriefingRow(
                            fresh.tradeDate(), fresh.windowStart(), fresh.windowEnd(),
                            fresh.marketSummary(), fresh.overnightSnapshotJson(),
                            fresh.headlineEventsJson(), fresh.etfDecisionsJson(),
                            existing.summaryMarkdown(), true,
                            existing.auctionChecked(), existing.auctionCheckedAt(),
                            existing.pushed(), fresh.generatedAt());
                    repository.upsertBriefing(merged);
                });
            }
            return true;
        } catch (Exception e) {
            log.debug("09:05 静默回补盘前官方 ETF 资金流跳过: {}", e.getMessage());
            return false;
        }
    }

    // =========================================================================
    // 5. P2-3：每日 15:35 零外呼盘后结算 T+0 / T+3 / T+5 事后验证账本
    // =========================================================================

    public int settleTrackRecords() {
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDate today = now.toLocalDate();
        LocalDate from = today.minusDays(35);
        List<TrackRow> pending = repository.findUnsettledTracks(from, today);
        if (pending.isEmpty()) return 0;

        Set<String> codes = new LinkedHashSet<>();
        for (TrackRow r : pending) codes.add(r.etfCode());
        Map<String, List<PricePositionCalculator.Bar>> seriesMap = loadLocalSeriesBatch(List.copyOf(codes), today);
        if (seriesMap.isEmpty()) return 0;

        int settled = 0;
        for (TrackRow r : pending) {
            List<PricePositionCalculator.Bar> bars = seriesMap.get(r.etfCode());
            if (bars == null || bars.size() < 2) continue;
            int idx = findIndexOnDate(bars, r.tradeDate());
            if (idx < 0) continue;

            BigDecimal t0Close = bars.get(idx).close();
            BigDecimal prevClose = r.prevClose() != null && r.prevClose().signum() > 0
                    ? r.prevClose()
                    : (idx > 0 ? bars.get(idx - 1).close() : null);

            BigDecimal t0Ret = pctChange(prevClose, t0Close);
            BigDecimal t0Intraday = pctChange(r.auctionOpenPrice(), t0Close);
            BigDecimal t3Ret = (idx + 3 < bars.size()) ? pctChange(prevClose, bars.get(idx + 3).close()) : null;
            BigDecimal t5Ret = (idx + 5 < bars.size()) ? pctChange(prevClose, bars.get(idx + 5).close()) : null;

            if (t0Ret != null || t3Ret != null || t5Ret != null) {
                repository.updateTrackSettlement(r.tradeDate(), r.etfCode(), t0Ret, t0Intraday, t3Ret, t5Ret, now);
                settled++;
            }
        }
        return settled;
    }

    // =========================================================================
    // 内部数据汇聚辅助方法（零东财风险）
    // =========================================================================

    private List<OvernightEventItem> loadOvernightEvents(
            LocalDateTime winStart, LocalDateTime winEnd, LocalDateTime now, LocalDate tradeDate) {
        if (newsRadarRepository == null) return List.of();
        try {
            List<StoredNewsRow> rows = newsRadarRepository.queryPublishedBetween(winStart, winEnd, 150);
            // 若在盘中/盘后手工回放测试且严苛 09:25 窗口尚未有数据，优雅扩至当日当前时刻，避免首日空窗
            if ((rows == null || rows.isEmpty()) && tradeDate.equals(now.toLocalDate()) && now.isAfter(winEnd)) {
                rows = newsRadarRepository.queryPublishedBetween(winStart, now, 120);
            }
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
            log.warn("读取隔夜五源资讯失败: {}", e.getMessage());
            return List.of();
        }
    }

    private List<OvernightEventItem> loadRecent7dEvents(LocalDateTime from, LocalDateTime to) {
        if (newsRadarRepository == null) return List.of();
        try {
            List<StoredNewsRow> rows = newsRadarRepository.queryPublishedBetween(from, to, 350);
            if (rows == null || rows.isEmpty()) return List.of();
            List<OvernightEventItem> out = new ArrayList<>();
            for (StoredNewsRow r : rows) {
                AnalyzedNews n = r.news();
                if (n == null || NewsRadarRuleEngine.isHardNoise(n.title(), n.content())) continue;
                boolean highVal = NewsRadarDTO.TIER_L1.equals(n.tier())
                        || NewsRadarDTO.TIER_L2.equals(n.tier())
                        || n.importanceScore() >= 58
                        || NewsRadarRuleEngine.hasWatchKeywordTag(n.rawTags());
                if (!highVal) continue;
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
            log.debug("读取近 7 日多日赛道共振资讯跳过: {}", e.getMessage());
            return List.of();
        }
    }

    private YesterdayFlowContext loadYesterdayMarketFlow() {
        if (marketFlowRepository == null) return null;
        try {
            List<MarketFlowRow> rows = marketFlowRepository.findRecentMarketDays(250);
            if (rows == null || rows.isEmpty()) return null;
            MarketFlowRow latest = rows.get(rows.size() - 1);
            BigDecimal totalYi = toYi(latest.totalAmount());
            BigDecimal pct1Y = null;
            if (latest.totalAmount() != null && rows.size() >= 20) {
                long lessOrEq = rows.stream()
                        .filter(r -> r.totalAmount() != null && r.totalAmount().compareTo(latest.totalAmount()) <= 0)
                        .count();
                long totalValid = rows.stream().filter(r -> r.totalAmount() != null).count();
                if (totalValid > 0) {
                    pct1Y = BigDecimal.valueOf(lessOrEq * 100.0 / totalValid).setScale(0, RoundingMode.HALF_UP);
                }
            }
            BigDecimal sbYi = toYi(latest.southboundNetInflow());
            BigDecimal marginYi = toYi(latest.marginNetBuy());

            StringBuilder note = new StringBuilder();
            note.append(latest.tradeDate()).append(" ");
            if (totalYi != null) {
                note.append("两市成交 ").append(totalYi.setScale(0, RoundingMode.HALF_UP)).append("亿");
                if (pct1Y != null) note.append("（1年分位 ").append(pct1Y.toPlainString()).append("%）");
            }
            if (sbYi != null) {
                if (note.length() > 12) note.append(" · ");
                note.append("南向 ").append(signedYiText(sbYi, "亿港元"));
            }
            if (marginYi != null) {
                if (note.length() > 12) note.append(" · ");
                note.append("融资净买 ").append(signedYiText(marginYi, "亿"));
            }
            return new YesterdayFlowContext(
                    latest.tradeDate() == null ? null : latest.tradeDate().toString(),
                    totalYi, pct1Y, sbYi, marginYi, note.toString());
        } catch (Exception e) {
            log.debug("盘前简报读取昨日资金流账本跳过: {}", e.getMessage());
            return null;
        }
    }

    private record EtfFlowSummary(BigDecimal net1dYi, BigDecimal net5dYi) {}

    private Map<String, EtfFlowSummary> loadEtfShareFlows(LocalDate tradeDate) {
        if (marketFlowRepository == null) return Map.of();
        try {
            List<EtfShareFlowRow> rows = marketFlowRepository.findEtfShareFlowsSince(tradeDate.minusDays(14));
            if (rows == null || rows.isEmpty()) return Map.of();
            Map<String, List<EtfShareFlowRow>> grouped = new HashMap<>();
            for (EtfShareFlowRow r : rows) {
                if (r.etfCode() != null && r.estNetFlow() != null) {
                    grouped.computeIfAbsent(r.etfCode(), k -> new ArrayList<>()).add(r);
                }
            }
            Map<String, EtfFlowSummary> out = new HashMap<>();
            for (Map.Entry<String, List<EtfShareFlowRow>> e : grouped.entrySet()) {
                List<EtfShareFlowRow> list = e.getValue();
                if (list.isEmpty()) continue;
                EtfShareFlowRow latest = list.get(list.size() - 1);
                BigDecimal flow1d = toYi(latest.estNetFlow());
                BigDecimal sum5 = BigDecimal.ZERO;
                int start = Math.max(0, list.size() - 5);
                for (int i = start; i < list.size(); i++) {
                    sum5 = sum5.add(list.get(i).estNetFlow());
                }
                BigDecimal flow5d = toYi(sum5);
                out.put(e.getKey(), new EtfFlowSummary(flow1d, flow5d));
            }
            return out;
        } catch (Exception e) {
            log.debug("盘前简报读取 ETF 官方份额净申赎跳过: {}", e.getMessage());
            return Map.of();
        }
    }

    private List<CalendarAlertItem> loadTodayMacroCalendars() {
        if (macroCalendarService == null) return List.of();
        try {
            MacroCalendarResponse cal = macroCalendarService.upcomingEvents(1, Map.of());
            if (cal == null || cal.events() == null) return List.of();
            List<CalendarAlertItem> out = new ArrayList<>();
            for (MacroCalendarEvent ev : cal.events()) {
                if (ev.importance() < 3) continue;
                out.add(new CalendarAlertItem(
                        ev.id(), ev.eventTime(), ev.countdownLabel(), ev.country(),
                        ev.title(), ev.importance(), ev.forecast(),
                        ev.affectedCodes() == null ? List.of() : ev.affectedCodes(),
                        ev.affectedNames() == null ? List.of() : ev.affectedNames()));
                if (out.size() >= 6) break;
            }
            return out;
        } catch (Exception e) {
            log.debug("盘前简报读取今日财经日历跳过: {}", e.getMessage());
            return List.of();
        }
    }

    private List<EtfFactsInput> buildEtfFactsInputs(LocalDate tradeDate, Map<String, EtfFlowSummary> etfFlowMap) {
        List<TargetSpec> catalog = PreMarketEtfEngine.canonicalEtfCatalog();
        List<String> symbols = new ArrayList<>(catalog.size());
        List<String> etfCodes = new ArrayList<>(catalog.size());
        List<MarketValuationHistoryService.Key> valKeys = new ArrayList<>();

        for (TargetSpec spec : catalog) {
            etfCodes.add(spec.code());
            String sym = MarketPulseRuleEngine.etfSymbolOf(spec.code());
            if (sym != null) symbols.add(sym);
            IndexFundPool.Fund fund = resolvePoolFund(spec);
            if (fund != null && fund.hasValuation() && fund.percentileMethod() != null) {
                valKeys.add(new MarketValuationHistoryService.Key(fund.indexCode(), fund.percentileMethod()));
            }
        }

        // 1. 单次腾讯批量报价（30 只 ETF 一次完成，含昨收/涨跌/实时 IOPV 溢价率）
        Map<String, RawQuote> quotes = Map.of();
        try {
            quotes = marketPulseClient.fetchQuotes(symbols, new ArrayList<>());
        } catch (Exception e) {
            log.debug("盘前简报批量报价降级: {}", e.getMessage());
        }

        // 2. 零外呼批量读本地指数 PE 分位
        Map<String, MarketValuationHistory> valMap = Map.of();
        if (!valKeys.isEmpty() && valuationHistoryService != null) {
            try {
                valMap = valuationHistoryService.latestForIndices(valKeys);
            } catch (Exception ignored) {
                // optional
            }
        }

        // 3. 零外呼批量读本地 3 年前复权日线（供 1 年价位、MA20/MA60 趋势与 3 年 CAGR 反夕阳校验）
        Map<String, List<PricePositionCalculator.Bar>> seriesMap = loadLocalSeriesBatch(etfCodes, tradeDate);

        List<EtfFactsInput> out = new ArrayList<>(catalog.size());
        for (TargetSpec spec : catalog) {
            String sym = MarketPulseRuleEngine.etfSymbolOf(spec.code());
            RawQuote q = sym == null ? null : quotes.get(sym);
            IndexFundPool.Fund fund = resolvePoolFund(spec);
            MarketValuationHistory mv = (fund != null && fund.indexCode() != null) ? valMap.get(fund.indexCode()) : null;

            List<PricePositionCalculator.Bar> bars = seriesMap.get(spec.code());
            BigDecimal pricePct1Y = null;
            String trendKey = "UNKNOWN";
            BigDecimal cagr3Y = null;

            if (bars != null && bars.size() >= 20) {
                List<PricePositionCalculator.Bar> last1Y = bars.size() > 260
                        ? bars.subList(bars.size() - 260, bars.size()) : bars;
                PricePosition pp = PricePositionCalculator.compute(last1Y);
                if (pp != null && pp.isAvailable()) {
                    pricePct1Y = pp.getPricePercentile();
                }
                if (bars.size() >= 60) {
                    BigDecimal last = q != null && q.price() != null ? q.price() : bars.get(bars.size() - 1).close();
                    BigDecimal ma20 = avgClose(bars, 20);
                    BigDecimal ma60 = avgClose(bars, 60);
                    if (last != null && ma20 != null && ma60 != null) {
                        if (last.compareTo(ma20) >= 0 && ma20.compareTo(ma60) >= 0) trendKey = "UP";
                        else if (last.compareTo(ma20) < 0 && ma20.compareTo(ma60) < 0) trendKey = "DOWN";
                        else trendKey = "SIDEWAYS";
                    }
                }
                cagr3Y = computeCagr3Y(bars);
            }

            // 官方份额净申赎同时兼容姐妹别名代码
            EtfFlowSummary flow = resolveFlow(etfFlowMap, spec);
            // 交易日 09:20 之后（盘中/盘后）重算盘前简报时，q.price() 已经是今日现价，必须优先取 q.prevClose() 作为昨收基准
            LocalDateTime nowTs = LocalDateTime.now(clock);
            boolean afterOpen = ChinaTradingCalendar.isTradingDay(nowTs.toLocalDate())
                    && !nowTs.toLocalTime().isBefore(LocalTime.of(9, 20));
            BigDecimal prevClose;
            if (afterOpen && q != null && q.prevClose() != null && q.prevClose().signum() > 0) {
                prevClose = q.prevClose();
            } else if (q != null && q.price() != null && q.price().signum() > 0) {
                prevClose = q.price();
            } else {
                prevClose = (bars != null && !bars.isEmpty() ? bars.get(bars.size() - 1).close() : null);
            }

            out.add(new EtfFactsInput(
                    spec.code(),
                    spec.name(),
                    spec.groupKey(),
                    spec.groupLabel(),
                    PreMarketEtfEngine.QDII_CODES.contains(spec.code()),
                    false,
                    false,
                    prevClose,
                    q != null ? q.pctChange() : null,
                    q != null ? q.premiumRatePct() : null,
                    mv != null ? mv.getPeTtm() : null,
                    mv != null ? mv.getPePercentile() : null,
                    pricePct1Y,
                    trendKey,
                    cagr3Y,
                    flow != null ? flow.net1dYi() : null,
                    flow != null ? flow.net5dYi() : null));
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

    private static EtfFlowSummary resolveFlow(Map<String, EtfFlowSummary> map, TargetSpec spec) {
        if (map == null || map.isEmpty()) return null;
        EtfFlowSummary direct = map.get(spec.code());
        if (direct != null) return direct;
        for (String alias : spec.aliasCodes()) {
            EtfFlowSummary f = map.get(alias);
            if (f != null) return f;
        }
        return null;
    }

    private Map<String, List<PricePositionCalculator.Bar>> loadLocalSeriesBatch(List<String> codes, LocalDate today) {
        Map<String, List<PricePositionCalculator.Bar>> out = new HashMap<>();
        if (codes == null || codes.isEmpty()) return out;
        LocalDate from = today.minusDays(1150);

        if (etfResearch != null) {
            try {
                out.putAll(etfResearch.warehouseEtfBars(codes, from, 800));
            } catch (Exception e) {
                log.debug("盘前读取仓库 ETF 日线跳过: {}", e.getMessage());
            }
        }
        if (etfPriceHistoryService != null) {
            List<String> missing = codes.stream()
                    .filter(c -> !out.containsKey(c) || out.get(c).size() < 60)
                    .toList();
            if (!missing.isEmpty()) {
                try {
                    Map<String, List<EtfPriceSeriesSelector.Point>> grouped = new HashMap<>();
                    for (EtfPriceHistory h : etfPriceHistoryService.latestBatch(missing, from, EtfPriceHistoryService.QFQ)) {
                        if (h.getFundCode() == null || h.getTradeDate() == null || h.getClose() == null) continue;
                        grouped.computeIfAbsent(h.getFundCode(), k -> new ArrayList<>())
                                .add(new EtfPriceSeriesSelector.Point(
                                        h.getTradeDate(), h.getClose(), h.getSource(), h.getAdjustmentType()));
                    }
                    grouped.forEach((code, pts) -> {
                        List<PricePositionCalculator.Bar> selected = EtfPriceSeriesSelector.select(pts, 800);
                        if (!selected.isEmpty() && (!out.containsKey(code) || selected.size() > out.get(code).size())) {
                            out.put(code, selected);
                        }
                    });
                } catch (Exception e) {
                    log.debug("盘前读取 etf_price_history 跳过: {}", e.getMessage());
                }
            }
        }
        return out;
    }

    private void recordPickTracks(LocalDate tradeDate, List<PreMarketEtfDecision> decisions) {
        for (PreMarketEtfDecision d : decisions) {
            if (PreMarketEtfDTO.HORIZON_WATCH.equals(d.horizon())) continue;
            try {
                repository.upsertTrack(new TrackRow(
                        tradeDate, d.code(), d.name(), d.horizon(), d.entryAction(), d.signal(),
                        d.prevClose(), null, null, null, null, null, null, null, null, null));
            } catch (Exception e) {
                log.debug("写入盘前事后验证账本跳过 code={}: {}", d.code(), e.getMessage());
            }
        }
    }

    private void dispatchAuctionOverheatAlert(
            LocalDate tradeDate, LocalDateTime now, List<PreMarketEtfDecision> checked, int overheatedCount) {
        if (pushChannelService == null || pushDispatcher == null) return;
        StringBuilder md = new StringBuilder();
        md.append("### ").append(tradeDate).append(" 09:26 集合竞价防追高哨兵\n\n");
        md.append("> 今早盘前看好的 ETF 中有 **").append(overheatedCount).append(" 只**出现集合竞价大幅高开或高溢价，严防开盘追高被套：\n\n");
        for (PreMarketEtfDecision d : checked) {
            AuctionCheckView a = d.auctionCheck();
            if (a == null) continue;
            if (PreMarketEtfDTO.AUCTION_OVERHEATED.equals(a.verdictCode())
                    || PreMarketEtfDTO.AUCTION_GAP_WARN.equals(a.verdictCode())) {
                md.append("- **").append(d.name()).append("(").append(d.code()).append(")**：")
                        .append(a.verdictLabel()).append("（").append(a.advice()).append("）\n");
            }
        }
        md.append("\n> ").append(PreMarketEtfDTO.DISCLAIMER);

        String title = "⚠️【09:26 集合竞价防追高】" + tradeDate + " · " + overheatedCount + "只利好ETF竞价透支";
        Report r = buildVirtualReport(tradeDate, now, title, "集合竞价高开/高溢价风控提醒", md.toString());
        for (Long uid : collectScheduledRecipientUserIds()) {
            if (pushSettingsService != null && !pushSettingsService.isAuctionAlertPushEnabled(uid)) {
                log.info("用户 {} 已手动关闭 09:26 集合竞价防追高预警推送，跳过外发", uid);
                continue;
            }
            try {
                List<PushChannel> channels = resolveChannelsForUser(uid);
                if (channels.isEmpty()) continue;
                Map<Long, Report> byCh = new LinkedHashMap<>();
                for (PushChannel ch : channels) byCh.put(ch.getId(), r);
                pushDispatcher.dispatchScheduledByChannel(uid, byCh, "pre_market_auction_alert", tradeDate);
            } catch (Exception e) {
                log.debug("推送集合竞价防追高预警跳过 user={}: {}", uid, e.getMessage());
            }
        }
    }

    private Set<Long> collectScheduledRecipientUserIds() {
        Set<Long> ids = new LinkedHashSet<>();
        if (portfolioRepository != null) {
            try {
                for (AccountRow acc : portfolioRepository.findPushEnabledAccounts()) {
                    if (acc.userId() != null) ids.add(acc.userId());
                }
            } catch (Exception ignored) {
                // optional
            }
        }
        if (userMapper != null) {
            try {
                List<User> admins = userMapper.selectList(new LambdaQueryWrapper<User>()
                        .eq(User::getRole, "ADMIN")
                        .eq(User::getEnabled, true));
                for (User u : admins) {
                    if (u.getId() != null && !User.ACCOUNT_DEMO.equals(u.getAccountType())) {
                        ids.add(u.getId());
                    }
                }
            } catch (Exception ignored) {
                // optional
            }
        }
        return ids;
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

    private record UserEtfMarkers(Set<String> heldCanonical, Set<String> watchedCanonical) {
        static final UserEtfMarkers EMPTY = new UserEtfMarkers(Set.of(), Set.of());
    }

    private void recordUsOvernightPushTraceIfPresent(PreMarketBriefingView view) {
        if (usOvernightService == null || view == null || view.overnight() == null
                || view.overnight().usOvernight() == null) {
            return;
        }
        PreMarketUsOvernightExcerpt ex = view.overnight().usOvernight();
        if (ex.briefingId() != null && ex.summaryLines() != null && !ex.summaryLines().isEmpty()) {
            usOvernightService.recordPreMarketPushTrace(ex.briefingId(), String.join("\n", ex.summaryLines()));
        }
    }

    private UserEtfMarkers loadUserMarkers(@Nullable Long userId) {
        if (userId == null || userId <= 0) return UserEtfMarkers.EMPTY;
        Set<String> held = new LinkedHashSet<>();
        Set<String> watched = new LinkedHashSet<>();
        if (portfolioRepository != null) {
            try {
                for (HoldingRow h : portfolioRepository.listHoldings(userId)) {
                    if (h.shares() <= 0) continue;
                    held.add(h.rawCode());
                    String canon = NewsRadarRuleEngine.canonicalTargetCode(h.rawCode(), h.name());
                    if (canon != null) held.add(canon);
                }
            } catch (Exception ignored) {
                // optional
            }
        }
        if (watchlistRepository != null) {
            try {
                for (WatchlistRow w : watchlistRepository.listByUser(userId)) {
                    watched.add(w.rawCode());
                    String canon = NewsRadarRuleEngine.canonicalTargetCode(w.rawCode(), w.name());
                    if (canon != null) watched.add(canon);
                }
            } catch (Exception ignored) {
                // optional
            }
        }
        return new UserEtfMarkers(held, watched);
    }

    private volatile List<PreMarketHistorySlot> historySlotsCache;
    private volatile long historySlotsCachedAtMs;

    private void invalidateHistorySlotsCache() {
        historySlotsCache = null;
        historySlotsCachedAtMs = 0L;
    }

    private List<PreMarketHistorySlot> listHistorySlots() {
        long nowMs = System.currentTimeMillis();
        List<PreMarketHistorySlot> hit = historySlotsCache;
        if (hit != null && nowMs - historySlotsCachedAtMs < 60_000L) {
            return hit;
        }
        try {
            List<PreMarketHistorySlot> computed = repository.listRecent(365).stream().map(r -> {
                List<PreMarketEtfDecision> ds = readJson(r.etfDecisionsJson(), new TypeReference<>() {}, List.of());
                int res = 0, s = 0, l = 0, av = 0;
                for (PreMarketEtfDecision d : ds) {
                    switch (d.horizon()) {
                        case PreMarketEtfDTO.HORIZON_RESONANCE -> res++;
                        case PreMarketEtfDTO.HORIZON_SHORT -> s++;
                        case PreMarketEtfDTO.HORIZON_LONG -> l++;
                        case PreMarketEtfDTO.HORIZON_AVOID -> av++;
                        default -> { /* skip */ }
                    }
                }
                return new PreMarketHistorySlot(
                        r.tradeDate().toString(), r.aiGenerated(), r.auctionChecked(), r.pushed(),
                        r.generatedAt() == null ? null : r.generatedAt().format(DT_FMT),
                        res, s, l, av);
            }).toList();
            historySlotsCache = computed;
            historySlotsCachedAtMs = nowMs;
            return computed;
        } catch (Exception e) {
            return hit != null ? hit : List.of();
        }
    }

    private PreMarketBriefingView toView(
            BriefingRow r,
            UserEtfMarkers markers,
            List<PreMarketHistorySlot> history,
            PreMarketTrackStats trackStats) {
        OvernightSnapshot overnight = readJson(r.overnightSnapshotJson(), new TypeReference<>() {}, null);
        if (overnight == null) {
            OvernightWindow w = new OvernightWindow(
                    r.windowStart().toLocalDate().toString(),
                    r.windowStart().format(DT_FMT),
                    r.windowEnd().format(DT_FMT),
                    r.windowStart().format(DT_FMT) + " → " + r.windowEnd().format(DT_FMT));
            overnight = new OvernightSnapshot(w, List.of(), null, List.of());
        }
        List<OvernightEventItem> events = readJson(r.headlineEventsJson(), new TypeReference<>() {}, List.of());
        List<PreMarketEtfDecision> rawDecisions = readJson(r.etfDecisionsJson(), new TypeReference<>() {}, List.of());
        List<PreMarketEtfDecision> decisions = rawDecisions.stream()
                .map(d -> d.withUserFlags(
                        markers.heldCanonical().contains(d.code()),
                        markers.watchedCanonical().contains(d.code())))
                .toList();

        int res = 0, shortCnt = 0, longCnt = 0, avoid = 0, bull = 0;
        for (PreMarketEtfDecision d : decisions) {
            if (MarketPulseDTO.SIGNAL_BULLISH.equals(d.signal())) bull++;
            switch (d.horizon()) {
                case PreMarketEtfDTO.HORIZON_RESONANCE -> res++;
                case PreMarketEtfDTO.HORIZON_SHORT -> shortCnt++;
                case PreMarketEtfDTO.HORIZON_LONG -> longCnt++;
                case PreMarketEtfDTO.HORIZON_AVOID -> avoid++;
                default -> { /* skip */ }
            }
        }
        return new PreMarketBriefingView(
                r.tradeDate().toString(),
                true,
                r.marketSummary(),
                overnight,
                res, shortCnt, longCnt, avoid, bull,
                events,
                decisions,
                r.summaryMarkdown(),
                r.aiGenerated(),
                r.auctionChecked(),
                r.auctionCheckedAt() == null ? null : r.auctionCheckedAt().format(DT_FMT),
                r.pushed(),
                r.generatedAt() == null ? null : r.generatedAt().format(DT_FMT),
                history,
                trackStats,
                PreMarketEtfDTO.DISCLAIMER);
    }

    private PreMarketBriefingView buildDemoBriefing(
            LocalDate tradeDate, List<PreMarketHistorySlot> history, PreMarketTrackStats trackStats) {
        LocalDateTime now = LocalDateTime.now(clock);
        OvernightWindow win = PreMarketEtfEngine.computeOvernightWindow(tradeDate, now);
        List<OvernightEventItem> demoEvents = List.of(
                new OvernightEventItem("DEMO-PM-1", "工信部联合多部门印发国产算力基础设施行动方案，扩大智算中心采购规模",
                        "人民财讯·多源", List.of("人民财讯", "新浪财经"), win.windowStart(),
                        NewsRadarDTO.TIER_L1, "L1 重磅政策", 88, NewsRadarDTO.POLARITY_BULLISH, "利好",
                        true, "明确算力基建采购增量，直接利好半导体与人工智能 ETF", null,
                        List.of(
                                new NewsRadarDTO.ImpactTarget("512480", "半导体ETF", "科技成长", "BULLISH", "利好", "算力芯片国产采购预期升温", 92),
                                new NewsRadarDTO.ImpactTarget("515070", "人工智能ETF", "科技成长", "BULLISH", "利好", "智算中心资本开支提速", 90)
                        )),
                new OvernightEventItem("DEMO-PM-2", "国际现货黄金隔夜回调，美元指数短线走强压制贵金属",
                        "华尔街见闻", List.of("华尔街见闻"), win.windowEnd(),
                        NewsRadarDTO.TIER_L2, "L2 行业与数据", 66, NewsRadarDTO.POLARITY_BEARISH, "利空",
                        false, null, null,
                        List.of(new NewsRadarDTO.ImpactTarget("518880", "黄金ETF", "黄金与海外", "BEARISH", "利空", "强美元压制黄金定价", 86)))
        );
        List<EtfFactsInput> demoInputs = List.of(
                new EtfFactsInput("512480", "半导体ETF", "tech", "科技成长", false, false, false,
                        new BigDecimal("1.025"), new BigDecimal("0.45"), new BigDecimal("0.06"),
                        new BigDecimal("42.5"), new BigDecimal("31.0"), new BigDecimal("34.0"),
                        "UP", new BigDecimal("8.5"), new BigDecimal("2.4"), new BigDecimal("6.8")),
                new EtfFactsInput("510300", "沪深300ETF", "broad", "核心宽基", false, false, false,
                        new BigDecimal("3.980"), new BigDecimal("-0.20"), new BigDecimal("0.02"),
                        new BigDecimal("12.1"), new BigDecimal("28.0"), new BigDecimal("30.0"),
                        "SIDEWAYS", new BigDecimal("3.2"), new BigDecimal("4.1"), new BigDecimal("9.2")),
                new EtfFactsInput("513100", "纳指ETF", "overseas_gold", "黄金与海外", true, false, false,
                        new BigDecimal("1.820"), new BigDecimal("0.95"), new BigDecimal("3.65"),
                        new BigDecimal("31.2"), new BigDecimal("68.0"), new BigDecimal("72.0"),
                        "UP", new BigDecimal("19.5"), new BigDecimal("0.6"), new BigDecimal("2.1")),
                new EtfFactsInput("518880", "黄金ETF", "overseas_gold", "黄金与海外", false, false, false,
                        new BigDecimal("6.120"), new BigDecimal("-0.35"), new BigDecimal("0.04"),
                        null, null, new BigDecimal("64.0"),
                        "SIDEWAYS", new BigDecimal("14.2"), new BigDecimal("-1.5"), new BigDecimal("-3.2"))
        );
        ComputedPreMarket computed = PreMarketEtfEngine.compute(
                tradeDate, win, demoEvents, List.of(), null, List.of(), demoInputs);
        String md = PreMarketEtfEngine.buildRuleSummaryMarkdown(computed);
        return new PreMarketBriefingView(
                tradeDate.toString(), true, computed.marketSummary(), computed.overnight(),
                computed.resonanceCount(), computed.shortTermCount(), computed.longTermCount(),
                computed.avoidCount(), computed.bullishCount(),
                computed.headlineEvents(), computed.etfDecisions(), md, false, false, null, false,
                now.format(DT_FMT), history, trackStats, PreMarketEtfDTO.DISCLAIMER);
    }

    private static Report buildVirtualReport(
            LocalDate tradeDate, LocalDateTime now, String title, String summary, String md) {
        Report r = new Report();
        r.setId(0L);
        r.setEdition("pre_market_etf_briefing");
        r.setReportDate(tradeDate);
        r.setDisplayTime(now.toLocalTime().withSecond(0).withNano(0));
        r.setTitle(title);
        r.setSummary(summary);
        r.setContent(md);
        r.setCreatedAt(now);
        return r;
    }

    private static BigDecimal avgClose(List<PricePositionCalculator.Bar> bars, int n) {
        if (bars.size() < n) return null;
        BigDecimal sum = BigDecimal.ZERO;
        for (int i = bars.size() - n; i < bars.size(); i++) {
            sum = sum.add(bars.get(i).close());
        }
        return sum.divide(BigDecimal.valueOf(n), 4, RoundingMode.HALF_UP);
    }

    private static BigDecimal computeCagr3Y(List<PricePositionCalculator.Bar> bars) {
        if (bars == null || bars.size() < 500) return null;
        int lookback = Math.min(bars.size() - 1, 725);
        BigDecimal start = bars.get(bars.size() - 1 - lookback).close();
        BigDecimal end = bars.get(bars.size() - 1).close();
        if (start == null || end == null || start.signum() <= 0 || end.signum() <= 0) return null;
        double years = lookback / 242.0;
        if (years < 1.8) return null;
        double cagr = (Math.pow(end.doubleValue() / start.doubleValue(), 1.0 / years) - 1.0) * 100.0;
        if (!Double.isFinite(cagr)) return null;
        return BigDecimal.valueOf(cagr).setScale(1, RoundingMode.HALF_UP);
    }

    private static int findIndexOnDate(List<PricePositionCalculator.Bar> bars, LocalDate date) {
        for (int i = 0; i < bars.size(); i++) {
            if (date.equals(bars.get(i).date())) return i;
        }
        return -1;
    }

    private static BigDecimal pctChange(BigDecimal base, BigDecimal target) {
        if (base == null || target == null || base.signum() <= 0) return null;
        return target.subtract(base)
                .multiply(BigDecimal.valueOf(100))
                .divide(base, 2, RoundingMode.HALF_UP);
    }

    private static BigDecimal toYi(BigDecimal yuan) {
        if (yuan == null) return null;
        return yuan.divide(YI, 2, RoundingMode.HALF_UP);
    }

    private static String signedYiText(BigDecimal v, String unit) {
        BigDecimal s = v.setScale(1, RoundingMode.HALF_UP);
        return (s.signum() > 0 ? "+" : "") + s.toPlainString() + unit;
    }

    private static boolean isUsableAiSummary(String reply) {
        if (AiClientService.isErrorReply(reply)) return false;
        String trimmed = reply.trim();
        return trimmed.length() >= 80 && !PreMarketEtfEngine.containsBannedWord(trimmed);
    }

    private static String writeJson(Object obj) {
        try {
            return MAPPER.writeValueAsString(obj);
        } catch (Exception e) {
            return "[]";
        }
    }

    private static <T> T readJson(String json, TypeReference<T> type, T fallback) {
        if (json == null || json.isBlank()) return fallback;
        try {
            T val = MAPPER.readValue(json, type);
            return val == null ? fallback : val;
        } catch (Exception e) {
            return fallback;
        }
    }
}

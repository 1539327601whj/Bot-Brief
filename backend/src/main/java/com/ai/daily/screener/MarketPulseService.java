package com.ai.daily.screener;

import com.ai.daily.entity.EtfPriceHistory;
import com.ai.daily.entity.MarketValuationHistory;
import com.ai.daily.marketflow.MarketFlowDTO.MarketFlowRow;
import com.ai.daily.marketflow.MarketFlowDTO.VolumeQualityDay;
import com.ai.daily.marketflow.MarketFlowDTO.VolumeQualityOverview;
import com.ai.daily.marketflow.MarketFlowRepository;
import com.ai.daily.marketflow.MarketFlowRules;
import com.ai.daily.marketflow.VolumeQualityRules;
import com.ai.daily.newsradar.NewsRadarDTO;
import com.ai.daily.newsradar.NewsRadarRepository;
import com.ai.daily.newsradar.NewsRadarRuleEngine;
import com.ai.daily.screener.MarketPulseDTO.ArchiveOutcome;
import com.ai.daily.screener.MarketPulseDTO.EtfPulseCard;
import com.ai.daily.screener.MarketPulseDTO.GlobalBenchmarkCard;
import com.ai.daily.screener.MarketPulseDTO.IndexCard;
import com.ai.daily.screener.MarketPulseDTO.MarketOverview;
import com.ai.daily.screener.MarketPulseDTO.PremiumRiskView;
import com.ai.daily.screener.MarketPulseDTO.PulseNewsItem;
import com.ai.daily.screener.MarketPulseDTO.PulseSnapshot;
import com.ai.daily.screener.MarketPulseDTO.ReportPreviewView;
import com.ai.daily.screener.MarketPulseDTO.SentinelStatusView;
import com.ai.daily.screener.MarketPulseDTO.SignalTrackRecordView;
import com.ai.daily.screener.MarketPulseDTO.ValuationQuadrantView;
import com.ai.daily.screener.MarketPulseRuleEngine.AiEnhancement;
import com.ai.daily.screener.MarketPulseRuleEngine.AiEtfOpinion;
import com.ai.daily.screener.MarketPulseRuleEngine.EtfSpec;
import com.ai.daily.screener.MarketPulseRuleEngine.EtfValuationContext;
import com.ai.daily.screener.MarketPulseRuleEngine.IndexSpec;
import com.ai.daily.screener.MarketPulseRuleEngine.RawBreadthFlow;
import com.ai.daily.screener.MarketPulseRuleEngine.RawNews;
import com.ai.daily.screener.MarketPulseRuleEngine.RawQuote;
import com.ai.daily.screener.MarketPulseRuleEngine.RawTurnoverHistory;
import com.ai.daily.service.AiClientService;
import com.ai.daily.service.AiClientService.AiMessage;
import com.ai.daily.service.EtfPriceHistoryService;
import com.ai.daily.service.MarketValuationHistoryService;
import com.ai.daily.service.ReportService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.lang.Nullable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 「市场观察 · 大盘与 ETF 消息面看板」核心编排服务（ADR-017 / ADR-018）。
 *
 * <p>集成：
 * <ol>
 *   <li>大盘点位、量能缩放、涨跌家数与全球隔夜风向实时聚合；</li>
 *   <li>本地指数估值（PE 分位）与同源长日线（1 年价格分位）零外呼融合，产出四象限共振提示；</li>
 *   <li>实时 IOPV 溢价率熔断风控灯与量价成色校验；</li>
 *   <li>规则 + DeepSeek 双层研判；</li>
 *   <li>历史信号账本自动回填 T+1/T+3/T+5 真实反应；</li>
 *   <li>盘中重磅突发哨兵巡检与每日收盘后自动归档简报。</li>
 * </ol>
 */
@Slf4j
@Service
public class MarketPulseService {

    public static final String EDITION_MARKET_PULSE = "market_watch_pulse";
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter PULSE_DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final DateTimeFormatter FULL_DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final int MAX_CUSTOM_CODES = 15;
    private static final int MAX_SUPPLEMENT_NEWS_ETFS = 3;
    private static final int MAX_CACHE_KEYS = 16;
    private static final LocalTime MARKET_CLOSE_TIME = LocalTime.of(15, 0);
    private static final LocalTime CLOSED_QUOTE_FLOOR = LocalTime.of(14, 59);
    private static final LocalTime CUSTOM_JOURNAL_FLOOR = LocalTime.of(15, 5);

    private final MarketPulseClient pulseClient;
    private final IndexFundPool indexFundPool;
    private final MarketValuationHistoryService valuationHistoryService;
    private final EtfPriceHistoryService etfPriceHistoryService;
    private final EtfResearch etfResearch;
    private final MarketPulseJournalService journalService;
    private final MarketPulseAlertSentinel alertSentinel;
    @Nullable
    private final NewsRadarRepository newsRadarRepository;
    @Nullable
    private final SectorMoneyFlowService sectorMoneyFlowService;
    @Nullable
    private final MarketFlowRepository marketFlowRepository;
    private final AiClientService aiClientService;
    private final ReportService reportService;
    private final Clock clock;

    private final long intradayTtlMinutes;
    private final long offHoursTtlMinutes;
    private final int aiTimeoutMs;
    private final boolean dailyArchiveEnabled;

    private final Map<String, CacheEntry> cache = new ConcurrentHashMap<>();
    private final Object refreshLock = new Object();
    private volatile TurnoverBaselineCache turnoverBaselineCache;
    private volatile VolumeQualityCache volumeQualityCache;

    private record CacheEntry(PulseSnapshot snapshot, LocalDateTime cachedAt) {
    }

    private record ComputedSnapshot(PulseSnapshot snapshot, Map<String, RawQuote> rawQuotes) {
    }

    record NormalizedCustomCodes(List<String> accepted, List<String> truncated) {
    }

    private record TurnoverBaselineCache(LocalDate cachedDay, LocalDateTime fetchedAt, List<MarketFlowRow> rows) {
    }

    private record VolumeQualityCache(
            LocalDate cachedDay,
            LocalDateTime fetchedAt,
            VolumeQualityOverview history,
            BigDecimal coreBroadMa20Yuan
    ) {
    }

    @Autowired
    public MarketPulseService(
            MarketPulseClient pulseClient,
            IndexFundPool indexFundPool,
            MarketValuationHistoryService valuationHistoryService,
            EtfPriceHistoryService etfPriceHistoryService,
            EtfResearch etfResearch,
            MarketPulseJournalService journalService,
            MarketPulseAlertSentinel alertSentinel,
            @Nullable NewsRadarRepository newsRadarRepository,
            @Nullable SectorMoneyFlowService sectorMoneyFlowService,
            @Nullable MarketFlowRepository marketFlowRepository,
            AiClientService aiClientService,
            ReportService reportService,
            @Value("${market.pulse.intraday-ttl-minutes:5}") long intradayTtlMinutes,
            @Value("${market.pulse.offhours-ttl-minutes:10}") long offHoursTtlMinutes,
            @Value("${market.pulse.ai-timeout-ms:18000}") int aiTimeoutMs,
            @Value("${market.pulse.daily-enabled:true}") boolean dailyArchiveEnabled) {
        this(pulseClient, indexFundPool, valuationHistoryService, etfPriceHistoryService,
                etfResearch, journalService, alertSentinel, newsRadarRepository, sectorMoneyFlowService,
                marketFlowRepository, aiClientService, reportService,
                intradayTtlMinutes, offHoursTtlMinutes, aiTimeoutMs, dailyArchiveEnabled,
                Clock.system(SHANGHAI));
    }

    /** 兼容简化测试构造器。 */
    MarketPulseService(
            MarketPulseClient pulseClient,
            IndexFundPool indexFundPool,
            AiClientService aiClientService,
            ReportService reportService,
            long intradayTtlMinutes,
            long offHoursTtlMinutes,
            int aiTimeoutMs,
            boolean dailyArchiveEnabled,
            Clock clock) {
        this(pulseClient, indexFundPool, null, null, null, null, null, null, null,
                aiClientService, reportService,
                intradayTtlMinutes, offHoursTtlMinutes, aiTimeoutMs, dailyArchiveEnabled, clock);
    }

    MarketPulseService(
            MarketPulseClient pulseClient,
            IndexFundPool indexFundPool,
            MarketValuationHistoryService valuationHistoryService,
            EtfPriceHistoryService etfPriceHistoryService,
            EtfResearch etfResearch,
            MarketPulseJournalService journalService,
            MarketPulseAlertSentinel alertSentinel,
            @Nullable NewsRadarRepository newsRadarRepository,
            AiClientService aiClientService,
            ReportService reportService,
            long intradayTtlMinutes,
            long offHoursTtlMinutes,
            int aiTimeoutMs,
            boolean dailyArchiveEnabled,
            Clock clock) {
        this(pulseClient, indexFundPool, valuationHistoryService, etfPriceHistoryService,
                etfResearch, journalService, alertSentinel, newsRadarRepository, null,
                aiClientService, reportService,
                intradayTtlMinutes, offHoursTtlMinutes, aiTimeoutMs, dailyArchiveEnabled, clock);
    }

    MarketPulseService(
            MarketPulseClient pulseClient,
            IndexFundPool indexFundPool,
            MarketValuationHistoryService valuationHistoryService,
            EtfPriceHistoryService etfPriceHistoryService,
            EtfResearch etfResearch,
            MarketPulseJournalService journalService,
            MarketPulseAlertSentinel alertSentinel,
            @Nullable NewsRadarRepository newsRadarRepository,
            @Nullable SectorMoneyFlowService sectorMoneyFlowService,
            AiClientService aiClientService,
            ReportService reportService,
            long intradayTtlMinutes,
            long offHoursTtlMinutes,
            int aiTimeoutMs,
            boolean dailyArchiveEnabled,
            Clock clock) {
        this(pulseClient, indexFundPool, valuationHistoryService, etfPriceHistoryService,
                etfResearch, journalService, alertSentinel, newsRadarRepository, sectorMoneyFlowService,
                null, aiClientService, reportService,
                intradayTtlMinutes, offHoursTtlMinutes, aiTimeoutMs, dailyArchiveEnabled, clock);
    }

    MarketPulseService(
            MarketPulseClient pulseClient,
            IndexFundPool indexFundPool,
            MarketValuationHistoryService valuationHistoryService,
            EtfPriceHistoryService etfPriceHistoryService,
            EtfResearch etfResearch,
            MarketPulseJournalService journalService,
            MarketPulseAlertSentinel alertSentinel,
            @Nullable NewsRadarRepository newsRadarRepository,
            @Nullable SectorMoneyFlowService sectorMoneyFlowService,
            @Nullable MarketFlowRepository marketFlowRepository,
            AiClientService aiClientService,
            ReportService reportService,
            long intradayTtlMinutes,
            long offHoursTtlMinutes,
            int aiTimeoutMs,
            boolean dailyArchiveEnabled,
            Clock clock) {
        this.pulseClient = pulseClient;
        this.indexFundPool = indexFundPool;
        this.valuationHistoryService = valuationHistoryService;
        this.etfPriceHistoryService = etfPriceHistoryService;
        this.etfResearch = etfResearch;
        this.journalService = journalService;
        this.alertSentinel = alertSentinel;
        this.newsRadarRepository = newsRadarRepository;
        this.sectorMoneyFlowService = sectorMoneyFlowService;
        this.marketFlowRepository = marketFlowRepository;
        this.aiClientService = aiClientService;
        this.reportService = reportService;
        this.intradayTtlMinutes = Math.max(1, intradayTtlMinutes);
        this.offHoursTtlMinutes = Math.max(1, offHoursTtlMinutes);
        this.aiTimeoutMs = Math.max(3000, aiTimeoutMs);
        this.dailyArchiveEnabled = dailyArchiveEnabled;
        this.clock = clock;
    }

    /**
     * 零外呼读取进程内最近一份已缓存的「市场观察」快照，供个人持仓监控等模块只读联动，不触发任何外部请求。
     */
    public java.util.Optional<PulseSnapshot> peekCachedSnapshot() {
        CacheEntry defaultHit = cache.get("ai:");
        if (defaultHit == null || defaultHit.snapshot() == null) {
            defaultHit = cache.get("rule:");
        }
        if (defaultHit != null && defaultHit.snapshot() != null) {
            return java.util.Optional.of(defaultHit.snapshot());
        }
        CacheEntry latest = null;
        for (CacheEntry entry : cache.values()) {
            if (entry == null || entry.snapshot() == null) continue;
            if (latest == null || (entry.cachedAt() != null && (latest.cachedAt() == null
                    || entry.cachedAt().isAfter(latest.cachedAt())))) {
                latest = entry;
            }
        }
        return latest == null ? java.util.Optional.empty() : java.util.Optional.of(latest.snapshot());
    }

    public PulseSnapshot snapshot(List<String> customCodes, boolean forceRefresh, boolean allowAi) {
        return snapshot(customCodes, forceRefresh, allowAi, false);
    }

    public PulseSnapshot snapshot(
            List<String> customCodes, boolean forceRefresh, boolean allowAi, boolean demoReadOnly) {
        NormalizedCustomCodes normalized = demoReadOnly
                ? new NormalizedCustomCodes(List.of(), List.of())
                : normalizeCustomCodesWithMeta(customCodes);
        List<String> normalizedCustom = normalized.accepted();
        String cacheKey = (allowAi ? "ai:" : "rule:") + String.join(",", normalizedCustom);
        LocalDateTime now = LocalDateTime.now(clock);

        if (!forceRefresh) {
            CacheEntry hit = cache.get(cacheKey);
            if (hit != null && isFresh(hit.cachedAt(), now)) {
                return hit.snapshot().withFromCache(true)
                        .withCustomCodeLimits(MAX_CUSTOM_CODES, normalized.truncated());
            }
        }

        synchronized (refreshLock) {
            now = LocalDateTime.now(clock);
            if (!forceRefresh) {
                CacheEntry hit = cache.get(cacheKey);
                if (hit != null && isFresh(hit.cachedAt(), now)) {
                    return hit.snapshot().withFromCache(true)
                            .withCustomCodeLimits(MAX_CUSTOM_CODES, normalized.truncated());
                }
            }
            PulseSnapshot fresh = computeFreshSnapshotInternal(
                    now, normalizedCustom, forceRefresh, allowAi, demoReadOnly)
                    .snapshot()
                    .withCustomCodeLimits(MAX_CUSTOM_CODES, normalized.truncated());
            if (cache.size() >= MAX_CACHE_KEYS && !cache.containsKey(cacheKey)) {
                cache.clear();
            }
            cache.put(cacheKey, new CacheEntry(fresh, now));
            return fresh;
        }
    }

    private ComputedSnapshot computeFreshSnapshotInternal(
            LocalDateTime now, List<String> customCodes, boolean forceRefresh, boolean allowAi, boolean demoReadOnly) {
        List<String> degradations = new ArrayList<>();

        Set<String> symbols = new LinkedHashSet<>();
        for (IndexSpec idx : MarketPulseRuleEngine.CORE_INDICES) {
            symbols.add(idx.symbol());
        }
        symbols.add(MarketPulseRuleEngine.LARGE_CAP_SYMBOL);
        symbols.add(MarketPulseRuleEngine.SMALL_CAP_SYMBOL);
        for (EtfSpec etf : MarketPulseRuleEngine.DEFAULT_ETFS) {
            symbols.add(etf.symbol());
        }
        for (String broadCode : VolumeQualityRules.CORE_SUPPORT_BROAD_CODES) {
            String sym = MarketPulseRuleEngine.etfSymbolOf(broadCode);
            if (sym != null) symbols.add(sym);
        }
        for (String code : customCodes) {
            String sym = MarketPulseRuleEngine.etfSymbolOf(code);
            if (sym != null) symbols.add(sym);
        }

        // 1. 抓取实时报价（含 IOPV、折溢价率、量比、日内开高低）、全球隔夜风向、成交额历史、涨跌家数（主源财联社，零东财风控）
        Map<String, RawQuote> quotes = pulseClient.fetchQuotes(List.copyOf(symbols), degradations);
        Map<String, GlobalBenchmarkCard> globals = pulseClient.fetchGlobalBenchmarks();
        RawTurnoverHistory turnoverHistory = pulseClient.fetchTurnoverHistory(now.toLocalDate(), degradations);
        RawBreadthFlow breadthFlow = pulseClient.fetchMarketBreadthAndFlow(degradations);
        if (breadthFlow != null && breadthFlow.netInflowYuan() == null && sectorMoneyFlowService != null) {
            breadthFlow = enrichNetInflowFromSinaSafe(breadthFlow, now);
        }

        // 1.5 优先复用五源持久化降噪资讯库（含跨源印证 + AI 精标 + 精准逐 ETF 方向映射），仅库不足时回退新浪瞬时流
        RadarNewsBundle radarBundle = loadPersistedRadarNews(now);
        List<RawNews> rawFeed = new ArrayList<>(radarBundle.rawFeed());
        if (rawFeed.size() < 8) {
            rawFeed.addAll(pulseClient.fetchSina7x24Feed(degradations));
        }

        // 2. 组装全量 ETF 评估规格（默认 16 只 + 自选）
        List<EtfSpec> allSpecs = new ArrayList<>(MarketPulseRuleEngine.DEFAULT_ETFS);
        for (String customCode : customCodes) {
            String sym = MarketPulseRuleEngine.etfSymbolOf(customCode);
            RawQuote q = sym == null ? null : quotes.get(sym);
            IndexFundPool.Fund poolFund = indexFundPool == null ? null : indexFundPool.byEtfCode(customCode);
            String name = q != null && q.name() != null && !q.name().isBlank()
                    ? q.name()
                    : (poolFund != null && poolFund.etfName() != null ? poolFund.etfName() : ("ETF " + customCode));
            String trackingHint = poolFund != null ? poolFund.indexName() : null;
            allSpecs.add(MarketPulseRuleEngine.buildCustomEtfSpec(customCode, name, trackingHint));
        }

        List<String> allEtfCodes = allSpecs.stream().map(EtfSpec::code).toList();
        Map<String, List<PulseNewsItem>> preMappedByEtf = mapRadarImpactsToSpecs(allSpecs, radarBundle.byCanonicalCode());

        // 3. 零外呼读取本地同源前复权日线序列：纯已收盘序列供历史回测账本结算（绝不混入盘中随机价），叠加今日实时点供当日估值/价格分位计算
        Map<String, List<PricePositionCalculator.Bar>> closedSeries = loadClosedLocalEtfSeries(allEtfCodes, now);
        Map<String, List<PricePositionCalculator.Bar>> liveSeries = appendLiveQuotePoints(closedSeries, allEtfCodes, quotes);
        Map<String, EtfValuationContext> valuationContexts = buildValuationContexts(allSpecs, liveSeries);

        // 4. 仅在手动强刷或本地五源资讯库偏薄时才补充东财专项搜索，避免盘中自动刷新频繁触发东财风控
        Map<String, List<RawNews>> extraNewsByEtf = (forceRefresh || rawFeed.size() < 8)
                ? fetchSupplementalEtfNews(allSpecs, rawFeed, preMappedByEtf)
                : Map.of();

        // 5. 运行纯函数规则引擎
        PulseSnapshot evaluated = MarketPulseRuleEngine.evaluate(
                now, quotes, globals, valuationContexts, breadthFlow, turnoverHistory,
                rawFeed, extraNewsByEtf, preMappedByEtf, allSpecs, degradations, null);

        // 6. 可选：DeepSeek AI 结构化融合研判
        if (allowAi && !evaluated.liveFeed().isEmpty()) {
            AiEnhancement aiEnhancement = tryAiEnhancement(evaluated);
            if (aiEnhancement != null) {
                evaluated = MarketPulseRuleEngine.evaluate(
                        now, quotes, globals, valuationContexts, breadthFlow, turnoverHistory,
                        rawFeed, extraNewsByEtf, preMappedByEtf, allSpecs, degradations, aiEnhancement);
            }
        }

        // 6.5 零外呼挂接本地历史量能基线（20日均量比、近1年分位与温度计标签）及今日量能成色/近5日资金接力
        evaluated = enrichTurnoverTemperature(evaluated, now);
        evaluated = enrichVolumeQualityBanner(evaluated, quotes, now);

        // 7. 正式默认池信号仅由正式收盘归档入口定稿，普通浏览/手动刷新/15:00:20盘中哨兵绝不抢跑写入默认池；
        //    同时单独保留非默认池自选 ETF 的盘后（>=15:05 且当日收盘行情就绪）只写一次的历史跟踪能力；
        //    历史 T+1/T+3/T+5 结算完全独立，基于纯已收盘日线安全回填。
        LocalDate today = now.toLocalDate();
        if (!demoReadOnly
                && allowAi
                && journalService != null
                && !customCodes.isEmpty()
                && ChinaTradingCalendar.isTradingDay(today)
                && !now.toLocalTime().isBefore(CUSTOM_JOURNAL_FLOOR)
                && "CLOSED".equals(evaluated.marketStatus())) {
            List<EtfPulseCard> eligibleCustomCards = filterClosedQuoteReadyCards(
                    evaluated.etfs().stream().filter(EtfPulseCard::custom).toList(), quotes, today);
            if (!eligibleCustomCards.isEmpty()) {
                journalService.recordSignalsIfAbsent(today, eligibleCustomCards);
            }
        }
        boolean allowPersistSettlement = !demoReadOnly;
        List<EtfPulseCard> enrichedCards = attachTrackRecords(
                evaluated.etfs(), allEtfCodes, closedSeries, allowPersistSettlement);

        // 8. 阶段三 & 阶段四前半段：零外呼挂接 EtfScreeningRules 六态三层研究证据 + 多日行业资金流/ETF份额净申赎/代表股同步
        enrichedCards = attachResearchAndFlowPersistence(enrichedCards, allSpecs, liveSeries, today);

        // 9. 盘中重磅突发哨兵检查与状态挂载（Demo 只读请求不触发哨兵推送）
        SentinelStatusView sentinelView = (alertSentinel == null || demoReadOnly)
                ? new SentinelStatusView(false, 0, 3, null, null)
                : alertSentinel.inspectAndDispatch(evaluated, now);

        return new ComputedSnapshot(evaluated.withSentinelAndTracks(sentinelView, enrichedCards), quotes);
    }

    private RawBreadthFlow enrichNetInflowFromSinaSafe(RawBreadthFlow breadthFlow, LocalDateTime now) {
        SectorMoneyFlowService.LiveTotalNetSummary summary = sectorMoneyFlowService.getLiveTotalNetSummarySafe();
        if (summary == null) {
            return breadthFlow;
        }
        LocalDate expectedDate = SectorMoneyFlowService.resolveEffectiveTradeDate(now);
        String dateStr = summary.tradeDate() == null ? null : summary.tradeDate().toString();
        String capturedStr = summary.capturedAt() == null ? null : summary.capturedAt().format(FULL_DT_FMT);

        boolean dateMatches = summary.tradeDate() != null && summary.tradeDate().equals(expectedDate);
        if (summary.isLiveValid() && dateMatches) {
            return new RawBreadthFlow(
                    breadthFlow.upCount(),
                    breadthFlow.downCount(),
                    breadthFlow.flatCount(),
                    summary.totalNetYuan(),
                    breadthFlow.note(),
                    breadthFlow.source(),
                    dateStr,
                    capturedStr,
                    SectorMoneyFlowService.LIVE_NET_STATUS_LIVE,
                    summary.note(),
                    null);
        }

        // 昨日历史归档兜底：绝不写入 netInflowYuan 冒充今日实时，单独放入 reference 字段与状态元数据
        if (SectorMoneyFlowService.LIVE_NET_STATUS_FALLBACK_HISTORY.equals(summary.status())
                || (summary.totalNetYuan() != null && !dateMatches)) {
            String note = summary.note() != null && !summary.note().isBlank()
                    ? summary.note()
                    : ("当前资金流为 " + (dateStr != null ? dateStr : "上一交易日") + " 历史收盘参考，非今日实时");
            return new RawBreadthFlow(
                    breadthFlow.upCount(),
                    breadthFlow.downCount(),
                    breadthFlow.flatCount(),
                    null,
                    breadthFlow.note(),
                    breadthFlow.source(),
                    dateStr,
                    capturedStr,
                    SectorMoneyFlowService.LIVE_NET_STATUS_FALLBACK_HISTORY,
                    note,
                    summary.totalNetYuan());
        }

        // 全零初始化或不可用：明确降级，绝不返回 0 误导看板
        return new RawBreadthFlow(
                breadthFlow.upCount(),
                breadthFlow.downCount(),
                breadthFlow.flatCount(),
                null,
                breadthFlow.note(),
                breadthFlow.source(),
                dateStr,
                capturedStr,
                summary.status() != null ? summary.status() : SectorMoneyFlowService.LIVE_NET_STATUS_UNAVAILABLE,
                summary.note(),
                null);
    }

    /** 零外呼基于 market_flow_daily 近 250 日基线为「今日成交额」挂载 20 日均比、1 年分位与温度标签。 */
    private PulseSnapshot enrichTurnoverTemperature(PulseSnapshot snap, LocalDateTime now) {
        if (snap == null || snap.overview() == null || snap.overview().turnover() == null || marketFlowRepository == null) {
            return snap;
        }
        MarketPulseDTO.TurnoverView tv = snap.overview().turnover();
        if (tv.historicalFallback()) {
            return snap;
        }
        BigDecimal refYi = tv.intradayEstimated() ? tv.estimatedFullDayYi() : tv.totalAmountYi();
        if (refYi == null || refYi.signum() <= 0) {
            return snap;
        }
        try {
            List<MarketFlowRow> rows = loadTurnoverBaselineRows(now);
            if (rows.isEmpty()) return snap;
            LocalDate marketDate = parseDateOrToday(snap.marketDate());
            List<BigDecimal> histAmounts = new ArrayList<>(rows.size());
            for (MarketFlowRow r : rows) {
                if (r.totalAmount() == null || r.totalAmount().signum() <= 0) continue;
                if (marketDate != null && marketDate.equals(r.tradeDate())) continue;
                histAmounts.add(r.totalAmount());
            }
            if (histAmounts.size() < 5) return snap;

            BigDecimal refYuan = refYi.multiply(BigDecimal.valueOf(100_000_000L));
            BigDecimal ma20 = MarketFlowRules.averageLast(histAmounts, 20, 2);
            BigDecimal vsMa20 = MarketFlowRules.safeRatio(refYuan, ma20, 2);

            List<BigDecimal> window1Y = histAmounts.size() > 249
                    ? new ArrayList<>(histAmounts.subList(histAmounts.size() - 249, histAmounts.size()))
                    : new ArrayList<>(histAmounts);
            window1Y.add(refYuan);
            BigDecimal pct1Y = MarketFlowRules.percentileRank(window1Y, refYuan, 30);
            MarketFlowRules.Temperature temp = MarketFlowRules.evaluateTurnoverTemperature(pct1Y, vsMa20);

            return snap.withTurnover(tv.withTemperature(vsMa20, pct1Y, temp.code(), temp.label()));
        } catch (Exception e) {
            log.debug("计算市场观察量能水位基线跳过：{}", e.getMessage());
            return snap;
        }
    }

    /**
     * 零外呼挂接「今日量能成色指纹（宽基护盘代理 vs 市场内生扩散）+ 昨日官方 T+1 实锤 + 近 5 日资金接力演变条」。
     */
    private PulseSnapshot enrichVolumeQualityBanner(
            PulseSnapshot snap, Map<String, RawQuote> quotes, LocalDateTime now) {
        if (snap == null || snap.overview() == null || marketFlowRepository == null) {
            return snap;
        }
        try {
            VolumeQualityCache vqCache = loadVolumeQualityCache(now);
            BigDecimal yiDiv = BigDecimal.valueOf(100_000_000L);

            // 1) 从同批次已抓回的实时报价核算今日核心宽基观察池成交额、量比与平均 IOPV 溢价率
            BigDecimal liveBroadTurnover = BigDecimal.ZERO;
            int liveBroadCount = 0;
            BigDecimal premSum = BigDecimal.ZERO;
            int premCnt = 0;
            BigDecimal volRatioSum = BigDecimal.ZERO;
            int volRatioCnt = 0;
            if (quotes != null) {
                for (String code : VolumeQualityRules.CORE_SUPPORT_BROAD_CODES) {
                    String sym = MarketPulseRuleEngine.etfSymbolOf(code);
                    RawQuote q = sym == null ? null : quotes.get(sym);
                    if (q == null) continue;
                    if (q.amountYuan() != null && q.amountYuan().signum() > 0) {
                        liveBroadTurnover = liveBroadTurnover.add(q.amountYuan());
                        liveBroadCount++;
                    }
                    if (q.premiumRatePct() != null) {
                        premSum = premSum.add(q.premiumRatePct());
                        premCnt++;
                    }
                    if (q.volumeRatio() != null && q.volumeRatio().signum() > 0) {
                        volRatioSum = volRatioSum.add(q.volumeRatio());
                        volRatioCnt++;
                    }
                }
            }
            BigDecimal coreBroadTurnoverYuan = liveBroadCount >= 5 ? liveBroadTurnover : null;
            BigDecimal coreBroadTurnoverYi = coreBroadTurnoverYuan == null
                    ? null : coreBroadTurnoverYuan.divide(yiDiv, 2, java.math.RoundingMode.HALF_UP);
            BigDecimal avgPremPct = premCnt >= 3
                    ? premSum.divide(BigDecimal.valueOf(premCnt), 2, java.math.RoundingMode.HALF_UP) : null;

            MarketPulseDTO.TurnoverView tv = snap.overview().turnover();
            BigDecimal totalAmtYuan = (tv != null && !tv.historicalFallback() && tv.totalAmountYi() != null)
                    ? tv.totalAmountYi().multiply(yiDiv) : null;
            BigDecimal prevAmtYuan = (tv != null && tv.prevAmountYi() != null)
                    ? tv.prevAmountYi().multiply(yiDiv) : null;
            BigDecimal vsMa20 = tv == null ? null : tv.vsMa20Ratio();

            BigDecimal coreBroadSharePct = (coreBroadTurnoverYuan != null && totalAmtYuan != null
                    && totalAmtYuan.signum() > 0)
                    ? coreBroadTurnoverYuan.multiply(BigDecimal.valueOf(100))
                            .divide(totalAmtYuan, 2, java.math.RoundingMode.HALF_UP)
                    : null;
            BigDecimal coreBroadVsMa20 = null;
            if (tv != null && tv.intradayEstimated() && volRatioCnt >= 4) {
                // 盘中直接使用实时分时量比均值，避免拿半天成交额与全天 20 日均量误比
                coreBroadVsMa20 = volRatioSum.divide(BigDecimal.valueOf(volRatioCnt), 2, java.math.RoundingMode.HALF_UP);
            } else if (coreBroadTurnoverYuan != null && vqCache != null && vqCache.coreBroadMa20Yuan() != null) {
                coreBroadVsMa20 = MarketFlowRules.safeRatio(coreBroadTurnoverYuan, vqCache.coreBroadMa20Yuan(), 2);
            }

            BigDecimal upRatioPct = snap.overview().breadth() == null ? null : snap.overview().breadth().upRatioPct();
            BigDecimal hs300Pct = snap.overview().styleCompare() == null ? null : snap.overview().styleCompare().largePctChange();
            BigDecimal csi1000Pct = snap.overview().styleCompare() == null ? null : snap.overview().styleCompare().smallPctChange();
            BigDecimal styleSpread = (hs300Pct != null && csi1000Pct != null)
                    ? hs300Pct.subtract(csi1000Pct).setScale(2, java.math.RoundingMode.HALF_UP) : null;

            VolumeQualityRules.Verdict t0 = VolumeQualityRules.evaluateT0Fingerprint(
                    totalAmtYuan, prevAmtYuan, vsMa20, upRatioPct, styleSpread, csi1000Pct,
                    coreBroadVsMa20, coreBroadSharePct, avgPremPct);

            VolumeQualityOverview hist = vqCache == null ? null : vqCache.history();
            VolumeQualityDay lastVerified = hist == null ? null : hist.latestVerified();

            List<MarketPulseDTO.VolumeQualityMiniDay> recentMini = new ArrayList<>();
            if (hist != null && hist.recentDays() != null) {
                List<VolumeQualityDay> recent = hist.recentDays();
                int fromIdx = Math.max(0, recent.size() - 5);
                for (int i = fromIdx; i < recent.size(); i++) {
                    VolumeQualityDay d = recent.get(i);
                    recentMini.add(new MarketPulseDTO.VolumeQualityMiniDay(
                            d.tradeDate(),
                            d.effectiveLabel(),
                            d.effectiveTone(),
                            d.verifiedByT1(),
                            toYiNullable(d.broadEtfNetFlow()),
                            toYiNullable(d.organicNetFlow()),
                            toYiNullable(d.totalAmount()),
                            d.upRatioPct()
                    ));
                }
            }
            // 若今天尚不在本地历史归档尾部，把今日实时 T+0 节点补在近 5 日末尾（保留最近 5 格）
            String marketDate = snap.marketDate();
            if (marketDate != null && !marketDate.isBlank()
                    && (recentMini.isEmpty() || !marketDate.equals(recentMini.get(recentMini.size() - 1).tradeDate()))) {
                recentMini.add(new MarketPulseDTO.VolumeQualityMiniDay(
                        marketDate, t0.label(), t0.tone(), false,
                        null, null, tv == null ? null : tv.totalAmountYi(), upRatioPct));
                if (recentMini.size() > 5) {
                    recentMini = new ArrayList<>(recentMini.subList(recentMini.size() - 5, recentMini.size()));
                }
            }

            MarketPulseDTO.VolumeQualityBannerView banner = new MarketPulseDTO.VolumeQualityBannerView(
                    marketDate,
                    t0.code(), t0.label(), t0.tone(), t0.summary(),
                    coreBroadTurnoverYi, coreBroadSharePct, coreBroadVsMa20, avgPremPct, styleSpread,
                    lastVerified == null ? null : lastVerified.tradeDate(),
                    lastVerified == null ? null : lastVerified.t1Code(),
                    lastVerified == null ? null : lastVerified.t1Label(),
                    lastVerified == null ? null : lastVerified.t1Tone(),
                    lastVerified == null ? null : lastVerified.t1Summary(),
                    lastVerified == null ? null : toYiNullable(lastVerified.broadEtfNetFlow()),
                    lastVerified == null ? null : toYiNullable(lastVerified.sectorEtfNetFlow()),
                    lastVerified == null ? null : toYiNullable(lastVerified.marginNetBuy()),
                    lastVerified == null ? null : toYiNullable(lastVerified.organicNetFlow()),
                    hist == null || hist.relay() == null ? null : hist.relay().code(),
                    hist == null || hist.relay() == null ? null : hist.relay().label(),
                    hist == null || hist.relay() == null ? null : hist.relay().tone(),
                    hist == null || hist.relay() == null ? null : hist.relay().summary(),
                    hist == null ? null : toYiNullable(hist.broadEtfNetFlow5D()),
                    hist == null ? null : toYiNullable(hist.sectorEtfNetFlow5D()),
                    hist == null ? null : toYiNullable(hist.marginNetBuy5D()),
                    hist == null ? null : toYiNullable(hist.organicNetFlow5D()),
                    List.copyOf(recentMini)
            );
            return snap.withVolumeQuality(banner);
        } catch (Exception e) {
            log.debug("计算市场观察量能成色横幅跳过：{}", e.getMessage());
            return snap;
        }
    }

    private VolumeQualityCache loadVolumeQualityCache(LocalDateTime now) {
        LocalDate today = now.toLocalDate();
        VolumeQualityCache cached = volumeQualityCache;
        if (cached != null
                && today.equals(cached.cachedDay())
                && cached.fetchedAt().plusMinutes(10).isAfter(now)) {
            return cached;
        }
        List<MarketFlowRow> rows = marketFlowRepository.findRecentMarketDays(45);
        if (rows.isEmpty()) {
            return new VolumeQualityCache(today, now, VolumeQualityRules.buildOverview(List.of()), null);
        }
        LocalDate start = rows.get(0).tradeDate();
        Map<LocalDate, BigDecimal> coreBroadMap = marketFlowRepository.findDailyCoreBroadTurnover(
                VolumeQualityRules.CORE_SUPPORT_BROAD_CODES, start.minusDays(30));
        List<MarketFlowRepository.EtfDailyNetFlowLite> liteFlows =
                marketFlowRepository.findDailyEtfFlowsLiteSince(start);

        Map<String, IndexFundPool.Fund> poolMap = new LinkedHashMap<>();
        if (indexFundPool != null) {
            for (IndexFundPool.Fund f : indexFundPool.withEtf()) {
                if (f.etfCode() != null) poolMap.putIfAbsent(f.etfCode(), f);
            }
        }
        Map<LocalDate, BigDecimal> broadNet = new HashMap<>();
        Map<LocalDate, BigDecimal> sectorNet = new HashMap<>();
        Map<LocalDate, BigDecimal> safeNet = new HashMap<>();
        for (MarketFlowRepository.EtfDailyNetFlowLite f : liteFlows) {
            if (f.tradeDate() == null || f.estNetFlow() == null) continue;
            IndexFundPool.Fund fund = poolMap.get(f.etfCode());
            String cat = fund != null ? fund.category() : ("518880".equals(f.etfCode()) ? "gold" : null);
            String bucket = VolumeQualityRules.classifyEtfBucket(
                    f.etfCode(), cat, f.etfName(), fund == null ? null : fund.indexName());
            if (VolumeQualityRules.BUCKET_BROAD_SUPPORT.equals(bucket)) {
                broadNet.merge(f.tradeDate(), f.estNetFlow(), BigDecimal::add);
            } else if (VolumeQualityRules.BUCKET_SAFE_HAVEN.equals(bucket)) {
                safeNet.merge(f.tradeDate(), f.estNetFlow(), BigDecimal::add);
            } else {
                sectorNet.merge(f.tradeDate(), f.estNetFlow(), BigDecimal::add);
            }
        }

        List<BigDecimal> amts = rows.stream().map(MarketFlowRow::totalAmount).toList();
        List<BigDecimal> ma20s = MarketFlowRules.rollingMa(amts, 20, 2);
        List<BigDecimal> cbList = rows.stream().map(r -> coreBroadMap.get(r.tradeDate())).toList();
        List<BigDecimal> cbMa20s = MarketFlowRules.rollingMa(cbList, 20, 2);

        List<VolumeQualityRules.DailyInput> inputs = new ArrayList<>(rows.size());
        for (int i = 0; i < rows.size(); i++) {
            MarketFlowRow r = rows.get(i);
            LocalDate d = r.tradeDate();
            BigDecimal prevAmt = i > 0 ? rows.get(i - 1).totalAmount() : null;
            inputs.add(new VolumeQualityRules.DailyInput(
                    d, r.totalAmount(), prevAmt, ma20s.get(i),
                    r.shPctChange(), null, null,
                    MarketFlowRules.computeUpRatioPct(r.upCount(), r.downCount()),
                    cbList.get(i), cbMa20s.get(i), null,
                    broadNet.get(d), sectorNet.get(d), safeNet.get(d), r.marginNetBuy()));
        }
        VolumeQualityOverview overview = VolumeQualityRules.buildOverview(inputs);
        BigDecimal latestCbMa20 = MarketFlowRules.averageLast(
                cbList.stream().filter(Objects::nonNull).toList(), 20, 2);
        VolumeQualityCache fresh = new VolumeQualityCache(today, now, overview, latestCbMa20);
        volumeQualityCache = fresh;
        return fresh;
    }

    @Nullable
    private static BigDecimal toYiNullable(@Nullable BigDecimal yuan) {
        if (yuan == null) return null;
        return yuan.divide(BigDecimal.valueOf(100_000_000L), 2, java.math.RoundingMode.HALF_UP);
    }

    private List<MarketFlowRow> loadTurnoverBaselineRows(LocalDateTime now) {
        LocalDate today = now.toLocalDate();
        TurnoverBaselineCache cached = turnoverBaselineCache;
        if (cached != null
                && today.equals(cached.cachedDay())
                && cached.fetchedAt().plusMinutes(10).isAfter(now)) {
            return cached.rows();
        }
        List<MarketFlowRow> rows = marketFlowRepository.findRecentMarketDays(260);
        turnoverBaselineCache = new TurnoverBaselineCache(today, now, rows);
        return rows;
    }

    private Map<String, List<PricePositionCalculator.Bar>> loadClosedLocalEtfSeries(
            List<String> etfCodes, LocalDateTime now) {
        LocalDate today = now.toLocalDate();
        boolean excludeTodayBar = ChinaTradingCalendar.isTradingDay(today)
                && now.toLocalTime().isBefore(MARKET_CLOSE_TIME);
        Map<String, List<PricePositionCalculator.Bar>> out = new HashMap<>();
        if (etfCodes == null || etfCodes.isEmpty()) return out;
        LocalDate from = today.minusDays(2000);

        if (etfResearch != null) {
            try {
                out.putAll(etfResearch.warehouseEtfBars(etfCodes, from, 1350));
            } catch (Exception e) {
                log.debug("读取仓库 ETF 日线跳过：{}", e.getMessage());
            }
        }

        if (etfPriceHistoryService != null) {
            List<String> missing = etfCodes.stream()
                    .filter(c -> !out.containsKey(c) || out.get(c).size() < 20)
                    .toList();
            if (!missing.isEmpty()) {
                try {
                    Map<String, List<EtfPriceSeriesSelector.Point>> pointsByCode = new HashMap<>();
                    for (EtfPriceHistory row : etfPriceHistoryService.latestBatch(
                            missing, from, EtfPriceHistoryService.QFQ)) {
                        if (row.getFundCode() == null) continue;
                        pointsByCode.computeIfAbsent(row.getFundCode(), k -> new ArrayList<>())
                                .add(new EtfPriceSeriesSelector.Point(
                                        row.getTradeDate(), row.getClose(),
                                        row.getSource(), row.getAdjustmentType()));
                    }
                    pointsByCode.forEach((code, pts) -> {
                        List<PricePositionCalculator.Bar> selected = EtfPriceSeriesSelector.select(pts, 1350);
                        if (!selected.isEmpty() && (!out.containsKey(code) || selected.size() > out.get(code).size())) {
                            out.put(code, selected);
                        }
                    });
                } catch (Exception e) {
                    log.debug("读取 etf_price_history 跳过：{}", e.getMessage());
                }
            }
        }

        if (excludeTodayBar) {
            out.replaceAll((code, bars) -> bars == null ? List.of()
                    : bars.stream().filter(b -> b.date() != null && b.date().isBefore(today)).toList());
        }
        return out;
    }

    /** 在纯已收盘序列末尾临时叠加今日实时点，仅供当日 1 年价格分位展示，严禁喂给历史回测账本落库。 */
    private static Map<String, List<PricePositionCalculator.Bar>> appendLiveQuotePoints(
            Map<String, List<PricePositionCalculator.Bar>> closedSeries,
            List<String> etfCodes,
            Map<String, RawQuote> liveQuotes) {
        Map<String, List<PricePositionCalculator.Bar>> out = new HashMap<>(closedSeries);
        for (String code : etfCodes) {
            List<PricePositionCalculator.Bar> bars = out.get(code);
            if (bars == null || bars.isEmpty()) continue;
            String sym = MarketPulseRuleEngine.etfSymbolOf(code);
            RawQuote q = sym == null ? null : liveQuotes.get(sym);
            if (q == null || q.price() == null || q.price().signum() <= 0 || q.quoteTime() == null) continue;
            LocalDate qDate = q.quoteTime().toLocalDate();
            LocalDate lastBarDate = bars.get(bars.size() - 1).date();
            if (lastBarDate != null && qDate.isAfter(lastBarDate) && !qDate.isAfter(lastBarDate.plusDays(7))) {
                List<PricePositionCalculator.Bar> copy = new ArrayList<>(bars);
                copy.add(new PricePositionCalculator.Bar(qDate, q.price()));
                out.put(code, List.copyOf(copy));
            }
        }
        return out;
    }

    private Map<String, EtfValuationContext> buildValuationContexts(
            List<EtfSpec> specs, Map<String, List<PricePositionCalculator.Bar>> localSeries) {
        Map<String, MarketValuationHistory> valByIndex = Map.of();
        if (indexFundPool != null && valuationHistoryService != null) {
            try {
                List<MarketValuationHistoryService.Key> keys = new ArrayList<>();
                for (EtfSpec spec : specs) {
                    IndexFundPool.Fund fund = indexFundPool.byEtfCode(spec.code());
                    if (fund != null && fund.hasValuation() && fund.percentileMethod() != null) {
                        keys.add(new MarketValuationHistoryService.Key(fund.indexCode(), fund.percentileMethod()));
                    }
                }
                if (!keys.isEmpty()) {
                    valByIndex = valuationHistoryService.latestForIndices(keys);
                }
            } catch (Exception e) {
                log.debug("读取指数池最新估值分位跳过：{}", e.getMessage());
            }
        }

        Map<String, EtfValuationContext> out = new LinkedHashMap<>();
        for (EtfSpec spec : specs) {
            BigDecimal pe = null;
            BigDecimal pePct = null;
            String valSource = null;
            if (indexFundPool != null) {
                IndexFundPool.Fund fund = indexFundPool.byEtfCode(spec.code());
                if (fund != null) {
                    valSource = fund.valuationSource();
                    MarketValuationHistory vh = valByIndex.get(fund.indexCode());
                    if (vh != null) {
                        pe = vh.getPeTtm();
                        pePct = vh.getPePercentile();
                    }
                }
            }
            BigDecimal pricePct1Y = null;
            List<PricePositionCalculator.Bar> bars = localSeries.get(spec.code());
            if (bars != null && bars.size() >= 60) {
                PricePosition pos = PricePositionCalculator.compute(bars);
                if (pos.isAvailable()) {
                    pricePct1Y = pos.getPricePercentile();
                }
            }
            out.put(spec.code(), new EtfValuationContext(pe, pePct, valSource, pricePct1Y));
        }
        return out;
    }

    private List<EtfPulseCard> attachTrackRecords(
            List<EtfPulseCard> cards,
            List<String> etfCodes,
            Map<String, List<PricePositionCalculator.Bar>> closedSeries,
            boolean persistSettlements) {
        if (journalService == null) return cards;
        Map<String, SignalTrackRecordView> records = journalService.settleAndSummarize(
                etfCodes, closedSeries, persistSettlements);
        if (records.isEmpty()) return cards;
        List<EtfPulseCard> out = new ArrayList<>(cards.size());
        for (EtfPulseCard c : cards) {
            SignalTrackRecordView rec = records.get(c.code());
            out.add(rec == null ? c : c.withTrackRecord(rec));
        }
        return List.copyOf(out);
    }

    private List<EtfPulseCard> attachResearchAndFlowPersistence(
            List<EtfPulseCard> cards,
            List<EtfSpec> allSpecs,
            Map<String, List<PricePositionCalculator.Bar>> liveSeries,
            LocalDate today) {
        if (cards == null || cards.isEmpty()) return cards;
        try {
            Map<String, IndexFundPool.Fund> poolByEtf = new HashMap<>();
            List<String> indexCodes = new ArrayList<>();
            if (indexFundPool != null) {
                for (EtfSpec spec : allSpecs) {
                    IndexFundPool.Fund f = indexFundPool.byEtfCode(spec.code());
                    if (f != null) {
                        poolByEtf.put(spec.code(), f);
                        if (f.indexCode() != null && !f.indexCode().isBlank()) {
                            indexCodes.add(f.indexCode());
                        }
                    }
                }
            }

            Map<String, EtfResearch.Earnings> earningsByIndex = Map.of();
            if (etfResearch != null && !indexCodes.isEmpty()) {
                try {
                    earningsByIndex = etfResearch.earnings(indexCodes, today);
                } catch (Exception e) {
                    log.debug("市场观察批量读取成分股盈利证据跳过：{}", e.getMessage());
                }
            }

            Map<String, SectorMoneyFlowDTO.SectorFlowItem> sectorByCode =
                    sectorMoneyFlowService == null ? Map.of() : sectorMoneyFlowService.peekLatestSectorItemsByCodeSafe();

            Map<String, SectorMoneyFlowRules.EtfFlowSummary> etfFlowByCode = new HashMap<>();
            if (marketFlowRepository != null) {
                try {
                    List<String> codes = cards.stream().map(EtfPulseCard::code).distinct().toList();
                    Map<String, List<com.ai.daily.marketflow.MarketFlowDTO.EtfShareFlowRow>> rawFlows =
                            marketFlowRepository.findRecentEtfShareFlowsBatch(codes, today.minusDays(28));
                    for (Map.Entry<String, List<com.ai.daily.marketflow.MarketFlowDTO.EtfShareFlowRow>> e : rawFlows.entrySet()) {
                        etfFlowByCode.put(e.getKey(), SectorMoneyFlowRules.summarizeEtfFlows(e.getKey(), e.getValue()));
                    }
                } catch (Exception e) {
                    log.debug("市场观察批量读取 ETF 份额净申赎跳过：{}", e.getMessage());
                }
            }

            List<EtfPulseCard> out = new ArrayList<>(cards.size());
            for (EtfPulseCard card : cards) {
                IndexFundPool.Fund poolFund = poolByEtf.get(card.code());
                EtfResearch.Earnings earnings = poolFund == null ? null : earningsByIndex.get(poolFund.indexCode());
                List<PricePositionCalculator.Bar> bars = liveSeries == null ? null : liveSeries.get(card.code());
                PricePosition position = (bars != null && bars.size() >= 60)
                        ? PricePositionCalculator.compute(bars)
                        : null;

                String sectorCode = SectorMoneyFlowRules.primarySectorCodeForEtf(card.code());
                SectorMoneyFlowDTO.SectorFlowItem sectorItem = sectorCode == null ? null : sectorByCode.get(sectorCode);
                SectorMoneyFlowRules.EtfFlowSummary etfFlow = etfFlowByCode.get(card.code());

                MarketPulseDTO.FlowPersistenceView flowView =
                        MarketPulseResearchAssembler.buildFlowPersistence(card, sectorItem, etfFlow);
                MarketPulseDTO.ResearchEvidenceView evidenceView =
                        MarketPulseResearchAssembler.buildQualityEvidence(card, poolFund, position, earnings, flowView);
                out.add(card.withResearchAndFlow(evidenceView, flowView));
            }
            return List.copyOf(out);
        } catch (Exception e) {
            log.debug("挂接三层研究证据与资金持续性跳过：{}", e.getMessage());
            return cards;
        }
    }

    private record RadarNewsBundle(
            List<RawNews> rawFeed,
            Map<String, List<PulseNewsItem>> byCanonicalCode) {
    }

    private RadarNewsBundle loadPersistedRadarNews(LocalDateTime now) {
        if (newsRadarRepository == null) {
            return new RadarNewsBundle(List.of(), Map.of());
        }
        try {
            LocalDate prevTrading = ChinaTradingCalendar.previousTradingDay(now.toLocalDate());
            LocalDateTime prevClose = prevTrading.atTime(15, 0);
            LocalDateTime floorWindow = now.minusHours(36);
            LocalDateTime since = prevClose.isBefore(floorWindow) ? prevClose : floorWindow;
            List<NewsRadarRepository.StoredNewsRow> rows = newsRadarRepository.queryPublishedBetween(since, now, 160);
            if (rows == null || rows.isEmpty()) {
                return new RadarNewsBundle(List.of(), Map.of());
            }
            List<RawNews> rawList = new ArrayList<>(rows.size());
            Map<String, List<PulseNewsItem>> byCode = new HashMap<>();
            for (NewsRadarRepository.StoredNewsRow r : rows) {
                NewsRadarRuleEngine.AnalyzedNews n = r.news();
                if (n == null || NewsRadarRuleEngine.isHardNoise(n.title(), n.content())) continue;
                String srcLabel = n.corroboratedSources() != null && n.corroboratedSources().size() >= 2
                        ? String.join("/", n.corroboratedSources().subList(0, Math.min(2, n.corroboratedSources().size()))) + "·多源"
                        : (n.source() == null ? "7×24 财经快讯" : n.source());
                String body = n.aiRefined() && n.aiNote() != null && !n.aiNote().isBlank()
                        ? ("【AI精标】" + n.aiNote() + "\n" + (n.content() == null ? "" : n.content()))
                        : (n.content() == null ? n.title() : n.content());
                rawList.add(new RawNews(n.title(), body, n.publishedAt(), srcLabel, n.url(), n.rawTags()));

                if (n.impacts() != null && !n.impacts().isEmpty()) {
                    String pubStr = n.publishedAt() == null ? "" : n.publishedAt().format(PULSE_DT_FMT);
                    boolean imp = NewsRadarDTO.TIER_L1.equals(n.tier()) || n.sourceImportant() || n.importanceScore() >= 60;
                    for (NewsRadarDTO.ImpactTarget it : n.impacts()) {
                        if (it.code() == null || it.relevanceScore() < 74) continue;
                        String pol = switch (it.direction() == null ? "" : it.direction()) {
                            case NewsRadarDTO.POLARITY_BULLISH -> MarketPulseDTO.SIGNAL_BULLISH;
                            case NewsRadarDTO.POLARITY_BEARISH -> MarketPulseDTO.SIGNAL_BEARISH;
                            default -> "NEUTRAL";
                        };
                        String polLabel = switch (pol) {
                            case MarketPulseDTO.SIGNAL_BULLISH -> "偏利好";
                            case MarketPulseDTO.SIGNAL_BEARISH -> "偏利空";
                            default -> "中性";
                        };
                        String note = (n.aiRefined() && n.aiNote() != null && !n.aiNote().isBlank())
                                ? ("AI精标：" + n.aiNote())
                                : (it.reason() != null ? it.reason() : n.polarityReason());
                        PulseNewsItem pItem = new PulseNewsItem(
                                "radar-" + n.fingerprint() + "-" + it.code(),
                                n.title(),
                                body,
                                pubStr,
                                srcLabel,
                                n.url(),
                                n.rawTags() == null ? List.of() : n.rawTags(),
                                pol,
                                polLabel,
                                n.tier() == null ? MarketPulseDTO.TIER_L3 : n.tier(),
                                n.tierLabel() == null ? "L3 快讯" : n.tierLabel(),
                                imp,
                                note
                        );
                        byCode.computeIfAbsent(it.code(), k -> new ArrayList<>()).add(pItem);
                    }
                }
            }
            return new RadarNewsBundle(rawList, byCode);
        } catch (Exception e) {
            log.debug("市场观察读取五源资讯库跳过，将回退实时流：{}", e.getMessage());
            return new RadarNewsBundle(List.of(), Map.of());
        }
    }

    private static Map<String, List<PulseNewsItem>> mapRadarImpactsToSpecs(
            List<EtfSpec> allSpecs, Map<String, List<PulseNewsItem>> byCanonical) {
        if (byCanonical == null || byCanonical.isEmpty()) return Map.of();
        Map<String, List<PulseNewsItem>> out = new HashMap<>();
        for (EtfSpec spec : allSpecs) {
            List<PulseNewsItem> direct = byCanonical.get(spec.code());
            if (direct != null && !direct.isEmpty()) {
                out.put(spec.code(), direct);
                continue;
            }
            String canon = NewsRadarRuleEngine.canonicalTargetCode(spec.code(), spec.name());
            if (canon != null && byCanonical.containsKey(canon)) {
                out.put(spec.code(), byCanonical.get(canon));
            }
        }
        return out;
    }

    private Map<String, List<RawNews>> fetchSupplementalEtfNews(
            List<EtfSpec> allSpecs,
            List<RawNews> globalRawFeed,
            Map<String, List<PulseNewsItem>> preMappedByEtf) {
        Map<String, List<RawNews>> extra = new LinkedHashMap<>();
        List<PulseNewsItem> cleanedGlobal = MarketPulseRuleEngine.cleanAndDeduplicateNews(globalRawFeed, false);

        List<EtfSpec> prioritized = new ArrayList<>();
        for (EtfSpec s : allSpecs) {
            if (MarketPulseRuleEngine.CAT_CUSTOM.equals(s.category())) prioritized.add(s);
        }
        for (EtfSpec s : allSpecs) {
            if (!MarketPulseRuleEngine.CAT_CUSTOM.equals(s.category())) prioritized.add(s);
        }

        int fetchedCount = 0;
        for (EtfSpec spec : prioritized) {
            if (fetchedCount >= MAX_SUPPLEMENT_NEWS_ETFS) break;
            List<PulseNewsItem> alreadyMapped = preMappedByEtf.get(spec.code());
            if (alreadyMapped != null && !alreadyMapped.isEmpty()) continue;
            if (hasDirectHit(cleanedGlobal, spec.keywords())) continue;
            String keyword = spec.keywords().isEmpty() ? spec.name() : spec.keywords().get(0);
            List<RawNews> found = pulseClient.fetchEastMoneyNewsWithContent(keyword, 4);
            if (!found.isEmpty()) {
                extra.put(spec.code(), found);
            }
            fetchedCount++;
        }
        return extra;
    }

    private static boolean hasDirectHit(List<PulseNewsItem> feed, List<String> keywords) {
        if (feed.isEmpty() || keywords.isEmpty()) return false;
        for (PulseNewsItem item : feed) {
            String text = (item.title() + " " + item.content()).toLowerCase(Locale.ROOT);
            for (String kw : keywords) {
                if (kw != null && !kw.isBlank() && text.contains(kw.toLowerCase(Locale.ROOT))) {
                    return true;
                }
            }
        }
        return false;
    }

    // ==================================================================
    // DeepSeek AI 消息面增强研判
    // ==================================================================

    private AiEnhancement tryAiEnhancement(PulseSnapshot base) {
        if (aiClientService == null) return null;
        try {
            String systemPrompt = """
                    你是客观严谨的 ETF 消息面研判助手。请严格基于用户提供的【实时大盘数据】与【已抓取的真实财经消息】，对大盘主线和每只 ETF 的短线消息面倾向做出结构化归纳。
                    必须只输出合法 JSON 对象，不要输出 Markdown 代码块或任何额外解释文字。
                    JSON 结构如下：
                    {
                      "marketHeadline": "一句话概括今日大盘走势与核心消息面主线（20~80字）",
                      "etfs": {
                        "510300": {
                          "signal": "BULLISH 或 BEARISH 或 WAIT",
                          "headline": "简明倾向标题（8~24字）",
                          "rationale": "结合提供的新闻事实与当日盘面涨跌说明原因（30~110字）",
                          "catalysts": ["关键驱动1", "关键驱动2"]
                        }
                      }
                    }
                    硬性纪律：
                    1. signal 只能取 BULLISH（利好）、BEARISH（利空）、WAIT（震荡等待）三者之一；当利好消息遇到当日盘面显著下跌或冲高回落、或多空交织、或无明确专属催化时，优先选 WAIT。
                    2. 只能引用输入中真实存在的消息与数字，严禁编造未出现的政策或数据。
                    3. 严禁出现目标价、必涨、稳赚、满仓、梭哈、翻倍等承诺或激进荐股词汇。
                    """;

            String userPayload = buildAiInputFacts(base);
            String rawReply = aiClientService.chat(
                    List.of(new AiMessage("system", systemPrompt), new AiMessage("user", userPayload)),
                    0.2,
                    2000,
                    aiTimeoutMs
            );
            return parseAiEnhancement(rawReply);
        } catch (Exception e) {
            log.warn("ETF 消息面 AI 增强研判异常，已自动回退规则结论：{}", e.getMessage());
            return null;
        }
    }

    private static String buildAiInputFacts(PulseSnapshot base) {
        StringBuilder sb = new StringBuilder();
        sb.append("【市场时间与状态】").append(base.marketDate()).append(" ").append(base.marketStatusLabel()).append("\n");
        MarketOverview ov = base.overview();
        sb.append("【大盘指数】");
        for (IndexCard idx : ov.indices()) {
            if (idx.price() != null) {
                sb.append(idx.name()).append(" ").append(idx.price())
                        .append("(").append(idx.pctChange()).append("%)；");
            }
        }
        sb.append("\n");
        if (ov.turnover() != null && ov.turnover().totalAmountYi() != null) {
            sb.append("【成交量能】").append(ov.turnover().totalAmountYi()).append("亿 ")
                    .append(ov.turnover().changeLabel()).append("\n");
        }
        if (ov.breadth() != null && ov.breadth().available()) {
            sb.append("【涨跌家数】涨 ").append(ov.breadth().upCount())
                    .append(" / 跌 ").append(ov.breadth().downCount()).append("\n");
        }
        sb.append("【今日焦点要闻】\n");
        for (PulseNewsItem spot : ov.spotlightNews()) {
            sb.append("- [").append(spot.tierLabel()).append("] ").append(spot.title()).append("\n");
        }
        sb.append("【待研判 ETF 及已关联消息】\n");
        for (EtfPulseCard card : base.etfs()) {
            sb.append("* ").append(card.code()).append(" ").append(card.name())
                    .append(" | 现价涨跌: ").append(card.pctChange() == null ? "未知" : (card.pctChange() + "%"))
                    .append(" | 量价: ").append(card.tapeVerify() == null ? "" : card.tapeVerify().verifyLabel())
                    .append(" | 规则初判: ").append(card.signal()).append("\n");
            for (PulseNewsItem n : card.news()) {
                sb.append("  - [").append(n.tier()).append("/").append(n.polarityLabel()).append("] ")
                        .append(n.title()).append("\n");
            }
        }
        return sb.toString();
    }

    static AiEnhancement parseAiEnhancement(String rawReply) {
        if (AiClientService.isErrorReply(rawReply)) return null;
        String trimmed = rawReply.trim();
        String jsonCandidate = extractJsonObject(trimmed);
        if (jsonCandidate == null) return null;
        try {
            JsonNode root = new ObjectMapper().readTree(jsonCandidate);
            if (!root.isObject()) return null;
            String marketHeadline = root.path("marketHeadline").asText(null);
            Map<String, AiEtfOpinion> opinions = new LinkedHashMap<>();
            JsonNode etfsNode = root.path("etfs");
            if (etfsNode.isObject()) {
                Iterator<Map.Entry<String, JsonNode>> fields = etfsNode.fields();
                while (fields.hasNext()) {
                    Map.Entry<String, JsonNode> entry = fields.next();
                    JsonNode item = entry.getValue();
                    if (!item.isObject()) continue;
                    List<String> catalysts = new ArrayList<>();
                    JsonNode catArr = item.path("catalysts");
                    if (catArr.isArray()) {
                        for (JsonNode c : catArr) {
                            String txt = c.asText("").trim();
                            if (!txt.isEmpty()) catalysts.add(txt);
                        }
                    }
                    opinions.put(entry.getKey().trim(), new AiEtfOpinion(
                            item.path("signal").asText(null),
                            item.path("headline").asText(null),
                            item.path("rationale").asText(null),
                            catalysts
                    ));
                }
            }
            if ((marketHeadline == null || marketHeadline.isBlank()) && opinions.isEmpty()) {
                return null;
            }
            return new AiEnhancement(marketHeadline, opinions);
        } catch (Exception e) {
            return null;
        }
    }

    private static String extractJsonObject(String text) {
        int first = text.indexOf('{');
        int last = text.lastIndexOf('}');
        if (first < 0 || last <= first) return null;
        return text.substring(first, last + 1);
    }

    // ==================================================================
    // 盘中重磅哨兵定时巡检 & 每日收盘自动归档
    // ==================================================================

    /** 盘中每 5 分钟轻量巡检一次重磅突发与 ETF 剧烈异动（不调计费 LLM，零骚扰高阈值外推）。 */
    @Scheduled(cron = "${market.pulse.sentinel-cron:20 */5 9-15 * * MON-FRI}", zone = "Asia/Shanghai")
    public void scheduledIntradaySentinel() {
        LocalDateTime now = LocalDateTime.now(clock);
        if (!ChinaTradingCalendar.isTradingDay(now.toLocalDate())) {
            return;
        }
        if (alertSentinel == null || !MarketPulseAlertSentinel.isIntradayWatchWindow(now)) {
            return;
        }
        try {
            snapshot(List.of(), false, false);
        } catch (Exception e) {
            log.debug("盘中突发哨兵例行巡检跳过：{}", e.getMessage());
        }
    }

    @Scheduled(cron = "${market.pulse.daily-cron:0 38 15 * * MON-FRI}", zone = "Asia/Shanghai")
    public void scheduledDailyArchive() {
        if (!dailyArchiveEnabled) {
            return;
        }
        LocalDate today = LocalDate.now(clock);
        if (!ChinaTradingCalendar.isTradingDay(today)) {
            log.info("每日大盘与 ETF 消息面归档跳过：{}（{}）", today, ChinaTradingCalendar.nonTradingReason(today));
            return;
        }
        try {
            ArchiveOutcome outcome = archiveDailyReportWithOutcome("scheduled-" + today);
            log.info("每日大盘与 ETF 消息面归档任务完成 status={} saved={} journalCount={}",
                    outcome.status(), outcome.saved(), outcome.journalCount());
        } catch (Exception e) {
            log.warn("每日大盘与 ETF 消息面定时归档失败：{}", e.getMessage(), e);
        }
    }

    private final Object archiveLock = new Object();
    private volatile LocalDate lastFinalizedArchiveDate;

    /** 只读审计正式回测账本干净样本进度与历史存量异常分布（零写库、零删改）。 */
    public MarketPulseDTO.JournalAuditView auditJournalReadOnly() {
        if (journalService == null) {
            return MarketPulseJournalService.summarizeAuditRows(
                    List.of(), MarketPulseJournalService.CLEAN_JOURNAL_CUTOFF_DATE);
        }
        return journalService.auditJournalReadOnly();
    }

    /**
     * 获取「行业/ETF 利好利空多周期验证复盘看板」：
     * 零外呼复用本地已收盘同源日线（含沪深300ETF 510300 基准）自动回填到期周期，
     * 返回 T+1/3/5/10/20/60 绝对涨跌、相对沪深300超额、估值区间对照、行业板块与逐笔台账。
     */
    public MarketPulseDTO.SignalTrackingDashboardView signalTrackingDashboard(
            boolean includeLegacy, boolean demoReadOnly) {
        if (journalService == null) {
            return MarketPulseJournalService.buildTrackingDashboard(
                    List.of(), MarketPulseJournalService.CLEAN_JOURNAL_CUTOFF_DATE, includeLegacy);
        }
        LocalDateTime now = LocalDateTime.now(clock);
        List<String> trackedCodes = new ArrayList<>(journalService.listTrackedEtfCodes());
        if (!trackedCodes.contains(MarketPulseJournalService.BENCHMARK_ETF_CODE)) {
            trackedCodes.add(MarketPulseJournalService.BENCHMARK_ETF_CODE);
        }
        Map<String, List<PricePositionCalculator.Bar>> closedSeries =
                loadClosedLocalEtfSeries(trackedCodes, now);
        return journalService.loadTrackingDashboard(closedSeries, includeLegacy, !demoReadOnly);
    }

    /** 向后兼容布尔入口：仅正式归档落库成功时返回 true。 */
    public boolean archiveDailyReport(String runId) {
        return archiveDailyReportWithOutcome(runId).saved();
    }

    /**
     * 正式收盘日报与历史信号账本唯一官方定稿入口：
     * <ul>
     *   <li>严格校验交易日历、15:00 后收盘态、原始报价真实收盘时间戳与 ETF 行情完整性；</li>
     *   <li>基于业务日期与 DB 持久化记录双重幂等（重启后仍可防重、跨日手动归档永不误撞 key）；</li>
     *   <li>日报正文与 {@code market_pulse_signal_journal} 使用同一份最终研判快照，保存失败则绝不写账本。</li>
     * </ul>
     */
    public ArchiveOutcome archiveDailyReportWithOutcome(String runId) {
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDate today = now.toLocalDate();

        if (!ChinaTradingCalendar.isTradingDay(today)) {
            String reason = ChinaTradingCalendar.nonTradingReason(today);
            return new ArchiveOutcome(
                    false, MarketPulseDTO.ARCHIVE_NON_TRADING_DAY, EDITION_MARKET_PULSE,
                    today.toString(), false, 0,
                    "今日为休市日（" + reason + "），不执行正式收盘归档，避免覆盖上一交易日正式日报与账本");
        }

        if (now.toLocalTime().isBefore(MARKET_CLOSE_TIME)) {
            return new ArchiveOutcome(
                    false, MarketPulseDTO.ARCHIVE_NOT_CLOSED, EDITION_MARKET_PULSE,
                    today.toString(), false, 0,
                    "当前尚未收盘（需交易日 15:00 后收盘行情就绪），盘中仅支持预览参考日报，不可写入正式日报与回测账本");
        }

        synchronized (archiveLock) {
            boolean alreadyFinalized = today.equals(lastFinalizedArchiveDate)
                    || (reportService != null && reportService.publicReportExists(EDITION_MARKET_PULSE, today));
            if (alreadyFinalized) {
                lastFinalizedArchiveDate = today;
                log.info("今日 {} 正式消息面日报已定稿，跳过重复归档 runId={}", today, runId);
                return new ArchiveOutcome(
                        false, MarketPulseDTO.ARCHIVE_ALREADY_FINALIZED, EDITION_MARKET_PULSE,
                        today.toString(), false, 0,
                        "今日（" + today + "）正式收盘日报与历史信号已定稿归档，无需重复归档");
            }

            ComputedSnapshot computed = computeFreshSnapshotInternal(now, List.of(), true, true, false);
            PulseSnapshot snap = computed.snapshot();
            Map<String, RawQuote> rawQuotes = computed.rawQuotes();

            String notReadyReason = validateClosedQuotesForOfficialArchive(today, rawQuotes, snap);
            if (notReadyReason != null) {
                log.warn("正式消息面归档被行情完整性门禁拦截 date={} reason={}", today, notReadyReason);
                return new ArchiveOutcome(
                        false, MarketPulseDTO.ARCHIVE_DATA_NOT_READY, EDITION_MARKET_PULSE,
                        today.toString(), false, 0,
                        "收盘行情尚未就绪：" + notReadyReason + "，本次未写入正式日报与回测账本，请稍后重试");
            }

            List<EtfPulseCard> eligibleJournalCards = filterClosedQuoteReadyCards(snap.etfs(), rawQuotes, today);
            if (eligibleJournalCards.isEmpty()) {
                return new ArchiveOutcome(
                        false, MarketPulseDTO.ARCHIVE_DATA_NOT_READY, EDITION_MARKET_PULSE,
                        today.toString(), false, 0,
                        "收盘行情尚未就绪：未获取到当日（" + today + "）15:00 有效收盘 ETF 报价，本次未写入正式日报与账本");
            }

            String title = "大盘与 ETF 消息面研判日报 · " + today;
            String summary = buildReportSummary(snap);
            String markdown = renderDailyMarkdown(snap);
            String effectiveRunId = buildStableArchiveRunId(runId, today);

            boolean saved;
            try {
                saved = reportService.saveReport(
                        today, EDITION_MARKET_PULSE, title, markdown, summary, effectiveRunId);
            } catch (RuntimeException e) {
                log.error("正式消息面日报保存异常 date={} runId={}", today, effectiveRunId, e);
                return new ArchiveOutcome(
                        false, MarketPulseDTO.ARCHIVE_FAILED, EDITION_MARKET_PULSE,
                        today.toString(), false, 0,
                        "正式日报落库失败：" + e.getMessage());
            }

            if (!saved) {
                boolean existsNow = reportService != null && reportService.publicReportExists(EDITION_MARKET_PULSE, today);
                if (existsNow) {
                    lastFinalizedArchiveDate = today;
                    return new ArchiveOutcome(
                            false, MarketPulseDTO.ARCHIVE_ALREADY_FINALIZED, EDITION_MARKET_PULSE,
                            today.toString(), false, 0,
                            "今日（" + today + "）正式收盘日报已由其他通道完成定稿");
                }
                return new ArchiveOutcome(
                        false, MarketPulseDTO.ARCHIVE_FAILED, EDITION_MARKET_PULSE,
                        today.toString(), false, 0,
                        "正式日报保存未生效，未写入回测账本，请稍后重试");
            }

            int journalCount = 0;
            if (journalService != null) {
                journalCount = journalService.recordSignalsIfAbsent(today, eligibleJournalCards);
                // 收盘归档顺手用本地已收盘日线自动结算历史上新到期的 T+1~T+60 与相对沪深300超额
                try {
                    List<String> trackedCodes = new ArrayList<>(journalService.listTrackedEtfCodes());
                    if (!trackedCodes.contains(MarketPulseJournalService.BENCHMARK_ETF_CODE)) {
                        trackedCodes.add(MarketPulseJournalService.BENCHMARK_ETF_CODE);
                    }
                    Map<String, List<PricePositionCalculator.Bar>> closedForSettle =
                            loadClosedLocalEtfSeries(trackedCodes, now);
                    journalService.loadTrackingDashboard(closedForSettle, true, true);
                } catch (Exception e) {
                    log.debug("收盘归档后自动结算历史多周期信号跳过：{}", e.getMessage());
                }
            }
            lastFinalizedArchiveDate = today;

            // 将已定稿的默认快照回填短时缓存，确保页面立即读取与归档一致
            if (cache.size() >= MAX_CACHE_KEYS && !cache.containsKey("ai:")) {
                cache.clear();
            }
            cache.put("ai:", new CacheEntry(snap, now));

            return new ArchiveOutcome(
                    true, MarketPulseDTO.ARCHIVE_SAVED, EDITION_MARKET_PULSE,
                    today.toString(), journalCount > 0, journalCount,
                    "今日（" + today + "）大盘与 ETF 消息面正式日报已归档，并定稿 "
                            + journalCount + " 只 ETF 收盘信号入回测账本");
        }
    }

    /** 只读参考日报预览：盘中/任意时段均可查看完整渲染版日报，绝不落库且绝不写入历史回测账本。 */
    public ReportPreviewView previewDailyReport(List<String> customCodes) {
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDate today = now.toLocalDate();
        PulseSnapshot snap = snapshot(customCodes, false, true, false);

        boolean canFinalize = true;
        String blockReason = null;
        if (!ChinaTradingCalendar.isTradingDay(today)) {
            canFinalize = false;
            blockReason = "今日为休市日（" + ChinaTradingCalendar.nonTradingReason(today) + "），仅支持只读预览参考日报";
        } else if (now.toLocalTime().isBefore(MARKET_CLOSE_TIME)) {
            canFinalize = false;
            blockReason = "当前为盘中/盘前时段（尚未收盘），仅支持只读预览参考日报，15:00 收盘后开放正式归档";
        } else if (today.equals(lastFinalizedArchiveDate)
                || (reportService != null && reportService.publicReportExists(EDITION_MARKET_PULSE, today))) {
            canFinalize = false;
            blockReason = "今日（" + today + "）正式收盘日报已定稿归档";
        }

        String titlePrefix = ("CLOSED".equals(snap.marketStatus()) && today.toString().equals(snap.marketDate()))
                ? "大盘与 ETF 消息面研判日报 · "
                : "大盘与 ETF 消息面参考预览 · ";
        return new ReportPreviewView(
                titlePrefix + snap.marketDate(),
                snap.marketDate(),
                snap.marketStatus(),
                snap.marketStatusLabel(),
                snap.generatedAt(),
                buildReportSummary(snap),
                renderDailyMarkdown(snap),
                canFinalize,
                blockReason
        );
    }

    static String buildStableArchiveRunId(String runId, LocalDate today) {
        if (runId == null || runId.isBlank()) {
            return "official-" + today;
        }
        String trimmed = runId.trim();
        if ("manual-admin".equals(trimmed) || "manual-cli".equals(trimmed)) {
            return trimmed + "-" + today;
        }
        return trimmed;
    }

    static String validateClosedQuotesForOfficialArchive(
            LocalDate today, Map<String, RawQuote> rawQuotes, PulseSnapshot snap) {
        if (snap == null || !"CLOSED".equals(snap.marketStatus())) {
            return "市场状态尚未切换为已收盘";
        }
        if (rawQuotes == null || rawQuotes.isEmpty()) {
            return "未获取到实时行情数据";
        }
        RawQuote sh = rawQuotes.get("sh000001");
        if (!isClosedQuoteReadyForDate(sh, today)) {
            return "上证指数尚未返回今日（" + today + "）15:00 收盘行情";
        }
        RawQuote sz = rawQuotes.get("sz399001");
        if (sz != null && sz.quoteTime() != null && !isClosedQuoteReadyForDate(sz, today)) {
            return "深证成指行情时间尚未达到今日（" + today + "）收盘";
        }
        return null;
    }

    static boolean isClosedQuoteReadyForDate(RawQuote q, LocalDate today) {
        if (q == null || today == null) return false;
        if (q.price() == null || q.price().signum() <= 0) return false;
        if (q.quoteTime() == null) return false;
        return today.equals(q.quoteTime().toLocalDate())
                && !q.quoteTime().toLocalTime().isBefore(CLOSED_QUOTE_FLOOR);
    }

    private static List<EtfPulseCard> filterClosedQuoteReadyCards(
            List<EtfPulseCard> cards, Map<String, RawQuote> rawQuotes, LocalDate today) {
        if (cards == null || cards.isEmpty() || rawQuotes == null || rawQuotes.isEmpty()) return List.of();
        List<EtfPulseCard> out = new ArrayList<>();
        for (EtfPulseCard card : cards) {
            if (card == null || card.symbol() == null) continue;
            if (card.price() == null || card.price().signum() <= 0) continue;
            RawQuote q = rawQuotes.get(card.symbol());
            if (isClosedQuoteReadyForDate(q, today)) {
                out.add(card);
            }
        }
        return List.copyOf(out);
    }

    static String buildReportSummary(PulseSnapshot snap) {
        StringBuilder sb = new StringBuilder();
        sb.append(snap.overview().marketHeadline());
        sb.append("｜主流 ETF 消息面：利好 ").append(snap.signalSummary().bullishCount())
                .append(" 只、震荡等待 ").append(snap.signalSummary().waitCount())
                .append(" 只、利空 ").append(snap.signalSummary().bearishCount()).append(" 只。");
        return MarketPulseRuleEngine.truncateText(sb.toString(), 220);
    }

    public static String renderDailyMarkdown(PulseSnapshot snap) {
        StringBuilder md = new StringBuilder();
        MarketOverview ov = snap.overview();

        md.append("## 一、大盘点位与市场情绪（").append(snap.marketDate()).append(" ")
                .append(snap.weekdayLabel()).append(" · ").append(snap.marketStatusLabel()).append("）\n\n");
        md.append("> **市场主线**：").append(ov.marketHeadline()).append("\n\n");

        md.append("| 指数 | 最新点位 | 涨跌额 | 涨跌幅 | 成交额(亿) |\n");
        md.append("| --- | ---: | ---: | ---: | ---: |\n");
        for (IndexCard idx : ov.indices()) {
            md.append("| ").append(idx.name())
                    .append(" | ").append(fmtNum(idx.price()))
                    .append(" | ").append(fmtSigned(idx.changeAmount(), ""))
                    .append(" | ").append(fmtSigned(idx.pctChange(), "%"))
                    .append(" | ").append(fmtNum(idx.amountYi()))
                    .append(" |\n");
        }
        md.append("\n");

        if (ov.globalBenchmarks() != null && !ov.globalBenchmarks().isEmpty()) {
            md.append("**全球隔夜与跨市场风向**：");
            List<String> gParts = new ArrayList<>();
            for (GlobalBenchmarkCard g : ov.globalBenchmarks()) {
                String t = g.quoteTimeBeijing() != null && g.quoteTimeBeijing().length() >= 16
                        ? " @" + g.quoteTimeBeijing().substring(5, 16)
                        : (g.quoteTime() != null && g.quoteTime().length() >= 16
                            ? " @" + g.quoteTime().substring(5, 16)
                            : "");
                gParts.add(g.name() + " " + fmtNum(g.price()) + "（" + fmtSigned(g.pctChange(), "%") + t + "）");
            }
            md.append(String.join(" ｜ ", gParts)).append("\n\n");
        }

        if (ov.turnover() != null) {
            if (ov.turnover().historicalFallback()) {
                md.append("- **沪深两市成交额**：实时数据缺失");
                if (ov.turnover().referenceAmountYi() != null) {
                    md.append("（历史收盘参考");
                    if (ov.turnover().referenceDate() != null) {
                        md.append(" ").append(ov.turnover().referenceDate());
                    }
                    md.append(" ").append(ov.turnover().referenceAmountYi()).append(" 亿，暂不计算放缩量与量能温度）");
                }
                md.append("\n");
            } else if (ov.turnover().totalAmountYi() != null) {
                md.append("- **沪深两市成交额**：").append(ov.turnover().totalAmountYi()).append(" 亿");
                if (ov.turnover().bjAmountYi() != null) {
                    md.append("（含北证50 共 ").append(ov.turnover().totalAmountYi().add(ov.turnover().bjAmountYi())).append(" 亿）");
                }
                if (ov.turnover().changeLabel() != null && !ov.turnover().changeLabel().isBlank()) {
                    md.append(" · ").append(ov.turnover().changeLabel());
                }
                if (ov.turnover().temperatureLabel() != null && !ov.turnover().temperatureLabel().isBlank()) {
                    md.append(" · ").append(ov.turnover().temperatureLabel());
                }
                md.append("\n");
            }
        }
        if (ov.breadth() != null && ov.breadth().available()) {
            md.append("- **全市场涨跌家数**：涨 ").append(ov.breadth().upCount())
                    .append(" / 平 ").append(ov.breadth().flatCount())
                    .append(" / 跌 ").append(ov.breadth().downCount()).append("\n");
        }
        if (ov.netInflowYi() != null && (ov.netInflowStatus() == null || "LIVE".equals(ov.netInflowStatus()))) {
            md.append("- **大盘主力资金净流向**：").append(fmtSigned(ov.netInflowYi(), " 亿"));
            if (ov.netInflowDate() != null && !ov.netInflowDate().isBlank()) {
                md.append("（").append(ov.netInflowDate()).append("）");
            }
            md.append("\n");
        } else if ("FALLBACK_HISTORY".equals(ov.netInflowStatus()) || "ALL_ZERO_INIT".equals(ov.netInflowStatus())) {
            md.append("- **大盘主力资金净流向**：当日实时资金流暂缺");
            if (ov.netInflowReferenceYi() != null && ov.netInflowDate() != null) {
                md.append("（仅保留 ").append(ov.netInflowDate()).append(" 历史参考 ")
                        .append(fmtSigned(ov.netInflowReferenceYi(), " 亿")).append("，未计入今日实时）");
            }
            md.append("\n");
        }
        if (ov.styleCompare() != null && ov.styleCompare().largePctChange() != null) {
            md.append("- **大小盘对比**：").append(ov.styleCompare().largeLabel()).append(" ")
                    .append(fmtSigned(ov.styleCompare().largePctChange(), "%")).append(" vs ")
                    .append(ov.styleCompare().smallLabel()).append(" ")
                    .append(fmtSigned(ov.styleCompare().smallPctChange(), "%"))
                    .append("（").append(ov.styleCompare().verdictLabel()).append("）\n");
        }
        md.append("\n");

        if (!ov.spotlightNews().isEmpty()) {
            md.append("## 二、今日重点大盘消息面\n\n");
            for (PulseNewsItem item : ov.spotlightNews()) {
                md.append("- [").append(item.tierLabel()).append("] **").append(escapeMd(item.title())).append("**");
                if (!item.publishedAt().isBlank()) {
                    md.append("（").append(item.source()).append(" · ").append(item.publishedAt()).append("）");
                }
                if (item.url() != null && !item.url().isBlank()) {
                    md.append(" [查看原文](").append(item.url()).append(")");
                }
                md.append("\n");
            }
            md.append("\n");
        }

        md.append("## 三、主流 ETF 消息面 × 估值四象限总览（利好 ").append(snap.signalSummary().bullishCount())
                .append(" / 震荡等待 ").append(snap.signalSummary().waitCount())
                .append(" / 利空 ").append(snap.signalSummary().bearishCount()).append("）\n\n");
        md.append("| ETF | 最新价 | 涨跌幅 | 消息面倾向 | 估值四象限 | 折溢价/量价 |\n");
        md.append("| --- | ---: | ---: | :---: | --- | --- |\n");
        for (EtfPulseCard c : snap.etfs()) {
            ValuationQuadrantView q = c.quadrant();
            PremiumRiskView pr = c.premiumRisk();
            String extraCol = (pr != null && ("WARN".equals(pr.level()) || "DANGER".equals(pr.level())))
                    ? pr.label()
                    : (c.tapeVerify() == null ? "--" : c.tapeVerify().verifyLabel());
            md.append("| ").append(c.code()).append(" ").append(c.name())
                    .append(" | ").append(fmtNum(c.price()))
                    .append(" | ").append(fmtSigned(c.pctChange(), "%"))
                    .append(" | **").append(c.signalLabel()).append("**")
                    .append(" | ").append(q == null ? "--" : q.quadrantLabel())
                    .append(" | ").append(escapeMd(extraCol))
                    .append(" |\n");
        }
        md.append("\n");

        md.append("## 四、各 ETF 详细消息面解读与对应新闻\n\n");
        for (EtfPulseCard c : snap.etfs()) {
            md.append("### ").append(c.name()).append("（").append(c.code()).append("） · 【")
                    .append(c.signalLabel()).append("】");
            if (c.quadrant() != null && !"UNAVAILABLE".equals(c.quadrant().quadrantCode())) {
                md.append(" · ").append(c.quadrant().quadrantLabel());
            }
            md.append("\n\n");
            md.append("- **研判依据**：").append(c.rationale()).append("\n");
            if (c.quadrant() != null) {
                md.append("- **估值共振**：").append(c.quadrant().actionHint()).append("\n");
            }
            for (PulseNewsItem n : c.news()) {
                md.append("  - [").append(n.tierLabel()).append(" / ").append(n.polarityLabel()).append("] ")
                        .append(escapeMd(n.title()));
                if (!n.publishedAt().isBlank()) {
                    md.append("（").append(n.source()).append(" ").append(n.publishedAt()).append("）");
                }
                if (n.url() != null && !n.url().isBlank()) {
                    md.append(" [详情原文](").append(n.url()).append(")");
                }
                md.append("\n");
            }
            md.append("\n");
        }

        md.append("---\n\n> ").append(snap.disclaimer()).append("\n");
        return md.toString();
    }

    static List<String> normalizeCustomCodes(List<String> rawCodes) {
        return normalizeCustomCodesWithMeta(rawCodes).accepted();
    }

    static NormalizedCustomCodes normalizeCustomCodesWithMeta(List<String> rawCodes) {
        if (rawCodes == null || rawCodes.isEmpty()) {
            return new NormalizedCustomCodes(List.of(), List.of());
        }
        Set<String> defaultSet = new LinkedHashSet<>();
        for (EtfSpec d : MarketPulseRuleEngine.DEFAULT_ETFS) {
            defaultSet.add(d.code());
        }
        Set<String> accepted = new LinkedHashSet<>();
        Set<String> truncated = new LinkedHashSet<>();
        for (String raw : rawCodes) {
            if (raw == null) continue;
            for (String token : raw.split("[,，\\s]+")) {
                String c = token.trim();
                if (c.isEmpty() || defaultSet.contains(c)) continue;
                if (MarketPulseRuleEngine.etfSymbolOf(c) != null) {
                    if (accepted.size() < MAX_CUSTOM_CODES) {
                        accepted.add(c);
                    } else if (!accepted.contains(c)) {
                        truncated.add(c);
                    }
                }
            }
        }
        return new NormalizedCustomCodes(List.copyOf(accepted), List.copyOf(truncated));
    }

    private boolean isFresh(LocalDateTime cachedAt, LocalDateTime now) {
        long ttl = ScreenerCache.isTradingHours(now.toLocalTime()) ? intradayTtlMinutes : offHoursTtlMinutes;
        return !now.isAfter(cachedAt.plusMinutes(ttl));
    }

    private LocalDate parseDateOrToday(String raw) {
        if (raw != null && !raw.isBlank()) {
            try {
                return LocalDate.parse(raw.trim());
            } catch (RuntimeException ignored) {
            }
        }
        return LocalDate.now(clock);
    }

    private static String fmtNum(BigDecimal v) {
        return v == null ? "--" : v.toPlainString();
    }

    private static String fmtSigned(BigDecimal v, String suffix) {
        if (v == null) return "--";
        return (v.signum() > 0 ? "+" : "") + v.toPlainString() + suffix;
    }

    private static String escapeMd(String s) {
        if (s == null) return "";
        return s.replace("|", "\\|").replace("\n", " ");
    }
}

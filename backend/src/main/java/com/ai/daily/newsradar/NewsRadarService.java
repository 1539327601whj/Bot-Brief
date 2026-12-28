package com.ai.daily.newsradar;

import com.ai.daily.newsradar.NewsRadarCrawlerClient.RawCrawledNews;
import com.ai.daily.newsradar.NewsRadarCrawlerClient.SourceFetchBatch;
import com.ai.daily.newsradar.NewsRadarDTO.AiRefineResponse;
import com.ai.daily.newsradar.NewsRadarDTO.AiSummaryRequest;
import com.ai.daily.newsradar.NewsRadarDTO.AiSummaryResponse;
import com.ai.daily.newsradar.NewsRadarDTO.CalendarMonitorResultResponse;
import com.ai.daily.newsradar.NewsRadarDTO.CatalogResponse;
import com.ai.daily.newsradar.NewsRadarDTO.CrawlResultResponse;
import com.ai.daily.newsradar.NewsRadarDTO.CrawlSourceStatus;
import com.ai.daily.newsradar.NewsRadarDTO.FeedStats;
import com.ai.daily.newsradar.NewsRadarDTO.ImpactTarget;
import com.ai.daily.newsradar.NewsRadarDTO.MacroCalendarResponse;
import com.ai.daily.newsradar.NewsRadarDTO.NewsItemView;
import com.ai.daily.newsradar.NewsRadarDTO.NewsRadarFeedResponse;
import com.ai.daily.newsradar.NewsRadarDTO.OccurredCalendarResponse;
import com.ai.daily.newsradar.NewsRadarDTO.TargetCatalogItem;
import com.ai.daily.newsradar.NewsRadarDTO.TargetHeatItem;
import com.ai.daily.newsradar.NewsRadarRepository.StoredNewsRow;
import com.ai.daily.newsradar.NewsRadarRepository.UpsertSummary;
import com.ai.daily.newsradar.NewsRadarRuleEngine.AnalyzedNews;
import com.ai.daily.newsradar.NewsRadarRuleEngine.BatchAnalyzeResult;
import com.ai.daily.newsradar.NewsRadarRuleEngine.TargetSpec;
import com.ai.daily.portfolio.PortfolioRepository;
import com.ai.daily.portfolio.PortfolioRepository.HoldingRow;
import com.ai.daily.portfolio.WatchlistService;
import com.ai.daily.screener.ChinaTradingCalendar;
import com.ai.daily.service.AiClientService;
import com.ai.daily.service.AiClientService.AiMessage;
import com.ai.daily.warehouse.WarehouseRepository;
import com.ai.daily.warehouse.WarehouseRows;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.lang.Nullable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 「实时资讯雷达」核心编排服务（ADR-026）。
 *
 * <p>职责：
 * <ol>
 *   <li>定时 + 手动多源实时抓取（新浪 7×24 + 同花顺 7×24 + 华尔街见闻 7×24），幂等入库与跨源印证合并；</li>
 *   <li>按日期/区间 + 单选或多选 ETF + 用户持仓 + 利好/利空方向 + 重要度 + 来源 + 关键词精准检索；</li>
 *   <li>双区输出：上区「最重要且目前有效」、下区「由近及远时间线」；</li>
 *   <li>一键 DeepSeek 聚焦总结当前筛选资讯（含合规拦截与纯规则降级）。</li>
 * </ol>
 */
@Slf4j
@Service
public class NewsRadarService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter DT_SEC_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final int RETENTION_DAYS = 30;
    private static final int MIN_MANUAL_CRAWL_GAP_SECONDS = 15;

    private final NewsRadarCrawlerClient crawlerClient;
    private final NewsRadarRepository repository;
    private final PortfolioRepository portfolioRepository;
    private final AiClientService aiClientService;
    @Nullable
    private final NewsRadarAiRefiner aiRefiner;
    @Nullable
    private final NewsRadarBreakingAlertService breakingAlertService;
    @Nullable
    private final MacroCalendarService macroCalendarService;
    @Nullable
    private final MacroCalendarMonitorService macroCalendarMonitorService;
    @Nullable
    private final WarehouseRepository warehouseRepository;
    @Nullable
    private final WatchlistService watchlistService;
    @Nullable
    private final NewsKeywordWatchRepository keywordWatchRepository;
    private final Clock clock;
    private final boolean schedulerEnabled;
    private final int aiTimeoutMs;

    private final Object crawlLock = new Object();
    private volatile LocalDateTime lastCrawlTime;
    private final AtomicBoolean noisePurgedOnce = new AtomicBoolean(false);
    private final Map<String, CrawlSourceStatus> sourceStatusMap = new ConcurrentHashMap<>();
    private final ExecutorService asyncPostWorker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "news-radar-post-worker");
        t.setDaemon(true);
        return t;
    });

    @Autowired
    public NewsRadarService(
            NewsRadarCrawlerClient crawlerClient,
            NewsRadarRepository repository,
            PortfolioRepository portfolioRepository,
            AiClientService aiClientService,
            @Nullable NewsRadarAiRefiner aiRefiner,
            @Nullable NewsRadarBreakingAlertService breakingAlertService,
            @Nullable MacroCalendarService macroCalendarService,
            @Nullable MacroCalendarMonitorService macroCalendarMonitorService,
            @Nullable WarehouseRepository warehouseRepository,
            @Nullable WatchlistService watchlistService,
            @Nullable NewsKeywordWatchRepository keywordWatchRepository,
            @Value("${news.radar.scheduler-enabled:true}") boolean schedulerEnabled,
            @Value("${news.radar.ai-timeout-ms:20000}") int aiTimeoutMs) {
        this(crawlerClient, repository, portfolioRepository, aiClientService,
                aiRefiner, breakingAlertService, macroCalendarService, macroCalendarMonitorService,
                warehouseRepository, watchlistService, keywordWatchRepository,
                Clock.system(SHANGHAI), schedulerEnabled, aiTimeoutMs);
    }

    NewsRadarService(
            NewsRadarCrawlerClient crawlerClient,
            NewsRadarRepository repository,
            PortfolioRepository portfolioRepository,
            AiClientService aiClientService,
            @Nullable NewsRadarAiRefiner aiRefiner,
            @Nullable NewsRadarBreakingAlertService breakingAlertService,
            @Nullable MacroCalendarService macroCalendarService,
            Clock clock,
            boolean schedulerEnabled,
            int aiTimeoutMs) {
        this(crawlerClient, repository, portfolioRepository, aiClientService,
                aiRefiner, breakingAlertService, macroCalendarService, null, null, null, null,
                clock, schedulerEnabled, aiTimeoutMs);
    }

    NewsRadarService(
            NewsRadarCrawlerClient crawlerClient,
            NewsRadarRepository repository,
            PortfolioRepository portfolioRepository,
            AiClientService aiClientService,
            @Nullable NewsRadarAiRefiner aiRefiner,
            @Nullable NewsRadarBreakingAlertService breakingAlertService,
            @Nullable MacroCalendarService macroCalendarService,
            @Nullable MacroCalendarMonitorService macroCalendarMonitorService,
            @Nullable WarehouseRepository warehouseRepository,
            Clock clock,
            boolean schedulerEnabled,
            int aiTimeoutMs) {
        this(crawlerClient, repository, portfolioRepository, aiClientService,
                aiRefiner, breakingAlertService, macroCalendarService, macroCalendarMonitorService,
                warehouseRepository, null, null, clock, schedulerEnabled, aiTimeoutMs);
    }

    NewsRadarService(
            NewsRadarCrawlerClient crawlerClient,
            NewsRadarRepository repository,
            PortfolioRepository portfolioRepository,
            AiClientService aiClientService,
            @Nullable NewsRadarAiRefiner aiRefiner,
            @Nullable NewsRadarBreakingAlertService breakingAlertService,
            @Nullable MacroCalendarService macroCalendarService,
            @Nullable MacroCalendarMonitorService macroCalendarMonitorService,
            @Nullable WarehouseRepository warehouseRepository,
            @Nullable WatchlistService watchlistService,
            @Nullable NewsKeywordWatchRepository keywordWatchRepository,
            Clock clock,
            boolean schedulerEnabled,
            int aiTimeoutMs) {
        this.crawlerClient = crawlerClient;
        this.repository = repository;
        this.portfolioRepository = portfolioRepository;
        this.aiClientService = aiClientService;
        this.aiRefiner = aiRefiner;
        this.breakingAlertService = breakingAlertService;
        this.macroCalendarService = macroCalendarService;
        this.macroCalendarMonitorService = macroCalendarMonitorService;
        this.warehouseRepository = warehouseRepository;
        this.watchlistService = watchlistService;
        this.keywordWatchRepository = keywordWatchRepository;
        this.clock = clock;
        this.schedulerEnabled = schedulerEnabled;
        this.aiTimeoutMs = Math.max(4000, aiTimeoutMs);
    }

    // ------------------------------------------------------------------
    // 1. 定时自动爬取与历史清理
    // ------------------------------------------------------------------

    /**
     * 按交易日历与时段动态计算最小外网抓取间隔（分钟），兼顾盘中实时性与抗风控节流（ADR-033）：
     * <ul>
     *   <li>A 股交易日活跃时段（08:00–17:29）：3 分钟；</li>
     *   <li>A 股交易日早间/夜盘时段（07:00–07:59、17:30–23:59）：8 分钟；</li>
     *   <li>凌晨低峰（00:00–06:59）及周末/法定节假日全天：15 分钟。</li>
     * </ul>
     */
    static int resolveMinCrawlIntervalMinutes(LocalDateTime now) {
        if (now == null) return 15;
        if (!ChinaTradingCalendar.isTradingDay(now.toLocalDate())) {
            return 15;
        }
        LocalTime t = now.toLocalTime();
        if (t.isBefore(LocalTime.of(7, 0))) {
            return 15;
        }
        if (!t.isBefore(LocalTime.of(8, 0)) && t.isBefore(LocalTime.of(17, 30))) {
            return 3;
        }
        return 8;
    }

    /** 判断本轮定时触发是否应节流跳过（留 15 秒 cron 调度抖动容忍）。 */
    static boolean shouldSkipScheduledCrawl(LocalDateTime now, LocalDateTime lastCrawledAt) {
        if (now == null || lastCrawledAt == null) return false;
        int minMinutes = resolveMinCrawlIntervalMinutes(now);
        long elapsedSeconds = Duration.between(lastCrawledAt, now).getSeconds();
        return elapsedSeconds >= 0 && elapsedSeconds < (minMinutes * 60L - 15L);
    }

    /** 白天与夜盘时段巡检（基础每 3 分钟检查一次，非活跃/周末/节假日按 {@link #resolveMinCrawlIntervalMinutes} 自动节流）。 */
    @Scheduled(cron = "${news.radar.day-cron:15 */3 7-23 * * *}", zone = "Asia/Shanghai")
    public void scheduledDayCrawl() {
        if (!schedulerEnabled) return;
        try {
            LocalDateTime now = LocalDateTime.now(clock);
            if (shouldSkipScheduledCrawl(now, resolveLastCrawledAt())) {
                return;
            }
            boolean deep = repository.countTotal() < 30;
            CrawlResultResponse res = crawlNow(null, deep, false);
            if (res.insertedCount() > 0) {
                log.info("实时资讯定时抓取完成：新增 {} 条、合并印证 {} 条（当前节流周期 {} 分钟）",
                        res.insertedCount(), res.updatedCount(), resolveMinCrawlIntervalMinutes(now));
            }
            if (noisePurgedOnce.compareAndSet(false, true)) {
                purgeStoredNoise(7);
            }
        } catch (Exception e) {
            log.debug("实时资讯定时抓取跳过：{}", e.getMessage());
        }
    }

    /** 凌晨低峰（00:00–06:59）每 15 分钟抓一次海外隔夜快讯。 */
    @Scheduled(cron = "${news.radar.night-cron:30 */15 0-6 * * *}", zone = "Asia/Shanghai")
    public void scheduledNightCrawl() {
        if (!schedulerEnabled) return;
        try {
            LocalDateTime now = LocalDateTime.now(clock);
            if (shouldSkipScheduledCrawl(now, resolveLastCrawledAt())) {
                return;
            }
            crawlNow(null, false, false);
        } catch (Exception e) {
            log.debug("实时资讯夜间抓取跳过：{}", e.getMessage());
        }
    }

    /** 每日凌晨 03:15 清理超过 30 天的历史快讯，并同步清扫近 7 天低价值硬噪音残留。 */
    @Scheduled(cron = "${news.radar.cleanup-cron:0 15 3 * * *}", zone = "Asia/Shanghai")
    public void scheduledCleanup() {
        if (!schedulerEnabled) return;
        try {
            int removed = repository.deleteOlderThan(LocalDate.now(clock).minusDays(RETENTION_DAYS));
            int purgedNoise = purgeStoredNoise(7);
            if (removed > 0 || purgedNoise > 0) {
                log.info("清理 {} 天前历史实时资讯 {} 条，清扫低价值噪音 {} 条", RETENTION_DAYS, removed, purgedNoise);
            }
        } catch (Exception e) {
            log.debug("历史实时资讯清理跳过：{}", e.getMessage());
        }
    }

    /** 温和清扫历史存量中的硬噪音与三无纯水快讯（跳过已 AI 精标或已有 T+N 复盘的数据）。 */
    public int purgeStoredNoise(int lookbackDays) {
        try {
            LocalDate from = LocalDate.now(clock).minusDays(Math.max(1, lookbackDays));
            List<StoredNewsRow> rows = repository.queryByDateWindow(null, from, 1500);
            List<Long> noiseIds = new ArrayList<>();
            for (StoredNewsRow row : rows) {
                AnalyzedNews n = row.news();
                if (n == null || n.aiRefined() || n.t1ReturnPct() != null || n.t3ReturnPct() != null) {
                    continue;
                }
                AnalyzedNews reAnalyzed = NewsRadarRuleEngine.analyzeSingle(
                        n.fingerprint(), n.title(), n.content(), n.source(), n.url(),
                        n.publishedAt(), n.rawTags(), n.sourceImportant(), n.stockCodes());
                if (NewsRadarRuleEngine.isHardNoise(n.title(), n.content())
                        || !NewsRadarRuleEngine.shouldKeepOnIngest(reAnalyzed)) {
                    noiseIds.add(row.id());
                }
            }
            if (noiseIds.isEmpty()) return 0;
            int deleted = repository.deleteNoiseByIds(noiseIds);
            if (deleted > 0) {
                log.info("实时资讯存量噪音清扫完成：移除 {} 条低价值/非投资噪音记录", deleted);
            }
            return deleted;
        } catch (Exception e) {
            log.debug("实时资讯存量噪音清扫跳过：{}", e.getMessage());
            return 0;
        }
    }

    // ------------------------------------------------------------------
    // 2. 立即抓取（全源 + 可选定向深挖单只 ETF）
    // ------------------------------------------------------------------

    public CrawlResultResponse crawlNow(String focusTargetCode, boolean deepPages, boolean enforceGap) {
        LocalDateTime now = LocalDateTime.now(clock);
        synchronized (crawlLock) {
            if (enforceGap && focusTargetCode == null && lastCrawlTime != null
                    && lastCrawlTime.plusSeconds(MIN_MANUAL_CRAWL_GAP_SECONDS).isAfter(now)) {
                return new CrawlResultResponse(
                        lastCrawlTime.format(DT_SEC_FMT),
                        0, 0, 0, null,
                        currentSourceStatuses(),
                        "刚刚已刷新过全源快讯，当前展示最新入库数据");
            }

            List<SourceFetchBatch> batches = new ArrayList<>(crawlerClient.fetchAllSources(deepPages));
            String focusLabel = null;
            if (focusTargetCode != null && !focusTargetCode.isBlank()) {
                String cleanFocus = focusTargetCode.trim();
                TargetSpec spec = NewsRadarRuleEngine.findTarget(cleanFocus);
                String resolvedName = null;
                if (spec == null && warehouseRepository != null) {
                    resolvedName = resolveInstrumentName(cleanFocus);
                }
                String keyword = spec != null && !spec.directKeywords().isEmpty()
                        ? spec.directKeywords().get(0)
                        : (resolvedName != null ? resolvedName : cleanFocus);
                focusLabel = spec != null
                        ? (spec.name() + "（" + spec.code() + "）")
                        : (resolvedName != null ? (resolvedName + "（" + cleanFocus + "）") : cleanFocus);
                batches.add(crawlerClient.fetchTargetedEastMoney(keyword, cleanFocus, 15));
            }

            List<RawCrawledNews> allRaw = new ArrayList<>();
            String nowStr = now.format(DT_SEC_FMT);
            for (SourceFetchBatch b : batches) {
                sourceStatusMap.put(b.sourceName(), new CrawlSourceStatus(
                        b.sourceName(), b.healthy(), b.items().size(), nowStr, b.note()));
                allRaw.addAll(b.items());
            }

            Set<String> watchedKeywords = loadAllWatchedKeywords();
            BatchAnalyzeResult batchRes = NewsRadarRuleEngine.analyzeBatchWithStats(allRaw, now, watchedKeywords);
            List<AnalyzedNews> analyzed = batchRes.accepted();
            int filteredNoise = batchRes.filteredNoiseCount();
            UpsertSummary summary = repository.upsertAll(analyzed);
            lastCrawlTime = now;

            if (deepPages) {
                purgeStoredNoise(7);
            }

            // 异步非阻塞后处理：高优先级/持仓重磅 DeepSeek 语义精标 + 持仓 L1 重磅突发直推（不阻塞主爬虫返回）
            if (summary.inserted() > 0 || summary.updated() > 0) {
                final LocalDateTime snapNow = now;
                asyncPostWorker.submit(() -> {
                    try {
                        if (aiRefiner != null && aiRefiner.remainingQuota() > 0) {
                            aiRefiner.refinePendingBatch(NewsRadarAiRefiner.MAX_BATCH_SIZE);
                        }
                        if (breakingAlertService != null) {
                            List<StoredNewsRow> recent = repository.queryPublishedSince(snapNow.minusHours(2), 30);
                            breakingAlertService.inspectAndDispatch(recent, snapNow);
                        }
                    } catch (Exception e) {
                        log.debug("实时资讯异步精标/突发推送跳过：{}", e.getMessage());
                    }
                });
            }

            String msg = focusLabel != null
                    ? String.format("已完成六源抓取与「%s」定向深挖：采集 %d 条，已过滤非投资噪音 %d 条，有效解析 %d 条（新入库 %d 条，多源印证合并 %d 条）",
                            focusLabel, allRaw.size(), filteredNoise, analyzed.size(), summary.inserted(), summary.updated())
                    : String.format("实时抓取完成：六源采集 %d 条，已自动滤除杂讯 %d 条，有效解析 %d 条（新入库 %d 条，多源印证合并 %d 条）",
                            allRaw.size(), filteredNoise, analyzed.size(), summary.inserted(), summary.updated());

            return new CrawlResultResponse(
                    nowStr,
                    allRaw.size(),
                    summary.inserted(),
                    summary.updated(),
                    focusLabel,
                    currentSourceStatuses(),
                    msg);
        }
    }

    /** 获取未来 N 天重磅宏观财经日历（仅未来未发生事件，并附带已发生监督计数）。 */
    public MacroCalendarResponse upcomingCalendar(Long userId, boolean demoReadOnly, int days) {
        Map<String, String> userHoldings = loadUserHoldingsMap(userId, demoReadOnly);
        if (macroCalendarService == null) {
            return new MacroCalendarResponse(LocalDateTime.now(clock).format(DT_SEC_FMT), days, List.of(), 0, "财经日历服务未启用");
        }
        return macroCalendarService.upcomingEvents(days, userHoldings);
    }

    /** 查询事前预警中已经发生的重大事件结果、股市利好/利空与逐只 ETF 利好/利空拆解（ADR-032）。 */
    public OccurredCalendarResponse occurredCalendar(
            Long userId,
            boolean demoReadOnly,
            int days,
            String date,
            List<String> targets,
            String polarity,
            boolean onlyHoldings,
            String keyword) {
        Map<String, String> userHoldings = loadUserHoldingsMap(userId, demoReadOnly);
        if (macroCalendarMonitorService == null) {
            return new OccurredCalendarResponse(
                    LocalDateTime.now(clock).format(DT_SEC_FMT), days, null, demoReadOnly,
                    0, 0, 0, 0, 0, 0, 0, 0, List.of(), NewsRadarDTO.DISCLAIMER);
        }
        return macroCalendarMonitorService.queryOccurredEvents(
                days, date, targets, polarity, onlyHoldings, keyword, demoReadOnly, userHoldings);
    }

    /** 手动触发一轮事前预警日程的落地监督核查与 DeepSeek 精标（ADR-032）。 */
    public CalendarMonitorResultResponse monitorCalendarNow(int days, boolean aiRefine) {
        if (macroCalendarMonitorService == null) {
            return new CalendarMonitorResultResponse(
                    LocalDateTime.now(clock).format(DT_SEC_FMT), 0, 0, 0, 0, 0, "日程监督服务未启用");
        }
        return macroCalendarMonitorService.triggerManualMonitor(days, aiRefine);
    }

    /** 手动触发一批高权重 L1/标红新闻的 DeepSeek 语义精标。 */
    public AiRefineResponse refineHighPriorityNow(int batchSize) {
        if (aiRefiner == null) {
            return new AiRefineResponse(0, 0, 0, "AI 精标服务未启用");
        }
        return aiRefiner.refinePendingBatch(batchSize);
    }

    /** 检索本地 5,000+ 全市场 A 股与 ETF 标的库，支持在实时资讯里聚焦任意一只 A 股个股（ADR-029）。 */
    public List<TargetCatalogItem> searchStocks(Long userId, boolean demoReadOnly, String query, int limit) {
        if (warehouseRepository == null || query == null || query.isBlank()) {
            return List.of();
        }
        Map<String, String> userHoldings = loadUserHoldingsMap(userId, demoReadOnly);
        int safeLim = Math.max(1, Math.min(20, limit));
        List<WarehouseRows.Instrument> found = warehouseRepository.searchInstruments(query.trim(), safeLim);
        List<TargetCatalogItem> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (WarehouseRows.Instrument inst : found) {
            if (inst == null || inst.rawCode() == null || inst.rawCode().isBlank()) continue;
            if (!"STOCK".equalsIgnoreCase(inst.assetType()) && !"ETF".equalsIgnoreCase(inst.assetType())) continue;
            String code = inst.rawCode().trim();
            if (!seen.add(code)) continue;
            String name = inst.name() != null && !inst.name().isBlank() ? inst.name().trim() : code;
            boolean inPortfolio = userHoldings.containsKey(code);
            String groupKey = "STOCK".equalsIgnoreCase(inst.assetType()) ? "stock" : "etf";
            String groupLabel = "STOCK".equalsIgnoreCase(inst.assetType())
                    ? (inst.industry() != null && !inst.industry().isBlank() ? inst.industry() : "A股个股")
                    : "场内ETF";
            String canon = NewsRadarRuleEngine.canonicalTargetCode(code, name);
            out.add(new TargetCatalogItem(
                    code, name, groupKey, groupLabel,
                    inPortfolio, inPortfolio ? userHoldings.get(code) : null,
                    "STOCK".equalsIgnoreCase(inst.assetType()) ? code : canon));
        }
        return out;
    }

    // ------------------------------------------------------------------
    // 3. 目录与主双区筛选检索
    // ------------------------------------------------------------------

    public CatalogResponse catalog(Long userId, boolean demoReadOnly) {
        Map<String, String> userHoldings = loadUserHoldingsMap(userId, demoReadOnly);
        List<TargetCatalogItem> catalogItems = NewsRadarRuleEngine.buildCatalog(userHoldings);
        List<TargetCatalogItem> holdingItems = buildUserHoldingItems(userHoldings);
        List<String> dates = repository.listAvailableDates(365);
        long total = repository.countTotal();
        LocalDateTime latest = resolveLastCrawledAt();

        return new CatalogResponse(
                catalogItems,
                holdingItems,
                dates,
                List.of(NewsRadarDTO.SOURCE_STCN, NewsRadarDTO.SOURCE_EM_7X24, NewsRadarDTO.SOURCE_THS,
                        NewsRadarDTO.SOURCE_WSCN, NewsRadarDTO.SOURCE_SINA, NewsRadarDTO.SOURCE_TECH_RSS,
                        NewsRadarDTO.SOURCE_EASTMONEY),
                latest == null ? null : latest.format(DT_SEC_FMT),
                total,
                currentSourceStatuses());
    }

    public NewsRadarFeedResponse queryFeed(
            Long userId,
            boolean demoReadOnly,
            String dateStr,
            String range,
            List<String> targetCodes,
            boolean onlyHoldings,
            String polarity,
            String tier,
            String source,
            boolean effectiveOnly,
            String keyword,
            int limit,
            int offset) {
        return queryFeed(userId, demoReadOnly, dateStr, range, targetCodes, onlyHoldings,
                polarity, tier, source, effectiveOnly, true, keyword, limit, offset);
    }

    public record KeywordWatchView(
            Long id,
            String keyword,
            String label,
            int recentHitCount
    ) {}

    /** 读取当前用户自定义监控关键词列表，并统计近 3 天高价值资讯命中条数（ADR-034）。 */
    public List<KeywordWatchView> listKeywordWatches(Long userId, boolean demoReadOnly) {
        if (demoReadOnly || userId == null || keywordWatchRepository == null) {
            return List.of(
                    new KeywordWatchView(0L, "固态电池", "示范主题", 0),
                    new KeywordWatchView(0L, "人形机器人", "示范主题", 0));
        }
        List<NewsKeywordWatchRepository.KeywordWatchRow> rows = keywordWatchRepository.listByUser(userId);
        if (rows.isEmpty()) return List.of();
        LocalDateTime now = LocalDateTime.now(clock);
        List<StoredNewsRow> recent = repository.queryByDateWindow(null, now.toLocalDate().minusDays(2), 500);
        List<KeywordWatchView> out = new ArrayList<>(rows.size());
        for (NewsKeywordWatchRepository.KeywordWatchRow r : rows) {
            String kw = r.keyword().toLowerCase(Locale.ROOT);
            int hits = 0;
            for (StoredNewsRow nr : recent) {
                if (nr.news() == null) continue;
                String text = (nr.news().title() + " " + nr.news().content()).toLowerCase(Locale.ROOT);
                if (text.contains(kw)) hits++;
            }
            out.add(new KeywordWatchView(r.id(), r.keyword(), r.label(), hits));
        }
        return out;
    }

    public List<KeywordWatchView> addKeywordWatch(Long userId, String keyword, String label) {
        if (keywordWatchRepository == null) throw new IllegalStateException("关键词监控仓储未就绪");
        if (keyword == null || keyword.trim().length() < 2 || keyword.trim().length() > 30) {
            throw new IllegalArgumentException("自定义关键词长度需在 2~30 个字符之间");
        }
        List<NewsKeywordWatchRepository.KeywordWatchRow> existing = keywordWatchRepository.listByUser(userId);
        if (existing.size() >= 10 && existing.stream().noneMatch(e -> e.keyword().equalsIgnoreCase(keyword.trim()))) {
            throw new IllegalArgumentException("最多可添加 10 个自定义监控词组");
        }
        String cleanLabel = (label == null || label.isBlank()) ? null : label.trim();
        keywordWatchRepository.upsert(userId, keyword.trim(), cleanLabel);
        return listKeywordWatches(userId, false);
    }

    public List<KeywordWatchView> deleteKeywordWatch(Long userId, Long id) {
        if (keywordWatchRepository != null && id != null) {
            keywordWatchRepository.delete(userId, id);
        }
        return listKeywordWatches(userId, false);
    }

    public NewsRadarFeedResponse queryFeed(
            Long userId,
            boolean demoReadOnly,
            String dateStr,
            String range,
            List<String> targetCodes,
            boolean onlyHoldings,
            String polarity,
            String tier,
            String source,
            boolean effectiveOnly,
            boolean highValueOnly,
            String keyword,
            int limit,
            int offset) {
        return queryFeed(userId, demoReadOnly, dateStr, range, targetCodes, onlyHoldings, false,
                polarity, tier, source, effectiveOnly, highValueOnly, keyword, limit, offset);
    }

    public NewsRadarFeedResponse queryFeed(
            Long userId,
            boolean demoReadOnly,
            String dateStr,
            String range,
            List<String> targetCodes,
            boolean onlyHoldings,
            boolean includeWatchlist,
            String polarity,
            String tier,
            String source,
            boolean effectiveOnly,
            boolean highValueOnly,
            String keyword,
            int limit,
            int offset) {

        LocalDateTime now = LocalDateTime.now(clock);
        boolean autoBootstrapped = false;

        // 首次部署或库中尚无任何数据/距离上次爬取超过当前时段节流窗口时，仅正式登录态自动预热；Demo 严格只读库不写库不耗 AI
        long totalStored = repository.countTotal();
        LocalDateTime latestCrawled = resolveLastCrawledAt();
        int autoBootstrapGapMin = Math.max(10, resolveMinCrawlIntervalMinutes(now));
        if (!demoReadOnly
                && (totalStored == 0 || (latestCrawled == null) || latestCrawled.plusMinutes(autoBootstrapGapMin).isBefore(now))) {
            try {
                crawlNow(null, totalStored == 0, false);
                autoBootstrapped = totalStored == 0;
                totalStored = repository.countTotal();
                latestCrawled = resolveLastCrawledAt();
            } catch (Exception e) {
                log.debug("首次访问自动预热抓取跳过：{}", e.getMessage());
            }
        }

        Map<String, String> userHoldings = loadUserHoldingsMap(userId, demoReadOnly);
        if (includeWatchlist && !demoReadOnly && userId != null && watchlistService != null) {
            Map<String, String> merged = new LinkedHashMap<>(userHoldings);
            watchlistService.loadWatchlistCodeToName(userId).forEach((k, v) -> merged.putIfAbsent(k, v + "(自选)"));
            userHoldings = merged;
        }
        LocalDate exactDate = parseDateQuietly(dateStr);
        LocalDate fromDate = exactDate == null ? resolveFromDate(range, now.toLocalDate()) : null;

        List<StoredNewsRow> rows = repository.queryByDateWindow(exactDate, fromDate, 1000);
        List<NewsItemView> baseFiltered = applyFilters(
                rows, now, userHoldings, targetCodes, onlyHoldings, polarity, tier, source, keyword);

        // 计算并按需应用「精简高价值模式」（自动屏蔽历史残留硬噪音及无明确金融关联的水新闻）
        List<NewsItemView> highValueList = baseFiltered.stream()
                .filter(NewsRadarRuleEngine::isHighValue)
                .toList();
        int filteredNoiseCount = Math.max(0, baseFiltered.size() - highValueList.size());
        List<NewsItemView> filtered = highValueOnly ? highValueList : baseFiltered;

        // 上区：最重要且目前有效（严格遵循当前全部筛选条件，且始终排除硬噪音）
        List<NewsItemView> importantEffective = NewsRadarRuleEngine.selectImportantEffective(highValueList, 10);

        // 下区：由近及远时间线（严格按 publishedAt DESC 排列）
        List<NewsItemView> timelinePool = effectiveOnly
                ? filtered.stream().filter(NewsItemView::effectiveNow).toList()
                : filtered;

        int safeOffset = Math.max(0, offset);
        int safeLimit = Math.max(10, Math.min(120, limit));
        int end = Math.min(timelinePool.size(), safeOffset + safeLimit);
        List<NewsItemView> timelinePage = safeOffset < timelinePool.size()
                ? timelinePool.subList(safeOffset, end)
                : List.of();
        boolean hasMore = end < timelinePool.size();

        FeedStats stats = NewsRadarRuleEngine.computeStats(filtered, importantEffective.size(), totalStored, filteredNoiseCount);
        List<TargetHeatItem> hotTargets = NewsRadarRuleEngine.computeHotTargets(filtered, userHoldings, 10);

        return new NewsRadarFeedResponse(
                now.format(DT_SEC_FMT),
                latestCrawled == null ? null : latestCrawled.format(DT_SEC_FMT),
                autoBootstrapped,
                demoReadOnly,
                stats,
                hotTargets,
                importantEffective,
                timelinePage,
                hasMore,
                timelinePool.size(),
                currentSourceStatuses(),
                NewsRadarDTO.DISCLAIMER);
    }

    // ------------------------------------------------------------------
    // 4. 一键 DeepSeek AI 聚焦总结当前筛选资讯
    // ------------------------------------------------------------------

    public AiSummaryResponse summarizeFiltered(Long userId, boolean demoReadOnly, AiSummaryRequest req) {
        LocalDateTime now = LocalDateTime.now(clock);
        AiSummaryRequest r = req == null
                ? new AiSummaryRequest(null, "today", List.of(), false, "ALL", "ALL", null)
                : req;
        Map<String, String> userHoldings = loadUserHoldingsMap(userId, demoReadOnly);
        LocalDate exactDate = parseDateQuietly(r.date());
        LocalDate fromDate = exactDate == null ? resolveFromDate(r.range(), now.toLocalDate()) : null;

        List<StoredNewsRow> rows = repository.queryByDateWindow(exactDate, fromDate, 600);
        List<NewsItemView> baseFiltered = applyFilters(
                rows, now, userHoldings, r.targets(), r.onlyHoldings(), r.polarity(), r.tier(), "ALL", r.keyword());
        List<NewsItemView> filtered = r.effectiveHighValueOnly()
                ? baseFiltered.stream().filter(NewsRadarRuleEngine::isHighValue).toList()
                : baseFiltered;
        List<NewsItemView> importantEffective = NewsRadarRuleEngine.selectImportantEffective(filtered, 10);
        List<TargetHeatItem> hotTargets = NewsRadarRuleEngine.computeHotTargets(filtered, userHoldings, 8);
        String scopeLabel = buildScopeLabel(exactDate, r);

        if (filtered.isEmpty()) {
            return new AiSummaryResponse(
                    scopeLabel, 0, false,
                    NewsRadarRuleEngine.buildRuleSummaryMarkdown(scopeLabel, importantEffective, filtered, hotTargets),
                    now.format(DT_SEC_FMT),
                    NewsRadarDTO.DISCLAIMER);
        }

        // Demo 账号或不配置 AI 时直接返回零消耗纯规则版总结
        if (!demoReadOnly && aiClientService != null) {
            try {
                String sysPrompt = "你是 BriefMind 实时金融资讯分析师。请严格基于用户提供的真实财经新闻清单，提炼客观清晰的中文 Markdown 聚焦总结（约 450–700 字）。\n"
                        + "硬性要求：\n"
                        + "1. 只能引用输入中真实存在的新闻与标的，严禁编造；\n"
                        + "2. 严禁出现「必涨、稳赚、保证收益、目标价、建议满仓、立即买入、推荐股票、上涨概率、下跌概率、翻倍」等违规承诺词；\n"
                        + "3. 按以下三节输出：\n"
                        + "   ### 一、当前最核心催化脉络（优先点出仍在生效的 L1/L2 重磅消息）\n"
                        + "   ### 二、多空力量与受影响标的拆解（说清对哪些 ETF 偏利好、对哪些偏利空）\n"
                        + "   ### 三、后续跟踪观察要点（客观指出盘面需验证的信号或风险点）";

                StringBuilder facts = new StringBuilder();
                facts.append("【筛选范围】").append(scopeLabel).append("\n");
                facts.append("【命中条数】共 ").append(filtered.size()).append(" 条，其中目前生效重要资讯 ")
                        .append(importantEffective.size()).append(" 条。\n\n");
                facts.append("【重要且目前有效资讯】\n");
                List<NewsItemView> sample = !importantEffective.isEmpty()
                        ? importantEffective
                        : filtered.stream().limit(12).toList();
                for (NewsItemView n : sample) {
                    facts.append("- [").append(n.publishedAt()).append(" | ").append(n.tierLabel())
                            .append(" | ").append(n.polarityLabel()).append(" | ").append(n.validityBadge()).append("] ")
                            .append(n.title());
                    if (!n.impacts().isEmpty()) {
                        facts.append(" => 关联：");
                        for (ImpactTarget it : n.impacts()) {
                            facts.append(it.directionLabel()).append(it.name()).append("；");
                        }
                    }
                    facts.append("\n");
                }
                facts.append("\n【最新时间线补充（节选）】\n");
                for (NewsItemView n : filtered.stream().limit(10).toList()) {
                    facts.append("- [").append(n.publishedAt()).append(" | ").append(n.polarityLabel()).append("] ")
                            .append(n.title()).append("\n");
                }

                String reply = aiClientService.chat(
                        List.of(new AiMessage("system", sysPrompt), new AiMessage("user", facts.toString())),
                        0.25, 1300, aiTimeoutMs);
                if (!AiClientService.isErrorReply(reply)
                        && reply.length() >= 80
                        && !NewsRadarRuleEngine.containsBannedAdviceWord(reply)) {
                    return new AiSummaryResponse(
                            scopeLabel, filtered.size(), true, reply.trim(),
                            now.format(DT_SEC_FMT), NewsRadarDTO.DISCLAIMER);
                }
            } catch (Exception e) {
                log.warn("实时资讯 AI 聚焦总结降级纯规则版：{}", e.getMessage());
            }
        }

        String fallback = NewsRadarRuleEngine.buildRuleSummaryMarkdown(scopeLabel, importantEffective, filtered, hotTargets);
        return new AiSummaryResponse(
                scopeLabel, filtered.size(), false, fallback,
                now.format(DT_SEC_FMT), NewsRadarDTO.DISCLAIMER);
    }

    // ------------------------------------------------------------------
    // 内部筛选与辅助方法
    // ------------------------------------------------------------------

    private List<NewsItemView> applyFilters(
            List<StoredNewsRow> rows,
            LocalDateTime now,
            Map<String, String> userHoldings,
            List<String> targetCodes,
            boolean onlyHoldings,
            String polarity,
            String tier,
            String source,
            String keyword) {

        Set<String> selectedCanonicalCodes = new LinkedHashSet<>();
        Set<String> selectedRawKeywords = new LinkedHashSet<>();
        if (targetCodes != null) {
            for (String raw : targetCodes) {
                if (raw == null || raw.isBlank()) continue;
                String t = raw.trim();
                String holdingName = userHoldings.get(t);
                String canon = NewsRadarRuleEngine.canonicalTargetCode(t, holdingName);
                if (canon != null && NewsRadarRuleEngine.findTarget(canon) != null) {
                    selectedCanonicalCodes.add(canon);
                } else {
                    selectedCanonicalCodes.add(t);
                    selectedRawKeywords.add(t);
                    if (holdingName != null && holdingName.length() >= 2) {
                        selectedRawKeywords.add(holdingName);
                    }
                    String instName = resolveInstrumentName(t);
                    if (instName != null && instName.length() >= 2) {
                        selectedRawKeywords.add(instName);
                    }
                }
            }
        }

        String normPol = polarity == null ? "ALL" : polarity.trim().toUpperCase(Locale.ROOT);
        String normTier = tier == null ? "ALL" : tier.trim().toUpperCase(Locale.ROOT);
        String normSource = source == null ? "ALL" : source.trim();
        String normKw = keyword == null ? "" : keyword.trim().toLowerCase(Locale.ROOT);

        List<NewsItemView> out = new ArrayList<>();
        for (StoredNewsRow row : rows) {
            NewsItemView view = NewsRadarRuleEngine.toView(row.id(), row.news(), now, userHoldings);

            // 1. 仅看我持仓相关
            if (onlyHoldings && !view.hitsUserHolding()) continue;

            // 2. 精准标的筛选（例如单选 沪深300ETF 510300 时，仅显示与它相关的新闻！）
            if (!NewsRadarRuleEngine.matchesTargetFilter(view, selectedCanonicalCodes, selectedRawKeywords)) {
                continue;
            }

            // 3. 方向筛选：若选定了特定标的，优先按该标的自身的利好/利空方向筛选，更符合交易直觉！
            if (!"ALL".equals(normPol) && !normPol.isEmpty()) {
                if (!selectedCanonicalCodes.isEmpty()) {
                    boolean targetDirMatched = view.impacts().stream()
                            .filter(it -> selectedCanonicalCodes.contains(it.code()))
                            .anyMatch(it -> normPol.equals(it.direction()));
                    boolean overallFallback = view.impacts().stream()
                            .noneMatch(it -> selectedCanonicalCodes.contains(it.code()))
                            && normPol.equals(view.polarity());
                    if (!targetDirMatched && !overallFallback) continue;
                } else if (!normPol.equals(view.polarity())) {
                    continue;
                }
            }

            // 4. 重要度级别筛选
            if ("L1".equals(normTier) && !NewsRadarDTO.TIER_L1.equals(view.tier())) continue;
            if ("L1_L2".equals(normTier)
                    && !NewsRadarDTO.TIER_L1.equals(view.tier())
                    && !NewsRadarDTO.TIER_L2.equals(view.tier())) continue;

            // 5. 资讯来源筛选
            if (!"ALL".equalsIgnoreCase(normSource) && !normSource.isEmpty()) {
                boolean srcMatch = normSource.equals(view.source())
                        || (view.corroboratedSources() != null && view.corroboratedSources().contains(normSource));
                if (!srcMatch) continue;
            }

            // 6. 自由关键词搜索
            if (!normKw.isEmpty()) {
                boolean hit = view.title().toLowerCase(Locale.ROOT).contains(normKw)
                        || view.content().toLowerCase(Locale.ROOT).contains(normKw)
                        || view.impacts().stream().anyMatch(it ->
                                it.name().toLowerCase(Locale.ROOT).contains(normKw)
                                        || it.code().contains(normKw)
                                        || it.reason().toLowerCase(Locale.ROOT).contains(normKw));
                if (!hit) continue;
            }

            out.add(view);
        }
        return out;
    }

    private Map<String, String> loadUserHoldingsMap(Long userId, boolean demoReadOnly) {
        Map<String, String> map = new LinkedHashMap<>();
        if (demoReadOnly || userId == null || portfolioRepository == null) {
            return map;
        }
        try {
            for (HoldingRow h : portfolioRepository.listHoldings(userId)) {
                if (h.shares() > 0 && h.rawCode() != null && !h.rawCode().isBlank()) {
                    map.put(h.rawCode().trim(), h.name() == null ? h.rawCode() : h.name().trim());
                }
            }
        } catch (Exception e) {
            log.debug("读取用户持仓联动映射跳过：{}", e.getMessage());
        }
        return map;
    }

    private static List<TargetCatalogItem> buildUserHoldingItems(Map<String, String> userHoldings) {
        List<TargetCatalogItem> list = new ArrayList<>();
        for (Map.Entry<String, String> e : userHoldings.entrySet()) {
            String code = e.getKey();
            String name = e.getValue();
            String canon = NewsRadarRuleEngine.canonicalTargetCode(code, name);
            list.add(new TargetCatalogItem(code, name, "portfolio", "我的实盘持仓", true, name, canon));
        }
        return list;
    }

    private List<CrawlSourceStatus> currentSourceStatuses() {
        List<CrawlSourceStatus> out = new ArrayList<>();
        for (String name : List.of(
                NewsRadarDTO.SOURCE_STCN,
                NewsRadarDTO.SOURCE_EM_7X24,
                NewsRadarDTO.SOURCE_THS,
                NewsRadarDTO.SOURCE_WSCN,
                NewsRadarDTO.SOURCE_SINA,
                NewsRadarDTO.SOURCE_TECH_RSS)) {
            CrawlSourceStatus st = sourceStatusMap.get(name);
            if (st != null) {
                out.add(st);
            } else {
                out.add(new CrawlSourceStatus(name, true, 0, null, "待首轮抓取"));
            }
        }
        CrawlSourceStatus em = sourceStatusMap.get(NewsRadarDTO.SOURCE_EASTMONEY);
        if (em != null) out.add(em);
        return out;
    }

    private Set<String> loadAllWatchedKeywords() {
        if (keywordWatchRepository == null) return Set.of();
        try {
            List<String> list = keywordWatchRepository.listAllDistinctKeywords();
            return list == null || list.isEmpty() ? Set.of() : new LinkedHashSet<>(list);
        } catch (Exception e) {
            log.debug("读取自定义监控关键词列表跳过：{}", e.getMessage());
            return Set.of();
        }
    }

    private LocalDateTime resolveLastCrawledAt() {
        if (lastCrawlTime != null) return lastCrawlTime;
        try {
            return repository.latestCrawledAt();
        } catch (Exception e) {
            return null;
        }
    }

    private static LocalDate resolveFromDate(String range, LocalDate today) {
        if (range == null || range.isBlank() || "today".equalsIgnoreCase(range)) {
            return today;
        }
        return switch (range.toLowerCase(Locale.ROOT)) {
            case "3d" -> today.minusDays(2);
            case "7d" -> today.minusDays(6);
            case "all" -> null;
            default -> today;
        };
    }

    private static LocalDate parseDateQuietly(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return LocalDate.parse(raw.trim());
        } catch (RuntimeException e) {
            return null;
        }
    }

    private String resolveInstrumentName(String rawCode) {
        if (warehouseRepository == null || rawCode == null || !rawCode.matches("\\d{6}")) {
            return null;
        }
        try {
            return warehouseRepository.findInstrumentByRaw("STOCK", rawCode)
                    .or(() -> warehouseRepository.findInstrumentByRaw("ETF", rawCode))
                    .map(WarehouseRows.Instrument::name)
                    .filter(n -> n != null && !n.isBlank())
                    .orElse(null);
        } catch (Exception e) {
            return null;
        }
    }

    private String buildScopeLabel(LocalDate exactDate, AiSummaryRequest r) {
        List<String> parts = new ArrayList<>();
        if (exactDate != null) {
            parts.add(exactDate.toString());
        } else {
            String rng = r.range() == null ? "today" : r.range();
            parts.add(switch (rng) {
                case "3d" -> "近 3 天";
                case "7d" -> "近 7 天";
                case "all" -> "全部已入库";
                default -> "今日";
            });
        }
        if (r.onlyHoldings()) parts.add("我的实盘持仓");
        if (r.targets() != null && !r.targets().isEmpty()) {
            List<String> names = r.targets().stream().map(c -> {
                TargetSpec s = NewsRadarRuleEngine.findTarget(c);
                if (s != null) return s.name();
                String resolved = resolveInstrumentName(c);
                return resolved != null ? (resolved + "(" + c + ")") : c;
            }).toList();
            parts.add(String.join(" + ", names));
        }
        if (r.keyword() != null && !r.keyword().isBlank()) {
            parts.add("关键词「" + r.keyword().trim() + "」");
        }
        return String.join(" · ", parts);
    }
}

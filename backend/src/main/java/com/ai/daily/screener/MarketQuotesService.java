package com.ai.daily.screener;

import com.ai.daily.entity.EtfPriceHistory;
import com.ai.daily.marketflow.MarketFlowDTO;
import com.ai.daily.marketflow.MarketFlowRepository;
import com.ai.daily.marketflow.MarketFlowService;
import com.ai.daily.screener.GlobalBenchmarkKlineDTO.CapitalFlowMeta;
import com.ai.daily.screener.GlobalBenchmarkKlineDTO.DailyBarView;
import com.ai.daily.screener.GlobalBenchmarkKlineDTO.GlobalBenchmarkKlineView;
import com.ai.daily.screener.GlobalBenchmarkKlineDTO.PeValuationSummary;
import com.ai.daily.screener.GlobalBenchmarkKlineDTO.RelatedEtfLink;
import com.ai.daily.screener.GlobalBenchmarkKlineRepository.DailyBarRow;
import com.ai.daily.screener.MarketPulseDTO.GlobalBenchmarkCard;
import com.ai.daily.screener.MarketPulseRuleEngine.GlobalSpec;
import com.ai.daily.screener.MarketQuotesDTO.MarketQuotesBoardView;
import com.ai.daily.screener.MarketQuotesDTO.QuoteListItem;
import com.ai.daily.screener.MarketQuotesDTO.QuoteSearchHit;
import com.ai.daily.screener.MarketQuotesSectorDTO.SectorRotationView;
import com.ai.daily.screener.MarketQuotesSectorDTO.SectorSnapshotView;
import com.ai.daily.screener.MarketQuotesSectorRules.EtfDailyObservation;
import com.ai.daily.service.EtfPriceHistoryService;
import com.ai.daily.warehouse.InstrumentCode;
import com.ai.daily.warehouse.InstrumentResolver;
import com.ai.daily.warehouse.WarehouseRepository;
import com.ai.daily.warehouse.WarehouseRows;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.lang.Nullable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

/**
 * 「市场行情（/market-quotes）」与全站通用 K 线看盘编排服务（ADR-040）。
 *
 * <ul>
 *   <li>支持 A 股个股、场内 ETF、核心大盘指数与 12 项全球跨市场风向统一查 K 线；</li>
 *   <li>严守数据纪律：零东财外呼、本地数仓优先、缺失时仅温和走腾讯前复权翻页日线并做进程内缓存；</li>
 *   <li>严守 {@code md_price_daily} 单源锁，绝不跨源混写既有数仓表。</li>
 * </ul>
 */
@Slf4j
@Service
public class MarketQuotesService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final BigDecimal YI = BigDecimal.valueOf(100_000_000L);
    private static final long BOARD_CACHE_SECONDS = 30;
    private static final long QUOTE_INTRADAY_CACHE_SECONDS = 15;
    private static final long QUOTE_OFFHOURS_CACHE_SECONDS = 60;
    private static final long INCREMENTAL_ATTEMPT_COOLDOWN_MINUTES = 10;
    private static final int KLINE_CACHE_MAX = 100;
    private static final int TENCENT_MAX_PAGES = 8; // 8 * 800 = 最多 6,400 个交易日（约 26 年）
    private static final int TENCENT_INCREMENTAL_ROWS = 60;
    private static final double QFQ_DRIFT_TOLERANCE = 0.001; // 重叠交易日收盘价偏差 >= 0.1% 判定发生除权除息
    private static final LocalTime INTRADAY_START = LocalTime.of(9, 15);
    private static final LocalTime MARKET_CLOSE_SETTLED = LocalTime.of(15, 5);

    record StaticSpec(String code, String tencentSymbol, String name, String assetType, String tag, String market) {}

    static final List<StaticSpec> CORE_INDICES = List.of(
            new StaticSpec("SH000001", "sh000001", "上证指数", "INDEX", "A股核心指数", "SH"),
            new StaticSpec("SZ399001", "sz399001", "深证成指", "INDEX", "A股核心指数", "SZ"),
            new StaticSpec("SZ399006", "sz399006", "创业板指", "INDEX", "成长宽基", "SZ"),
            new StaticSpec("SH000688", "sh000688", "科创50", "INDEX", "硬科技宽基", "SH"),
            new StaticSpec("SH000300", "sh000300", "沪深300", "INDEX", "蓝筹宽基", "SH"),
            new StaticSpec("SH000905", "sh000905", "中证500", "INDEX", "中盘宽基", "SH"),
            new StaticSpec("SH000852", "sh000852", "中证1000", "INDEX", "小盘宽基", "SH"),
            new StaticSpec("SH000016", "sh000016", "上证50", "INDEX", "超大盘蓝筹", "SH"),
            new StaticSpec("BJ899050", "bj899050", "北证50", "INDEX", "北交所宽基", "BJ")
    );

    static final List<StaticSpec> BELLWETHER_STOCKS = List.of(
            new StaticSpec("600519", "sh600519", "贵州茅台", "STOCK", "白酒消费", "SH"),
            new StaticSpec("300750", "sz300750", "宁德时代", "STOCK", "锂电新能源", "SZ"),
            new StaticSpec("002594", "sz002594", "比亚迪", "STOCK", "新能源汽车", "SZ"),
            new StaticSpec("688981", "sh688981", "中芯国际", "STOCK", "半导体晶圆", "SH"),
            new StaticSpec("688256", "sh688256", "寒武纪", "STOCK", "AI算力芯片", "SH"),
            new StaticSpec("601138", "sh601138", "工业富联", "STOCK", "AI算力硬件", "SH"),
            new StaticSpec("300308", "sz300308", "中际旭创", "STOCK", "光模块CPO", "SZ"),
            new StaticSpec("600036", "sh600036", "招商银行", "STOCK", "银行蓝筹", "SH"),
            new StaticSpec("601318", "sh601318", "中国平安", "STOCK", "保险金融", "SH"),
            new StaticSpec("300059", "sz300059", "东方财富", "STOCK", "互联网券商", "SZ"),
            new StaticSpec("601899", "sh601899", "紫金矿业", "STOCK", "有色黄金", "SH"),
            new StaticSpec("600938", "sh600938", "中国海油", "STOCK", "能源高股息", "SH"),
            new StaticSpec("600900", "sh600900", "长江电力", "STOCK", "公用高股息", "SH"),
            new StaticSpec("000333", "sz000333", "美的集团", "STOCK", "白电制造", "SZ"),
            new StaticSpec("002475", "sz002475", "立讯精密", "STOCK", "消费电子", "SZ"),
            new StaticSpec("300760", "sz300760", "迈瑞医疗", "STOCK", "医疗器械", "SZ")
    );

    public static List<String> bellwetherStockCodes() {
        return BELLWETHER_STOCKS.stream().map(StaticSpec::code).toList();
    }

    private static final Set<String> GLOBAL_SYMBOL_SET = MarketPulseRuleEngine.GLOBAL_BENCHMARKS.stream()
            .map(GlobalSpec::symbol)
            .collect(Collectors.toUnmodifiableSet());

    private static final Map<String, StaticSpec> CORE_INDEX_BY_KEY = buildIndexLookup();

    private static Map<String, StaticSpec> buildIndexLookup() {
        Map<String, StaticSpec> m = new LinkedHashMap<>();
        for (StaticSpec s : CORE_INDICES) {
            m.put(s.code().toUpperCase(Locale.ROOT), s);
            m.put(s.tencentSymbol().toUpperCase(Locale.ROOT), s);
        }
        return Map.copyOf(m);
    }

    private final GlobalBenchmarkKlineService globalBenchmarkKlineService;
    private final InstrumentResolver instrumentResolver;
    private final IndexFundPool indexFundPool;
    private final WarehouseRepository warehouseRepository;
    private final EtfPriceHistoryService etfPriceHistoryService;
    private final AltQuoteSource altQuoteSource;
    private final TencentInstrumentSearchClient searchClient;
    private final ScreenerCache screenerCache;
    private final MarketPulseClient marketPulseClient;
    @Nullable
    private final MarketPulseService marketPulseService;
    @Nullable
    private final KlinePeValuationResolver peValuationResolver;
    @Nullable
    private final MarketQuotesKlineRepository klineRepository;
    @Nullable
    private final MarketFlowRepository marketFlowRepository;
    @Nullable
    private final MarketFlowService marketFlowService;
    private final boolean klineAutoSyncEnabled;

    @Autowired
    public MarketQuotesService(
            GlobalBenchmarkKlineService globalBenchmarkKlineService,
            InstrumentResolver instrumentResolver,
            IndexFundPool indexFundPool,
            WarehouseRepository warehouseRepository,
            EtfPriceHistoryService etfPriceHistoryService,
            AltQuoteSource altQuoteSource,
            TencentInstrumentSearchClient searchClient,
            ScreenerCache screenerCache,
            MarketPulseClient marketPulseClient,
            @Nullable MarketPulseService marketPulseService,
            @Nullable KlinePeValuationResolver peValuationResolver,
            @Nullable MarketQuotesKlineRepository klineRepository,
            @Nullable MarketFlowRepository marketFlowRepository,
            @Nullable MarketFlowService marketFlowService,
            @Value("${market-quotes.kline-auto-sync-enabled:true}") boolean klineAutoSyncEnabled) {
        this.globalBenchmarkKlineService = globalBenchmarkKlineService;
        this.instrumentResolver = instrumentResolver;
        this.indexFundPool = indexFundPool;
        this.warehouseRepository = warehouseRepository;
        this.etfPriceHistoryService = etfPriceHistoryService;
        this.altQuoteSource = altQuoteSource;
        this.searchClient = searchClient;
        this.screenerCache = screenerCache;
        this.marketPulseClient = marketPulseClient;
        this.marketPulseService = marketPulseService;
        this.peValuationResolver = peValuationResolver;
        this.klineRepository = klineRepository;
        this.marketFlowRepository = marketFlowRepository;
        this.marketFlowService = marketFlowService;
        this.klineAutoSyncEnabled = klineAutoSyncEnabled;
    }

    /** 兼容既有 13 参构造器（历史单测零修改）。 */
    public MarketQuotesService(
            GlobalBenchmarkKlineService globalBenchmarkKlineService,
            InstrumentResolver instrumentResolver,
            IndexFundPool indexFundPool,
            WarehouseRepository warehouseRepository,
            EtfPriceHistoryService etfPriceHistoryService,
            AltQuoteSource altQuoteSource,
            TencentInstrumentSearchClient searchClient,
            ScreenerCache screenerCache,
            MarketPulseClient marketPulseClient,
            @Nullable MarketPulseService marketPulseService,
            @Nullable KlinePeValuationResolver peValuationResolver,
            @Nullable MarketQuotesKlineRepository klineRepository,
            boolean klineAutoSyncEnabled) {
        this(globalBenchmarkKlineService, instrumentResolver, indexFundPool, warehouseRepository,
                etfPriceHistoryService, altQuoteSource, searchClient, screenerCache,
                marketPulseClient, marketPulseService, peValuationResolver, klineRepository,
                null, null, klineAutoSyncEnabled);
    }

    /** 兼容既有 11 参构造器（历史单测零修改）。 */
    public MarketQuotesService(
            GlobalBenchmarkKlineService globalBenchmarkKlineService,
            InstrumentResolver instrumentResolver,
            IndexFundPool indexFundPool,
            WarehouseRepository warehouseRepository,
            EtfPriceHistoryService etfPriceHistoryService,
            AltQuoteSource altQuoteSource,
            TencentInstrumentSearchClient searchClient,
            ScreenerCache screenerCache,
            MarketPulseClient marketPulseClient,
            @Nullable MarketPulseService marketPulseService,
            @Nullable KlinePeValuationResolver peValuationResolver) {
        this(globalBenchmarkKlineService, instrumentResolver, indexFundPool, warehouseRepository,
                etfPriceHistoryService, altQuoteSource, searchClient, screenerCache,
                marketPulseClient, marketPulseService, peValuationResolver, null, null, null, false);
    }

    /** 兼容既有 10 参构造器（历史单测零修改）。 */
    public MarketQuotesService(
            GlobalBenchmarkKlineService globalBenchmarkKlineService,
            InstrumentResolver instrumentResolver,
            IndexFundPool indexFundPool,
            WarehouseRepository warehouseRepository,
            EtfPriceHistoryService etfPriceHistoryService,
            AltQuoteSource altQuoteSource,
            TencentInstrumentSearchClient searchClient,
            ScreenerCache screenerCache,
            MarketPulseClient marketPulseClient,
            @Nullable MarketPulseService marketPulseService) {
        this(globalBenchmarkKlineService, instrumentResolver, indexFundPool, warehouseRepository,
                etfPriceHistoryService, altQuoteSource, searchClient, screenerCache,
                marketPulseClient, marketPulseService, null, null, null, null, false);
    }

    public record KlinePersistStatus(
            boolean running,
            int coreTargetSymbols,
            int persistedSymbols,
            int upToDateSymbols,
            long totalBars,
            String expectedClosedDate,
            String lastSyncAt,
            String lastSummary
    ) {}

    private record CachedBoard(MarketQuotesBoardView view, LocalDateTime at) {}
    private record CachedQuote(MarketDataClient.EtfQuote quote, LocalDateTime at) {}
    private record CachedBars(List<DailyBarRow> bars, String source, LocalDate closedAsOf, LocalDateTime at) {}
    private record CachedAvailableDates(List<LocalDate> dates, LocalDateTime at) {}

    private volatile CachedBoard boardCache;
    private volatile CachedAvailableDates availableDatesCache;
    private final Object boardLock = new Object();
    private final Map<String, CachedQuote> quoteCache = new ConcurrentHashMap<>();
    private final Map<String, CachedBars> barsCache = new ConcurrentHashMap<>();
    private final Map<String, LocalDateTime> incrementalAttemptAt = new ConcurrentHashMap<>();
    private final AtomicBoolean batchSyncRunning = new AtomicBoolean(false);
    private volatile LocalDateTime lastBatchSyncAt;
    private volatile String lastBatchSyncSummary = "尚未执行批量持久化同步";

    // ==================================================================
    // 1. 市场行情板（核心指数 / 主流 ETF / 龙头个股 / 全球跨市场）
    // ==================================================================

    public MarketQuotesBoardView getBoard() {
        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        CachedBoard hit = boardCache;
        if (hit != null && Duration.between(hit.at(), now).getSeconds() < BOARD_CACHE_SECONDS) {
            return hit.view();
        }
        synchronized (boardLock) {
            now = LocalDateTime.now(SHANGHAI);
            hit = boardCache;
            if (hit != null && Duration.between(hit.at(), now).getSeconds() < BOARD_CACHE_SECONDS) {
                return hit.view();
            }
            return refreshBoard(now);
        }
    }

    private MarketQuotesBoardView refreshBoard(LocalDateTime now) {

        // 分别批量拉取指数、ETF、龙头个股实时报价（指数单批避免 sh000001 与 sz000001 键碰撞）
        List<StaticSpec> etfSpecs = curatedEtfSpecs();
        Map<String, MarketDataClient.EtfQuote> indexQuotes = fetchQuotesSafe(
                CORE_INDICES.stream().map(StaticSpec::tencentSymbol).toList());
        Map<String, MarketDataClient.EtfQuote> etfQuotes = fetchQuotesSafe(
                etfSpecs.stream().map(StaticSpec::tencentSymbol).toList());
        Map<String, MarketDataClient.EtfQuote> stockQuotes = fetchQuotesSafe(
                BELLWETHER_STOCKS.stream().map(StaticSpec::tencentSymbol).toList());

        List<QuoteListItem> indices = new ArrayList<>(CORE_INDICES.size());
        for (StaticSpec s : CORE_INDICES) {
            String bare = s.tencentSymbol().substring(2);
            indices.add(toListItem(s, indexQuotes.get(bare), 2));
        }

        List<QuoteListItem> etfs = new ArrayList<>(etfSpecs.size());
        for (StaticSpec s : etfSpecs) {
            etfs.add(toListItem(s, etfQuotes.get(s.code()), 3));
        }
        // 默认优先按市值规模降序、再按日成交额降序排序，让大市值高流动性旗舰 ETF 排在最前面
        etfs.sort(Comparator
                .comparing(QuoteListItem::marketCapYi, Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(QuoteListItem::amountYi, Comparator.nullsLast(Comparator.reverseOrder())));

        List<QuoteListItem> stocks = new ArrayList<>(BELLWETHER_STOCKS.size());
        for (StaticSpec s : BELLWETHER_STOCKS) {
            stocks.add(toListItem(s, stockQuotes.get(s.code()), 2));
        }

        List<QuoteListItem> globals = loadGlobalItems();

        MarketQuotesBoardView view = new MarketQuotesBoardView(
                now.format(DT_FMT), indices, etfs, stocks, globals);
        boardCache = new CachedBoard(view, now);
        return view;
    }

    // ==================================================================
    // 1.5 11 同质板块分类快照与多交易日板块轮动热力矩阵（基于持久化前复权日K + 盘中实时叠合）
    // ==================================================================

    private static final long AVAILABLE_DATES_CACHE_SECONDS = 60;
    private static final int MIN_LIVE_OVERLAY_ETFS = 20;
    private static final int MIN_PERSISTED_SETTLED_ETFS = 80;
    private static final LocalTime LIVE_OVERLAY_START = LocalTime.of(9, 25);

    /**
     * 获取指定交易日（或最新/今日实时）的 11 同质板块分类快照（展开含全部 138 只旗舰 ETF，均涨跌按同指数赛道去重）。
     */
    public SectorSnapshotView getSectorSnapshot(@Nullable LocalDate requestedDate) {
        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        LocalDate today = now.toLocalDate();
        List<String> catalogSymbols = catalogEtfSymbols();
        List<String> catalogCodes = catalogEtfCodes();

        List<LocalDate> persistedDates = loadAvailableEtfDatesAsc(catalogSymbols, now);
        boolean pureHistorical = requestedDate != null && requestedDate.isBefore(today) && !persistedDates.isEmpty();

        Map<String, EtfDailyObservation> liveOverlay = pureHistorical ? Map.of() : loadTodayLiveOverlaySafe(now);
        boolean liveValid = liveOverlay.size() >= MIN_LIVE_OVERLAY_ETFS;

        // 判断今天是否已经完整落库收盘（盘后 15:15 同步完成）
        boolean todayPersistedInDb = persistedDates.contains(today);
        boolean todaySettledInDb = false;
        if (!pureHistorical && todayPersistedInDb && !now.toLocalTime().isBefore(MARKET_CLOSE_SETTLED) && klineRepository != null) {
            todaySettledInDb = loadBarsSingleDateMap(catalogSymbols, today).size() >= MIN_PERSISTED_SETTLED_ETFS;
        }

        boolean appendTodayOption = pureHistorical
                ? (ChinaTradingCalendar.isTradingDay(today)
                        && !now.toLocalTime().isBefore(LIVE_OVERLAY_START)
                        && !todayPersistedInDb)
                : (liveValid && !todaySettledInDb);
        List<LocalDate> effectiveDates = buildEffectiveAvailableDates(persistedDates, today, appendTodayOption);

        // 场景 A：空库冷启动兜底（仅走实时看板，不报错）
        if (effectiveDates.isEmpty()) {
            if (requestedDate != null && !requestedDate.equals(today)) {
                throw new IllegalArgumentException("暂无 " + requestedDate + " 的 ETF 板块历史行情记录（历史日 K 正在初始化落库）");
            }
            Map<String, EtfDailyObservation> fallbackLive = loadAnyLiveBoardObservations();
            LocalDate fallbackDate = resolveLatestBoardQuoteDate(today);
            return MarketQuotesSectorRules.buildSnapshot(
                    fallbackDate,
                    isIntradaySession(now),
                    false,
                    fallbackLive,
                    List.of(fallbackDate),
                    now.format(DT_FMT));
        }

        LocalDate targetDate = requestedDate != null
                ? requestedDate
                : effectiveDates.get(effectiveDates.size() - 1);

        // 场景 B：今日盘中/盘后待落库实时叠合
        if (targetDate.equals(today) && liveValid && !todaySettledInDb) {
            Map<String, EtfDailyObservation> enriched = attachNetFlowOnly(liveOverlay, catalogCodes, today);
            return MarketQuotesSectorRules.buildSnapshot(
                    today,
                    true,
                    false,
                    enriched,
                    effectiveDates,
                    now.format(DT_FMT));
        }

        // 场景 C：历史已收盘交易日（含已收盘落库的今日）
        int idx = persistedDates.indexOf(targetDate);
        if (idx < 0) {
            throw new IllegalArgumentException("暂无 " + targetDate + " 的 ETF 板块历史行情记录");
        }

        LocalDate fromDate = idx > 0 ? persistedDates.get(idx - 1) : targetDate;
        Map<String, List<DailyBarRow>> barsBySym = klineRepository == null
                ? Map.of()
                : klineRepository.findBetweenBatchAsc(catalogSymbols, fromDate, targetDate);
        Map<String, MarketFlowDTO.EtfShareFlowRow> flowByCode = loadShareFlowsByDateSafe(catalogCodes, targetDate);
        boolean enrichLiveToday = targetDate.equals(today) && liveValid;

        Map<String, EtfDailyObservation> obsByCode = buildClosedDayObservations(
                targetDate, barsBySym, flowByCode, enrichLiveToday ? liveOverlay : Map.of());

        return MarketQuotesSectorRules.buildSnapshot(
                targetDate,
                false,
                !enrichLiveToday,
                obsByCode,
                effectiveDates,
                now.format(DT_FMT));
    }

    /**
     * 获取最近 N 个交易日（默认 20，支持 5/10/20/60，可指定截至日期历史回溯）的 11 同质板块轮动热力矩阵 + 末日复盘明细。
     */
    public SectorRotationView getSectorRotation(int days, @Nullable LocalDate requestedEndDate) {
        int safeDays = Math.max(5, Math.min(days, 60));
        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        LocalDate today = now.toLocalDate();
        List<String> catalogSymbols = catalogEtfSymbols();
        List<String> catalogCodes = catalogEtfCodes();

        List<LocalDate> persistedDates = loadAvailableEtfDatesAsc(catalogSymbols, now);
        boolean pureHistorical = requestedEndDate != null && requestedEndDate.isBefore(today) && !persistedDates.isEmpty();

        Map<String, EtfDailyObservation> liveOverlay = pureHistorical ? Map.of() : loadTodayLiveOverlaySafe(now);
        boolean liveValid = liveOverlay.size() >= MIN_LIVE_OVERLAY_ETFS;

        boolean todayPersistedInDb = persistedDates.contains(today);
        boolean todaySettledInDb = false;
        if (!pureHistorical && todayPersistedInDb && !now.toLocalTime().isBefore(MARKET_CLOSE_SETTLED) && klineRepository != null) {
            todaySettledInDb = loadBarsSingleDateMap(catalogSymbols, today).size() >= MIN_PERSISTED_SETTLED_ETFS;
        }
        boolean useTodayLiveOverlay = !pureHistorical && liveValid && !todaySettledInDb;
        boolean appendTodayOption = pureHistorical
                ? (ChinaTradingCalendar.isTradingDay(today)
                        && !now.toLocalTime().isBefore(LIVE_OVERLAY_START)
                        && !todayPersistedInDb)
                : useTodayLiveOverlay;
        List<LocalDate> effectiveDates = buildEffectiveAvailableDates(persistedDates, today, appendTodayOption);

        // 空库兜底：返回单日实时视图
        if (effectiveDates.isEmpty()) {
            Map<String, EtfDailyObservation> fallbackLive = loadAnyLiveBoardObservations();
            LocalDate fallbackDate = resolveLatestBoardQuoteDate(today);
            SectorSnapshotView snap = MarketQuotesSectorRules.buildSnapshot(
                    fallbackDate, isIntradaySession(now), false, fallbackLive, List.of(fallbackDate), now.format(DT_FMT));
            return MarketQuotesSectorRules.buildRotation(
                    safeDays,
                    List.of(fallbackDate),
                    isIntradaySession(now) ? fallbackDate : null,
                    Map.of(fallbackDate, fallbackLive),
                    List.of(fallbackDate),
                    snap);
        }

        // 定位截至交易日：若传入非交易日，自动吸附到不晚于该日期的最近一个交易日
        int endIdx = effectiveDates.size() - 1;
        if (requestedEndDate != null) {
            endIdx = -1;
            for (int i = effectiveDates.size() - 1; i >= 0; i--) {
                if (!effectiveDates.get(i).isAfter(requestedEndDate)) {
                    endIdx = i;
                    break;
                }
            }
            if (endIdx < 0) {
                throw new IllegalArgumentException(
                        "截至日期 " + requestedEndDate + " 早于本地历史库起始交易日（" + effectiveDates.get(0) + "）");
            }
        }

        int startIdx = Math.max(0, endIdx - safeDays + 1);
        List<LocalDate> windowDates = new ArrayList<>(effectiveDates.subList(startIdx, endIdx + 1));
        LocalDate windowEnd = windowDates.get(windowDates.size() - 1);
        boolean windowIncludesLiveToday = useTodayLiveOverlay && windowEnd.equals(today);

        // 批量查库区间：向左多带 1 个交易日，确保首列也能在 pct_change 缺失时由前收兜底算出涨跌幅
        List<LocalDate> dbDatesInWindow = windowDates.stream()
                .filter(d -> !(windowIncludesLiveToday && d.equals(today)))
                .toList();

        Map<LocalDate, Map<String, EtfDailyObservation>> obsByDate = new LinkedHashMap<>();
        for (LocalDate d : windowDates) {
            obsByDate.put(d, new LinkedHashMap<>());
        }

        Map<String, List<DailyBarRow>> barsBySym = Map.of();
        if (!dbDatesInWindow.isEmpty() && klineRepository != null) {
            LocalDate firstDbDate = dbDatesInWindow.get(0);
            int firstPersistedIdx = persistedDates.indexOf(firstDbDate);
            LocalDate queryFrom = firstPersistedIdx > 0 ? persistedDates.get(firstPersistedIdx - 1) : firstDbDate;
            LocalDate queryTo = dbDatesInWindow.get(dbDatesInWindow.size() - 1);
            barsBySym = klineRepository.findBetweenBatchAsc(catalogSymbols, queryFrom, queryTo);

            Set<LocalDate> dbDateSet = new LinkedHashSet<>(dbDatesInWindow);
            for (MarketQuotesEtfCatalog.Entry entry : MarketQuotesEtfCatalog.ALL) {
                List<DailyBarRow> bars = barsBySym.get(entry.tencentSymbol());
                if (bars == null || bars.isEmpty()) continue;
                BigDecimal prevClose = null;
                for (DailyBarRow bar : bars) {
                    BigDecimal pct = MarketQuotesSectorRules.resolvePctChange(
                            bar.pctChange(), bar.closePrice(), prevClose);
                    if (dbDateSet.contains(bar.tradeDate())) {
                        BigDecimal estAmt = MarketQuotesSectorRules.estimateAmountYi(
                                bar.closePrice(), bar.volume(), null);
                        obsByDate.get(bar.tradeDate()).put(
                                entry.code(),
                                new EtfDailyObservation(entry.code(), bar.closePrice(), pct, estAmt, null, null));
                    }
                    if (bar.closePrice() != null && bar.closePrice().signum() > 0) {
                        prevClose = bar.closePrice();
                    }
                }
            }
        }

        if (windowIncludesLiveToday) {
            obsByDate.put(today, new LinkedHashMap<>(liveOverlay));
        }

        // 末日盘面复盘快照直接复用已加载数据并叠加当日交易所官方 T+1 净申赎（零重复查 K 线库）
        Map<String, MarketFlowDTO.EtfShareFlowRow> endFlowByCode = loadShareFlowsByDateSafe(catalogCodes, windowEnd);
        Map<String, EtfDailyObservation> endObs;
        boolean endIntraday;
        boolean endAmountEstimated;
        if (windowIncludesLiveToday) {
            endObs = attachNetFlowOnly(liveOverlay, catalogCodes, today);
            endIntraday = true;
            endAmountEstimated = false;
        } else {
            boolean enrichLiveToday = windowEnd.equals(today) && liveValid;
            endObs = buildClosedDayObservations(
                    windowEnd, barsBySym, endFlowByCode, enrichLiveToday ? liveOverlay : Map.of());
            endIntraday = false;
            endAmountEstimated = !enrichLiveToday;
        }

        SectorSnapshotView selectedSnap = MarketQuotesSectorRules.buildSnapshot(
                windowEnd,
                endIntraday,
                endAmountEstimated,
                endObs,
                effectiveDates,
                now.format(DT_FMT));

        return MarketQuotesSectorRules.buildRotation(
                safeDays,
                windowDates,
                windowIncludesLiveToday ? today : null,
                obsByDate,
                effectiveDates,
                selectedSnap);
    }

    private List<String> catalogEtfSymbols() {
        return MarketQuotesEtfCatalog.ALL.stream()
                .map(MarketQuotesEtfCatalog.Entry::tencentSymbol)
                .toList();
    }

    private List<String> catalogEtfCodes() {
        return MarketQuotesEtfCatalog.ALL.stream()
                .map(MarketQuotesEtfCatalog.Entry::code)
                .toList();
    }

    private List<LocalDate> loadAvailableEtfDatesAsc(List<String> catalogSymbols, LocalDateTime now) {
        if (klineRepository == null) return List.of();
        CachedAvailableDates hit = availableDatesCache;
        if (hit != null && Duration.between(hit.at(), now).getSeconds() < AVAILABLE_DATES_CACHE_SECONDS) {
            return hit.dates();
        }
        try {
            List<LocalDate> dates = List.copyOf(klineRepository.findDistinctTradeDatesAsc(catalogSymbols));
            availableDatesCache = new CachedAvailableDates(dates, now);
            return dates;
        } catch (Exception e) {
            log.debug("查询市场行情 ETF 可用交易日列表失败: {}", e.getMessage());
            return hit == null ? List.of() : hit.dates();
        }
    }

    private Map<String, DailyBarRow> loadBarsSingleDateMap(List<String> catalogSymbols, LocalDate date) {
        if (klineRepository == null || date == null) return Map.of();
        Map<String, List<DailyBarRow>> raw = klineRepository.findBetweenBatchAsc(catalogSymbols, date, date);
        Map<String, DailyBarRow> out = new LinkedHashMap<>(raw.size());
        for (Map.Entry<String, List<DailyBarRow>> e : raw.entrySet()) {
            if (e.getValue() != null && !e.getValue().isEmpty()) {
                out.put(e.getKey(), e.getValue().get(e.getValue().size() - 1));
            }
        }
        return out;
    }

    private static List<LocalDate> buildEffectiveAvailableDates(
            List<LocalDate> persistedDates, LocalDate today, boolean appendToday) {
        List<LocalDate> out = new ArrayList<>(persistedDates.size() + 1);
        out.addAll(persistedDates);
        if (appendToday && (out.isEmpty() || !out.get(out.size() - 1).equals(today))) {
            out.add(today);
        }
        return out;
    }

    /** 仅在 A 股交易日 09:25 之后且实时报价日期确属今日时，构建今日盘中临时叠合观察集。 */
    private Map<String, EtfDailyObservation> loadTodayLiveOverlaySafe(LocalDateTime now) {
        LocalDate today = now.toLocalDate();
        if (!ChinaTradingCalendar.isTradingDay(today) || now.toLocalTime().isBefore(LIVE_OVERLAY_START)) {
            return Map.of();
        }
        try {
            MarketQuotesBoardView board = getBoard();
            if (board == null || board.etfs() == null || board.etfs().isEmpty()) {
                return Map.of();
            }
            String todayPrefix = today.toString();
            Map<String, EtfDailyObservation> out = new LinkedHashMap<>();
            for (QuoteListItem q : board.etfs()) {
                if (q == null || q.code() == null || q.price() == null || q.price().signum() <= 0) continue;
                if (q.pctChange() == null) continue;
                if (q.quoteTime() == null || !q.quoteTime().startsWith(todayPrefix)) continue;
                out.put(q.code(), new EtfDailyObservation(
                        q.code(), q.price(), q.pctChange(), q.amountYi(), q.marketCapYi(), null));
            }
            return out;
        } catch (Exception e) {
            log.debug("构建今日盘中板块实时叠合跳过: {}", e.getMessage());
            return Map.of();
        }
    }

    private Map<String, EtfDailyObservation> loadAnyLiveBoardObservations() {
        try {
            MarketQuotesBoardView board = getBoard();
            if (board == null || board.etfs() == null) return Map.of();
            Map<String, EtfDailyObservation> out = new LinkedHashMap<>();
            for (QuoteListItem q : board.etfs()) {
                if (q == null || q.code() == null) continue;
                out.put(q.code(), new EtfDailyObservation(
                        q.code(), q.price(), q.pctChange(), q.amountYi(), q.marketCapYi(), null));
            }
            return out;
        } catch (Exception e) {
            return Map.of();
        }
    }

    private LocalDate resolveLatestBoardQuoteDate(LocalDate fallback) {
        try {
            MarketQuotesBoardView board = getBoard();
            if (board != null && board.etfs() != null) {
                for (QuoteListItem q : board.etfs()) {
                    if (q != null && q.quoteTime() != null && q.quoteTime().length() >= 10) {
                        return LocalDate.parse(q.quoteTime().substring(0, 10));
                    }
                }
            }
        } catch (Exception ignored) {
            // fallback
        }
        return fallback;
    }

    private Map<String, MarketFlowDTO.EtfShareFlowRow> loadShareFlowsByDateSafe(
            List<String> catalogCodes, LocalDate tradeDate) {
        if (marketFlowRepository == null || tradeDate == null) return Map.of();
        try {
            return marketFlowRepository.findEtfShareFlowsByDate(catalogCodes, tradeDate);
        } catch (Exception e) {
            log.debug("按日查询 ETF 官方净申赎跳过 date={}: {}", tradeDate, e.getMessage());
            return Map.of();
        }
    }

    private Map<String, EtfDailyObservation> attachNetFlowOnly(
            Map<String, EtfDailyObservation> base, List<String> catalogCodes, LocalDate tradeDate) {
        Map<String, MarketFlowDTO.EtfShareFlowRow> flowByCode = loadShareFlowsByDateSafe(catalogCodes, tradeDate);
        if (flowByCode.isEmpty()) return base;
        Map<String, EtfDailyObservation> out = new LinkedHashMap<>(base.size());
        for (Map.Entry<String, EtfDailyObservation> e : base.entrySet()) {
            EtfDailyObservation obs = e.getValue();
            MarketFlowDTO.EtfShareFlowRow flow = flowByCode.get(e.getKey());
            BigDecimal flowYi = flow == null ? null : MarketQuotesSectorRules.yuanToYi(flow.estNetFlow());
            out.put(e.getKey(), new EtfDailyObservation(
                    obs.code(), obs.price(), obs.pctChange(), obs.amountYi(), obs.marketCapYi(), flowYi));
        }
        return out;
    }

    private static Map<String, EtfDailyObservation> buildClosedDayObservations(
            LocalDate targetDate,
            Map<String, List<DailyBarRow>> barsBySym,
            Map<String, MarketFlowDTO.EtfShareFlowRow> flowByCode,
            Map<String, EtfDailyObservation> liveTodayEnrich) {
        Map<String, EtfDailyObservation> out = new LinkedHashMap<>();
        for (MarketQuotesEtfCatalog.Entry entry : MarketQuotesEtfCatalog.ALL) {
            List<DailyBarRow> bars = barsBySym.get(entry.tencentSymbol());
            DailyBarRow targetBar = null;
            BigDecimal prevClose = null;
            if (bars != null) {
                for (DailyBarRow bar : bars) {
                    if (bar.tradeDate().equals(targetDate)) {
                        targetBar = bar;
                        break;
                    }
                    if (bar.tradeDate().isBefore(targetDate)
                            && bar.closePrice() != null && bar.closePrice().signum() > 0) {
                        prevClose = bar.closePrice();
                    }
                }
            }
            if (targetBar == null) continue;
            BigDecimal pct = MarketQuotesSectorRules.resolvePctChange(
                    targetBar.pctChange(), targetBar.closePrice(), prevClose);
            MarketFlowDTO.EtfShareFlowRow flow = flowByCode.get(entry.code());
            EtfDailyObservation liveRef = liveTodayEnrich.get(entry.code());
            BigDecimal amountYi = (liveRef != null && liveRef.amountYi() != null)
                    ? liveRef.amountYi()
                    : MarketQuotesSectorRules.estimateAmountYi(
                            targetBar.closePrice(), targetBar.volume(), flow == null ? null : flow.turnoverAmount());
            BigDecimal mcapYi = liveRef == null ? null : liveRef.marketCapYi();
            BigDecimal netFlowYi = flow == null ? null : MarketQuotesSectorRules.yuanToYi(flow.estNetFlow());
            out.put(entry.code(), new EtfDailyObservation(
                    entry.code(), targetBar.closePrice(), pct, amountYi, mcapYi, netFlowYi));
        }
        return out;
    }

    // ==================================================================
    // 2. 全市场代码 / 名称 / 拼音检索（股票 + ETF + 指数 + 全球风向）
    // ==================================================================

    public List<QuoteSearchHit> search(String rawQuery, int limit) {
        String q = rawQuery == null ? "" : rawQuery.strip();
        int safeLimit = Math.max(1, Math.min(limit, 20));
        if (q.isEmpty()) {
            return List.of();
        }
        String lower = q.toLowerCase(Locale.ROOT);
        String upper = q.toUpperCase(Locale.ROOT);
        Map<String, QuoteSearchHit> dedup = new LinkedHashMap<>();

        // 1) 全球 12 项风向
        for (GlobalSpec g : MarketPulseRuleEngine.GLOBAL_BENCHMARKS) {
            if (g.symbol().toLowerCase(Locale.ROOT).contains(lower)
                    || g.name().toLowerCase(Locale.ROOT).contains(lower)
                    || g.regionTag().toLowerCase(Locale.ROOT).contains(lower)) {
                dedup.putIfAbsent("GLOBAL:" + g.symbol(),
                        new QuoteSearchHit(g.symbol(), g.name(), "GLOBAL", g.regionTag(), "GLOBAL"));
            }
        }

        // 2) 核心 A 股指数
        for (StaticSpec idx : CORE_INDICES) {
            if (idx.code().toLowerCase(Locale.ROOT).contains(lower)
                    || idx.name().toLowerCase(Locale.ROOT).contains(lower)
                    || idx.tencentSymbol().toLowerCase(Locale.ROOT).contains(lower)) {
                dedup.putIfAbsent("INDEX:" + idx.code(),
                        new QuoteSearchHit(idx.code(), idx.name(), "INDEX", idx.tag(), idx.market()));
            }
        }

        // 3) 全行业旗舰 ETF 精选矩阵（134 只高市值高流动性代表）
        for (MarketQuotesEtfCatalog.Entry e : MarketQuotesEtfCatalog.ALL) {
            if (e.code().contains(q)
                    || e.name().toLowerCase(Locale.ROOT).contains(lower)
                    || e.sector().toLowerCase(Locale.ROOT).contains(lower)) {
                dedup.putIfAbsent("ETF:" + e.code(),
                        new QuoteSearchHit(e.code(), e.name(), "ETF", e.sector(), e.market()));
            }
        }

        // 4) 指数池主流 ETF
        for (IndexFundPool.Fund f : indexFundPool.withEtf()) {
            if (f.etfCode() == null || f.etfCode().isBlank()) continue;
            String etfName = f.etfName() != null && !f.etfName().isBlank() ? f.etfName() : f.indexName();
            if (f.etfCode().contains(q)
                    || (etfName != null && etfName.toLowerCase(Locale.ROOT).contains(lower))
                    || (f.indexName() != null && f.indexName().toLowerCase(Locale.ROOT).contains(lower))) {
                String market = f.etfCode().startsWith("5") ? "SH" : "SZ";
                dedup.putIfAbsent("ETF:" + f.etfCode(),
                        new QuoteSearchHit(f.etfCode(), etfName, "ETF", "核心ETF", market));
            }
        }

        // 4) 本地数仓 md_instrument（5,000+ A 股与全量场内 ETF，零外呼）
        try {
            for (WarehouseRows.Instrument ins : warehouseRepository.searchInstruments(q, 14)) {
                if (ins == null || ins.rawCode() == null) continue;
                String type = ins.assetType() == null ? "STOCK" : ins.assetType().toUpperCase(Locale.ROOT);
                String code = "INDEX".equals(type) ? ins.rawCode().toUpperCase(Locale.ROOT) : ins.rawCode();
                String tag = ins.industry() != null && !ins.industry().isBlank()
                        ? ins.industry()
                        : ("ETF".equals(type) ? "场内ETF" : "INDEX".equals(type) ? "指数" : "A股个股");
                dedup.putIfAbsent(type + ":" + code,
                        new QuoteSearchHit(code, ins.name() == null ? code : ins.name(), type, tag,
                                ins.market() == null ? "" : ins.market()));
            }
        } catch (Exception e) {
            log.debug("本地数仓标的检索跳过 q={}: {}", q, e.getMessage());
        }

        // 5) 腾讯 smartbox 实时联想（支持代码、名称与拼音如 gzmt / ndsd，过滤非 A 股/港美脏项，带冷却保护）
        if (dedup.size() < safeLimit) {
            for (TencentInstrumentSearchClient.Hint h : TencentInstrumentSearchClient.supported(searchClient.search(q, safeLimit))) {
                String mkt = h.market() == null ? "" : h.market().toUpperCase(Locale.ROOT);
                String rawType = h.type() == null ? "" : h.type().toUpperCase(Locale.ROOT);
                String assetType;
                String code;
                String tag;
                if (rawType.startsWith("ZS") || ("SH".equals(mkt) && h.code().startsWith("000"))
                        || h.code().startsWith("399") || h.code().startsWith("899")) {
                    assetType = "INDEX";
                    code = mkt + h.code();
                    tag = "大盘指数";
                } else if (rawType.contains("ETF") || h.code().startsWith("5") || h.code().startsWith("1")) {
                    assetType = "ETF";
                    code = h.code();
                    tag = "场内ETF";
                } else {
                    assetType = "STOCK";
                    code = h.code();
                    tag = "A股个股";
                }
                dedup.putIfAbsent(assetType + ":" + code,
                        new QuoteSearchHit(code, h.name(), assetType, tag, mkt));
            }
        }

        // 6) 若用户直接键入合法 6 位数字代码但前面未命中，补一条直达项
        if (q.matches("\\d{6}") && dedup.values().stream().noneMatch(x -> x.code().equals(upper))) {
            boolean etfLike = q.startsWith("5") || q.startsWith("1");
            String mkt = InstrumentCode.guessMarket(q);
            dedup.putIfAbsent("DIRECT:" + q, new QuoteSearchHit(
                    q, (etfLike ? "ETF " : "股票 ") + q, etfLike ? "ETF" : "STOCK", "代码直达", mkt));
        }

        return dedup.values().stream().limit(safeLimit).toList();
    }

    // ==================================================================
    // 3. 通用全历史 K 线与位置趋势诊断（全球 / 指数 / ETF / 个股四合一）
    // ==================================================================

    public GlobalBenchmarkKlineView getKline(String rawCode, String range, boolean isAdmin) {
        if (rawCode == null || rawCode.isBlank()) {
            throw new IllegalArgumentException("请提供有效的证券代码或指标代码");
        }
        String trimmed = rawCode.strip();

        // 1) 全球 12 项风向：直接走全球跨市场全历史库
        if (GLOBAL_SYMBOL_SET.contains(trimmed)) {
            return globalBenchmarkKlineService.getKline(trimmed, range, isAdmin);
        }

        // 2) A 股核心指数 / 场内 ETF / A 股个股
        StaticSpec knownIndex = CORE_INDEX_BY_KEY.get(trimmed.toUpperCase(Locale.ROOT));
        InstrumentCode instrument;
        if (knownIndex != null) {
            instrument = InstrumentCode.index(knownIndex.code(), knownIndex.market());
        } else {
            instrument = instrumentResolver.resolve(trimmed);
        }

        String tencentSym = toTencentSymbol(instrument);
        if (tencentSym == null) {
            throw new IllegalArgumentException("暂不支持该代码格式：" + trimmed);
        }

        String displaySymbol = instrument.isIndex() ? instrument.rawCode() : instrument.rawCode();
        int priceScale = instrument.isEtf() ? 3 : 2;

        // 查本地元数据 + 实时报价
        Optional<WarehouseRows.Instrument> meta = findInstrumentSafe(instrument);
        MarketDataClient.EtfQuote liveQuote = fetchSingleQuoteCached(tencentSym);

        String displayName = resolveDisplayName(knownIndex, instrument, meta.orElse(null), liveQuote);
        String regionTag = resolveRegionTag(knownIndex, instrument, meta.orElse(null));

        // 读全历史前复权日 K（热内存 → MySQL 持久化表秒开 / 增量追平 → 首次全量落库 → 多路兜底）
        List<DailyBarRow> bars = loadFullHistoryBars(instrument, tencentSym, displaySymbol, meta.orElse(null));

        GlobalBenchmarkCard liveCard = null;
        GlobalBenchmarkKlineRules.LiveBarOverride liveBar = null;
        if (liveQuote != null && liveQuote.price() != null && liveQuote.price().signum() > 0) {
            String qt = liveQuote.quoteTime() != null ? liveQuote.quoteTime().format(DT_FMT) : "";
            liveCard = new GlobalBenchmarkCard(
                    displaySymbol, displayName, regionTag,
                    liveQuote.price(), liveQuote.pctChange(), qt);
            liveBar = new GlobalBenchmarkKlineRules.LiveBarOverride(
                    liveQuote.openPrice(), liveQuote.highPrice(), liveQuote.lowPrice(), liveQuote.volume());
        }

        List<RelatedEtfLink> relatedLinks = buildRelatedLinks(instrument, displayName, meta.orElse(null));
        String dirNote = buildDirectionNote(instrument, liveQuote);
        PeValuationSummary peValuation = peValuationResolver == null
                ? null
                : peValuationResolver.resolveForInstrument(instrument, meta.orElse(null), liveQuote);

        GlobalBenchmarkKlineView view = GlobalBenchmarkKlineRules.buildInstrumentView(
                displaySymbol,
                displayName,
                regionTag,
                range,
                priceScale,
                bars,
                liveCard,
                liveBar,
                false,
                false,
                dirNote,
                relatedLinks,
                peValuation);
        return attachCapitalFlow(view, instrument);
    }

    /**
     * 按资产真实口径零外呼挂载 K 线副图资金流（ETF=官方净申赎 / 个股=主力资金净流 / 指数=两市融资净买）：
     * 严格按交易日精确对齐，无数据交易日留 null，绝不造假 0；缺失时后台温和异步补齐不阻塞看盘。
     */
    private GlobalBenchmarkKlineView attachCapitalFlow(GlobalBenchmarkKlineView view, InstrumentCode instrument) {
        if (view == null || instrument == null || view.bars() == null || view.bars().isEmpty()) {
            return view;
        }
        LocalDate firstDate = LocalDate.parse(view.bars().get(0).tradeDate());
        LocalDate lastDate = LocalDate.parse(view.bars().get(view.bars().size() - 1).tradeDate());
        LocalDate today = LocalDate.now(SHANGHAI);

        record FlowVal(BigDecimal netYuan, BigDecimal aux) {}
        Map<String, FlowVal> flowByDate = new LinkedHashMap<>();

        String kind;
        String label;
        String sourceLabel;
        String note;

        if (instrument.isEtf()) {
            String code = instrument.rawCode();
            boolean isSse = code.startsWith("5");
            kind = "ETF_SHARE_FLOW";
            label = "ETF官方净申赎";
            sourceLabel = (isSse ? "上交所" : "深交所") + "官方份额 · T+1早间终值";
            note = "红柱=净申购资金流入，绿柱=净赎回资金流出（按份额日变动×收盘价估算）；交易所份额为 T+1 早间终值，系统每晚自动温和补齐近 2 年历史。";

            if (marketFlowRepository != null) {
                try {
                    List<MarketFlowDTO.EtfShareFlowRow> rows =
                            marketFlowRepository.findEtfShareFlowHistoryBetween(code, firstDate, lastDate);
                    for (MarketFlowDTO.EtfShareFlowRow r : rows) {
                        if (r != null && r.tradeDate() != null && r.estNetFlow() != null) {
                            flowByDate.put(r.tradeDate().toString(), new FlowVal(r.estNetFlow(), r.unitsDelta()));
                        }
                    }
                } catch (Exception e) {
                    log.debug("读取 ETF {} 资金流历史跳过: {}", code, e.getMessage());
                }
            }
            // 沪深 ETF 本地历史偏薄（<60 日）或最近交易日存在断档（如缺 12 月）时，后台非阻塞补齐，绝不阻塞 K 线首屏
            if (marketFlowService != null) {
                LocalDate expectedEtfLatest = ChinaTradingCalendar.previousTradingDay(today);
                String latestStored = flowByDate.isEmpty() ? null
                        : flowByDate.keySet().stream().max(String::compareTo).orElse(null);
                boolean stale = latestStored == null || LocalDate.parse(latestStored).isBefore(expectedEtfLatest);
                if (flowByDate.size() < 60 || stale) {
                    marketFlowService.ensureSymbolFlowAsync("ETF", code);
                }
            }
        } else if (instrument.isStock()) {
            String code = instrument.rawCode();
            kind = "STOCK_MAIN_FLOW";
            label = "主力资金净流";
            sourceLabel = "东财主力资金 · 收盘自动更新";
            note = "红柱=主力净流入，绿柱=主力净流出（超大单+大单口径）；建议结合 5 日累计折线观察连续性，每交易日收盘后自动追加留存。";

            try {
                List<WarehouseRows.MoneyFlow> rows = warehouseRepository.moneyflowBetween(code, firstDate, lastDate);
                for (WarehouseRows.MoneyFlow r : rows) {
                    if (r != null && r.tradeDate() != null && r.mainNet() != null) {
                        flowByDate.put(r.tradeDate().toString(), new FlowVal(r.mainNet(), r.superNet()));
                    }
                }
            } catch (Exception e) {
                log.debug("读取个股 {} 主力资金流跳过: {}", code, e.getMessage());
            }
            if (marketFlowService != null) {
                LocalDate expected = ChinaTradingCalendar.isTradingDay(today)
                        && LocalDateTime.now(SHANGHAI).toLocalTime().isAfter(LocalTime.of(15, 25))
                        ? today : ChinaTradingCalendar.previousTradingDay(today);
                String latestStored = flowByDate.isEmpty() ? null
                        : flowByDate.keySet().stream().max(String::compareTo).orElse(null);
                if (latestStored == null || LocalDate.parse(latestStored).isBefore(expected)) {
                    marketFlowService.ensureSymbolFlowAsync("STOCK", code);
                }
            }
        } else if (instrument.isIndex()) {
            kind = "INDEX_MARGIN_FLOW";
            label = "两市融资净买";
            sourceLabel = "沪深两融官方 · T+1早间终值";
            note = "反映杠杆资金净买入（融资买入-融资偿还，T+1 早间披露终值），辅助判断大盘风险偏好变化。";

            if (marketFlowRepository != null) {
                try {
                    for (MarketFlowDTO.MarketFlowRow r : marketFlowRepository.findRecentMarketDays(600)) {
                        if (r != null && r.tradeDate() != null && r.marginNetBuy() != null) {
                            flowByDate.put(r.tradeDate().toString(), new FlowVal(r.marginNetBuy(), null));
                        }
                    }
                } catch (Exception e) {
                    log.debug("读取指数两融资金流跳过: {}", e.getMessage());
                }
            }
        } else {
            return view;
        }

        List<DailyBarView> enriched = new ArrayList<>(view.bars().size());
        int validBars = 0;
        String earliest = null;
        String latest = null;
        for (DailyBarView b : view.bars()) {
            FlowVal fv = flowByDate.get(b.tradeDate());
            if (fv != null && fv.netYuan() != null) {
                enriched.add(b.withFlow(fv.netYuan(), fv.aux()));
                validBars++;
                if (earliest == null) earliest = b.tradeDate();
                latest = b.tradeDate();
            } else {
                enriched.add(b);
            }
        }

        CapitalFlowMeta meta = new CapitalFlowMeta(
                true,
                validBars > 0,
                kind,
                label,
                sourceLabel,
                "元",
                validBars,
                earliest,
                latest,
                note);
        return view.withCapitalFlow(meta, enriched);
    }

    // ==================================================================
    // 4. 全历史前复权日 K 持久化同步与交易日收盘自动落库（ADR-041）
    // ==================================================================

    /** 启动后异步温和检查核心标的：凡尚未落库的全历史日 K 自动后台补齐（不阻塞主线程）。 */
    @EventListener(ApplicationReadyEvent.class)
    public void warmUpPersistedKlinesOnStartup() {
        if (!klineAutoSyncEnabled || klineRepository == null) return;
        CompletableFuture.runAsync(() -> {
            try {
                Thread.sleep(10_000L);
                syncPersistedKlines(false, "启动自动回补");
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                log.debug("启动自动回补市场行情日 K 跳过: {}", e.getMessage());
            }
        });
    }

    /** 每个 A 股交易日收盘后 15:15 自动把当天收盘日 K 增量持久化进 MySQL（节假日自动跳过）。 */
    @Scheduled(cron = "${market-quotes.kline-close-sync-cron:0 15 15 * * MON-FRI}", zone = "Asia/Shanghai")
    public void scheduledPostCloseKlineSync() {
        if (!klineAutoSyncEnabled || klineRepository == null) return;
        LocalDate today = LocalDate.now(SHANGHAI);
        if (!ChinaTradingCalendar.isTradingDay(today)) {
            log.debug("今日 {} 非 A 股交易日，跳过 15:15 市场行情日 K 收盘落库", today);
            return;
        }
        log.info("触发交易日盘后（15:15）市场行情日 K 自动收盘落库...");
        syncPersistedKlines(false, "15:15 收盘自动落库");
    }

    /** 交易日 15:45 二次补漏：已落库至今日的标的 0ms 跳过，只补 15:15 未完成或临时抖动的标的。 */
    @Scheduled(cron = "${market-quotes.kline-close-retry-cron:0 45 15 * * MON-FRI}", zone = "Asia/Shanghai")
    public void scheduledPostCloseKlineRetry() {
        if (!klineAutoSyncEnabled || klineRepository == null) return;
        LocalDate today = LocalDate.now(SHANGHAI);
        if (!ChinaTradingCalendar.isTradingDay(today)) return;
        log.info("触发交易日盘后（15:45）市场行情日 K 补漏检查...");
        syncPersistedKlines(false, "15:45 收盘补漏落库");
    }

    /** 管理员手工触发后台同步（立即可返回当前状态，避免 HTTP 超时）。 */
    public KlinePersistStatus triggerAsyncKlineSync(boolean forceFull) {
        if (klineRepository == null) {
            return new KlinePersistStatus(false, 0, 0, 0, 0L,
                    expectedPersistedDate(LocalDateTime.now(SHANGHAI)).toString(), null, "持久化仓库未启用");
        }
        if (!batchSyncRunning.get()) {
            CompletableFuture.runAsync(() ->
                    syncPersistedKlines(forceFull, forceFull ? "手动全量重刷" : "手动增量补齐"));
        }
        return getKlinePersistStatus();
    }

    public KlinePersistStatus getKlinePersistStatus() {
        LocalDate expected = expectedPersistedDate(LocalDateTime.now(SHANGHAI));
        Set<String> core = collectCoreTencentSymbols();
        if (klineRepository == null) {
            return new KlinePersistStatus(false, core.size(), 0, 0, 0L, expected.toString(), null, "持久化仓库未启用");
        }
        try {
            Map<String, MarketQuotesKlineRepository.SymbolStats> stats = klineRepository.loadAllSymbolStats();
            long totalBars = 0L;
            int upToDate = 0;
            for (MarketQuotesKlineRepository.SymbolStats s : stats.values()) {
                totalBars += s.barCount();
                if (s.latestDate() != null && !s.latestDate().isBefore(expected)) {
                    upToDate++;
                }
            }
            return new KlinePersistStatus(
                    batchSyncRunning.get(),
                    core.size(),
                    stats.size(),
                    upToDate,
                    totalBars,
                    expected.toString(),
                    lastBatchSyncAt == null ? null : lastBatchSyncAt.format(DT_FMT),
                    lastBatchSyncSummary);
        } catch (Exception e) {
            return new KlinePersistStatus(batchSyncRunning.get(), core.size(), 0, 0, 0L,
                    expected.toString(), null, "读取持久化状态失败：" + e.getMessage());
        }
    }

    /**
     * 批量持久化核心标的 + 用户持仓 + 历史查过标的的前复权日 K：
     * 已落库且覆盖到最新已收盘交易日的标的 0ms 跳过；落后则增量拉 1 页（检测除权漂移自动全量修正）；首次入库则拉满全历史。
     */
    public String syncPersistedKlines(boolean forceFull, String triggerLabel) {
        if (klineRepository == null) return "未启用持久化仓库";
        if (!batchSyncRunning.compareAndSet(false, true)) {
            return "已有市场行情日 K 同步任务在后台运行中";
        }
        try {
            LocalDateTime now = LocalDateTime.now(SHANGHAI);
            LocalDate expectedClosed = expectedPersistedDate(now);
            Map<String, MarketQuotesKlineRepository.SymbolStats> existingStats = klineRepository.loadAllSymbolStats();

            LinkedHashSet<String> targets = new LinkedHashSet<>(collectCoreTencentSymbols());
            targets.addAll(klineRepository.findPortfolioTencentSymbols());
            targets.addAll(klineRepository.findWatchlistTencentSymbols());
            targets.addAll(existingStats.keySet());

            int skipped = 0;
            int fullSynced = 0;
            int incSynced = 0;
            int failed = 0;
            long writtenBars = 0L;

            for (String sym : targets) {
                if (screenerCache.inCooldown(AltQuoteSource.PROVIDER_TENCENT)) {
                    log.warn("腾讯日线处于限流冷却中，本轮 {} 提前暂停（已写入 {} 根）", triggerLabel, writtenBars);
                    break;
                }
                MarketQuotesKlineRepository.SymbolStats st = existingStats.get(sym);
                boolean hasEnoughHistory = st != null && st.barCount() >= 60;
                boolean alreadyUpToDate = !forceFull && st != null && st.barCount() > 0
                        && st.latestDate() != null && !st.latestDate().isBefore(expectedClosed);
                if (alreadyUpToDate) {
                    skipped++;
                    continue;
                }

                try {
                    Thread.sleep(160L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }

                try {
                    String bare = sym.length() > 2 ? sym.substring(2) : sym;
                    if (forceFull || !hasEnoughHistory) {
                        List<DailyBarRow> full = closedBarsOnly(fetchTencentFullHistory(sym, bare, now), now);
                        if (!full.isEmpty()) {
                            int n = forceFull
                                    ? klineRepository.replaceSymbolBars(sym, full)
                                    : klineRepository.batchUpsert(sym, full);
                            writtenBars += n;
                            fullSynced++;
                            barsCache.remove(sym);
                        } else {
                            failed++;
                        }
                    } else {
                        List<DailyBarRow> recent = closedBarsOnly(
                                fetchTencentRecentBars(sym, bare, TENCENT_INCREMENTAL_ROWS, now), now);
                        if (!recent.isEmpty()) {
                            List<DailyBarRow> storedDesc = klineRepository.findRecentDesc(sym, TENCENT_INCREMENTAL_ROWS);
                            if (hasQfqDrift(storedDesc, recent)) {
                                log.info("检测到 {} 发生除权除息前复权漂移，自动升级全量重写", sym);
                                List<DailyBarRow> full = closedBarsOnly(fetchTencentFullHistory(sym, bare, now), now);
                                if (!full.isEmpty()) {
                                    writtenBars += klineRepository.replaceSymbolBars(sym, full);
                                    fullSynced++;
                                    barsCache.remove(sym);
                                } else {
                                    failed++;
                                }
                            } else {
                                writtenBars += klineRepository.batchUpsert(sym, recent);
                                incSynced++;
                                barsCache.remove(sym);
                            }
                        } else {
                            failed++;
                        }
                    }
                } catch (Exception e) {
                    failed++;
                    log.debug("同步持久化日 K 失败 sym={}: {}", sym, e.getMessage());
                }
            }

            // 顺手预热用户云端持仓里池外中证/蛋卷 ETF 的 PE 历史缓存，让持仓页打开即见 PE 分位
            if (peValuationResolver != null) {
                try {
                    List<String> pfSymbols = klineRepository.findPortfolioTencentSymbols();
                    int peWarmed = 0;
                    for (String ps : pfSymbols) {
                        if (ps == null || ps.length() < 8) continue;
                        String bareCode = ps.substring(2);
                        MarketQuotesEtfCatalog.Entry cat = MarketQuotesEtfCatalog.byCode(bareCode);
                        if (cat != null && (MarketQuotesEtfCatalog.PE_CSINDEX.equals(cat.peSource())
                                || MarketQuotesEtfCatalog.PE_DANJUAN.equals(cat.peSource())
                                || MarketQuotesEtfCatalog.PE_CNINDEX.equals(cat.peSource())
                                || MarketQuotesEtfCatalog.PE_NIKKEI.equals(cat.peSource()))) {
                            if (peValuationResolver.resolveEtfFastLocal(bareCode, expectedClosed).isEmpty()
                                    && peValuationResolver.warmUpEtfPe(bareCode)) {
                                peWarmed++;
                                Thread.sleep(120L);
                            }
                        }
                    }
                    if (peWarmed > 0) {
                        log.info("同步任务顺带预热持仓 ETF PE 估值缓存 {} 只", peWarmed);
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                } catch (Exception ignored) {
                    // non-blocking PE warmup
                }
            }

            if (writtenBars > 0) {
                availableDatesCache = null;
            }
            lastBatchSyncAt = LocalDateTime.now(SHANGHAI);
            lastBatchSyncSummary = String.format(
                    "%s完成（目标 %d 只）：已是最新跳过 %d / 增量补齐 %d / 全量落库 %d / 失败 %d，共写入 %d 根日K",
                    triggerLabel, targets.size(), skipped, incSynced, fullSynced, failed, writtenBars);
            log.info("市场行情日 K {}", lastBatchSyncSummary);
            return lastBatchSyncSummary;
        } finally {
            batchSyncRunning.set(false);
        }
    }

    private Set<String> collectCoreTencentSymbols() {
        LinkedHashSet<String> syms = new LinkedHashSet<>();
        for (StaticSpec idx : CORE_INDICES) syms.add(idx.tencentSymbol().toLowerCase(Locale.ROOT));
        for (MarketQuotesEtfCatalog.Entry e : MarketQuotesEtfCatalog.ALL) syms.add(e.tencentSymbol().toLowerCase(Locale.ROOT));
        for (StaticSpec st : BELLWETHER_STOCKS) syms.add(st.tencentSymbol().toLowerCase(Locale.ROOT));
        for (IndexFundPool.Fund f : indexFundPool.withEtf()) {
            if (f.etfCode() != null && f.etfCode().matches("\\d{6}")) {
                String mkt = f.etfCode().startsWith("5") ? "sh" : "sz";
                syms.add(mkt + f.etfCode());
            }
        }
        return syms;
    }

    // ------------------------------------------------------------------
    // 内部取数与拼装工具
    // ------------------------------------------------------------------

    /** 当前时刻是否处于 A 股交易日开盘/盘中活跃时段（09:15–15:05）。 */
    static boolean isIntradaySession(LocalDateTime now) {
        if (now == null || !ChinaTradingCalendar.isTradingDay(now.toLocalDate())) return false;
        LocalTime t = now.toLocalTime();
        return !t.isBefore(INTRADAY_START) && t.isBefore(MARKET_CLOSE_SETTLED);
    }

    /**
     * 截至当前时刻，持久化表应当覆盖到的最新“已收盘交易日”：
     * <ul>
     *   <li>交易日 15:05 之后 → 应包含今日收盘日 K；</li>
     *   <li>交易日 15:05 之前（含开盘/盘中）或休市日 → 应覆盖至上一个已收盘交易日（今日盘中由实时报价动态叠加）。</li>
     * </ul>
     */
    static LocalDate expectedPersistedDate(LocalDateTime now) {
        LocalDate today = now.toLocalDate();
        if (ChinaTradingCalendar.isTradingDay(today) && !now.toLocalTime().isBefore(MARKET_CLOSE_SETTLED)) {
            return today;
        }
        return ChinaTradingCalendar.previousTradingDay(today);
    }

    /** 过滤出已收盘的日 K：盘中（交易日 15:05 前）绝不把尚未收盘的今日半成品写入持久化收盘账本。 */
    static List<DailyBarRow> closedBarsOnly(List<DailyBarRow> bars, LocalDateTime now) {
        if (bars == null || bars.isEmpty()) return List.of();
        LocalDate cutoff = expectedPersistedDate(now);
        List<DailyBarRow> out = new ArrayList<>(bars.size());
        for (DailyBarRow r : bars) {
            if (r != null && r.tradeDate() != null && !r.tradeDate().isAfter(cutoff)) {
                out.add(r);
            }
        }
        return out;
    }

    /** 比对新拉取的前复权近月日 K 与库内重叠交易日收盘价，偏差 >= 0.1% 即判定发生了分红/拆分除权漂移。 */
    static boolean hasQfqDrift(List<DailyBarRow> storedDesc, List<DailyBarRow> incomingAsc) {
        if (storedDesc == null || storedDesc.isEmpty() || incomingAsc == null || incomingAsc.isEmpty()) {
            return false;
        }
        Map<LocalDate, BigDecimal> incomingClose = new LinkedHashMap<>();
        for (DailyBarRow r : incomingAsc) {
            if (r != null && r.tradeDate() != null && r.closePrice() != null && r.closePrice().signum() > 0) {
                incomingClose.put(r.tradeDate(), r.closePrice());
            }
        }
        for (DailyBarRow old : storedDesc) {
            if (old == null || old.tradeDate() == null || old.closePrice() == null || old.closePrice().signum() <= 0) {
                continue;
            }
            BigDecimal fresh = incomingClose.get(old.tradeDate());
            if (fresh == null) continue;
            double relDiff = Math.abs(fresh.doubleValue() - old.closePrice().doubleValue())
                    / old.closePrice().doubleValue();
            if (relDiff >= QFQ_DRIFT_TOLERANCE) {
                return true;
            }
        }
        return false;
    }

    private List<DailyBarRow> loadFullHistoryBars(
            InstrumentCode instrument, String tencentSym, String displaySymbol,
            @Nullable WarehouseRows.Instrument meta) {
        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        LocalDate today = now.toLocalDate();
        LocalDate expectedClosed = expectedPersistedDate(now);
        boolean checkGap = !instrument.isStock();

        // 1) 热内存缓存：只要缓存的已收盘日 K 已覆盖到 expectedClosed，盘中/休市直接零 I/O 返回（当日盘中柱由上层实时报价动态叠加）
        CachedBars memHit = barsCache.get(tencentSym);
        if (memHit != null && memHit.closedAsOf() != null && !memHit.closedAsOf().isBefore(expectedClosed)) {
            return memHit.bars();
        }

        // 2) 优先读本地持久化表 market_quotes_kline_daily（单主键范围扫描 ~10ms 秒出，重启服务器照样秒开）
        List<DailyBarRow> persisted = loadPersistedBarsSafe(tencentSym, displaySymbol);
        boolean persistedHasGap = checkGap && hasRecentDateGap(persisted, 15, 250);
        if (!persisted.isEmpty() && !persistedHasGap) {
            LocalDate lastStored = persisted.get(persisted.size() - 1).tradeDate();
            if (!lastStored.isBefore(expectedClosed)) {
                cacheBars(tencentSym, persisted, persisted.get(persisted.size() - 1).source(), lastStored, now);
                return persisted;
            }
            // 已有完整历史，仅落后若干交易日：只增量拉 1 页（60 根）追平落库（带除权漂移自动全量修复）
            if (persisted.size() >= 60) {
                if (canAttemptIncremental(tencentSym, now)) {
                    if (incrementalAttemptAt.size() >= 400) {
                        LocalDateTime cutoff = now.minusMinutes(INCREMENTAL_ATTEMPT_COOLDOWN_MINUTES);
                        incrementalAttemptAt.entrySet().removeIf(e -> e.getValue().isBefore(cutoff));
                        if (incrementalAttemptAt.size() >= 400) incrementalAttemptAt.clear();
                    }
                    incrementalAttemptAt.put(tencentSym, now);
                    List<DailyBarRow> recent = closedBarsOnly(
                            fetchTencentRecentBars(tencentSym, displaySymbol, TENCENT_INCREMENTAL_ROWS, now), now);
                    if (!recent.isEmpty()) {
                        List<DailyBarRow> tailDesc = tailReversed(persisted, TENCENT_INCREMENTAL_ROWS);
                        if (hasQfqDrift(tailDesc, recent)) {
                            List<DailyBarRow> full = closedBarsOnly(fetchTencentFullHistory(tencentSym, displaySymbol, now), now);
                            if (!full.isEmpty()) {
                                replacePersistedSafe(tencentSym, full);
                                LocalDate lastFull = full.get(full.size() - 1).tradeDate();
                                if (!lastFull.isBefore(expectedClosed.minusDays(7))) {
                                    cacheBars(tencentSym, full, "tencent-qfq-kline", lastFull, now);
                                }
                                return full;
                            }
                        } else {
                            upsertPersistedSafe(tencentSym, recent);
                            List<DailyBarRow> merged = mergeBarsByDate(persisted, recent);
                            LocalDate lastMerged = merged.get(merged.size() - 1).tradeDate();
                            if (!lastMerged.isBefore(expectedClosed.minusDays(7))) {
                                cacheBars(tencentSym, merged, "tencent-qfq-kline", lastMerged, now);
                            }
                            return merged;
                        }
                    }
                }
                // 处于增量冷却期或盘后腾讯尚未结算最新交易日：直接返回已持久化历史，绝不穿透触发 8 页全量雪崩外呼
                return persisted;
            }
        }

        // 3) 首次访问（表内尚无该标的或存在断档）：拉一次腾讯全历史并立即持久化落库，此后永远秒开
        List<DailyBarRow> tencentRaw = fetchTencentFullHistory(tencentSym, displaySymbol, now);
        List<DailyBarRow> tencentClosed = closedBarsOnly(tencentRaw, now);
        if (!tencentClosed.isEmpty()) {
            if (persistedHasGap) {
                replacePersistedSafe(tencentSym, tencentClosed);
            } else {
                upsertPersistedSafe(tencentSym, tencentClosed);
            }
            LocalDate lastTx = tencentClosed.get(tencentClosed.size() - 1).tradeDate();
            if (!lastTx.isBefore(expectedClosed.minusDays(7))) {
                cacheBars(tencentSym, tencentClosed, "tencent-qfq-kline", lastTx, now);
            }
            return tencentClosed;
        }
        if (!tencentRaw.isEmpty()) {
            // 新上市首日等仅有今日盘中数据的极少数标的
            return tencentRaw;
        }

        // 4) 极端降级兜底（腾讯限流/断网时）：优先用已持久化的历史，其次在本地数仓与 ETF 预取表之间按新鲜度择优
        if (!persisted.isEmpty()) {
            return persisted;
        }

        List<DailyBarRow> localBars = loadLocalWarehouseBars(instrument, displaySymbol, today);
        List<DailyBarRow> etfHist = instrument.isEtf()
                ? loadPrefetchedEtfBars(instrument.rawCode(), displaySymbol)
                : List.of();
        List<DailyBarRow> chosen = selectBestSeries(localBars, List.of(), etfHist, checkGap);
        if (chosen.isEmpty()) {
            return List.of();
        }
        LocalDate chosenLast = chosen.get(chosen.size() - 1).tradeDate();
        if (chosenLast != null && !chosenLast.isBefore(today.minusDays(7))) {
            cacheBars(tencentSym, chosen, chosen.get(chosen.size() - 1).source(), chosenLast, now);
        }
        return chosen;
    }

    private boolean canAttemptIncremental(String sym, LocalDateTime now) {
        LocalDateTime last = incrementalAttemptAt.get(sym);
        return last == null || Duration.between(last, now).toMinutes() >= INCREMENTAL_ATTEMPT_COOLDOWN_MINUTES;
    }

    private List<DailyBarRow> loadPersistedBarsSafe(String tencentSym, String displaySymbol) {
        if (klineRepository == null) return List.of();
        try {
            return klineRepository.findAllAsc(tencentSym, displaySymbol);
        } catch (Exception e) {
            log.debug("读取 market_quotes_kline_daily 失败 sym={}: {}", tencentSym, e.getMessage());
            return List.of();
        }
    }

    private void upsertPersistedSafe(String tencentSym, List<DailyBarRow> rows) {
        if (klineRepository == null || rows == null || rows.isEmpty()) return;
        try {
            klineRepository.batchUpsert(tencentSym, rows);
        } catch (Exception e) {
            log.warn("持久化市场行情日 K 失败 sym={}: {}", tencentSym, e.getMessage());
        }
    }

    private void replacePersistedSafe(String tencentSym, List<DailyBarRow> rows) {
        if (klineRepository == null || rows == null || rows.isEmpty()) return;
        try {
            klineRepository.replaceSymbolBars(tencentSym, rows);
        } catch (Exception e) {
            log.warn("重写市场行情日 K 失败 sym={}: {}", tencentSym, e.getMessage());
        }
    }

    private static List<DailyBarRow> tailReversed(List<DailyBarRow> asc, int limit) {
        int start = Math.max(0, asc.size() - limit);
        List<DailyBarRow> out = new ArrayList<>(asc.size() - start);
        for (int i = asc.size() - 1; i >= start; i--) {
            out.add(asc.get(i));
        }
        return out;
    }

    private static List<DailyBarRow> mergeBarsByDate(List<DailyBarRow> baseAsc, List<DailyBarRow> patchAsc) {
        TreeMap<LocalDate, DailyBarRow> byDate = new TreeMap<>();
        for (DailyBarRow r : baseAsc) {
            if (r != null && r.tradeDate() != null) byDate.put(r.tradeDate(), r);
        }
        for (DailyBarRow r : patchAsc) {
            if (r != null && r.tradeDate() != null) byDate.put(r.tradeDate(), r);
        }
        return new ArrayList<>(byDate.values());
    }

    /**
     * 在多路同源历史日 K（本地数仓 / 腾讯现取 / ETF 预取库）之间按「新鲜度优先 + 连续性校验 + 根数/成交量择优」选出最佳序列。
     */
    static List<DailyBarRow> selectBestSeries(
            List<DailyBarRow> localBars,
            List<DailyBarRow> tencentBars,
            List<DailyBarRow> etfHist,
            boolean checkRecentGap) {
        List<DailyBarRow> best = List.of();
        List<List<DailyBarRow>> candidates = List.of(
                localBars == null ? List.of() : localBars,
                tencentBars == null ? List.of() : tencentBars,
                etfHist == null ? List.of() : etfHist);
        for (List<DailyBarRow> candidate : candidates) {
            if (candidate.isEmpty()) continue;
            if (best.isEmpty() || shouldPreferSeries(candidate, best, checkRecentGap)) {
                best = candidate;
            }
        }
        return best;
    }

    static boolean shouldPreferSeries(
            List<DailyBarRow> candidate, List<DailyBarRow> current, boolean checkRecentGap) {
        if (candidate == null || candidate.isEmpty()) return false;
        if (current == null || current.isEmpty()) return true;

        LocalDate candLast = candidate.get(candidate.size() - 1).tradeDate();
        LocalDate currLast = current.get(current.size() - 1).tradeDate();

        if (checkRecentGap) {
            boolean candGap = hasRecentDateGap(candidate, 15, 250);
            boolean currGap = hasRecentDateGap(current, 15, 250);
            if (currGap && !candGap && !candLast.isBefore(currLast.minusDays(7))) {
                return true;
            }
            if (candGap && !currGap && !currLast.isBefore(candLast.minusDays(7))) {
                return false;
            }
        }

        if (EtfPriceSeriesSelector.preferCandidate(candLast, candidate.size(), currLast, current.size())) {
            return true;
        }
        if (candLast.equals(currLast)
                && !hasUsableVolume(current)
                && hasUsableVolume(candidate)
                && candidate.size() >= Math.min(current.size(), 600)) {
            return true;
        }
        return false;
    }

    /** 检查升序日 K 最近 lookback 根内是否存在超过 maxGapDays 个自然日的异常断档（如数周/数月缺更）。 */
    static boolean hasRecentDateGap(List<DailyBarRow> asc, int maxGapDays, int lookback) {
        if (asc == null || asc.size() < 2) return false;
        int start = Math.max(1, asc.size() - Math.max(2, lookback));
        for (int i = start; i < asc.size(); i++) {
            LocalDate prev = asc.get(i - 1).tradeDate();
            LocalDate curr = asc.get(i).tradeDate();
            if (prev != null && curr != null && ChronoUnit.DAYS.between(prev, curr) > maxGapDays) {
                return true;
            }
        }
        return false;
    }

    private List<DailyBarRow> loadLocalWarehouseBars(
            InstrumentCode instrument, String displaySymbol, LocalDate today) {
        try {
            List<WarehouseRows.PriceBar> rows = warehouseRepository.pricesBetween(
                    instrument.key(), "QFQ", LocalDate.of(1990, 1, 1), today);
            if (rows == null || rows.isEmpty()) return List.of();
            List<DailyBarRow> out = new ArrayList<>(rows.size());
            BigDecimal prevClose = null;
            for (WarehouseRows.PriceBar r : rows) {
                if (r.openPrice() == null || r.highPrice() == null || r.lowPrice() == null || r.closePrice() == null) {
                    continue;
                }
                if (r.closePrice().signum() <= 0) continue;
                BigDecimal hi = r.highPrice().max(r.openPrice()).max(r.closePrice()).max(r.lowPrice());
                BigDecimal lo = r.lowPrice().min(r.openPrice()).min(r.closePrice()).min(r.highPrice());
                BigDecimal pct = r.pctChange();
                if (pct == null && prevClose != null && prevClose.signum() > 0) {
                    pct = r.closePrice().subtract(prevClose)
                            .multiply(BigDecimal.valueOf(100))
                            .divide(prevClose, 4, RoundingMode.HALF_UP);
                }
                out.add(new DailyBarRow(
                        displaySymbol, r.tradeDate(), r.openPrice(), hi, lo, r.closePrice(),
                        r.volume() != null && r.volume().signum() > 0 ? r.volume() : null,
                        pct, r.source() == null ? "warehouse-qfq" : r.source(), r.fetchedAt()));
                prevClose = r.closePrice();
            }
            return out;
        } catch (Exception e) {
            log.debug("读取本地 md_price_daily 失败 key={}: {}", instrument.key(), e.getMessage());
            return List.of();
        }
    }

    private List<DailyBarRow> loadPrefetchedEtfBars(String rawCode, String displaySymbol) {
        try {
            List<EtfPriceHistory> rows = etfPriceHistoryService.latestBatch(
                    List.of(rawCode), LocalDate.of(2005, 1, 1), EtfPriceHistoryService.QFQ);
            if (rows == null || rows.isEmpty()) return List.of();
            List<EtfPriceSeriesSelector.Point> pts = rows.stream()
                    .map(r -> new EtfPriceSeriesSelector.Point(r.getTradeDate(), r.getClose(), r.getSource(), r.getAdjustmentType()))
                    .toList();
            List<EtfPriceSeriesSelector.Point> chosen = EtfPriceSeriesSelector.selectPoints(pts, 6000);
            if (chosen.isEmpty()) return List.of();
            String src = chosen.get(0).source();
            Map<LocalDate, EtfPriceHistory> byDate = new TreeMap<>();
            for (EtfPriceHistory r : rows) {
                if (r.getSource() != null && src.equals(r.getSource().trim())) {
                    byDate.put(r.getTradeDate(), r);
                }
            }
            List<DailyBarRow> out = new ArrayList<>(byDate.size());
            BigDecimal prevClose = null;
            for (EtfPriceHistory r : byDate.values()) {
                if (r.getOpen() == null || r.getHigh() == null || r.getLow() == null || r.getClose() == null) continue;
                BigDecimal pct = (prevClose != null && prevClose.signum() > 0)
                        ? r.getClose().subtract(prevClose).multiply(BigDecimal.valueOf(100))
                                .divide(prevClose, 4, RoundingMode.HALF_UP)
                        : null;
                out.add(new DailyBarRow(
                        displaySymbol, r.getTradeDate(), r.getOpen(), r.getHigh(), r.getLow(), r.getClose(),
                        null, pct, src, r.getFetchedAt()));
                prevClose = r.getClose();
            }
            return out;
        } catch (Exception e) {
            log.debug("读取本地 etf_price_history 失败 code={}: {}", rawCode, e.getMessage());
            return List.of();
        }
    }

    /** 轻量单页拉取最近 N 根腾讯前复权日 K（用于每日收盘增量追平与除权漂移核对）。 */
    private List<DailyBarRow> fetchTencentRecentBars(
            String tencentSym, String displaySymbol, int limit, LocalDateTime now) {
        if (screenerCache.inCooldown(AltQuoteSource.PROVIDER_TENCENT)) {
            return List.of();
        }
        int count = Math.max(5, Math.min(limit, AltQuoteSource.TENCENT_KLINE_MAX_ROWS));
        MarketDataClient.KlineRowsOutcome outcome =
                altQuoteSource.fetchTencentKlineRowsBySymbol(tencentSym, null, count);
        if (outcome == null || !outcome.ok()) {
            if (outcome != null && outcome.throttled()) {
                screenerCache.enterCooldown(AltQuoteSource.PROVIDER_TENCENT);
            }
            return List.of();
        }
        TreeMap<LocalDate, MarketDataClient.KlineRow> byDate = new TreeMap<>();
        for (MarketDataClient.KlineRow row : outcome.rows()) {
            if (row == null || row.tradeDate() == null || row.closePrice() == null || row.closePrice().signum() <= 0) {
                continue;
            }
            if (row.openPrice() == null || row.highPrice() == null || row.lowPrice() == null) continue;
            if (row.openPrice().signum() <= 0 || row.highPrice().signum() <= 0 || row.lowPrice().signum() <= 0) continue;
            byDate.put(row.tradeDate(), row);
        }
        return toTencentDailyRows(byDate, displaySymbol, now);
    }

    private List<DailyBarRow> fetchTencentFullHistory(
            String tencentSym, String displaySymbol, LocalDateTime now) {
        if (screenerCache.inCooldown(AltQuoteSource.PROVIDER_TENCENT)) {
            return List.of();
        }
        TreeMap<LocalDate, MarketDataClient.KlineRow> byDate = new TreeMap<>();
        LocalDate end = null;
        for (int page = 0; page < TENCENT_MAX_PAGES; page++) {
            if (screenerCache.inCooldown(AltQuoteSource.PROVIDER_TENCENT)) break;
            if (page > 0) {
                try {
                    Thread.sleep(100L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            MarketDataClient.KlineRowsOutcome outcome =
                    altQuoteSource.fetchTencentKlineRowsBySymbol(tencentSym, end, AltQuoteSource.TENCENT_KLINE_MAX_ROWS);
            if (outcome == null || !outcome.ok()) {
                if (outcome != null && outcome.throttled()) {
                    screenerCache.enterCooldown(AltQuoteSource.PROVIDER_TENCENT);
                }
                break;
            }
            int before = byDate.size();
            LocalDate earliest = null;
            for (MarketDataClient.KlineRow row : outcome.rows()) {
                if (row == null || row.tradeDate() == null || row.closePrice() == null || row.closePrice().signum() <= 0) {
                    continue;
                }
                if (row.openPrice() == null || row.highPrice() == null || row.lowPrice() == null) continue;
                if (row.openPrice().signum() <= 0 || row.highPrice().signum() <= 0 || row.lowPrice().signum() <= 0) continue;
                byDate.put(row.tradeDate(), row);
                if (earliest == null || row.tradeDate().isBefore(earliest)) {
                    earliest = row.tradeDate();
                }
            }
            if (earliest == null || byDate.size() == before || outcome.rows().size() < 200) {
                break;
            }
            end = earliest.minusDays(1);
        }
        return toTencentDailyRows(byDate, displaySymbol, now);
    }

    private static List<DailyBarRow> toTencentDailyRows(
            TreeMap<LocalDate, MarketDataClient.KlineRow> byDate,
            String displaySymbol,
            LocalDateTime now) {
        if (byDate.isEmpty()) return List.of();
        List<DailyBarRow> out = new ArrayList<>(byDate.size());
        BigDecimal prevClose = null;
        for (MarketDataClient.KlineRow r : byDate.values()) {
            BigDecimal hi = r.highPrice().max(r.openPrice()).max(r.closePrice()).max(r.lowPrice());
            BigDecimal lo = r.lowPrice().min(r.openPrice()).min(r.closePrice()).min(r.highPrice());
            BigDecimal pct = r.pctChange();
            if (pct == null && prevClose != null && prevClose.signum() > 0) {
                pct = r.closePrice().subtract(prevClose)
                        .multiply(BigDecimal.valueOf(100))
                        .divide(prevClose, 4, RoundingMode.HALF_UP);
            }
            out.add(new DailyBarRow(
                    displaySymbol, r.tradeDate(), r.openPrice(), hi, lo, r.closePrice(),
                    r.volume() != null && r.volume().signum() > 0 ? r.volume() : null,
                    pct, "tencent-qfq-kline", now));
            prevClose = r.closePrice();
        }
        return out;
    }

    private void cacheBars(String key, List<DailyBarRow> bars, String source, LocalDate closedAsOf, LocalDateTime now) {
        if (barsCache.size() >= KLINE_CACHE_MAX) {
            barsCache.clear();
        }
        barsCache.put(key, new CachedBars(List.copyOf(bars), source, closedAsOf, now));
    }

    private static boolean hasUsableVolume(List<DailyBarRow> bars) {
        int recent = Math.min(bars.size(), 30);
        int withVol = 0;
        for (int i = bars.size() - recent; i < bars.size(); i++) {
            if (bars.get(i).volume() != null && bars.get(i).volume().signum() > 0) withVol++;
        }
        return withVol >= Math.max(3, recent / 3);
    }

    private MarketDataClient.EtfQuote fetchSingleQuoteCached(String tencentSym) {
        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        long ttlSeconds = isIntradaySession(now) ? QUOTE_INTRADAY_CACHE_SECONDS : QUOTE_OFFHOURS_CACHE_SECONDS;
        CachedQuote hit = quoteCache.get(tencentSym);
        if (hit != null && Duration.between(hit.at(), now).getSeconds() < ttlSeconds) {
            return hit.quote();
        }
        if (screenerCache.inCooldown(AltQuoteSource.PROVIDER_TENCENT)) {
            return hit == null ? null : hit.quote();
        }
        try {
            Map<String, MarketDataClient.EtfQuote> map = altQuoteSource.fetchTencentQuotesBySymbols(List.of(tencentSym));
            String bare = tencentSym.substring(2);
            MarketDataClient.EtfQuote q = map.get(bare);
            if (q != null) {
                if (quoteCache.size() > 512) quoteCache.clear();
                quoteCache.put(tencentSym, new CachedQuote(q, now));
            }
            return q;
        } catch (MarketDataException.MarketDataRateLimitedException e) {
            screenerCache.enterCooldown(AltQuoteSource.PROVIDER_TENCENT);
            return hit == null ? null : hit.quote();
        } catch (Exception e) {
            log.debug("拉取单标的实时报价失败 sym={}: {}", tencentSym, e.getMessage());
            return hit == null ? null : hit.quote();
        }
    }

    private Map<String, MarketDataClient.EtfQuote> fetchQuotesSafe(List<String> symbols) {
        if (symbols.isEmpty() || screenerCache.inCooldown(AltQuoteSource.PROVIDER_TENCENT)) {
            return Map.of();
        }
        try {
            return altQuoteSource.fetchTencentQuotesBySymbols(symbols);
        } catch (MarketDataException.MarketDataRateLimitedException e) {
            screenerCache.enterCooldown(AltQuoteSource.PROVIDER_TENCENT);
            return Map.of();
        } catch (Exception e) {
            log.warn("批量拉取行情板报价失败: {}", e.getMessage());
            return Map.of();
        }
    }

    private List<StaticSpec> curatedEtfSpecs() {
        List<StaticSpec> list = new ArrayList<>(MarketQuotesEtfCatalog.ALL.size());
        for (MarketQuotesEtfCatalog.Entry e : MarketQuotesEtfCatalog.ALL) {
            list.add(new StaticSpec(e.code(), e.tencentSymbol(), e.name(), "ETF", e.sector(), e.market()));
        }
        return list;
    }

    private List<QuoteListItem> loadGlobalItems() {
        Map<String, GlobalBenchmarkCard> bySym = new LinkedHashMap<>();
        if (marketPulseService != null) {
            marketPulseService.peekCachedSnapshot()
                    .map(snap -> snap.overview() == null ? null : snap.overview().globalBenchmarks())
                    .ifPresent(list -> {
                        if (list != null) {
                            for (GlobalBenchmarkCard c : list) bySym.put(c.symbol(), c);
                        }
                    });
        }
        if (bySym.isEmpty()) {
            try {
                bySym.putAll(marketPulseClient.fetchGlobalBenchmarks());
            } catch (Exception e) {
                log.debug("拉取全球跨市场实时报价失败: {}", e.getMessage());
            }
        }
        List<QuoteListItem> out = new ArrayList<>(MarketPulseRuleEngine.GLOBAL_BENCHMARKS.size());
        for (GlobalSpec g : MarketPulseRuleEngine.GLOBAL_BENCHMARKS) {
            GlobalBenchmarkCard c = bySym.get(g.symbol());
            int scale = GlobalBenchmarkKlineRules.priceScaleOf(g.symbol());
            out.add(new QuoteListItem(
                    g.symbol(), g.name(), "GLOBAL", g.regionTag(), "GLOBAL",
                    c == null ? null : c.price(),
                    c == null ? null : c.pctChange(),
                    null, null, null,
                    c == null ? "" : (c.quoteTimeBeijing() != null ? c.quoteTimeBeijing() : (c.quoteTime() == null ? "" : c.quoteTime())),
                    scale));
        }
        return out;
    }

    private QuoteListItem toListItem(StaticSpec s, MarketDataClient.EtfQuote q, int scale) {
        BigDecimal amtYi = (q != null && q.amount() != null && q.amount().signum() > 0)
                ? q.amount().divide(YI, 2, RoundingMode.HALF_UP)
                : null;
        BigDecimal capYi = (q != null && q.marketCap() != null && q.marketCap().signum() > 0)
                ? q.marketCap().divide(YI, 1, RoundingMode.HALF_UP)
                : null;
        String qt = (q != null && q.quoteTime() != null) ? q.quoteTime().format(DT_FMT) : "";
        String name = (q != null && q.name() != null && !q.name().isBlank()) ? q.name() : s.name();
        return new QuoteListItem(
                s.code(), name, s.assetType(), s.tag(), s.market(),
                q == null ? null : q.price(),
                q == null ? null : q.pctChange(),
                amtYi,
                capYi,
                q == null ? null : q.premiumRatePct(),
                qt,
                scale);
    }

    private Optional<WarehouseRows.Instrument> findInstrumentSafe(InstrumentCode instrument) {
        try {
            return warehouseRepository.findInstrument(instrument.key());
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    static String toTencentSymbol(InstrumentCode instrument) {
        if (instrument == null || instrument.rawCode() == null) return null;
        String raw = instrument.rawCode().toUpperCase(Locale.ROOT);
        if (raw.startsWith("SH") || raw.startsWith("SZ") || raw.startsWith("BJ")) {
            String digits = raw.substring(2);
            if (digits.matches("\\d{6}")) {
                return raw.substring(0, 2).toLowerCase(Locale.ROOT) + digits;
            }
            return null;
        }
        if (!raw.matches("\\d{6}")) return null;
        String mkt = instrument.market();
        if (mkt == null || mkt.isBlank()) {
            mkt = InstrumentCode.guessMarket(raw);
        }
        if ("SH".equalsIgnoreCase(mkt) || "SZ".equalsIgnoreCase(mkt) || "BJ".equalsIgnoreCase(mkt)) {
            return mkt.toLowerCase(Locale.ROOT) + raw;
        }
        return null;
    }

    private String resolveDisplayName(
            StaticSpec knownIndex,
            InstrumentCode instrument,
            WarehouseRows.Instrument meta,
            MarketDataClient.EtfQuote liveQuote) {
        if (knownIndex != null) return knownIndex.name();
        if (liveQuote != null && liveQuote.name() != null && !liveQuote.name().isBlank()) {
            return liveQuote.name();
        }
        if (meta != null && meta.name() != null && !meta.name().isBlank()) {
            return meta.name();
        }
        if (instrument.isEtf()) {
            MarketQuotesEtfCatalog.Entry catEntry = MarketQuotesEtfCatalog.byCode(instrument.rawCode());
            if (catEntry != null) return catEntry.name();
            IndexFundPool.Fund f = indexFundPool.byEtfCode(instrument.rawCode());
            if (f != null && f.etfName() != null && !f.etfName().isBlank()) return f.etfName();
        }
        return instrument.rawCode();
    }

    private String resolveRegionTag(
            StaticSpec knownIndex, InstrumentCode instrument, WarehouseRows.Instrument meta) {
        if (knownIndex != null) return knownIndex.tag();
        if (instrument.isIndex()) return "A股指数";
        if (instrument.isEtf()) {
            MarketQuotesEtfCatalog.Entry catEntry = MarketQuotesEtfCatalog.byCode(instrument.rawCode());
            if (catEntry != null) return "ETF · " + catEntry.sector();
            IndexFundPool.Fund f = indexFundPool.byEtfCode(instrument.rawCode());
            if (f != null && f.category() != null && !f.category().isBlank()) {
                return "ETF · " + f.category();
            }
            return "场内ETF";
        }
        if (meta != null && meta.industry() != null && !meta.industry().isBlank()) {
            return "A股 · " + meta.industry();
        }
        return "A股个股";
    }

    private List<RelatedEtfLink> buildRelatedLinks(
            InstrumentCode instrument, String displayName, WarehouseRows.Instrument meta) {
        List<RelatedEtfLink> links = new ArrayList<>();
        String lookupCode = instrument.rawCode();
        links.add(new RelatedEtfLink(
                lookupCode,
                displayName,
                instrument.isStock()
                        ? "直达「代码查询」查看六维评分、财报与估值分位"
                        : instrument.isEtf()
                            ? "直达「代码查询」查看估值分位、实时溢价与持仓穿透"
                            : "直达「代码查询」查看指数历史估值分位与成分股"));

        if (instrument.isIndex()) {
            IndexFundPool.Fund f = indexFundPool.byIndexCode(instrument.rawCode());
            if (f != null && f.hasEtf()) {
                links.add(new RelatedEtfLink(
                        f.etfCode(),
                        f.etfName() != null ? f.etfName() : f.indexName() + "ETF",
                        "跟踪该指数的代表场内 ETF"));
            }
        } else if (instrument.isEtf() && meta != null && meta.trackingIndexCode() != null) {
            IndexFundPool.Fund f = indexFundPool.byIndexCode(meta.trackingIndexCode());
            if (f != null && f.indexName() != null) {
                links.add(new RelatedEtfLink(
                        meta.trackingIndexCode(),
                        f.indexName(),
                        "该 ETF 跟踪的目标指数估值锚"));
            }
        }
        return links;
    }

    private static String buildDirectionNote(InstrumentCode instrument, MarketDataClient.EtfQuote q) {
        StringBuilder sb = new StringBuilder();
        if (instrument.isEtf()) {
            sb.append("前复权日 K 已消除分红拆分影响，更真实反映长期持仓回报。");
            if (q != null && q.premiumRatePct() != null) {
                sb.append(" 当前场内估算溢价率：")
                        .append(q.premiumRatePct().signum() > 0 ? "+" : "")
                        .append(q.premiumRatePct().setScale(2, RoundingMode.HALF_UP))
                        .append("%。");
            }
        } else if (instrument.isStock()) {
            sb.append("个股前复权 K 线可直观辨别多年大周期位置与均线结构，建议配合「代码查询」核对财报质量与 PE/PB 分位。");
            if (q != null && q.peTtm() != null && q.peTtm().signum() > 0) {
                sb.append(" 实时 PE(TTM) ").append(q.peTtm().setScale(1, RoundingMode.HALF_UP));
                if (q.pb() != null && q.pb().signum() > 0) {
                    sb.append(" · PB ").append(q.pb().setScale(2, RoundingMode.HALF_UP));
                }
                sb.append("。");
            }
        } else {
            sb.append("大盘宽基指数日/周/月 K 线适合判断市场所处大周期水位与风格强弱，建议与成交额及资金流账本交叉验证。");
        }
        return sb.toString();
    }
}

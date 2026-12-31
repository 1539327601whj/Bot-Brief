package com.ai.daily.screener;

import com.ai.daily.entity.MarketValuationHistory;
import com.ai.daily.screener.GlobalBenchmarkKlineDTO.PeValuationSummary;
import com.ai.daily.screener.OffPoolIndexClient.ConstituentWeight;
import com.ai.daily.screener.OffPoolIndexClient.CsindexMatch;
import com.ai.daily.screener.OffPoolIndexClient.DanjuanCatalogEntry;
import com.ai.daily.screener.v2.FactsSnapshot;
import com.ai.daily.screener.v2.FundProfileClient;
import com.ai.daily.service.MarketValuationHistoryService;
import com.ai.daily.warehouse.InstrumentCode;
import com.ai.daily.warehouse.WarehouseRepository;
import com.ai.daily.warehouse.WarehouseRows;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 全站通用 K 线终端的同口径 PE(TTM) 多周期（1/3/5/10 年）估值解析服务。
 *
 * <ul>
 *   <li><b>严守同源纪律</b>：中证系指数/ETF 只读中证口径、蛋卷系只读蛋卷口径、A 股个股只读本地东财估值分析，绝不跨源拼接；</li>
 *   <li><b>广泛覆盖场内 ETF</b>：不仅支持 47 只指数池代表 ETF，还通过本地档案表 {@code etf_product_profile} / 天天基金档案识别
 *       全市场 ETF 真实跟踪标的，依次精确匹配 47 指数池 → 中证官网追踪股票指数（覆盖畜牧养殖/基建工程/卫星产业/科创半导体/白酒/光伏/A500 等数百只指数）→ 蛋卷 63 指数目录；</li>
 *   <li><b>10 年完整优先</b>：指数/ETF 优先读本地 {@code market_valuation_history}，仅当本地跨度不足 10 年或滞后时，温和向同一官方源（中证/蛋卷）拉取长历史并做 30 分钟进程内缓存；</li>
 *   <li><b>绝对隔离容错</b>：任何估值读库或外呼异常均温和降级，绝不影响 K 线主链返回。</li>
 * </ul>
 */
@Slf4j
@Service
public class KlinePeValuationResolver {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final long LIVE_CACHE_OK_MINUTES = 180;
    private static final long LIVE_CACHE_FAIL_MINUTES = 3;
    private static final long NAME_CACHE_HOURS = 24;
    private static final long CATALOG_CACHE_HOURS = 6;
    private static final long STOCK_BACKFILL_MISS_MINUTES = 30;
    private static final long STOCK_BACKFILL_INC_MINUTES = 360;
    private static final long NIKKEI_LATEST_CHECK_MINUTES = 30;
    private static final long CONSTITUENT_WEIGHT_CACHE_HOURS = 24;
    private static final long CONSTITUENT_ROE_CACHE_HOURS = 12;
    private static final long CONSTITUENT_PB_QUOTE_CACHE_MINUTES = 30;
    private static final int LIVE_CACHE_MAX = 256;
    private static final int FULL_10Y_BUFFER_DAYS = 45;
    private static final int MIN_CONSTITUENT_COUNT = 3;
    private static final BigDecimal MIN_ASHARE_WEIGHT_PCT = new BigDecimal("25");
    private static final BigDecimal MIN_FUND_HOLDING_WEIGHT_PCT = new BigDecimal("15");
    private static final BigDecimal MIN_HISTORY_COVERAGE_RATIO = new BigDecimal("0.60");
    private static final BigDecimal MIN_ROE_COVERAGE_RATIO = new BigDecimal("0.50");
    private static final BigDecimal MAX_ABS_ROE_PCT = new BigDecimal("200");
    private static final Set<String> NON_ASHARE_INDEX_CODES = Set.of(
            "NDX", "SP500", "GDAXI", "N225", "HKHSI", "HKHSTECH", "HKHSCEI",
            "HKHSSCNE", "HSFML25", "CSIH30533", "H30533"
    );

    private static final Map<String, String> GLOBAL_TO_POOL_INDEX = Map.of(
            "usINX", "SP500",
            "hkHSTECH", "HKHSTECH"
    );

    private static final Map<String, String> TRACKING_ALIAS_TO_POOL = Map.ofEntries(
            Map.entry("纳斯达克100", "NDX"),
            Map.entry("NASDAQ-100", "NDX"),
            Map.entry("NASDAQ100", "NDX"),
            Map.entry("纳指100", "NDX"),
            Map.entry("标准普尔500", "SP500"),
            Map.entry("标普500", "SP500"),
            Map.entry("德国DAX30", "GDAXI"),
            Map.entry("DAX", "GDAXI"),
            Map.entry("科创50", "SH000688"),
            Map.entry("科创100", "SH000698"),
            Map.entry("科创创业50", "CSI931643"),
            Map.entry("双创50", "CSI931643"),
            Map.entry("恒生中国企业", "HKHSCEI"),
            Map.entry("恒生国企", "HKHSCEI"),
            Map.entry("恒生港股通新经济", "HKHSSCNE"),
            Map.entry("恒生中国25", "HSFML25"),
            Map.entry("中国互联网50", "CSIH30533"),
            Map.entry("海外中国互联网50", "CSIH30533"),
            Map.entry("中概互联网50", "CSIH30533"),
            Map.entry("半导体产品与设备", "CSIH30184"),
            Map.entry("证券公司", "SZ399975"),
            Map.entry("可选消费", "SH000989"),
            Map.entry("信息技术", "SH000993"),
            Map.entry("原材料", "SH000987"),
            Map.entry("800金融地产", "SH000934"),
            Map.entry("央视财经50", "SZ399550"),
            Map.entry("500行业中性低波动", "CSI930782"),
            Map.entry("500低波动", "CSI930782"),
            Map.entry("沪深300红利", "SH000821"),
            Map.entry("沪深300价值", "SH000919"),
            Map.entry("锐联基本面50", "SH000925"),
            Map.entry("基本面50", "SH000925"),
            Map.entry("人工智能", "CSI930713"),
            Map.entry("新能源汽车", "CSI930997"),
            Map.entry("新能源车", "CSI930997"),
            Map.entry("5G通信", "CSI931079"),
            Map.entry("动漫游戏", "CSI930901"),
            Map.entry("红利低波动", "CSIH30269"),
            Map.entry("红利低波", "CSIH30269"),
            Map.entry("MSCI中国A股人民币", "CSI716567")
    );

    private final IndexFundPool indexFundPool;
    private final MarketValuationHistoryService valuationHistoryService;
    private final WarehouseRepository warehouseRepository;
    private final OffPoolIndexClient offPoolIndexClient;
    private final ScreenerCache screenerCache;
    @Nullable
    private final FundProfileClient fundProfileClient;
    @Nullable
    private final EtfObservationStore etfObservationStore;
    @Nullable
    private final StockValuationClient stockValuationClient;
    @Nullable
    private final CnindexValuationClient cnindexValuationClient;
    @Nullable
    private final NikkeiValuationClient nikkeiValuationClient;
    @Nullable
    private final EtfResearch etfResearch;
    @Nullable
    private final AltQuoteSource altQuoteSource;
    @Nullable
    private final StockFinancialClient stockFinancialClient;

    @Autowired
    public KlinePeValuationResolver(
            IndexFundPool indexFundPool,
            MarketValuationHistoryService valuationHistoryService,
            WarehouseRepository warehouseRepository,
            OffPoolIndexClient offPoolIndexClient,
            ScreenerCache screenerCache,
            @Nullable FundProfileClient fundProfileClient,
            @Nullable EtfObservationStore etfObservationStore,
            @Nullable StockValuationClient stockValuationClient,
            @Nullable CnindexValuationClient cnindexValuationClient,
            @Nullable NikkeiValuationClient nikkeiValuationClient,
            @Nullable EtfResearch etfResearch,
            @Nullable AltQuoteSource altQuoteSource,
            @Nullable StockFinancialClient stockFinancialClient) {
        this.indexFundPool = indexFundPool;
        this.valuationHistoryService = valuationHistoryService;
        this.warehouseRepository = warehouseRepository;
        this.offPoolIndexClient = offPoolIndexClient;
        this.screenerCache = screenerCache;
        this.fundProfileClient = fundProfileClient;
        this.etfObservationStore = etfObservationStore;
        this.stockValuationClient = stockValuationClient;
        this.cnindexValuationClient = cnindexValuationClient;
        this.nikkeiValuationClient = nikkeiValuationClient;
        this.etfResearch = etfResearch;
        this.altQuoteSource = altQuoteSource;
        this.stockFinancialClient = stockFinancialClient;
    }

    /** 兼容既有 11 参构造器（历史单测零修改）。 */
    public KlinePeValuationResolver(
            IndexFundPool indexFundPool,
            MarketValuationHistoryService valuationHistoryService,
            WarehouseRepository warehouseRepository,
            OffPoolIndexClient offPoolIndexClient,
            ScreenerCache screenerCache,
            @Nullable FundProfileClient fundProfileClient,
            @Nullable EtfObservationStore etfObservationStore,
            @Nullable StockValuationClient stockValuationClient,
            @Nullable CnindexValuationClient cnindexValuationClient,
            @Nullable NikkeiValuationClient nikkeiValuationClient,
            @Nullable EtfResearch etfResearch) {
        this(indexFundPool, valuationHistoryService, warehouseRepository,
                offPoolIndexClient, screenerCache, fundProfileClient, etfObservationStore,
                stockValuationClient, cnindexValuationClient, nikkeiValuationClient, etfResearch,
                null, null);
    }

    /** 兼容既有 10 参构造器（历史单测零修改）。 */
    public KlinePeValuationResolver(
            IndexFundPool indexFundPool,
            MarketValuationHistoryService valuationHistoryService,
            WarehouseRepository warehouseRepository,
            OffPoolIndexClient offPoolIndexClient,
            ScreenerCache screenerCache,
            @Nullable FundProfileClient fundProfileClient,
            @Nullable EtfObservationStore etfObservationStore,
            @Nullable StockValuationClient stockValuationClient,
            @Nullable CnindexValuationClient cnindexValuationClient,
            @Nullable NikkeiValuationClient nikkeiValuationClient) {
        this(indexFundPool, valuationHistoryService, warehouseRepository,
                offPoolIndexClient, screenerCache, fundProfileClient, etfObservationStore,
                stockValuationClient, cnindexValuationClient, nikkeiValuationClient, null);
    }

    /** 兼容既有 7 参构造器（历史单测零修改）。 */
    public KlinePeValuationResolver(
            IndexFundPool indexFundPool,
            MarketValuationHistoryService valuationHistoryService,
            WarehouseRepository warehouseRepository,
            OffPoolIndexClient offPoolIndexClient,
            ScreenerCache screenerCache,
            @Nullable FundProfileClient fundProfileClient,
            @Nullable EtfObservationStore etfObservationStore) {
        this(indexFundPool, valuationHistoryService, warehouseRepository,
                offPoolIndexClient, screenerCache, fundProfileClient, etfObservationStore,
                null, null, null, null);
    }

    /** 兼容既有 5 参构造器（历史单测零修改）。 */
    public KlinePeValuationResolver(
            IndexFundPool indexFundPool,
            MarketValuationHistoryService valuationHistoryService,
            WarehouseRepository warehouseRepository,
            OffPoolIndexClient offPoolIndexClient,
            ScreenerCache screenerCache) {
        this(indexFundPool, valuationHistoryService, warehouseRepository,
                offPoolIndexClient, screenerCache, null, null, null, null, null, null);
    }

    private record CachedLiveSeries(
            List<RollingPercentile.Point> points,
            String source,
            String sourceLabel,
            String frequency,
            LocalDateTime at,
            boolean ok
    ) {}

    private record CachedTargetInfo(String trackingTarget, String fundType, LocalDateTime at) {}

    private record CachedCsindexLookup(CsindexMatch match, LocalDateTime at) {}

    private record CachedDanjuanCatalog(List<DanjuanCatalogEntry> entries, LocalDateTime at) {}

    private record CachedCnindexCatalog(Map<String, CnindexValuationClient.IndexValuation> byCode, LocalDateTime at) {}

    private record CachedConstituents(List<ConstituentWeight> items, LocalDateTime at, boolean ok) {}

    private record CachedRoeSnapshots(List<StockFinancialClient.StockRoeSnapshot> items, LocalDateTime at) {}

    private record CachedPbQuote(BigDecimal pb, LocalDate asOfDate, LocalDateTime at) {}

    record WeightedPbEstimate(BigDecimal pb, BigDecimal coveredWeightPct, int matchedCount) {}

    record WeightedPbHistoryResult(
            List<RollingPercentile.Point> points,
            BigDecimal latestCoveredWeightPct,
            int latestMatchedCount
    ) {}

    record WeightedRoeEstimate(
            BigDecimal roe,
            LocalDate latestReportDate,
            BigDecimal coveredWeightPct,
            int matchedCount
    ) {}

    private final Map<String, CachedLiveSeries> liveSeriesCache = new ConcurrentHashMap<>();
    private final Map<String, CachedLiveSeries> livePbSeriesCache = new ConcurrentHashMap<>();
    private final Map<String, CachedTargetInfo> etfTargetCache = new ConcurrentHashMap<>();
    private final Map<String, CachedCsindexLookup> csindexNameCache = new ConcurrentHashMap<>();
    private final Map<String, CachedConstituents> constituentWeightCache = new ConcurrentHashMap<>();
    private final Map<String, CachedRoeSnapshots> constituentRoeCache = new ConcurrentHashMap<>();
    private final Map<String, CachedPbQuote> constituentPbQuoteCache = new ConcurrentHashMap<>();
    private final Map<String, CachedRoeSnapshots> hkRoeCache = new ConcurrentHashMap<>();
    private final Map<String, CachedPbQuote> hkPbQuoteCache = new ConcurrentHashMap<>();
    private final Map<String, LocalDateTime> stockAttemptAt = new ConcurrentHashMap<>();
    private final Map<String, LocalDate> cnindexPersistedDate = new ConcurrentHashMap<>();
    private final ExecutorService constituentPbBackfillExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "kline-constituent-pb-backfill");
        t.setDaemon(true);
        return t;
    });
    private volatile CachedDanjuanCatalog danjuanCatalogCache;
    private volatile CachedCnindexCatalog cnindexCatalogCache;
    private volatile LocalDateTime nikkeiLatestCheckAt;
    private final AtomicBoolean nikkeiBackfillRunning = new AtomicBoolean(false);

    /** 供持仓总览等高频零外呼场景复用的轻量 ETF PE 结果。 */
    public record LocalEtfPe(
            java.math.BigDecimal peTtm,
            java.math.BigDecimal pePercentile,
            String indexCode,
            String indexName
    ) {}

    /**
     * 零外呼快速解析单只 ETF 的 PE(TTM) 与历史分位（仅查本地目录 + 数据库 + 进程内缓存，绝不发 HTTP）。
     *
     * <p>用于「我的持仓」与「三时段研判」首页秒开，打通池内兄弟 ETF（如 159928→SH000932）与已预热的池外中证/蛋卷 ETF。
     */
    public Optional<LocalEtfPe> resolveEtfFastLocal(String rawCode, LocalDate today) {
        if (rawCode == null || rawCode.isBlank()) return Optional.empty();
        String code = rawCode.trim();
        LocalDate refToday = today == null ? LocalDate.now(SHANGHAI) : today;

        // 1. 优先通过 134 旗舰目录定位官方同口径路由
        MarketQuotesEtfCatalog.Entry entry = MarketQuotesEtfCatalog.byCode(code);
        if (entry != null) {
            if (MarketQuotesEtfCatalog.PE_NON_EQUITY.equals(entry.peSource())) {
                return Optional.empty();
            }
            if (MarketQuotesEtfCatalog.PE_POOL.equals(entry.peSource()) && entry.peIndexCode() != null) {
                IndexFundPool.Fund fund = indexFundPool.byIndexCode(entry.peIndexCode());
                if (fund != null && fund.hasValuation()) {
                    return resolvePoolFundLocalOnly(fund, refToday);
                }
            }
            if ((MarketQuotesEtfCatalog.PE_CSINDEX.equals(entry.peSource())
                    || MarketQuotesEtfCatalog.PE_DANJUAN.equals(entry.peSource()))
                    && entry.peIndexCode() != null) {
                CachedLiveSeries hit = peekFreshLiveCache(entry.peSource(), entry.peIndexCode());
                if (hit != null && hit.ok() && hit.points().size() >= 2) {
                    PeValuationSummary sum = GlobalBenchmarkKlineRules.buildPeValuation(
                            hit.points(), entry.peIndexCode(), entry.peIndexName(),
                            hit.source(), hit.sourceLabel(), hit.frequency(), null);
                    return toLocalEtfPe(sum, entry.peIndexCode(), entry.peIndexName());
                }
            }
            if (MarketQuotesEtfCatalog.PE_NIKKEI.equals(entry.peSource())) {
                List<RollingPercentile.Point> pts = loadWarehousePePoints(
                        NikkeiValuationClient.WAREHOUSE_KEY_N225,
                        NikkeiValuationClient.WAREHOUSE_SOURCE_NIKKEI,
                        refToday.minusYears(11));
                if (pts.size() >= 20) {
                    PeValuationSummary sum = GlobalBenchmarkKlineRules.buildPeValuation(
                            pts, NikkeiValuationClient.INDEX_CODE_N225, entry.peIndexName(),
                            NikkeiValuationClient.SOURCE_NIKKEI, "日经官网（指数权重口径）", "daily", null);
                    return toLocalEtfPe(sum, NikkeiValuationClient.INDEX_CODE_N225, entry.peIndexName());
                }
            }
            if (MarketQuotesEtfCatalog.PE_CNINDEX.equals(entry.peSource()) && entry.peIndexCode() != null) {
                CachedCnindexCatalog cniHit = cnindexCatalogCache;
                if (cniHit != null && cniHit.byCode() != null) {
                    CnindexValuationClient.IndexValuation v =
                            cniHit.byCode().get(entry.peIndexCode().toUpperCase(Locale.ROOT));
                    if (v != null && v.peDynamic() != null && v.peDynamic().signum() > 0) {
                        List<RollingPercentile.Point> pts = loadWarehousePePoints(
                                "INDEX:CNI" + v.indexCode(),
                                CnindexValuationClient.WAREHOUSE_SOURCE_CNINDEX,
                                refToday.minusYears(11));
                        if (pts.size() >= 20) {
                            PeValuationSummary sum = GlobalBenchmarkKlineRules.buildPeValuation(
                                    pts, v.indexCode(), entry.peIndexName(),
                                    CnindexValuationClient.SOURCE_CNINDEX, "国证官网（PE滚动）", "daily", null);
                            Optional<LocalEtfPe> withPct = toLocalEtfPe(sum, v.indexCode(), entry.peIndexName());
                            if (withPct.isPresent()) return withPct;
                        }
                        return Optional.of(new LocalEtfPe(v.peDynamic(), null, v.indexCode(), entry.peIndexName()));
                    }
                }
            }
        }

        // 2. 回退 47 指数池直查
        IndexFundPool.Fund poolFund = indexFundPool.byEtfCode(code);
        if (poolFund != null && poolFund.hasValuation()) {
            return resolvePoolFundLocalOnly(poolFund, refToday);
        }
        return Optional.empty();
    }

    /**
     * 温和预热单只 ETF 的 PE 历史序列进内存缓存（供「一键补齐缺失分位」与收盘后台同步调用）。
     */
    public boolean warmUpEtfPe(String rawCode) {
        if (rawCode == null || !rawCode.trim().matches("\\d{6}")) return false;
        String code = rawCode.trim();
        MarketQuotesEtfCatalog.Entry entry = MarketQuotesEtfCatalog.byCode(code);
        if (entry != null && (MarketQuotesEtfCatalog.PE_NON_EQUITY.equals(entry.peSource()) || entry.peSource() == null)) {
            return false;
        }
        String market = InstrumentCode.guessMarket(code);
        PeValuationSummary sum = resolveForInstrument(InstrumentCode.etf(code, market), null, null);
        return sum != null && sum.available() && sum.currentPe() != null;
    }

    private Optional<LocalEtfPe> resolvePoolFundLocalOnly(IndexFundPool.Fund fund, LocalDate today) {
        List<RollingPercentile.Point> dbPoints = loadDbIndexPePoints(
                fund.indexCode(), fund.percentileMethod(), today.minusYears(11), today);
        String source = fund.valuationSource();
        String sourceCode = IndexFundPool.SOURCE_CSINDEX.equals(source) ? fund.csindexCode() : fund.danjuanCode();
        CachedLiveSeries cached = sourceCode == null ? null : peekFreshLiveCache(source, sourceCode);

        List<RollingPercentile.Point> chosen = dbPoints;
        String freq = detectFrequency(dbPoints);
        if (cached != null && cached.ok() && cached.points().size() >= 2
                && preferLiveOverDb(cached.points(), dbPoints)) {
            chosen = cached.points();
            freq = cached.frequency();
        }
        if (chosen.size() < 2) return Optional.empty();
        PeValuationSummary sum = GlobalBenchmarkKlineRules.buildPeValuation(
                chosen, fund.indexCode(), fund.indexName(),
                source, sourceLabelOf(fund), freq, null);
        return toLocalEtfPe(sum, fund.indexCode(), fund.indexName());
    }

    private CachedLiveSeries peekFreshLiveCache(String source, String sourceCode) {
        if (source == null || sourceCode == null) return null;
        CachedLiveSeries hit = liveSeriesCache.get(source + ":" + sourceCode);
        if (hit == null || !hit.ok()) return null;
        if (Duration.between(hit.at(), LocalDateTime.now(SHANGHAI)).toMinutes() >= LIVE_CACHE_OK_MINUTES) {
            return null;
        }
        return hit;
    }

    private static Optional<LocalEtfPe> toLocalEtfPe(PeValuationSummary sum, String indexCode, String indexName) {
        if (sum == null || !sum.available() || sum.currentPe() == null) return Optional.empty();
        java.math.BigDecimal pct = null;
        if (sum.windows() != null) {
            for (int preferredYears : new int[]{10, 5, 3, 1}) {
                for (var w : sum.windows()) {
                    if (w.years() == preferredYears && w.covered() && w.percentile() != null) {
                        pct = w.percentile();
                        break;
                    }
                }
                if (pct != null) break;
            }
            if (pct == null) {
                for (int preferredYears : new int[]{10, 5, 3, 1}) {
                    for (var w : sum.windows()) {
                        if (w.years() == preferredYears && w.percentile() != null) {
                            pct = w.percentile();
                            break;
                        }
                    }
                    if (pct != null) break;
                }
            }
        }
        if (pct == null) return Optional.empty();
        return Optional.of(new LocalEtfPe(sum.currentPe(), pct, indexCode, indexName));
    }

    /**
     * 解析 A 股个股 / 场内 ETF / A 股指数的 PE(TTM) 多周期估值与分位，并同步补齐 PB / PB分位 / ROE 与行业估值主锚。
     */
    public PeValuationSummary resolveForInstrument(
            InstrumentCode instrument,
            @Nullable WarehouseRows.Instrument meta,
            @Nullable MarketDataClient.EtfQuote liveQuote) {
        if (instrument == null) {
            return GlobalBenchmarkKlineRules.peUnavailable("未识别的标的代码，暂无 PE 估值信息。");
        }
        LocalDate today = LocalDate.now(SHANGHAI);
        try {
            if (instrument.isStock()) {
                return resolveStock(instrument, meta, liveQuote, today);
            }
            if (instrument.isEtf()) {
                MarketQuotesEtfCatalog.Entry catalogEntry = MarketQuotesEtfCatalog.byCode(instrument.rawCode());
                PeValuationSummary base = resolveEtf(instrument, meta, liveQuote, today);
                return enrichIndexOrEtfValuation(base, instrument, catalogEntry, meta, liveQuote, today);
            }
            if (instrument.isIndex()) {
                PeValuationSummary base = resolveIndex(instrument, today);
                return enrichIndexOrEtfValuation(base, instrument, null, meta, liveQuote, today);
            }
            return GlobalBenchmarkKlineRules.peUnavailable("当前标的类别暂无市盈率 PE 口径。");
        } catch (Exception e) {
            log.warn("解析 K 线 PE 估值降级 key={}: {}", instrument.key(), e.getMessage());
            return GlobalBenchmarkKlineRules.peUnavailable("当前标的 PE 估值暂未就绪，下方已保留多周期价格分位参考。");
        }
    }

    /**
     * 解析全球 12 项跨市场指标的 PE(TTM) 多周期估值（仅精确匹配同指数口径，绝不张冠李戴），并补齐 PB / ROE 与估值主锚。
     */
    public PeValuationSummary resolveForGlobalSymbol(String symbol) {
        if (symbol == null || symbol.isBlank()) {
            return GlobalBenchmarkKlineRules.peUnavailable("当前全球指标暂无 PE 口径。");
        }
        String sym = symbol.trim();
        LocalDate today = LocalDate.now(SHANGHAI);
        PeValuationSummary base = resolveGlobalBase(sym, today);
        return enrichGlobalValuation(base, sym);
    }

    private PeValuationSummary resolveGlobalBase(String sym, LocalDate today) {
        String poolIndexCode = GLOBAL_TO_POOL_INDEX.get(sym);
        if (poolIndexCode != null) {
            IndexFundPool.Fund fund = indexFundPool.byIndexCode(poolIndexCode);
            if (fund != null && fund.hasValuation()) {
                try {
                    return resolvePoolFund(fund, today);
                } catch (Exception e) {
                    log.warn("解析全球指标 PE 估值降级 symbol={}: {}", sym, e.getMessage());
                }
            }
        }
        if ("hkHSI".equals(sym)) {
            CachedLiveSeries live = fetchLiveIndexSeriesCached(
                    IndexFundPool.SOURCE_DANJUAN, "HKHSI", "蛋卷（蛋卷口径）");
            if (live != null && live.ok() && live.points().size() >= 2) {
                return GlobalBenchmarkKlineRules.buildPeValuation(
                        live.points(), "HKHSI", "恒生指数",
                        live.source(), live.sourceLabel(), live.frequency(), null);
            }
        }
        if ("znb_NKY".equals(sym)) {
            PeValuationSummary nk = resolveNikkeiPe("东京日经225", today);
            if (nk != null && nk.available()) {
                return nk;
            }
        }
        if ("usIXIC".equals(sym)) {
            return GlobalBenchmarkKlineRules.peUnavailable(
                    "纳斯达克综合指数暂未接入同口径 10 年历史 PE；如需看纳指估值分位，可查看右侧关联标的「纳指ETF国泰」（跟踪纳指100）。");
        }
        if ("usHXC".equals(sym)) {
            return GlobalBenchmarkKlineRules.peUnavailable(
                    "中国金龙指数暂未接入同口径 10 年历史 PE；如需看中概估值分位，可查看右侧关联标的「中概互联网ETF易方达」。");
        }
        if ("hf_GC".equals(sym) || "hf_OIL".equals(sym) || "DINIW".equals(sym)
                || "fx_susdcnh".equals(sym) || "hf_CHA50CFD".equals(sym)) {
            return GlobalBenchmarkKlineRules.peUnavailable(
                    "商品、外汇与期指类品种无市盈率 PE 口径，下方已保留多周期历史价格分位参考。");
        }
        return GlobalBenchmarkKlineRules.peUnavailable(
                "该海外指标暂未接入同口径 10 年历史 PE 数据源，下方已保留多周期历史价格分位参考。");
    }

    // ------------------------------------------------------------------
    // 个股（本地数仓优先 → 缺失或滞后时按需调用东财估值分析并持久化落库 → 冷却兜底腾讯实时 PE）
    // ------------------------------------------------------------------

    private PeValuationSummary resolveStock(
            InstrumentCode instrument,
            @Nullable WarehouseRows.Instrument meta,
            @Nullable MarketDataClient.EtfQuote liveQuote,
            LocalDate today) {
        List<WarehouseRows.ValuationPoint> rows = new ArrayList<>();
        try {
            List<WarehouseRows.ValuationPoint> dbRows = warehouseRepository.valuationSeries(
                    instrument.key(), CodeLookupService.SOURCE_VALUEANALYSIS, today.minusYears(11));
            if (dbRows != null && !dbRows.isEmpty()) {
                rows.addAll(dbRows);
            }
        } catch (Exception e) {
            log.debug("读取本地个股估值历史跳过 key={}: {}", instrument.key(), e.getMessage());
        }

        // 本地数仓缺失或滞后 >7 天时，温和按需拉取东财估值分析（datacenter-web 单次请求取 8~10 年）并持久化落库
        rows = backfillStockValuationIfNeeded(instrument, rows, today);

        PeValuationSummary base = buildStockPeSummary(rows, liveQuote, today);
        return enrichStockValuation(base, instrument, meta, liveQuote, rows, today);
    }

    private PeValuationSummary buildStockPeSummary(
            List<WarehouseRows.ValuationPoint> rows,
            @Nullable MarketDataClient.EtfQuote liveQuote,
            LocalDate today) {

        List<RollingPercentile.Point> points = new ArrayList<>(rows.size());
        WarehouseRows.ValuationPoint latestRow = null;
        for (WarehouseRows.ValuationPoint r : rows) {
            if (r == null || r.tradeDate() == null) continue;
            if (latestRow == null || r.tradeDate().isAfter(latestRow.tradeDate())) {
                latestRow = r;
            }
            if (r.peTtm() != null && r.peTtm().signum() > 0) {
                points.add(new RollingPercentile.Point(r.tradeDate(), r.peTtm()));
            }
        }

        // 若最新披露财报已处于亏损（最新交易日无正值 PE 且距离最近一次正值 PE 超过 30 天），不拿陈旧盈利期 PE 误导当前状态
        boolean latestLossMaking = latestRow != null
                && (latestRow.peTtm() == null || latestRow.peTtm().signum() <= 0)
                && (points.isEmpty()
                || ChronoUnit.DAYS.between(points.get(points.size() - 1).date(), latestRow.tradeDate()) > 30);
        if (latestLossMaking) {
            if (liveQuote != null && liveQuote.peTtm() != null && liveQuote.peTtm().signum() > 0) {
                String asOf = liveQuote.quoteTime() != null
                        ? liveQuote.quoteTime().toLocalDate().toString()
                        : today.toString();
                return GlobalBenchmarkKlineRules.peSnapshotOnly(
                        liveQuote.peTtm(),
                        asOf,
                        null,
                        null,
                        AltQuoteSource.PROVIDER_TENCENT,
                        "腾讯实时行情",
                        "该个股近期存在亏损或业绩切换期，历史 PE 序列不连续，当前展示实时 PE(TTM) 参考。");
            }
            return GlobalBenchmarkKlineRules.peUnavailable(
                    "该个股最新财报处于亏损状态（无正值 PE(TTM)），暂无法计算历史 PE 分位，下方已保留多周期价格分位参考。");
        }

        if (points.size() >= 2) {
            return GlobalBenchmarkKlineRules.buildPeValuation(
                    points,
                    null,
                    null,
                    CodeLookupService.SOURCE_VALUEANALYSIS,
                    "东财估值分析（本地数仓）",
                    detectFrequency(points),
                    null);
        }
        if (points.size() == 1) {
            RollingPercentile.Point only = points.get(0);
            return GlobalBenchmarkKlineRules.peSnapshotOnly(
                    only.value(),
                    only.date().toString(),
                    null,
                    null,
                    CodeLookupService.SOURCE_VALUEANALYSIS,
                    "东财估值分析",
                    "该个股有效盈利 PE 观测历史较短，暂不足计算历史 PE 分位，下方已保留多周期价格分位参考。");
        }

        if (liveQuote != null && liveQuote.peTtm() != null && liveQuote.peTtm().signum() > 0) {
            String asOf = liveQuote.quoteTime() != null
                    ? liveQuote.quoteTime().toLocalDate().toString()
                    : today.toString();
            boolean dcCooling = screenerCache != null
                    && (screenerCache.inCooldown(MarketDataClient.PROVIDER_EASTMONEY_DATACENTER)
                    || screenerCache.inCooldown(MarketDataClient.PROVIDER_EASTMONEY));
            String msg = dcCooling
                    ? "东财估值分析源当前处于限流冷却，暂展示腾讯实时 PE(TTM)，冷却结束后自动补齐 1/3/5/10 年 PE 分位。"
                    : "本地数仓暂无该股历史 PE 序列，当前展示腾讯实时 PE(TTM) 参考。";
            return GlobalBenchmarkKlineRules.peSnapshotOnly(
                    liveQuote.peTtm(),
                    asOf,
                    null,
                    null,
                    AltQuoteSource.PROVIDER_TENCENT,
                    "腾讯实时行情",
                    msg);
        }
        return GlobalBenchmarkKlineRules.peUnavailable(
                "该个股当前无正值 PE(TTM)（可能亏损）或暂无可用历史估值，下方已保留多周期价格分位参考。");
    }

    private List<WarehouseRows.ValuationPoint> backfillStockValuationIfNeeded(
            InstrumentCode instrument,
            List<WarehouseRows.ValuationPoint> existingRows,
            LocalDate today) {
        if (stockValuationClient == null || instrument == null || instrument.rawCode() == null) {
            return existingRows;
        }
        String code = instrument.rawCode().trim();
        if (!code.matches("\\d{6}")) {
            return existingRows;
        }
        boolean coldMiss = existingRows.size() < 2;
        LocalDate latestDate = existingRows.isEmpty()
                ? null
                : existingRows.get(existingRows.size() - 1).tradeDate();
        boolean stale = !coldMiss && latestDate != null && latestDate.isBefore(today.minusDays(7));
        if (!coldMiss && !stale) {
            return existingRows;
        }
        if (screenerCache != null
                && (screenerCache.inCooldown(MarketDataClient.PROVIDER_EASTMONEY_DATACENTER)
                || screenerCache.inCooldown(MarketDataClient.PROVIDER_EASTMONEY))) {
            return existingRows;
        }

        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        LocalDateTime lastAttempt = stockAttemptAt.get(code);
        long ttlMinutes = coldMiss ? STOCK_BACKFILL_MISS_MINUTES : STOCK_BACKFILL_INC_MINUTES;
        if (lastAttempt != null && Duration.between(lastAttempt, now).toMinutes() < ttlMinutes) {
            return existingRows;
        }
        if (stockAttemptAt.size() >= LIVE_CACHE_MAX * 2) {
            stockAttemptAt.clear();
        }
        stockAttemptAt.put(code, now);

        try {
            StockValuationClient.History history = coldMiss
                    ? stockValuationClient.fetchHistory(code)
                    : stockValuationClient.fetchRecentHistory(code, 30);
            if (history == null || !history.ok() || history.points() == null || history.points().isEmpty()) {
                return existingRows;
            }
            List<WarehouseRows.ValuationPoint> fetched = new ArrayList<>(history.points().size());
            for (StockValuationClient.Point p : history.points()) {
                if (p == null || p.tradeDate() == null) continue;
                if (p.peTtm() == null && p.pbMrq() == null && p.closePrice() == null) continue;
                fetched.add(new WarehouseRows.ValuationPoint(
                        instrument.key(),
                        p.tradeDate(),
                        p.peTtm(),
                        p.pbMrq(),
                        null,
                        null,
                        p.closePrice(),
                        StockValuationClient.METHOD_STOCK_VALUATION_ROLLING_10Y,
                        CodeLookupService.SOURCE_VALUEANALYSIS,
                        now));
            }
            if (fetched.isEmpty()) {
                return existingRows;
            }
            try {
                warehouseRepository.upsertValuations(fetched);
                log.info("K 线终端按需补齐个股历史 PE 并落库 code={} mode={} rows={}",
                        code, coldMiss ? "FULL" : "INC", fetched.size());
            } catch (Exception e) {
                log.debug("个股估值历史落库跳过 code={}: {}", code, e.getMessage());
            }

            // 按交易日合并去重，确保本次请求立即生效且单源纯洁
            TreeMap<LocalDate, WarehouseRows.ValuationPoint> merged = new TreeMap<>();
            for (WarehouseRows.ValuationPoint r : existingRows) {
                if (r != null && r.tradeDate() != null) merged.put(r.tradeDate(), r);
            }
            for (WarehouseRows.ValuationPoint r : fetched) {
                merged.put(r.tradeDate(), r);
            }
            return new ArrayList<>(merged.values());
        } catch (MarketDataException.MarketDataRateLimitedException e) {
            if (screenerCache != null) {
                screenerCache.enterCooldown(MarketDataClient.PROVIDER_EASTMONEY_DATACENTER);
            }
            log.warn("K 线终端按需拉取个股 PE 触发限流，已进入 datacenter 子域冷却 code={}", code);
            return existingRows;
        } catch (Exception e) {
            log.debug("K 线终端按需拉取个股 PE 跳过 code={}: {}", code, e.getMessage());
            return existingRows;
        }
    }

    // ------------------------------------------------------------------
    // ETF（四级漏斗：池内直达 → tracking_index_code → 档案跟踪标的匹配池/中证/蛋卷）
    // ------------------------------------------------------------------

    private PeValuationSummary resolveEtf(
            InstrumentCode instrument,
            @Nullable WarehouseRows.Instrument meta,
            @Nullable MarketDataClient.EtfQuote liveQuote,
            LocalDate today) {
        // 0) 134 只全行业旗舰 ETF 精选目录直连（零基金页抓取延迟与 HTML 偶发波动）
        MarketQuotesEtfCatalog.Entry catalogEntry = MarketQuotesEtfCatalog.byCode(instrument.rawCode());
        if (catalogEntry != null) {
            PeValuationSummary direct = resolveCatalogEtf(catalogEntry, today);
            if (direct != null) {
                return direct;
            }
        }

        // 1) 指数池代表 ETF 直接命中
        IndexFundPool.Fund fund = indexFundPool.byEtfCode(instrument.rawCode());
        // 2) 数仓 tracking_index_code 命中
        if (fund == null && meta != null && meta.trackingIndexCode() != null) {
            String tracking = normalizeTrackingIndex(meta.trackingIndexCode());
            if (tracking != null) {
                fund = indexFundPool.byIndexCode(tracking);
            }
        }
        if (fund != null && fund.hasValuation()) {
            return resolvePoolFund(fund, today);
        }

        String displayName = firstNonBlank(
                liveQuote == null ? null : liveQuote.name(),
                meta == null ? null : meta.name());
        if (isNonEquityName(displayName)) {
            return GlobalBenchmarkKlineRules.peUnavailable(
                    "商品、黄金、债券及货币类 ETF 无市盈率 PE 口径，下方已保留多周期历史价格分位参考。");
        }

        // 3) 池外 ETF：读取本地 etf_product_profile 或天天基金档案里的真实「跟踪标的」
        CachedTargetInfo targetInfo = resolveEtfTrackingTarget(instrument.rawCode());
        if (targetInfo != null && isNonEquityFundType(targetInfo.fundType())) {
            return GlobalBenchmarkKlineRules.peUnavailable(
                    "商品、黄金、债券及货币类 ETF 无市盈率 PE 口径，下方已保留多周期历史价格分位参考。");
        }

        String trackingTarget = targetInfo == null ? null : targetInfo.trackingTarget();
        if (trackingTarget != null && !trackingTarget.isBlank()) {
            if (isNonEquityName(trackingTarget)) {
                return GlobalBenchmarkKlineRules.peUnavailable(
                        "跟踪「" + trackingTarget + "」（商品/黄金/债券类），无市盈率 PE 口径，下方已保留多周期价格分位参考。");
            }

            // 3a) 优先按跟踪标的匹配 47 指数池（打通 159928 消费ETF汇添富 -> SH000932 等全部同指数兄弟 ETF）
            IndexFundPool.Fund matchedPool = matchPoolByTrackingTarget(trackingTarget);
            if (matchedPool != null && matchedPool.hasValuation()) {
                return resolvePoolFund(matchedPool, today);
            }

            // 3b) 池外中证/上证/沪深/科创系股票指数：向中证官网按名称检索 6 位代码并拉取 10~15 年日频 PE
            if (isCsindexEligibleTarget(trackingTarget)) {
                CsindexMatch csiMatch = searchCsindexByNameCached(trackingTarget);
                if (csiMatch != null) {
                    CachedLiveSeries live = fetchLiveIndexSeriesCached(
                            IndexFundPool.SOURCE_CSINDEX, csiMatch.indexCode(), "中证官网（中证口径）");
                    if (live != null && live.ok() && live.points().size() >= 2) {
                        return GlobalBenchmarkKlineRules.buildPeValuation(
                                live.points(), csiMatch.indexCode(), csiMatch.indexName(),
                                live.source(), live.sourceLabel(), live.frequency(), null);
                    }
                }
            }

            // 3c) 蛋卷 63 指数全量目录精确匹配（覆盖深证100、深证红利、恒生指数、国证食品、标普红利等）
            DanjuanCatalogEntry djMatch = matchDanjuanCatalogByName(trackingTarget);
            if (djMatch != null) {
                CachedLiveSeries live = fetchLiveIndexSeriesCached(
                        IndexFundPool.SOURCE_DANJUAN, djMatch.indexCode(), "蛋卷（蛋卷口径）");
                if (live != null && live.ok() && live.points().size() >= 2) {
                    return GlobalBenchmarkKlineRules.buildPeValuation(
                            live.points(), djMatch.indexCode(), djMatch.name(),
                            live.source(), live.sourceLabel(), live.frequency(), null);
                }
            }

            // 3d) 日经 225 官方日频 PER（覆盖所有跟踪东京日经 225 的 QDII ETF）
            if (trackingTarget.contains("日经225") || trackingTarget.contains("日经 225")
                    || trackingTarget.toUpperCase(Locale.ROOT).contains("NIKKEI 225")) {
                PeValuationSummary nk = resolveNikkeiPe(trackingTarget, today);
                if (nk != null && nk.available()) {
                    return nk;
                }
            }

            // 3e) 国证指数官网 1,400+ 全量目录精确匹配（覆盖国证机器人、国证芯片、创业板50、国证生物医药等）
            Map<String, CnindexValuationClient.IndexValuation> cniCatalog = fetchCnindexCatalogCached();
            CnindexValuationClient.IndexValuation cniMatch =
                    CnindexValuationClient.matchByName(cniCatalog.values(), trackingTarget);
            if (cniMatch != null) {
                return resolveCnindexPe(cniMatch.indexCode(), trackingTarget, today);
            }

            return GlobalBenchmarkKlineRules.peUnavailable(
                    "跟踪「" + trackingTarget + "」，该指数暂未接入免费公开历史 PE 数据源，下方已保留多周期价格分位参考。");
        }

        return GlobalBenchmarkKlineRules.peUnavailable(
                "该场内 ETF 暂未匹配到含历史 PE 的跟踪指数，下方已保留多周期历史价格分位参考。");
    }

    private PeValuationSummary resolveCatalogEtf(MarketQuotesEtfCatalog.Entry entry, LocalDate today) {
        String src = entry.peSource();
        if (MarketQuotesEtfCatalog.PE_NON_EQUITY.equals(src)) {
            return GlobalBenchmarkKlineRules.peUnavailable(
                    entry.peIndexName() + " 无市盈率 PE 口径，下方已保留多周期历史价格分位参考。");
        }
        if (MarketQuotesEtfCatalog.PE_POOL.equals(src) && entry.peIndexCode() != null) {
            IndexFundPool.Fund poolFund = indexFundPool.byIndexCode(entry.peIndexCode());
            if (poolFund != null && poolFund.hasValuation()) {
                return resolvePoolFund(poolFund, today);
            }
        }
        if (MarketQuotesEtfCatalog.PE_CSINDEX.equals(src) && entry.peIndexCode() != null) {
            CachedLiveSeries live = fetchLiveIndexSeriesCached(
                    IndexFundPool.SOURCE_CSINDEX, entry.peIndexCode(), "中证官网（中证口径）");
            if (live != null && live.ok() && live.points().size() >= 2) {
                return GlobalBenchmarkKlineRules.buildPeValuation(
                        live.points(), entry.peIndexCode(), entry.peIndexName(),
                        live.source(), live.sourceLabel(), live.frequency(), null);
            }
            return GlobalBenchmarkKlineRules.peUnavailable(
                    "暂未获取到跟踪指数「" + entry.peIndexName() + "（" + entry.peIndexCode() + "）」的历史 PE 数据，下方已保留多周期价格分位参考。");
        }
        if (MarketQuotesEtfCatalog.PE_DANJUAN.equals(src) && entry.peIndexCode() != null) {
            CachedLiveSeries live = fetchLiveIndexSeriesCached(
                    IndexFundPool.SOURCE_DANJUAN, entry.peIndexCode(), "蛋卷（蛋卷口径）");
            if (live != null && live.ok() && live.points().size() >= 2) {
                return GlobalBenchmarkKlineRules.buildPeValuation(
                        live.points(), entry.peIndexCode(), entry.peIndexName(),
                        live.source(), live.sourceLabel(), live.frequency(), null);
            }
            return GlobalBenchmarkKlineRules.peUnavailable(
                    "暂未获取到跟踪指数「" + entry.peIndexName() + "」的历史 PE 数据，下方已保留多周期价格分位参考。");
        }
        if (MarketQuotesEtfCatalog.PE_CNINDEX.equals(src) && entry.peIndexCode() != null) {
            return resolveCnindexPe(entry.peIndexCode(), entry.peIndexName(), today);
        }
        if (MarketQuotesEtfCatalog.PE_NIKKEI.equals(src)) {
            return resolveNikkeiPe(entry.peIndexName(), today);
        }
        if (src == null && entry.peIndexName() != null && !entry.peIndexName().isBlank()) {
            return GlobalBenchmarkKlineRules.peUnavailable(
                    "跟踪「" + entry.peIndexName() + "」，该指数暂未接入免费公开历史 PE 数据源，下方已保留多周期价格分位参考。");
        }
        return null;
    }

    // ------------------------------------------------------------------
    // A 股指数（池内指数 + 池外确定性路由）
    // ------------------------------------------------------------------

    private PeValuationSummary resolveIndex(InstrumentCode instrument, LocalDate today) {
        String code = instrument.rawCode().toUpperCase(Locale.ROOT);
        IndexFundPool.Fund fund = indexFundPool.byIndexCode(code);
        if (fund != null && fund.hasValuation()) {
            return resolvePoolFund(fund, today);
        }

        String indexName = null;
        for (var s : MarketQuotesService.CORE_INDICES) {
            if (s.code().equalsIgnoreCase(code)) {
                indexName = s.name();
                break;
            }
        }
        if (code.startsWith("SH") && code.length() == 8 && code.substring(2).matches("\\d{6}")) {
            String csCode = code.substring(2);
            CachedLiveSeries live = fetchLiveIndexSeriesCached(
                    IndexFundPool.SOURCE_CSINDEX, csCode, "中证官网（中证口径）");
            if (live != null && live.ok() && live.points().size() >= 2) {
                return GlobalBenchmarkKlineRules.buildPeValuation(
                        live.points(), code, indexName,
                        live.source(), live.sourceLabel(), live.frequency(), null);
            }
        } else if (code.startsWith("SZ") && code.length() == 8 && code.substring(2).matches("\\d{6}")) {
            CachedLiveSeries live = fetchLiveIndexSeriesCached(
                    IndexFundPool.SOURCE_DANJUAN, code, "蛋卷（蛋卷口径）");
            if (live != null && live.ok() && live.points().size() >= 2) {
                return GlobalBenchmarkKlineRules.buildPeValuation(
                        live.points(), code, indexName,
                        live.source(), live.sourceLabel(), live.frequency(), null);
            }
            PeValuationSummary cni = resolveCnindexPe(code.substring(2), indexName == null ? code : indexName, today);
            if (cni != null && cni.available()) {
                return cni;
            }
        }
        return GlobalBenchmarkKlineRules.peUnavailable(
                "该指数暂未接入免费 10 年历史 PE 数据源，下方已保留多周期历史价格分位参考。");
    }

    // ------------------------------------------------------------------
    // 国证指数官网（当日滚动 PE + 按日持久化累计，绝不跨源拼接）
    // ------------------------------------------------------------------

    private PeValuationSummary resolveCnindexPe(String rawIndexCode, String displayIndexName, LocalDate today) {
        String indexCode = rawIndexCode == null ? "" : rawIndexCode.trim().toUpperCase(Locale.ROOT);
        String labelName = (displayIndexName == null || displayIndexName.isBlank()) ? indexCode : displayIndexName;
        String warehouseKey = "INDEX:CNI" + indexCode;

        Map<String, CnindexValuationClient.IndexValuation> catalog = fetchCnindexCatalogCached();
        CnindexValuationClient.IndexValuation val = catalog.get(indexCode);

        // 若官网拿到有效当日滚动 PE，按日幂等落库 md_valuation_daily，长期累计后自动解锁多周期分位
        if (val != null && val.peDynamic() != null && val.peDynamic().signum() > 0) {
            LocalDate obsDate = val.tradeDate() != null ? val.tradeDate() : today;
            persistCnindexSnapshotOncePerDay(warehouseKey, val, obsDate);
        }

        TreeMap<LocalDate, BigDecimal> merged = new TreeMap<>();
        for (RollingPercentile.Point p : loadWarehousePePoints(
                warehouseKey, CnindexValuationClient.WAREHOUSE_SOURCE_CNINDEX, today.minusYears(11))) {
            merged.put(p.date(), p.value());
        }
        if (val != null && val.peDynamic() != null && val.peDynamic().signum() > 0) {
            LocalDate obsDate = val.tradeDate() != null ? val.tradeDate() : today;
            merged.put(obsDate, val.peDynamic());
        }

        if (merged.size() >= 20) {
            List<RollingPercentile.Point> asc = toSortedPoints(merged);
            long spanDays = ChronoUnit.DAYS.between(asc.get(0).date(), asc.get(asc.size() - 1).date());
            if (spanDays >= 180) {
                return GlobalBenchmarkKlineRules.buildPeValuation(
                        asc, indexCode, labelName,
                        CnindexValuationClient.SOURCE_CNINDEX, "国证官网（PE滚动）", "daily", null);
            }
        }

        if (val != null && val.peDynamic() != null && val.peDynamic().signum() > 0) {
            LocalDate obsDate = val.tradeDate() != null ? val.tradeDate() : today;
            String pbNote = (val.pb() != null && val.pb().signum() > 0)
                    ? "，PB " + val.pb().setScale(2, RoundingMode.HALF_UP) : "";
            String note = String.format(
                    "跟踪「%s」（国证官网 PE滚动，截至 %s%s）。国证官网暂未公开多年历史 PE 下载，系统已自动按日落库累计（当前 %d 日）；下方已保留多周期价格分位参考。",
                    labelName, obsDate, pbNote, merged.size());
            return GlobalBenchmarkKlineRules.peSnapshotOnly(
                    val.peDynamic(), obsDate.toString(), indexCode, labelName,
                    CnindexValuationClient.SOURCE_CNINDEX, "国证官网（PE滚动）", note);
        }

        if (!merged.isEmpty()) {
            Map.Entry<LocalDate, BigDecimal> last = merged.lastEntry();
            String note = String.format(
                    "跟踪「%s」（国证官网 PE滚动，截至 %s）。国证官网历史序列尚在累计中（当前 %d 日），下方已保留多周期价格分位参考。",
                    labelName, last.getKey(), merged.size());
            return GlobalBenchmarkKlineRules.peSnapshotOnly(
                    last.getValue(), last.getKey().toString(), indexCode, labelName,
                    CnindexValuationClient.SOURCE_CNINDEX, "国证官网（PE滚动）", note);
        }

        return GlobalBenchmarkKlineRules.peUnavailable(
                "跟踪「" + labelName + "」，暂未获取到国证官网滚动 PE 数据，下方已保留多周期价格分位参考。");
    }

    private void persistCnindexSnapshotOncePerDay(
            String warehouseKey, CnindexValuationClient.IndexValuation val, LocalDate obsDate) {
        if (warehouseRepository == null) return;
        LocalDate prev = cnindexPersistedDate.get(warehouseKey);
        if (obsDate.equals(prev)) return;
        try {
            warehouseRepository.upsertValuations(List.of(new WarehouseRows.ValuationPoint(
                    warehouseKey,
                    obsDate,
                    val.peDynamic(),
                    val.pb(),
                    null,
                    null,
                    val.closePoint(),
                    "CNINDEX_PE_DYNAMIC_DAILY",
                    CnindexValuationClient.WAREHOUSE_SOURCE_CNINDEX,
                    LocalDateTime.now(SHANGHAI))));
            cnindexPersistedDate.put(warehouseKey, obsDate);
        } catch (Exception e) {
            log.debug("国证指数当日 PE 落库跳过 key={}: {}", warehouseKey, e.getMessage());
        }
    }

    private Map<String, CnindexValuationClient.IndexValuation> fetchCnindexCatalogCached() {
        if (cnindexValuationClient == null) return Map.of();
        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        CachedCnindexCatalog hit = cnindexCatalogCache;
        if (hit != null && Duration.between(hit.at(), now).toHours() < CATALOG_CACHE_HOURS) {
            return hit.byCode();
        }
        if (screenerCache != null && screenerCache.inCooldown(CnindexValuationClient.SOURCE_CNINDEX)) {
            return hit == null ? Map.of() : hit.byCode();
        }
        try {
            Map<String, CnindexValuationClient.IndexValuation> map = cnindexValuationClient.fetchCatalog();
            if (map != null && !map.isEmpty()) {
                cnindexCatalogCache = new CachedCnindexCatalog(map, now);
                return map;
            }
        } catch (MarketDataException.MarketDataRateLimitedException e) {
            if (screenerCache != null) {
                screenerCache.enterCooldown(CnindexValuationClient.SOURCE_CNINDEX);
            }
            log.warn("拉取国证指数官网全量目录触发冷却");
        } catch (Exception e) {
            log.debug("拉取国证指数官网全量目录跳过: {}", e.getMessage());
        }
        return hit == null ? Map.of() : hit.byCode();
    }

    // ------------------------------------------------------------------
    // 日经 225 官方日频 PER（当月即时同步 + 后台温和补齐近 10 年并持久化落库）
    // ------------------------------------------------------------------

    private PeValuationSummary resolveNikkeiPe(String displayIndexName, LocalDate today) {
        String labelName = (displayIndexName == null || displayIndexName.isBlank()) ? "东京日经225" : displayIndexName;
        TreeMap<LocalDate, BigDecimal> merged = new TreeMap<>();
        for (RollingPercentile.Point p : loadWarehousePePoints(
                NikkeiValuationClient.WAREHOUSE_KEY_N225,
                NikkeiValuationClient.WAREHOUSE_SOURCE_NIKKEI,
                today.minusYears(11))) {
            merged.put(p.date(), p.value());
        }

        // 若本地最新点缺失或滞后 >4 天，同步拉取当月（必要时补上月，仅 1~2 次请求）实现即时出数
        LocalDate lastDbDate = merged.isEmpty() ? null : merged.lastKey();
        boolean needLatest = lastDbDate == null || lastDbDate.isBefore(today.minusDays(4));
        if (needLatest && nikkeiValuationClient != null
                && (screenerCache == null || !screenerCache.inCooldown(NikkeiValuationClient.SOURCE_NIKKEI))) {
            LocalDateTime now = LocalDateTime.now(SHANGHAI);
            LocalDateTime lastCheck = nikkeiLatestCheckAt;
            if (lastCheck == null || Duration.between(lastCheck, now).toMinutes() >= NIKKEI_LATEST_CHECK_MINUTES) {
                nikkeiLatestCheckAt = now;
                fetchAndPersistNikkeiMonth(YearMonth.from(today), merged);
                if (merged.isEmpty() || merged.lastKey().isBefore(today.minusDays(10))) {
                    fetchAndPersistNikkeiMonth(YearMonth.from(today).minusMonths(1), merged);
                }
            }
        }

        List<RollingPercentile.Point> asc = toSortedPoints(merged);
        boolean full10Y = !asc.isEmpty()
                && asc.size() >= 180
                && !asc.get(0).date().isAfter(today.minusYears(10).plusDays(90));
        if (!full10Y && nikkeiValuationClient != null
                && (screenerCache == null || !screenerCache.inCooldown(NikkeiValuationClient.SOURCE_NIKKEI))) {
            triggerNikkeiHistoryBackfillAsync(today, merged.keySet());
        }

        if (asc.size() >= 20) {
            long spanDays = ChronoUnit.DAYS.between(asc.get(0).date(), asc.get(asc.size() - 1).date());
            if (spanDays >= 180) {
                String note = (!full10Y && nikkeiBackfillRunning.get())
                        ? "日经官网 10 年历史 PER 正在后台持续补齐中，稍后刷新可查看更长周期分位。"
                        : null;
                return GlobalBenchmarkKlineRules.buildPeValuation(
                        asc, NikkeiValuationClient.INDEX_CODE_N225, labelName,
                        NikkeiValuationClient.SOURCE_NIKKEI, "日经官网（指数权重口径）", "daily", note);
            }
        }

        if (!asc.isEmpty()) {
            RollingPercentile.Point latest = asc.get(asc.size() - 1);
            String note = nikkeiBackfillRunning.get()
                    ? "已接入日经官网官方日频 PER（指数权重口径，截至 " + latest.date()
                            + "），后台正在自动补齐近 10 年历史数据，稍后刷新即可查看近 1/3/5/10 年 PE 分位。"
                    : "已接入日经官网官方日频 PER（指数权重口径，截至 " + latest.date()
                            + "），当前历史样本不足半年，下方已保留多周期价格分位参考。";
            return GlobalBenchmarkKlineRules.peSnapshotOnly(
                    latest.value(), latest.date().toString(),
                    NikkeiValuationClient.INDEX_CODE_N225, labelName,
                    NikkeiValuationClient.SOURCE_NIKKEI, "日经官网（指数权重口径）", note);
        }

        return GlobalBenchmarkKlineRules.peUnavailable(
                "跟踪「" + labelName + "」，暂未获取到日经官网官方 PER 数据，下方已保留多周期价格分位参考。");
    }

    private void fetchAndPersistNikkeiMonth(YearMonth ym, Map<LocalDate, BigDecimal> target) {
        try {
            List<NikkeiValuationClient.DailyPer> rows = nikkeiValuationClient.fetchMonth(ym.getYear(), ym.getMonthValue());
            if (rows == null || rows.isEmpty()) return;
            LocalDateTime now = LocalDateTime.now(SHANGHAI);
            List<WarehouseRows.ValuationPoint> toSave = new ArrayList<>(rows.size());
            for (NikkeiValuationClient.DailyPer r : rows) {
                if (r == null || r.tradeDate() == null || r.indexWeightPer() == null || r.indexWeightPer().signum() <= 0) {
                    continue;
                }
                if (target != null) {
                    target.put(r.tradeDate(), r.indexWeightPer());
                }
                toSave.add(new WarehouseRows.ValuationPoint(
                        NikkeiValuationClient.WAREHOUSE_KEY_N225,
                        r.tradeDate(),
                        r.indexWeightPer(),
                        null,
                        null,
                        null,
                        null,
                        "NIKKEI_INDEX_WEIGHT_ROLLING_10Y",
                        NikkeiValuationClient.WAREHOUSE_SOURCE_NIKKEI,
                        now));
            }
            if (!toSave.isEmpty() && warehouseRepository != null) {
                try {
                    warehouseRepository.upsertValuations(toSave);
                } catch (Exception e) {
                    log.debug("日经 PER 落库跳过 ym={}: {}", ym, e.getMessage());
                }
            }
        } catch (MarketDataException.MarketDataRateLimitedException e) {
            if (screenerCache != null) {
                screenerCache.enterCooldown(NikkeiValuationClient.SOURCE_NIKKEI);
            }
            log.warn("拉取日经 225 官方 PER 触发冷却 ym={}", ym);
        } catch (Exception e) {
            log.debug("拉取日经 225 官方 PER 跳过 ym={}: {}", ym, e.getMessage());
        }
    }

    private void triggerNikkeiHistoryBackfillAsync(LocalDate today, Set<LocalDate> existingDates) {
        if (!nikkeiBackfillRunning.compareAndSet(false, true)) {
            return;
        }
        Map<YearMonth, Integer> monthCounts = new ConcurrentHashMap<>();
        for (LocalDate d : existingDates) {
            monthCounts.merge(YearMonth.from(d), 1, Integer::sum);
        }
        CompletableFuture.runAsync(() -> {
            try {
                YearMonth cur = YearMonth.from(today).minusMonths(1);
                YearMonth earliest = YearMonth.from(today.minusYears(10).minusMonths(3));
                int syncedMonths = 0;
                while (!cur.isBefore(earliest)) {
                    if (screenerCache != null && screenerCache.inCooldown(NikkeiValuationClient.SOURCE_NIKKEI)) {
                        break;
                    }
                    if (monthCounts.getOrDefault(cur, 0) < 10) {
                        fetchAndPersistNikkeiMonth(cur, null);
                        syncedMonths++;
                        Thread.sleep(150L);
                    }
                    cur = cur.minusMonths(1);
                }
                if (syncedMonths > 0) {
                    log.info("日经 225 官方 10 年历史 PER 后台补齐完成，本次拉取 {} 个月", syncedMonths);
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                log.debug("日经 225 官方历史 PER 后台补齐提前结束: {}", e.getMessage());
            } finally {
                nikkeiBackfillRunning.set(false);
            }
        });
    }

    private List<RollingPercentile.Point> loadWarehousePePoints(String instrumentKey, String source, LocalDate from) {
        if (warehouseRepository == null) return List.of();
        try {
            List<WarehouseRows.ValuationPoint> rows = warehouseRepository.valuationSeries(instrumentKey, source, from);
            if (rows == null || rows.isEmpty()) return List.of();
            List<RollingPercentile.Point> out = new ArrayList<>(rows.size());
            for (WarehouseRows.ValuationPoint r : rows) {
                if (r != null && r.tradeDate() != null && r.peTtm() != null && r.peTtm().signum() > 0) {
                    out.add(new RollingPercentile.Point(r.tradeDate(), r.peTtm()));
                }
            }
            return out;
        } catch (Exception e) {
            log.debug("读取本地 md_valuation_daily 失败 key={} source={}: {}", instrumentKey, source, e.getMessage());
            return List.of();
        }
    }

    private static List<RollingPercentile.Point> toSortedPoints(TreeMap<LocalDate, BigDecimal> map) {
        List<RollingPercentile.Point> out = new ArrayList<>(map.size());
        for (Map.Entry<LocalDate, BigDecimal> e : map.entrySet()) {
            out.add(new RollingPercentile.Point(e.getKey(), e.getValue()));
        }
        return out;
    }

    // ------------------------------------------------------------------
    // 池内指数核心取数（本地库优先 → 跨度不足 10 年时温和向同源补长并缓存）
    // ------------------------------------------------------------------

    private PeValuationSummary resolvePoolFund(IndexFundPool.Fund fund, LocalDate today) {
        List<RollingPercentile.Point> dbPoints = loadDbIndexPePoints(
                fund.indexCode(), fund.percentileMethod(), today.minusYears(11), today);

        String source = fund.valuationSource();
        String sourceLabel = sourceLabelOf(fund);

        if (coversFullTenYearsAndFresh(dbPoints, today)) {
            return GlobalBenchmarkKlineRules.buildPeValuation(
                    dbPoints,
                    fund.indexCode(),
                    fund.indexName(),
                    source,
                    sourceLabel,
                    detectFrequency(dbPoints),
                    null);
        }

        CachedLiveSeries live = null;
        if (IndexFundPool.SOURCE_CSINDEX.equals(source) && fund.hasCsindexCode()) {
            live = fetchLiveIndexSeriesCached(IndexFundPool.SOURCE_CSINDEX, fund.csindexCode(), sourceLabel);
        } else if (IndexFundPool.SOURCE_DANJUAN.equals(source)
                && fund.danjuanCode() != null && !fund.danjuanCode().isBlank()) {
            live = fetchLiveIndexSeriesCached(IndexFundPool.SOURCE_DANJUAN, fund.danjuanCode(), sourceLabel);
        }

        if (live != null && live.ok() && live.points().size() >= 2
                && preferLiveOverDb(live.points(), dbPoints)) {
            return GlobalBenchmarkKlineRules.buildPeValuation(
                    live.points(),
                    fund.indexCode(),
                    fund.indexName(),
                    live.source(),
                    live.sourceLabel(),
                    live.frequency(),
                    null);
        }

        if (dbPoints.size() >= 2) {
            return GlobalBenchmarkKlineRules.buildPeValuation(
                    dbPoints,
                    fund.indexCode(),
                    fund.indexName(),
                    source,
                    sourceLabel,
                    detectFrequency(dbPoints),
                    null);
        }

        if (dbPoints.size() == 1) {
            RollingPercentile.Point p = dbPoints.get(0);
            return GlobalBenchmarkKlineRules.peSnapshotOnly(
                    p.value(), p.date().toString(),
                    fund.indexCode(), fund.indexName(),
                    source, sourceLabel,
                    "本地仅有单日 PE 估值记录，暂无法计算多周期 PE 分位。");
        }

        return GlobalBenchmarkKlineRules.peUnavailable(
                "暂未获取到跟踪指数「" + fund.indexName() + "」的历史 PE 数据，下方已保留多周期价格分位参考。");
    }

    // ------------------------------------------------------------------
    // ETF 跟踪标的解析 & 名称匹配工具
    // ------------------------------------------------------------------

    private CachedTargetInfo resolveEtfTrackingTarget(String etfCode) {
        if (etfCode == null || etfCode.isBlank()) return null;
        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        CachedTargetInfo hit = etfTargetCache.get(etfCode);
        if (hit != null && Duration.between(hit.at(), now).toHours() < 12) {
            return hit;
        }

        // 1) 优先读本地 etf_product_profile（零外呼）
        if (etfObservationStore != null) {
            try {
                Optional<String> storedTarget = etfObservationStore.findTargetName(etfCode);
                if (storedTarget.isPresent() && !storedTarget.get().isBlank()) {
                    CachedTargetInfo info = new CachedTargetInfo(storedTarget.get().trim(), null, now);
                    cacheTarget(etfCode, info);
                    return info;
                }
            } catch (Exception e) {
                log.debug("读取本地 etf_product_profile 跳过 code={}: {}", etfCode, e.getMessage());
            }
        }

        // 2) 回退天天基金档案（FundProfileClient 内置 12h 缓存）
        if (fundProfileClient != null) {
            try {
                FundProfileClient.Result res = fundProfileClient.fetch(etfCode);
                FactsSnapshot.FundProfile profile = res == null ? null : res.profile();
                if (profile != null) {
                    CachedTargetInfo info = new CachedTargetInfo(
                            profile.trackingTarget(), profile.fundType(), now);
                    cacheTarget(etfCode, info);
                    return info;
                }
            } catch (Exception e) {
                log.debug("拉取基金档案跟踪标的跳过 code={}: {}", etfCode, e.getMessage());
            }
        }
        return null;
    }

    private void cacheTarget(String etfCode, CachedTargetInfo info) {
        if (etfTargetCache.size() >= LIVE_CACHE_MAX) {
            etfTargetCache.clear();
        }
        etfTargetCache.put(etfCode, info);
    }

    IndexFundPool.Fund matchPoolByTrackingTarget(String target) {
        if (target == null || target.isBlank()) return null;
        String key = OffPoolIndexClient.cleanIndexName(target);
        if (key.isEmpty()) return null;

        List<IndexFundPool.Fund> exact = indexFundPool.funds().stream()
                .filter(f -> key.equals(OffPoolIndexClient.cleanIndexName(f.tracking()))
                        || key.equals(OffPoolIndexClient.cleanIndexName(f.indexName())))
                .toList();
        if (exact.size() == 1) {
            return exact.get(0);
        }

        // 国证 / 中华交易服务等非中证同主题指数绝不混同冒充池内中证指数
        String compact = target.replaceAll("\\s+", "");
        if (compact.startsWith("国证") || compact.startsWith("中华交易服务")) {
            return null;
        }

        String canonical = OffPoolIndexClient.canonicalIndexKey(target);
        if (canonical.isEmpty()) return null;

        String aliased = TRACKING_ALIAS_TO_POOL.get(canonical);
        if (aliased != null) {
            IndexFundPool.Fund f = indexFundPool.byIndexCode(aliased);
            if (f != null) return f;
        }

        List<IndexFundPool.Fund> canonicalMatches = indexFundPool.funds().stream()
                .filter(f -> canonical.equals(OffPoolIndexClient.canonicalIndexKey(f.tracking()))
                        || canonical.equals(OffPoolIndexClient.canonicalIndexKey(f.indexName())))
                .toList();
        return canonicalMatches.size() == 1 ? canonicalMatches.get(0) : null;
    }

    static boolean isCsindexEligibleTarget(String target) {
        if (target == null || target.isBlank()) return false;
        String s = target.replaceAll("\\s+", "");
        if (s.startsWith("国证") || s.startsWith("中华交易服务") || s.startsWith("标普")
                || s.startsWith("标准普尔") || s.startsWith("纳斯达克") || s.startsWith("道琼斯")
                || s.startsWith("东京") || s.startsWith("日经") || s.startsWith("富时")
                || s.startsWith("恒生") || s.startsWith("德国") || s.startsWith("法国")
                || s.startsWith("中债") || s.startsWith("大商所")
                || s.toUpperCase(Locale.ROOT).startsWith("MSCI")
                || s.toUpperCase(Locale.ROOT).startsWith("NASDAQ")) {
            return false;
        }
        return s.contains("中证") || s.contains("上证") || s.contains("沪深") || s.contains("科创")
                || s.startsWith("细分") || "有色金属".equals(s);
    }

    private CsindexMatch searchCsindexByNameCached(String trackingTarget) {
        if (offPoolIndexClient == null) return null;
        String key = OffPoolIndexClient.cleanIndexName(trackingTarget);
        if (key.isEmpty()) return null;

        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        CachedCsindexLookup hit = csindexNameCache.get(key);
        if (hit != null && Duration.between(hit.at(), now).toHours() < NAME_CACHE_HOURS) {
            return hit.match();
        }
        if (screenerCache != null && screenerCache.inCooldown(IndexFundPool.SOURCE_CSINDEX)) {
            return hit == null ? null : hit.match();
        }
        try {
            CsindexMatch match = offPoolIndexClient.searchCsindexByName(trackingTarget).orElse(null);
            if (csindexNameCache.size() >= LIVE_CACHE_MAX) {
                csindexNameCache.clear();
            }
            csindexNameCache.put(key, new CachedCsindexLookup(match, now));
            return match;
        } catch (MarketDataException.MarketDataRateLimitedException e) {
            if (screenerCache != null) {
                screenerCache.enterCooldown(IndexFundPool.SOURCE_CSINDEX);
            }
            return hit == null ? null : hit.match();
        } catch (Exception e) {
            log.debug("中证名称检索跳过 target={}: {}", trackingTarget, e.getMessage());
            return null;
        }
    }

    private DanjuanCatalogEntry matchDanjuanCatalogByName(String trackingTarget) {
        List<DanjuanCatalogEntry> catalog = fetchDanjuanCatalogCached();
        if (catalog.isEmpty()) return null;

        String cleanTarget = OffPoolIndexClient.cleanIndexName(trackingTarget);
        String canonTarget = OffPoolIndexClient.canonicalIndexKey(trackingTarget);
        if (cleanTarget.isEmpty()) return null;

        // 1) 精确匹配
        for (DanjuanCatalogEntry e : catalog) {
            if (cleanTarget.equalsIgnoreCase(OffPoolIndexClient.cleanIndexName(e.name()))) {
                return e;
            }
        }
        // 2) 规范名唯一匹配（仅在非国证或蛋卷本身即为国证项时允许）
        boolean targetIsGuozheng = trackingTarget.replaceAll("\\s+", "").startsWith("国证");
        List<DanjuanCatalogEntry> matches = catalog.stream()
                .filter(e -> {
                    boolean entryIsGuozheng = e.name().startsWith("国证");
                    if (targetIsGuozheng != entryIsGuozheng) return false;
                    return !canonTarget.isEmpty()
                            && canonTarget.equals(OffPoolIndexClient.canonicalIndexKey(e.name()));
                })
                .toList();
        return matches.size() == 1 ? matches.get(0) : null;
    }

    private List<DanjuanCatalogEntry> fetchDanjuanCatalogCached() {
        if (offPoolIndexClient == null) return List.of();
        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        CachedDanjuanCatalog hit = danjuanCatalogCache;
        if (hit != null && Duration.between(hit.at(), now).toHours() < CATALOG_CACHE_HOURS) {
            return hit.entries();
        }
        if (screenerCache != null && screenerCache.inCooldown(IndexFundPool.SOURCE_DANJUAN)) {
            return hit == null ? List.of() : hit.entries();
        }
        try {
            List<DanjuanCatalogEntry> entries = offPoolIndexClient.fetchDanjuanCatalog();
            if (entries != null && !entries.isEmpty()) {
                danjuanCatalogCache = new CachedDanjuanCatalog(List.copyOf(entries), now);
                return entries;
            }
        } catch (MarketDataException.MarketDataRateLimitedException e) {
            if (screenerCache != null) {
                screenerCache.enterCooldown(IndexFundPool.SOURCE_DANJUAN);
            }
        } catch (Exception e) {
            log.debug("拉取蛋卷全量目录跳过: {}", e.getMessage());
        }
        return hit == null ? List.of() : hit.entries();
    }

    private List<RollingPercentile.Point> loadDbIndexPePoints(
            String indexCode, String method, LocalDate from, LocalDate to) {
        if (valuationHistoryService == null || indexCode == null || method == null) {
            return List.of();
        }
        try {
            List<MarketValuationHistory> rows = valuationHistoryService.historyBetween(indexCode, method, from, to);
            if (rows == null || rows.isEmpty()) return List.of();
            List<RollingPercentile.Point> out = new ArrayList<>(rows.size());
            for (MarketValuationHistory r : rows) {
                if (r != null && r.getTradeDate() != null
                        && r.getPeTtm() != null && r.getPeTtm().signum() > 0) {
                    out.add(new RollingPercentile.Point(r.getTradeDate(), r.getPeTtm()));
                }
            }
            return out;
        } catch (Exception e) {
            log.debug("读取本地 market_valuation_history 失败 index={} method={}: {}",
                    indexCode, method, e.getMessage());
            return List.of();
        }
    }

    private CachedLiveSeries fetchLiveIndexSeriesCached(
            String source, String sourceCode, String sourceLabel) {
        if (offPoolIndexClient == null) return null;
        String cacheKey = source + ":" + sourceCode;
        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        CachedLiveSeries hit = liveSeriesCache.get(cacheKey);
        if (hit != null) {
            long ttl = hit.ok() ? LIVE_CACHE_OK_MINUTES : LIVE_CACHE_FAIL_MINUTES;
            if (Duration.between(hit.at(), now).toMinutes() < ttl) {
                return hit;
            }
        }
        if (screenerCache != null && screenerCache.inCooldown(source)) {
            return hit;
        }
        try {
            OffPoolIndexClient.Result res;
            String freq;
            if (IndexFundPool.SOURCE_CSINDEX.equals(source)) {
                res = offPoolIndexClient.fetch(new OffPoolIndexResolver.Route(
                        OffPoolIndexResolver.Source.CSINDEX, sourceCode, "中证口径"));
                freq = "daily";
            } else if (IndexFundPool.SOURCE_DANJUAN.equals(source)) {
                res = offPoolIndexClient.fetchDanjuanHistory(sourceCode);
                freq = "weekly";
            } else {
                return null;
            }
            CachedLiveSeries entry;
            if (res != null && res.ok() && res.hasHistory()) {
                entry = new CachedLiveSeries(
                        List.copyOf(res.points()), source, sourceLabel, freq, now, true);
            } else {
                entry = new CachedLiveSeries(List.of(), source, sourceLabel, freq, now, false);
            }
            if (liveSeriesCache.size() >= LIVE_CACHE_MAX) {
                liveSeriesCache.clear();
            }
            liveSeriesCache.put(cacheKey, entry);
            return entry;
        } catch (MarketDataException.MarketDataRateLimitedException e) {
            if (screenerCache != null) {
                screenerCache.enterCooldown(source);
            }
            log.warn("拉取历史 PE 触发冷却 source={} code={}", source, sourceCode);
            return hit;
        } catch (Exception e) {
            log.debug("拉取历史 PE 失败 source={} code={}: {}", source, sourceCode, e.getMessage());
            CachedLiveSeries fail = new CachedLiveSeries(List.of(), source, sourceLabel, "daily", now, false);
            if (liveSeriesCache.size() < LIVE_CACHE_MAX) {
                liveSeriesCache.put(cacheKey, fail);
            }
            return fail;
        }
    }

    static boolean coversFullTenYearsAndFresh(List<RollingPercentile.Point> asc, LocalDate today) {
        if (asc == null || asc.size() < 180) return false;
        LocalDate first = asc.get(0).date();
        LocalDate last = asc.get(asc.size() - 1).date();
        if (first == null || last == null) return false;
        boolean full10Y = !first.isAfter(last.minusYears(10).plusDays(FULL_10Y_BUFFER_DAYS));
        boolean fresh = !last.isBefore(today.minusDays(7));
        return full10Y && fresh;
    }

    static boolean preferLiveOverDb(
            List<RollingPercentile.Point> liveAsc, List<RollingPercentile.Point> dbAsc) {
        if (liveAsc == null || liveAsc.size() < 2) return false;
        if (dbAsc == null || dbAsc.size() < 2) return true;
        long liveSpan = ChronoUnit.DAYS.between(liveAsc.get(0).date(), liveAsc.get(liveAsc.size() - 1).date());
        long dbSpan = ChronoUnit.DAYS.between(dbAsc.get(0).date(), dbAsc.get(dbAsc.size() - 1).date());
        if (liveSpan > dbSpan + 90) return true;
        LocalDate liveLast = liveAsc.get(liveAsc.size() - 1).date();
        LocalDate dbLast = dbAsc.get(dbAsc.size() - 1).date();
        return liveSpan >= dbSpan - 30 && liveLast.isAfter(dbLast);
    }

    static String detectFrequency(List<RollingPercentile.Point> asc) {
        if (asc == null || asc.size() < 3) return "daily";
        long spanDays = ChronoUnit.DAYS.between(asc.get(0).date(), asc.get(asc.size() - 1).date());
        double avgGap = spanDays / (double) (asc.size() - 1);
        return avgGap >= 4.5 ? "weekly" : "daily";
    }

    private static boolean isNonEquityName(String name) {
        if (name == null || name.isBlank()) return false;
        return name.matches(".*(?:黄金|金价|上海金|Au99|商品|豆粕|有色期货|能化期货|国债|政金债|城投债|信用债|可转债|货币|短融|REIT).*")
                && !name.matches(".*(?:黄金股|黄金产业|金矿).*");
    }

    private static boolean isNonEquityFundType(String fundType) {
        return fundType != null && fundType.matches(".*(?:固收|债券|货币|商品|黄金|REIT).*");
    }

    private static String sourceLabelOf(IndexFundPool.Fund fund) {
        if (IndexFundPool.SOURCE_CSINDEX.equals(fund.valuationSource())) {
            return "中证官网（中证口径）";
        }
        if (IndexFundPool.SOURCE_DANJUAN.equals(fund.valuationSource())) {
            return "蛋卷（蛋卷口径）";
        }
        return fund.valuationSource() == null ? "估值源" : fund.valuationSource();
    }

    private static String normalizeTrackingIndex(String stored) {
        if (stored == null || stored.isBlank()) return null;
        String value = stored.strip().toUpperCase(Locale.ROOT);
        String prefix = InstrumentCode.INDEX + ":";
        if (value.startsWith(prefix)) {
            value = value.substring(prefix.length()).strip();
        }
        return value.isEmpty() ? null : value;
    }

    // ------------------------------------------------------------------
    // PB / PB分位 / ROE 与行业估值主锚补齐（严守同源纪律，绝不混源、绝不造假 0）
    // ------------------------------------------------------------------

    record StockRoePick(BigDecimal roe, String sourceLabel, LocalDate reportDate) {}

    private PeValuationSummary enrichStockValuation(
            PeValuationSummary base,
            InstrumentCode instrument,
            @Nullable WarehouseRows.Instrument meta,
            @Nullable MarketDataClient.EtfQuote liveQuote,
            List<WarehouseRows.ValuationPoint> rows,
            LocalDate today) {
        String displayName = firstNonBlank(
                liveQuote == null ? null : liveQuote.name(),
                meta == null ? null : meta.name());
        ValuationAnchorRules.Anchor anchor = ValuationAnchorRules.classifyForInstrument(
                instrument, null, meta, displayName, null);
        if (ValuationAnchorRules.ANCHOR_NON_EQUITY.equals(anchor.code())) {
            return base.withPbRoeAndAnchor(
                    anchor.code(), anchor.label(), anchor.note(),
                    null, null, null, null, null, List.of(),
                    null, null, null,
                    null, null, null);
        }

        List<RollingPercentile.Point> pbPoints = new ArrayList<>();
        if (rows != null) {
            for (WarehouseRows.ValuationPoint r : rows) {
                if (r != null && r.tradeDate() != null && r.pbMrq() != null
                        && r.pbMrq().signum() > 0 && r.pbMrq().compareTo(OffPoolIndexClient.PB_MAX) <= 0) {
                    pbPoints.add(new RollingPercentile.Point(r.tradeDate(), r.pbMrq()));
                }
            }
        }

        BigDecimal currentPb = null;
        String pbAsOfDate = null;
        BigDecimal pbPercentile = null;
        String pbPercentileLabel = null;
        String pbSourceLabel = null;
        List<GlobalBenchmarkKlineDTO.PeHorizonWindow> pbWindows = List.of();

        if (pbPoints.size() >= 2) {
            pbWindows = GlobalBenchmarkKlineRules.buildHorizonWindows(pbPoints, detectFrequency(pbPoints));
            RollingPercentile.Point lastPb = pbPoints.get(pbPoints.size() - 1);
            currentPb = lastPb.value().setScale(2, RoundingMode.HALF_UP);
            pbAsOfDate = lastPb.date().toString();
            GlobalBenchmarkKlineDTO.PeHorizonWindow anchorPbWin = ValuationAnchorRules.pickAnchorWindow(pbWindows);
            if (anchorPbWin != null && anchorPbWin.percentile() != null) {
                pbPercentile = anchorPbWin.percentile();
                pbPercentileLabel = ValuationAnchorRules.windowPercentileLabel(anchorPbWin);
            }
            pbSourceLabel = "东财估值分析（本地数仓）";
        } else if (pbPoints.size() == 1) {
            RollingPercentile.Point only = pbPoints.get(0);
            currentPb = only.value().setScale(2, RoundingMode.HALF_UP);
            pbAsOfDate = only.date().toString();
            pbSourceLabel = "东财估值分析";
        } else if (liveQuote != null && liveQuote.pb() != null && liveQuote.pb().signum() > 0
                && liveQuote.pb().compareTo(OffPoolIndexClient.PB_MAX) <= 0) {
            currentPb = liveQuote.pb().setScale(2, RoundingMode.HALF_UP);
            pbAsOfDate = liveQuote.quoteTime() != null
                    ? liveQuote.quoteTime().toLocalDate().toString()
                    : today.toString();
            pbSourceLabel = "腾讯实时行情";
        } else if (instrument.rawCode() != null && instrument.rawCode().trim().matches("\\d{6}")) {
            Map<String, CachedPbQuote> pbMap = fetchTencentPbMapCached(List.of(instrument.rawCode().trim()), today);
            CachedPbQuote q = pbMap.get(instrument.rawCode().trim());
            if (q != null && q.pb() != null) {
                currentPb = q.pb().setScale(2, RoundingMode.HALF_UP);
                pbAsOfDate = (q.asOfDate() == null ? today : q.asOfDate()).toString();
                pbSourceLabel = "腾讯实时行情";
            }
        }

        BigDecimal currentRoe = null;
        String roeSourceLabel = null;
        String roeReportDate = null;
        String bareCode = instrument.rawCode() == null ? "" : instrument.rawCode().trim();
        if (warehouseRepository != null && !bareCode.isEmpty()) {
            try {
                List<WarehouseRows.FinancialReport> reports =
                        warehouseRepository.financialsAvailableAsOf(bareCode, today, 8);
                StockRoePick pick = selectStockRoe(reports);
                if (pick != null) {
                    currentRoe = pick.roe();
                    roeSourceLabel = pick.sourceLabel();
                    roeReportDate = pick.reportDate().toString();
                }
            } catch (Exception e) {
                log.debug("读取本地个股财报 ROE 跳过 code={}: {}", bareCode, e.getMessage());
            }
        }
        // 未入仓 A 股个股按需单次调用抗封禁 RPT_LICO_FN_CPD 补齐官方 ROE（带 12h 缓存与冷却保护）
        if (currentRoe == null && bareCode.matches("\\d{6}")) {
            StockRoePick onDemand = resolveSingleStockRoeOnDemand(bareCode, today);
            if (onDemand != null) {
                currentRoe = onDemand.roe();
                roeSourceLabel = onDemand.sourceLabel();
                roeReportDate = onDemand.reportDate().toString();
            }
        }

        GlobalBenchmarkKlineDTO.PeHorizonWindow peAnchorWin = ValuationAnchorRules.pickAnchorWindow(base.windows());
        BigDecimal pePct = peAnchorWin == null ? null : peAnchorWin.percentile();
        ValuationAnchorRules.CrossSignal signal = ValuationAnchorRules.evaluateCrossSignal(
                anchor.code(), base.available(), pePct, currentPb, pbPercentile, currentRoe);

        return base.withPbRoeAndAnchor(
                anchor.code(), anchor.label(), anchor.note(),
                currentPb, pbAsOfDate, pbPercentile, pbPercentileLabel, pbSourceLabel, pbWindows,
                currentRoe, roeSourceLabel, roeReportDate,
                signal == null ? null : signal.code(),
                signal == null ? null : signal.label(),
                signal == null ? null : signal.note());
    }

    /**
     * 从按报告期倒序排列的本地个股财报中选择最不易季节性失真的 ROE 口径：
     * 优先年报；次选三季报/中报年化；若最新仅为一季报且 15 个月内存在年报，优先采用完整年报 ROE。
     */
    @Nullable
    static StockRoePick selectStockRoe(@Nullable List<WarehouseRows.FinancialReport> reportsDesc) {
        if (reportsDesc == null || reportsDesc.isEmpty()) return null;
        List<WarehouseRows.FinancialReport> valid = new ArrayList<>();
        for (WarehouseRows.FinancialReport r : reportsDesc) {
            if (r != null && r.reportDate() != null && r.roe() != null) {
                valid.add(r);
            }
        }
        if (valid.isEmpty()) return null;
        WarehouseRows.FinancialReport latest = valid.get(0);
        int month = latest.reportDate().getMonthValue();
        if (month == 12) {
            return new StockRoePick(latest.roe().setScale(2, RoundingMode.HALF_UP),
                    "东财财报(年报)", latest.reportDate());
        }
        if (month == 9) {
            BigDecimal ann = latest.roe().multiply(BigDecimal.valueOf(4))
                    .divide(BigDecimal.valueOf(3), 2, RoundingMode.HALF_UP);
            return new StockRoePick(ann, "东财财报(三季报年化)", latest.reportDate());
        }
        if (month == 6) {
            BigDecimal ann = latest.roe().multiply(BigDecimal.valueOf(2))
                    .setScale(2, RoundingMode.HALF_UP);
            return new StockRoePick(ann, "东财财报(中报年化)", latest.reportDate());
        }
        if (month == 3) {
            for (WarehouseRows.FinancialReport r : valid) {
                if (r.reportDate().getMonthValue() == 12
                        && ChronoUnit.MONTHS.between(r.reportDate(), latest.reportDate()) <= 15) {
                    return new StockRoePick(r.roe().setScale(2, RoundingMode.HALF_UP),
                            "东财财报(年报)", r.reportDate());
                }
            }
            BigDecimal ann = latest.roe().multiply(BigDecimal.valueOf(4))
                    .setScale(2, RoundingMode.HALF_UP);
            return new StockRoePick(ann, "东财财报(一季报年化)", latest.reportDate());
        }
        return new StockRoePick(latest.roe().setScale(2, RoundingMode.HALF_UP),
                "东财财报", latest.reportDate());
    }

    private PeValuationSummary enrichIndexOrEtfValuation(
            PeValuationSummary base,
            InstrumentCode instrument,
            @Nullable MarketQuotesEtfCatalog.Entry catalogEntry,
            @Nullable WarehouseRows.Instrument meta,
            @Nullable MarketDataClient.EtfQuote liveQuote,
            LocalDate today) {
        String displayName = firstNonBlank(
                liveQuote == null ? null : liveQuote.name(),
                catalogEntry == null ? null : catalogEntry.name(),
                meta == null ? null : meta.name());
        ValuationAnchorRules.Anchor anchor = ValuationAnchorRules.classifyForInstrument(
                instrument, catalogEntry, meta, displayName, base.targetIndexName());
        if (ValuationAnchorRules.ANCHOR_NON_EQUITY.equals(anchor.code())) {
            return base.withPbRoeAndAnchor(
                    anchor.code(), anchor.label(), anchor.note(),
                    null, null, null, null, null, List.of(),
                    null, null, null,
                    null, null, null);
        }

        Set<String> candidateCodes = new LinkedHashSet<>();
        addNonBlankUpper(candidateCodes, base.targetIndexCode());
        if (catalogEntry != null) {
            addNonBlankUpper(candidateCodes, catalogEntry.peIndexCode());
        }
        if (meta != null) {
            addNonBlankUpper(candidateCodes, normalizeTrackingIndex(meta.trackingIndexCode()));
        }
        if (instrument.isIndex()) {
            addNonBlankUpper(candidateCodes, instrument.rawCode());
        }
        if (instrument.isEtf()) {
            IndexFundPool.Fund poolFund = indexFundPool.byEtfCode(instrument.rawCode());
            if (poolFund != null) {
                addNonBlankUpper(candidateCodes, poolFund.indexCode());
                addNonBlankUpper(candidateCodes, poolFund.danjuanCode());
                addNonBlankUpper(candidateCodes, poolFund.csindexCode());
            }
        }

        boolean isCnindex = CnindexValuationClient.SOURCE_CNINDEX.equals(base.source())
                || (catalogEntry != null && MarketQuotesEtfCatalog.PE_CNINDEX.equals(catalogEntry.peSource()));

        String etfCode = instrument.isEtf() ? instrument.rawCode() : null;
        return applyIndexPbRoeAndAnchor(base, anchor, candidateCodes, isCnindex, etfCode, today);
    }

    private PeValuationSummary enrichGlobalValuation(PeValuationSummary base, String symbol) {
        ValuationAnchorRules.Anchor anchor = ValuationAnchorRules.classifyForGlobalSymbol(symbol);
        if (ValuationAnchorRules.ANCHOR_NON_EQUITY.equals(anchor.code())) {
            return base.withPbRoeAndAnchor(
                    anchor.code(), anchor.label(), anchor.note(),
                    null, null, null, null, null, List.of(),
                    null, null, null,
                    null, null, null);
        }
        Set<String> candidateCodes = new LinkedHashSet<>();
        addNonBlankUpper(candidateCodes, base.targetIndexCode());
        String poolCode = GLOBAL_TO_POOL_INDEX.get(symbol);
        addNonBlankUpper(candidateCodes, poolCode);
        if ("hkHSI".equals(symbol)) {
            candidateCodes.add("HKHSI");
        }
        return applyIndexPbRoeAndAnchor(base, anchor, candidateCodes, false, null, LocalDate.now(SHANGHAI));
    }

    private PeValuationSummary applyIndexPbRoeAndAnchor(
            PeValuationSummary base,
            ValuationAnchorRules.Anchor anchor,
            Set<String> candidateCodes,
            boolean isCnindex,
            @Nullable String etfCode,
            LocalDate today) {
        BigDecimal currentPb = null;
        String pbAsOfDate = null;
        BigDecimal pbPercentile = null;
        String pbPercentileLabel = null;
        String pbSourceLabel = null;
        List<GlobalBenchmarkKlineDTO.PeHorizonWindow> pbWindows = List.of();
        BigDecimal currentRoe = null;
        String roeSourceLabel = null;
        String roeReportDate = null;

        // 1) 蛋卷 63 核心指数全量缓存匹配（单次 6h 缓存零额外外呼；命中后可按需缓存拉取 10 年周频 PB 历史）
        DanjuanCatalogEntry dj = matchDanjuanCatalogByCode(candidateCodes);
        if (dj != null) {
            CachedLiveSeries pbHist = fetchDanjuanPbHistoryCached(dj.indexCode());
            if (pbHist != null && pbHist.ok() && pbHist.points().size() >= 2) {
                pbWindows = GlobalBenchmarkKlineRules.buildHorizonWindows(pbHist.points(), "weekly");
                RollingPercentile.Point lastPb = pbHist.points().get(pbHist.points().size() - 1);
                currentPb = lastPb.value().setScale(2, RoundingMode.HALF_UP);
                pbAsOfDate = lastPb.date().toString();
                GlobalBenchmarkKlineDTO.PeHorizonWindow anchorPbWin = ValuationAnchorRules.pickAnchorWindow(pbWindows);
                if (anchorPbWin != null && anchorPbWin.percentile() != null) {
                    pbPercentile = anchorPbWin.percentile();
                    pbPercentileLabel = ValuationAnchorRules.windowPercentileLabel(anchorPbWin);
                    pbSourceLabel = "蛋卷估值（周频历史）";
                } else if (dj.pbPercentile() != null) {
                    pbPercentile = dj.pbPercentile().setScale(1, RoundingMode.HALF_UP);
                    pbPercentileLabel = "蛋卷历史分位";
                    pbSourceLabel = "蛋卷估值";
                } else {
                    pbSourceLabel = "蛋卷估值";
                }
            } else if (dj.pb() != null && dj.pb().signum() > 0) {
                currentPb = dj.pb().setScale(2, RoundingMode.HALF_UP);
                pbAsOfDate = dj.asOfDate() == null ? null : dj.asOfDate().toString();
                if (dj.pbPercentile() != null) {
                    pbPercentile = dj.pbPercentile().setScale(1, RoundingMode.HALF_UP);
                    pbPercentileLabel = "蛋卷历史分位";
                }
                pbSourceLabel = "蛋卷估值";
            }
            if (dj.roe() != null) {
                currentRoe = dj.roe().setScale(2, RoundingMode.HALF_UP);
                roeSourceLabel = "蛋卷估值";
                roeReportDate = dj.asOfDate() == null ? null : dj.asOfDate().toString();
            }
        }

        // 2) 国证指数官网 PB（含已落库按日累计历史）
        if (currentPb == null && isCnindex) {
            String cniCode = firstSixCharCode(candidateCodes);
            if (cniCode != null) {
                Map<String, CnindexValuationClient.IndexValuation> cniMap = fetchCnindexCatalogCached();
                CnindexValuationClient.IndexValuation val = cniMap.get(cniCode);
                TreeMap<LocalDate, BigDecimal> mergedPb = new TreeMap<>();
                for (RollingPercentile.Point p : loadWarehousePbPoints(
                        "INDEX:CNI" + cniCode, CnindexValuationClient.WAREHOUSE_SOURCE_CNINDEX, today.minusYears(11))) {
                    mergedPb.put(p.date(), p.value());
                }
                if (val != null && val.pb() != null && val.pb().signum() > 0
                        && val.pb().compareTo(OffPoolIndexClient.PB_MAX) <= 0) {
                    LocalDate obsDate = val.tradeDate() != null ? val.tradeDate() : today;
                    mergedPb.put(obsDate, val.pb());
                }
                if (mergedPb.size() >= 20) {
                    List<RollingPercentile.Point> asc = toSortedPoints(mergedPb);
                    long spanDays = ChronoUnit.DAYS.between(asc.get(0).date(), asc.get(asc.size() - 1).date());
                    if (spanDays >= 180) {
                        pbWindows = GlobalBenchmarkKlineRules.buildHorizonWindows(asc, "daily");
                        GlobalBenchmarkKlineDTO.PeHorizonWindow anchorPbWin =
                                ValuationAnchorRules.pickAnchorWindow(pbWindows);
                        if (anchorPbWin != null && anchorPbWin.percentile() != null) {
                            pbPercentile = anchorPbWin.percentile();
                            pbPercentileLabel = ValuationAnchorRules.windowPercentileLabel(anchorPbWin);
                        }
                    }
                }
                if (!mergedPb.isEmpty()) {
                    Map.Entry<LocalDate, BigDecimal> last = mergedPb.lastEntry();
                    currentPb = last.getValue().setScale(2, RoundingMode.HALF_UP);
                    pbAsOfDate = last.getKey().toString();
                    pbSourceLabel = pbPercentile != null ? "国证官网（累计历史）" : "国证官网";
                }
            }
        }

        // 3) 蛋卷未覆盖 ROE 时，零外呼回退本地成分股加权 ROE（来自 md_index_constituent + md_financial_report）
        if (currentRoe == null && etfResearch != null && !candidateCodes.isEmpty()) {
            try {
                List<String> queryKeys = new ArrayList<>(candidateCodes);
                Map<String, EtfResearch.Earnings> earningsMap = etfResearch.earnings(queryKeys, today);
                if (earningsMap != null) {
                    for (String k : queryKeys) {
                        EtfResearch.Earnings ea = earningsMap.get(k);
                        if (ea != null && ea.weightedRoe() != null) {
                            currentRoe = ea.weightedRoe().setScale(2, RoundingMode.HALF_UP);
                            roeReportDate = ea.reportDate() == null ? null : ea.reportDate().toString();
                            roeSourceLabel = ea.roeSampleWeight() != null
                                    ? String.format(Locale.ROOT, "成分股加权(覆盖%.0f%%)", ea.roeSampleWeight().doubleValue())
                                    : "成分股加权ROE";
                            break;
                        }
                    }
                }
            } catch (Exception e) {
                log.debug("读取本地成分股加权 ROE 跳过 codes={}: {}", candidateCodes, e.getMessage());
            }
        }

        // 4) 官方前十大 A 股成分股真实加权补齐（覆盖全部蛋卷未收录的中证/国证强周期、金融、消费与科技行业 ETF）
        if ((currentPb == null || currentRoe == null) && isEligibleForConstituentFallback(candidateCodes)) {
            String indexSixCode = firstSixCharCode(candidateCodes);
            if (indexSixCode != null) {
                List<ConstituentWeight> constituents = fetchIndexTopConstituentsCached(indexSixCode, isCnindex);
                if (hasSufficientAshareConstituents(constituents)) {
                    if (currentPb == null) {
                        ConstituentPbOutcome pbOut = resolveConstituentWeightedPb(constituents, today);
                        if (pbOut != null) {
                            currentPb = pbOut.currentPb();
                            pbAsOfDate = pbOut.asOfDate();
                            pbPercentile = pbOut.percentile();
                            pbPercentileLabel = pbOut.percentileLabel();
                            pbSourceLabel = pbOut.sourceLabel();
                            pbWindows = pbOut.windows();
                        }
                    }
                    if (currentRoe == null) {
                        WeightedRoeEstimate roeEst = resolveConstituentWeightedRoe(constituents, today);
                        if (roeEst != null) {
                            currentRoe = roeEst.roe();
                            roeReportDate = roeEst.latestReportDate() == null ? null : roeEst.latestReportDate().toString();
                            roeSourceLabel = String.format(Locale.ROOT,
                                    "前%d大成分加权(覆盖%.0f%%)",
                                    constituents.size(), roeEst.coveredWeightPct().doubleValue());
                        }
                    }
                }
            }
        }

        // 5) 通用基金前十大股票持仓兜底（覆盖港股通/恒生红利/恒生医疗/创新药及任意非中证非国证场内 ETF，如 513920）
        if ((currentPb == null || currentRoe == null) && etfCode != null && etfCode.trim().matches("\\d{6}")) {
            List<ConstituentWeight> fundHoldings = fetchFundTop10HoldingsCached(etfCode.trim());
            List<ConstituentWeight> aHoldings = fundHoldings.stream()
                    .filter(cw -> cw.stockCode() != null && cw.stockCode().matches("\\d{6}")).toList();
            List<ConstituentWeight> hkHoldings = fundHoldings.stream()
                    .filter(cw -> cw.stockCode() != null && cw.stockCode().matches("\\d{5}")).toList();

            if (hasSufficientConstituents(aHoldings, MIN_FUND_HOLDING_WEIGHT_PCT)) {
                if (currentPb == null) {
                    ConstituentPbOutcome pbOut = resolveConstituentWeightedPb(aHoldings, today, MIN_FUND_HOLDING_WEIGHT_PCT);
                    if (pbOut != null) {
                        currentPb = pbOut.currentPb();
                        pbAsOfDate = pbOut.asOfDate();
                        pbPercentile = pbOut.percentile();
                        pbPercentileLabel = pbOut.percentileLabel();
                        pbSourceLabel = pbOut.sourceLabel().replace("成分加权", "持仓加权");
                        pbWindows = pbOut.windows();
                    }
                }
                if (currentRoe == null) {
                    WeightedRoeEstimate roeEst = resolveConstituentWeightedRoe(aHoldings, today, MIN_FUND_HOLDING_WEIGHT_PCT);
                    if (roeEst != null) {
                        currentRoe = roeEst.roe();
                        roeReportDate = roeEst.latestReportDate() == null ? null : roeEst.latestReportDate().toString();
                        roeSourceLabel = String.format(Locale.ROOT,
                                "前%d大持仓加权(覆盖%.0f%%)",
                                aHoldings.size(), roeEst.coveredWeightPct().doubleValue());
                    }
                }
            } else if (hasSufficientConstituents(hkHoldings, MIN_FUND_HOLDING_WEIGHT_PCT)) {
                if (currentPb == null) {
                    ConstituentPbOutcome hkPb = resolveHkHoldingsWeightedPb(hkHoldings, today);
                    if (hkPb != null) {
                        currentPb = hkPb.currentPb();
                        pbAsOfDate = hkPb.asOfDate();
                        pbSourceLabel = hkPb.sourceLabel();
                    }
                }
                if (currentRoe == null) {
                    WeightedRoeEstimate hkRoe = resolveHkHoldingsWeightedRoe(hkHoldings, today);
                    if (hkRoe != null) {
                        currentRoe = hkRoe.roe();
                        roeReportDate = hkRoe.latestReportDate() == null ? null : hkRoe.latestReportDate().toString();
                        roeSourceLabel = String.format(Locale.ROOT,
                                "前%d大港股持仓加权(覆盖%.0f%%)",
                                hkHoldings.size(), hkRoe.coveredWeightPct().doubleValue());
                    }
                }
            }
        }

        GlobalBenchmarkKlineDTO.PeHorizonWindow peAnchorWin = ValuationAnchorRules.pickAnchorWindow(base.windows());
        BigDecimal pePct = peAnchorWin == null ? null : peAnchorWin.percentile();
        ValuationAnchorRules.CrossSignal signal = ValuationAnchorRules.evaluateCrossSignal(
                anchor.code(), base.available(), pePct, currentPb, pbPercentile, currentRoe);

        return base.withPbRoeAndAnchor(
                anchor.code(), anchor.label(), anchor.note(),
                currentPb, pbAsOfDate, pbPercentile, pbPercentileLabel, pbSourceLabel, pbWindows,
                currentRoe, roeSourceLabel, roeReportDate,
                signal == null ? null : signal.code(),
                signal == null ? null : signal.label(),
                signal == null ? null : signal.note());
    }

    private record ConstituentPbOutcome(
            BigDecimal currentPb,
            String asOfDate,
            BigDecimal percentile,
            String percentileLabel,
            String sourceLabel,
            List<GlobalBenchmarkKlineDTO.PeHorizonWindow> windows
    ) {}

    private static boolean isEligibleForConstituentFallback(Set<String> candidateCodes) {
        if (candidateCodes == null || candidateCodes.isEmpty()) return false;
        for (String c : candidateCodes) {
            if (NON_ASHARE_INDEX_CODES.contains(c)) {
                return false;
            }
        }
        return firstSixCharCode(candidateCodes) != null;
    }

    static boolean hasSufficientAshareConstituents(@Nullable List<ConstituentWeight> constituents) {
        return hasSufficientConstituents(constituents, MIN_ASHARE_WEIGHT_PCT);
    }

    static boolean hasSufficientConstituents(
            @Nullable List<ConstituentWeight> constituents, BigDecimal minWeightPct) {
        if (constituents == null || constituents.size() < MIN_CONSTITUENT_COUNT) {
            return false;
        }
        BigDecimal weightSum = BigDecimal.ZERO;
        for (ConstituentWeight cw : constituents) {
            if (cw != null && cw.weightPct() != null && cw.weightPct().signum() > 0) {
                weightSum = weightSum.add(cw.weightPct());
            }
        }
        return weightSum.compareTo(minWeightPct) >= 0;
    }

    @Nullable
    private StockRoePick resolveSingleStockRoeOnDemand(String stockCode, LocalDate today) {
        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        CachedRoeSnapshots hit = constituentRoeCache.get(stockCode);
        List<StockFinancialClient.StockRoeSnapshot> snapshots = null;
        if (hit != null && Duration.between(hit.at(), now).toHours() < CONSTITUENT_ROE_CACHE_HOURS) {
            snapshots = hit.items();
        } else if (stockFinancialClient != null
                && (screenerCache == null
                || (!screenerCache.inCooldown(MarketDataClient.PROVIDER_EASTMONEY_DATACENTER)
                && !screenerCache.inCooldown(MarketDataClient.PROVIDER_EASTMONEY)))) {
            try {
                Map<String, List<StockFinancialClient.StockRoeSnapshot>> fetched =
                        stockFinancialClient.fetchBatchLatestRoe(List.of(stockCode));
                snapshots = fetched.getOrDefault(stockCode, List.of());
                if (constituentRoeCache.size() >= LIVE_CACHE_MAX * 4) {
                    constituentRoeCache.clear();
                }
                constituentRoeCache.put(stockCode, new CachedRoeSnapshots(snapshots, now));
            } catch (MarketDataException.MarketDataRateLimitedException e) {
                if (screenerCache != null) {
                    screenerCache.enterCooldown(MarketDataClient.PROVIDER_EASTMONEY_DATACENTER);
                }
                log.warn("按需拉取个股 ROE 触发东财 datacenter 冷却 code={}", stockCode);
            } catch (Exception e) {
                log.debug("按需拉取个股 ROE 跳过 code={}: {}", stockCode, e.getMessage());
            }
        }
        if (snapshots == null || snapshots.isEmpty()) return null;
        return selectStockRoe(toFinancialReports(snapshots, now));
    }

    private List<ConstituentWeight> fetchFundTop10HoldingsCached(String etfCode) {
        String cacheKey = "fundf10:" + etfCode;
        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        CachedConstituents hit = constituentWeightCache.get(cacheKey);
        if (hit != null) {
            long ttlMinutes = hit.ok() ? CONSTITUENT_WEIGHT_CACHE_HOURS * 60 : LIVE_CACHE_FAIL_MINUTES;
            if (Duration.between(hit.at(), now).toMinutes() < ttlMinutes) {
                return hit.items();
            }
        }
        if (offPoolIndexClient == null) return List.of();
        try {
            List<ConstituentWeight> fetched = offPoolIndexClient.fetchFundTop10Holdings(etfCode);
            CachedConstituents entry = new CachedConstituents(
                    fetched == null ? List.of() : List.copyOf(fetched), now, fetched != null && !fetched.isEmpty());
            if (constituentWeightCache.size() >= LIVE_CACHE_MAX) {
                constituentWeightCache.clear();
            }
            constituentWeightCache.put(cacheKey, entry);
            return entry.items();
        } catch (MarketDataException.MarketDataRateLimitedException e) {
            log.warn("拉取基金前十大持仓触发限流 etf={}", etfCode);
            return hit == null ? List.of() : hit.items();
        } catch (Exception e) {
            log.debug("拉取基金前十大持仓跳过 etf={}: {}", etfCode, e.getMessage());
            return hit == null ? List.of() : hit.items();
        }
    }

    @Nullable
    private ConstituentPbOutcome resolveHkHoldingsWeightedPb(List<ConstituentWeight> hkHoldings, LocalDate today) {
        List<String> hkCodes = hkHoldings.stream().map(ConstituentWeight::stockCode).toList();
        Map<String, CachedPbQuote> quoted = fetchTencentHkPbMapCached(hkCodes, today);
        Map<String, BigDecimal> pbByCode = new LinkedHashMap<>();
        LocalDate latestDate = null;
        for (Map.Entry<String, CachedPbQuote> e : quoted.entrySet()) {
            if (e.getValue() != null && e.getValue().pb() != null) {
                pbByCode.put(e.getKey(), e.getValue().pb());
                if (e.getValue().asOfDate() != null
                        && (latestDate == null || e.getValue().asOfDate().isAfter(latestDate))) {
                    latestDate = e.getValue().asOfDate();
                }
            }
        }
        WeightedPbEstimate est = computeWeightedHarmonicPb(hkHoldings, pbByCode, MIN_FUND_HOLDING_WEIGHT_PCT);
        if (est == null) return null;
        String srcLabel = String.format(Locale.ROOT,
                "前%d大港股持仓加权(覆盖%.0f%%)", hkHoldings.size(), est.coveredWeightPct().doubleValue());
        return new ConstituentPbOutcome(
                est.pb(),
                (latestDate == null ? today : latestDate).toString(),
                null, null, srcLabel, List.of());
    }

    private Map<String, CachedPbQuote> fetchTencentHkPbMapCached(List<String> hkCodes, LocalDate today) {
        Map<String, CachedPbQuote> result = new LinkedHashMap<>();
        if (hkCodes == null || hkCodes.isEmpty()) return result;
        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        List<String> missing = new ArrayList<>();
        for (String c : hkCodes) {
            CachedPbQuote hit = hkPbQuoteCache.get(c);
            if (hit != null && Duration.between(hit.at(), now).toMinutes() < CONSTITUENT_PB_QUOTE_CACHE_MINUTES) {
                result.put(c, hit);
            } else {
                missing.add(c);
            }
        }
        if (missing.isEmpty() || altQuoteSource == null
                || (screenerCache != null && screenerCache.inCooldown(AltQuoteSource.PROVIDER_TENCENT))) {
            return result;
        }
        try {
            Map<String, AltQuoteSource.HkPbQuote> fetched = altQuoteSource.fetchTencentHkPbMap(missing);
            if (hkPbQuoteCache.size() >= LIVE_CACHE_MAX * 4) {
                hkPbQuoteCache.clear();
            }
            for (Map.Entry<String, AltQuoteSource.HkPbQuote> e : fetched.entrySet()) {
                AltQuoteSource.HkPbQuote q = e.getValue();
                if (q != null && q.pb() != null) {
                    CachedPbQuote item = new CachedPbQuote(q.pb(), q.asOfDate() == null ? today : q.asOfDate(), now);
                    hkPbQuoteCache.put(e.getKey(), item);
                    result.put(e.getKey(), item);
                }
            }
        } catch (MarketDataException.MarketDataRateLimitedException e) {
            if (screenerCache != null) screenerCache.enterCooldown(AltQuoteSource.PROVIDER_TENCENT);
        } catch (Exception e) {
            log.debug("批量拉取港股实时 PB 跳过: {}", e.getMessage());
        }
        return result;
    }

    @Nullable
    private WeightedRoeEstimate resolveHkHoldingsWeightedRoe(List<ConstituentWeight> hkHoldings, LocalDate today) {
        List<String> hkCodes = hkHoldings.stream().map(ConstituentWeight::stockCode).toList();
        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        Map<String, StockFinancialClient.StockRoeSnapshot> byCode = new LinkedHashMap<>();
        List<String> missing = new ArrayList<>();
        for (String c : hkCodes) {
            CachedRoeSnapshots hit = hkRoeCache.get(c);
            if (hit != null && Duration.between(hit.at(), now).toHours() < CONSTITUENT_ROE_CACHE_HOURS) {
                if (!hit.items().isEmpty()) byCode.put(c, hit.items().get(0));
            } else {
                missing.add(c);
            }
        }
        if (!missing.isEmpty() && stockFinancialClient != null
                && (screenerCache == null
                || (!screenerCache.inCooldown(MarketDataClient.PROVIDER_EASTMONEY_DATACENTER)
                && !screenerCache.inCooldown(MarketDataClient.PROVIDER_EASTMONEY)))) {
            try {
                Map<String, StockFinancialClient.StockRoeSnapshot> fetched =
                        stockFinancialClient.fetchBatchHkLatestRoe(missing);
                if (hkRoeCache.size() >= LIVE_CACHE_MAX * 4) {
                    hkRoeCache.clear();
                }
                for (String c : missing) {
                    StockFinancialClient.StockRoeSnapshot snap = fetched.get(c);
                    hkRoeCache.put(c, new CachedRoeSnapshots(snap == null ? List.of() : List.of(snap), now));
                    if (snap != null) byCode.put(c, snap);
                }
            } catch (MarketDataException.MarketDataRateLimitedException e) {
                if (screenerCache != null) screenerCache.enterCooldown(MarketDataClient.PROVIDER_EASTMONEY_DATACENTER);
            } catch (Exception e) {
                log.debug("批量拉取港股官方 ROE 跳过: {}", e.getMessage());
            }
        }
        return computeWeightedHkAnnualizedRoe(hkHoldings, byCode);
    }

    @Nullable
    static WeightedRoeEstimate computeWeightedHkAnnualizedRoe(
            List<ConstituentWeight> hkHoldings,
            @Nullable Map<String, StockFinancialClient.StockRoeSnapshot> byCode) {
        if (!hasSufficientConstituents(hkHoldings, MIN_FUND_HOLDING_WEIGHT_PCT) || byCode == null || byCode.isEmpty()) {
            return null;
        }
        BigDecimal totalWeight = BigDecimal.ZERO;
        BigDecimal coveredWeight = BigDecimal.ZERO;
        BigDecimal weightedSum = BigDecimal.ZERO;
        LocalDate latestDate = null;
        int matched = 0;
        for (ConstituentWeight cw : hkHoldings) {
            if (cw == null || cw.weightPct() == null || cw.weightPct().signum() <= 0) continue;
            totalWeight = totalWeight.add(cw.weightPct());
            StockFinancialClient.StockRoeSnapshot snap = byCode.get(cw.stockCode());
            if (snap == null || snap.roe() == null || snap.roe().abs().compareTo(MAX_ABS_ROE_PCT) > 0) continue;
            coveredWeight = coveredWeight.add(cw.weightPct());
            weightedSum = weightedSum.add(cw.weightPct().multiply(snap.roe()));
            matched++;
            if (snap.reportDate() != null && (latestDate == null || snap.reportDate().isAfter(latestDate))) {
                latestDate = snap.reportDate();
            }
        }
        if (matched < MIN_CONSTITUENT_COUNT || coveredWeight.signum() <= 0) return null;
        BigDecimal minReq = totalWeight.multiply(MIN_ROE_COVERAGE_RATIO).max(MIN_FUND_HOLDING_WEIGHT_PCT);
        if (coveredWeight.compareTo(minReq) < 0) return null;
        return new WeightedRoeEstimate(
                weightedSum.divide(coveredWeight, 2, RoundingMode.HALF_UP),
                latestDate,
                coveredWeight.setScale(1, RoundingMode.HALF_UP),
                matched);
    }

    private List<ConstituentWeight> fetchIndexTopConstituentsCached(String indexSixCode, boolean isCnindex) {
        String source = isCnindex ? CnindexValuationClient.SOURCE_CNINDEX : IndexFundPool.SOURCE_CSINDEX;
        String cacheKey = source + ":" + indexSixCode;
        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        CachedConstituents hit = constituentWeightCache.get(cacheKey);
        if (hit != null) {
            long ttlMinutes = hit.ok() ? CONSTITUENT_WEIGHT_CACHE_HOURS * 60 : LIVE_CACHE_FAIL_MINUTES;
            if (Duration.between(hit.at(), now).toMinutes() < ttlMinutes) {
                return hit.items();
            }
        }
        if (screenerCache != null && screenerCache.inCooldown(source)) {
            return hit == null ? List.of() : hit.items();
        }
        List<ConstituentWeight> fetched = List.of();
        try {
            if (isCnindex) {
                if (cnindexValuationClient != null) {
                    fetched = cnindexValuationClient.fetchTopConstituents(indexSixCode, 10);
                }
            } else {
                if (offPoolIndexClient != null) {
                    fetched = offPoolIndexClient.fetchCsindexTop10(indexSixCode);
                }
            }
            CachedConstituents entry = new CachedConstituents(
                    fetched == null ? List.of() : List.copyOf(fetched), now, fetched != null && !fetched.isEmpty());
            if (constituentWeightCache.size() >= LIVE_CACHE_MAX) {
                constituentWeightCache.clear();
            }
            constituentWeightCache.put(cacheKey, entry);
            return entry.items();
        } catch (MarketDataException.MarketDataRateLimitedException e) {
            if (screenerCache != null) {
                screenerCache.enterCooldown(source);
            }
            log.warn("拉取指数前十大成分权重触发冷却 source={} code={}", source, indexSixCode);
            return hit == null ? List.of() : hit.items();
        } catch (Exception e) {
            log.debug("拉取指数前十大成分权重跳过 source={} code={}: {}", source, indexSixCode, e.getMessage());
            return hit == null ? List.of() : hit.items();
        }
    }

    @Nullable
    private ConstituentPbOutcome resolveConstituentWeightedPb(List<ConstituentWeight> constituents, LocalDate today) {
        return resolveConstituentWeightedPb(constituents, today, MIN_ASHARE_WEIGHT_PCT);
    }

    @Nullable
    private ConstituentPbOutcome resolveConstituentWeightedPb(
            List<ConstituentWeight> constituents, LocalDate today, BigDecimal minWeightPct) {
        List<String> stockCodes = constituents.stream().map(ConstituentWeight::stockCode).toList();
        List<String> instrumentKeys = stockCodes.stream().map(c -> "STOCK:" + c).toList();

        List<WarehouseRows.ValuationPoint> batchRows = List.of();
        if (warehouseRepository != null) {
            try {
                batchRows = warehouseRepository.valuationSeriesBatch(
                        instrumentKeys, CodeLookupService.SOURCE_VALUEANALYSIS, today.minusYears(11));
            } catch (Exception e) {
                log.debug("批量读取成分股历史 PB 跳过: {}", e.getMessage());
            }
        }

        List<String> missingOrThinCodes = findConstituentsNeedingPbBackfill(stockCodes, batchRows, today);
        WeightedPbHistoryResult hist = buildWeightedHarmonicPbSeries(constituents, batchRows, minWeightPct);

        if (hist != null && hist.points().size() >= 20) {
            List<RollingPercentile.Point> pts = hist.points();
            long spanDays = ChronoUnit.DAYS.between(pts.get(0).date(), pts.get(pts.size() - 1).date());
            if (spanDays >= 180) {
                if (!missingOrThinCodes.isEmpty()) {
                    triggerConstituentPbBackfillAsync(missingOrThinCodes, today);
                }
                List<GlobalBenchmarkKlineDTO.PeHorizonWindow> pbWindows =
                        GlobalBenchmarkKlineRules.buildHorizonWindows(pts, "daily");
                RollingPercentile.Point last = pts.get(pts.size() - 1);
                GlobalBenchmarkKlineDTO.PeHorizonWindow anchorWin = ValuationAnchorRules.pickAnchorWindow(pbWindows);
                BigDecimal pct = anchorWin == null ? null : anchorWin.percentile();
                String pctLabel = ValuationAnchorRules.windowPercentileLabel(anchorWin);
                String srcLabel = String.format(Locale.ROOT,
                        "前%d大成分加权(覆盖%.0f%%·现权重回溯)",
                        constituents.size(), hist.latestCoveredWeightPct().doubleValue());
                return new ConstituentPbOutcome(
                        last.value().setScale(2, RoundingMode.HALF_UP),
                        last.date().toString(),
                        pct,
                        pctLabel,
                        srcLabel,
                        pbWindows);
            }
        }

        // 本地数仓尚缺成分股历史 PB 时：先后台温和异步补齐 10 年历史落库，同时立即用 1 次腾讯批量实时行情算出当日调和 PB
        boolean backfillScheduled = triggerConstituentPbBackfillAsync(missingOrThinCodes, today);
        Map<String, BigDecimal> livePbMap = new LinkedHashMap<>();
        LocalDate liveDate = null;
        Map<String, CachedPbQuote> quoted = fetchTencentPbMapCached(stockCodes, today);
        for (Map.Entry<String, CachedPbQuote> e : quoted.entrySet()) {
            if (e.getValue() != null && e.getValue().pb() != null) {
                livePbMap.put(e.getKey(), e.getValue().pb());
                LocalDate d = e.getValue().asOfDate();
                if (d != null && (liveDate == null || d.isAfter(liveDate))) {
                    liveDate = d;
                }
            }
        }
        WeightedPbEstimate liveEst = computeWeightedHarmonicPb(constituents, livePbMap, minWeightPct);
        if (liveEst != null) {
            String suffix = backfillScheduled ? "·分位补齐中" : "";
            String srcLabel = String.format(Locale.ROOT,
                    "前%d大成分加权(覆盖%.0f%%%s)",
                    constituents.size(), liveEst.coveredWeightPct().doubleValue(), suffix);
            return new ConstituentPbOutcome(
                    liveEst.pb(),
                    (liveDate == null ? today : liveDate).toString(),
                    null,
                    null,
                    srcLabel,
                    List.of());
        }

        if (hist != null && !hist.points().isEmpty()) {
            RollingPercentile.Point last = hist.points().get(hist.points().size() - 1);
            String suffix = backfillScheduled ? "·分位补齐中" : "";
            String srcLabel = String.format(Locale.ROOT,
                    "前%d大成分加权(覆盖%.0f%%%s)",
                    constituents.size(), hist.latestCoveredWeightPct().doubleValue(), suffix);
            return new ConstituentPbOutcome(
                    last.value().setScale(2, RoundingMode.HALF_UP),
                    last.date().toString(),
                    null,
                    null,
                    srcLabel,
                    List.of());
        }
        return null;
    }

    private List<String> findConstituentsNeedingPbBackfill(
            List<String> stockCodes, List<WarehouseRows.ValuationPoint> batchRows, LocalDate today) {
        Map<String, LocalDate> minDate = new HashMap<>();
        Map<String, LocalDate> maxDate = new HashMap<>();
        Map<String, Integer> counts = new HashMap<>();
        if (batchRows != null) {
            for (WarehouseRows.ValuationPoint r : batchRows) {
                if (r == null || r.instrumentCode() == null || r.tradeDate() == null
                        || r.pbMrq() == null || r.pbMrq().signum() <= 0) {
                    continue;
                }
                String code = r.instrumentCode().startsWith("STOCK:")
                        ? r.instrumentCode().substring("STOCK:".length())
                        : r.instrumentCode();
                counts.merge(code, 1, Integer::sum);
                minDate.merge(code, r.tradeDate(), (a, b) -> a.isBefore(b) ? a : b);
                maxDate.merge(code, r.tradeDate(), (a, b) -> a.isAfter(b) ? a : b);
            }
        }
        List<String> missing = new ArrayList<>();
        for (String code : stockCodes) {
            int cnt = counts.getOrDefault(code, 0);
            LocalDate first = minDate.get(code);
            LocalDate last = maxDate.get(code);
            boolean thin = cnt < 40 || first == null || last == null
                    || ChronoUnit.DAYS.between(first, last) < 180;
            boolean stale = last == null || last.isBefore(today.minusDays(10));
            if (thin || stale) {
                missing.add(code);
            }
        }
        return missing;
    }

    private boolean triggerConstituentPbBackfillAsync(List<String> stockCodes, LocalDate today) {
        if (stockCodes == null || stockCodes.isEmpty()
                || stockValuationClient == null || warehouseRepository == null) {
            return false;
        }
        if (screenerCache != null
                && (screenerCache.inCooldown(MarketDataClient.PROVIDER_EASTMONEY_DATACENTER)
                || screenerCache.inCooldown(MarketDataClient.PROVIDER_EASTMONEY))) {
            return false;
        }
        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        List<String> toRun = new ArrayList<>();
        for (String code : stockCodes) {
            LocalDateTime lastTry = stockAttemptAt.get(code);
            if (lastTry != null && Duration.between(lastTry, now).toMinutes() < STOCK_BACKFILL_MISS_MINUTES) {
                continue;
            }
            toRun.add(code);
        }
        if (toRun.isEmpty()) {
            return false;
        }
        if (stockAttemptAt.size() >= LIVE_CACHE_MAX * 2) {
            stockAttemptAt.clear();
        }
        for (String code : toRun) {
            stockAttemptAt.put(code, now);
        }
        constituentPbBackfillExecutor.submit(() -> {
            int savedStocks = 0;
            for (String code : toRun) {
                if (screenerCache != null
                        && (screenerCache.inCooldown(MarketDataClient.PROVIDER_EASTMONEY_DATACENTER)
                        || screenerCache.inCooldown(MarketDataClient.PROVIDER_EASTMONEY))) {
                    break;
                }
                try {
                    StockValuationClient.History history = stockValuationClient.fetchHistory(code);
                    if (history != null && history.ok() && history.points() != null && !history.points().isEmpty()) {
                        String key = "STOCK:" + code;
                        LocalDateTime fetchedAt = LocalDateTime.now(SHANGHAI);
                        List<WarehouseRows.ValuationPoint> rows = new ArrayList<>(history.points().size());
                        for (StockValuationClient.Point p : history.points()) {
                            if (p == null || p.tradeDate() == null) continue;
                            if (p.peTtm() == null && p.pbMrq() == null && p.closePrice() == null) continue;
                            rows.add(new WarehouseRows.ValuationPoint(
                                    key, p.tradeDate(), p.peTtm(), p.pbMrq(), null, null, p.closePrice(),
                                    StockValuationClient.METHOD_STOCK_VALUATION_ROLLING_10Y,
                                    CodeLookupService.SOURCE_VALUEANALYSIS, fetchedAt));
                        }
                        if (!rows.isEmpty()) {
                            warehouseRepository.upsertValuations(rows);
                            savedStocks++;
                        }
                    }
                    Thread.sleep(350L);
                } catch (MarketDataException.MarketDataRateLimitedException e) {
                    if (screenerCache != null) {
                        screenerCache.enterCooldown(MarketDataClient.PROVIDER_EASTMONEY_DATACENTER);
                    }
                    log.warn("后台补齐成分股历史 PB 触发东财 datacenter 冷却，提前停止本批 code={}", code);
                    break;
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception e) {
                    log.debug("后台补齐成分股历史 PB 跳过 code={}: {}", code, e.getMessage());
                }
            }
            if (savedStocks > 0) {
                log.info("后台补齐指数成分股 10 年历史 PB 完成：入库 {}/{} 只（asOf={}）", savedStocks, toRun.size(), today);
            }
        });
        return true;
    }

    private Map<String, CachedPbQuote> fetchTencentPbMapCached(List<String> stockCodes, LocalDate today) {
        Map<String, CachedPbQuote> result = new LinkedHashMap<>();
        if (stockCodes == null || stockCodes.isEmpty()) return result;
        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        List<String> missingSymbols = new ArrayList<>();
        for (String code : stockCodes) {
            CachedPbQuote hit = constituentPbQuoteCache.get(code);
            if (hit != null && Duration.between(hit.at(), now).toMinutes() < CONSTITUENT_PB_QUOTE_CACHE_MINUTES) {
                result.put(code, hit);
            } else {
                String market = InstrumentCode.guessMarket(code);
                if ("SH".equals(market) || "SZ".equals(market) || "BJ".equals(market)) {
                    missingSymbols.add(market.toLowerCase(Locale.ROOT) + code);
                }
            }
        }
        if (missingSymbols.isEmpty() || altQuoteSource == null
                || (screenerCache != null && screenerCache.inCooldown(AltQuoteSource.PROVIDER_TENCENT))) {
            return result;
        }
        try {
            Map<String, MarketDataClient.EtfQuote> quotes = altQuoteSource.fetchTencentQuotesBySymbols(missingSymbols);
            if (constituentPbQuoteCache.size() >= LIVE_CACHE_MAX * 4) {
                constituentPbQuoteCache.clear();
            }
            for (Map.Entry<String, MarketDataClient.EtfQuote> e : quotes.entrySet()) {
                MarketDataClient.EtfQuote q = e.getValue();
                if (q == null || q.pb() == null || q.pb().signum() <= 0
                        || q.pb().compareTo(OffPoolIndexClient.PB_MAX) > 0) {
                    continue;
                }
                String code = e.getKey();
                if (code != null && code.length() == 8 && code.substring(2).matches("\\d{6}")) {
                    code = code.substring(2);
                }
                LocalDate d = q.quoteTime() == null ? today : q.quoteTime().toLocalDate();
                CachedPbQuote item = new CachedPbQuote(q.pb(), d, now);
                constituentPbQuoteCache.put(code, item);
                result.put(code, item);
            }
        } catch (MarketDataException.MarketDataRateLimitedException e) {
            if (screenerCache != null) {
                screenerCache.enterCooldown(AltQuoteSource.PROVIDER_TENCENT);
            }
            log.warn("批量获取成分股实时 PB 触发腾讯冷却");
        } catch (Exception e) {
            log.debug("批量获取成分股实时 PB 跳过: {}", e.getMessage());
        }
        return result;
    }

    @Nullable
    private WeightedRoeEstimate resolveConstituentWeightedRoe(List<ConstituentWeight> constituents, LocalDate today) {
        return resolveConstituentWeightedRoe(constituents, today, MIN_ASHARE_WEIGHT_PCT);
    }

    @Nullable
    private WeightedRoeEstimate resolveConstituentWeightedRoe(
            List<ConstituentWeight> constituents, LocalDate today, BigDecimal minWeightPct) {
        List<String> stockCodes = constituents.stream().map(ConstituentWeight::stockCode).toList();
        Map<String, List<WarehouseRows.FinancialReport>> reportsByCode = new LinkedHashMap<>();

        // 1) 优先零外呼批量读取本地 md_financial_report
        if (warehouseRepository != null) {
            try {
                List<WarehouseRows.FinancialReport> dbReports =
                        warehouseRepository.financialsAvailableAsOfBatch(stockCodes, today, today.minusYears(2));
                if (dbReports != null) {
                    for (WarehouseRows.FinancialReport r : dbReports) {
                        if (r != null && r.stockCode() != null && r.roe() != null) {
                            reportsByCode.computeIfAbsent(r.stockCode(), k -> new ArrayList<>()).add(r);
                        }
                    }
                }
            } catch (Exception e) {
                log.debug("批量读取本地成分股财报 ROE 跳过: {}", e.getMessage());
            }
        }

        // 2) 对本地尚缺财报 ROE 的成分股，先命中 12h 进程内缓存，再单次批量调用抗封禁 RPT_LICO_FN_CPD
        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        List<String> missingForBatch = new ArrayList<>();
        for (String code : stockCodes) {
            List<WarehouseRows.FinancialReport> existing = reportsByCode.get(code);
            if (existing != null && !existing.isEmpty()) continue;
            CachedRoeSnapshots hit = constituentRoeCache.get(code);
            if (hit != null && Duration.between(hit.at(), now).toHours() < CONSTITUENT_ROE_CACHE_HOURS) {
                if (!hit.items().isEmpty()) {
                    reportsByCode.put(code, toFinancialReports(hit.items(), now));
                }
            } else {
                missingForBatch.add(code);
            }
        }

        if (!missingForBatch.isEmpty() && stockFinancialClient != null
                && (screenerCache == null
                || (!screenerCache.inCooldown(MarketDataClient.PROVIDER_EASTMONEY_DATACENTER)
                && !screenerCache.inCooldown(MarketDataClient.PROVIDER_EASTMONEY)))) {
            try {
                Map<String, List<StockFinancialClient.StockRoeSnapshot>> fetched =
                        stockFinancialClient.fetchBatchLatestRoe(missingForBatch);
                if (constituentRoeCache.size() >= LIVE_CACHE_MAX * 4) {
                    constituentRoeCache.clear();
                }
                for (String code : missingForBatch) {
                    List<StockFinancialClient.StockRoeSnapshot> list = fetched.getOrDefault(code, List.of());
                    constituentRoeCache.put(code, new CachedRoeSnapshots(list, now));
                    if (!list.isEmpty()) {
                        reportsByCode.put(code, toFinancialReports(list, now));
                    }
                }
            } catch (MarketDataException.MarketDataRateLimitedException e) {
                if (screenerCache != null) {
                    screenerCache.enterCooldown(MarketDataClient.PROVIDER_EASTMONEY_DATACENTER);
                }
                log.warn("批量拉取成分股官方 ROE 触发东财 datacenter 冷却");
            } catch (Exception e) {
                log.debug("批量拉取成分股官方 ROE 跳过: {}", e.getMessage());
            }
        }

        return computeWeightedAnnualizedRoe(constituents, reportsByCode, minWeightPct);
    }

    private static List<WarehouseRows.FinancialReport> toFinancialReports(
            List<StockFinancialClient.StockRoeSnapshot> snapshots, LocalDateTime fetchedAt) {
        List<WarehouseRows.FinancialReport> out = new ArrayList<>(snapshots.size());
        for (StockFinancialClient.StockRoeSnapshot s : snapshots) {
            LocalDate avail = (s.announceDate() != null && s.announceDate().isAfter(s.reportDate()))
                    ? s.announceDate() : s.reportDate();
            out.add(new WarehouseRows.FinancialReport(
                    s.stockCode(), s.reportDate(), StockFinancialClient.reportTypeOf(s.reportDate()),
                    s.announceDate(), avail,
                    null, null, null, null, s.roe(),
                    null, null, null, null, null, null, null, null, null, null, null, null,
                    StockFinancialClient.SOURCE_FINANCIAL, fetchedAt));
        }
        return out;
    }

    /**
     * 金融学标准指数市净率公式——成分股权重调和平均：
     * {@code PB = sum(w_i) / sum(w_i / PB_i)}，避免单只高 PB 股拉爆算术均值。
     */
    @Nullable
    static WeightedPbEstimate computeWeightedHarmonicPb(
            List<ConstituentWeight> constituents, Map<String, BigDecimal> pbByCode) {
        return computeWeightedHarmonicPb(constituents, pbByCode, MIN_ASHARE_WEIGHT_PCT);
    }

    @Nullable
    static WeightedPbEstimate computeWeightedHarmonicPb(
            List<ConstituentWeight> constituents, Map<String, BigDecimal> pbByCode, BigDecimal minWeightPct) {
        if (!hasSufficientConstituents(constituents, minWeightPct) || pbByCode == null || pbByCode.isEmpty()) {
            return null;
        }
        BigDecimal totalConsWeight = BigDecimal.ZERO;
        BigDecimal coveredWeight = BigDecimal.ZERO;
        BigDecimal invSum = BigDecimal.ZERO;
        int matched = 0;
        for (ConstituentWeight cw : constituents) {
            if (cw == null || cw.weightPct() == null || cw.weightPct().signum() <= 0) continue;
            totalConsWeight = totalConsWeight.add(cw.weightPct());
            BigDecimal pb = pbByCode.get(cw.stockCode());
            if (pb == null || pb.signum() <= 0 || pb.compareTo(OffPoolIndexClient.PB_MAX) > 0) continue;
            coveredWeight = coveredWeight.add(cw.weightPct());
            invSum = invSum.add(cw.weightPct().divide(pb, 10, RoundingMode.HALF_UP));
            matched++;
        }
        if (matched < MIN_CONSTITUENT_COUNT || invSum.signum() <= 0) {
            return null;
        }
        BigDecimal minReqWeight = totalConsWeight.multiply(MIN_HISTORY_COVERAGE_RATIO).max(minWeightPct);
        if (coveredWeight.compareTo(minReqWeight) < 0) {
            return null;
        }
        BigDecimal harmonicPb = coveredWeight.divide(invSum, 2, RoundingMode.HALF_UP);
        return new WeightedPbEstimate(harmonicPb, coveredWeight.setScale(1, RoundingMode.HALF_UP), matched);
    }

    /**
     * 基于同源个股日频 {@code pb_mrq} 与当前前十大成分股权重，按交易日合成调和平均历史 PB 序列（纯函数可单测）。
     */
    @Nullable
    static WeightedPbHistoryResult buildWeightedHarmonicPbSeries(
            List<ConstituentWeight> constituents, @Nullable List<WarehouseRows.ValuationPoint> batchRows) {
        return buildWeightedHarmonicPbSeries(constituents, batchRows, MIN_ASHARE_WEIGHT_PCT);
    }

    @Nullable
    static WeightedPbHistoryResult buildWeightedHarmonicPbSeries(
            List<ConstituentWeight> constituents,
            @Nullable List<WarehouseRows.ValuationPoint> batchRows,
            BigDecimal minWeightPct) {
        if (!hasSufficientConstituents(constituents, minWeightPct) || batchRows == null || batchRows.isEmpty()) {
            return null;
        }
        TreeMap<LocalDate, Map<String, BigDecimal>> byDate = new TreeMap<>();
        for (WarehouseRows.ValuationPoint r : batchRows) {
            if (r == null || r.instrumentCode() == null || r.tradeDate() == null
                    || r.pbMrq() == null || r.pbMrq().signum() <= 0
                    || r.pbMrq().compareTo(OffPoolIndexClient.PB_MAX) > 0) {
                continue;
            }
            String code = r.instrumentCode().startsWith("STOCK:")
                    ? r.instrumentCode().substring("STOCK:".length())
                    : r.instrumentCode();
            byDate.computeIfAbsent(r.tradeDate(), k -> new HashMap<>()).put(code, r.pbMrq());
        }
        List<RollingPercentile.Point> points = new ArrayList<>();
        BigDecimal latestCovered = null;
        int latestMatched = 0;
        for (Map.Entry<LocalDate, Map<String, BigDecimal>> e : byDate.entrySet()) {
            WeightedPbEstimate est = computeWeightedHarmonicPb(constituents, e.getValue(), minWeightPct);
            if (est != null) {
                points.add(new RollingPercentile.Point(e.getKey(), est.pb()));
                latestCovered = est.coveredWeightPct();
                latestMatched = est.matchedCount();
            }
        }
        if (points.isEmpty() || latestCovered == null) {
            return null;
        }
        return new WeightedPbHistoryResult(points, latestCovered, latestMatched);
    }

    /**
     * 按成分股权重计算年化加权 ROE（逐股复用 {@link #selectStockRoe} 防 Q1 季节失真，并过滤 |ROE| > 200% 极端畸变）。
     */
    @Nullable
    static WeightedRoeEstimate computeWeightedAnnualizedRoe(
            List<ConstituentWeight> constituents,
            @Nullable Map<String, List<WarehouseRows.FinancialReport>> reportsByCode) {
        return computeWeightedAnnualizedRoe(constituents, reportsByCode, MIN_ASHARE_WEIGHT_PCT);
    }

    @Nullable
    static WeightedRoeEstimate computeWeightedAnnualizedRoe(
            List<ConstituentWeight> constituents,
            @Nullable Map<String, List<WarehouseRows.FinancialReport>> reportsByCode,
            BigDecimal minWeightPct) {
        if (!hasSufficientConstituents(constituents, minWeightPct) || reportsByCode == null || reportsByCode.isEmpty()) {
            return null;
        }
        BigDecimal totalConsWeight = BigDecimal.ZERO;
        BigDecimal coveredWeight = BigDecimal.ZERO;
        BigDecimal weightedSum = BigDecimal.ZERO;
        LocalDate latestReportDate = null;
        int matched = 0;
        for (ConstituentWeight cw : constituents) {
            if (cw == null || cw.weightPct() == null || cw.weightPct().signum() <= 0) continue;
            totalConsWeight = totalConsWeight.add(cw.weightPct());
            List<WarehouseRows.FinancialReport> reports = reportsByCode.get(cw.stockCode());
            if (reports == null || reports.isEmpty()) continue;
            StockRoePick pick = selectStockRoe(reports);
            if (pick == null || pick.roe() == null || pick.roe().abs().compareTo(MAX_ABS_ROE_PCT) > 0) continue;
            coveredWeight = coveredWeight.add(cw.weightPct());
            weightedSum = weightedSum.add(cw.weightPct().multiply(pick.roe()));
            matched++;
            if (pick.reportDate() != null
                    && (latestReportDate == null || pick.reportDate().isAfter(latestReportDate))) {
                latestReportDate = pick.reportDate();
            }
        }
        if (matched < MIN_CONSTITUENT_COUNT || coveredWeight.signum() <= 0) {
            return null;
        }
        BigDecimal minReqWeight = totalConsWeight.multiply(MIN_ROE_COVERAGE_RATIO).max(minWeightPct);
        if (coveredWeight.compareTo(minReqWeight) < 0) {
            return null;
        }
        BigDecimal avgRoe = weightedSum.divide(coveredWeight, 2, RoundingMode.HALF_UP);
        return new WeightedRoeEstimate(avgRoe, latestReportDate, coveredWeight.setScale(1, RoundingMode.HALF_UP), matched);
    }

    @Nullable
    private DanjuanCatalogEntry matchDanjuanCatalogByCode(Set<String> candidateCodes) {
        if (candidateCodes == null || candidateCodes.isEmpty()) return null;
        List<DanjuanCatalogEntry> catalog = fetchDanjuanCatalogCached();
        if (catalog.isEmpty()) return null;

        // 1) 精确代码匹配（如 SH000300 / SZ399975 / CSIH30269 / NDX / SP500 / HKHSI）
        for (String code : candidateCodes) {
            for (DanjuanCatalogEntry entry : catalog) {
                if (code.equalsIgnoreCase(entry.indexCode())) {
                    return entry;
                }
            }
        }
        // 2) 仅对标准 6 位指数代码去前缀匹配（如 000300 <-> SH000300、399975 <-> SZ399975、H30269 <-> CSIH30269）
        for (String code : candidateCodes) {
            String bare = stripStandardIndexPrefix(code);
            if (bare == null) continue;
            for (DanjuanCatalogEntry entry : catalog) {
                String entryBare = stripStandardIndexPrefix(entry.indexCode());
                if (bare.equals(entryBare)) {
                    return entry;
                }
            }
        }
        return null;
    }

    @Nullable
    static String stripStandardIndexPrefix(@Nullable String code) {
        if (code == null || code.isBlank()) return null;
        String u = code.trim().toUpperCase(Locale.ROOT);
        if (u.startsWith("CSI")) {
            u = u.substring(3);
        } else if ((u.startsWith("SH") || u.startsWith("SZ")) && u.length() == 8) {
            u = u.substring(2);
        }
        return u.matches("(?:\\d{6}|H\\d{5})") ? u : null;
    }

    @Nullable
    private static String firstSixCharCode(Set<String> codes) {
        for (String c : codes) {
            String bare = stripStandardIndexPrefix(c);
            if (bare != null) return bare;
        }
        return null;
    }

    private static void addNonBlankUpper(Set<String> target, @Nullable String value) {
        if (value != null && !value.isBlank()) {
            target.add(value.trim().toUpperCase(Locale.ROOT));
        }
    }

    private List<RollingPercentile.Point> loadWarehousePbPoints(String instrumentKey, String source, LocalDate from) {
        if (warehouseRepository == null) return List.of();
        try {
            List<WarehouseRows.ValuationPoint> rows = warehouseRepository.valuationSeries(instrumentKey, source, from);
            if (rows == null || rows.isEmpty()) return List.of();
            List<RollingPercentile.Point> out = new ArrayList<>(rows.size());
            for (WarehouseRows.ValuationPoint r : rows) {
                if (r != null && r.tradeDate() != null && r.pbMrq() != null
                        && r.pbMrq().signum() > 0 && r.pbMrq().compareTo(OffPoolIndexClient.PB_MAX) <= 0) {
                    out.add(new RollingPercentile.Point(r.tradeDate(), r.pbMrq()));
                }
            }
            return out;
        } catch (Exception e) {
            log.debug("读取本地 md_valuation_daily PB 失败 key={} source={}: {}", instrumentKey, source, e.getMessage());
            return List.of();
        }
    }

    @Nullable
    private CachedLiveSeries fetchDanjuanPbHistoryCached(String danjuanCode) {
        if (offPoolIndexClient == null || danjuanCode == null || danjuanCode.isBlank()) return null;
        String key = danjuanCode.trim().toUpperCase(Locale.ROOT);
        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        CachedLiveSeries hit = livePbSeriesCache.get(key);
        if (hit != null) {
            long ttl = hit.ok() ? LIVE_CACHE_OK_MINUTES : LIVE_CACHE_FAIL_MINUTES;
            if (Duration.between(hit.at(), now).toMinutes() < ttl) {
                return hit;
            }
        }
        if (screenerCache != null && screenerCache.inCooldown(IndexFundPool.SOURCE_DANJUAN)) {
            return hit;
        }
        try {
            OffPoolIndexClient.Result res = offPoolIndexClient.fetchDanjuanPbHistory(key);
            CachedLiveSeries entry = (res != null && res.ok() && res.hasHistory())
                    ? new CachedLiveSeries(List.copyOf(res.points()),
                            IndexFundPool.SOURCE_DANJUAN, "蛋卷估值（周频历史）", "weekly", now, true)
                    : new CachedLiveSeries(List.of(),
                            IndexFundPool.SOURCE_DANJUAN, "蛋卷估值", "weekly", now, false);
            if (livePbSeriesCache.size() >= LIVE_CACHE_MAX) {
                livePbSeriesCache.clear();
            }
            livePbSeriesCache.put(key, entry);
            return entry;
        } catch (MarketDataException.MarketDataRateLimitedException e) {
            if (screenerCache != null) {
                screenerCache.enterCooldown(IndexFundPool.SOURCE_DANJUAN);
            }
            log.warn("拉取蛋卷 PB 历史触发冷却 code={}", key);
            return hit;
        } catch (Exception e) {
            log.debug("拉取蛋卷 PB 历史跳过 code={}: {}", key, e.getMessage());
            return hit;
        }
    }

    private static String firstNonBlank(String... values) {
        if (values == null) return null;
        for (String v : values) {
            if (v != null && !v.isBlank()) return v;
        }
        return null;
    }
}

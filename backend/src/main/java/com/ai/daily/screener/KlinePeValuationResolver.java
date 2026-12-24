package com.ai.daily.screener;

import com.ai.daily.entity.MarketValuationHistory;
import com.ai.daily.screener.GlobalBenchmarkKlineDTO.PeValuationSummary;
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

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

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
    private static final int LIVE_CACHE_MAX = 256;
    private static final int FULL_10Y_BUFFER_DAYS = 45;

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

    @Autowired
    public KlinePeValuationResolver(
            IndexFundPool indexFundPool,
            MarketValuationHistoryService valuationHistoryService,
            WarehouseRepository warehouseRepository,
            OffPoolIndexClient offPoolIndexClient,
            ScreenerCache screenerCache,
            @Nullable FundProfileClient fundProfileClient,
            @Nullable EtfObservationStore etfObservationStore) {
        this.indexFundPool = indexFundPool;
        this.valuationHistoryService = valuationHistoryService;
        this.warehouseRepository = warehouseRepository;
        this.offPoolIndexClient = offPoolIndexClient;
        this.screenerCache = screenerCache;
        this.fundProfileClient = fundProfileClient;
        this.etfObservationStore = etfObservationStore;
    }

    /** 兼容既有 5 参构造器（历史单测零修改）。 */
    public KlinePeValuationResolver(
            IndexFundPool indexFundPool,
            MarketValuationHistoryService valuationHistoryService,
            WarehouseRepository warehouseRepository,
            OffPoolIndexClient offPoolIndexClient,
            ScreenerCache screenerCache) {
        this(indexFundPool, valuationHistoryService, warehouseRepository,
                offPoolIndexClient, screenerCache, null, null);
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

    private final Map<String, CachedLiveSeries> liveSeriesCache = new ConcurrentHashMap<>();
    private final Map<String, CachedTargetInfo> etfTargetCache = new ConcurrentHashMap<>();
    private final Map<String, CachedCsindexLookup> csindexNameCache = new ConcurrentHashMap<>();
    private volatile CachedDanjuanCatalog danjuanCatalogCache;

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
     * 解析 A 股个股 / 场内 ETF / A 股指数的 PE(TTM) 多周期估值与分位。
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
                return resolveStock(instrument, liveQuote, today);
            }
            if (instrument.isEtf()) {
                return resolveEtf(instrument, meta, liveQuote, today);
            }
            if (instrument.isIndex()) {
                return resolveIndex(instrument, today);
            }
            return GlobalBenchmarkKlineRules.peUnavailable("当前标的类别暂无市盈率 PE 口径。");
        } catch (Exception e) {
            log.warn("解析 K 线 PE 估值降级 key={}: {}", instrument.key(), e.getMessage());
            return GlobalBenchmarkKlineRules.peUnavailable("当前标的 PE 估值暂未就绪，下方已保留多周期价格分位参考。");
        }
    }

    /**
     * 解析全球 12 项跨市场指标的 PE(TTM) 多周期估值（仅精确匹配同指数口径，绝不张冠李戴）。
     */
    public PeValuationSummary resolveForGlobalSymbol(String symbol) {
        if (symbol == null || symbol.isBlank()) {
            return GlobalBenchmarkKlineRules.peUnavailable("当前全球指标暂无 PE 口径。");
        }
        String sym = symbol.trim();
        String poolIndexCode = GLOBAL_TO_POOL_INDEX.get(sym);
        if (poolIndexCode != null) {
            IndexFundPool.Fund fund = indexFundPool.byIndexCode(poolIndexCode);
            if (fund != null && fund.hasValuation()) {
                try {
                    return resolvePoolFund(fund, LocalDate.now(SHANGHAI));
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
    // 个股（100% 本地数仓，零东财外呼）
    // ------------------------------------------------------------------

    private PeValuationSummary resolveStock(
            InstrumentCode instrument,
            @Nullable MarketDataClient.EtfQuote liveQuote,
            LocalDate today) {
        List<WarehouseRows.ValuationPoint> rows = List.of();
        try {
            rows = warehouseRepository.valuationSeries(
                    instrument.key(), CodeLookupService.SOURCE_VALUEANALYSIS, today.minusYears(11));
        } catch (Exception e) {
            log.debug("读取本地个股估值历史跳过 key={}: {}", instrument.key(), e.getMessage());
        }

        List<RollingPercentile.Point> points = new ArrayList<>(rows.size());
        for (WarehouseRows.ValuationPoint r : rows) {
            if (r != null && r.tradeDate() != null && r.peTtm() != null && r.peTtm().signum() > 0) {
                points.add(new RollingPercentile.Point(r.tradeDate(), r.peTtm()));
            }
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
                    "本地数仓暂无该股历史 PE 序列，可点右侧「位置简报 → 代码查询」同步后查看近 1/3/5/10 年 PE 分位。");
        }
        return GlobalBenchmarkKlineRules.peUnavailable(
                "该个股当前无正值 PE(TTM)（可能亏损）或本地数仓暂无历史估值，下方已保留多周期价格分位参考。");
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
        }
        return GlobalBenchmarkKlineRules.peUnavailable(
                "该指数暂未接入免费 10 年历史 PE 数据源，下方已保留多周期历史价格分位参考。");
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

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) return a;
        if (b != null && !b.isBlank()) return b;
        return null;
    }
}

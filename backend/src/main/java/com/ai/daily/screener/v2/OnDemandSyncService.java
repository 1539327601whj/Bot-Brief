package com.ai.daily.screener.v2;

import com.ai.daily.screener.AltQuoteSource;
import com.ai.daily.screener.CodeLookupService;
import com.ai.daily.screener.IndexFundPool;
import com.ai.daily.screener.MarketDataClient;
import com.ai.daily.screener.MarketDataException;
import com.ai.daily.screener.ScreenerCache;
import com.ai.daily.screener.StockFinancialClient;
import com.ai.daily.screener.StockRow;
import com.ai.daily.screener.StockValuationClient;
import com.ai.daily.warehouse.InstrumentCode;
import com.ai.daily.warehouse.WarehouseProperties;
import com.ai.daily.warehouse.WarehouseRepository;
import com.ai.daily.warehouse.WarehouseRows;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 用户查询触发的一次「蚂蚁搬家」：把这只标的的行情、日线、PE 历史搬进本地库。
 *
 * <h2>三条纪律</h2>
 *
 * <ol>
 *   <li><b>被限流绝不重试</b>。东财是按 IP 封的，重试只会把封禁推得更深；
 *       限流后只记冷却，这一轮不再发同类请求。</li>
 *   <li><b>只在预算内搬</b>。{@code core} 端点有 3.5 秒预算（{@link WarehouseProperties#getCoreBudgetMs()}），
 *       超预算的部分留给后台 {@code STOCK_DETAIL}/{@code INDEX_DETAIL} 任务，不在请求线程里硬等。</li>
 *   <li><b>落库的口径写死与 Python 一致</b>：日线 {@code adj_type=QFQ}、{@code source=eastmoney-kline}；
 *       估值 {@code source=eastmoney-valueanalysis}。不一致会让同一只票出现两条序列，
 *       而页面上看起来只是「数据变多了」。</li>
 * </ol>
 *
 * <p><b>财务/资金/指数权重不在这里抓</b>：那几类一次要 3–8 个请求，放进请求线程会把
 * 首屏拖到十几秒。这里只登记 {@code md_sync_job}，由 Python warehouse worker 取走。
 */
@Slf4j
@Service
public class OnDemandSyncService {

    /** 日线与 Python 同一个 source；换名字等于另起一条序列。 */
    static final String PRICE_SOURCE = "eastmoney-kline";

    /** 腾讯前复权日线 source，与 Python {@code warehouse.sources.tencent.SOURCE_KLINE} 完全一致。 */
    static final String TENCENT_PRICE_SOURCE = "tencent-kline";

    private static final int TENCENT_KLINE_PAGE_SIZE = 800;

    /** 本地已有长历史仅缺近期几个交易日时，增量追平日线根数与估值条数，避免重复拉 10 年全量。 */
    static final int INCREMENTAL_KLINE_LIMIT = 90;
    static final int INCREMENTAL_VALUATION_PAGE_SIZE = 40;
    private static final int INCREMENTAL_GAP_DAYS = 45;
    private static final int MIN_LONG_VALUATION_POINTS = 500;
    private static final long BENCHMARK_DATE_CACHE_MS = 10 * 60_000L;
    /** 前复权增量追平时重叠交易日收盘价相对偏差阈值（0.1%），超过即判定发生除权除息，须全量覆盖防断层。 */
    static final double QFQ_DRIFT_TOLERANCE = 0.001;

    /** 与 Python {@code automation/warehouse/sync/prices.py} 的 adj_type 一致。 */
    static final String ADJ_QFQ = "QFQ";

    static final String VALUATION_SOURCE = CodeLookupService.SOURCE_VALUEANALYSIS;

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    /** 行情缓存 60 秒：同一只票连点两下不该发两次请求，也不能拿昨天的价格当现价。 */
    private static final long QUOTE_CACHE_MS = 60_000L;

    /**
     * 少于这个根数就算「历史偏薄」。250 根只够一年分位，算不了 3/5 年年化；
     * 600 根 ≈ 2.4 年，低于它的已上市标的值得补一次全量历史。
     */
    static final int MIN_PRICE_HISTORY_BARS = 600;

    /** 补历史失败或源本身只有这么长时，6 小时内不再为同一只标的重复外呼。 */
    private static final long HISTORY_BACKFILL_TTL_MS = 6 * 60 * 60_000L;

    /** 上市不足这个年限的标的，历史短是正常的，不触发补历史。 */
    private static final int ESTABLISHED_YEARS = 3;

    private static final String PROVIDER_LOCAL = "local";

    private final MarketDataClient marketDataClient;
    private final AltQuoteSource altQuoteSource;
    private final StockValuationClient stockValuationClient;
    private final StockFinancialClient stockFinancialClient;
    private final WarehouseRepository repository;
    private final ScreenerCache cache;
    private final WarehouseProperties properties;
    private final IndexFundPool indexFundPool;

    @Autowired
    public OnDemandSyncService(MarketDataClient marketDataClient,
                               AltQuoteSource altQuoteSource,
                               StockValuationClient stockValuationClient,
                               StockFinancialClient stockFinancialClient,
                               WarehouseRepository repository,
                               ScreenerCache cache,
                               WarehouseProperties properties,
                               IndexFundPool indexFundPool) {
        this.marketDataClient = marketDataClient;
        this.altQuoteSource = altQuoteSource;
        this.stockValuationClient = stockValuationClient;
        this.stockFinancialClient = stockFinancialClient;
        this.repository = repository;
        this.cache = cache;
        this.properties = properties;
        this.indexFundPool = indexFundPool;
    }

    /** 兼容既有测试的 7 参构造器。 */
    public OnDemandSyncService(MarketDataClient marketDataClient,
                               AltQuoteSource altQuoteSource,
                               StockValuationClient stockValuationClient,
                               WarehouseRepository repository,
                               ScreenerCache cache,
                               WarehouseProperties properties,
                               IndexFundPool indexFundPool) {
        this(marketDataClient, altQuoteSource, stockValuationClient, null,
                repository, cache, properties, indexFundPool);
    }

    @Value("${screener.lookup-kline-limit:2600}")
    private int klineLimit = 2600;

    private final Map<String, CachedQuote> quoteCache = new ConcurrentHashMap<>();

    /** 标的 → 允许再次尝试补历史的时间点（epoch millis）。 */
    private final Map<String, Long> historyBackfillUntil = new ConcurrentHashMap<>();

    /** 标的 → 允许再次尝试直连补财报的时间点（防刚上市无季报标的每次点击都外呼）。 */
    private final Map<String, Long> financialBackfillUntil = new ConcurrentHashMap<>();

    private volatile LocalDate cachedBenchmarkTradeDate;
    private volatile long benchmarkDateReadAtMillis;

    /** 一次按需同步的报告。{@code quote} 可以为 null——那表示连本地缓存都没有。 */
    public record SyncReport(
            FactsSnapshot.Quote quote,
            DataStatus quoteStatus,
            String quoteNote,
            String name,
            String industry,
            LocalDate listDate,
            DataStatus priceStatus,
            String priceNote,
            DataStatus valuationStatus,
            String valuationNote,
            boolean syncPending,
            long retryAfterMs,
            /** 本轮是否真的从源拿到了新数据（行情/日线/估值任一）。 */
            boolean fetchedFromSource,
            List<String> notes
    ) {
        public boolean hasUsablePrice() {
            return quote != null && quote.price() != null;
        }
    }

    private record CachedQuote(FactsSnapshot.Quote quote, long atMillis, LocalDateTime cachedAt) {
    }

    private static final int MAX_LOCAL_CACHE_ENTRIES = 500;

    private void putBoundedQuote(String key, CachedQuote val) {
        if (quoteCache.size() >= MAX_LOCAL_CACHE_ENTRIES) {
            long cutoff = val.atMillis() - QUOTE_CACHE_MS;
            quoteCache.entrySet().removeIf(e -> e.getValue().atMillis() < cutoff);
            if (quoteCache.size() >= MAX_LOCAL_CACHE_ENTRIES) quoteCache.clear();
        }
        quoteCache.put(key, val);
    }

    private static void putBoundedDeadline(Map<String, Long> map, String key, long deadlineMs, long nowMs) {
        if (map.size() >= MAX_LOCAL_CACHE_ENTRIES) {
            map.entrySet().removeIf(e -> e.getValue() <= nowMs);
            if (map.size() >= MAX_LOCAL_CACHE_ENTRIES) map.clear();
        }
        map.put(key, deadlineMs);
    }

    static boolean isQuoteCacheFresh(CachedQuote cached, long nowMillis, LocalDateTime nowDateTime) {
        if (cached == null) return false;
        if (nowMillis - cached.atMillis() < QUOTE_CACHE_MS) {
            return true;
        }
        return ScreenerCache.isSameOffHoursWindow(cached.cachedAt(), nowDateTime);
    }

    public SyncReport sync(InstrumentCode instrument, String nameHint) {
        long deadline = System.nanoTime() + Math.max(500, properties.getCoreBudgetMs()) * 1_000_000L;
        List<String> notes = new ArrayList<>();
        LocalDateTime nowDateTime = LocalDateTime.now(SHANGHAI);
        LocalDate today = nowDateTime.toLocalDate();

        boolean syncPending = false;
        boolean fetchedFromSource = false;
        long retryAfterMs = 0;

        // ------------------------------------------------------------
        // 行情
        // ------------------------------------------------------------
        FactsSnapshot.Quote quote = null;
        DataStatus quoteStatus = DataStatus.EMPTY;
        String quoteNote = null;
        boolean eastmoneyAnsweredAbsent = false;
        // 源认出了这只代码、但报价字段不可用（缺价 / 字段漂移）。这与「查无此码」是两回事：
        // 前者要 503 并提示源结构可能变化，后者才是 404「换个代码」。
        boolean eastmoneyRecognized = false;
        // 身份信息只在这轮取到行情时才有。没有就留 null，由调用方保留仓库里的旧值。
        String name = null;
        String industry = null;
        LocalDate listDate = null;

        long quoteCheckMs = System.currentTimeMillis();
        CachedQuote cached = quoteCache.get(instrument.key());
        if (isQuoteCacheFresh(cached, quoteCheckMs, nowDateTime)) {
            quote = cached.quote();
            quoteStatus = DataStatus.OK;
            quoteNote = (quoteCheckMs - cached.atMillis() < QUOTE_CACHE_MS)
                    ? "行情来自 60 秒内缓存"
                    : "休市时段复用已缓存收盘行情，未重复外呼";
        }

        if (quote == null && properties.isOnDemandEnabled()) {
            String secid = MarketCodes.secid(instrument);
            if (secid != null && !cache.inCooldown(MarketDataClient.PROVIDER_EASTMONEY)) {
                try {
                    String raw = MarketCodes.stripExchange(instrument.rawCode());
                    StockRow row = marketDataClient.fetchQuotes(List.of(secid)).get(raw);
                    eastmoneyRecognized = row != null;
                    if (row != null && row.getPrice() != null) {
                        quote = fromStockRow(row, MarketDataClient.PROVIDER_EASTMONEY);
                        if (instrument.isEtf()) {
                            quote = enrichEtfIopv(quote, instrument);
                        }
                        quoteStatus = DataStatus.OK;
                        fetchedFromSource = true;
                        name = row.getName();
                        industry = row.getIndustry();
                        listDate = row.getListDate();
                        putBoundedQuote(instrument.key(),
                                new CachedQuote(quote, System.currentTimeMillis(), LocalDateTime.now(SHANGHAI)));
                    } else if (row != null) {
                        name = row.getName();
                        industry = row.getIndustry();
                        listDate = row.getListDate();
                        quoteNote = "行情源返回了这一只，但没有现价（可能停牌）";
                    } else {
                        eastmoneyAnsweredAbsent = true;
                        quoteNote = "东财行情里没有这只标的";
                    }
                } catch (MarketDataException.MarketDataRateLimitedException e) {
                    cache.enterCooldown(MarketDataClient.PROVIDER_EASTMONEY);
                    retryAfterMs = cooldownMs(MarketDataClient.PROVIDER_EASTMONEY);
                    quoteNote = "东财行情限流，冷却中不再外呼";
                    notes.add(quoteNote);
                } catch (RuntimeException e) {
                    quoteNote = "东财行情不可用（" + MarketDataClient.shortReason(e) + "）";
                    notes.add(quoteNote);
                }
            } else if (secid == null) {
                quoteNote = "这个代码在市场行情接口里没有稳定形态";
            } else {
                retryAfterMs = Math.max(retryAfterMs, cooldownMs(MarketDataClient.PROVIDER_EASTMONEY));
                quoteNote = "东财行情冷却中，本次未外呼";
            }

            // 兜底源。腾讯与新浪是独立配额，东财被拒时它们很可能还能用。
            // 这里**只在东财明确没给到（限流 / 不可达 / 没这一行）时**往下走，且绝不重试东财。
            String symbol = MarketCodes.quoteSymbol(instrument);
            boolean fallbackAnsweredAbsent = false;
            if (quote == null && symbol != null) {
                FallbackQuote tencent = tryFallbackQuote(instrument, symbol,
                        AltQuoteSource.PROVIDER_TENCENT, notes);
                FallbackQuote sina = tencent.quote() == null
                        ? tryFallbackQuote(instrument, symbol, AltQuoteSource.PROVIDER_SINA, notes)
                        : FallbackQuote.NONE;
                quote = tencent.quote() != null ? tencent.quote() : sina.quote();
                String fallbackName = tencent.quote() != null ? tencent.name() : sina.name();
                if (fallbackName != null && !fallbackName.isBlank()) {
                    name = fallbackName;
                }
                fallbackAnsweredAbsent = tencent.answeredAbsent() || sina.answeredAbsent();
                if (quote != null) {
                    quoteStatus = DataStatus.OK;
                    fetchedFromSource = true;
                    quoteNote = "行情取自" + providerLabel(quote.provider()) + "（东财没给到）";
                    putBoundedQuote(instrument.key(),
                            new CachedQuote(quote, System.currentTimeMillis(), LocalDateTime.now(SHANGHAI)));
                }
            }
            eastmoneyAnsweredAbsent = eastmoneyAnsweredAbsent || fallbackAnsweredAbsent;
        } else if (quote == null) {
            quoteNote = "按需取数已关闭，只读本地仓库";
        }

        // 本地最近收盘价兜底。它是真实数据，但**不是现价**——所以状态是 PARTIAL，
        // 页面必须能看出这一格来自仓库、是哪一天的。
        if (quote == null) {
            String sourceNote = quoteNote;
            quote = localQuote(instrument);
            if (quote != null) {
                quoteStatus = DataStatus.PARTIAL;
                // 保留上一次失败的原因（限流/不可达/字段缺失）。只写「没有返回报价」
                // 会把「东财正在冷却」这类可操作信息吞掉，页面看起来像源毫无原因地沉默了。
                String fallback = "使用本地最近收盘价（" + quote.asOf() + "）";
                quoteNote = sourceNote == null || sourceNote.isBlank()
                        ? "行情源本次没有返回报价，" + fallback
                        : sourceNote + "；" + fallback;
            } else {
                quoteStatus = DataStatus.FAILED;
                quoteNote = quoteNote == null ? "没有任何可用行情" : quoteNote;
            }
        }

        // ------------------------------------------------------------
        // 日线
        // ------------------------------------------------------------
        DataStatus priceStatus;
        String priceNote;
        String priceKey = instrument.key();
        String latestDate = repository.latestPriceDate(priceKey);
        long priceCount = repository.countPrices(priceKey);
        LocalDate benchmarkDate = authoritativeLatestTradeDate(today, nowDateTime);
        boolean fresh = isFresh(latestDate, properties.getPriceStaleTradingDays(), today, benchmarkDate);
        boolean priceFetched = false;
        long nowMillis = System.currentTimeMillis();
        boolean shortHistory = shouldBackfillHistory(priceKey, priceCount, listDate,
                today, nowMillis);

        if (priceCount > 0 && fresh && !shortHistory) {
            priceStatus = priceCount >= 250 ? DataStatus.OK : DataStatus.PARTIAL;
            priceNote = priceCount >= 250 ? null : "本地只有 " + priceCount + " 根日线，趋势指标不完整";
        } else {
            String secid = MarketCodes.secid(instrument);
            if (!properties.isOnDemandEnabled()) {
                priceStatus = priceCount > 0 ? DataStatus.PARTIAL : DataStatus.EMPTY;
                priceNote = priceCount > 0
                        ? "按需取数已关闭，本地日线未更新（最新 " + latestDate + "）"
                        : "按需取数已关闭，本地没有日线";
            } else if (secid == null) {
                priceStatus = priceCount > 0 ? DataStatus.PARTIAL : DataStatus.EMPTY;
                priceNote = "这个代码没有可用的日线接口形态";
            } else {
                List<String> lockedSources = safeExistingPriceSources(priceKey);
                boolean lockedToTencent = lockedSources.contains(TENCENT_PRICE_SOURCE)
                        && !lockedSources.contains(PRICE_SOURCE);
                boolean eastmoneyKlineCooling = cache.inCooldown(MarketDataClient.PROVIDER_EASTMONEY)
                        || cache.inCooldown(MarketDataClient.PROVIDER_EASTMONEY_KLINE);
                boolean incrementalKline = shouldUseIncrementalKline(priceCount, latestDate, shortHistory, today);
                int requestKlineLimit = incrementalKline ? INCREMENTAL_KLINE_LIMIT : klineLimit;

                if (!lockedToTencent && !eastmoneyKlineCooling && System.nanoTime() < deadline) {
                    if (shortHistory) {
                        // 先记冷却再发请求：即便源只回了 320 根，也不能让每次点击都再补一次。
                        putBoundedDeadline(historyBackfillUntil, priceKey, nowMillis + HISTORY_BACKFILL_TTL_MS, nowMillis);
                    }
                    MarketDataClient.KlineRowsOutcome outcome =
                            marketDataClient.fetchKlineRows(secid, requestKlineLimit);
                    if (outcome.ok()) {
                        List<MarketDataClient.KlineRow> rowsToPersist = outcome.rows();
                        boolean skipWriteForDrift = false;
                        if (incrementalKline && hasQfqDriftAgainstLocal(priceKey, PRICE_SOURCE, rowsToPersist)) {
                            log.info("检测到前复权除权漂移，升级全量刷新日线 instrument={} source={}", priceKey, PRICE_SOURCE);
                            if (System.nanoTime() < deadline && !cache.inCooldown(MarketDataClient.PROVIDER_EASTMONEY_KLINE)) {
                                MarketDataClient.KlineRowsOutcome fullOutcome =
                                        marketDataClient.fetchKlineRows(secid, klineLimit);
                                if (fullOutcome.ok() && !fullOutcome.rows().isEmpty()) {
                                    rowsToPersist = fullOutcome.rows();
                                    notes.add("检测到近期除权除息，已全量刷新前复权历史日线");
                                } else {
                                    if (fullOutcome.throttled()) {
                                        cache.enterCooldown(MarketDataClient.PROVIDER_EASTMONEY_KLINE);
                                        retryAfterMs = Math.max(retryAfterMs,
                                                cooldownMs(MarketDataClient.PROVIDER_EASTMONEY_KLINE));
                                    }
                                    skipWriteForDrift = true;
                                }
                            } else {
                                skipWriteForDrift = true;
                            }
                        }
                        if (skipWriteForDrift) {
                            priceStatus = DataStatus.PARTIAL;
                            priceNote = "检测到近期除权除息，待全量重刷前复权历史（本次跳过增量覆盖以防价格断层）";
                            syncPending = true;
                            notes.add(priceNote);
                        } else {
                            persistPrices(priceKey, rowsToPersist, PRICE_SOURCE);
                            priceFetched = true;
                            fetchedFromSource = true;
                            priceCount = Math.max(priceCount, rowsToPersist.size());
                            priceStatus = priceCount >= 250 ? DataStatus.OK : DataStatus.PARTIAL;
                            priceNote = priceCount >= 250 ? null : "拿到 " + priceCount + " 根日线，不足 250 根";
                        }
                    } else {
                        if (outcome.throttled()) {
                            // push2his 单独记子域冷却，避免误锁 push2 报价与 datacenter-web 估值/财报。
                            cache.enterCooldown(MarketDataClient.PROVIDER_EASTMONEY_KLINE);
                            retryAfterMs = Math.max(retryAfterMs,
                                    cooldownMs(MarketDataClient.PROVIDER_EASTMONEY_KLINE));
                        }
                        priceStatus = priceCount > 0 ? DataStatus.PARTIAL : DataStatus.FAILED;
                        priceNote = priceCount > 0
                                ? outcome.failureReason() + "，沿用本地日线（最新 " + latestDate + "）"
                                : outcome.failureReason();
                    }
                } else if (System.nanoTime() >= deadline) {
                    priceStatus = priceCount > 0 ? DataStatus.PARTIAL : DataStatus.SYNCING;
                    priceNote = "本次查询预算已用完，日线留到下一次更新";
                    syncPending = true;
                } else {
                    priceStatus = priceCount > 0 ? DataStatus.PARTIAL : DataStatus.FAILED;
                    priceNote = priceCount > 0
                            ? "东财日线冷却中，日线未更新（最新 " + latestDate + "）"
                            : "东财日线冷却中，本轮的日线没有取到";
                    if (eastmoneyKlineCooling) {
                        long klineWait = Math.max(cooldownMs(MarketDataClient.PROVIDER_EASTMONEY),
                                cooldownMs(MarketDataClient.PROVIDER_EASTMONEY_KLINE));
                        retryAfterMs = Math.max(retryAfterMs, klineWait);
                    }
                }

                // 腾讯前复权日线兜底（覆盖个股与沪深指数；ETF 由 InstrumentFactsService 经 EtfLiveKlineService 落 etf_price_history）。
                // 严守单源铁律：仅在 md_price_daily 尚未锁定 eastmoney-kline 时才写入 tencent-kline，绝不跨源拼接。
                boolean canTryTencentKline = !priceFetched
                        && !instrument.isEtf()
                        && !lockedSources.contains(PRICE_SOURCE)
                        && (quote != null || priceCount > 0 || !eastmoneyAnsweredAbsent)
                        && System.nanoTime() < deadline
                        && !cache.inCooldown(AltQuoteSource.PROVIDER_TENCENT);
                if (canTryTencentKline) {
                    String txSymbol = MarketCodes.quoteSymbol(instrument);
                    if (txSymbol != null) {
                        int txTargetLimit = incrementalKline
                                ? INCREMENTAL_KLINE_LIMIT
                                : (priceCount < MIN_PRICE_HISTORY_BARS ? klineLimit : TENCENT_KLINE_PAGE_SIZE);
                        List<MarketDataClient.KlineRow> txRows = fetchTencentKlinePaged(txSymbol, txTargetLimit);
                        if (!txRows.isEmpty()) {
                            boolean skipTxWriteForDrift = false;
                            if (incrementalKline && hasQfqDriftAgainstLocal(priceKey, TENCENT_PRICE_SOURCE, txRows)) {
                                log.info("检测到腾讯前复权除权漂移，升级全量刷新日线 instrument={}", priceKey);
                                if (System.nanoTime() < deadline && !cache.inCooldown(AltQuoteSource.PROVIDER_TENCENT)) {
                                    List<MarketDataClient.KlineRow> fullTx = fetchTencentKlinePaged(txSymbol, klineLimit);
                                    if (!fullTx.isEmpty()) {
                                        txRows = fullTx;
                                        notes.add("检测到近期除权除息，已全量刷新腾讯前复权历史日线");
                                    } else {
                                        skipTxWriteForDrift = true;
                                    }
                                } else {
                                    skipTxWriteForDrift = true;
                                }
                            }
                            if (skipTxWriteForDrift) {
                                priceStatus = DataStatus.PARTIAL;
                                priceNote = "检测到近期除权除息，待全量重刷前复权历史（本次跳过增量覆盖以防价格断层）";
                                syncPending = true;
                                notes.add(priceNote);
                            } else {
                                persistPrices(priceKey, txRows, TENCENT_PRICE_SOURCE);
                                priceFetched = true;
                                fetchedFromSource = true;
                                priceCount = Math.max(priceCount, txRows.size());
                                priceStatus = priceCount >= 250 ? DataStatus.OK : DataStatus.PARTIAL;
                                priceNote = "日线取自腾讯前复权兜底（共 " + txRows.size() + " 根）";
                            }
                        }
                    }
                }
                if (!priceFetched && priceNote != null && priceStatus != DataStatus.OK) {
                    notes.add(priceNote);
                }
            }
        }
        if (priceStatus == DataStatus.FAILED || priceStatus == DataStatus.SYNCING) {
            syncPending = true;
        }

        // ------------------------------------------------------------
        // 个股 PE/PB 历史
        // ------------------------------------------------------------
        DataStatus valuationStatus = DataStatus.NOT_APPLICABLE;
        String valuationNote = null;
        if (instrument.isStock()) {
            String raw = instrument.rawCode();
            Optional<WarehouseRows.ValuationPoint> latest =
                    repository.latestValuation(priceKey, VALUATION_SOURCE);
            LocalDate valRefDate = (benchmarkDate != null && benchmarkDate.isBefore(today)) ? benchmarkDate : today;
            boolean valuationFresh = latest
                    .map(v -> v.tradeDate() != null
                            && !v.tradeDate().isBefore(valRefDate.minusDays(7)))
                    .orElse(false);

            if (valuationFresh) {
                valuationStatus = DataStatus.OK;
            } else if (!properties.isOnDemandEnabled()) {
                valuationStatus = latest.isPresent() ? DataStatus.PARTIAL : DataStatus.EMPTY;
                valuationNote = "按需取数已关闭，估值历史未更新";
            } else if (cache.inCooldown(MarketDataClient.PROVIDER_EASTMONEY)
                    || cache.inCooldown(MarketDataClient.PROVIDER_EASTMONEY_DATACENTER)) {
                valuationStatus = latest.isPresent() ? DataStatus.PARTIAL : DataStatus.FAILED;
                valuationNote = "东财冷却中，估值历史未更新";
                long dcWait = Math.max(cooldownMs(MarketDataClient.PROVIDER_EASTMONEY),
                        cooldownMs(MarketDataClient.PROVIDER_EASTMONEY_DATACENTER));
                retryAfterMs = Math.max(retryAfterMs, dcWait);
            } else if (System.nanoTime() >= deadline) {
                valuationStatus = latest.isPresent() ? DataStatus.PARTIAL : DataStatus.SYNCING;
                valuationNote = "本次查询预算已用完，估值历史留到下一次更新";
                syncPending = true;
            } else {
                try {
                    boolean incrementalVal = shouldUseIncrementalValuation(latest, priceKey, today);
                    StockValuationClient.History history = incrementalVal
                            ? stockValuationClient.fetchRecentHistory(raw, INCREMENTAL_VALUATION_PAGE_SIZE)
                            : stockValuationClient.fetchHistory(raw);
                    if (history.ok() && !history.points().isEmpty()) {
                        persistValuations(priceKey, history.points());
                        valuationStatus = DataStatus.OK;
                        fetchedFromSource = true;
                        if (history.daysWithoutPe() > 0) {
                            valuationNote = history.daysWithoutPe() + " 个交易日没有 PE（亏损或未披露），已排除在分位之外";
                        }
                    } else {
                        valuationStatus = latest.isPresent() ? DataStatus.PARTIAL : DataStatus.EMPTY;
                        valuationNote = history.failureReason() == null
                                ? "估值分析源没有这只票的历史" : history.failureReason();
                    }
                } catch (MarketDataException.MarketDataRateLimitedException e) {
                    cache.enterCooldown(MarketDataClient.PROVIDER_EASTMONEY_DATACENTER);
                    retryAfterMs = Math.max(retryAfterMs, cooldownMs(MarketDataClient.PROVIDER_EASTMONEY_DATACENTER));
                    valuationStatus = latest.isPresent() ? DataStatus.PARTIAL : DataStatus.FAILED;
                    valuationNote = "东财估值分析限流，冷却中不再外呼";
                    notes.add(valuationNote);
                } catch (RuntimeException e) {
                    valuationStatus = latest.isPresent() ? DataStatus.PARTIAL : DataStatus.FAILED;
                    valuationNote = "估值历史不可用（" + MarketDataClient.shortReason(e) + "）";
                    notes.add(valuationNote);
                }
            }
        }

        // ------------------------------------------------------------
        // 个股多期财报直连按需补齐 + 后台任务（资金流/事件、指数权重）
        // ------------------------------------------------------------
        if (instrument.isStock()) {
            List<WarehouseRows.FinancialReport> existingFins =
                    repository.financialsAvailableAsOf(instrument.rawCode(), today, 4);
            boolean needFinSync = needsFinancialBackfill(existingFins, today);
            Long finSkipUntil = financialBackfillUntil.get(priceKey);
            boolean canFetchFinLive = needFinSync
                    && stockFinancialClient != null
                    && properties.isOnDemandEnabled()
                    && (finSkipUntil == null || finSkipUntil <= nowMillis)
                    && (quote != null || priceFetched || hasLocalPrice(priceKey) || !eastmoneyAnsweredAbsent)
                    && !cache.inCooldown(MarketDataClient.PROVIDER_EASTMONEY)
                    && !cache.inCooldown(MarketDataClient.PROVIDER_EASTMONEY_DATACENTER)
                    && System.nanoTime() < deadline;
            if (canFetchFinLive) {
                try {
                    StockFinancialClient.Outcome finOutcome =
                            stockFinancialClient.fetchReports(instrument.rawCode());
                    if (finOutcome != null && finOutcome.ok()) {
                        repository.upsertFinancials(finOutcome.reports());
                        fetchedFromSource = true;
                        existingFins = finOutcome.reports();
                        log.info("按需同步：写入 {} 期个股财报 code={}", finOutcome.reports().size(), instrument.rawCode());
                    } else {
                        putBoundedDeadline(financialBackfillUntil, priceKey, nowMillis + HISTORY_BACKFILL_TTL_MS, nowMillis);
                    }
                } catch (MarketDataException.MarketDataRateLimitedException e) {
                    cache.enterCooldown(MarketDataClient.PROVIDER_EASTMONEY_DATACENTER);
                    retryAfterMs = Math.max(retryAfterMs, cooldownMs(MarketDataClient.PROVIDER_EASTMONEY_DATACENTER));
                    notes.add("东财财务数据限流，冷却中不再外呼");
                } catch (RuntimeException e) {
                    log.warn("按需拉取个股财报异常 code={}：{}", instrument.rawCode(), MarketDataClient.shortReason(e));
                }
            }

            boolean financialsMissing = existingFins == null || existingFins.isEmpty();
            boolean moneyflowMissing = repository.moneyflow(instrument.rawCode(), 1).isEmpty();
            if (financialsMissing || moneyflowMissing) {
                // 当核心财报已在上面同步落库、仅缺辅助资金流时，仍异步入队后台补齐但不阻塞首屏核心六维评级。
                if (financialsMissing) {
                    syncPending = true;
                }
                if (properties.isOnDemandEnabled()) {
                    enqueueStockDetail(instrument, nameHint, today);
                }
            }
        } else {
            String indexCode = indexCodeOf(instrument);
            if (indexCode != null) {
                boolean profileMissing = repository.latestIndexProfile(indexCode).isEmpty();
                boolean weightsMissing = repository.latestIndustryWeights(indexCode).isEmpty();
                if (profileMissing || weightsMissing) {
                    syncPending = true;
                    if (properties.isOnDemandEnabled()) {
                        enqueueIndexDetail(indexCode, today);
                    }
                }
            }
        }

        boolean hasAnyPrice = priceFetched || hasLocalPrice(priceKey);
        if (!quoteStatus.usable() && !hasAnyPrice) {
            // 既没有现价、也没有本地日线：这一轮确实什么都给不出来。
            if (retryAfterMs > 0) {
                throw new MarketDataException.MarketDataRateLimitedException(
                        "行情源限流冷却中，约 " + Math.max(1, retryAfterMs / 60_000) + " 分钟后可再试"
                                + "（冷却期内不再外呼，免得把封禁推得更深）");
            }
            if (eastmoneyRecognized) {
                // 源认得这个代码，只是没有可用的报价字段。**不能回 404**：
                // 那会让人去改一个本来就对的代码，而真实原因是源结构变了或该标的停牌。
                throw new MarketDataException("行情源返回了 " + instrument.rawCode()
                        + "，但没有可用报价（可能停牌或源字段变化），本次未给出结论");
            }
            if (eastmoneyAnsweredAbsent) {
                throw new InstrumentNotFoundException("行情源查不到代码 " + instrument.rawCode()
                        + "，请确认代码是否正确");
            }
            throw new MarketDataException("行情源本次没有返回 "
                    + instrument.rawCode() + " 的报价，本次未查询");
        }

        return new SyncReport(quote, quoteStatus, quoteNote, name, industry, listDate,
                priceStatus, priceNote, valuationStatus, valuationNote,
                syncPending, retryAfterMs, fetchedFromSource, List.copyOf(notes));
    }

    // ------------------------------------------------------------------
    // 行情
    // ------------------------------------------------------------------

    /**
     * 兜底行情的一次尝试。
     *
     * @param quote          拿到的行情；没有就是 null
     * @param answeredAbsent 源**确实发过请求**且明确没有这一行。冷却中/不可达都算「没问」，
     *                       不能与「问了没有」混在一起——后者才能回 404
     */
    private record FallbackQuote(FactsSnapshot.Quote quote, boolean answeredAbsent, String name) {
        static final FallbackQuote NONE = new FallbackQuote(null, false, null);
    }

    private FallbackQuote tryFallbackQuote(InstrumentCode instrument, String symbol,
                                           String provider, List<String> notes) {
        if (cache.inCooldown(provider)) {
            return FallbackQuote.NONE;
        }
        try {
            Map<String, MarketDataClient.EtfQuote> got = AltQuoteSource.PROVIDER_SINA.equals(provider)
                    ? altQuoteSource.fetchSinaQuotesBySymbols(List.of(symbol))
                    : altQuoteSource.fetchTencentQuotesBySymbols(List.of(symbol));
            MarketDataClient.EtfQuote q = got.get(MarketCodes.stripExchange(instrument.rawCode()));
            if (q == null) {
                return new FallbackQuote(null, true, null);
            }
            if (q.price() == null || q.price().signum() <= 0) {
                return FallbackQuote.NONE;
            }
            return new FallbackQuote(new FactsSnapshot.Quote(provider, providerLabel(provider),
                    q.price(), q.pctChange(), q.amount(), q.turnoverRate(), q.marketCap(), q.peTtm(), q.pb(),
                    null, today(), q.iopv(), q.premiumRatePct()), false, q.name());
        } catch (MarketDataException.MarketDataRateLimitedException e) {
            cache.enterCooldown(provider);
            notes.add(providerLabel(provider) + "行情限流，转下一个源");
            return FallbackQuote.NONE;
        } catch (RuntimeException e) {
            notes.add(providerLabel(provider) + "行情不可用（" + MarketDataClient.shortReason(e) + "）");
            return FallbackQuote.NONE;
        }
    }

    private FactsSnapshot.Quote enrichEtfIopv(FactsSnapshot.Quote base, InstrumentCode instrument) {
        if (base == null || base.iopv() != null || altQuoteSource == null
                || cache.inCooldown(AltQuoteSource.PROVIDER_TENCENT)) {
            return base;
        }
        String symbol = MarketCodes.quoteSymbol(instrument);
        if (symbol == null) return base;
        try {
            Map<String, MarketDataClient.EtfQuote> got =
                    altQuoteSource.fetchTencentQuotesBySymbols(List.of(symbol));
            if (got == null) return base;
            MarketDataClient.EtfQuote tq = got.get(MarketCodes.stripExchange(instrument.rawCode()));
            if (tq != null && (tq.iopv() != null || tq.premiumRatePct() != null)) {
                return base.withIopv(tq.iopv(), tq.premiumRatePct());
            }
        } catch (MarketDataException.MarketDataRateLimitedException e) {
            cache.enterCooldown(AltQuoteSource.PROVIDER_TENCENT);
        } catch (RuntimeException ignored) {
            // IOPV 为增益参考字段，腾讯补充失败不影响主行情
        }
        return base;
    }

    private FactsSnapshot.Quote fromStockRow(StockRow row, String provider) {
        return new FactsSnapshot.Quote(provider, providerLabel(provider), row.getPrice(),
                row.getPctChange(), row.getAmount(), row.getTurnoverRate(), row.getTotalMarketCap(),
                row.getPeTtm(), row.getPb(), row.getDividendYield(), today());
    }

    /**
     * 本地最近收盘价拼出来的「行情」。
     *
     * <p>{@code asOf} 取自最后一根日线，不是今天：页面据此显示「数据日期」，
     * 拿今天去填会把一根三天前的收盘价说成现价。
     */
    private FactsSnapshot.Quote localQuote(InstrumentCode instrument) {
        Optional<WarehouseRows.PriceBar> price = repository.latestPrice(instrument.key(), ADJ_QFQ);
        if (price.isEmpty()) {
            return null;
        }
        WarehouseRows.PriceBar bar = price.get();
        BigDecimal pe = null;
        BigDecimal pb = null;
        BigDecimal dividendYield = null;
        if (instrument.isStock()) {
            Optional<WarehouseRows.ValuationPoint> v =
                    repository.latestValuation(instrument.key(), VALUATION_SOURCE);
            if (v.isPresent()) {
                pe = v.get().peTtm();
                pb = v.get().pbMrq();
                dividendYield = v.get().dividendYield();
            }
        }
        return new FactsSnapshot.Quote(PROVIDER_LOCAL, providerLabel(PROVIDER_LOCAL),
                bar.closePrice(), bar.pctChange(), bar.amount(), bar.turnoverRate(), null,
                pe, pb, dividendYield, bar.tradeDate());
    }

    // ------------------------------------------------------------------
    // 落库
    // ------------------------------------------------------------------

    private boolean hasQfqDriftAgainstLocal(
            String instrumentCode, String source, List<MarketDataClient.KlineRow> incoming) {
        if (incoming == null || incoming.isEmpty()) {
            return false;
        }
        try {
            List<WarehouseRows.PriceBar> local = repository.latestPrices(
                    instrumentCode, ADJ_QFQ, Math.max(INCREMENTAL_KLINE_LIMIT + 10, incoming.size() + 5));
            if (local == null || local.isEmpty()) {
                return false;
            }
            List<WarehouseRows.PriceBar> sameSource = local.stream()
                    .filter(b -> b != null && (b.source() == null || source.equals(b.source())))
                    .toList();
            return hasQfqAdjustmentDrift(sameSource, incoming);
        } catch (RuntimeException e) {
            log.debug("检测前复权除权漂移跳过 {}: {}", instrumentCode, e.getMessage());
            return false;
        }
    }

    /**
     * 纯函数：比对本地既有前复权日线与新增量拉回的日线在重叠交易日的收盘价偏差。
     * 分红/送转/拆分发生后，旧前复权价会被整体下调，重叠区旧日期偏差超过 {@value #QFQ_DRIFT_TOLERANCE} 即判定存在复权断层风险。
     */
    public static boolean hasQfqAdjustmentDrift(
            List<WarehouseRows.PriceBar> localBars, List<MarketDataClient.KlineRow> incomingRows) {
        if (localBars == null || localBars.isEmpty() || incomingRows == null || incomingRows.isEmpty()) {
            return false;
        }
        Map<LocalDate, BigDecimal> localClose = new LinkedHashMap<>();
        for (WarehouseRows.PriceBar bar : localBars) {
            if (bar != null && bar.tradeDate() != null
                    && bar.closePrice() != null && bar.closePrice().signum() > 0) {
                localClose.put(bar.tradeDate(), bar.closePrice());
            }
        }
        if (localClose.isEmpty()) {
            return false;
        }
        for (MarketDataClient.KlineRow row : incomingRows) {
            if (row == null || row.tradeDate() == null
                    || row.closePrice() == null || row.closePrice().signum() <= 0) {
                continue;
            }
            BigDecimal prev = localClose.get(row.tradeDate());
            if (prev == null || prev.signum() <= 0) {
                continue;
            }
            double relDiff = Math.abs(row.closePrice().doubleValue() - prev.doubleValue()) / prev.doubleValue();
            if (relDiff >= QFQ_DRIFT_TOLERANCE) {
                return true;
            }
        }
        return false;
    }

    private void persistPrices(String instrumentCode, List<MarketDataClient.KlineRow> rows, String source) {
        LocalDateTime fetchedAt = LocalDateTime.now(SHANGHAI);
        List<WarehouseRows.PriceBar> bars = new ArrayList<>(rows.size());
        for (MarketDataClient.KlineRow row : rows) {
            bars.add(new WarehouseRows.PriceBar(instrumentCode, row.tradeDate(), ADJ_QFQ,
                    row.openPrice(), row.highPrice(), row.lowPrice(), row.closePrice(),
                    row.volume(), row.amount(), row.turnoverRate(), row.pctChange(),
                    source, fetchedAt));
        }
        repository.upsertPrices(bars);
        log.info("按需同步：写入 {} 根日线 instrument={} source={}", bars.size(), instrumentCode, source);
    }

    private List<String> safeExistingPriceSources(String instrumentCode) {
        try {
            List<String> sources = repository.existingPriceSources(instrumentCode, ADJ_QFQ);
            return sources == null ? List.of() : sources;
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    /** 按日期向前翻页拉取腾讯前复权完整 OHLC 日线（单页上限 800 根）。 */
    private List<MarketDataClient.KlineRow> fetchTencentKlinePaged(String symbol, int targetLimit) {
        int want = Math.max(TENCENT_KLINE_PAGE_SIZE, targetLimit);
        int maxPages = Math.max(1, (want + TENCENT_KLINE_PAGE_SIZE - 1) / TENCENT_KLINE_PAGE_SIZE);
        Map<LocalDate, MarketDataClient.KlineRow> byDate = new TreeMap<>();
        LocalDate end = null;
        for (int page = 0; page < maxPages; page++) {
            if (cache.inCooldown(AltQuoteSource.PROVIDER_TENCENT)) {
                break;
            }
            MarketDataClient.KlineRowsOutcome outcome =
                    altQuoteSource.fetchTencentKlineRowsBySymbol(symbol, end, TENCENT_KLINE_PAGE_SIZE);
            if (outcome == null) {
                break;
            }
            if (!outcome.ok()) {
                if (outcome.throttled()) {
                    cache.enterCooldown(AltQuoteSource.PROVIDER_TENCENT);
                }
                break;
            }
            int before = byDate.size();
            LocalDate earliest = null;
            for (MarketDataClient.KlineRow row : outcome.rows()) {
                if (row == null || row.tradeDate() == null
                        || row.closePrice() == null || row.closePrice().signum() <= 0
                        || row.tradeDate().isAfter(LocalDate.now(SHANGHAI))) {
                    continue;
                }
                byDate.put(row.tradeDate(), row);
                if (earliest == null || row.tradeDate().isBefore(earliest)) {
                    earliest = row.tradeDate();
                }
            }
            if (earliest == null || byDate.size() == before || byDate.size() >= want
                    || outcome.rows().size() < TENCENT_KLINE_PAGE_SIZE) {
                break;
            }
            end = earliest.minusDays(1);
        }
        List<MarketDataClient.KlineRow> ordered = new ArrayList<>(byDate.values());
        return ordered.size() > want ? ordered.subList(ordered.size() - want, ordered.size()) : ordered;
    }

    /** 判断本地财报是否缺失、过期（>9个月）或缺少流动资产/年报深度（<4期）。 */
    static boolean needsFinancialBackfill(List<WarehouseRows.FinancialReport> existing, LocalDate today) {
        if (existing == null || existing.isEmpty()) {
            return true;
        }
        WarehouseRows.FinancialReport latest = existing.get(0);
        if (latest.reportDate() == null || latest.reportDate().isBefore(today.minusMonths(9))) {
            return true;
        }
        // 旧版 RPT_DMSK_FN_BALANCE 未抓流动资产与流动负债，若总资产有值但流动资产/流动负债均为空，主动补齐一次标准资产负债表。
        return latest.totalAssets() != null
                && latest.currentAssets() == null
                && latest.currentLiabilities() == null;
    }

    private void persistValuations(String instrumentCode, List<StockValuationClient.Point> points) {
        LocalDateTime fetchedAt = LocalDateTime.now(SHANGHAI);
        List<WarehouseRows.ValuationPoint> rows = new ArrayList<>(points.size());
        for (StockValuationClient.Point p : points) {
            if (p.tradeDate() == null) continue;
            if (p.peTtm() == null && p.pbMrq() == null && p.closePrice() == null) continue;
            rows.add(new WarehouseRows.ValuationPoint(instrumentCode, p.tradeDate(), p.peTtm(),
                    p.pbMrq(), null, null, p.closePrice(), null, VALUATION_SOURCE, fetchedAt));
        }
        repository.upsertValuations(rows);
        log.info("按需同步：写入 {} 条估值 instrument={}", rows.size(), instrumentCode);
    }

    // ------------------------------------------------------------------
    // 后台任务
    // ------------------------------------------------------------------

    private void enqueueStockDetail(InstrumentCode instrument, String nameHint, LocalDate today) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("stock_code", instrument.rawCode());
        if (nameHint != null && !nameHint.isBlank()) {
            payload.put("name", nameHint);
        }
        String jobKey = "STOCK_DETAIL:" + instrument.rawCode() + ":" + today;
        repository.enqueueJob(jobKey, "STOCK_DETAIL", 100, instrument.key(), json(payload));
    }

    private void enqueueIndexDetail(String indexCode, LocalDate today) {
        IndexFundPool.Fund fund = indexFundPool.byIndexCode(indexCode);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("index_code", indexCode);
        if (fund != null) {
            if (fund.csindexCode() != null) payload.put("csindex_code", fund.csindexCode());
            if (fund.danjuanCode() != null) payload.put("danjuan_code", fund.danjuanCode());
            if (fund.etfCode() != null) payload.put("etf_code", fund.etfCode());
            if (fund.category() != null) payload.put("category", fund.category());
        }
        String jobKey = "INDEX_DETAIL:" + indexCode + ":" + today;
        repository.enqueueJob(jobKey, "INDEX_DETAIL", 80, "INDEX:" + indexCode, json(payload));
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper PAYLOAD_JSON =
            new com.fasterxml.jackson.databind.ObjectMapper();

    /** 序列化任务 payload：过滤空值并由 Jackson 完整转义控制字符与引号。 */
    static String json(Map<String, Object> payload) {
        Map<String, String> clean = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : payload.entrySet()) {
            if (e.getValue() == null) continue;
            clean.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
        }
        try {
            return PAYLOAD_JSON.writeValueAsString(clean);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("序列化同步任务 payload 失败", e);
        }
    }

    // ------------------------------------------------------------------
    // 小工具
    // ------------------------------------------------------------------

    private boolean hasLocalPrice(String instrumentCode) {
        return repository.latestPrice(instrumentCode, ADJ_QFQ).isPresent();
    }

    private long cooldownMs(String provider) {
        long minutes = cache.cooldownRemainingMinutes(provider);
        return Math.max(0, minutes) * 60_000L;
    }

    private String indexCodeOf(InstrumentCode instrument) {
        if (instrument.isIndex()) {
            return instrument.rawCode();
        }
        IndexFundPool.Fund fund = indexFundPool.byEtfCode(instrument.rawCode());
        return fund == null ? null : fund.indexCode();
    }

    private static LocalDate today() {
        return LocalDate.now(SHANGHAI);
    }

    static String providerLabel(String provider) {
        if (provider == null) return "未知来源";
        return switch (provider) {
            case MarketDataClient.PROVIDER_EASTMONEY,
                 MarketDataClient.PROVIDER_EASTMONEY_KLINE,
                 MarketDataClient.PROVIDER_EASTMONEY_DATACENTER -> "东财";
            case AltQuoteSource.PROVIDER_TENCENT -> "腾讯";
            case AltQuoteSource.PROVIDER_SINA -> "新浪";
            case PROVIDER_LOCAL -> "本地仓库";
            default -> provider;
        };
    }

    /**
     * 日线是否还算新鲜。
     *
     * <p>按**工作日**算，不按自然日：周五的数据在周一开盘前仍然是最新交易日，
     * 按自然日算会把它判成「三天没更新」，每个周一早上都白抓一次。
     *
     * @param latest  最后一根日线的日期（ISO 字符串，可能为 null）
     * @param maxDays 允许落后几个交易日
     */
    static boolean isFresh(String latest, int maxDays, LocalDate today) {
        return isFresh(latest, maxDays, today, null);
    }

    /**
     * 结合市场权威最近交易日（基准 ETF 510300 / SH000300）判断新鲜度，防止春节/国庆长假误判过期并触发无效外呼。
     */
    static boolean isFresh(String latest, int maxDays, LocalDate today, LocalDate authoritativeLatestTradeDate) {
        if (latest == null || latest.isBlank() || today == null) {
            return false;
        }
        try {
            LocalDate parsed = LocalDate.parse(latest);
            if (authoritativeLatestTradeDate != null
                    && !authoritativeLatestTradeDate.isAfter(today)
                    && authoritativeLatestTradeDate.isAfter(today.minusDays(14))
                    && !parsed.isBefore(authoritativeLatestTradeDate)) {
                return true;
            }
            return tradingDaysBetween(parsed, today) <= Math.max(0, maxDays);
        } catch (RuntimeException e) {
            return false;
        }
    }

    static boolean shouldUseIncrementalKline(long priceCount, String latestDate, boolean shortHistory, LocalDate today) {
        if (shortHistory || priceCount < MIN_PRICE_HISTORY_BARS || latestDate == null || latestDate.isBlank()) {
            return false;
        }
        try {
            return !LocalDate.parse(latestDate).isBefore(today.minusDays(INCREMENTAL_GAP_DAYS));
        } catch (RuntimeException e) {
            return false;
        }
    }

    private boolean shouldUseIncrementalValuation(
            Optional<WarehouseRows.ValuationPoint> latest, String priceKey, LocalDate today) {
        if (latest.isEmpty() || latest.get().tradeDate() == null) {
            return false;
        }
        if (latest.get().tradeDate().isBefore(today.minusDays(INCREMENTAL_GAP_DAYS))) {
            return false;
        }
        try {
            return repository.countValuations(priceKey, VALUATION_SOURCE) >= MIN_LONG_VALUATION_POINTS;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private LocalDate authoritativeLatestTradeDate(LocalDate today, LocalDateTime now) {
        if (ScreenerCache.isTradingSession(now)) {
            return null;
        }
        long nowMs = System.currentTimeMillis();
        LocalDate cached = cachedBenchmarkTradeDate;
        if (cached != null && nowMs - benchmarkDateReadAtMillis < BENCHMARK_DATE_CACHE_MS) {
            return cached;
        }
        try {
            String d = repository.latestPriceDate("ETF:510300");
            if (d == null || d.isBlank()) {
                d = repository.latestPriceDate("INDEX:SH000300");
            }
            LocalDate parsed = (d == null || d.isBlank()) ? null : LocalDate.parse(d);
            cachedBenchmarkTradeDate = parsed;
            benchmarkDateReadAtMillis = nowMs;
            return parsed;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * 本地日线偏薄、且不是「刚上市所以当然短」时，是否值得主动补一次全量历史。
     *
     * <p>「最新一根是今天的」不等于「历史是完整的」：库里可能只有一年多的数据，
     * 3/5 年年化、3 年回撤都算不出来，而按需同步会因为「够新」一直跳过。
     * 这里只对已上市满 {@value #ESTABLISHED_YEARS} 年、且少于
     * {@value #MIN_PRICE_HISTORY_BARS} 根的标的补一次，并用 6 小时冷却兜住
     * 「源本身就只有这么长」的情况。
     */
    boolean shouldBackfillHistory(String priceKey, long priceCount, LocalDate listDate,
                                  LocalDate today, long nowMillis) {
        if (priceKey == null || priceCount <= 0 || priceCount >= MIN_PRICE_HISTORY_BARS) {
            return false;
        }
        if (listDate != null && today != null
                && listDate.isAfter(today.minusYears(ESTABLISHED_YEARS))) {
            return false;
        }
        Long until = historyBackfillUntil.get(priceKey);
        return until == null || until <= nowMillis;
    }

    /** 严格晚于 {@code from}、且不晚于 {@code to} 的工作日数。 */
    static int tradingDaysBetween(LocalDate from, LocalDate to) {
        if (from == null || to == null || !from.isBefore(to)) {
            return 0;
        }
        int days = 0;
        for (LocalDate d = from.plusDays(1); !d.isAfter(to); d = d.plusDays(1)) {
            DayOfWeek dow = d.getDayOfWeek();
            if (dow != DayOfWeek.SATURDAY && dow != DayOfWeek.SUNDAY) {
                days++;
            }
        }
        return days;
    }
}

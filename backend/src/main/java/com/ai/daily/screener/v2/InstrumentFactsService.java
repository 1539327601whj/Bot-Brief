package com.ai.daily.screener.v2;

import com.ai.daily.screener.EtfResearch;
import com.ai.daily.screener.IndustryMomentumRules;
import com.ai.daily.screener.MarketDataClient;
import com.ai.daily.screener.PricePositionCalculator;
import com.ai.daily.entity.EtfPriceHistory;
import com.ai.daily.entity.MarketValuationHistory;
import com.ai.daily.screener.EtfPriceSeriesSelector;
import com.ai.daily.screener.GlobalBenchmarkKlineDTO;
import com.ai.daily.screener.GlobalBenchmarkKlineRepository;
import com.ai.daily.screener.IndexFundPool;
import com.ai.daily.screener.KlinePeValuationResolver;
import com.ai.daily.screener.MarketQuotesKlineRepository;
import com.ai.daily.screener.OffPoolIndexClient;
import com.ai.daily.screener.OffPoolIndexResolver;
import com.ai.daily.screener.RollingPercentile;
import com.ai.daily.screener.ScreenerCache;
import com.ai.daily.screener.ScreenerPrefetchService;
import com.ai.daily.screener.StockRow;
import com.ai.daily.service.EtfPriceHistoryService;
import com.ai.daily.service.MarketValuationHistoryService;
import com.ai.daily.warehouse.InstrumentCode;
import com.ai.daily.warehouse.InstrumentResolver;
import com.ai.daily.warehouse.WarehouseProperties;
import com.ai.daily.warehouse.WarehouseRepository;
import com.ai.daily.warehouse.WarehouseRows;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 把本地仓库里的数据装配成一只标的的 {@link FactsSnapshot}。
 *
 * <p>这个类是 P3 与 P4 的接缝：**打分只读这里给的快照**，不再自己查库或外呼。
 * 所以每个域都必须把「值、状态、口径、数据日」四件事一起交出去，
 * 而不是只给一个 List 让上层猜「空列表到底是没数据还是失败了」。
 *
 * <p>个股与 ETF/指数共用一套事实结构，但数据来源不同：
 * 个股估值来自 {@code md_valuation_daily}（东财估值分析），
 * 指数/ETF 的 PE 分位来自 {@code market_valuation_history}（中证/蛋卷，按口径分开）。
 * **两条路绝不互相顶替**——混源分位正是旧页面上最难发现的一类错。
 */
@Slf4j
@Service
public class InstrumentFactsService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    /** P4 改打分规则时递增；快照 ID 随之变化，缓存自然失效。 */
    static final String RULES_VERSION = com.ai.daily.screener.v2.analysis.InvestmentAnalysisService.RULES_VERSION;

    private static final int PRICE_BARS = 2600;
    /** 读取最近 24 期（约 6 年）财报，保证覆盖最新一期季报及往前至少 3–5 年的 12 月年报基准以计算 3 年 CAGR。 */
    private static final int FINANCIAL_REPORTS = 24;
    private static final int MONEYFLOW_ROWS = 30;
    private static final int EVENT_ROWS = 50;
    private static final int MIN_VALUATION_POINTS = 500;
    /** 5 年年化至少需要 1000 根（1250×80%）；成立满 4 年而本地少于 1250 根时触发一次腾讯多页长历史补齐。 */
    private static final int MIN_FIVE_YEAR_ETF_BARS = 1250;

    private final InstrumentResolver resolver;
    private final OnDemandSyncService onDemandSyncService;
    private final WarehouseRepository repository;
    private final MarketValuationHistoryService valuationHistoryService;
    private final IndexFundPool indexFundPool;
    private final EtfPriceHistoryService etfPriceHistoryService;
    private final OffPoolIndexClient offPoolIndexClient;
    private final EtfLiveKlineService etfLiveKlineService;
    private final FundProfileClient fundProfileClient;
    private final ScreenerCache screenerCache;
    private final WarehouseProperties properties;
    private final EtfResearch etfResearch;
    private final FredRates fredRates;
    @Nullable
    private final ScreenerPrefetchService prefetchService;
    @Nullable
    private final MarketQuotesKlineRepository marketQuotesKlineRepository;
    @Nullable
    private final KlinePeValuationResolver klinePeValuationResolver;

    @Autowired
    public InstrumentFactsService(
            InstrumentResolver resolver,
            OnDemandSyncService onDemandSyncService,
            WarehouseRepository repository,
            MarketValuationHistoryService valuationHistoryService,
            IndexFundPool indexFundPool,
            EtfPriceHistoryService etfPriceHistoryService,
            OffPoolIndexClient offPoolIndexClient,
            EtfLiveKlineService etfLiveKlineService,
            FundProfileClient fundProfileClient,
            ScreenerCache screenerCache,
            WarehouseProperties properties,
            EtfResearch etfResearch,
            FredRates fredRates,
            @Nullable ScreenerPrefetchService prefetchService,
            @Nullable MarketQuotesKlineRepository marketQuotesKlineRepository,
            @Nullable KlinePeValuationResolver klinePeValuationResolver) {
        this.resolver = resolver;
        this.onDemandSyncService = onDemandSyncService;
        this.repository = repository;
        this.valuationHistoryService = valuationHistoryService;
        this.indexFundPool = indexFundPool;
        this.etfPriceHistoryService = etfPriceHistoryService;
        this.offPoolIndexClient = offPoolIndexClient;
        this.etfLiveKlineService = etfLiveKlineService;
        this.fundProfileClient = fundProfileClient;
        this.screenerCache = screenerCache;
        this.properties = properties;
        this.etfResearch = etfResearch;
        this.fredRates = fredRates;
        this.prefetchService = prefetchService;
        this.marketQuotesKlineRepository = marketQuotesKlineRepository;
        this.klinePeValuationResolver = klinePeValuationResolver;
    }

    /** 兼容既有 15 参构造器（历史单测零修改）。 */
    public InstrumentFactsService(
            InstrumentResolver resolver,
            OnDemandSyncService onDemandSyncService,
            WarehouseRepository repository,
            MarketValuationHistoryService valuationHistoryService,
            IndexFundPool indexFundPool,
            EtfPriceHistoryService etfPriceHistoryService,
            OffPoolIndexClient offPoolIndexClient,
            EtfLiveKlineService etfLiveKlineService,
            FundProfileClient fundProfileClient,
            ScreenerCache screenerCache,
            WarehouseProperties properties,
            EtfResearch etfResearch,
            FredRates fredRates,
            @Nullable ScreenerPrefetchService prefetchService,
            @Nullable MarketQuotesKlineRepository marketQuotesKlineRepository) {
        this(resolver, onDemandSyncService, repository, valuationHistoryService, indexFundPool,
                etfPriceHistoryService, offPoolIndexClient, etfLiveKlineService, fundProfileClient,
                screenerCache, properties, etfResearch, fredRates, prefetchService,
                marketQuotesKlineRepository, null);
    }

    /** 兼容既有 14 参构造器（历史单测零修改）。 */
    public InstrumentFactsService(
            InstrumentResolver resolver,
            OnDemandSyncService onDemandSyncService,
            WarehouseRepository repository,
            MarketValuationHistoryService valuationHistoryService,
            IndexFundPool indexFundPool,
            EtfPriceHistoryService etfPriceHistoryService,
            OffPoolIndexClient offPoolIndexClient,
            EtfLiveKlineService etfLiveKlineService,
            FundProfileClient fundProfileClient,
            ScreenerCache screenerCache,
            WarehouseProperties properties,
            EtfResearch etfResearch,
            FredRates fredRates,
            @Nullable ScreenerPrefetchService prefetchService) {
        this(resolver, onDemandSyncService, repository, valuationHistoryService, indexFundPool,
                etfPriceHistoryService, offPoolIndexClient, etfLiveKlineService, fundProfileClient,
                screenerCache, properties, etfResearch, fredRates, prefetchService, null);
    }

    /** 兼容既有 13 参构造器（历史单测零修改）。 */
    public InstrumentFactsService(
            InstrumentResolver resolver,
            OnDemandSyncService onDemandSyncService,
            WarehouseRepository repository,
            MarketValuationHistoryService valuationHistoryService,
            IndexFundPool indexFundPool,
            EtfPriceHistoryService etfPriceHistoryService,
            OffPoolIndexClient offPoolIndexClient,
            EtfLiveKlineService etfLiveKlineService,
            FundProfileClient fundProfileClient,
            ScreenerCache screenerCache,
            WarehouseProperties properties,
            EtfResearch etfResearch,
            FredRates fredRates) {
        this(resolver, onDemandSyncService, repository, valuationHistoryService, indexFundPool,
                etfPriceHistoryService, offPoolIndexClient, etfLiveKlineService, fundProfileClient,
                screenerCache, properties, etfResearch, fredRates, null, null);
    }

    /**
     * 本地估值库为空时现取中证/蛋卷历史的短期缓存。
     *
     * <p>键是「标的 + 口径」。只缓存 10 分钟：足够挡住用户连点，又不至于让盘中刚同步的
     * 新值被一份旧缓存压住。失败结果只缓存 1 分钟，网络抖一下不该把页面锁住十分钟。
     */
    private final Map<String, LiveValuation> liveValuations = new ConcurrentHashMap<>();

    private record LiveValuation(FactsSnapshot.Domain<FactsSnapshot.IndexValuation> domain,
                                 long expiresAt) {
    }

    private record CachedIndustryRadar(LocalDate snapDate, int rowCount,
                                       Map<String, IndustryMomentumRules.IndustryRow> byKey) {
    }

    private volatile CachedIndustryRadar cachedIndustryRadar;

    private Map<String, IndustryMomentumRules.IndustryRow> industryRadarByKey(
            MarketDataClient.UniverseSnapshot snap) {
        if (snap == null || snap.rows() == null || snap.rows().isEmpty()) {
            return Map.of();
        }
        CachedIndustryRadar hit = cachedIndustryRadar;
        if (hit != null && java.util.Objects.equals(hit.snapDate(), snap.tradeDate())
                && hit.rowCount() == snap.rows().size()) {
            return hit.byKey();
        }
        IndustryMomentumRules.RadarView radar = IndustryMomentumRules.evaluate(
                snap.tradeDate(), snap.rows(), null, List.of());
        Map<String, IndustryMomentumRules.IndustryRow> byKey = new LinkedHashMap<>();
        for (IndustryMomentumRules.IndustryRow r : radar.industries()) {
            byKey.put(normalizeIndustryKey(r.industry()), r);
        }
        Map<String, IndustryMomentumRules.IndustryRow> frozen = Map.copyOf(byKey);
        cachedIndustryRadar = new CachedIndustryRadar(snap.tradeDate(), snap.rows().size(), frozen);
        return frozen;
    }

    public FactsSnapshot snapshot(String rawCode) {
        InstrumentCode instrument = resolver.resolve(rawCode);
        OnDemandSyncService.SyncReport report = onDemandSyncService.sync(instrument, null);
        LocalDateTime evaluatedAt = LocalDateTime.now(SHANGHAI);
        LocalDate today = evaluatedAt.toLocalDate();

        FactsSnapshot.Domain<FactsSnapshot.FundProfile> fundProfile = fundProfile(instrument);
        WareHousIdentity identity = identity(instrument, report, fundProfile.data());

        // ------------------------------------------------------------------
        // 价格
        // ------------------------------------------------------------------
        List<WarehouseRows.PriceBar> prices =
                repository.latestPrices(instrument.key(), OnDemandSyncService.ADJ_QFQ, PRICE_BARS);
        List<WarehouseRows.PriceBar> volumePrices = prices;
        DataStatus priceStatus = report.priceStatus();
        String priceNote = report.priceNote();
        if (instrument.isEtf()) {
            // 代码查询的日线原先只走 md_price_daily（按需从东财拉）。但指数池 ETF 的
            // 日线每天 16:30 已经由 poller 预取进 etf_price_history（同一口径 QFQ），
            // 全行业 134 旗舰 ETF 与云端持仓也已同步持久化进 market_quotes_kline_daily。
            List<WarehouseRows.PriceBar> prefetched =
                    etfPrefetchedPrices(instrument, PRICE_BARS, today);
            List<WarehouseRows.PriceBar> marketPersisted =
                    marketQuotesPersistedPrices(instrument, PRICE_BARS);
            if (preferOver(marketPersisted, prefetched)) {
                prefetched = marketPersisted;
                if (volumePrices.isEmpty() || lastDate(marketPersisted).isAfter(lastDate(volumePrices))) {
                    volumePrices = marketPersisted;
                }
            }
            List<WarehouseRows.PriceBar> best =
                    preferOver(prefetched, prices) ? prefetched : prices;
            int staleGap = best.isEmpty() ? Integer.MAX_VALUE
                    : OnDemandSyncService.tradingDaysBetween(lastDate(best), today);

            // 池外 ETF 没有预取，池内旧预取若只有 800 根也不够算 5/10 年指标。这里现取腾讯日线并写回
            // etf_price_history。**只在历史不足（且非刚成立不足 4 年的新基金）或已陈旧时补**：否则每个用户点一下，
            // 都会为了「今天多了一根」重翻四页。
            LocalDate inception = fundProfile.data() == null ? null : fundProfile.data().inceptionDate();
            boolean establishedForFiveYear = inception == null || !inception.isAfter(today.minusYears(4));
            boolean fullHistory = best.size() < 500
                    || (establishedForFiveYear && best.size() < MIN_FIVE_YEAR_ETF_BARS);
            boolean liveFetched = false;
            if (fullHistory || staleGap > 5) {
                List<WarehouseRows.PriceBar> live =
                        etfLiveKlineService.fetchAndStore(instrument, report.name(), fullHistory);
                if (!live.isEmpty()) {
                    liveFetched = true;
                    if (volumePrices.isEmpty() || lastDate(live).isAfter(lastDate(volumePrices))) {
                        volumePrices = live;
                    }
                    // 落库后再读一次：让选源器在「新取的一页 + 旧的长序列」之间按同源规则挑，
                    // 而不是拿 800 根新数据盖掉本地已有的 2600 根历史。
                    List<WarehouseRows.PriceBar> reread =
                            etfPrefetchedPrices(instrument, PRICE_BARS, today);
                    prefetched = reread.isEmpty() ? live : reread;
                }
            }

            if (preferOver(prefetched, prices)) {
                prices = prefetched;
                priceStatus = prices.size() >= 250 ? DataStatus.OK : DataStatus.PARTIAL;
                priceNote = liveFetched
                        ? "日线由腾讯现取并已入库（前复权，" + prices.size() + " 根，截止 "
                        + lastDate(prices) + "）"
                        : "日线取自本地 ETF 持久化库（前复权，" + prices.size() + " 根，截止 "
                        + lastDate(prices) + "）";
            }
        } else if (instrument.isStock()) {
            List<WarehouseRows.PriceBar> marketPersisted = marketQuotesPersistedPrices(instrument, PRICE_BARS);
            if (preferOver(marketPersisted, prices)) {
                prices = marketPersisted;
                if (volumePrices.isEmpty() || lastDate(marketPersisted).isAfter(lastDate(volumePrices))) {
                    volumePrices = marketPersisted;
                }
                priceStatus = prices.size() >= 250 ? DataStatus.OK : DataStatus.PARTIAL;
                priceNote = "日线取自本地全量 K 线持久化库（腾讯前复权，" + prices.size() + " 根，截止 "
                        + lastDate(prices) + "）";
            }
        }
        if (prices.isEmpty()) {
            if (priceStatus.usable()) {
                // 报告说拿到了，读库却是空的：只能以库为准，不能把「有数据」写进快照。
                priceStatus = DataStatus.EMPTY;
                priceNote = "本地日线为空";
            }
        } else if (priceStatus == DataStatus.FAILED) {
            priceStatus = DataStatus.PARTIAL;
        }
        String priceAsOf = prices.isEmpty() ? null
                : prices.get(prices.size() - 1).tradeDate().toString();
        FactsSnapshot.Domain<List<WarehouseRows.PriceBar>> priceDomain =
                FactsSnapshot.Domain.of(prices, priceStatus, priceNote, priceAsOf);

        // ------------------------------------------------------------------
        // 个股估值序列
        // ------------------------------------------------------------------
        FactsSnapshot.Domain<List<WarehouseRows.ValuationPoint>> valuationDomain;
        if (instrument.isStock()) {
            List<WarehouseRows.ValuationPoint> points = repository.valuationSeries(instrument.key(),
                    OnDemandSyncService.VALUATION_SOURCE, today.minusYears(11));
            DataStatus status = report.valuationStatus();
            String note = report.valuationNote();
            if (points.isEmpty()) {
                if (status.usable()) {
                    status = DataStatus.EMPTY;
                    note = "本地估值历史为空";
                }
            } else if (points.size() < MIN_VALUATION_POINTS && !status.usable()) {
                status = DataStatus.PARTIAL;
                note = "本地估值历史只有 " + points.size() + " 条，分位仅供参考";
            } else if (points.size() < MIN_VALUATION_POINTS) {
                status = DataStatus.PARTIAL;
                note = "估值历史只有 " + points.size() + " 条（窗口自 "
                        + points.get(0).tradeDate() + " 起），不足 500 条";
            }
            String asOf = points.isEmpty() ? null
                    : points.get(points.size() - 1).tradeDate().toString();
            valuationDomain = FactsSnapshot.Domain.of(points, status, note, asOf);
        } else {
            valuationDomain = FactsSnapshot.Domain.notApplicable(
                    "指数/ETF 的估值分位来自指数估值源，不在个股估值表里");
        }

        // ------------------------------------------------------------------
        // 指数/ETF 估值分位
        // ------------------------------------------------------------------
        String indexCode = identity.indexCode();
        FactsSnapshot.Domain<FactsSnapshot.IndexValuation> indexValuation =
                indexValuation(instrument, indexCode, today);

        // ------------------------------------------------------------------
        // 财务 / 资金 / 指数画像 / 事件
        // ------------------------------------------------------------------
        FactsSnapshot.Domain<List<WarehouseRows.FinancialReport>> financials;
        FactsSnapshot.Domain<List<WarehouseRows.MoneyFlow>> moneyflow;
        FactsSnapshot.Domain<WarehouseRows.IndexProfile> profile;
        FactsSnapshot.Domain<List<WarehouseRows.IndustryWeight>> industry;
        if (instrument.isStock()) {
            List<WarehouseRows.FinancialReport> rows =
                    repository.financialsAvailableAsOf(instrument.rawCode(), today, FINANCIAL_REPORTS);
            financials = rows.isEmpty()
                    ? FactsSnapshot.Domain.of(rows, report.syncPending() ? DataStatus.SYNCING : DataStatus.EMPTY,
                    "财务数据" + (report.syncPending() ? "同步中，通常 10–30 秒" : "本地没有"), null)
                    : FactsSnapshot.Domain.ok(rows, rows.get(0).reportDate().toString());
            moneyflow = stocksMoneyflow(instrument, report);
            profile = FactsSnapshot.Domain.notApplicable("个股没有指数画像");
            industry = FactsSnapshot.Domain.notApplicable("个股没有指数行业权重");
        } else {
            financials = FactsSnapshot.Domain.notApplicable(
                    instrument.isEtf() ? "ETF 没有公司财务报表" : "指数没有公司财务报表");
            moneyflow = FactsSnapshot.Domain.notApplicable(
                    instrument.isEtf() ? "ETF 不提供个股资金流" : "指数不提供个股资金流");
            profile = indexProfile(indexCode, report);
            industry = indexIndustry(indexCode, report);
        }

        List<WarehouseRows.Event> events = repository.events(instrument.key(), EVENT_ROWS);
        FactsSnapshot.Domain<List<WarehouseRows.Event>> eventDomain = events.isEmpty()
                ? FactsSnapshot.Domain.of(events,
                report.syncPending() ? DataStatus.SYNCING : DataStatus.EMPTY,
                report.syncPending() ? "新闻/公告同步中" : "本地暂无新闻或公告", null)
                : FactsSnapshot.Domain.ok(events, events.get(0).publishedAt() == null
                ? null : events.get(0).publishedAt().toLocalDate().toString());

        EtfResearch.View research = null;
        if (instrument.isEtf() && isGoldFund(identity.identity().name(), fundProfile.data())) {
            research = EtfResearch.gold(fredRates, prices, preferVolumePrices(volumePrices, prices),
                    EtfResearch.completedDay(evaluatedAt), today);
        } else if (instrument.isEtf() && !isNonStockFund(fundProfile.data())) {
            LocalDate completedDay = EtfResearch.completedDay(evaluatedAt);
            EtfResearch.Earnings earnings = indexCode == null || indexCode.isBlank()
                    ? EtfResearch.missing("尚未匹配到跟踪指数")
                    : etfResearch.earnings(List.of(indexCode), today).getOrDefault(indexCode,
                            EtfResearch.missing("暂无成分股盈利数据"));
            Boolean lowPrice = EtfResearch.lowPrice(PricePositionCalculator.compute(prices.stream()
                    .filter(bar -> bar.tradeDate() != null && !bar.tradeDate().isAfter(completedDay))
                    .map(bar -> new PricePositionCalculator.Bar(bar.tradeDate(), bar.closePrice()))
                    .toList()), today);
            String name = identity.identity().name();
            boolean usIndex = "NDX".equals(indexCode) || "SP500".equals(indexCode)
                    || (name != null && name.matches(".*(?:纳指|纳斯达克|标普500|美国|美股).*"));
            research = EtfResearch.View.of(lowPrice, earnings,
                    EtfResearch.volume(preferVolumePrices(volumePrices, prices), completedDay),
                    usIndex ? EtfResearch.compareUsRates(fredRates, prices, completedDay) : null,
                    benchmark(instrument, indexCode, usIndex, prices, completedDay));
        }
        FactsSnapshot.PeerContext peerContext = instrument.isStock()
                ? buildPeerContext(instrument.rawCode(), identity.identity().industry(),
                report.quote(), financials.data(), today)
                : null;
        FactsSnapshot.IndexResearchContext indexContext = instrument.isIndex()
                ? buildIndexResearchContext(indexCode, industry.data(), today)
                : null;

        String snapshotId = snapshotId(instrument, priceAsOf, valuationDomain.asOf(),
                financials.asOf(), indexValuation.asOf(), fundProfile.asOf());
        if (research != null) {
            snapshotId = sha256(snapshotId + "|" + research).substring(0, 16);
        }
        if (peerContext != null) {
            snapshotId = sha256(snapshotId + "|peer:" + peerContext.snapshotDate() + ":" + peerContext.sampleCount())
                    .substring(0, 16);
        }
        if (indexContext != null) {
            snapshotId = sha256(snapshotId + "|idx:" + indexContext.snapshotDate() + ":"
                    + (indexContext.earnings() == null ? "na" : indexContext.earnings().state()))
                    .substring(0, 16);
        }
        String snapshotAt = LocalDateTime.now(SHANGHAI).toString();

        boolean syncPending = report.syncPending();
        if (instrument.isEtf() && indexCode == null && !prices.isEmpty()) {
            // 池外 ETF 的价格已经可用时，不要让「东财日线没取到」那条分支一直把
            // syncPending 留在 true——前端会据此每 45 秒再打一轮，而腾讯日线其实已经补上了。
            syncPending = false;
        }

        return new FactsSnapshot(rawCode.trim().toUpperCase(java.util.Locale.ROOT), instrument,
                identity.identity(),
                quoteDomain(report),
                fundProfile,
                priceDomain, valuationDomain, indexValuation, financials, moneyflow,
                profile, industry, eventDomain,
                syncPending, report.retryAfterMs(), !report.fetchedFromSource(),
                snapshotId, snapshotAt, research, peerContext, indexContext);
    }

    // ------------------------------------------------------------------
    // 零外呼行业同行与指数成份盈利/景气上下文（ADR-023）
    // ------------------------------------------------------------------

    private MarketDataClient.UniverseSnapshot loadLocalUniverseSnapshot(LocalDate today) {
        if (prefetchService != null) {
            try {
                Optional<MarketDataClient.UniverseSnapshot> snap = prefetchService.latestSnapshotUpTo(today, 45);
                if (snap.isPresent() && snap.get().rows() != null && !snap.get().rows().isEmpty()) {
                    return snap.get();
                }
            } catch (RuntimeException e) {
                log.debug("读取本地预取快照用于六维同行/行业评分跳过：{}", e.getMessage());
            }
        }
        if (screenerCache != null) {
            try {
                Optional<MarketDataClient.UniverseSnapshot> cached = screenerCache.universeOrStale();
                if (cached.isPresent() && cached.get().rows() != null && !cached.get().rows().isEmpty()) {
                    return cached.get();
                }
            } catch (RuntimeException ignored) {
            }
        }
        return null;
    }

    private FactsSnapshot.PeerContext buildPeerContext(
            String stockCode,
            String industryName,
            FactsSnapshot.Quote quote,
            List<WarehouseRows.FinancialReport> financials,
            LocalDate today) {
        if (industryName == null || industryName.isBlank()) {
            return null;
        }
        MarketDataClient.UniverseSnapshot snap = loadLocalUniverseSnapshot(today);
        if (snap == null || snap.rows() == null || snap.rows().isEmpty()) {
            return null;
        }
        String targetInd = industryName.trim();
        List<StockRow> peers = new ArrayList<>();
        StockRow selfInSnap = null;
        for (StockRow r : snap.rows()) {
            if (r == null || r.isEtf()) continue;
            if (r.getCode() != null && r.getCode().equals(stockCode)) {
                selfInSnap = r;
            }
            String ind = r.getIndustry() == null ? "" : r.getIndustry().trim();
            if (!targetInd.equals(ind)) continue;
            String n = r.getName() == null ? "" : r.getName().toUpperCase(java.util.Locale.ROOT);
            if (n.contains("ST") || n.contains("退")) continue;
            peers.add(r);
        }
        if (peers.size() < IndustryMomentumRules.MIN_INDUSTRY_SAMPLES) {
            return null;
        }

        WarehouseRows.FinancialReport latestFin =
                financials != null && !financials.isEmpty() ? financials.get(0) : null;
        BigDecimal selfPe = selfInSnap != null && selfInSnap.getPeTtm() != null && selfInSnap.getPeTtm().signum() > 0
                ? selfInSnap.getPeTtm()
                : (quote != null && quote.peTtm() != null && quote.peTtm().signum() > 0 ? quote.peTtm() : null);
        BigDecimal selfGrowth = selfInSnap != null && selfInSnap.getRevenueGrowth() != null
                ? selfInSnap.getRevenueGrowth()
                : (latestFin == null ? null : latestFin.revenueYoy());
        BigDecimal selfRoe = selfInSnap != null && selfInSnap.getRoe() != null
                ? selfInSnap.getRoe()
                : (latestFin == null ? null : latestFin.roe());

        List<BigDecimal> peerPes = peers.stream()
                .map(StockRow::getPeTtm)
                .filter(v -> v != null && v.signum() > 0 && v.compareTo(BigDecimal.valueOf(300)) <= 0)
                .toList();
        List<BigDecimal> peerGrowths = peers.stream()
                .map(StockRow::getRevenueGrowth)
                .filter(java.util.Objects::nonNull)
                .toList();
        List<BigDecimal> peerRoes = peers.stream()
                .map(StockRow::getRoe)
                .filter(java.util.Objects::nonNull)
                .toList();

        BigDecimal peRank = rankPercentile(selfPe, peerPes, true);
        BigDecimal growthRank = rankPercentile(selfGrowth, peerGrowths, false);
        BigDecimal roeRank = rankPercentile(selfRoe, peerRoes, false);

        IndustryMomentumRules.RadarView radar = IndustryMomentumRules.evaluate(
                snap.tradeDate(), snap.rows(), null, List.of());
        IndustryMomentumRules.IndustryRow indRow = radar.industries().stream()
                .filter(ir -> targetInd.equals(ir.industry()))
                .findFirst()
                .orElse(null);

        if (peRank == null && growthRank == null && roeRank == null && indRow == null) {
            return null;
        }
        return new FactsSnapshot.PeerContext(
                targetInd,
                peers.size(),
                peRank,
                growthRank,
                roeRank,
                indRow == null ? null : indRow.medianChange60d(),
                indRow == null ? null : indRow.dualExpandingRatioPct(),
                indRow == null ? null : indRow.stage(),
                indRow == null ? null : indRow.stageLabel(),
                snap.tradeDate()
        );
    }

    private FactsSnapshot.IndexResearchContext buildIndexResearchContext(
            String indexCode,
            List<WarehouseRows.IndustryWeight> weights,
            LocalDate today) {
        if (indexCode == null || indexCode.isBlank()) {
            return null;
        }
        EtfResearch.Earnings earnings = null;
        if (etfResearch != null) {
            try {
                earnings = etfResearch.earnings(List.of(indexCode), today).get(indexCode);
            } catch (RuntimeException e) {
                log.debug("读取指数成分股盈利跳过 indexCode={}：{}", indexCode, e.getMessage());
            }
        }

        BigDecimal weightedMom60 = null;
        BigDecimal weightedExp = null;
        BigDecimal matchedWeight = BigDecimal.ZERO;
        LocalDate snapDate = null;
        String industryNote = null;

        if (weights != null && !weights.isEmpty()) {
            MarketDataClient.UniverseSnapshot snap = loadLocalUniverseSnapshot(today);
            if (snap != null && snap.rows() != null && !snap.rows().isEmpty()) {
                snapDate = snap.tradeDate();
                Map<String, IndustryMomentumRules.IndustryRow> byKey = industryRadarByKey(snap);
                BigDecimal momSum = BigDecimal.ZERO;
                BigDecimal momW = BigDecimal.ZERO;
                BigDecimal expSum = BigDecimal.ZERO;
                BigDecimal expW = BigDecimal.ZERO;
                for (WarehouseRows.IndustryWeight iw : weights) {
                    if (iw == null || iw.industryName() == null || iw.weight() == null
                            || iw.weight().signum() <= 0) {
                        continue;
                    }
                    IndustryMomentumRules.IndustryRow matched = matchIndustryRow(iw.industryName(), byKey);
                    if (matched == null) continue;
                    matchedWeight = matchedWeight.add(iw.weight());
                    if (matched.medianChange60d() != null) {
                        momSum = momSum.add(matched.medianChange60d().multiply(iw.weight()));
                        momW = momW.add(iw.weight());
                    }
                    if (matched.dualExpandingRatioPct() != null) {
                        expSum = expSum.add(matched.dualExpandingRatioPct().multiply(iw.weight()));
                        expW = expW.add(iw.weight());
                    }
                }
                if (matchedWeight.compareTo(BigDecimal.valueOf(20)) >= 0) {
                    if (momW.signum() > 0) {
                        weightedMom60 = momSum.divide(momW, 2, RoundingMode.HALF_UP);
                    }
                    if (expW.signum() > 0) {
                        weightedExp = expSum.divide(expW, 1, RoundingMode.HALF_UP);
                    }
                    industryNote = "按指数行业权重匹配本地快照（已匹配权重 "
                            + matchedWeight.setScale(1, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
                            + "%，截面日 " + snapDate + "）";
                }
            }
        }

        if ((earnings == null || "UNCONFIRMED".equals(earnings.state()))
                && weightedMom60 == null && weightedExp == null) {
            return null;
        }
        return new FactsSnapshot.IndexResearchContext(
                earnings, weightedMom60, weightedExp,
                matchedWeight.signum() > 0 ? matchedWeight.setScale(1, RoundingMode.HALF_UP) : null,
                snapDate, industryNote);
    }

    /** 0~100 百分位排名（100 = 同行最优；lowerIsBetter=true 时越小越接近 100）。 */
    static BigDecimal rankPercentile(BigDecimal target, List<BigDecimal> sample, boolean lowerIsBetter) {
        if (target == null || sample == null || sample.size() < IndustryMomentumRules.MIN_INDUSTRY_SAMPLES) {
            return null;
        }
        int betterOrEqual = 0;
        for (BigDecimal v : sample) {
            int cmp = target.compareTo(v);
            if (lowerIsBetter ? cmp <= 0 : cmp >= 0) {
                betterOrEqual++;
            }
        }
        return BigDecimal.valueOf(betterOrEqual * 100.0 / sample.size())
                .setScale(1, RoundingMode.HALF_UP);
    }

    private static String normalizeIndustryKey(String name) {
        if (name == null) return "";
        return name.trim().replaceAll("(?:行业|制造|服务|产业|板块)$", "");
    }

    private static IndustryMomentumRules.IndustryRow matchIndustryRow(
            String indexIndustryName, Map<String, IndustryMomentumRules.IndustryRow> byKey) {
        String key = normalizeIndustryKey(indexIndustryName);
        if (key.isEmpty()) return null;
        IndustryMomentumRules.IndustryRow exact = byKey.get(key);
        if (exact != null) return exact;
        if (key.length() >= 2) {
            for (Map.Entry<String, IndustryMomentumRules.IndustryRow> e : byKey.entrySet()) {
                if (e.getKey().length() >= 2 && (e.getKey().contains(key) || key.contains(e.getKey()))) {
                    return e.getValue();
                }
            }
        }
        return null;
    }

    // ------------------------------------------------------------------
    // 身份
    // ------------------------------------------------------------------

    private record WareHousIdentity(FactsSnapshot.Identity identity, String indexCode) {
    }

    private static boolean isNonStockFund(FactsSnapshot.FundProfile profile) {
        return profile != null && profile.fundType() != null
                && profile.fundType().matches(".*(?:债券|货币|商品|黄金|REIT).*");
    }

    private static boolean isGoldFund(String name, FactsSnapshot.FundProfile profile) {
        String labels = (name == null ? "" : name) + " "
                + (profile == null || profile.trackingTarget() == null ? "" : profile.trackingTarget());
        return labels.matches(".*(?:黄金|上海金|Au99\\.99).*")
                && !labels.matches(".*(?:黄金股|黄金产业|金矿).*");
    }

    private WareHousIdentity identity(InstrumentCode instrument, OnDemandSyncService.SyncReport report,
                                      FactsSnapshot.FundProfile fundProfile) {
        Optional<WarehouseRows.Instrument> stored = repository.findInstrument(instrument.key());
        WarehouseRows.Instrument row = stored.orElse(null);

        String name = firstNonBlank(row == null ? null : row.name(), report.name());
        String industry = firstNonBlank(row == null ? null : row.industry(), report.industry());
        String industryCode = row == null ? null : row.industryCode();
        String trackingIndex = row == null ? null : normalizeTrackingIndex(row.trackingIndexCode());
        if (instrument.isEtf()
                && (trackingIndex == null || indexFundPool.byIndexCode(trackingIndex) == null)) {
            // 库里存的跟踪指数可能不是池子的 indexCode 形态（如旧写入的 INDEX:SH000300），
            // 撇不进池子时再按 ETF 代码回查一次；否则估值、股息率、行业权重会一起查空。
            IndexFundPool.Fund fund = indexFundPool.byEtfCode(instrument.rawCode());
            if (fund != null) {
                trackingIndex = fund.indexCode();
            } else if (trackingIndex == null && fundProfile != null) {
                trackingIndex = matchTrackingTarget(fundProfile.trackingTarget());
            }
        }
        LocalDate listDate = row != null && row.listDate() != null ? row.listDate() : report.listDate();
        String status = row == null || row.status() == null ? "ACTIVE" : row.status();

        boolean newlyMatchedTracking = stored.isPresent()
                && (row.trackingIndexCode() == null || row.trackingIndexCode().isBlank())
                && trackingIndex != null;
        if (stored.isEmpty() || name != null && (row.name() == null || row.name().isBlank()) || newlyMatchedTracking) {
            // 只补身份，不覆盖已有值：COALESCE 在 SQL 里守着，这里给全量快照即可。
            repository.upsertInstrument(new WarehouseRows.Instrument(instrument.key(),
                    instrument.assetType(), instrument.market(), instrument.rawCode(), name,
                    row == null ? null : row.aliases(), industry, industryCode, trackingIndex,
                    listDate, status, "java-on-demand", LocalDateTime.now(SHANGHAI)));
        }

        String indexCode = instrument.isIndex() ? instrument.rawCode() : trackingIndex;
        FactsSnapshot.Identity identity = new FactsSnapshot.Identity(
                instrument.rawCode(), instrument.assetType(), instrument.market(), name,
                industry, industryCode, trackingIndex, listDate, status, sectorProfile(industry));
        return new WareHousIdentity(identity, indexCode);
    }

    private static final Map<String, String> TRACKING_ALIAS_TO_INDEX = Map.ofEntries(
            Map.entry("纳斯达克100", "NDX"),
            Map.entry("NASDAQ-100", "NDX"),
            Map.entry("NASDAQ100", "NDX"),
            Map.entry("纳指100", "NDX"),
            Map.entry("标准普尔500", "SP500"),
            Map.entry("标普500", "SP500"),
            Map.entry("德国DAX30", "GDAXI"),
            Map.entry("DAX", "GDAXI"),
            Map.entry("科创板50", "SH000688"),
            Map.entry("科创50", "SH000688"),
            Map.entry("科创板100", "SH000698"),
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

    String matchTrackingTarget(String target) {
        if (target == null || target.isBlank()) return null;
        String key = trackingName(target);
        if (key.isEmpty()) return null;
        List<String> exact = indexFundPool.funds().stream()
                .filter(fund -> key.equals(trackingName(fund.tracking()))
                        || key.equals(trackingName(fund.indexName())))
                .map(IndexFundPool.Fund::indexCode).distinct().toList();
        if (exact.size() == 1) {
            return exact.get(0);
        }

        // 国证 / 中华交易服务 等非中证同主题指数与池内中证指数并非同一编制口径，绝不混同冒充。
        String trimmed = target.replaceAll("\\s+", "");
        if (trimmed.startsWith("国证") || trimmed.startsWith("中华交易服务")) {
            return null;
        }

        String canonical = canonicalTrackingKey(target);
        if (canonical.isEmpty()) return null;

        String aliased = TRACKING_ALIAS_TO_INDEX.get(canonical);
        if (aliased != null && indexFundPool.byIndexCode(aliased) != null) {
            return aliased;
        }

        List<String> canonicalMatches = indexFundPool.funds().stream()
                .filter(fund -> canonical.equals(canonicalTrackingKey(fund.tracking()))
                        || canonical.equals(canonicalTrackingKey(fund.indexName())))
                .map(IndexFundPool.Fund::indexCode).distinct().toList();
        return canonicalMatches.size() == 1 ? canonicalMatches.get(0) : null;
    }

    private static String trackingName(String value) {
        return value == null ? "" : value.replaceAll("\\s+", "")
                .replaceAll("[（(](?:价格|净收益|全收益|港元|人民币|美元|HKD|CNY|USD)[)）]$", "")
                .replaceFirst("指数$", "")
                .replaceAll("[（(](?:价格|净收益|全收益|港元|人民币|美元|HKD|CNY|USD)[)）]$", "");
    }

    private static String canonicalTrackingKey(String value) {
        if (value == null) return "";
        String s = trackingName(value)
                .replaceAll("[（(][^）)]*[）)]", "")
                .toUpperCase(java.util.Locale.ROOT);
        s = s.replaceFirst("^(?:中证全指|中证|上证|深证)", "");
        s = s.replaceAll("(?:成份|成分|主题|产业|行业|指数|指)$", "");
        s = s.replaceAll("(?:成份|成分|主题)$", "");
        return s;
    }

    private static List<WarehouseRows.PriceBar> preferVolumePrices(List<WarehouseRows.PriceBar> volume,
                                                                   List<WarehouseRows.PriceBar> price) {
        if (!volume.isEmpty() && (price.isEmpty() || !lastDate(volume).isBefore(lastDate(price)))) {
            return volume;
        }
        return price;
    }

    private EtfResearch.Benchmark benchmark(InstrumentCode instrument, String indexCode, boolean usIndex,
                                            List<WarehouseRows.PriceBar> prices, LocalDate today) {
        IndexFundPool.Fund tracked = indexCode == null ? null : indexFundPool.byIndexCode(indexCode);
        boolean chinaA = tracked != null && ("broad".equals(tracked.category())
                || "sector".equals(tracked.category()) || "strategy".equals(tracked.category())
                || "theme".equals(tracked.category()));
        if ((!usIndex && !chinaA) || prices.size() < 21) return null;
        String code = usIndex ? "513500" : "510300";
        String label = usIndex ? "标普500ETF" : "沪深300ETF";
        if (code.equals(instrument.rawCode()) || (usIndex ? "SP500" : "SH000300").equals(indexCode)) {
            return null;
        }
        InstrumentCode benchmark = InstrumentCode.etf(code, "SH");
        return EtfResearch.compareBenchmark(code, label, prices,
                etfPrefetchedPrices(benchmark, 60, today), today);
    }

    /**
     * 把 md_instrument.tracking_index_code 收敛成指数池的 indexCode 形态。
     *
     * <p>盘后同步（{@code automation/warehouse/sync/instruments.py}）写的是
     * {@code INDEX:SH000300} 这种带资产类型的库键，而指数池、估值历史、指数画像都用
     * 裸的 {@code SH000300}。不剥掉前缀，按池子查找会全部落空：估值维直接丢分，
     * 股息率和行业权重也一起查不到。只剥 {@code INDEX:}，未知形态交给调用方按 ETF 回查。
     */
    static String normalizeTrackingIndex(String stored) {
        if (stored == null || stored.isBlank()) {
            return null;
        }
        String value = stored.strip().toUpperCase(java.util.Locale.ROOT);
        String prefix = InstrumentCode.INDEX + ":";
        if (value.startsWith(prefix)) {
            value = value.substring(prefix.length()).strip();
        }
        return value.isEmpty() ? null : value;
    }

    /**
     * 行业分组的粗口径，供 P4 的金融/地产特例使用。
     *
     * <p>这里**只按东财行业名做关键词判断**，不是严格分类；判断不出返回 null，
     * P4 会走通用模板。猜错分组比不分组更糟——银行按通用模板算资产负债率会被判成「高风险」。
     */
    static String sectorProfile(String industry) {
        if (industry == null || industry.isBlank()) {
            return null;
        }
        String name = industry.trim();
        if (name.contains("银行") || name.contains("保险") || name.contains("证券")
                || name.contains("多元金融")) {
            return "FINANCIAL";
        }
        if (name.contains("房地产") || name.contains("地产")) {
            return "REAL_ESTATE";
        }
        if (name.contains("煤炭") || name.contains("钢铁") || name.contains("有色")
                || name.contains("化工") || name.contains("石油")) {
            return "CYCLICAL";
        }
        return "GENERAL";
    }

    /**
     * 本地预取库里的 ETF 日线，按 {@link EtfPriceSeriesSelector} 选出一条同源序列。
     *
     * <p>只用于 ETF；库里的唯一键含 {@code source}，同一天可能同时有东财行与腾讯行，
     * 必须选源后再用，否则曲线会在中间静默换源。表是空的或读库失败都返回空列表——
     * 调用方据此保留原来的 md_price_daily 结果，绝不拿默认值顶上。
     */
    private List<WarehouseRows.PriceBar> etfPrefetchedPrices(InstrumentCode instrument, int limit,
                                                             LocalDate today) {
        try {
            List<EtfPriceHistory> rows = etfPriceHistoryService.latestBatch(
                    List.of(instrument.rawCode()), limit <= 60 ? today.minusDays(100) : today.minusYears(11),
                    EtfPriceHistoryService.QFQ);
            if (rows.isEmpty()) {
                return List.of();
            }
            List<EtfPriceSeriesSelector.Point> points = new ArrayList<>(rows.size());
            for (EtfPriceHistory row : rows) {
                points.add(new EtfPriceSeriesSelector.Point(
                        row.getTradeDate(), row.getClose(), row.getSource(),
                        row.getAdjustmentType()));
            }
            // 用 selectPoints 而不是 select：后者只剩收盘价，会把 open/high/low 全部丢掉。
            // 技术指标与买区里涉及高低价的计算会因此退化成只看收盘价，而页面上看不出。
            List<EtfPriceSeriesSelector.Point> chosen =
                    EtfPriceSeriesSelector.selectPoints(points, limit);
            if (chosen.isEmpty()) {
                return List.of();
            }
            String source = chosen.get(0).source();
            Map<LocalDate, EtfPriceHistory> byDate = new LinkedHashMap<>();
            for (EtfPriceHistory row : rows) {
                if (row.getSource() != null && source.equals(row.getSource().trim())) {
                    byDate.put(row.getTradeDate(), row);
                }
            }
            List<WarehouseRows.PriceBar> out = new ArrayList<>(chosen.size());
            for (EtfPriceSeriesSelector.Point point : chosen) {
                EtfPriceHistory row = byDate.get(point.date());
                if (row == null) {
                    continue;
                }
                out.add(new WarehouseRows.PriceBar(instrument.key(), row.getTradeDate(),
                        EtfPriceHistoryService.QFQ, row.getOpen(), row.getHigh(), row.getLow(),
                        row.getClose(), null, null, null, null, row.getSource(), row.getFetchedAt()));
            }
            return out;
        } catch (RuntimeException e) {
            log.warn("读 ETF 预取日线失败 code={}：{}", instrument.rawCode(), e.toString());
            return List.of();
        }
    }

    /**
     * 复用市场行情 K 线终端的 138 旗舰 ETF PE 估值解析器（涵盖国证官网 1,483 只指数、日经 225 官方 PER、
     * 中证官网动态匹配及蛋卷目录），消除「行情页有官方 PE、代码查询页报未覆盖」的跨页割裂。
     */
    @Nullable
    private FactsSnapshot.Domain<FactsSnapshot.IndexValuation> resolveViaKlinePeResolver(
            InstrumentCode instrument, LocalDate today) {
        if (klinePeValuationResolver == null || instrument == null || instrument.isStock()) {
            return null;
        }
        try {
            GlobalBenchmarkKlineDTO.PeValuationSummary pe =
                    klinePeValuationResolver.resolveForInstrument(instrument, null, null);
            if (pe == null || !pe.available() || pe.currentPe() == null || pe.currentPe().signum() <= 0) {
                return null;
            }
            GlobalBenchmarkKlineDTO.PeHorizonWindow chosenWin = null;
            if (pe.windows() != null) {
                for (int years : new int[]{10, 5, 3, 1}) {
                    for (GlobalBenchmarkKlineDTO.PeHorizonWindow w : pe.windows()) {
                        if (w.years() == years && w.covered() && w.percentile() != null) {
                            chosenWin = w;
                            break;
                        }
                    }
                    if (chosenWin != null) break;
                }
                if (chosenWin == null) {
                    for (int years : new int[]{10, 5, 3, 1}) {
                        for (GlobalBenchmarkKlineDTO.PeHorizonWindow w : pe.windows()) {
                            if (w.years() == years && w.percentile() != null) {
                                chosenWin = w;
                                break;
                            }
                        }
                        if (chosenWin != null) break;
                    }
                }
            }
            BigDecimal pct = chosenWin != null ? chosenWin.percentile() : null;
            BigDecimal median = chosenWin != null ? chosenWin.medianPe() : null;
            LocalDate tradeDate = parseIsoDateQuiet(pe.asOfDate(), today);
            LocalDate fromDate = parseIsoDateQuiet(pe.historyFromDate(), null);
            LocalDate toDate = parseIsoDateQuiet(pe.historyToDate(), tradeDate);
            String method = (pe.source() == null ? "kline-pe" : pe.source())
                    + (chosenWin != null ? ("-" + chosenWin.years() + "y") : "-snapshot");
            FactsSnapshot.IndexValuation val = new FactsSnapshot.IndexValuation(
                    pe.source(),
                    pe.sourceLabel(),
                    method,
                    pe.currentPe(),
                    pct,
                    null,
                    null,
                    median,
                    null,
                    tradeDate,
                    pe.historyCount() > 0 ? pe.historyCount() : null,
                    fromDate,
                    toDate);
            DataStatus status = pct != null ? DataStatus.OK : DataStatus.PARTIAL;
            String note = pct != null ? null
                    : (pe.note() != null && !pe.note().isBlank() ? pe.note() : "已接入官方实时 PE，历史分位持续累积中");
            return FactsSnapshot.Domain.of(val, status, note, tradeDate == null ? null : tradeDate.toString());
        } catch (Exception e) {
            log.debug("代码查询复用旗舰 PE 解析跳过 code={}: {}", instrument.rawCode(), e.getMessage());
            return null;
        }
    }

    @Nullable
    private static LocalDate parseIsoDateQuiet(@Nullable String text, @Nullable LocalDate fallback) {
        if (text == null || text.isBlank()) return fallback;
        try {
            return LocalDate.parse(text.trim().substring(0, Math.min(10, text.trim().length())));
        } catch (Exception e) {
            return fallback;
        }
    }

    private static LocalDate lastDate(List<WarehouseRows.PriceBar> bars) {
        return bars == null || bars.isEmpty() ? null : bars.get(bars.size() - 1).tradeDate();
    }

    /** 读取 {@code market_quotes_kline_daily} 全量持久化腾讯前复权日 K（严格零外呼，作为本地优选候选之一）。 */
    private List<WarehouseRows.PriceBar> marketQuotesPersistedPrices(InstrumentCode instrument, int limit) {
        if (marketQuotesKlineRepository == null || instrument == null || instrument.isIndex()) {
            return List.of();
        }
        String raw = instrument.rawCode();
        String mkt = instrument.market();
        if (raw == null || !raw.matches("\\d{6}") || mkt == null || mkt.isBlank()) {
            return List.of();
        }
        String sym = mkt.toLowerCase(java.util.Locale.ROOT) + raw;
        try {
            List<GlobalBenchmarkKlineRepository.DailyBarRow> persisted =
                    marketQuotesKlineRepository.findAllAsc(sym, sym);
            if (persisted == null || persisted.isEmpty()) return List.of();
            int start = Math.max(0, persisted.size() - Math.max(1, limit));
            List<WarehouseRows.PriceBar> out = new ArrayList<>(persisted.size() - start);
            for (int i = start; i < persisted.size(); i++) {
                GlobalBenchmarkKlineRepository.DailyBarRow r = persisted.get(i);
                if (r == null || r.tradeDate() == null || r.closePrice() == null || r.closePrice().signum() <= 0) {
                    continue;
                }
                out.add(new WarehouseRows.PriceBar(
                        instrument.key(), r.tradeDate(), OnDemandSyncService.ADJ_QFQ,
                        r.openPrice(), r.highPrice(), r.lowPrice(), r.closePrice(),
                        r.volume(), null, null, r.pctChange(), r.source(), r.fetchedAt()));
            }
            return out;
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    /** 「哪条本地序列更好」的唯一判据在 {@link EtfPriceSeriesSelector#preferCandidate}。 */
    private static boolean preferOver(List<WarehouseRows.PriceBar> candidate,
                                      List<WarehouseRows.PriceBar> current) {
        return EtfPriceSeriesSelector.preferCandidate(lastDate(candidate), candidate.size(),
                lastDate(current), current.size());
    }

    private static FactsSnapshot.Domain<FactsSnapshot.Quote> quoteDomain(
            OnDemandSyncService.SyncReport report) {
        FactsSnapshot.Quote quote = report.quote();
        if (quote == null) {
            return FactsSnapshot.Domain.of(null, report.quoteStatus(), report.quoteNote(), null);
        }
        return FactsSnapshot.Domain.of(quote, report.quoteStatus(), report.quoteNote(),
                quote.asOf() == null ? null : quote.asOf().toString());
    }

    private FactsSnapshot.Domain<List<WarehouseRows.MoneyFlow>> stocksMoneyflow(
            InstrumentCode instrument, OnDemandSyncService.SyncReport report) {
        List<WarehouseRows.MoneyFlow> rows = repository.moneyflow(instrument.rawCode(), MONEYFLOW_ROWS);
        if (rows.isEmpty()) {
            return FactsSnapshot.Domain.of(rows,
                    report.syncPending() ? DataStatus.SYNCING : DataStatus.EMPTY,
                    report.syncPending() ? "资金流同步中，通常 10–30 秒" : "本地没有资金流数据", null);
        }
        return FactsSnapshot.Domain.ok(rows, rows.get(rows.size() - 1).tradeDate().toString());
    }

    // ------------------------------------------------------------------
    // 指数
    // ------------------------------------------------------------------

    private FactsSnapshot.Domain<FactsSnapshot.IndexValuation> indexValuation(
            InstrumentCode instrument, String indexCode, LocalDate today) {
        if (indexCode == null) {
            FactsSnapshot.Domain<FactsSnapshot.IndexValuation> flagship =
                    resolveViaKlinePeResolver(instrument, today);
            if (flagship != null) {
                return flagship;
            }
            return FactsSnapshot.Domain.notApplicable(
                    instrument.isEtf() ? "这只 ETF 没有匹配到跟踪指数" : "该指数没有配置估值来源");
        }
        IndexFundPool.Fund fund = indexFundPool.byIndexCode(indexCode);
        if (fund == null || fund.percentileMethod() == null) {
            FactsSnapshot.Domain<FactsSnapshot.IndexValuation> flagship =
                    resolveViaKlinePeResolver(instrument, today);
            if (flagship != null) {
                return flagship;
            }
            return FactsSnapshot.Domain.of(null, DataStatus.EMPTY,
                    "指数池没有为 " + indexCode + " 配置 PE 分位口径（免费源未覆盖）", null);
        }
        List<MarketValuationHistory> history = valuationHistoryService.historyBetween(
                indexCode, fund.percentileMethod(), today.minusYears(11), today);
        // 本地历史不足 3 年时，不能只沿用「从项目上线那天开始一天一行」的短序列：
        // 中证接口本身会返回全量日频历史，直接取一次就能把 3/5 年分位补上。
        // 蛋卷只给当前值，现取也不会更长，比较条数后保留本地序列并如实说明。
        boolean thin = history.isEmpty() || thinIndexHistory(history);
        if (thin) {
            FactsSnapshot.Domain<FactsSnapshot.IndexValuation> live =
                    liveIndexValuation(instrument, fund);
            if (history.isEmpty()) {
                if (live != null) {
                    return live;
                }
                return FactsSnapshot.Domain.of(null, DataStatus.EMPTY,
                        "估值库里还没有 " + indexCode + " 的分位历史", null);
            }
            if (live != null && live.data() != null && live.data().historyLength() != null
                    && live.data().historyLength() > history.size()) {
                return live;
            }
        }
        MarketValuationHistory latest = history.get(history.size() - 1);
        DataStatus status = latest.getPeTtm() != null && latest.getPePercentile() != null
                ? DataStatus.OK : DataStatus.PARTIAL;
        String note = status == DataStatus.OK ? null : "这一行缺 PE 或分位，无法给出完整估值判断";
        if (thin && note == null) {
            LocalDate first = history.get(0).getTradeDate();
            note = "本地估值历史" + (first == null ? "" : "自 " + first + " 起") + "共 "
                    + history.size() + " 条，不足 3 年；3/5 年分位不可用";
        }
        List<BigDecimal> peHistory = new java.util.ArrayList<>(history.size());
        List<com.ai.daily.screener.RollingPercentile.Point> pbHistory =
                new java.util.ArrayList<>(history.size());
        for (MarketValuationHistory row : history) {
            if (row.getPeTtm() != null) {
                peHistory.add(row.getPeTtm());
            }
            if (row.getPb() != null && row.getTradeDate() != null) {
                pbHistory.add(new com.ai.daily.screener.RollingPercentile.Point(
                        row.getTradeDate(), row.getPb()));
            }
        }
        BigDecimal pbPercentile = com.ai.daily.screener.RollingPercentile.latest(pbHistory)
                .orElse(null);
        FactsSnapshot.IndexValuation view = new FactsSnapshot.IndexValuation(
                latest.getSource(), sourceLabel(fund), fund.percentileMethod(),
                latest.getPeTtm(), latest.getPePercentile(),
                Quantiles.quantile(peHistory, 0.25),
                Quantiles.quantile(peHistory, 0.40),
                Quantiles.quantile(peHistory, 0.50),
                pbPercentile,
                latest.getTradeDate(),
                history.size(),
                history.get(0).getTradeDate(), latest.getTradeDate());
        return FactsSnapshot.Domain.of(view, status, note,
                latest.getTradeDate() == null ? null : latest.getTradeDate().toString());
    }

    /**
     * 本地指数估值历史是否薄到无法支撑 3 年分位。
     *
     * <p>「薄」有两个来源：条数不够（每天一行、上线不足 500 天）或日历跨度不够
     * （中间断更过）。两者都只看**实际落库的区间**，不拿「应该有多少天」猜。
     */
    static boolean thinIndexHistory(List<MarketValuationHistory> history) {
        if (history == null || history.size() < MIN_VALUATION_POINTS) {
            return true;
        }
        LocalDate from = history.get(0).getTradeDate();
        LocalDate to = history.get(history.size() - 1).getTradeDate();
        return from == null || to == null || from.isAfter(to.minusYears(3));
    }

    /** 带短期缓存的现取入口；同一只标的连点时只打一次源。 */
    private FactsSnapshot.Domain<FactsSnapshot.IndexValuation> liveIndexValuation(
            InstrumentCode instrument, IndexFundPool.Fund fund) {
        String cacheKey = instrument.key() + "|" + fund.percentileMethod();
        long now = System.currentTimeMillis();
        LiveValuation cached = liveValuations.get(cacheKey);
        if (cached != null && cached.expiresAt() > now) {
            return cached.domain();
        }
        FactsSnapshot.Domain<FactsSnapshot.IndexValuation> domain;
        try {
            domain = fetchLiveIndexValuation(instrument, fund);
        } catch (RuntimeException e) {
            log.warn("现取指数估值失败 index={}：{}", fund.indexCode(), e.toString());
            domain = null;
        }
        if (domain != null) {
            boolean usable = domain.status() != null && domain.status().usable();
            if (liveValuations.size() >= 200) {
                liveValuations.entrySet().removeIf(e -> e.getValue().expiresAt() <= now);
                if (liveValuations.size() >= 200) liveValuations.clear();
            }
            liveValuations.put(cacheKey, new LiveValuation(domain,
                    now + (usable ? 10 * 60_000L : 60_000L)));
        }
        return domain;
    }

    /**
     * 按池子钉死的口径现取一次历史并算分位。**不跨源**：中证配的就只查中证，
     * 蛋卷配的就只查蛋卷；查不到返回 null，不允许拿另一家的数顶上。
     */
    private FactsSnapshot.Domain<FactsSnapshot.IndexValuation> fetchLiveIndexValuation(
            InstrumentCode instrument, IndexFundPool.Fund fund) {
        OffPoolIndexClient.Result result;
        if (IndexFundPool.SOURCE_CSINDEX.equals(fund.valuationSource()) && fund.hasCsindexCode()) {
            result = offPoolIndexClient.fetch(new OffPoolIndexResolver.Route(
                    OffPoolIndexResolver.Source.CSINDEX, fund.csindexCode(), "中证口径"));
        } else if (IndexFundPool.SOURCE_DANJUAN.equals(fund.valuationSource())
                && fund.danjuanCode() != null && !fund.danjuanCode().isBlank()) {
            result = offPoolIndexClient.fetchDanjuanHistory(fund.danjuanCode());
        } else {
            return null;
        }
        if (result == null || !result.ok() || !result.hasHistory()) {
            return null;
        }
        List<RollingPercentile.Point> points = result.points();
        List<BigDecimal> peHistory = new ArrayList<>(points.size());
        for (RollingPercentile.Point point : points) {
            if (point.value() != null) {
                peHistory.add(point.value());
            }
        }
        if (peHistory.isEmpty()) {
            return null;
        }
        RollingPercentile.Point last = points.get(points.size() - 1);
        BigDecimal percentile = result.currentPercentile();
        if (percentile == null) {
            percentile = RollingPercentile.latest(points).orElse(null);
        }
        BigDecimal pe = result.currentPe() != null ? result.currentPe() : last.value();
        LocalDate asOf = result.currentDate() != null ? result.currentDate() : last.date();
        FactsSnapshot.IndexValuation view = new FactsSnapshot.IndexValuation(
                result.source(), sourceLabel(fund), fund.percentileMethod(),
                pe, percentile,
                Quantiles.quantile(peHistory, 0.25),
                Quantiles.quantile(peHistory, 0.40),
                Quantiles.quantile(peHistory, 0.50),
                null,
                asOf,
                points.size(),
                points.get(0).date(), asOf);
        DataStatus status = pe != null && percentile != null ? DataStatus.OK : DataStatus.PARTIAL;
        String note = "本地估值历史不足 3 年，本次直接取" + sourceLabel(fund) + "历史现算";
        return FactsSnapshot.Domain.of(view, status, note,
                asOf == null ? null : asOf.toString());
    }

    private FactsSnapshot.Domain<WarehouseRows.IndexProfile> indexProfile(
            String indexCode, OnDemandSyncService.SyncReport report) {
        if (indexCode == null) {
            return FactsSnapshot.Domain.notApplicable("没有匹配到指数代码");
        }
        Optional<WarehouseRows.IndexProfile> row = repository.latestIndexProfile(indexCode);
        if (row.isPresent()) {
            return FactsSnapshot.Domain.ok(row.get(), row.get().asOf() == null
                    ? null : row.get().asOf().toString());
        }
        return FactsSnapshot.Domain.of(null,
                report.syncPending() ? DataStatus.SYNCING : DataStatus.EMPTY,
                report.syncPending() ? "指数画像同步中" : "本地没有指数画像", null);
    }

    private FactsSnapshot.Domain<List<WarehouseRows.IndustryWeight>> indexIndustry(
            String indexCode, OnDemandSyncService.SyncReport report) {
        if (indexCode == null) {
            return FactsSnapshot.Domain.notApplicable("没有匹配到指数代码");
        }
        List<WarehouseRows.IndustryWeight> rows = repository.latestIndustryWeights(indexCode);
        if (!rows.isEmpty()) {
            String asOf = rows.get(0).asOf() == null ? null : rows.get(0).asOf().toString();
            return FactsSnapshot.Domain.ok(rows, asOf);
        }
        return FactsSnapshot.Domain.of(rows,
                report.syncPending() ? DataStatus.SYNCING : DataStatus.EMPTY,
                report.syncPending() ? "行业权重同步中" : "本地没有行业权重", null);
    }

    /**
     * 基金档案。个股/指数是 NOT_APPLICABLE 且**不发任何外呼**——这一点很重要：
     * 每次查个股都去东财基金页碰一次，只会白白消耗限额并拖慢首屏。
     */
    private FactsSnapshot.Domain<FactsSnapshot.FundProfile> fundProfile(InstrumentCode instrument) {
        if (!instrument.isEtf()) {
            return FactsSnapshot.Domain.notApplicable("个股/指数没有基金档案");
        }
        if (!properties.isOnDemandEnabled()) {
            return FactsSnapshot.Domain.empty("按需取数已关闭，未获取基金档案");
        }
        try {
            FundProfileClient.Result result = fundProfileClient.fetch(instrument.rawCode());
            if (result.profile() == null) {
                return result.failed()
                        ? FactsSnapshot.Domain.failed(result.note())
                        : FactsSnapshot.Domain.empty(result.note());
            }
            String asOf = result.profile().aumAsOf() != null
                    ? result.profile().aumAsOf().toString()
                    : result.profile().trackingErrorAsOf() == null
                    ? null : result.profile().trackingErrorAsOf().toString();
            DataStatus status = result.note() == null ? DataStatus.OK : DataStatus.PARTIAL;
            return FactsSnapshot.Domain.of(result.profile(), status, result.note(), asOf);
        } catch (RuntimeException e) {
            log.warn("取基金档案失败 code={}：{}", instrument.rawCode(), e.toString());
            return FactsSnapshot.Domain.failed(
                    "基金档案暂不可用（" + e.getClass().getSimpleName() + "）");
        }
    }

    private static String sourceLabel(IndexFundPool.Fund fund) {
        if (IndexFundPool.SOURCE_CSINDEX.equals(fund.valuationSource())) {
            return "中证官网（中证口径）";
        }
        if (IndexFundPool.SOURCE_DANJUAN.equals(fund.valuationSource())) {
            return "蛋卷（蛋卷口径）";
        }
        return fund.valuationSource() == null ? "未配置" : fund.valuationSource();
    }

    // ------------------------------------------------------------------
    // 快照 ID
    // ------------------------------------------------------------------

    /**
     * 价格 / 估值 / 财务 / 指数估值 / 基金档案五个数据日 + 规则版本的哈希。
     *
     * <p>core 与 detail 共用它来发现「两份响应不是同一份事实」：
     * 中间价格更新了，detail 就带 {@code snapshotChanged=true}，前端重拉 core，
     * 而不是把旧分数和新财务拼在一页。基金档案也进 ID：档案首次取到后规模/跟踪质量
     * 才开始计分，不进 ID 的话首屏那份 core 不会重算。
     */
    static String snapshotId(InstrumentCode instrument, String priceAsOf, String valuationAsOf,
                             String financialAsOf, String indexValuationAsOf,
                             String fundProfileAsOf) {
        String raw = String.join("|", instrument.key(),
                nullToEmpty(priceAsOf), nullToEmpty(valuationAsOf),
                nullToEmpty(financialAsOf), nullToEmpty(indexValuationAsOf),
                nullToEmpty(fundProfileAsOf), RULES_VERSION);
        return sha256(raw).substring(0, 16);
    }

    private static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM 没有 SHA-256", e);
        }
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static String firstNonBlank(String first, String second) {
        if (first != null && !first.isBlank()) return first;
        if (second != null && !second.isBlank()) return second;
        return null;
    }
}

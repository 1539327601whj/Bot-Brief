package com.ai.daily.marketflow;

import com.ai.daily.marketflow.MarketFlowClient.DailyMarginBar;
import com.ai.daily.marketflow.MarketFlowClient.DailySouthboundBar;
import com.ai.daily.marketflow.MarketFlowClient.DailyTurnoverBar;
import com.ai.daily.marketflow.MarketFlowClient.ExchangeEtfShareRow;
import com.ai.daily.marketflow.MarketFlowDTO.*;
import com.ai.daily.marketflow.MarketFlowRepository.EtfDailyAmountBar;
import com.ai.daily.marketflow.MarketFlowRepository.EtfDailyNetFlowLite;
import com.ai.daily.marketflow.MarketFlowRepository.EtfPriceRef;
import com.ai.daily.screener.ChinaTradingCalendar;
import com.ai.daily.screener.GlobalBenchmarkKlineRepository.DailyBarRow;
import com.ai.daily.screener.IndexFundPool;
import com.ai.daily.screener.MarketDataClient;
import com.ai.daily.screener.MarketPulseClient;
import com.ai.daily.screener.MarketPulseRuleEngine.RawBreadthFlow;
import com.ai.daily.screener.MarketPulseRuleEngine.RawQuote;
import com.ai.daily.screener.MarketQuotesKlineRepository;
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
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 「每日成交量与真实资金流账本」核心业务编排与只读查询服务。
 *
 * <p>读写严格分离：
 * <ul>
 *   <li>{@link #dashboard(int)}、{@link #etfHistory(String, int)}、{@link #sectorTrend(String, String, int)}
 *       <b>100% 零外部网络请求</b>，直接基于本地账本产出完整研究视图，管理员与公开 Demo 均可安全高频访问。</li>
 *   <li>{@link #syncAll(boolean)}、{@link #syncMorningOfficial()}、{@link #syncCloseMarket()}
 *       负责按交易日节奏与限流纪律落库沉淀。</li>
 * </ul>
 */
@Slf4j
@Service
public class MarketFlowService {

    private static final ZoneId CN = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100L);
    private static final BigDecimal SPLIT_CHECK_MIN_UNITS = BigDecimal.valueOf(500_000_000L);
    private static final int TOP_EXCHANGE_ETF_LIMIT = 150;
    private static final int COMPLETE_EXCHANGE_ETF_MIN_COUNT = 135;
    private static final int SSE_COLD_BACKFILL_DAYS = 10;
    private static final int HISTORY_TARGET_YEARS = 2;
    private static final LocalDate FULL_TURNOVER_START_DATE = LocalDate.of(2010, 1, 1);
    private static final int MAX_DISPLAY_DAYS = 5000;
    private static final List<String> FALLBACK_BROAD_ETF_CODES = List.of(
            "510300", "510310", "510330", "159919",
            "510500", "512100", "159845",
            "159915", "588000", "588080", "510050"
    );

    private final MarketFlowRepository repository;
    private final MarketFlowClient client;
    private final MarketPulseClient pulseClient;
    private final IndexFundPool indexFundPool;
    @Nullable
    private final WarehouseRepository warehouseRepository;
    @Nullable
    private final MarketQuotesKlineRepository klineRepository;

    private final AtomicBoolean historyBackfillRunning = new AtomicBoolean(false);
    private final AtomicBoolean syncAllRunning = new AtomicBoolean(false);
    private final Map<String, LocalDateTime> onDemandAttemptAt = new ConcurrentHashMap<>();
    private final java.util.concurrent.ExecutorService onDemandExecutor =
            java.util.concurrent.Executors.newFixedThreadPool(2, r -> {
                Thread t = new Thread(r, "market-flow-ondemand");
                t.setDaemon(true);
                return t;
            });

    @Autowired
    public MarketFlowService(
            MarketFlowRepository repository,
            MarketFlowClient client,
            MarketPulseClient pulseClient,
            IndexFundPool indexFundPool,
            @Nullable WarehouseRepository warehouseRepository,
            @Nullable MarketQuotesKlineRepository klineRepository) {
        this.repository = repository;
        this.client = client;
        this.pulseClient = pulseClient;
        this.indexFundPool = indexFundPool;
        this.warehouseRepository = warehouseRepository;
        this.klineRepository = klineRepository;
    }

    /** 兼容 5 参单测构造器。 */
    public MarketFlowService(
            MarketFlowRepository repository,
            MarketFlowClient client,
            MarketPulseClient pulseClient,
            IndexFundPool indexFundPool,
            @Nullable WarehouseRepository warehouseRepository) {
        this(repository, client, pulseClient, indexFundPool, warehouseRepository, null);
    }

    /** 兼容 4 参单测构造器。 */
    public MarketFlowService(
            MarketFlowRepository repository,
            MarketFlowClient client,
            MarketPulseClient pulseClient,
            IndexFundPool indexFundPool) {
        this(repository, client, pulseClient, indexFundPool, null, null);
    }

    /** 温和定量历史回补结果报告。 */
    public record HistoryBackfillReport(
            String syncedAt,
            int sseDaysFetched,
            int sseRowsWritten,
            int szseDaysFetched,
            int szseRowsWritten,
            int etfFlowsRecomputed,
            int stocksSynced,
            int stockFlowRowsWritten,
            int totalSseDaysStored,
            int totalSzseDaysStored,
            List<String> notes
    ) {}

    // =========================================================================
    // 1. 只读看板与下钻查询（100% 零外呼）
    // =========================================================================

    public LedgerDashboard dashboard(int requestedDays) {
        int displayDays = resolveDisplayDays(requestedDays);
        int fetchLimit = resolveFetchLimit(requestedDays, displayDays);
        List<MarketFlowRow> allMarketRows = repository.findRecentMarketDays(fetchLimit);

        LocalDate today = LocalDate.now(CN);
        LocalDate seriesStartDate = resolveSeriesStartDate(allMarketRows, displayDays, today);
        LocalDate crowdingFrom = today.minusDays(400);

        List<EtfShareFlowRow> recentEtfRows = repository.findEtfShareFlowsSince(today.minusDays(90));
        EtfFlowOverview etfOverview = buildEtfFlowOverview(recentEtfRows);

        List<SectorFlowRecord> industryRows = repository.findSectorFlowsSince(
                MarketFlowRules.SCOPE_A_INDUSTRY, crowdingFrom);
        SectorCrowdingOverview industryOverview = buildSectorCrowding(
                MarketFlowRules.SCOPE_A_INDUSTRY, "A股细分行业（本地预取快照）", industryRows);

        List<SectorFlowRecord> etfCatRows = repository.findSectorFlowsSince(
                MarketFlowRules.SCOPE_ETF_CATEGORY, crowdingFrom);
        SectorCrowdingOverview etfCatOverview = buildSectorCrowding(
                MarketFlowRules.SCOPE_ETF_CATEGORY, "核心 ETF 资产赛道（本地日线）", etfCatRows);

        // 若区间未早于 400 天，直接复用已查出的行业记录计算 Top5 集中度；否则走两列轻量查询避免拉大对象
        Map<LocalDate, BigDecimal> top5IndShareByDate = seriesStartDate.isBefore(crowdingFrom)
                ? repository.findTopNIndustryShareByDate(seriesStartDate, 5)
                : computeTopNIndustryShareByDate(industryRows, 5);
        MarketOverview marketOverview = assembleMarketOverview(allMarketRows, displayDays, seriesStartDate, top5IndShareByDate);
        VolumeQualityOverview volumeQuality = buildVolumeQuality(allMarketRows, displayDays, seriesStartDate);

        List<String> notes = new ArrayList<>();
        if (allMarketRows.isEmpty()) {
            notes.add("全市场成交额与两融/南向账本尚未初始化，管理员可点击「同步/回补历史」一键拉取近 1 年数据。");
        }
        if (recentEtfRows.isEmpty()) {
            notes.add("交易所官方 ETF 每日份额账本尚无记录，同步后将自动归档沪深交易所最新份额并回溯上交所近 10 日净申赎。");
        } else if (etfOverview.validFlowCount1D() == 0) {
            notes.add("当前部分 ETF 仅有 1 个披露日份额，需积累至少 2 个交易日份额后方可核算每日净申赎金额。");
        }
        if (industryRows.isEmpty()) {
            notes.add("A股行业成交拥挤度依赖本地每日预取快照，待收盘预取运行后自动零外呼聚合。");
        }
        if (etfOverview.szseLatestDate() != null) {
            notes.add("交易所官方 ETF 份额为 T+1 早间终值口径，净申赎金额按「份额日变动 × 当日参考净值/收盘价」估算。");
        }

        boolean hasAnyData = !allMarketRows.isEmpty() || !recentEtfRows.isEmpty()
                || !industryRows.isEmpty() || !etfCatRows.isEmpty();

        LedgerStatus status = new LedgerStatus(
                LocalDateTime.now(CN).format(TS_FMT),
                allMarketRows.size(),
                repository.countEtfFlowDates(),
                industryOverview.historyDays(),
                etfCatOverview.historyDays(),
                hasAnyData,
                List.copyOf(notes)
        );

        return new LedgerDashboard(
                marketOverview,
                etfOverview,
                industryOverview,
                etfCatOverview,
                status,
                MarketFlowRules.DISCLAIMER,
                volumeQuality
        );
    }

    /**
     * 轻量只读查询全市场成交量与资金总账时间序列（供前端切换近 60 日 / 3 年 / 5 年 / 全部区间复用，
     * 跳过与区间无关的 90 天 ETF 份额全表聚合与行业拥挤度计算，100% 零外呼）。
     */
    public MarketOverview marketOverview(int requestedDays) {
        int displayDays = resolveDisplayDays(requestedDays);
        int fetchLimit = resolveFetchLimit(requestedDays, displayDays);
        List<MarketFlowRow> allMarketRows = repository.findRecentMarketDays(fetchLimit);
        LocalDate today = LocalDate.now(CN);
        LocalDate seriesStartDate = resolveSeriesStartDate(allMarketRows, displayDays, today);
        Map<LocalDate, BigDecimal> top5IndShareByDate = repository.findTopNIndustryShareByDate(seriesStartDate, 5);
        return assembleMarketOverview(allMarketRows, displayDays, seriesStartDate, top5IndShareByDate);
    }

    /**
     * 轻量只读查询「量能成色与资金结构拆解（宽基托底 vs 市场内生）」历史序列与近 5/20 日接力演变，100% 零外呼。
     */
    public VolumeQualityOverview volumeQuality(int requestedDays) {
        int displayDays = resolveDisplayDays(requestedDays);
        int fetchLimit = resolveFetchLimit(requestedDays, displayDays);
        List<MarketFlowRow> allMarketRows = repository.findRecentMarketDays(fetchLimit);
        LocalDate today = LocalDate.now(CN);
        LocalDate seriesStartDate = resolveSeriesStartDate(allMarketRows, displayDays, today);
        return buildVolumeQuality(allMarketRows, displayDays, seriesStartDate);
    }

    /**
     * 按任意历史交易日回放 ETF 净流入/净流出排行榜（100% 零外呼）：
     * 支持按「行业与主题 / 宽基护盘池 / 固收商品避险 / 全部」分榜与「单日 / 5日 / 20日 / 连申」窗口排序，
     * 并自动从本地日线回填次日（T+1）与后 5 日（T+5）实际涨跌幅用于事后复盘验证。
     */
    public EtfDailyRankingView etfDailyRanking(
            @Nullable LocalDate requestedDate,
            @Nullable String rawBucket,
            @Nullable String rawWindow,
            int requestedLimit) {
        String bucket = normalizeBucket(rawBucket);
        String window = normalizeRankingWindow(rawWindow);
        int limit = Math.max(5, Math.min(requestedLimit, 50));

        List<LocalDate> availDates = repository.findDistinctEtfFlowDatesDesc(500);
        List<String> availDateStrings = availDates.stream().map(LocalDate::toString).toList();
        LocalDate latestAvail = availDates.isEmpty() ? null : availDates.get(0);
        if (latestAvail == null) {
            return new EtfDailyRankingView(null, null, bucket, window, 0, 0,
                    List.of(), VolumeQualityRules.summarizeBuckets(List.of()), List.of(), List.of());
        }

        LocalDate targetDate = requestedDate != null ? requestedDate : latestAvail;
        boolean exactDateMode = requestedDate != null;
        // 向前多取 55 自然日保证 20 交易日累计与连续申赎天数完整
        List<EtfShareFlowRow> rawRows = repository.findEtfShareFlowsBetween(targetDate.minusDays(55), targetDate);
        if (rawRows.isEmpty()) {
            return new EtfDailyRankingView(targetDate.toString(), latestAvail.toString(), bucket, window, 0, 0,
                    availDateStrings, VolumeQualityRules.summarizeBuckets(List.of()), List.of(), List.of());
        }

        Map<String, IndexFundPool.Fund> poolByCode = poolMetaByEtf();
        Map<String, List<EtfShareFlowRow>> byCode = new LinkedHashMap<>();
        for (EtfShareFlowRow r : rawRows) {
            if (r.etfCode() != null && r.tradeDate() != null) {
                byCode.computeIfAbsent(r.etfCode(), k -> new ArrayList<>()).add(r);
            }
        }

        LocalDate minLastDate = exactDateMode ? targetDate : targetDate.minusDays(2);
        List<EtfFlowItem> dayItems = new ArrayList<>();
        int validFlowCount = 0;

        for (Map.Entry<String, List<EtfShareFlowRow>> entry : byCode.entrySet()) {
            String code = entry.getKey();
            List<EtfShareFlowRow> list = entry.getValue();
            list.sort(Comparator.comparing(EtfShareFlowRow::tradeDate));
            EtfShareFlowRow last = list.get(list.size() - 1);
            if (exactDateMode) {
                if (!targetDate.equals(last.tradeDate())) continue;
            } else {
                if (last.tradeDate().isBefore(minLastDate)) continue;
            }

            IndexFundPool.Fund fund = poolByCode.get(code);
            boolean isGold = "518880".equals(code);
            String category = fund != null ? fund.category() : (isGold ? "gold" : "other");
            String catLabel = MarketFlowRules.categoryLabel(category);
            String indexName = fund != null ? fund.indexName() : (isGold ? "黄金" : null);
            String displayName = (last.etfName() != null && !last.etfName().isBlank())
                    ? last.etfName()
                    : (fund != null ? fund.etfName() : code);
            String itemBucket = VolumeQualityRules.classifyEtfBucket(code, category, displayName, indexName);

            List<BigDecimal> flows = list.stream().map(EtfShareFlowRow::estNetFlow).toList();
            BigDecimal flow1D = last.estNetFlow();
            BigDecimal flow5D = MarketFlowRules.sumLast(flows, 5);
            BigDecimal flow20D = MarketFlowRules.sumLast(flows, 20);
            int streak = MarketFlowRules.computeFlowStreak(flows);
            if (flow1D != null) validFlowCount++;

            dayItems.add(new EtfFlowItem(
                    code, displayName, last.exchange(), category, catLabel, indexName,
                    fund != null || isGold, last.tradeDate().toString(),
                    last.totalUnits(), last.unitsDelta(), last.refPrice(),
                    flow1D, flow5D, flow20D, streak, last.turnoverAmount(), list.size(), last.source(),
                    itemBucket, VolumeQualityRules.bucketLabel(itemBucket),
                    VolumeQualityRules.isCoreSupportBroad(code), null, null));
        }

        List<EtfBucketSummary> bucketSummaries = VolumeQualityRules.summarizeBuckets(dayItems);

        List<EtfFlowItem> scoped = "ALL".equals(bucket)
                ? dayItems
                : dayItems.stream().filter(i -> bucket.equals(i.bucket())).toList();

        List<EtfFlowItem> inflows = scoped.stream()
                .filter(i -> rankingMetricValue(i, window) != null && rankingMetricValue(i, window).signum() > 0)
                .sorted(Comparator.comparing((EtfFlowItem i) -> rankingMetricValue(i, window),
                        Comparator.nullsLast(Comparator.reverseOrder())))
                .limit(limit)
                .toList();

        List<EtfFlowItem> outflows = scoped.stream()
                .filter(i -> rankingMetricValue(i, window) != null && rankingMetricValue(i, window).signum() < 0)
                .sorted(Comparator.comparing((EtfFlowItem i) -> rankingMetricValue(i, window),
                        Comparator.nullsLast(Comparator.naturalOrder())))
                .limit(limit)
                .toList();

        // 零外呼从本地收盘价计算次日（T+1）与后 5 交易日（T+5）真实涨跌幅
        Set<String> topCodes = new LinkedHashSet<>();
        inflows.forEach(i -> topCodes.add(i.etfCode()));
        outflows.forEach(i -> topCodes.add(i.etfCode()));
        Map<String, BigDecimal[]> forwardReturns = computeForwardReturns(topCodes, targetDate);

        List<EtfFlowItem> enrichedInflows = inflows.stream()
                .map(i -> attachForwardReturn(i, forwardReturns.get(i.etfCode()))).toList();
        List<EtfFlowItem> enrichedOutflows = outflows.stream()
                .map(i -> attachForwardReturn(i, forwardReturns.get(i.etfCode()))).toList();

        return new EtfDailyRankingView(
                targetDate.toString(),
                latestAvail.toString(),
                bucket,
                window,
                dayItems.size(),
                validFlowCount,
                availDateStrings,
                bucketSummaries,
                enrichedInflows,
                enrichedOutflows
        );
    }

    private VolumeQualityOverview buildVolumeQuality(
            List<MarketFlowRow> allMarketRows,
            int displayDays,
            LocalDate seriesStartDate) {
        if (allMarketRows == null || allMarketRows.isEmpty()) {
            return VolumeQualityRules.buildOverview(List.of());
        }
        LocalDate lookbackStart = seriesStartDate.minusDays(45);

        // 1) 加载核心宽基观察池历史日成交额（含向前 45 自然日，供 20 日均量计算）
        Map<LocalDate, BigDecimal> coreBroadTurnoverByDate =
                repository.findDailyCoreBroadTurnover(VolumeQualityRules.CORE_SUPPORT_BROAD_CODES, lookbackStart);

        // 2) 加载沪深300 / 中证1000 历史日线用于计算每日涨跌幅差（大盘权重 vs 小盘风格剪刀差）
        Map<LocalDate, BigDecimal> hs300CloseByDate = new TreeMap<>();
        Map<LocalDate, BigDecimal> csi1000CloseByDate = new TreeMap<>();
        loadIndexCloses(lookbackStart, hs300CloseByDate, csi1000CloseByDate);
        Map<LocalDate, BigDecimal> hs300PctByDate = computeDailyPctMap(hs300CloseByDate);
        Map<LocalDate, BigDecimal> csi1000PctByDate = computeDailyPctMap(csi1000CloseByDate);

        // 3) 轻量读取区间每日 ETF 净申赎并按「宽基护盘池 / 行业主题 / 避险」三桶汇总
        Map<String, IndexFundPool.Fund> poolByCode = poolMetaByEtf();
        List<EtfDailyNetFlowLite> liteFlows = repository.findDailyEtfFlowsLiteSince(seriesStartDate);
        Map<LocalDate, BigDecimal> broadNetByDate = new HashMap<>();
        Map<LocalDate, BigDecimal> sectorNetByDate = new HashMap<>();
        Map<LocalDate, BigDecimal> safeHavenNetByDate = new HashMap<>();

        for (EtfDailyNetFlowLite f : liteFlows) {
            if (f.tradeDate() == null || f.estNetFlow() == null) continue;
            IndexFundPool.Fund fund = poolByCode.get(f.etfCode());
            String cat = fund != null ? fund.category() : ("518880".equals(f.etfCode()) ? "gold" : null);
            String idxName = fund != null ? fund.indexName() : null;
            String bucket = VolumeQualityRules.classifyEtfBucket(f.etfCode(), cat, f.etfName(), idxName);
            if (VolumeQualityRules.BUCKET_BROAD_SUPPORT.equals(bucket)) {
                broadNetByDate.merge(f.tradeDate(), f.estNetFlow(), BigDecimal::add);
            } else if (VolumeQualityRules.BUCKET_SAFE_HAVEN.equals(bucket)) {
                safeHavenNetByDate.merge(f.tradeDate(), f.estNetFlow(), BigDecimal::add);
            } else {
                sectorNetByDate.merge(f.tradeDate(), f.estNetFlow(), BigDecimal::add);
            }
        }

        // 4) 计算全量序列的 20 日均成交额与核心宽基 20 日均成交额
        List<BigDecimal> allAmounts = allMarketRows.stream().map(MarketFlowRow::totalAmount).toList();
        List<BigDecimal> totalMa20List = MarketFlowRules.rollingMa(allAmounts, 20, 2);

        List<BigDecimal> coreBroadSeries = allMarketRows.stream()
                .map(r -> coreBroadTurnoverByDate.get(r.tradeDate())).toList();
        List<BigDecimal> coreBroadMa20List = MarketFlowRules.rollingMa(coreBroadSeries, 20, 2);

        int start = Math.max(0, allMarketRows.size() - displayDays);
        List<VolumeQualityRules.DailyInput> inputs = new ArrayList<>(allMarketRows.size() - start);
        for (int i = start; i < allMarketRows.size(); i++) {
            MarketFlowRow r = allMarketRows.get(i);
            LocalDate d = r.tradeDate();
            BigDecimal prevAmt = i > 0 ? allMarketRows.get(i - 1).totalAmount() : null;
            BigDecimal upRatio = MarketFlowRules.computeUpRatioPct(r.upCount(), r.downCount());
            inputs.add(new VolumeQualityRules.DailyInput(
                    d,
                    r.totalAmount(),
                    prevAmt,
                    totalMa20List.get(i),
                    r.shPctChange(),
                    hs300PctByDate.get(d),
                    csi1000PctByDate.get(d),
                    upRatio,
                    coreBroadSeries.get(i),
                    coreBroadMa20List.get(i),
                    null,
                    broadNetByDate.get(d),
                    sectorNetByDate.get(d),
                    safeHavenNetByDate.get(d),
                    r.marginNetBuy()
            ));
        }
        return VolumeQualityRules.buildOverview(inputs);
    }

    private Map<String, BigDecimal[]> computeForwardReturns(Set<String> etfCodes, LocalDate baseDate) {
        Map<String, BigDecimal[]> out = new HashMap<>();
        if (etfCodes == null || etfCodes.isEmpty() || baseDate == null) return out;
        Map<String, List<Map.Entry<LocalDate, BigDecimal>>> closesByCode = repository.loadEtfClosesFrom(etfCodes, baseDate);
        for (Map.Entry<String, List<Map.Entry<LocalDate, BigDecimal>>> e : closesByCode.entrySet()) {
            List<Map.Entry<LocalDate, BigDecimal>> pts = e.getValue();
            if (pts == null || pts.size() < 2) continue;
            int baseIdx = -1;
            for (int i = 0; i < pts.size(); i++) {
                if (baseDate.equals(pts.get(i).getKey())) {
                    baseIdx = i;
                    break;
                }
            }
            if (baseIdx < 0) continue;
            BigDecimal baseClose = pts.get(baseIdx).getValue();
            if (baseClose == null || baseClose.signum() <= 0) continue;
            BigDecimal next1d = baseIdx + 1 < pts.size()
                    ? MarketFlowRules.pctDelta(pts.get(baseIdx + 1).getValue(), baseClose) : null;
            BigDecimal next5d = baseIdx + 5 < pts.size()
                    ? MarketFlowRules.pctDelta(pts.get(baseIdx + 5).getValue(), baseClose) : null;
            out.put(e.getKey(), new BigDecimal[]{next1d, next5d});
        }
        return out;
    }

    private static EtfFlowItem attachForwardReturn(EtfFlowItem item, @Nullable BigDecimal[] fwd) {
        if (fwd == null) return item;
        return new EtfFlowItem(
                item.etfCode(), item.etfName(), item.exchange(), item.category(), item.categoryLabel(),
                item.indexName(), item.inCorePool(), item.tradeDate(), item.totalUnits(), item.unitsDelta1D(),
                item.refPrice(), item.estNetFlow1D(), item.estNetFlow5D(), item.estNetFlow20D(),
                item.streakDays(), item.turnoverAmount(), item.historyDays(), item.source(),
                item.bucket(), item.bucketLabel(), item.coreSupportBroad(),
                fwd[0], fwd[1]);
    }

    private static String normalizeBucket(@Nullable String raw) {
        if (raw == null || raw.isBlank()) return "ALL";
        String u = raw.trim().toUpperCase(Locale.ROOT);
        if (VolumeQualityRules.BUCKET_BROAD_SUPPORT.equals(u)
                || VolumeQualityRules.BUCKET_SECTOR_THEME.equals(u)
                || VolumeQualityRules.BUCKET_SAFE_HAVEN.equals(u)) {
            return u;
        }
        return "ALL";
    }

    private static String normalizeRankingWindow(@Nullable String raw) {
        if (raw == null || raw.isBlank()) return "1d";
        String l = raw.trim().toLowerCase(Locale.ROOT);
        return switch (l) {
            case "5d", "20d", "streak" -> l;
            default -> "1d";
        };
    }

    @Nullable
    private static BigDecimal rankingMetricValue(EtfFlowItem item, String window) {
        return switch (window) {
            case "5d" -> item.estNetFlow5D();
            case "20d" -> item.estNetFlow20D();
            case "streak" -> item.streakDays() == 0 ? null : BigDecimal.valueOf(item.streakDays());
            default -> item.estNetFlow1D();
        };
    }

    private static Map<LocalDate, BigDecimal> computeDailyPctMap(Map<LocalDate, BigDecimal> sortedCloses) {
        Map<LocalDate, BigDecimal> out = new HashMap<>();
        if (sortedCloses == null || sortedCloses.size() < 2) return out;
        BigDecimal prev = null;
        for (Map.Entry<LocalDate, BigDecimal> e : sortedCloses.entrySet()) {
            BigDecimal cur = e.getValue();
            if (prev != null && prev.signum() > 0 && cur != null && cur.signum() > 0) {
                out.put(e.getKey(), MarketFlowRules.pctDelta(cur, prev));
            }
            if (cur != null && cur.signum() > 0) {
                prev = cur;
            }
        }
        return out;
    }

    private int resolveDisplayDays(int requestedDays) {
        boolean fullHistory = requestedDays <= 0;
        return fullHistory ? MAX_DISPLAY_DAYS : Math.max(20, Math.min(requestedDays, MAX_DISPLAY_DAYS));
    }

    private int resolveFetchLimit(int requestedDays, int displayDays) {
        boolean fullHistory = requestedDays <= 0;
        // 多读 30 天以保证 20 日均线与 1 年历史分位准确
        return fullHistory ? MAX_DISPLAY_DAYS : Math.min(MAX_DISPLAY_DAYS, Math.max(280, displayDays + 30));
    }

    private LocalDate resolveSeriesStartDate(List<MarketFlowRow> allMarketRows, int displayDays, LocalDate today) {
        return allMarketRows.isEmpty()
                ? today.minusDays(400)
                : allMarketRows.get(Math.max(0, allMarketRows.size() - displayDays)).tradeDate();
    }

    private MarketOverview assembleMarketOverview(
            List<MarketFlowRow> allMarketRows,
            int displayDays,
            LocalDate seriesStartDate,
            Map<LocalDate, BigDecimal> top5IndShareByDate) {
        // 零外呼补齐联动指标：宽基 ETF 每日汇总净申赎、沪深300/中证1000 收盘点位、Top5 行业成交集中度
        Map<LocalDate, BigDecimal> broadEtfFlowByDate = repository.findDailyEtfNetFlowSum(broadEtfCodes(), seriesStartDate);
        Map<LocalDate, BigDecimal> hs300ByDate = new HashMap<>();
        Map<LocalDate, BigDecimal> csi1000ByDate = new HashMap<>();
        loadIndexCloses(seriesStartDate, hs300ByDate, csi1000ByDate);
        return buildMarketOverview(
                allMarketRows, displayDays, broadEtfFlowByDate, hs300ByDate, csi1000ByDate, top5IndShareByDate);
    }

    public EtfFlowHistoryView etfHistory(String rawCode, int days) {
        String code = rawCode == null ? "" : rawCode.trim();
        if (!code.matches("[0-9]{6}")) {
            throw new IllegalArgumentException("请输入 6 位 ETF 代码");
        }
        List<EtfShareFlowRow> rows = repository.findEtfShareFlowHistory(code, Math.max(10, Math.min(days, 260)));
        String name = rows.isEmpty() ? null : rows.get(rows.size() - 1).etfName();
        String exchange = rows.isEmpty() ? (code.startsWith("5") ? "SSE" : "SZSE") : rows.get(rows.size() - 1).exchange();
        if (name == null) {
            IndexFundPool.Fund f = poolMetaByEtf().get(code);
            if (f != null) name = f.etfName();
        }
        List<EtfFlowHistoryPoint> points = rows.stream()
                .map(r -> new EtfFlowHistoryPoint(
                        r.tradeDate().toString(),
                        r.totalUnits(),
                        r.unitsDelta(),
                        r.refPrice(),
                        r.estNetFlow(),
                        r.turnoverAmount(),
                        r.source()
                ))
                .toList();
        return new EtfFlowHistoryView(code, name, exchange, points);
    }

    public SectorTrendView sectorTrend(String scope, String sectorName, int days) {
        String safeScope = MarketFlowRules.SCOPE_ETF_CATEGORY.equals(scope)
                ? MarketFlowRules.SCOPE_ETF_CATEGORY
                : MarketFlowRules.SCOPE_A_INDUSTRY;
        if (sectorName == null || sectorName.isBlank()) {
            throw new IllegalArgumentException("行业或赛道名称不能为空");
        }
        List<SectorFlowRecord> rows = repository.findSectorTrend(
                safeScope, sectorName.trim(), Math.max(10, Math.min(days, 260)));
        List<SectorTrendPoint> points = rows.stream()
                .map(r -> new SectorTrendPoint(
                        r.tradeDate().toString(),
                        r.totalAmount(),
                        r.amountSharePct(),
                        r.avgPctChange(),
                        r.constituentCount()
                ))
                .toList();
        return new SectorTrendView(safeScope, sectorName.trim(), points);
    }

    // =========================================================================
    // 2. 数据同步与回补任务
    // =========================================================================

    /**
     * 管理员手动触发或全量同步四大模块。
     *
     * @param backfill true 时拉取近 1 年两市成交额/两融/南向历史，并回溯上交所近 10 个交易日 ETF 份额
     */
    public SyncReport syncAll(boolean backfill) {
        LocalDateTime now = LocalDateTime.now(CN);
        LocalDate today = now.toLocalDate();
        List<String> notes = new ArrayList<>();
        if (!syncAllRunning.compareAndSet(false, true)) {
            notes.add("已有资金流同步任务正在执行中，本次跳过避免重复并发外呼");
            return new SyncReport(now.format(TS_FMT), backfill, 0, false, 0, 0, 0, 0, 0, 0, 0, List.copyOf(notes));
        }
        try {
            boolean needTurnoverCold = repository.countMarketDaysWithTurnover() < 60;
            int turnoverWritten = syncTurnover(today, backfill, needTurnoverCold, notes);
            boolean breadthUpdated = syncBreadth(now, notes);

            boolean needMarginCold = repository.countMarketDaysWithMargin() < 60;
            int marginTargetDays = backfill ? 5000 : (needMarginCold ? 260 : 25);
            int marginWritten = syncMargin(marginTargetDays, notes);

            boolean needSouthboundCold = repository.countMarketDaysWithSouthbound() < 60;
            int southTargetDays = backfill ? 3500 : (needSouthboundCold ? 240 : 25);
            int southboundWritten = syncSouthbound(southTargetDays, notes);

            boolean needSseBackfill = backfill || repository.countEtfFlowDatesByExchange("SSE") < 5;
            int[] etfCounts = syncExchangeEtfShares(now, needSseBackfill, notes);

            int[] sectorCounts = refreshLocalSectorCrowding(today);
            if (backfill) {
                HistoryBackfillReport hb = runGentleHistoryBackfill(18, 18, 20);
                etfCounts[0] += hb.sseRowsWritten();
                etfCounts[1] += hb.szseRowsWritten();
                etfCounts[2] += hb.etfFlowsRecomputed();
                notes.addAll(hb.notes());
            } else {
                syncTrackedStockMoneyflows(false, 20, notes);
            }

            return new SyncReport(
                    now.format(TS_FMT),
                    backfill,
                    turnoverWritten,
                    breadthUpdated,
                    marginWritten,
                    southboundWritten,
                    etfCounts[0],
                    etfCounts[1],
                    etfCounts[2],
                    sectorCounts[0],
                    sectorCounts[1],
                    List.copyOf(notes)
            );
        } finally {
            syncAllRunning.set(false);
        }
    }

    /** 早间官方终值同步（T+1 09:05）：交易所 ETF 终值份额 + 两融 T-1 官方终值。 */
    public SyncReport syncMorningOfficial() {
        LocalDateTime now = LocalDateTime.now(CN);
        LocalDate today = now.toLocalDate();
        List<String> notes = new ArrayList<>();
        int marginWritten = syncMargin(repository.countMarketDaysWithMargin() < 60 ? 260 : 20, notes);
        boolean needSseBackfill = repository.countEtfFlowDatesByExchange("SSE") < 5;
        int[] etfCounts = syncExchangeEtfShares(now, needSseBackfill, notes);
        int[] sectorCounts = refreshLocalSectorCrowding(today);
        return new SyncReport(now.format(TS_FMT), false, 0, false, marginWritten, 0,
                etfCounts[0], etfCounts[1], etfCounts[2], sectorCounts[0], sectorCounts[1], List.copyOf(notes));
    }

    /** 盘后收盘同步（15:25）：两市成交量/成交额（含腾讯已收盘兜底）+ 涨跌宽度 + 南向资金 + 本地行业拥挤度聚合。 */
    public SyncReport syncCloseMarket() {
        LocalDateTime now = LocalDateTime.now(CN);
        LocalDate today = now.toLocalDate();
        List<String> notes = new ArrayList<>();
        int turnoverWritten = syncTurnover(today, false, repository.countMarketDaysWithTurnover() < 60, notes);
        boolean breadthUpdated = syncBreadth(now, notes);
        int southboundWritten = syncSouthbound(repository.countMarketDaysWithSouthbound() < 60 ? 240 : 20, notes);
        int[] sectorCounts = refreshLocalSectorCrowding(today);
        // 收盘后顺手增量保存跟踪个股当日主力资金流（带限速与东财冷却保护）
        syncTrackedStockMoneyflows(false, 25, notes);
        return new SyncReport(now.format(TS_FMT), false, turnoverWritten, breadthUpdated, 0, southboundWritten,
                0, 0, 0, sectorCounts[0], sectorCounts[1], List.copyOf(notes));
    }

    /** 晚间补充归档与校准（19:30）：用搜狐盘后终值校准当日成交额/成交量，并同步南向、两融与 ETF 官方份额。 */
    public SyncReport syncEveningCatchup() {
        LocalDateTime now = LocalDateTime.now(CN);
        LocalDate today = now.toLocalDate();
        List<String> notes = new ArrayList<>();
        int turnoverWritten = syncTurnover(today, false, false, notes);
        int marginWritten = syncMargin(repository.countMarketDaysWithMargin() < 60 ? 260 : 20, notes);
        int southboundWritten = syncSouthbound(10, notes);
        boolean needSseBackfill = repository.countEtfFlowDatesByExchange("SSE") < 5;
        int[] etfCounts = syncExchangeEtfShares(now, needSseBackfill, notes);
        int[] sectorCounts = refreshLocalSectorCrowding(today);
        return new SyncReport(now.format(TS_FMT), false, turnoverWritten, false, marginWritten, southboundWritten,
                etfCounts[0], etfCounts[1], etfCounts[2], sectorCounts[0], sectorCounts[1], List.copyOf(notes));
    }

    /**
     * 每日温和定量历史回补：从近往远补齐近 2 年沪深官方 ETF 每日份额（上交所 STAT_DATE + 深交所 scsj_fund_jjgm）
     * 与 A 股跟踪个股主力资金流，受单批限额与冷却保护，不触发限流、细水长流越补越全。
     */
    public HistoryBackfillReport runGentleHistoryBackfill(int maxSseDays, int maxSzseDays, int maxStocks) {
        LocalDateTime now = LocalDateTime.now(CN);
        LocalDate today = now.toLocalDate();
        List<String> notes = new ArrayList<>();
        if (!historyBackfillRunning.compareAndSet(false, true)) {
            notes.add("已有资金流历史回补任务在运行中，本次跳过");
            return new HistoryBackfillReport(now.format(TS_FMT), 0, 0, 0, 0, 0, 0, 0,
                    repository.countEtfFlowDatesByExchange("SSE"),
                    repository.countEtfFlowDatesByExchange("SZSE"),
                    List.copyOf(notes));
        }
        try {
            LocalDate floorDate = today.minusYears(HISTORY_TARGET_YEARS);
            Set<String> coreAndTracked = new HashSet<>(poolMetaByEtf().keySet());
            coreAndTracked.add("518880");
            coreAndTracked.addAll(repository.loadTrackedExtraEtfCodes());

            // 1. 交易所官方 ETF 份额为 T+1 早间终值，以最近已披露交易日（通常为上一交易日）为起点从近往远补齐缺失或半成品日期
            LocalDate latestAnchor = ChinaTradingCalendar.previousTradingDay(today);

            Set<LocalDate> completeSse = repository.findCompleteEtfDatesByExchange("SSE", floorDate, COMPLETE_EXCHANGE_ETF_MIN_COUNT);
            Set<LocalDate> completeSzse = repository.findCompleteEtfDatesByExchange("SZSE", floorDate, COMPLETE_EXCHANGE_ETF_MIN_COUNT);

            int sseDays = 0;
            int sseRows = 0;
            int sseAttempts = 0;
            LocalDate earliestTouched = null;
            int safeMaxSse = Math.max(0, Math.min(maxSseDays, 60));
            int maxSseAttempts = safeMaxSse * 2 + 4;
            LocalDate cursor = latestAnchor;
            while (sseDays < safeMaxSse && sseAttempts < maxSseAttempts && !cursor.isBefore(floorDate)) {
                if (!completeSse.contains(cursor)) {
                    sseAttempts++;
                    List<ExchangeEtfShareRow> hist = client.fetchSseEtfShares(cursor, notes);
                    if (hist.isEmpty()) {
                        // 上交所可能处于冷却或该日无披露，避免死循环
                        if (notes.stream().anyMatch(n -> n.contains("冷却") || n.contains("限流"))) break;
                    } else {
                        List<ExchangeEtfShareRow> selected = selectTrackedRows(hist, coreAndTracked, TOP_EXCHANGE_ETF_LIMIT);
                        if (!selected.isEmpty()) {
                            sseRows += repository.upsertExchangeEtfShares(selected, now);
                            sseDays++;
                            LocalDate actualDate = selected.get(0).tradeDate();
                            if (earliestTouched == null || actualDate.isBefore(earliestTouched)) {
                                earliestTouched = actualDate;
                            }
                        }
                    }
                    sleepQuietly(300L);
                }
                cursor = ChinaTradingCalendar.previousTradingDay(cursor);
            }

            int szseDays = 0;
            int szseRows = 0;
            int szseAttempts = 0;
            int safeMaxSzse = Math.max(0, Math.min(maxSzseDays, 60));
            int maxSzseAttempts = safeMaxSzse * 2 + 4;
            cursor = latestAnchor;
            while (szseDays < safeMaxSzse && szseAttempts < maxSzseAttempts && !cursor.isBefore(floorDate)) {
                if (!completeSzse.contains(cursor)) {
                    szseAttempts++;
                    List<ExchangeEtfShareRow> hist = client.fetchSzseEtfSharesByRange(cursor, cursor, null, notes);
                    if (hist.isEmpty()) {
                        if (notes.stream().anyMatch(n -> n.contains("冷却") || n.contains("限流"))) break;
                    } else {
                        List<ExchangeEtfShareRow> selected = selectTrackedRows(hist, coreAndTracked, TOP_EXCHANGE_ETF_LIMIT);
                        if (!selected.isEmpty()) {
                            szseRows += repository.upsertExchangeEtfShares(selected, now);
                            szseDays++;
                            LocalDate actualDate = selected.get(0).tradeDate();
                            if (earliestTouched == null || actualDate.isBefore(earliestTouched)) {
                                earliestTouched = actualDate;
                            }
                        }
                    }
                    sleepQuietly(400L);
                }
                cursor = ChinaTradingCalendar.previousTradingDay(cursor);
            }

            int recomputed = 0;
            if (earliestTouched != null) {
                recomputed = recomputeEtfFlowsSince(earliestTouched.minusDays(10), notes);
            }

            // 2. 温和同步跟踪个股主力资金流（龙头 16 只 + 用户持仓/自选个股）
            int[] stockRes = syncTrackedStockMoneyflows(true, Math.max(0, Math.min(maxStocks, 40)), notes);

            int totalSse = repository.countEtfFlowDatesByExchange("SSE");
            int totalSzse = repository.countEtfFlowDatesByExchange("SZSE");
            notes.add(String.format("本批温和回补：沪市ETF +%d天(%d行，累计%d天)、深市ETF +%d天(%d行，累计%d天)、个股资金流 %d只(%d行)",
                    sseDays, sseRows, totalSse, szseDays, szseRows, totalSzse, stockRes[0], stockRes[1]));
            return new HistoryBackfillReport(
                    now.format(TS_FMT), sseDays, sseRows, szseDays, szseRows,
                    recomputed, stockRes[0], stockRes[1], totalSse, totalSzse, List.copyOf(notes));
        } finally {
            historyBackfillRunning.set(false);
        }
    }

    /**
     * 按需非阻塞补齐单只标的资金流（供「市场行情」K 线打开时后台静默触发，绝不阻塞 K 线秒开）：
     * <ul>
     *   <li>深市 ETF（1 开头）：本地不足 60 天或最新披露滞后时，调深交所官方 scsj_fund_jjgm 按单代码拉近 1 年份额并重算净申赎；</li>
     *   <li>沪市 ETF（5 开头）：本地不足 60 天或最新披露滞后时，触发一次全沪市 35 个缺失/半成品交易日的温和补齐（全沪市 ETF 一起受益）；</li>
     *   <li>A 股个股：本地缺失或滞后时，调东财 fflow 拉取近 120 交易日主力资金流落库。</li>
     * </ul>
     */
    public void ensureSymbolFlowAsync(String assetType, String rawCode) {
        if (assetType == null || rawCode == null || !rawCode.trim().matches("[0-9]{6}")) return;
        String code = rawCode.trim();
        boolean isSseEtf = "ETF".equalsIgnoreCase(assetType) && code.startsWith("5");
        String key = isSseEtf ? "ETF:SSE_BATCH" : (assetType + ":" + code);
        long cooldownMin = isSseEtf ? 3 : 10;
        LocalDateTime now = LocalDateTime.now(CN);
        LocalDateTime lastTry = onDemandAttemptAt.get(key);
        if (lastTry != null && Duration.between(lastTry, now).toMinutes() < cooldownMin) {
            return;
        }
        if (onDemandAttemptAt.size() >= 400) {
            LocalDateTime cutoff = now.minusMinutes(15);
            onDemandAttemptAt.entrySet().removeIf(e -> e.getValue().isBefore(cutoff));
            if (onDemandAttemptAt.size() >= 400) onDemandAttemptAt.clear();
        }
        onDemandAttemptAt.put(key, now);

        onDemandExecutor.submit(() -> {
            try {
                LocalDate today = LocalDate.now(CN);
                LocalDate expectedEtfLatest = ChinaTradingCalendar.previousTradingDay(today);
                List<String> notes = new ArrayList<>();
                if ("ETF".equalsIgnoreCase(assetType) && code.startsWith("1")) {
                    int existing = repository.countEtfShareFlowDays(code, today.minusYears(1));
                    LocalDate latestDate = repository.findLatestEtfShareDate(code);
                    boolean stale = latestDate == null || latestDate.isBefore(expectedEtfLatest);
                    if (existing >= 60 && !stale) return;
                    LocalDate end1 = today;
                    LocalDate start1 = existing >= 60 ? latestDate.minusDays(5) : today.minusMonths(6).plusDays(2);
                    List<ExchangeEtfShareRow> all = new ArrayList<>(
                            client.fetchSzseEtfSharesByRange(start1, end1, code, notes));
                    LocalDate recomputeFrom = start1.minusDays(10);
                    if (existing < 60) {
                        LocalDate end2 = start1.minusDays(1);
                        LocalDate start2 = end2.minusMonths(6).plusDays(2);
                        sleepQuietly(350L);
                        all.addAll(client.fetchSzseEtfSharesByRange(start2, end2, code, notes));
                        recomputeFrom = start2.minusDays(10);
                    }
                    if (!all.isEmpty()) {
                        repository.upsertExchangeEtfShares(all, LocalDateTime.now(CN));
                        recomputeSingleEtfFlows(code, recomputeFrom);
                        log.info("按需补齐深市 ETF {} 官方份额 {} 天", code, all.size());
                    }
                } else if (isSseEtf) {
                    int existing = repository.countEtfShareFlowDays(code, today.minusYears(1));
                    LocalDate latestDate = repository.findLatestEtfShareDate(code);
                    boolean stale = latestDate == null || latestDate.isBefore(expectedEtfLatest);
                    if (existing >= 60 && !stale) return;
                    HistoryBackfillReport rep = runGentleHistoryBackfill(35, 0, 0);
                    log.info("按需触发沪市 ETF 温和回补（由 {} 触发）：补齐 {} 天 / {} 行，重算 {} 行",
                            code, rep.sseDaysFetched(), rep.sseRowsWritten(), rep.etfFlowsRecomputed());
                } else if ("STOCK".equalsIgnoreCase(assetType) && warehouseRepository != null) {
                    List<WarehouseRows.MoneyFlow> recent = warehouseRepository.moneyflow(code, 25);
                    LocalDate expected = ChinaTradingCalendar.isTradingDay(today) && now.toLocalTime().isAfter(LocalTime.of(15, 25))
                            ? today : ChinaTradingCalendar.previousTradingDay(today);
                    boolean stale = recent.isEmpty() || recent.get(recent.size() - 1).tradeDate().isBefore(expected);
                    if (!stale) return;
                    int lmt = recent.size() < 20 ? 0 : 15;
                    List<WarehouseRows.MoneyFlow> fetched = client.fetchStockMoneyFlow(code, lmt, notes);
                    if (!fetched.isEmpty()) {
                        warehouseRepository.upsertMoneyflows(fetched);
                        log.info("按需同步个股 {} 主力资金流 {} 天", code, fetched.size());
                    }
                }
            } catch (Exception e) {
                log.debug("后台按需补齐单标的资金流跳过 {}：{}", key, e.getMessage());
            }
        });
    }

    /** 温和同步跟踪个股的主力资金流（全量首次 120 天 / 日常收盘增量 10 天）。 */
    int[] syncTrackedStockMoneyflows(boolean preferFullHistory, int maxStocks, List<String> notes) {
        if (warehouseRepository == null || maxStocks <= 0) return new int[]{0, 0};
        LocalDateTime now = LocalDateTime.now(CN);
        LocalDate today = now.toLocalDate();
        LocalDate expected = ChinaTradingCalendar.isTradingDay(today) && now.toLocalTime().isAfter(LocalTime.of(15, 25))
                ? today : ChinaTradingCalendar.previousTradingDay(today);

        Set<String> tracked = repository.loadTrackedStockCodesForFlow();
        int synced = 0;
        int rowsWritten = 0;
        for (String code : tracked) {
            if (synced >= maxStocks) break;
            try {
                List<WarehouseRows.MoneyFlow> recent = warehouseRepository.moneyflow(code, 25);
                LocalDate latestDate = recent.isEmpty() ? null : recent.get(recent.size() - 1).tradeDate();
                boolean needFull = preferFullHistory && recent.size() < 25;
                boolean needUpdate = latestDate == null || latestDate.isBefore(expected);
                if (!needFull && !needUpdate) continue;

                int lmt = (latestDate == null || needFull) ? 0 : 10;
                List<WarehouseRows.MoneyFlow> fetched = client.fetchStockMoneyFlow(code, lmt, notes);
                if (fetched.isEmpty()) {
                    if (notes.stream().anyMatch(n -> n.contains("冷却") || n.contains("限流"))) break;
                } else {
                    warehouseRepository.upsertMoneyflows(fetched);
                    synced++;
                    rowsWritten += fetched.size();
                }
                sleepQuietly(350L);
            } catch (Exception e) {
                log.debug("同步个股主力资金流跳过 code={}：{}", code, e.getMessage());
            }
        }
        return new int[]{synced, rowsWritten};
    }

    private void recomputeSingleEtfFlows(String etfCode, LocalDate fromDate) {
        LocalDate anchorFrom = fromDate.minusDays(14);
        List<EtfShareFlowRow> list = repository.findEtfShareFlowHistoryBetween(etfCode, anchorFrom, LocalDate.now(CN));
        if (list.size() < 2) return;
        Map<String, Map<LocalDate, EtfPriceRef>> priceRefs =
                repository.loadEtfPriceRefs(List.of(etfCode), anchorFrom.minusDays(7));
        Map<LocalDate, EtfPriceRef> codePrices = priceRefs.get(etfCode);
        List<Object[]> updates = new ArrayList<>(list.size());
        for (int i = 1; i < list.size(); i++) {
            EtfShareFlowRow cur = list.get(i);
            if (cur.tradeDate().isBefore(fromDate)) continue;
            EtfShareFlowRow prev = list.get(i - 1);
            // 相邻披露间隔超过 15 个自然日视为历史断档，避免将多周累计份额错算为单日净申赎
            if (ChronoUnit.DAYS.between(prev.tradeDate(), cur.tradeDate()) > 15) continue;
            EtfPriceRef ref = findNearestPriceRef(codePrices, cur.tradeDate());
            BigDecimal refPrice = ref != null ? ref.refPrice() : null;
            BigDecimal turnover = ref != null ? ref.turnoverAmount() : null;
            BigDecimal delta = null;
            BigDecimal estFlow = null;
            if (prev.totalUnits() != null && prev.totalUnits().signum() > 0) {
                delta = cur.totalUnits().subtract(prev.totalUnits());
                if (!isSuspectedSplit(prev.totalUnits(), delta) && refPrice != null && refPrice.signum() > 0) {
                    estFlow = delta.multiply(refPrice).setScale(4, RoundingMode.HALF_UP);
                }
            }
            updates.add(new Object[]{delta, refPrice, estFlow, turnover, cur.etfCode(), java.sql.Date.valueOf(cur.tradeDate())});
        }
        repository.updateComputedEtfFlows(updates);
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    /** 纯零外呼本地行业与 ETF 赛道拥挤度聚合（可用于启动预热或盘后补算）。 */
    public int[] refreshLocalSectorCrowding(LocalDate today) {
        LocalDate from = today.minusDays(420);
        List<SectorFlowRecord> industryRows = repository.aggregateIndustryFlowsFromPrefetch(from);
        int indWritten = repository.upsertSectorFlows(industryRows);

        List<SectorFlowRecord> etfCatRows = buildEtfCategorySectorRecords(from);
        int etfCatWritten = repository.upsertSectorFlows(etfCatRows);

        // 同时用本地预取快照批量回填缺失的历史涨跌家数（仅补 NULL，绝不覆盖权威全市场三市统计）
        Map<LocalDate, int[]> prefetchBreadth = repository.loadBreadthFromPrefetch(from);
        repository.batchBackfillBreadthIfNull(prefetchBreadth, "screener-prefetch");
        return new int[]{indWritten, etfCatWritten};
    }

    // =========================================================================
    // 3. 分模块采集实现
    // =========================================================================

    private int syncTurnover(LocalDate today, boolean fullBackfill, boolean coldStartBackfill, List<String> notes) {
        LocalDate from = fullBackfill
                ? FULL_TURNOVER_START_DATE
                : (coldStartBackfill ? today.minusDays(420) : today.minusDays(25));
        List<DailyTurnoverBar> bars = client.fetchTurnoverHistory(from, today, notes);
        int written = 0;
        LocalDate latestSohuDate = null;
        if (!bars.isEmpty()) {
            written = repository.upsertTurnoverBars(bars, MarketFlowClient.SOURCE_SOHU);
            for (DailyTurnoverBar b : bars) {
                if (b.tradeDate() != null && (latestSohuDate == null || b.tradeDate().isAfter(latestSohuDate))) {
                    latestSohuDate = b.tradeDate();
                }
            }
        }
        // 搜狐盘后日线常延迟至晚间更新：若交易日已过 15:00 且搜狐尚无当日条，使用腾讯已收盘报价实时兜底当日记录（19:30 再由搜狐校准）
        LocalTime nowTime = LocalTime.now(CN);
        if (ChinaTradingCalendar.isTradingDay(today)
                && nowTime.isAfter(LocalTime.of(15, 0))
                && (latestSohuDate == null || latestSohuDate.isBefore(today))) {
            written += syncTodayTurnoverFromLiveQuotes(today, notes);
        }
        return written;
    }

    private int syncTodayTurnoverFromLiveQuotes(LocalDate today, List<String> notes) {
        if (pulseClient == null) return 0;
        try {
            List<String> qNotes = new ArrayList<>();
            Map<String, RawQuote> quotes = pulseClient.fetchQuotes(
                    List.of("sh000001", "sz399001", "bj899050"), qNotes);
            RawQuote sh = quotes.get("sh000001");
            RawQuote sz = quotes.get("sz399001");
            RawQuote bj = quotes.get("bj899050");
            if (sh == null || sz == null || sh.amountYuan() == null || sz.amountYuan() == null
                    || sh.amountYuan().signum() <= 0 || sz.amountYuan().signum() <= 0) {
                return 0;
            }
            // 严格校对报价日期就是今日，绝不把上一交易日旧行情误写成今天
            if (sh.quoteTime() == null || sz.quoteTime() == null
                    || !today.equals(sh.quoteTime().toLocalDate())
                    || !today.equals(sz.quoteTime().toLocalDate())) {
                return 0;
            }
            BigDecimal bjAmt = (bj != null && bj.amountYuan() != null && bj.amountYuan().signum() > 0
                    && bj.quoteTime() != null && today.equals(bj.quoteTime().toLocalDate()))
                    ? bj.amountYuan()
                    : null;
            DailyTurnoverBar todayBar = new DailyTurnoverBar(
                    today,
                    sh.amountYuan(),
                    sz.amountYuan(),
                    bjAmt,
                    sh.amountYuan().add(sz.amountYuan()),
                    null,
                    null,
                    null,
                    sh.price(),
                    sh.pctChange(),
                    sz.price(),
                    sz.pctChange()
            );
            return repository.upsertTurnoverBars(List.of(todayBar), "tencent-close-fallback");
        } catch (Exception e) {
            log.debug("收盘腾讯实时指数成交兜底跳过：{}", e.getMessage());
            return 0;
        }
    }

    private boolean syncBreadth(LocalDateTime now, List<String> notes) {
        LocalDate today = now.toLocalDate();
        // 仅在交易日收盘后或盘中取当日实时涨跌家数，休市日避免把上一日实时快照误标成今天
        if (!ChinaTradingCalendar.isTradingDay(today) || now.toLocalTime().isBefore(LocalTime.of(9, 30))) {
            return false;
        }
        List<String> degradations = new ArrayList<>();
        RawBreadthFlow bf = pulseClient.fetchMarketBreadthAndFlow(degradations);
        notes.addAll(degradations);
        if (bf == null || (bf.upCount() + bf.downCount() + bf.flatCount() == 0 && bf.netInflowYuan() == null)) {
            return false;
        }
        String breadthSource = (bf.source() != null && !bf.source().isBlank())
                ? bf.source()
                : MarketDataClient.PROVIDER_EASTMONEY;
        repository.upsertBreadth(
                today,
                bf.upCount() > 0 || bf.downCount() > 0 ? bf.upCount() : null,
                bf.upCount() > 0 || bf.downCount() > 0 ? bf.downCount() : null,
                bf.upCount() > 0 || bf.downCount() > 0 ? bf.flatCount() : null,
                bf.netInflowYuan(),
                breadthSource
        );
        return true;
    }

    private int syncMargin(int pageSize, List<String> notes) {
        List<DailyMarginBar> bars = client.fetchMarginHistory(pageSize, notes);
        if (bars.isEmpty()) return 0;
        return repository.upsertMarginBars(bars, MarketFlowClient.SOURCE_EM_MARGIN);
    }

    private int syncSouthbound(int tradingDays, List<String> notes) {
        List<DailySouthboundBar> bars = client.fetchSouthboundHistory(tradingDays, notes);
        if (bars.isEmpty()) return 0;
        return repository.upsertSouthboundBars(bars, MarketFlowClient.SOURCE_EM_SOUTHBOUND);
    }

    private int[] syncExchangeEtfShares(LocalDateTime now, boolean sseBackfill, List<String> notes) {
        Set<String> coreAndTracked = new HashSet<>(poolMetaByEtf().keySet());
        coreAndTracked.add("518880");
        coreAndTracked.addAll(repository.loadTrackedExtraEtfCodes());

        int sseWritten = 0;
        List<ExchangeEtfShareRow> sseLatest = client.fetchSseEtfShares(null, notes);
        List<ExchangeEtfShareRow> sseSelected = selectTrackedRows(sseLatest, coreAndTracked, TOP_EXCHANGE_ETF_LIMIT);
        if (!sseSelected.isEmpty()) {
            sseWritten += repository.upsertExchangeEtfShares(sseSelected, now);
            repository.mirrorUnitsToEtfObservation(sseSelected, coreAndTracked);

            if (sseBackfill) {
                LocalDate cursor = sseSelected.get(0).tradeDate();
                Set<String> sseTrackedCodes = new HashSet<>(coreAndTracked);
                sseSelected.forEach(r -> sseTrackedCodes.add(r.etfCode()));
                for (int i = 0; i < SSE_COLD_BACKFILL_DAYS; i++) {
                    cursor = ChinaTradingCalendar.previousTradingDay(cursor);
                    List<ExchangeEtfShareRow> hist = client.fetchSseEtfShares(cursor, notes);
                    if (hist.isEmpty()) break;
                    List<ExchangeEtfShareRow> filtered = hist.stream()
                            .filter(r -> sseTrackedCodes.contains(r.etfCode()))
                            .toList();
                    sseWritten += repository.upsertExchangeEtfShares(filtered, now);
                }
            }
        }

        int szseWritten = 0;
        List<ExchangeEtfShareRow> szseLatest = client.fetchSzseEtfShares(notes);
        List<ExchangeEtfShareRow> szseSelected = selectTrackedRows(szseLatest, coreAndTracked, TOP_EXCHANGE_ETF_LIMIT);
        if (!szseSelected.isEmpty()) {
            szseWritten = repository.upsertExchangeEtfShares(szseSelected, now);
            repository.mirrorUnitsToEtfObservation(szseSelected, coreAndTracked);
        }

        int recomputed = recomputeRecentEtfFlows(now.toLocalDate(), notes);
        return new int[]{sseWritten, szseWritten, recomputed};
    }

    static List<ExchangeEtfShareRow> selectTrackedRows(
            List<ExchangeEtfShareRow> allRows, Set<String> mustTrack, int topByUnitsLimit) {
        if (allRows == null || allRows.isEmpty()) return List.of();
        Map<String, ExchangeEtfShareRow> picked = new LinkedHashMap<>();
        for (ExchangeEtfShareRow r : allRows) {
            if (mustTrack.contains(r.etfCode())) {
                picked.put(r.etfCode(), r);
            }
        }
        allRows.stream()
                .sorted(Comparator.comparing(ExchangeEtfShareRow::totalUnits, Comparator.reverseOrder()))
                .limit(Math.max(0, topByUnitsLimit))
                .forEach(r -> picked.putIfAbsent(r.etfCode(), r));
        return List.copyOf(picked.values());
    }

    /**
     * 按时间顺序重算近 90 天每只 ETF 的份额日变动与估算净申赎金额（单位：元）。
     */
    int recomputeRecentEtfFlows(LocalDate today, List<String> notes) {
        return recomputeEtfFlowsSince(today.minusDays(95), notes);
    }

    /**
     * 按时间顺序重算指定起始日期至今全部已入库 ETF 的份额日变动与估算净申赎金额（单位：元）。
     */
    int recomputeEtfFlowsSince(LocalDate from, List<String> notes) {
        // 多向前取 14 个自然日作为边界日的前驱锚点，避免窗口首日 i==0 找不到前驱把历史净申赎抹成 NULL
        LocalDate anchorFrom = from.minusDays(14);
        List<EtfShareFlowRow> allRows = repository.findEtfShareFlowsSince(anchorFrom);
        if (allRows.isEmpty()) return 0;

        Map<String, List<EtfShareFlowRow>> byCode = new LinkedHashMap<>();
        for (EtfShareFlowRow r : allRows) {
            byCode.computeIfAbsent(r.etfCode(), k -> new ArrayList<>()).add(r);
        }

        Map<String, Map<LocalDate, EtfPriceRef>> priceRefs = repository.loadEtfPriceRefs(byCode.keySet(), anchorFrom.minusDays(7));

        // 若最新一日有核心/大盘 ETF 尚未在本地日线中找到参考价，用 1 次轻量腾讯批量行情补齐参考净值/现价
        List<String> missingPriceSymbols = new ArrayList<>();
        for (Map.Entry<String, List<EtfShareFlowRow>> entry : byCode.entrySet()) {
            String code = entry.getKey();
            List<EtfShareFlowRow> list = entry.getValue();
            if (list.size() < 2) continue;
            LocalDate lastDate = list.get(list.size() - 1).tradeDate();
            if (findNearestPriceRef(priceRefs.get(code), lastDate) == null && missingPriceSymbols.size() < 90) {
                missingPriceSymbols.add((code.startsWith("5") ? "sh" : "sz") + code);
            }
        }
        Map<String, BigDecimal> liveFallbackPrice = new HashMap<>();
        Map<String, BigDecimal> liveFallbackTurnover = new HashMap<>();
        if (!missingPriceSymbols.isEmpty()) {
            List<String> qNotes = new ArrayList<>();
            Map<String, RawQuote> liveQuotes = pulseClient.fetchQuotes(missingPriceSymbols, qNotes);
            for (RawQuote q : liveQuotes.values()) {
                BigDecimal p = (q.iopv() != null && q.iopv().signum() > 0) ? q.iopv() : q.price();
                if (q.code() != null && p != null && p.signum() > 0) {
                    liveFallbackPrice.put(q.code(), p);
                }
                if (q.code() != null && q.amountYuan() != null && q.amountYuan().signum() > 0) {
                    liveFallbackTurnover.put(q.code(), q.amountYuan());
                }
            }
        }

        List<Object[]> updates = new ArrayList<>();
        for (Map.Entry<String, List<EtfShareFlowRow>> entry : byCode.entrySet()) {
            String code = entry.getKey();
            List<EtfShareFlowRow> list = entry.getValue();
            list.sort(Comparator.comparing(EtfShareFlowRow::tradeDate));
            Map<LocalDate, EtfPriceRef> codePrices = priceRefs.get(code);

            // 仅从 i = 1（具备真实前驱日）且 trade_date >= from 起更新，绝不拿 null 覆写无前驱的窗口边界日
            for (int i = 1; i < list.size(); i++) {
                EtfShareFlowRow cur = list.get(i);
                if (cur.tradeDate().isBefore(from)) continue;
                EtfShareFlowRow prev = list.get(i - 1);
                if (ChronoUnit.DAYS.between(prev.tradeDate(), cur.tradeDate()) > 15) continue;

                EtfPriceRef ref = findNearestPriceRef(codePrices, cur.tradeDate());
                BigDecimal refPrice = ref != null ? ref.refPrice() : null;
                BigDecimal turnover = ref != null ? ref.turnoverAmount() : null;
                if (refPrice == null && i == list.size() - 1) {
                    refPrice = liveFallbackPrice.get(code);
                    if (turnover == null) {
                        turnover = liveFallbackTurnover.get(code);
                    }
                }

                BigDecimal delta = null;
                BigDecimal estFlow = null;
                if (prev.totalUnits() != null && prev.totalUnits().signum() > 0) {
                    delta = cur.totalUnits().subtract(prev.totalUnits());
                    boolean suspectSplit = isSuspectedSplit(prev.totalUnits(), delta);
                    if (!suspectSplit && refPrice != null && refPrice.signum() > 0) {
                        estFlow = delta.multiply(refPrice).setScale(4, RoundingMode.HALF_UP);
                    }
                }

                updates.add(new Object[]{
                        delta,
                        refPrice,
                        estFlow,
                        turnover,
                        cur.etfCode(),
                        java.sql.Date.valueOf(cur.tradeDate())
                });
            }
        }
        return repository.updateComputedEtfFlows(updates);
    }

    /** 拦截大规模 ETF 发生 1 拆 2 / 2 合 1 造成的伪巨额净申赎尖峰。 */
    static boolean isSuspectedSplit(BigDecimal prevUnits, BigDecimal delta) {
        if (prevUnits == null || delta == null || prevUnits.compareTo(SPLIT_CHECK_MIN_UNITS) < 0) {
            return false;
        }
        double ratio = delta.doubleValue() / prevUnits.doubleValue();
        return ratio >= 0.90 || ratio <= -0.45;
    }

    private static EtfPriceRef findNearestPriceRef(@Nullable Map<LocalDate, EtfPriceRef> byDate, LocalDate target) {
        if (byDate == null || byDate.isEmpty() || target == null) return null;
        EtfPriceRef exact = byDate.get(target);
        if (exact != null) return exact;
        for (int offset = 1; offset <= 4; offset++) {
            EtfPriceRef before = byDate.get(target.minusDays(offset));
            if (before != null) return before;
            EtfPriceRef after = byDate.get(target.plusDays(offset));
            if (after != null) return after;
        }
        return null;
    }

    // =========================================================================
    // 4. 本地聚合与看板组装
    // =========================================================================

    private List<SectorFlowRecord> buildEtfCategorySectorRecords(LocalDate fromDate) {
        Map<String, String> codeToCategoryLabel = new LinkedHashMap<>();
        for (IndexFundPool.Fund f : indexFundPool.withEtf()) {
            if (f.etfCode() != null && !f.etfCode().isBlank()) {
                codeToCategoryLabel.put(f.etfCode(), MarketFlowRules.categoryLabel(f.category()));
            }
        }
        codeToCategoryLabel.putIfAbsent("518880", MarketFlowRules.categoryLabel("gold"));

        List<EtfDailyAmountBar> bars = repository.loadEtfDailyAmounts(codeToCategoryLabel.keySet(), fromDate);
        if (bars.isEmpty()) return List.of();

        // 按 (tradeDate, categoryLabel) 聚合
        record Acc(List<BigDecimal> amounts, List<BigDecimal> pcts) {}
        Map<LocalDate, Map<String, Acc>> byDateCat = new TreeMap<>();
        Map<LocalDate, BigDecimal> dayTotals = new HashMap<>();

        for (EtfDailyAmountBar b : bars) {
            String cat = codeToCategoryLabel.get(b.etfCode());
            if (cat == null) continue;
            byDateCat.computeIfAbsent(b.tradeDate(), k -> new LinkedHashMap<>())
                    .computeIfAbsent(cat, k -> new Acc(new ArrayList<>(), new ArrayList<>()))
                    .amounts().add(b.amount());
            if (b.pctChange() != null) {
                byDateCat.get(b.tradeDate()).get(cat).pcts().add(b.pctChange());
            }
            dayTotals.merge(b.tradeDate(), b.amount(), BigDecimal::add);
        }

        List<SectorFlowRecord> out = new ArrayList<>();
        for (Map.Entry<LocalDate, Map<String, Acc>> dayEntry : byDateCat.entrySet()) {
            LocalDate d = dayEntry.getKey();
            BigDecimal totalDayAmt = dayTotals.get(d);
            if (totalDayAmt == null || totalDayAmt.signum() <= 0) continue;
            // 至少 3 个赛道有成交数据才记入，避免残缺日扭曲占比
            if (dayEntry.getValue().size() < 3) continue;

            for (Map.Entry<String, Acc> catEntry : dayEntry.getValue().entrySet()) {
                Acc acc = catEntry.getValue();
                BigDecimal catAmt = acc.amounts().stream().reduce(BigDecimal.ZERO, BigDecimal::add);
                BigDecimal share = catAmt.multiply(HUNDRED).divide(totalDayAmt, 4, RoundingMode.HALF_UP);
                BigDecimal avgPct = null;
                int up = 0;
                int down = 0;
                if (!acc.pcts().isEmpty()) {
                    BigDecimal pctSum = BigDecimal.ZERO;
                    for (BigDecimal p : acc.pcts()) {
                        pctSum = pctSum.add(p);
                        if (p.signum() > 0) up++;
                        else if (p.signum() < 0) down++;
                    }
                    avgPct = pctSum.divide(BigDecimal.valueOf(acc.pcts().size()), 4, RoundingMode.HALF_UP);
                }
                out.add(new SectorFlowRecord(
                        d,
                        MarketFlowRules.SCOPE_ETF_CATEGORY,
                        catEntry.getKey(),
                        acc.amounts().size(),
                        catAmt,
                        share,
                        null,
                        avgPct,
                        acc.pcts().isEmpty() ? null : up,
                        acc.pcts().isEmpty() ? null : down,
                        null,
                        "md-price-daily"
                ));
            }
        }
        return out;
    }

    MarketOverview buildMarketOverview(List<MarketFlowRow> rows, int displayDays) {
        return buildMarketOverview(rows, displayDays, Map.of(), Map.of(), Map.of(), Map.of());
    }

    MarketOverview buildMarketOverview(
            List<MarketFlowRow> rows,
            int displayDays,
            Map<LocalDate, BigDecimal> broadEtfFlowByDate,
            Map<LocalDate, BigDecimal> hs300ByDate,
            Map<LocalDate, BigDecimal> csi1000ByDate,
            Map<LocalDate, BigDecimal> top5IndShareByDate) {
        if (rows == null || rows.isEmpty()) {
            return new MarketOverview(
                    null, null, null, null, null, null, null, null, null, null, 0,
                    "INSUFFICIENT", "样本积累中",
                    null, null, null, null, null, null, null,
                    null, null, null, null, null, null, null,
                    null, null, null, null, null,
                    List.of(), List.of()
            );
        }

        List<BigDecimal> allAmounts = rows.stream().map(MarketFlowRow::totalAmount).toList();
        List<BigDecimal> ma20List = MarketFlowRules.rollingMa(allAmounts, 20, 2);

        List<BigDecimal> validAmounts = rows.stream()
                .map(MarketFlowRow::totalAmount)
                .filter(Objects::nonNull)
                .toList();
        List<BigDecimal> window1Y = validAmounts.size() > 250
                ? validAmounts.subList(validAmounts.size() - 250, validAmounts.size())
                : validAmounts;

        MarketFlowRow earliestTurnoverRow = firstMatching(rows, r -> r.totalAmount() != null);
        MarketFlowRow latestTurnoverRow = lastMatching(rows, r -> r.totalAmount() != null);
        MarketFlowRow prevTurnoverRow = prevMatching(rows, r -> r.totalAmount() != null);
        BigDecimal latestAmt = latestTurnoverRow == null ? null : latestTurnoverRow.totalAmount();
        BigDecimal prevAmt = prevTurnoverRow == null ? null : prevTurnoverRow.totalAmount();
        BigDecimal amtDelta = (latestAmt != null && prevAmt != null) ? latestAmt.subtract(prevAmt) : null;
        BigDecimal amtDeltaPct = MarketFlowRules.pctDelta(latestAmt, prevAmt);
        BigDecimal latestMa20 = MarketFlowRules.averageLast(validAmounts, 20, 2);
        BigDecimal vsMa20 = MarketFlowRules.safeRatio(latestAmt, latestMa20, 3);
        BigDecimal pct1Y = MarketFlowRules.percentileRank(window1Y, latestAmt, 30);
        BigDecimal pctAll = validAmounts.size() > 260
                ? MarketFlowRules.percentileRank(validAmounts, latestAmt, 260)
                : null;
        MarketFlowRules.Temperature temp = MarketFlowRules.evaluateTurnoverTemperature(pct1Y, vsMa20);

        MarketFlowRow latestBreadthRow = lastMatching(rows, r -> r.upCount() != null || r.downCount() != null);
        BigDecimal latestUpRatio = latestBreadthRow == null
                ? null
                : MarketFlowRules.computeUpRatioPct(latestBreadthRow.upCount(), latestBreadthRow.downCount());
        MarketFlowRow latestMainRow = lastMatching(rows, r -> r.mainNetInflow() != null);

        List<BigDecimal> validMarginNets = rows.stream()
                .map(MarketFlowRow::marginNetBuy)
                .filter(Objects::nonNull)
                .toList();
        MarketFlowRow latestMarginRow = lastMatching(rows, r -> r.marginBalance() != null || r.marginNetBuy() != null);
        MarketFlowRow latestMarginRatioRow = lastMatching(
                rows, r -> MarketFlowRules.computeMarginBuyRatioPct(r.marginBuyAmount(), r.totalAmount()) != null);
        BigDecimal latestMarginBuyRatio = latestMarginRatioRow == null
                ? null
                : MarketFlowRules.computeMarginBuyRatioPct(
                        latestMarginRatioRow.marginBuyAmount(), latestMarginRatioRow.totalAmount());

        List<BigDecimal> validSouthNets = rows.stream()
                .map(MarketFlowRow::southboundNetInflow)
                .filter(Objects::nonNull)
                .toList();
        MarketFlowRow latestSouthRow = lastMatching(rows, r -> r.southboundNetInflow() != null);

        List<BigDecimal> broadFlowsChronological = new ArrayList<>();
        if (broadEtfFlowByDate != null && !broadEtfFlowByDate.isEmpty()) {
            TreeMap<LocalDate, BigDecimal> sortedBroad = new TreeMap<>(broadEtfFlowByDate);
            broadFlowsChronological.addAll(sortedBroad.values());
        }
        BigDecimal broadEtf5D = MarketFlowRules.sumLast(broadFlowsChronological, 5);

        List<RegimeSignalItem> regimeSignals = MarketFlowRules.buildRegimeSignals(
                temp, vsMa20, pct1Y, latestUpRatio, latestMarginBuyRatio, broadEtf5D);

        int start = Math.max(0, rows.size() - displayDays);
        // 计算展示区间内首日归一化大小盘相对强弱基数（沪深300 / 中证1000 = 100.0）
        BigDecimal baseStyleRatio = null;
        for (int i = start; i < rows.size(); i++) {
            LocalDate d = rows.get(i).tradeDate();
            BigDecimal h = hs300ByDate == null ? null : hs300ByDate.get(d);
            BigDecimal c = csi1000ByDate == null ? null : csi1000ByDate.get(d);
            if (h != null && c != null && h.signum() > 0 && c.signum() > 0) {
                baseStyleRatio = h.divide(c, 8, RoundingMode.HALF_UP);
                break;
            }
        }

        List<MarketFlowPoint> series = new ArrayList<>(rows.size() - start);
        for (int i = start; i < rows.size(); i++) {
            MarketFlowRow r = rows.get(i);
            LocalDate d = r.tradeDate();
            BigDecimal upRatio = MarketFlowRules.computeUpRatioPct(r.upCount(), r.downCount());
            BigDecimal marginBuyRatio = MarketFlowRules.computeMarginBuyRatioPct(r.marginBuyAmount(), r.totalAmount());
            BigDecimal h300 = hs300ByDate == null ? null : hs300ByDate.get(d);
            BigDecimal c1000 = csi1000ByDate == null ? null : csi1000ByDate.get(d);
            BigDecimal styleRatio = null;
            if (baseStyleRatio != null && baseStyleRatio.signum() > 0
                    && h300 != null && c1000 != null && h300.signum() > 0 && c1000.signum() > 0) {
                BigDecimal curRatio = h300.divide(c1000, 8, RoundingMode.HALF_UP);
                styleRatio = curRatio.multiply(HUNDRED).divide(baseStyleRatio, 2, RoundingMode.HALF_UP);
            }
            BigDecimal broadFlow = broadEtfFlowByDate == null ? null : broadEtfFlowByDate.get(d);
            BigDecimal top5Ind = top5IndShareByDate == null ? null : top5IndShareByDate.get(d);

            series.add(new MarketFlowPoint(
                    d.toString(),
                    r.shAmount(),
                    r.szAmount(),
                    r.bjAmount(),
                    r.totalAmount(),
                    ma20List.get(i),
                    r.totalVolume(),
                    r.shClose(),
                    r.shPctChange(),
                    r.szClose(),
                    r.szPctChange(),
                    r.upCount(),
                    r.downCount(),
                    r.flatCount(),
                    upRatio,
                    r.mainNetInflow(),
                    r.marginBalance(),
                    r.marginFinanceBalance(),
                    r.marginBuyAmount(),
                    marginBuyRatio,
                    r.marginNetBuy(),
                    r.southboundNetInflow(),
                    r.southboundShNet(),
                    r.southboundSzNet(),
                    r.southboundDealAmount(),
                    h300,
                    c1000,
                    styleRatio,
                    broadFlow,
                    top5Ind
            ));
        }

        return new MarketOverview(
                earliestTurnoverRow == null ? null : earliestTurnoverRow.tradeDate().toString(),
                latestTurnoverRow == null ? null : latestTurnoverRow.tradeDate().toString(),
                latestAmt,
                prevAmt,
                amtDelta,
                amtDeltaPct,
                latestMa20,
                vsMa20,
                pct1Y,
                pctAll,
                validAmounts.size(),
                temp.code(),
                temp.label(),
                latestTurnoverRow == null ? null : latestTurnoverRow.totalVolume(),
                latestTurnoverRow == null ? null : latestTurnoverRow.bjAmount(),
                latestBreadthRow == null ? null : latestBreadthRow.upCount(),
                latestBreadthRow == null ? null : latestBreadthRow.downCount(),
                latestBreadthRow == null ? null : latestBreadthRow.flatCount(),
                latestUpRatio,
                latestMainRow == null ? null : latestMainRow.mainNetInflow(),
                latestMarginRow == null ? null : latestMarginRow.tradeDate().toString(),
                latestMarginRow == null ? null : latestMarginRow.marginBalance(),
                latestMarginRow == null ? null : latestMarginRow.marginFinanceBalance(),
                latestMarginBuyRatio,
                latestMarginRow == null ? null : latestMarginRow.marginNetBuy(),
                MarketFlowRules.sumLast(validMarginNets, 5),
                MarketFlowRules.sumLast(validMarginNets, 20),
                latestSouthRow == null ? null : latestSouthRow.tradeDate().toString(),
                latestSouthRow == null ? null : latestSouthRow.southboundNetInflow(),
                MarketFlowRules.sumLast(validSouthNets, 5),
                MarketFlowRules.sumLast(validSouthNets, 20),
                broadEtf5D,
                regimeSignals,
                series
        );
    }

    EtfFlowOverview buildEtfFlowOverview(List<EtfShareFlowRow> rows) {
        if (rows == null || rows.isEmpty()) {
            return new EtfFlowOverview(null, null, null, 0, 0, null, null,
                    List.of(), List.of(), List.of(), List.of());
        }

        Map<String, IndexFundPool.Fund> poolByCode = poolMetaByEtf();
        Map<String, List<EtfShareFlowRow>> byCode = new LinkedHashMap<>();
        LocalDate latestAny = null;
        LocalDate latestSse = null;
        LocalDate latestSzse = null;

        for (EtfShareFlowRow r : rows) {
            byCode.computeIfAbsent(r.etfCode(), k -> new ArrayList<>()).add(r);
            if (latestAny == null || r.tradeDate().isAfter(latestAny)) latestAny = r.tradeDate();
            if ("SSE".equals(r.exchange()) && (latestSse == null || r.tradeDate().isAfter(latestSse))) {
                latestSse = r.tradeDate();
            }
            if ("SZSE".equals(r.exchange()) && (latestSzse == null || r.tradeDate().isAfter(latestSzse))) {
                latestSzse = r.tradeDate();
            }
        }

        List<EtfFlowItem> items = new ArrayList<>(byCode.size());
        Map<String, List<EtfFlowItem>> byCategory = new LinkedHashMap<>();
        BigDecimal total1D = BigDecimal.ZERO;
        BigDecimal total5D = BigDecimal.ZERO;
        int valid1DCount = 0;
        int valid5DCount = 0;

        for (Map.Entry<String, List<EtfShareFlowRow>> entry : byCode.entrySet()) {
            String code = entry.getKey();
            List<EtfShareFlowRow> list = entry.getValue();
            list.sort(Comparator.comparing(EtfShareFlowRow::tradeDate));
            EtfShareFlowRow last = list.get(list.size() - 1);

            IndexFundPool.Fund fund = poolByCode.get(code);
            boolean isGold = "518880".equals(code);
            String category = fund != null ? fund.category() : (isGold ? "gold" : "other");
            String catLabel = MarketFlowRules.categoryLabel(category);
            String indexName = fund != null ? fund.indexName() : (isGold ? "黄金" : null);
            String displayName = (last.etfName() != null && !last.etfName().isBlank())
                    ? last.etfName()
                    : (fund != null ? fund.etfName() : code);

            List<BigDecimal> flows = list.stream().map(EtfShareFlowRow::estNetFlow).toList();
            BigDecimal flow1D = last.estNetFlow();
            BigDecimal flow5D = MarketFlowRules.sumLast(flows, 5);
            BigDecimal flow20D = MarketFlowRules.sumLast(flows, 20);
            int streak = MarketFlowRules.computeFlowStreak(flows);

            if (flow1D != null) {
                total1D = total1D.add(flow1D);
                valid1DCount++;
            }
            if (flow5D != null) {
                total5D = total5D.add(flow5D);
                valid5DCount++;
            }

            EtfFlowItem item = new EtfFlowItem(
                    code,
                    displayName,
                    last.exchange(),
                    category,
                    catLabel,
                    indexName,
                    fund != null || isGold,
                    last.tradeDate().toString(),
                    last.totalUnits(),
                    last.unitsDelta(),
                    last.refPrice(),
                    flow1D,
                    flow5D,
                    flow20D,
                    streak,
                    last.turnoverAmount(),
                    list.size(),
                    last.source()
            );
            items.add(item);
            byCategory.computeIfAbsent(category, k -> new ArrayList<>()).add(item);
        }

        List<EtfFlowItem> inflows = items.stream()
                .filter(i -> i.estNetFlow1D() != null && i.estNetFlow1D().signum() > 0)
                .sorted(MarketFlowRules.BY_FLOW_DESC)
                .limit(12)
                .toList();

        List<EtfFlowItem> outflows = items.stream()
                .filter(i -> i.estNetFlow1D() != null && i.estNetFlow1D().signum() < 0)
                .sorted(MarketFlowRules.BY_FLOW_ASC)
                .limit(12)
                .toList();

        List<EtfCategoryFlowSummary> catSummaries = new ArrayList<>();
        for (Map.Entry<String, List<EtfFlowItem>> e : byCategory.entrySet()) {
            List<EtfFlowItem> group = e.getValue();
            BigDecimal sum1D = sumNonNull(group.stream().map(EtfFlowItem::estNetFlow1D).toList());
            BigDecimal sum5D = sumNonNull(group.stream().map(EtfFlowItem::estNetFlow5D).toList());
            BigDecimal sum20D = sumNonNull(group.stream().map(EtfFlowItem::estNetFlow20D).toList());
            BigDecimal turn1D = sumNonNull(group.stream().map(EtfFlowItem::turnoverAmount).toList());
            catSummaries.add(new EtfCategoryFlowSummary(
                    e.getKey(),
                    MarketFlowRules.categoryLabel(e.getKey()),
                    group.size(),
                    sum1D,
                    sum5D,
                    sum20D,
                    turn1D
            ));
        }
        catSummaries.sort(Comparator.comparing(EtfCategoryFlowSummary::estNetFlow1D,
                Comparator.nullsLast(Comparator.reverseOrder())));

        // 全量列表按绝对资金流优先（无资金流时按份额规模降序）
        items.sort((a, b) -> {
            BigDecimal fa = a.estNetFlow1D() == null ? null : a.estNetFlow1D().abs();
            BigDecimal fb = b.estNetFlow1D() == null ? null : b.estNetFlow1D().abs();
            if (fa != null && fb != null) return fb.compareTo(fa);
            if (fa != null) return -1;
            if (fb != null) return 1;
            return b.totalUnits().compareTo(a.totalUnits());
        });

        return new EtfFlowOverview(
                latestAny == null ? null : latestAny.toString(),
                latestSse == null ? null : latestSse.toString(),
                latestSzse == null ? null : latestSzse.toString(),
                items.size(),
                valid1DCount,
                valid1DCount > 0 ? total1D : null,
                valid5DCount > 0 ? total5D : null,
                catSummaries,
                inflows,
                outflows,
                List.copyOf(items)
        );
    }

    SectorCrowdingOverview buildSectorCrowding(
            String scope, String scopeLabel, List<SectorFlowRecord> records) {
        if (records == null || records.isEmpty()) {
            return new SectorCrowdingOverview(scope, scopeLabel, null, 0, List.of(), List.of(), List.of());
        }

        Set<LocalDate> dates = new TreeSet<>();
        Map<String, List<SectorFlowRecord>> bySector = new LinkedHashMap<>();
        for (SectorFlowRecord r : records) {
            dates.add(r.tradeDate());
            bySector.computeIfAbsent(r.sectorName(), k -> new ArrayList<>()).add(r);
        }
        LocalDate latestDate = dates.stream().max(LocalDate::compareTo).orElse(null);

        List<SectorCrowdingItem> items = new ArrayList<>();
        for (Map.Entry<String, List<SectorFlowRecord>> entry : bySector.entrySet()) {
            List<SectorFlowRecord> list = entry.getValue();
            list.sort(Comparator.comparing(SectorFlowRecord::tradeDate));
            SectorFlowRecord last = list.get(list.size() - 1);
            if (latestDate != null && !latestDate.equals(last.tradeDate())) {
                continue;
            }
            List<BigDecimal> shares = list.stream().map(SectorFlowRecord::amountSharePct).toList();
            BigDecimal ma20 = MarketFlowRules.averageLast(shares, 20, 2);
            BigDecimal deltaVsMa20 = (last.amountSharePct() != null && ma20 != null)
                    ? last.amountSharePct().subtract(ma20).setScale(2, RoundingMode.HALF_UP)
                    : null;
            BigDecimal pct = MarketFlowRules.percentileRank(shares, last.amountSharePct(), 20);
            MarketFlowRules.Crowding crowding = MarketFlowRules.evaluateSectorCrowding(
                    pct, last.amountSharePct(), ma20, list.size());

            items.add(new SectorCrowdingItem(
                    scope,
                    entry.getKey(),
                    last.tradeDate().toString(),
                    last.constituentCount(),
                    last.totalAmount(),
                    last.amountSharePct(),
                    ma20,
                    deltaVsMa20,
                    pct,
                    list.size(),
                    crowding.code(),
                    crowding.label(),
                    last.avgTurnoverRate(),
                    last.avgPctChange(),
                    last.upCount(),
                    last.downCount()
            ));
        }

        items.sort(Comparator.comparing(SectorCrowdingItem::amountSharePct,
                Comparator.nullsLast(Comparator.reverseOrder())));

        List<SectorCrowdingItem> topCrowded = items.stream()
                .sorted(Comparator.comparing(SectorCrowdingItem::sharePercentile,
                                Comparator.nullsLast(Comparator.reverseOrder()))
                        .thenComparing(SectorCrowdingItem::amountSharePct,
                                Comparator.nullsLast(Comparator.reverseOrder())))
                .limit(6)
                .toList();

        List<SectorCrowdingItem> topCold = items.stream()
                .filter(i -> i.sharePercentile() != null || i.shareDeltaVsMa20() != null)
                .sorted(Comparator.comparing(SectorCrowdingItem::sharePercentile,
                                Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(SectorCrowdingItem::shareDeltaVsMa20,
                                Comparator.nullsLast(Comparator.naturalOrder())))
                .limit(6)
                .toList();

        return new SectorCrowdingOverview(
                scope,
                scopeLabel,
                latestDate == null ? null : latestDate.toString(),
                dates.size(),
                topCrowded,
                topCold,
                items
        );
    }

    // =========================================================================
    // 辅助工具
    // =========================================================================

    private Map<String, IndexFundPool.Fund> poolMetaByEtf() {
        Map<String, IndexFundPool.Fund> map = new LinkedHashMap<>();
        if (indexFundPool == null) return map;
        for (IndexFundPool.Fund f : indexFundPool.withEtf()) {
            if (f.etfCode() != null && !f.etfCode().isBlank()) {
                map.putIfAbsent(f.etfCode(), f);
            }
        }
        return map;
    }

    private Set<String> broadEtfCodes() {
        Set<String> codes = new LinkedHashSet<>(FALLBACK_BROAD_ETF_CODES);
        if (indexFundPool != null) {
            for (IndexFundPool.Fund f : indexFundPool.withEtf()) {
                if ("broad".equalsIgnoreCase(f.category())
                        && f.etfCode() != null && f.etfCode().matches("[0-9]{6}")) {
                    codes.add(f.etfCode());
                }
            }
        }
        return codes;
    }

    private void loadIndexCloses(
            LocalDate fromDate,
            Map<LocalDate, BigDecimal> hs300ByDate,
            Map<LocalDate, BigDecimal> csi1000ByDate) {
        if (klineRepository == null) return;
        try {
            Map<String, List<DailyBarRow>> batch = klineRepository.findFromBatchAsc(
                    List.of("sh000300", "sh000852"), fromDate);
            for (DailyBarRow bar : batch.getOrDefault("sh000300", List.of())) {
                if (bar.tradeDate() != null && bar.closePrice() != null && bar.closePrice().signum() > 0) {
                    hs300ByDate.put(bar.tradeDate(), bar.closePrice());
                }
            }
            for (DailyBarRow bar : batch.getOrDefault("sh000852", List.of())) {
                if (bar.tradeDate() != null && bar.closePrice() != null && bar.closePrice().signum() > 0) {
                    csi1000ByDate.put(bar.tradeDate(), bar.closePrice());
                }
            }
        } catch (Exception e) {
            log.debug("读取沪深300/中证1000历史日线跳过：{}", e.getMessage());
        }
    }

    static Map<LocalDate, BigDecimal> computeTopNIndustryShareByDate(List<SectorFlowRecord> rows, int topN) {
        Map<LocalDate, BigDecimal> out = new HashMap<>();
        if (rows == null || rows.isEmpty() || topN <= 0) return out;
        Map<LocalDate, List<BigDecimal>> byDate = new HashMap<>();
        for (SectorFlowRecord r : rows) {
            if (r.tradeDate() == null || r.amountSharePct() == null || r.amountSharePct().signum() <= 0) continue;
            byDate.computeIfAbsent(r.tradeDate(), k -> new ArrayList<>()).add(r.amountSharePct());
        }
        for (Map.Entry<LocalDate, List<BigDecimal>> e : byDate.entrySet()) {
            List<BigDecimal> shares = e.getValue();
            if (shares.size() < topN) continue;
            shares.sort(Comparator.reverseOrder());
            BigDecimal sum = BigDecimal.ZERO;
            for (int i = 0; i < topN; i++) {
                sum = sum.add(shares.get(i));
            }
            out.put(e.getKey(), sum.setScale(2, RoundingMode.HALF_UP));
        }
        return out;
    }

    private static <T> T firstMatching(List<T> list, java.util.function.Predicate<T> pred) {
        for (T item : list) {
            if (pred.test(item)) return item;
        }
        return null;
    }

    private static <T> T lastMatching(List<T> list, java.util.function.Predicate<T> pred) {
        for (int i = list.size() - 1; i >= 0; i--) {
            if (pred.test(list.get(i))) return list.get(i);
        }
        return null;
    }

    private static <T> T prevMatching(List<T> list, java.util.function.Predicate<T> pred) {
        int found = 0;
        for (int i = list.size() - 1; i >= 0; i--) {
            if (pred.test(list.get(i))) {
                found++;
                if (found == 2) return list.get(i);
            }
        }
        return null;
    }

    private static BigDecimal sumNonNull(List<BigDecimal> values) {
        BigDecimal sum = BigDecimal.ZERO;
        int count = 0;
        for (BigDecimal v : values) {
            if (v != null) {
                sum = sum.add(v);
                count++;
            }
        }
        return count == 0 ? null : sum;
    }
}

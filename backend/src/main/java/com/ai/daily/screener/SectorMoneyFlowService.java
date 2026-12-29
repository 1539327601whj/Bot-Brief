package com.ai.daily.screener;

import com.ai.daily.marketflow.MarketFlowDTO.EtfShareFlowRow;
import com.ai.daily.marketflow.MarketFlowRepository;
import com.ai.daily.screener.SectorMoneyFlowClient.RawSectorFlow;
import com.ai.daily.screener.SectorMoneyFlowDTO.ArchiveResult;
import com.ai.daily.screener.SectorMoneyFlowDTO.SectorFlowItem;
import com.ai.daily.screener.SectorMoneyFlowDTO.SectorFlowSnapshot;
import com.ai.daily.screener.SectorMoneyFlowDTO.SectorHistoryView;
import com.ai.daily.screener.SectorMoneyFlowRules.DailySectorRow;
import com.ai.daily.screener.SectorMoneyFlowRules.EtfFlowSummary;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 「市场观察 · 实时板块资金流向与收盘历史账本」核心业务服务。
 *
 * <ul>
 *   <li>实时视图：60 秒单飞内存缓存，保护新浪接口不被多用户并发刷爆；遇限流/异常自动回退缓存或最近收盘归档。</li>
 *   <li>历史视图：按交易日查询 {@code market_sector_moneyflow_daily} 归档账本，并附带当期多日持续性与拐点指标。</li>
 *   <li>自动归档：交易日 15:05 自动收盘入库 + 15:30 漏归档兜底补录，受 {@link ChinaTradingCalendar} 节假日门禁保护。</li>
 * </ul>
 */
@Slf4j
@Service
public class SectorMoneyFlowService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final LocalTime MARKET_OPEN_PREP = LocalTime.of(9, 25);
    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final Pattern SECTOR_CODE_PATTERN = Pattern.compile("^[a-zA-Z0-9_]{2,32}$");
    private static final int HISTORY_DATES_LIMIT = 730;
    private static final int ROLLING_WINDOW_DAYS = 15;
    private static final int MAX_POD_PROBE_ATTEMPTS = 4;
    private static final long DEFAULT_POD_RETRY_SLEEP_MS = 280L;
    private static final long STALE_CACHE_MAX_SECONDS = 10L;

    private final SectorMoneyFlowClient client;
    private final SectorMoneyFlowRepository repository;
    private final MarketFlowRepository marketFlowRepository;
    private final long liveCacheSeconds;
    private final boolean schedulerEnabled;
    private final Clock clock;
    private final long podRetrySleepMs;

    private final Object liveLock = new Object();
    private volatile CachedLive liveCache;

    private record CachedLive(
            LocalDate tradeDate,
            LocalDateTime capturedAt,
            LocalDateTime fetchedAt,
            List<DailySectorRow> rows,
            boolean staleFallback,
            String degradationNote
    ) {
    }

    private record FetchOutcome(
            List<RawSectorFlow> rows,
            boolean allZero,
            boolean stalePrev,
            LocalDate prevArchiveDate,
            List<DailySectorRow> prevArchiveRows
    ) {
        boolean isValid() {
            return !allZero && !stalePrev;
        }
    }

    @Autowired
    public SectorMoneyFlowService(
            SectorMoneyFlowClient client,
            SectorMoneyFlowRepository repository,
            ObjectProvider<MarketFlowRepository> marketFlowRepositoryProvider,
            @Value("${sector-flow.live-cache-seconds:60}") long liveCacheSeconds,
            @Value("${sector-flow.scheduler.enabled:true}") boolean schedulerEnabled) {
        this(client, repository,
                marketFlowRepositoryProvider == null ? null : marketFlowRepositoryProvider.getIfAvailable(),
                liveCacheSeconds, schedulerEnabled, Clock.system(SHANGHAI), DEFAULT_POD_RETRY_SLEEP_MS);
    }

    SectorMoneyFlowService(
            SectorMoneyFlowClient client,
            SectorMoneyFlowRepository repository,
            long liveCacheSeconds,
            boolean schedulerEnabled,
            Clock clock) {
        this(client, repository, null, liveCacheSeconds, schedulerEnabled, clock, 0L);
    }

    SectorMoneyFlowService(
            SectorMoneyFlowClient client,
            SectorMoneyFlowRepository repository,
            long liveCacheSeconds,
            boolean schedulerEnabled,
            Clock clock,
            long podRetrySleepMs) {
        this(client, repository, null, liveCacheSeconds, schedulerEnabled, clock, podRetrySleepMs);
    }

    SectorMoneyFlowService(
            SectorMoneyFlowClient client,
            SectorMoneyFlowRepository repository,
            MarketFlowRepository marketFlowRepository,
            long liveCacheSeconds,
            boolean schedulerEnabled,
            Clock clock,
            long podRetrySleepMs) {
        this.client = client;
        this.repository = repository;
        this.marketFlowRepository = marketFlowRepository;
        this.liveCacheSeconds = Math.max(5, liveCacheSeconds);
        this.schedulerEnabled = schedulerEnabled;
        this.clock = clock;
        this.podRetrySleepMs = Math.max(0L, podRetrySleepMs);
    }

    public static final String LIVE_NET_STATUS_LIVE = "LIVE";
    public static final String LIVE_NET_STATUS_FALLBACK_HISTORY = "FALLBACK_HISTORY";
    public static final String LIVE_NET_STATUS_ALL_ZERO_INIT = "ALL_ZERO_INIT";
    public static final String LIVE_NET_STATUS_UNAVAILABLE = "UNAVAILABLE";

    /**
     * 全市场 48 行业资金净流入汇总（完整保留交易日、采集时间与降级状态，杜绝昨日/全零冒充今日实时）。
     */
    public record LiveTotalNetSummary(
            BigDecimal totalNetYuan,
            LocalDate tradeDate,
            LocalDateTime capturedAt,
            String status,
            boolean staleFallback,
            String note
    ) {
        public boolean isLiveValid() {
            return LIVE_NET_STATUS_LIVE.equals(status) && !staleFallback && totalNetYuan != null;
        }
    }

    /**
     * 复用内存短时缓存的新浪 48 行业资金流（零东财依赖），返回带日期、采集时间与降级状态的汇总。
     */
    public LiveTotalNetSummary getLiveTotalNetSummarySafe() {
        try {
            CachedLive live = getOrFetchLive(false);
            if (live == null || live.rows() == null || live.rows().isEmpty()) {
                return new LiveTotalNetSummary(null, null, null, LIVE_NET_STATUS_UNAVAILABLE, true, "板块资金流暂不可用");
            }
            if (isAllZeroDailyRows(live.rows())) {
                String note = live.degradationNote() != null && !live.degradationNote().isBlank()
                        ? live.degradationNote()
                        : "新浪板块资金流今日盘中数据初始化中（全零）";
                return new LiveTotalNetSummary(null, live.tradeDate(), live.capturedAt(),
                        LIVE_NET_STATUS_ALL_ZERO_INIT, true, note);
            }
            BigDecimal sum = BigDecimal.ZERO;
            boolean hasAny = false;
            for (DailySectorRow r : live.rows()) {
                if (r != null && r.netAmount() != null) {
                    sum = sum.add(r.netAmount());
                    hasAny = true;
                }
            }
            if (!hasAny) {
                return new LiveTotalNetSummary(null, live.tradeDate(), live.capturedAt(),
                        LIVE_NET_STATUS_UNAVAILABLE, true, "板块资金流净流入字段缺失");
            }
            LocalDate effectiveToday = resolveEffectiveTradeDate(LocalDateTime.now(clock));
            boolean isStaleDate = live.tradeDate() == null || !live.tradeDate().equals(effectiveToday);
            if (live.staleFallback() || isStaleDate) {
                String note = live.degradationNote() != null && !live.degradationNote().isBlank()
                        ? live.degradationNote()
                        : ("当前展示 " + live.tradeDate() + " 历史收盘参考资金流，非今日实时");
                return new LiveTotalNetSummary(sum, live.tradeDate(), live.capturedAt(),
                        LIVE_NET_STATUS_FALLBACK_HISTORY, true, note);
            }
            return new LiveTotalNetSummary(sum, live.tradeDate(), live.capturedAt(),
                    LIVE_NET_STATUS_LIVE, false, live.degradationNote());
        } catch (RuntimeException e) {
            log.debug("读取新浪 48 行业净流入汇总跳过：{}", e.getMessage());
            return new LiveTotalNetSummary(null, null, null, LIVE_NET_STATUS_UNAVAILABLE, true,
                    "读取板块资金流暂不可用：" + e.getMessage());
        }
    }

    /**
     * 向后兼容方法：仅在当日实时资金流有效（非昨日回退、非全零初始化）时返回净流入合计（元），否则返回 {@code null}。
     */
    public BigDecimal getLiveTotalNetYuanSafe() {
        LiveTotalNetSummary summary = getLiveTotalNetSummarySafe();
        return summary != null && summary.isLiveValid() ? summary.totalNetYuan() : null;
    }

    private static boolean isAllZeroDailyRows(List<DailySectorRow> rows) {
        if (rows == null || rows.isEmpty()) return true;
        for (DailySectorRow r : rows) {
            if (r == null) continue;
            if (r.netAmount() != null && r.netAmount().signum() != 0) return false;
            if (r.inflowAmount() != null && r.inflowAmount().signum() != 0) return false;
            if (r.outflowAmount() != null && r.outflowAmount().signum() != 0) return false;
        }
        return true;
    }

    /**
     * 读取实时或指定历史交易日的 48 行业板块资金流向快照。
     *
     * @param requestedDate 指定历史交易日；{@code null} 表示读取实时视图
     * @param forceRefresh  是否穿透 60s 内存缓存（仅管理员允许传 true）
     */
    public SectorFlowSnapshot getSnapshot(LocalDate requestedDate, boolean forceRefresh) {
        List<LocalDate> historyDates = repository.findRecentArchivedDates(HISTORY_DATES_LIMIT);

        if (requestedDate != null) {
            List<DailySectorRow> rows = repository.findByTradeDate(requestedDate);
            if (rows.isEmpty()) {
                throw new IllegalArgumentException("暂无 " + requestedDate + " 的板块资金流向收盘归档记录");
            }
            List<DailySectorRow> hist = repository.findRowsUpToDate(requestedDate, ROLLING_WINDOW_DAYS);
            LocalDateTime captured = rows.stream()
                    .map(DailySectorRow::capturedAt)
                    .filter(t -> t != null)
                    .max(Comparator.naturalOrder())
                    .orElse(requestedDate.atTime(15, 5));
            Map<String, EtfFlowSummary> etfFlows = loadRelatedEtfFlowSummaries(requestedDate);
            return SectorMoneyFlowRules.buildSnapshot(
                    SectorMoneyFlowDTO.MODE_HISTORY,
                    requestedDate,
                    captured,
                    rows,
                    hist,
                    historyDates,
                    true,
                    null,
                    etfFlows
            );
        }

        try {
            CachedLive live = getOrFetchLive(forceRefresh);
            List<DailySectorRow> hist = repository.findRowsUpToDate(live.tradeDate(), ROLLING_WINDOW_DAYS);
            LocalDate effectiveToday = resolveEffectiveTradeDate(LocalDateTime.now(clock));
            boolean archivedToday = historyDates.contains(effectiveToday);
            String mode = live.staleFallback()
                    ? SectorMoneyFlowDTO.MODE_FALLBACK_HISTORY
                    : SectorMoneyFlowDTO.MODE_LIVE;
            Map<String, EtfFlowSummary> etfFlows = loadRelatedEtfFlowSummaries(live.tradeDate());
            return SectorMoneyFlowRules.buildSnapshot(
                    mode,
                    live.tradeDate(),
                    live.capturedAt(),
                    live.rows(),
                    hist,
                    historyDates,
                    archivedToday,
                    live.degradationNote(),
                    etfFlows
            );
        } catch (RuntimeException e) {
            CachedLive stale = liveCache;
            if (stale != null && !stale.rows().isEmpty()) {
                List<DailySectorRow> hist = repository.findRowsUpToDate(stale.tradeDate(), ROLLING_WINDOW_DAYS);
                LocalDate effectiveToday = resolveEffectiveTradeDate(LocalDateTime.now(clock));
                boolean isStaleFallback = stale.staleFallback()
                        || stale.tradeDate() == null
                        || !stale.tradeDate().equals(effectiveToday);
                boolean archivedToday = historyDates.contains(effectiveToday);
                String note = "实时拉取受限，当前展示 " + stale.capturedAt().format(DT_FMT)
                        + (isStaleFallback ? (" 历史缓存快照（" + stale.tradeDate() + "）") : " 缓存快照")
                        + "（" + e.getMessage() + "）";
                Map<String, EtfFlowSummary> etfFlows = loadRelatedEtfFlowSummaries(stale.tradeDate());
                return SectorMoneyFlowRules.buildSnapshot(
                        isStaleFallback ? SectorMoneyFlowDTO.MODE_FALLBACK_HISTORY : SectorMoneyFlowDTO.MODE_LIVE,
                        stale.tradeDate(),
                        stale.capturedAt(),
                        stale.rows(),
                        hist,
                        historyDates,
                        archivedToday,
                        note,
                        etfFlows
                );
            }
            if (!historyDates.isEmpty()) {
                LocalDate latestDate = historyDates.get(0);
                List<DailySectorRow> fallbackRows = repository.findByTradeDate(latestDate);
                if (!fallbackRows.isEmpty()) {
                    List<DailySectorRow> hist = repository.findRowsUpToDate(latestDate, ROLLING_WINDOW_DAYS);
                    LocalDateTime captured = fallbackRows.stream()
                            .map(DailySectorRow::capturedAt)
                            .filter(t -> t != null)
                            .max(Comparator.naturalOrder())
                            .orElse(latestDate.atTime(15, 5));
                    String note = "新浪实时资金流暂不可用，已自动展示最近收盘归档 " + latestDate
                            + "（" + e.getMessage() + "）";
                    Map<String, EtfFlowSummary> etfFlows = loadRelatedEtfFlowSummaries(latestDate);
                    return SectorMoneyFlowRules.buildSnapshot(
                            SectorMoneyFlowDTO.MODE_FALLBACK_HISTORY,
                            latestDate,
                            captured,
                            fallbackRows,
                            hist,
                            historyDates,
                            true,
                            note,
                            etfFlows
                    );
                }
            }
            throw e;
        }
    }

    /**
     * 零外呼读取最新行业板块多日资金流与代表股（优先复用内存缓存，无缓存时读取数据库最近归档，绝不触发新浪 HTTP 请求）。
     */
    public Map<String, SectorFlowItem> peekLatestSectorItemsByCodeSafe() {
        try {
            CachedLive cached = liveCache;
            LocalDate tradeDate = null;
            List<DailySectorRow> currentRows = null;
            LocalDateTime capturedAt = null;
            if (cached != null && cached.rows() != null && !cached.rows().isEmpty()
                    && !isAllZeroDailyRows(cached.rows())) {
                tradeDate = cached.tradeDate();
                currentRows = cached.rows();
                capturedAt = cached.capturedAt();
            } else if (repository != null) {
                List<LocalDate> dates = repository.findRecentArchivedDates(1);
                if (dates != null && !dates.isEmpty()) {
                    tradeDate = dates.get(0);
                    currentRows = repository.findByTradeDate(tradeDate);
                    capturedAt = tradeDate.atTime(15, 5);
                }
            }
            if (tradeDate == null || currentRows == null || currentRows.isEmpty()) {
                return Map.of();
            }
            List<DailySectorRow> hist = repository == null
                    ? List.of()
                    : repository.findRowsUpToDate(tradeDate, ROLLING_WINDOW_DAYS);
            SectorFlowSnapshot snap = SectorMoneyFlowRules.buildSnapshot(
                    SectorMoneyFlowDTO.MODE_LIVE, tradeDate, capturedAt, currentRows, hist, List.of(), false, null);
            Map<String, SectorFlowItem> out = new LinkedHashMap<>(snap.allSectors().size() * 2);
            for (SectorFlowItem item : snap.allSectors()) {
                out.put(item.sectorCode(), item);
            }
            return out;
        } catch (Exception e) {
            log.debug("零外呼读取行业资金流快照跳过：{}", e.getMessage());
            return Map.of();
        }
    }

    private Map<String, EtfFlowSummary> loadRelatedEtfFlowSummaries(LocalDate asOfDate) {
        if (marketFlowRepository == null) return Map.of();
        try {
            LocalDate safeAsOf = asOfDate == null ? LocalDate.now(clock) : asOfDate;
            LocalDate from = safeAsOf.minusDays(28);
            Map<String, List<EtfShareFlowRow>> raw = marketFlowRepository.findRecentEtfShareFlowsBatch(
                    SectorMoneyFlowRules.allMappedEtfCodes(), from);
            if (raw == null || raw.isEmpty()) return Map.of();
            Map<String, EtfFlowSummary> out = new LinkedHashMap<>(raw.size() * 2);
            for (Map.Entry<String, List<EtfShareFlowRow>> e : raw.entrySet()) {
                List<EtfShareFlowRow> filtered = e.getValue().stream()
                        .filter(r -> r != null && r.tradeDate() != null && !r.tradeDate().isAfter(safeAsOf))
                        .toList();
                if (!filtered.isEmpty()) {
                    out.put(e.getKey(), SectorMoneyFlowRules.summarizeEtfFlows(e.getKey(), filtered));
                }
            }
            return out;
        } catch (Exception e) {
            log.debug("批量读取行业关联 ETF 官方净申赎跳过：{}", e.getMessage());
            return Map.of();
        }
    }

    /** 读取指定行业板块近 N 个交易日的资金流向历史趋势（含当日未归档的实时点位）。 */
    public SectorHistoryView getSectorHistory(String sectorCode, int days) {
        if (sectorCode == null || !SECTOR_CODE_PATTERN.matcher(sectorCode.trim()).matches()) {
            throw new IllegalArgumentException("无效的行业板块代码：" + sectorCode);
        }
        String code = sectorCode.trim();
        int safeDays = Math.max(5, Math.min(days, 60));

        List<DailySectorRow> dbRows = repository.findSectorHistory(code, safeDays);
        Map<LocalDate, DailySectorRow> merged = new LinkedHashMap<>();
        for (DailySectorRow row : dbRows) {
            if (row != null && row.tradeDate() != null) {
                merged.put(row.tradeDate(), row);
            }
        }

        // 若内存已有当日实时快照（或静默尝试刷新一次），将其叠加到最新交易日，让盘中与首日也能立即看到柱状图
        CachedLive live = liveCache;
        if (live == null) {
            try {
                live = getOrFetchLive(false);
            } catch (RuntimeException ex) {
                log.debug("单板块历史叠加实时快照跳过：{}", ex.getMessage());
            }
        }
        String fallbackName = code;
        if (live != null && !live.staleFallback()) {
            for (DailySectorRow r : live.rows()) {
                if (code.equals(r.sectorCode())) {
                    fallbackName = r.sectorName();
                    merged.put(r.tradeDate(), r);
                    break;
                }
            }
        }

        List<DailySectorRow> ordered = new ArrayList<>(merged.values());
        ordered.sort(Comparator.comparing(DailySectorRow::tradeDate));
        if (ordered.size() > safeDays) {
            ordered = ordered.subList(ordered.size() - safeDays, ordered.size());
        }
        return SectorMoneyFlowRules.buildHistoryView(code, fallbackName, ordered);
    }

    /** 抓取最新 48 行业板块资金流向并幂等归档入库（自动校验换节点，严禁将昨日僵尸或全零快照污染当日账本）。 */
    public ArchiveResult archiveCurrentSnapshot(String trigger) {
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDate tradeDate = resolveEffectiveTradeDate(now);
        FetchOutcome outcome = fetchValidatedLiveSectors(tradeDate);
        if (!outcome.isValid()) {
            String reason = outcome.allZero() ? "全零重置节点" : "昨日收盘陈旧节点";
            throw new IllegalStateException(
                    "新浪板块资金流连续 " + MAX_POD_PROBE_ATTEMPTS + " 次命中" + reason
                            + "，已拦截写入以防污染 " + tradeDate + " 收盘账本，请稍后重试");
        }
        List<DailySectorRow> rows = SectorMoneyFlowRules.toDailyRows(outcome.rows(), tradeDate, now);
        int saved = repository.batchUpsert(rows);
        liveCache = new CachedLive(tradeDate, now, now, rows, false, null);
        String capturedStr = now.format(DT_FMT);
        log.info("板块资金流向收盘归档成功 trigger={} tradeDate={} saved={}", trigger, tradeDate, saved);
        return new ArchiveResult(
                tradeDate.toString(),
                saved,
                capturedStr,
                "已归档 " + tradeDate + " 共 " + saved + " 个行业板块资金流向"
        );
    }

    /** 交易日 15:05 自动收盘归档。 */
    @Scheduled(cron = "${sector-flow.archive-cron:0 12 15 * * MON-FRI}", zone = "Asia/Shanghai")
    public void scheduledCloseArchive() {
        if (!schedulerEnabled) return;
        LocalDate today = LocalDate.now(clock);
        if (!ChinaTradingCalendar.isTradingDay(today)) {
            log.debug("板块资金流收盘定时任务跳过休市日 {}", today);
            return;
        }
        try {
            archiveCurrentSnapshot("scheduled-1505");
        } catch (RuntimeException e) {
            log.warn("15:05 自动归档板块资金流向失败（将在 15:30 兜底补录）：{}", e.getMessage());
        }
    }

    /** 交易日 15:30 兜底检查：若 15:05 因网络波动未入库，自动补录一次。 */
    @Scheduled(cron = "${sector-flow.archive-backup-cron:0 55 15 * * MON-FRI}", zone = "Asia/Shanghai")
    public void scheduledCloseArchiveBackup() {
        if (!schedulerEnabled) return;
        LocalDate today = LocalDate.now(clock);
        if (!ChinaTradingCalendar.isTradingDay(today)) return;
        if (repository.hasDate(today)) return;
        try {
            archiveCurrentSnapshot("scheduled-1530-backup");
        } catch (RuntimeException e) {
            log.warn("15:30 兜底归档板块资金流向失败：{}", e.getMessage());
        }
    }

    private CachedLive getOrFetchLive(boolean forceRefresh) {
        LocalDateTime now = LocalDateTime.now(clock);
        CachedLive cached = liveCache;
        if (!forceRefresh && isFresh(cached, now)) {
            return cached;
        }
        synchronized (liveLock) {
            now = LocalDateTime.now(clock);
            cached = liveCache;
            if (!forceRefresh && isFresh(cached, now)) {
                return cached;
            }
            LocalDate effectiveDate = resolveEffectiveTradeDate(now);
            FetchOutcome outcome = fetchValidatedLiveSectors(effectiveDate);
            if (outcome.isValid()) {
                List<DailySectorRow> rows = SectorMoneyFlowRules.toDailyRows(outcome.rows(), effectiveDate, now);
                CachedLive fresh = new CachedLive(effectiveDate, now, now, rows, false, null);
                liveCache = fresh;
                return fresh;
            }

            // 防倒退守门：若内存已持有今日真实实时数据，绝不用新浪旧节点/全零节点倒退覆盖
            if (cached != null && !cached.staleFallback()
                    && effectiveDate.equals(cached.tradeDate())
                    && !cached.rows().isEmpty()) {
                String reason = outcome.allZero() ? "全零重置节点" : "昨日收盘旧节点";
                String note = "新浪集群部分节点暂返回" + reason + "，已自动保留 "
                        + cached.capturedAt().format(DT_FMT) + " 今日有效实时数据";
                CachedLive preserved = new CachedLive(
                        cached.tradeDate(), cached.capturedAt(), now, cached.rows(), false, note);
                liveCache = preserved;
                return preserved;
            }

            // 今日尚未拉到有效节点：诚实回退到上一交易日收盘参考，杜绝把昨日数据冒充今日实时造成假连入
            LocalDate fallbackDate = outcome.prevArchiveDate() != null
                    ? outcome.prevArchiveDate()
                    : ChinaTradingCalendar.previousTradingDay(effectiveDate);
            if (outcome.prevArchiveRows() != null && !outcome.prevArchiveRows().isEmpty()) {
                LocalDateTime captured = outcome.prevArchiveRows().stream()
                        .map(DailySectorRow::capturedAt)
                        .filter(t -> t != null)
                        .max(Comparator.naturalOrder())
                        .orElse(fallbackDate.atTime(15, 5));
                String reason = outcome.allZero()
                        ? "新浪板块资金流节点正在清零重置今日盘中数据"
                        : "新浪板块资金流部分集群节点尚未切换至今日盘中数据";
                String note = reason + "，已自动识别并按上一交易日（" + fallbackDate + "）收盘参考展示，请稍后刷新";
                CachedLive fallback = new CachedLive(fallbackDate, captured, now, outcome.prevArchiveRows(), true, note);
                liveCache = fallback;
                return fallback;
            }

            // 无历史归档可回退（冷启动全零）时返回原始行并显式提示
            List<DailySectorRow> rows = SectorMoneyFlowRules.toDailyRows(outcome.rows(), effectiveDate, now);
            String note = "新浪板块资金流今日盘中数据初始化中（当前全零），请稍后刷新";
            CachedLive init = new CachedLive(effectiveDate, now, now, rows, true, note);
            liveCache = init;
            return init;
        }
    }

    /**
     * 受控换节点探测：新浪负载均衡后端不同 Pod 在早盘可能出现个别节点停留在昨日收盘或全零清零，
     * 命中异常指纹时短暂间隔重探（最多共 4 次，遇限流异常立即透传不盲目重试）。
     */
    private FetchOutcome fetchValidatedLiveSectors(LocalDate effectiveDate) {
        LocalDate prevDate = null;
        List<DailySectorRow> prevRows = List.of();
        List<LocalDate> archivedDates = repository.findRecentArchivedDates(5);
        for (LocalDate d : archivedDates) {
            if (d != null && d.isBefore(effectiveDate)) {
                prevDate = d;
                break;
            }
        }
        if (prevDate != null) {
            prevRows = repository.findByTradeDate(prevDate);
        }

        List<RawSectorFlow> lastRaw = List.of();
        boolean lastAllZero = false;
        boolean lastStalePrev = false;
        for (int attempt = 1; attempt <= MAX_POD_PROBE_ATTEMPTS; attempt++) {
            List<RawSectorFlow> raw = client.fetchLiveSectors();
            lastRaw = raw;
            lastAllZero = SectorMoneyFlowRules.isAllZeroSnapshot(raw);
            lastStalePrev = !lastAllZero
                    && !prevRows.isEmpty()
                    && SectorMoneyFlowRules.matchesPreviousArchiveFingerprint(raw, prevRows);
            if (!lastAllZero && !lastStalePrev) {
                if (attempt > 1) {
                    log.info("新浪板块资金流第 {} 次换节点探测命中今日有效实时数据 tradeDate={}", attempt, effectiveDate);
                }
                return new FetchOutcome(raw, false, false, prevDate, prevRows);
            }
            log.info("新浪板块资金流第 {}/{} 次命中{}，准备换节点重探 tradeDate={}",
                    attempt, MAX_POD_PROBE_ATTEMPTS,
                    lastAllZero ? "全零重置节点" : "昨日收盘僵尸节点(" + prevDate + ")",
                    effectiveDate);
            if (attempt < MAX_POD_PROBE_ATTEMPTS && podRetrySleepMs > 0) {
                try {
                    Thread.sleep(podRetrySleepMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        return new FetchOutcome(lastRaw, lastAllZero, lastStalePrev, prevDate, prevRows);
    }

    private boolean isFresh(CachedLive cached, LocalDateTime now) {
        if (cached == null || cached.fetchedAt() == null || cached.rows().isEmpty()) {
            return false;
        }
        LocalDate effectiveToday = resolveEffectiveTradeDate(now);
        // 若缓存已跨交易日且非兜底态，立即失效以拉取新交易日数据
        if (!cached.staleFallback() && !effectiveToday.equals(cached.tradeDate())) {
            return false;
        }
        long ttl = cached.staleFallback() ? Math.min(liveCacheSeconds, STALE_CACHE_MAX_SECONDS) : liveCacheSeconds;
        long ageSeconds = Duration.between(cached.fetchedAt(), now).getSeconds();
        return ageSeconds >= 0 && ageSeconds < ttl;
    }

    /**
     * 推断当前新浪接口数据归属的 A 股交易日：
     * 交易日 09:25 起归属当日；集合竞价前、周末或法定节假日归属最近一个已收盘交易日。
     */
    static LocalDate resolveEffectiveTradeDate(LocalDateTime now) {
        LocalDate d = now.toLocalDate();
        if (ChinaTradingCalendar.isTradingDay(d) && !now.toLocalTime().isBefore(MARKET_OPEN_PREP)) {
            return d;
        }
        return ChinaTradingCalendar.previousTradingDay(d);
    }
}

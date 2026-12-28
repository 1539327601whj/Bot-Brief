package com.ai.daily.screener;

import com.ai.daily.screener.GlobalBenchmarkKlineDTO.GlobalBenchmarkKlineView;
import com.ai.daily.screener.GlobalBenchmarkKlineDTO.PeValuationSummary;
import com.ai.daily.screener.GlobalBenchmarkKlineDTO.SyncSummaryResponse;
import com.ai.daily.screener.GlobalBenchmarkKlineRepository.DailyBarRow;
import com.ai.daily.screener.MarketPulseDTO.GlobalBenchmarkCard;
import com.ai.daily.screener.MarketPulseRuleEngine.GlobalSpec;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.lang.Nullable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 全球与跨市场 12 项风向指标全历史日 K 编排服务（ADR-039）：
 * <ul>
 *   <li>读路径：100% 优先读本地 {@code global_benchmark_daily}，叠加当前实时报价快照作为当日动态预览柱；</li>
 *   <li>首次启动自动异步回补全量历史（零阻塞应用启动），交易日 08:30 与 15:40 自动增量同步；</li>
 *   <li>管理员按需点击查看缺数据/滞后指标时，自动温和补拉该单一指标并落库（带 15 分钟防重冷却）。</li>
 * </ul>
 */
@Slf4j
@Service
public class GlobalBenchmarkKlineService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final long ON_DEMAND_COOLDOWN_MINUTES = 15;

    private final GlobalBenchmarkKlineRepository repository;
    private final GlobalBenchmarkKlineClient klineClient;
    @Nullable
    private final MarketPulseService marketPulseService;
    @Nullable
    private final KlinePeValuationResolver peValuationResolver;

    @Autowired
    public GlobalBenchmarkKlineService(
            GlobalBenchmarkKlineRepository repository,
            GlobalBenchmarkKlineClient klineClient,
            @Nullable MarketPulseService marketPulseService,
            @Nullable KlinePeValuationResolver peValuationResolver) {
        this.repository = repository;
        this.klineClient = klineClient;
        this.marketPulseService = marketPulseService;
        this.peValuationResolver = peValuationResolver;
    }

    public GlobalBenchmarkKlineService(
            GlobalBenchmarkKlineRepository repository,
            GlobalBenchmarkKlineClient klineClient,
            @Nullable MarketPulseService marketPulseService) {
        this(repository, klineClient, marketPulseService, null);
    }

    private final Map<String, LocalDateTime> lastAttemptBySymbol = new ConcurrentHashMap<>();
    private final AtomicBoolean batchSyncRunning = new AtomicBoolean(false);

    public GlobalBenchmarkKlineView getKline(String symbol, String range, boolean allowOnDemandSync) {
        GlobalSpec spec = requireSpec(symbol);
        List<DailyBarRow> stored = safeLoadAll(spec.symbol());
        boolean syncedOnDemand = false;

        if (allowOnDemandSync && needsSync(spec.symbol(), stored)) {
            LocalDateTime now = LocalDateTime.now(SHANGHAI);
            LocalDateTime lastAttempt = lastAttemptBySymbol.get(spec.symbol());
            if (lastAttempt == null || Duration.between(lastAttempt, now).toMinutes() >= ON_DEMAND_COOLDOWN_MINUTES) {
                lastAttemptBySymbol.put(spec.symbol(), now);
                try {
                    boolean fullHistory = stored.size() < 400;
                    GlobalBenchmarkKlineClient.FetchResult fetched = klineClient.fetchDailyBars(spec.symbol(), fullHistory);
                    if (!fetched.bars().isEmpty()) {
                        repository.batchUpsert(fetched.bars());
                        stored = safeLoadAll(spec.symbol());
                        syncedOnDemand = true;
                    }
                } catch (Exception e) {
                    log.warn("按需同步跨市场日 K 失败 symbol={}: {}", spec.symbol(), e.getMessage());
                }
            }
        }

        GlobalBenchmarkCard liveCard = peekLiveCard(spec.symbol());
        GlobalBenchmarkKlineView view = GlobalBenchmarkKlineRules.buildView(spec, range, stored, liveCard, syncedOnDemand);
        if (peValuationResolver != null) {
            PeValuationSummary pe = peValuationResolver.resolveForGlobalSymbol(spec.symbol());
            return view.withPeValuation(pe);
        }
        return view;
    }

    /** 手工或定时同步全部 12 项跨市场指标日 K（首次自动全量回补，已有长历史时增量刷新）。 */
    public SyncSummaryResponse syncAll(boolean forceFullHistory) {
        if (!batchSyncRunning.compareAndSet(false, true)) {
            return new SyncSummaryResponse(
                    MarketPulseRuleEngine.GLOBAL_BENCHMARKS.size(), 0, 0, 0,
                    List.of("已有跨市场日 K 同步任务正在后台运行中，请稍候刷新查看。"));
        }
        try {
            List<GlobalSpec> specs = MarketPulseRuleEngine.GLOBAL_BENCHMARKS;
            int synced = 0;
            int failed = 0;
            int totalBars = 0;
            List<String> details = new ArrayList<>();

            for (int i = 0; i < specs.size(); i++) {
                GlobalSpec spec = specs.get(i);
                if (i > 0) {
                    try {
                        Thread.sleep(250L);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
                try {
                    int existingCount = repository.countBySymbol(spec.symbol());
                    boolean full = forceFullHistory || existingCount < 400;
                    GlobalBenchmarkKlineClient.FetchResult fetched = klineClient.fetchDailyBars(spec.symbol(), full);
                    int upserted = repository.batchUpsert(fetched.bars());
                    lastAttemptBySymbol.put(spec.symbol(), LocalDateTime.now(SHANGHAI));
                    if (upserted > 0) {
                        synced++;
                        totalBars += upserted;
                        int afterCount = repository.countBySymbol(spec.symbol());
                        details.add(spec.name() + "（" + spec.symbol() + "）：写入 " + upserted + " 根，累计 " + afterCount + " 根（" + fetched.source() + "）");
                    } else {
                        failed++;
                        details.add(spec.name() + "（" + spec.symbol() + "）：未获取到有效日 K");
                    }
                } catch (Exception e) {
                    failed++;
                    log.warn("同步跨市场日 K 失败 symbol={}: {}", spec.symbol(), e.getMessage());
                    details.add(spec.name() + "（" + spec.symbol() + "）：同步失败（" + e.getMessage() + "）");
                }
            }
            log.info("全球跨市场日 K 同步完成：成功 {}/{}，失败 {}，写入 {} 根", synced, specs.size(), failed, totalBars);
            return new SyncSummaryResponse(specs.size(), synced, failed, totalBars, details);
        } finally {
            batchSyncRunning.set(false);
        }
    }

    /** 首次部署上线后若表为空，异步温和完成全部 12 项全历史回补（不阻塞主启动线程）。 */
    @EventListener(ApplicationReadyEvent.class)
    public void warmUpOnStartupIfEmpty() {
        CompletableFuture.runAsync(() -> {
            try {
                Thread.sleep(6_000L);
                long count = repository.countAll();
                if (count < 100L) {
                    log.info("检测到 global_benchmark_daily 为空（{} 行），自动启动首次 12 项全历史日 K 回补...", count);
                    syncAll(true);
                }
            } catch (Exception e) {
                log.debug("启动自动回补跨市场日 K 跳过: {}", e.getMessage());
            }
        });
    }

    /** 交易日 08:30（美股收盘后）自动增量更新全部 12 项跨市场日 K。 */
    @Scheduled(cron = "0 30 8 * * MON-FRI", zone = "Asia/Shanghai")
    public void scheduledMorningSync() {
        LocalDate today = LocalDate.now(SHANGHAI);
        if (!ChinaTradingCalendar.isTradingDay(today)) {
            log.debug("休市日跳过早盘前跨市场日 K 同步 date={}", today);
            return;
        }
        log.info("触发早盘前（08:30）全球跨市场日 K 自动增量同步");
        syncAll(false);
    }

    /** 交易日 15:40（A 股/港股收盘后）自动增量更新全部 12 项跨市场日 K。 */
    @Scheduled(cron = "0 33 15 * * MON-FRI", zone = "Asia/Shanghai")
    public void scheduledPostCloseSync() {
        LocalDate today = LocalDate.now(SHANGHAI);
        if (!ChinaTradingCalendar.isTradingDay(today)) {
            log.debug("休市日跳过盘后跨市场日 K 同步 date={}", today);
            return;
        }
        log.info("触发盘后（15:40）全球跨市场日 K 自动增量同步");
        syncAll(false);
    }

    private boolean needsSync(String symbol, List<DailyBarRow> stored) {
        if (stored.size() < 60) return true;
        LocalDate latest = stored.get(stored.size() - 1).tradeDate();
        LocalDate today = LocalDate.now(SHANGHAI);
        // 超过 3 个自然日未更新时按需追平（兼容周末/欧美时差）
        return latest.isBefore(today.minusDays(3));
    }

    private List<DailyBarRow> safeLoadAll(String symbol) {
        try {
            return repository.findAllAsc(symbol);
        } catch (Exception e) {
            log.warn("读取 global_benchmark_daily 失败 symbol={}: {}", symbol, e.getMessage());
            return List.of();
        }
    }

    private GlobalBenchmarkCard peekLiveCard(String symbol) {
        if (marketPulseService == null) return null;
        return marketPulseService.peekCachedSnapshot()
                .map(snap -> snap.overview() == null ? null : snap.overview().globalBenchmarks())
                .map(list -> {
                    if (list == null) return null;
                    for (GlobalBenchmarkCard c : list) {
                        if (symbol.equals(c.symbol())) return c;
                    }
                    return null;
                })
                .orElse(null);
    }

    private static GlobalSpec requireSpec(String symbol) {
        if (symbol == null || symbol.isBlank()) {
            throw new IllegalArgumentException("请指定有效的跨市场指标代码");
        }
        String trimmed = symbol.trim();
        for (GlobalSpec s : MarketPulseRuleEngine.GLOBAL_BENCHMARKS) {
            if (s.symbol().equals(trimmed)) return s;
        }
        throw new IllegalArgumentException("不支持的跨市场指标代码：" + trimmed);
    }
}

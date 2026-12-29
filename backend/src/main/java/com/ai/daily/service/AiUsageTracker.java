package com.ai.daily.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * 轻量、有界、线程安全的按模块 AI 调用用量与估算成本统计器（B5）。
 *
 * <p>保留最近 14 天按天 × 模块滚动聚合（内存占用可控且绝不记录敏感用户输入正文），
 * 用于摸清各模块真实调用频次、Token 消耗、缓存命中率、耗时、失败率与估算成本，
 * 为后续是否建设缓存与限额策略提供实证依据。
 */
@Component
public class AiUsageTracker {

    private static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");
    private static final int MAX_RETENTION_DAYS = 14;
    private static final BigDecimal MILLION = BigDecimal.valueOf(1_000_000L);

    private final Clock clock;
    private final BigDecimal cacheHitInputPricePerMillion;
    private final BigDecimal cacheMissInputPricePerMillion;
    private final BigDecimal outputPricePerMillion;

    /** key = YYYY-MM-DD -> (module -> MutableBucket) */
    private final ConcurrentHashMap<LocalDate, ConcurrentHashMap<String, MutableBucket>> dailyBuckets =
            new ConcurrentHashMap<>();

    @org.springframework.beans.factory.annotation.Autowired
    public AiUsageTracker(
            @Value("${deepseek.pricing.cache-hit-input-cny-per-m:0.20}") BigDecimal cacheHitInputPricePerMillion,
            @Value("${deepseek.pricing.cache-miss-input-cny-per-m:2.00}") BigDecimal cacheMissInputPricePerMillion,
            @Value("${deepseek.pricing.output-cny-per-m:3.00}") BigDecimal outputPricePerMillion) {
        this(Clock.system(BEIJING), cacheHitInputPricePerMillion, cacheMissInputPricePerMillion, outputPricePerMillion);
    }

    AiUsageTracker(
            Clock clock,
            BigDecimal cacheHitInputPricePerMillion,
            BigDecimal cacheMissInputPricePerMillion,
            BigDecimal outputPricePerMillion) {
        this.clock = clock != null ? clock : Clock.system(BEIJING);
        this.cacheHitInputPricePerMillion = nonNegative(cacheHitInputPricePerMillion, new BigDecimal("0.20"));
        this.cacheMissInputPricePerMillion = nonNegative(cacheMissInputPricePerMillion, new BigDecimal("2.00"));
        this.outputPricePerMillion = nonNegative(outputPricePerMillion, new BigDecimal("3.00"));
    }

    public record ModuleUsageItem(
            String module,
            long calls,
            long successCalls,
            long failedCalls,
            long timeoutCalls,
            double failureRatePct,
            double timeoutRatePct,
            long promptTokens,
            long completionTokens,
            long cacheHitTokens,
            long cacheMissTokens,
            double cacheHitRatePct,
            long avgDurationMs,
            long maxDurationMs,
            BigDecimal estimatedCostCny,
            Map<String, Long> failureReasons
    ) {}

    public record UsageReport(
            String generatedAt,
            int lookbackDays,
            String pricingBasis,
            ModuleUsageItem total,
            List<ModuleUsageItem> byModule
    ) {}

    public BigDecimal record(
            String module,
            boolean success,
            String errorReason,
            long durationMs,
            long promptTokens,
            long completionTokens,
            long cacheHitTokens,
            long cacheMissTokens) {
        LocalDate today = LocalDate.now(clock);
        String mod = normalizeModule(module);
        long safeDuration = Math.max(0L, durationMs);
        long safePrompt = Math.max(0L, promptTokens);
        long safeCompletion = Math.max(0L, completionTokens);
        long safeHit = Math.max(0L, Math.min(cacheHitTokens, safePrompt));
        long safeMiss = cacheMissTokens > 0
                ? Math.max(0L, cacheMissTokens)
                : Math.max(0L, safePrompt - safeHit);

        BigDecimal cost = estimateCostCny(safeHit, safeMiss, safeCompletion);

        ConcurrentHashMap<String, MutableBucket> dayMap = dailyBuckets.computeIfAbsent(today, k -> new ConcurrentHashMap<>());
        MutableBucket bucket = dayMap.computeIfAbsent(mod, k -> new MutableBucket());
        bucket.calls.increment();
        if (success) {
            bucket.successCalls.increment();
        } else {
            bucket.failedCalls.increment();
            String reason = (errorReason == null || errorReason.isBlank() || "none".equals(errorReason))
                    ? "call_failed"
                    : errorReason.trim();
            if ("timeout".equals(reason)) {
                bucket.timeoutCalls.increment();
            }
            bucket.failureReasons.computeIfAbsent(reason, k -> new LongAdder()).increment();
        }
        bucket.totalDurationMs.add(safeDuration);
        bucket.maxDurationMs.accumulateAndGet(safeDuration, Math::max);
        bucket.promptTokens.add(safePrompt);
        bucket.completionTokens.add(safeCompletion);
        bucket.cacheHitTokens.add(safeHit);
        bucket.cacheMissTokens.add(safeMiss);
        // 以十万分之一元为单位累加避免浮点误差
        long microCny = cost.multiply(BigDecimal.valueOf(1_000_000L)).setScale(0, RoundingMode.HALF_UP).longValue();
        bucket.costMicroCny.add(microCny);

        pruneOldDays(today);
        return cost;
    }

    public UsageReport summarize(int days) {
        int safeDays = Math.max(1, Math.min(MAX_RETENTION_DAYS, days));
        LocalDate today = LocalDate.now(clock);
        LocalDate from = today.minusDays(safeDays - 1L);

        Map<String, Aggregate> byMod = new LinkedHashMap<>();
        Aggregate grand = new Aggregate();

        for (Map.Entry<LocalDate, ConcurrentHashMap<String, MutableBucket>> dayEntry : dailyBuckets.entrySet()) {
            LocalDate d = dayEntry.getKey();
            if (d.isBefore(from) || d.isAfter(today)) continue;
            for (Map.Entry<String, MutableBucket> modEntry : dayEntry.getValue().entrySet()) {
                Aggregate agg = byMod.computeIfAbsent(modEntry.getKey(), k -> new Aggregate());
                agg.merge(modEntry.getValue());
                grand.merge(modEntry.getValue());
            }
        }

        List<ModuleUsageItem> items = new ArrayList<>();
        for (Map.Entry<String, Aggregate> e : byMod.entrySet()) {
            items.add(e.getValue().toItem(e.getKey()));
        }
        items.sort(Comparator.comparingLong(ModuleUsageItem::calls).reversed()
                .thenComparing(ModuleUsageItem::module));

        String basis = String.format(
                "估算口径（CNY/百万Token）：缓存命中输入 ¥%s · 未命中输入 ¥%s · 输出 ¥%s（仅供参考，以账单为准）",
                cacheHitInputPricePerMillion.stripTrailingZeros().toPlainString(),
                cacheMissInputPricePerMillion.stripTrailingZeros().toPlainString(),
                outputPricePerMillion.stripTrailingZeros().toPlainString());

        return new UsageReport(
                java.time.ZonedDateTime.now(clock).withZoneSameInstant(BEIJING).toLocalDateTime().withNano(0).toString(),
                safeDays,
                basis,
                grand.toItem("ALL"),
                List.copyOf(items)
        );
    }

    BigDecimal estimateCostCny(long cacheHitTokens, long cacheMissTokens, long completionTokens) {
        BigDecimal hitCost = BigDecimal.valueOf(cacheHitTokens)
                .multiply(cacheHitInputPricePerMillion)
                .divide(MILLION, 6, RoundingMode.HALF_UP);
        BigDecimal missCost = BigDecimal.valueOf(cacheMissTokens)
                .multiply(cacheMissInputPricePerMillion)
                .divide(MILLION, 6, RoundingMode.HALF_UP);
        BigDecimal outCost = BigDecimal.valueOf(completionTokens)
                .multiply(outputPricePerMillion)
                .divide(MILLION, 6, RoundingMode.HALF_UP);
        return hitCost.add(missCost).add(outCost).setScale(6, RoundingMode.HALF_UP);
    }

    private void pruneOldDays(LocalDate today) {
        LocalDate cutoff = today.minusDays(MAX_RETENTION_DAYS);
        dailyBuckets.keySet().removeIf(d -> d.isBefore(cutoff));
    }

    private static String normalizeModule(String module) {
        if (module == null || module.isBlank()) return "unknown";
        String clean = module.trim().replaceAll("[^a-zA-Z0-9_.-]", "_");
        return clean.length() > 48 ? clean.substring(0, 48) : clean;
    }

    private static BigDecimal nonNegative(BigDecimal val, BigDecimal fallback) {
        return (val == null || val.signum() < 0) ? fallback : val;
    }

    private static final class MutableBucket {
        final LongAdder calls = new LongAdder();
        final LongAdder successCalls = new LongAdder();
        final LongAdder failedCalls = new LongAdder();
        final LongAdder timeoutCalls = new LongAdder();
        final LongAdder totalDurationMs = new LongAdder();
        final AtomicLong maxDurationMs = new AtomicLong(0);
        final LongAdder promptTokens = new LongAdder();
        final LongAdder completionTokens = new LongAdder();
        final LongAdder cacheHitTokens = new LongAdder();
        final LongAdder cacheMissTokens = new LongAdder();
        final LongAdder costMicroCny = new LongAdder();
        final ConcurrentHashMap<String, LongAdder> failureReasons = new ConcurrentHashMap<>();
    }

    private static final class Aggregate {
        long calls;
        long successCalls;
        long failedCalls;
        long timeoutCalls;
        long totalDurationMs;
        long maxDurationMs;
        long promptTokens;
        long completionTokens;
        long cacheHitTokens;
        long cacheMissTokens;
        long costMicroCny;
        final Map<String, Long> failureReasons = new LinkedHashMap<>();

        void merge(MutableBucket b) {
            calls += b.calls.sum();
            successCalls += b.successCalls.sum();
            failedCalls += b.failedCalls.sum();
            timeoutCalls += b.timeoutCalls.sum();
            totalDurationMs += b.totalDurationMs.sum();
            maxDurationMs = Math.max(maxDurationMs, b.maxDurationMs.get());
            promptTokens += b.promptTokens.sum();
            completionTokens += b.completionTokens.sum();
            cacheHitTokens += b.cacheHitTokens.sum();
            cacheMissTokens += b.cacheMissTokens.sum();
            costMicroCny += b.costMicroCny.sum();
            for (Map.Entry<String, LongAdder> e : b.failureReasons.entrySet()) {
                failureReasons.merge(e.getKey(), e.getValue().sum(), Long::sum);
            }
        }

        ModuleUsageItem toItem(String module) {
            double failPct = calls == 0 ? 0.0 : round1(failedCalls * 100.0 / calls);
            double timeoutPct = calls == 0 ? 0.0 : round1(timeoutCalls * 100.0 / calls);
            double cacheHitPct = promptTokens == 0 ? 0.0 : round1(cacheHitTokens * 100.0 / promptTokens);
            long avgMs = calls == 0 ? 0L : Math.round((double) totalDurationMs / calls);
            BigDecimal cost = BigDecimal.valueOf(costMicroCny)
                    .divide(BigDecimal.valueOf(1_000_000L), 4, RoundingMode.HALF_UP);
            return new ModuleUsageItem(
                    module, calls, successCalls, failedCalls, timeoutCalls,
                    failPct, timeoutPct, promptTokens, completionTokens,
                    cacheHitTokens, cacheMissTokens, cacheHitPct,
                    avgMs, maxDurationMs, cost, Map.copyOf(failureReasons)
            );
        }

        private static double round1(double v) {
            return Math.round(v * 10.0) / 10.0;
        }
    }
}

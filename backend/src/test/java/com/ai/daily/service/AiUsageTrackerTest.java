package com.ai.daily.service;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;

import static org.assertj.core.api.Assertions.assertThat;

class AiUsageTrackerTest {

    private static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");

    @Test
    void aggregatesPerModuleTokensCacheHitLatencyFailuresAndEstimatedCost() {
        Clock clock = Clock.fixed(Instant.parse("2026-12-29T04:00:00Z"), BEIJING);
        AiUsageTracker tracker = new AiUsageTracker(
                clock,
                new BigDecimal("0.20"),
                new BigDecimal("2.00"),
                new BigDecimal("3.00")
        );

        // chat 成功调用 1：500k cacheHit + 500k cacheMiss + 100k completion
        // 成本 = 0.5*0.20 + 0.5*2.00 + 0.1*3.00 = 0.10 + 1.00 + 0.30 = 1.4000 元
        BigDecimal c1 = tracker.record("chat", true, "none", 1200, 1_000_000, 100_000, 500_000, 500_000);
        assertThat(c1).isEqualByComparingTo("1.400000");

        // chat 超时失败调用 2
        tracker.record("chat", false, "timeout", 25_000, 0, 0, 0, 0);

        // market_pulse 成功调用 1：100k 未命中输入 + 50k 输出
        // 成本 = 0.1*2.00 + 0.05*3.00 = 0.3500 元
        tracker.record("market_pulse", true, "none", 3000, 100_000, 50_000, 0, 100_000);

        AiUsageTracker.UsageReport report = tracker.summarize(7);
        assertThat(report.lookbackDays()).isEqualTo(7);
        assertThat(report.total().calls()).isEqualTo(3);
        assertThat(report.total().successCalls()).isEqualTo(2);
        assertThat(report.total().failedCalls()).isEqualTo(1);
        assertThat(report.total().timeoutCalls()).isEqualTo(1);
        assertThat(report.total().failureRatePct()).isEqualTo(33.3);
        assertThat(report.total().timeoutRatePct()).isEqualTo(33.3);
        assertThat(report.total().promptTokens()).isEqualTo(1_100_000);
        assertThat(report.total().completionTokens()).isEqualTo(150_000);
        assertThat(report.total().cacheHitTokens()).isEqualTo(500_000);
        assertThat(report.total().cacheMissTokens()).isEqualTo(600_000);
        assertThat(report.total().cacheHitRatePct()).isEqualTo(45.5);
        assertThat(report.total().maxDurationMs()).isEqualTo(25_000);
        assertThat(report.total().estimatedCostCny()).isEqualByComparingTo("1.7500");
        assertThat(report.total().failureReasons()).containsEntry("timeout", 1L);

        // 按调用次数降序排列：chat (2) 在 market_pulse (1) 之前
        assertThat(report.byModule()).hasSize(2);
        AiUsageTracker.ModuleUsageItem chat = report.byModule().get(0);
        assertThat(chat.module()).isEqualTo("chat");
        assertThat(chat.calls()).isEqualTo(2);
        assertThat(chat.failureRatePct()).isEqualTo(50.0);
        assertThat(chat.timeoutRatePct()).isEqualTo(50.0);
        assertThat(chat.cacheHitRatePct()).isEqualTo(50.0);
        assertThat(chat.avgDurationMs()).isEqualTo(13_100);
        assertThat(chat.estimatedCostCny()).isEqualByComparingTo("1.4000");

        AiUsageTracker.ModuleUsageItem pulse = report.byModule().get(1);
        assertThat(pulse.module()).isEqualTo("market_pulse");
        assertThat(pulse.calls()).isEqualTo(1);
        assertThat(pulse.estimatedCostCny()).isEqualByComparingTo("0.3500");
    }

    @Test
    void clampsLookbackDaysAndSanitizesBlankOrUnsafeModuleNames() {
        Clock clock = Clock.fixed(Instant.parse("2026-12-29T04:00:00Z"), BEIJING);
        AiUsageTracker tracker = new AiUsageTracker(
                clock,
                new BigDecimal("0.20"),
                new BigDecimal("2.00"),
                new BigDecimal("3.00")
        );

        tracker.record("   ", false, "", -100, -10, -5, 999, 0);
        AiUsageTracker.UsageReport report = tracker.summarize(999);

        assertThat(report.lookbackDays()).isEqualTo(14);
        assertThat(report.byModule()).hasSize(1);
        AiUsageTracker.ModuleUsageItem item = report.byModule().get(0);
        assertThat(item.module()).isEqualTo("unknown");
        assertThat(item.avgDurationMs()).isEqualTo(0);
        assertThat(item.cacheHitTokens()).isEqualTo(0);
        assertThat(item.failureReasons()).containsEntry("call_failed", 1L);
    }
}

package com.ai.daily.premarket;

import com.ai.daily.newsradar.NewsRadarAiRefiner;
import com.ai.daily.premarket.PreMarketEtfDTO.AuctionCheckResponse;
import com.ai.daily.screener.ChinaTradingCalendar;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.lang.Nullable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.ZoneId;

/**
 * 交易日「盘前 ETF 作战简报」全自动闭环调度器（ADR-038）：
 * <ul>
 *   <li>交易日 <b>08:35</b>：盘前隔夜重磅快讯 DeepSeek 语义补精标（最多 6 条，严格遵守每日 40 条配额）；</li>
 *   <li>交易日 <b>08:40</b>：生成并归档全市场盘前 ETF 作战简报（不依赖持仓），推送紧凑版至企微/飞书/钉钉/邮箱；</li>
 *   <li>交易日 <b>09:26</b>：集合竞价防追高哨兵（单次腾讯批量核验今早利好 ETF 高开与溢价，仅透支时预警）；</li>
 *   <li>交易日 <b>15:35</b>：盘后零外呼自动回填近 35 天盘前推荐的 T+0 / T+3 / T+5 真实收益账本。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PreMarketEtfScheduler {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private final PreMarketEtfService preMarketEtfService;
    @Nullable
    private final NewsRadarAiRefiner newsRadarAiRefiner;

    @Value("${pre-market.scheduler.enabled:true}")
    private boolean enabled;

    @Value("${pre-market.auction-alert.push-enabled:true}")
    private boolean auctionAlertPushEnabled;

    @Scheduled(cron = "${pre-market.scheduler.refine-cron:0 35 8 * * MON-FRI}", zone = "Asia/Shanghai")
    public void runPreMarketNewsRefine() {
        if (!enabled || newsRadarAiRefiner == null) return;
        LocalDate today = LocalDate.now(SHANGHAI);
        if (!ChinaTradingCalendar.isTradingDay(today)) return;
        try {
            var res = newsRadarAiRefiner.refinePendingBatch(6);
            if (res.refinedCount() > 0) {
                log.info("盘前隔夜重磅快讯 DeepSeek 补精标完成：精标 {} 条，今日剩余配额 {}",
                        res.refinedCount(), newsRadarAiRefiner.remainingQuota());
            }
        } catch (Exception e) {
            log.debug("盘前隔夜快讯补精标跳过: {}", e.getMessage());
        }
    }

    @Scheduled(cron = "${pre-market.scheduler.briefing-cron:0 40 8 * * MON-FRI}", zone = "Asia/Shanghai")
    public void runDailyPreMarketBriefing() {
        if (!enabled) return;
        LocalDate today = LocalDate.now(SHANGHAI);
        if (!ChinaTradingCalendar.isTradingDay(today)) {
            log.info("交易日盘前 ETF 作战简报跳过：{}（{}）", today, ChinaTradingCalendar.nonTradingReason(today));
            return;
        }
        try {
            int pushedUsers = preMarketEtfService.runScheduledPreMarket();
            log.info("交易日盘前 ETF 作战简报自动生成完成（{}），推送触达 {} 位用户", today, pushedUsers);
        } catch (Exception e) {
            log.warn("交易日盘前 ETF 作战简报定时生成异常: {}", e.getMessage(), e);
        }
    }

    @Scheduled(cron = "${pre-market.scheduler.auction-cron:15 26 9 * * MON-FRI}", zone = "Asia/Shanghai")
    public void runAuctionAntiChaseSentinel() {
        if (!enabled) return;
        LocalDate today = LocalDate.now(SHANGHAI);
        if (!ChinaTradingCalendar.isTradingDay(today)) return;
        try {
            AuctionCheckResponse res = preMarketEtfService.runAuctionCheck(today, auctionAlertPushEnabled);
            if (res.checkedCount() > 0) {
                log.info("09:26 集合竞价防追高哨兵完成：核验 {} 只，透支预警 {} 只，高开提示 {} 只，理性 {} 只",
                        res.checkedCount(), res.overheatedCount(), res.warnCount(), res.rationalCount());
            }
        } catch (Exception e) {
            log.warn("09:26 集合竞价防追高哨兵异常: {}", e.getMessage());
        }
    }

    @Scheduled(cron = "${pre-market.scheduler.settle-cron:0 35 15 * * MON-FRI}", zone = "Asia/Shanghai")
    public void runPostMarketTrackSettlement() {
        if (!enabled) return;
        LocalDate today = LocalDate.now(SHANGHAI);
        if (!ChinaTradingCalendar.isTradingDay(today)) return;
        try {
            int settled = preMarketEtfService.settleTrackRecords();
            if (settled > 0) {
                log.info("盘前 ETF 建议事后验证账本结算完成：更新 {} 笔 T+0/T+3/T+5 收益", settled);
            }
        } catch (Exception e) {
            log.debug("盘前事后验证账本结算跳过: {}", e.getMessage());
        }
    }
}

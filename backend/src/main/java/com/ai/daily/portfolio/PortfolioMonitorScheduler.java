package com.ai.daily.portfolio;

import com.ai.daily.screener.ChinaTradingCalendar;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;

/**
 * 个人持仓每日三时段研判与风控巡检调度器（ADR-024 / ADR-025）：
 * <ul>
 *   <li>工作日 <b>08:40</b>：盘前策略研判自动生成与推送（隔夜外盘 + 昨夜今晨政策）；</li>
 *   <li>工作日 <b>12:00</b>：午间盘中研判自动生成与推送（11:30–13:00 午间消息 + 上午盘面）；</li>
 *   <li>工作日 <b>15:20</b>：盘后复盘研判自动生成与推送（全天事件 + 收盘盈亏 + 精选 ETF）；</li>
 *   <li>工作日 <b>10:30 / 14:15</b>：盘中高门槛异动哨兵（仅命中高溢价 ≥3% 或单日剧烈波动 ≥5% 才推送）。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PortfolioMonitorScheduler {

    private final PortfolioService portfolioService;
    private final PortfolioBriefingService briefingService;
    private final PortfolioAnalyticsService analyticsService;

    @Value("${portfolio.monitor.enabled:true}")
    private boolean enabled;

    @Scheduled(cron = "0 40 8 * * MON-FRI", zone = "Asia/Shanghai")
    public void runPreMarketBriefing() {
        runSession(PortfolioBriefingDTO.SESSION_PRE_MARKET, "盘前");
    }

    @Scheduled(cron = "0 0 12 * * MON-FRI", zone = "Asia/Shanghai")
    public void runMiddayBriefing() {
        runSession(PortfolioBriefingDTO.SESSION_MIDDAY, "午间盘中");
    }

    @Scheduled(cron = "0 20 15 * * MON-FRI", zone = "Asia/Shanghai")
    public void runPostMarketBriefing() {
        runSession(PortfolioBriefingDTO.SESSION_POST_MARKET, "盘后复盘");
    }

    @Scheduled(cron = "0 30 10 * * MON-FRI", zone = "Asia/Shanghai")
    public void runMorningRiskCheck() {
        runIntradayCheck("早盘");
    }

    @Scheduled(cron = "0 15 14 * * MON-FRI", zone = "Asia/Shanghai")
    public void runAfternoonRiskCheck() {
        runIntradayCheck("尾盘前");
    }

    /**
     * 盘中每 5 分钟轻量条件预警巡检（ADR-034）：仅在 A 股交易日连续竞价时段执行，
     * 复用腾讯单次批量报价，避免某只 ETF 盘中瞬间触及止盈/击球价或溢价阈值后回落而漏报。
     */
    @Scheduled(cron = "${portfolio.monitor.alert-cron:30 */5 9-15 * * MON-FRI}", zone = "Asia/Shanghai")
    public void runFrequentConditionAlertCheck() {
        if (!enabled) return;
        LocalDate today = LocalDate.now(SHANGHAI);
        if (!ChinaTradingCalendar.isTradingDay(today)) return;
        LocalTime now = LocalTime.now(SHANGHAI);
        boolean morning = !now.isBefore(LocalTime.of(9, 28)) && !now.isAfter(LocalTime.of(11, 32));
        boolean afternoon = !now.isBefore(LocalTime.of(12, 58)) && !now.isAfter(LocalTime.of(15, 2));
        if (!morning && !afternoon) return;
        try {
            int triggeredUsers = analyticsService.checkAndPushConditionAlerts();
            if (triggeredUsers > 0) {
                log.info("盘中高频条件预警命中推送完成：触达 {} 位用户", triggeredUsers);
            }
        } catch (Exception e) {
            log.debug("盘中高频条件预警巡检跳过: {}", e.getMessage());
        }
    }

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private void runSession(String sessionType, String label) {
        if (!enabled) return;
        LocalDate today = LocalDate.now(SHANGHAI);
        if (!ChinaTradingCalendar.isTradingDay(today)) {
            log.info("个人持仓{}研判跳过：{}（{}）", label, today, ChinaTradingCalendar.nonTradingReason(today));
            return;
        }
        try {
            if (PortfolioBriefingDTO.SESSION_POST_MARKET.equals(sessionType)) {
                analyticsService.recordAllUsersDailySnapshots();
            }
            int count = briefingService.runScheduledSession(sessionType);
            if (count > 0) {
                log.info("个人持仓{}研判自动生成/推送完成：覆盖 {} 位用户", label, count);
            }
        } catch (Exception e) {
            log.warn("个人持仓{}研判调度异常: {}", label, e.getMessage());
        }
    }

    private void runIntradayCheck(String label) {
        if (!enabled) return;
        LocalDate today = LocalDate.now(SHANGHAI);
        if (!ChinaTradingCalendar.isTradingDay(today)) {
            log.debug("{}个人持仓风控巡检跳过：{}（{}）", label, today, ChinaTradingCalendar.nonTradingReason(today));
            return;
        }
        try {
            int count = portfolioService.dispatchIntradayHighRiskAlerts();
            int condAlerts = analyticsService.checkAndPushConditionAlerts();
            if (count > 0 || condAlerts > 0) {
                log.info("{}个人持仓风控与条件预警完成：高优风控 {} 位、条件闹钟 {} 位", label, count, condAlerts);
            }
        } catch (Exception e) {
            log.warn("{}个人持仓高优风控巡检异常: {}", label, e.getMessage());
        }
    }
}

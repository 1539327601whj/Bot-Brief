package com.ai.daily.portfolio;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 个人持仓自动监控调度器（ADR-024）：
 * <ul>
 *   <li>工作日 15:15 盘后自动向开启推送的用户发送收盘持仓体检报告；</li>
 *   <li>工作日 10:30 与 14:15 进行两次高门槛盘中风控巡检（仅命中高溢价 ≥3% 或单日剧烈波动 ≥5% 时推送）。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PortfolioMonitorScheduler {

    private final PortfolioService portfolioService;

    @Value("${portfolio.monitor.enabled:true}")
    private boolean enabled;

    @Scheduled(cron = "0 15 15 * * MON-FRI", zone = "Asia/Shanghai")
    public void runPostMarketHealthPush() {
        if (!enabled) return;
        try {
            int count = portfolioService.dispatchScheduledDailyReports();
            if (count > 0) {
                log.info("盘后个人持仓体检自动推送完成：成功覆盖 {} 位用户", count);
            }
        } catch (Exception e) {
            log.warn("盘后个人持仓体检自动推送异常: {}", e.getMessage());
        }
    }

    @Scheduled(cron = "0 30 10 * * MON-FRI", zone = "Asia/Shanghai")
    public void runMorningRiskCheck() {
        runIntradayCheck("早盘");
    }

    @Scheduled(cron = "0 15 14 * * MON-FRI", zone = "Asia/Shanghai")
    public void runAfternoonRiskCheck() {
        runIntradayCheck("尾盘前");
    }

    private void runIntradayCheck(String label) {
        if (!enabled) return;
        try {
            int count = portfolioService.dispatchIntradayHighRiskAlerts();
            if (count > 0) {
                log.info("{}个人持仓高优风控提醒完成：触达 {} 位用户", label, count);
            }
        } catch (Exception e) {
            log.warn("{}个人持仓高优风控巡检异常: {}", label, e.getMessage());
        }
    }
}

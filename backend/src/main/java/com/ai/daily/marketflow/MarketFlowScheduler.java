package com.ai.daily.marketflow;

import com.ai.daily.screener.ChinaTradingCalendar;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.ZoneId;

/**
 * 「每日成交量与真实资金流账本」自动化交易日调度器。
 *
 * <ul>
 *   <li>工作日 09:05：抓取 T-1 交易所官方终值 ETF 份额（上交所/深交所 T+1 早间终值）与 T-1 两融汇总。</li>
 *   <li>工作日 15:40：收盘后记录两市成交量/成交额、涨跌宽度、港股通南向净流入，并零外呼聚合当日行业/赛道拥挤度。</li>
 *   <li>工作日 19:30：晚间补充归档 ETF 份额与行业拥挤度。</li>
 *   <li>应用启动时仅做零外呼本地行业/赛道拥挤度预热，绝不因外网波动阻塞启动。</li>
 * </ul>
 */
@Slf4j
@Component
@Order(20)
@RequiredArgsConstructor
public class MarketFlowScheduler implements ApplicationRunner {

    private static final ZoneId CN = ZoneId.of("Asia/Shanghai");

    private final MarketFlowService marketFlowService;

    @Value("${market-flow.scheduler.enabled:true}")
    private boolean enabled;

    @Override
    public void run(ApplicationArguments args) {
        if (!enabled) return;
        try {
            int[] counts = marketFlowService.refreshLocalSectorCrowding(LocalDate.now(CN));
            if (counts[0] > 0 || counts[1] > 0) {
                log.info("成交与资金流账本启动本地聚合完成：行业拥挤度 {} 行，ETF 赛道 {} 行", counts[0], counts[1]);
            }
        } catch (Exception e) {
            log.warn("成交与资金流账本启动本地预热跳过（不影响启动）：{}", e.getMessage());
        }
    }

    @Scheduled(cron = "${market-flow.scheduler.early-morning-cron:0 32 8 * * MON-FRI}", zone = "Asia/Shanghai")
    public void runEarlyMorningOfficialSync() {
        if (!enabled || !ChinaTradingCalendar.isTradingDay(LocalDate.now(CN))) return;
        try {
            var report = marketFlowService.syncMorningOfficial();
            log.info("盘前 08:32 官方资金流预同步完成：两融={}天，上交所ETF={}行，深交所ETF={}行，重算净申赎={}行",
                    report.marginDaysWritten(), report.sseEtfRowsWritten(),
                    report.szseEtfRowsWritten(), report.etfFlowRecomputed());
        } catch (Exception e) {
            log.debug("盘前 08:32 官方资金流预同步跳过（将由 09:05 补采）：{}", e.getMessage());
        }
    }

    @Scheduled(cron = "${market-flow.scheduler.morning-cron:0 5 9 * * MON-FRI}", zone = "Asia/Shanghai")
    public void runMorningOfficialSync() {
        if (!enabled || !ChinaTradingCalendar.isTradingDay(LocalDate.now(CN))) return;
        try {
            var report = marketFlowService.syncMorningOfficial();
            log.info("早间官方资金流终值同步完成：两融={}天，上交所ETF={}行，深交所ETF={}行，重算净申赎={}行",
                    report.marginDaysWritten(), report.sseEtfRowsWritten(),
                    report.szseEtfRowsWritten(), report.etfFlowRecomputed());
        } catch (Exception e) {
            log.warn("早间官方资金流同步未完成：{}", e.getMessage());
        }
    }

    @Scheduled(cron = "${market-flow.scheduler.close-cron:0 40 15 * * MON-FRI}", zone = "Asia/Shanghai")
    public void runCloseMarketSync() {
        if (!enabled || !ChinaTradingCalendar.isTradingDay(LocalDate.now(CN))) return;
        try {
            var report = marketFlowService.syncCloseMarket();
            log.info("收盘成交与资金流同步完成：两市成交={}天，涨跌宽度={}，南向={}天，行业拥挤度={}行，ETF赛道={}行",
                    report.turnoverDaysWritten(), report.breadthUpdated(), report.southboundDaysWritten(),
                    report.industrySectorRowsWritten(), report.etfCategorySectorRowsWritten());
        } catch (Exception e) {
            log.warn("收盘成交与资金流同步未完成：{}", e.getMessage());
        }
    }

    @Scheduled(cron = "${market-flow.scheduler.evening-cron:0 30 19 * * MON-FRI}", zone = "Asia/Shanghai")
    public void runEveningCatchupSync() {
        if (!enabled || !ChinaTradingCalendar.isTradingDay(LocalDate.now(CN))) return;
        try {
            var report = marketFlowService.syncMorningOfficial();
            log.info("晚间 ETF 份额与两融补充归档完成：上交所={}行，深交所={}行",
                    report.sseEtfRowsWritten(), report.szseEtfRowsWritten());
        } catch (Exception e) {
            log.warn("晚间 ETF 份额补充归档未完成：{}", e.getMessage());
        }
    }
}

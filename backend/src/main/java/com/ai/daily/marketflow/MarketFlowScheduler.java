package com.ai.daily.marketflow;

import com.ai.daily.premarket.PreMarketEtfService;
import com.ai.daily.screener.ChinaTradingCalendar;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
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
    private final ObjectProvider<PreMarketEtfService> preMarketEtfServiceProvider;

    @Value("${market-flow.scheduler.enabled:true}")
    private boolean enabled;

    @Value("${market-flow.scheduler.nightly-etf-days:15}")
    private int nightlyEtfDays;

    @Value("${market-flow.scheduler.nightly-stock-limit:20}")
    private int nightlyStockLimit;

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
        // 启动后延迟 35 秒在后台温和补齐首批历史 ETF 份额与个股资金流，绝不阻塞启动
        Thread warmup = new Thread(() -> {
            try {
                Thread.sleep(35_000L);
                var rep = marketFlowService.runGentleHistoryBackfill(10, 10, 12);
                if (rep.sseDaysFetched() > 0 || rep.szseDaysFetched() > 0 || rep.stocksSynced() > 0) {
                    log.info("资金流账本启动后台温和回补完成：{}", rep.notes());
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                log.debug("资金流账本启动后台温和回补跳过：{}", e.getMessage());
            }
        }, "market-flow-history-warmup");
        warmup.setDaemon(true);
        warmup.start();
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
            if (report.etfFlowRecomputed() > 0) {
                PreMarketEtfService pm = preMarketEtfServiceProvider.getIfAvailable();
                if (pm != null && pm.refreshTodayFlowSilentlyIfArchived()) {
                    log.info("已静默刷新今日盘前简报的官方 ETF 净申赎与逆势吸筹数据（不触发推送）");
                }
            }
        } catch (Exception e) {
            log.warn("早间官方资金流同步未完成：{}", e.getMessage());
        }
    }

    @Scheduled(cron = "${market-flow.scheduler.close-cron:0 25 15 * * MON-FRI}", zone = "Asia/Shanghai")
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
            var report = marketFlowService.syncEveningCatchup();
            log.info("晚间成交额校准与 ETF/两融补充归档完成：成交={}天，南向={}天，上交所ETF={}行，深交所ETF={}行",
                    report.turnoverDaysWritten(), report.southboundDaysWritten(),
                    report.sseEtfRowsWritten(), report.szseEtfRowsWritten());
        } catch (Exception e) {
            log.warn("晚间成交与资金流补充归档未完成：{}", e.getMessage());
        }
    }

    /** 每日晚间 20:15 温和定量回补历史资金流（沪深 ETF 各补 N 个缺失交易日 + 跟踪个股主力资金流，细水长流补满 2 年）。 */
    @Scheduled(cron = "${market-flow.scheduler.history-backfill-cron:0 15 20 * * *}", zone = "Asia/Shanghai")
    public void runNightlyHistoryBackfill() {
        if (!enabled) return;
        try {
            var rep = marketFlowService.runGentleHistoryBackfill(nightlyEtfDays, nightlyEtfDays, nightlyStockLimit);
            log.info("每日夜间资金流温和回补完成：沪市ETF +{}天(累计{}天)，深市ETF +{}天(累计{}天)，个股 {}只({}行)",
                    rep.sseDaysFetched(), rep.totalSseDaysStored(),
                    rep.szseDaysFetched(), rep.totalSzseDaysStored(),
                    rep.stocksSynced(), rep.stockFlowRowsWritten());
        } catch (Exception e) {
            log.warn("每日夜间资金流温和回补异常：{}", e.getMessage());
        }
    }
}

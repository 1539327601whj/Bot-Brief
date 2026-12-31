package com.ai.daily.usovernight;

import com.ai.daily.screener.ChinaTradingCalendar;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDate;

/**
 * 「美股隔夜复盘与 A 股开盘观察」全自动分时调度闭环（不新增凌晨推送，ADR-043）：
 * <ul>
 *   <li>北京周二至周六 <b>06:15</b>：按实际美东交易日生成纯量化首版并归档（含国内假期，0 AI 消耗）；</li>
 *   <li>A 股交易日 <b>08:15</b>：融合多晚行情、盘后警示与早间新闻，调用最多 1 次 DeepSeek 冻结盘前判断；</li>
 *   <li>A 股交易日 <b>09:26:30</b>：独立批量采样全映射池与基准宽基真实集合竞价开盘价（无成交留空）；</li>
 *   <li>A 股交易日 <b>10:00:15</b>：独立批量采样约 10:00 价格与累计成交额（缺失时限频分时 1000 点补缺）；</li>
 *   <li>A 股交易日 <b>15:40</b> 与 <b>17:35</b>：两次零外呼按严格 {@code bar.date == 当日} 结算正式收盘日线。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class UsOvernightScheduler {

    private final UsOvernightService usOvernightService;

    @Value("${us-overnight.scheduler.enabled:true}")
    private boolean enabled;

    @Scheduled(cron = "${us-overnight.scheduler.session-cron:0 15 6 * * TUE-SAT}", zone = "Asia/Shanghai")
    public void runUsCloseCapture() {
        if (!enabled) return;
        try {
            usOvernightService.captureUsCloseSession(null);
        } catch (Exception e) {
            log.warn("06:15 美股常规盘快照采集异常：{}", e.getMessage());
        }
    }

    @Scheduled(cron = "${us-overnight.scheduler.briefing-cron:0 15 8 * * MON-FRI}", zone = "Asia/Shanghai")
    public void runPreOpenBriefingFreeze() {
        if (!enabled) return;
        LocalDate today = LocalDate.now(UsTradingCalendar.SHANGHAI);
        if (!ChinaTradingCalendar.isTradingDay(today)) return;
        try {
            var view = usOvernightService.generateBriefing(today, UsOvernightDTO.STAGE_PRE_OPEN_0815, true);
            log.info("08:15 美股隔夜盘前判断冻结完成（target={}，us={}，v{}，机会{}/暂避{}/盘后{}）",
                    today, view.latestUsTradeDate(), view.versionNo(),
                    view.opportunityCards().size(), view.avoidCards().size(), view.afterHoursAlerts().size());
        } catch (Exception e) {
            log.warn("08:15 美股隔夜盘前冻结任务异常：{}", e.getMessage(), e);
        }
    }

    @Scheduled(cron = "${us-overnight.scheduler.auction-cron:30 26 9 * * MON-FRI}", zone = "Asia/Shanghai")
    public void runAuctionOpenSample() {
        if (!enabled) return;
        LocalDate today = LocalDate.now(UsTradingCalendar.SHANGHAI);
        if (!ChinaTradingCalendar.isTradingDay(today)) return;
        try {
            var res = usOvernightService.captureAuctionOpen(today);
            log.info("{}", res.summary());
        } catch (Exception e) {
            log.warn("09:26:30 美股映射池集合竞价采样异常：{}", e.getMessage());
        }
    }

    @Scheduled(cron = "${us-overnight.scheduler.ten-am-cron:15 0 10 * * MON-FRI}", zone = "Asia/Shanghai")
    public void runTenAmSample() {
        if (!enabled) return;
        LocalDate today = LocalDate.now(UsTradingCalendar.SHANGHAI);
        if (!ChinaTradingCalendar.isTradingDay(today)) return;
        try {
            var res = usOvernightService.captureTenAmSnapshot(today, true);
            log.info("{}", res.summary());
        } catch (Exception e) {
            log.warn("10:00:15 美股映射池延续采样异常：{}", e.getMessage());
        }
    }

    @Scheduled(cron = "${us-overnight.scheduler.settle-cron:0 40 15 * * MON-FRI}", zone = "Asia/Shanghai")
    public void runFirstCloseSettlement() {
        if (!enabled) return;
        LocalDate today = LocalDate.now(UsTradingCalendar.SHANGHAI);
        if (!ChinaTradingCalendar.isTradingDay(today)) return;
        try {
            var res = usOvernightService.settleCloseOutcomes(null);
            if (res.updatedCount() > 0) {
                log.info("15:40 {}", res.summary());
            }
        } catch (Exception e) {
            log.warn("15:40 美股隔夜收盘结算异常：{}", e.getMessage());
        }
    }

    @Scheduled(cron = "${us-overnight.scheduler.settle-backup-cron:0 35 17 * * MON-FRI}", zone = "Asia/Shanghai")
    public void runBackupCloseSettlement() {
        if (!enabled) return;
        LocalDate today = LocalDate.now(UsTradingCalendar.SHANGHAI);
        if (!ChinaTradingCalendar.isTradingDay(today)) return;
        try {
            var res = usOvernightService.settleCloseOutcomes(null);
            if (res.updatedCount() > 0) {
                log.info("17:35 补结算 {}", res.summary());
            }
        } catch (Exception e) {
            log.debug("17:35 美股隔夜补结算跳过：{}", e.getMessage());
        }
    }
}

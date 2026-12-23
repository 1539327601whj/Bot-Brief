package com.ai.daily.intraday;

import com.ai.daily.screener.ChinaTradingCalendar;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.ZoneId;

/**
 * 交易日「盘中实时 ETF 作战简报（09:00 → 15:00）」关键节点定时调度器（ADR-041）：
 * <ul>
 *   <li>交易日 <b>11:35</b>：午间盘中复盘（补抓五源快讯 + DeepSeek 总结 + 自动推送）；</li>
 *   <li>交易日 <b>14:25</b>：尾盘决断总结（补抓五源快讯 + DeepSeek 总结 + 自动推送）；</li>
 *   <li>交易日 <b>15:05</b>：收盘静默定稿归档（固化当日 09:00–15:00 完整记录，不额外推送打扰）。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class IntradayBriefingScheduler {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private final IntradayBriefingService intradayBriefingService;

    @Value("${intraday-briefing.scheduler.enabled:true}")
    private boolean enabled;

    @Scheduled(cron = "${intraday-briefing.scheduler.midday-cron:0 35 11 * * MON-FRI}", zone = "Asia/Shanghai")
    public void runMiddayCheckpoint() {
        if (!enabled) return;
        LocalDate today = LocalDate.now(SHANGHAI);
        if (!ChinaTradingCalendar.isTradingDay(today)) return;
        try {
            int pushed = intradayBriefingService.runScheduledCheckpoint("MIDDAY_1135", true, true);
            log.info("11:35 盘中午间复盘自动生成完成（{}），推送触达 {} 位用户", today, pushed);
        } catch (Exception e) {
            log.warn("11:35 盘中午间复盘定时任务异常: {}", e.getMessage());
        }
    }

    @Scheduled(cron = "${intraday-briefing.scheduler.late-cron:0 25 14 * * MON-FRI}", zone = "Asia/Shanghai")
    public void runLateAfternoonCheckpoint() {
        if (!enabled) return;
        LocalDate today = LocalDate.now(SHANGHAI);
        if (!ChinaTradingCalendar.isTradingDay(today)) return;
        try {
            int pushed = intradayBriefingService.runScheduledCheckpoint("LATE_1425", true, true);
            log.info("14:25 盘中尾盘决断自动生成完成（{}），推送触达 {} 位用户", today, pushed);
        } catch (Exception e) {
            log.warn("14:25 盘中尾盘决断定时任务异常: {}", e.getMessage());
        }
    }

    @Scheduled(cron = "${intraday-briefing.scheduler.close-cron:0 5 15 * * MON-FRI}", zone = "Asia/Shanghai")
    public void runPostCloseSilentArchive() {
        if (!enabled) return;
        LocalDate today = LocalDate.now(SHANGHAI);
        if (!ChinaTradingCalendar.isTradingDay(today)) return;
        try {
            intradayBriefingService.runScheduledCheckpoint("CLOSE_1505", false, false);
            log.info("15:05 盘中全天记录（09:00-15:00）静默定稿归档完成（{}）", today);
        } catch (Exception e) {
            log.warn("15:05 盘中静默归档异常: {}", e.getMessage());
        }
    }
}

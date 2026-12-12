package com.ai.daily.newsradar;

import com.ai.daily.newsradar.NewsRadarTrackBackfillService.ClosePoint;
import com.ai.daily.newsradar.NewsRadarTrackBackfillService.ReturnPair;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * L1/L2 新闻事后 T+1 / T+3 真实涨跌幅回填算法单测（ADR-029）。
 */
class NewsRadarTrackBackfillServiceTest {

    private static final List<ClosePoint> BARS = List.of(
            new ClosePoint(LocalDate.of(2026, 12, 7), new BigDecimal("4.000")),  // 周一
            new ClosePoint(LocalDate.of(2026, 12, 8), new BigDecimal("4.080")),  // 周二 (+2.00% vs 周一)
            new ClosePoint(LocalDate.of(2026, 12, 9), new BigDecimal("4.120")),  // 周三 (+3.00% vs 周一)
            new ClosePoint(LocalDate.of(2026, 12, 10), new BigDecimal("4.200")), // 周四 (+5.00% vs 周一)
            new ClosePoint(LocalDate.of(2026, 12, 11), new BigDecimal("4.284"))  // 周五 (+5.00% vs 周二)
    );

    @Test
    void intradayNewsBeforeClose_usesPriorCloseAsBaseline() {
        // 周二 10:15 盘中发布：基准 = 周一收盘 4.000，T+1 = 周二收盘 4.080 (+2.00%)，T+3 = 周四收盘 4.200 (+5.00%)
        ReturnPair pair = NewsRadarTrackBackfillService.computeT1T3Returns(
                LocalDateTime.of(2026, 12, 8, 10, 15), BARS);
        assertEquals(new BigDecimal("2.00"), pair.t1ReturnPct());
        assertEquals(new BigDecimal("5.00"), pair.t3ReturnPct());
    }

    @Test
    void afterHoursNews_usesSameDayCloseAsBaseline() {
        // 周二 19:30 盘后发布：基准 = 周二收盘 4.080，T+1 = 周三收盘 4.120 (+0.98%)，T+3 = 周五收盘 4.284 (+5.00%)
        ReturnPair pair = NewsRadarTrackBackfillService.computeT1T3Returns(
                LocalDateTime.of(2026, 12, 8, 19, 30), BARS);
        assertEquals(new BigDecimal("0.98"), pair.t1ReturnPct());
        assertEquals(new BigDecimal("5.00"), pair.t3ReturnPct());
    }

    @Test
    void recentNewsWithoutEnoughFutureBars_returnsPartialOrNull() {
        // 周四盘后发布：只有周五 1 根后续日线 -> T+1 可算，T+3 应为 null（待后续交易日结算）
        ReturnPair pair = NewsRadarTrackBackfillService.computeT1T3Returns(
                LocalDateTime.of(2026, 12, 10, 18, 0), BARS);
        assertNotNull(pair.t1ReturnPct());
        assertNull(pair.t3ReturnPct());
    }
}

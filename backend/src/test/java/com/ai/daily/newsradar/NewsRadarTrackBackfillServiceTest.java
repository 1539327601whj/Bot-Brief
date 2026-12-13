package com.ai.daily.newsradar;

import com.ai.daily.newsradar.NewsRadarDTO.TrackStatsResponse;
import com.ai.daily.newsradar.NewsRadarRepository.StoredNewsRow;
import com.ai.daily.newsradar.NewsRadarRuleEngine.AnalyzedNews;
import com.ai.daily.newsradar.NewsRadarTrackBackfillService.ClosePoint;
import com.ai.daily.newsradar.NewsRadarTrackBackfillService.ReturnPair;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * L1/L2 新闻事后 T+1 / T+3 真实涨跌幅回填与兑现统计单测（ADR-029 / ADR-031）。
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

    @Test
    void stockFallbackTargetAndTrackStatsAggregation() {
        LocalDate d = LocalDate.of(2026, 12, 10);
        LocalDateTime ts = d.atTime(10, 0);
        AnalyzedNews n1 = new AnalyzedNews(
                "fp1", "某利好消息1", "正文", "新浪", List.of("新浪"), null, ts, d,
                "L1", "L1重磅", 80, true, "BULLISH", "利好", "理由", 48, ts.plusHours(48), "48h",
                List.of(), ",510300,", List.of(), false, null, List.of(), "510300",
                new BigDecimal("1.50"), new BigDecimal("3.00"));
        AnalyzedNews n2 = new AnalyzedNews(
                "fp2", "纯A股个股重磅利空", "正文", "同花顺", List.of("同花顺"), null, ts, d,
                "L2", "L2重要", 70, false, "BEARISH", "利空", "理由", 24, ts.plusHours(24), "24h",
                List.of(), "", List.of(), false, null, List.of("600519"), null,
                new BigDecimal("-2.00"), new BigDecimal("-1.00"));
        StoredNewsRow r1 = new StoredNewsRow(1L, n1, ts);
        StoredNewsRow r2 = new StoredNewsRow(2L, n2, ts);

        assertEquals("510300", NewsRadarTrackBackfillService.resolveTrackTargetCode(r1));
        assertEquals("600519", NewsRadarTrackBackfillService.resolveTrackTargetCode(r2), "无主ETF时应回退取首位A股代码");

        TrackStatsResponse stats = NewsRadarTrackBackfillService.aggregateTrackStats(30, List.of(r1, r2));
        assertEquals(2, stats.totalSettledCount());
        assertEquals(1, stats.bullishCount());
        assertEquals(100.0, stats.bullishT1RealizedPct());
        assertEquals(1.50, stats.bullishAvgT1Pct());
        assertEquals(1, stats.bearishCount());
        assertEquals(100.0, stats.bearishT1RealizedPct());
        assertEquals(-2.00, stats.bearishAvgT1Pct());
        assertFalse(NewsRadarRuleEngine.containsBannedAdviceWord(stats.note()));
    }
}

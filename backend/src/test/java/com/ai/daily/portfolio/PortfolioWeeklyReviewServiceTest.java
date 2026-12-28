package com.ai.daily.portfolio;

import com.ai.daily.newsradar.NewsRadarRuleEngine;
import com.ai.daily.portfolio.PortfolioAnalyticsDTO.DailySnapshotPoint;
import com.ai.daily.portfolio.PortfolioAnalyticsDTO.PnlContributionItem;
import com.ai.daily.portfolio.PortfolioAnalyticsDTO.TradeLogItem;
import com.ai.daily.portfolio.PortfolioDTO.PortfolioOverviewView;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 个人实盘每周五复盘周报计算与合规文案单测（ADR-031）。
 */
class PortfolioWeeklyReviewServiceTest {

    @Test
    void computesWeeklyPeriodDiffAndBuildsCompliantMarkdown() {
        List<DailySnapshotPoint> pts = List.of(
                new DailySnapshotPoint("2026-12-08", new BigDecimal("100000"), new BigDecimal("90000"), new BigDecimal("10000"),
                        new BigDecimal("88000"), new BigDecimal("2000"), new BigDecimal("2.27"), BigDecimal.ZERO,
                        new BigDecimal("10.00"), new BigDecimal("5.00"), new BigDecimal("5.00"), 4, 86),
                new DailySnapshotPoint("2026-12-12", new BigDecimal("103300"), new BigDecimal("93300"), new BigDecimal("10000"),
                        new BigDecimal("88000"), new BigDecimal("5300"), new BigDecimal("6.02"), new BigDecimal("800"),
                        new BigDecimal("13.30"), new BigDecimal("6.05"), new BigDecimal("7.25"), 4, 88)
        );
        // (1.133 / 1.10 - 1) * 100 = +3.00%
        BigDecimal weekPort = PortfolioWeeklyReviewService.computePeriodDiff(pts, true, BigDecimal.ZERO);
        // (1.0605 / 1.05 - 1) * 100 = +1.00%
        BigDecimal weekCsi = PortfolioWeeklyReviewService.computePeriodDiff(pts, false, BigDecimal.ZERO);
        assertEquals(new BigDecimal("3.00"), weekPort);
        assertEquals(new BigDecimal("1.00"), weekCsi);

        PortfolioOverviewView ov = new PortfolioOverviewView(
                false, false, null, new BigDecimal("103300"), new BigDecimal("93300"),
                new BigDecimal("10000"), new BigDecimal("90.3"), new BigDecimal("88000"),
                new BigDecimal("5300"), new BigDecimal("6.02"), new BigDecimal("800"),
                new BigDecimal("0.78"), 4, 4, null, null, null,
                List.of(), List.of(), List.of(), List.of(), List.of(), null, null);

        String md = PortfolioWeeklyReviewService.buildDeterministicMarkdown(
                "2026-12-08 ~ 2026-12-12 实盘周报",
                ov, 2, weekPort, weekCsi, new BigDecimal("2.00"), new BigDecimal("-0.80"),
                List.of(new PnlContributionItem("518880", "黄金ETF", "黄金", new BigDecimal("25"), new BigDecimal("3200"), new BigDecimal("12.4"), new BigDecimal("400"))),
                List.of(new PnlContributionItem("159915", "创业板ETF", "创业科创", new BigDecimal("18"), new BigDecimal("-600"), new BigDecimal("-3.1"), new BigDecimal("-100"))),
                List.of(new TradeLogItem(1L, "2026-12-10", "510300", "ETF", "沪深300ETF", "ADD", "加仓", 500L, 1000L, 1500L, new BigDecimal("4.00"), new BigDecimal("2000"), new BigDecimal("3.95"), new BigDecimal("3.97"), "THS_CSV", "加仓", "2026-12-10 15:05")),
                List.of("下周四 02:00 [美国] 美联储利率决议（命中持仓：黄金ETF）")
        );

        assertTrue(md.contains("+3.00%"));
        assertTrue(md.contains("黄金ETF"));
        assertTrue(md.contains("美联储利率决议"));
        assertFalse(NewsRadarRuleEngine.containsBannedAdviceWord(md), "实盘周报不得包含任何违规投资承诺词");
    }

    @Test
    void selectWeekCurveFindsPreHolidayBaselineAcrossLongHoliday() {
        // 模拟国庆长假：9月30日（节前最后交易日）-> 10月8日（节后首个交易日，周四），本周一为 10月5日
        List<DailySnapshotPoint> curve = List.of(
                new DailySnapshotPoint("2026-09-29", new BigDecimal("100000"), new BigDecimal("90000"), new BigDecimal("10000"),
                        new BigDecimal("90000"), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                        new BigDecimal("0.00"), new BigDecimal("0.00"), new BigDecimal("0.00"), 2, 85),
                new DailySnapshotPoint("2026-09-30", new BigDecimal("101000"), new BigDecimal("91000"), new BigDecimal("10000"),
                        new BigDecimal("90000"), new BigDecimal("1000"), new BigDecimal("1.11"), new BigDecimal("1000"),
                        new BigDecimal("1.00"), new BigDecimal("0.50"), new BigDecimal("0.50"), 2, 85),
                new DailySnapshotPoint("2026-10-08", new BigDecimal("103020"), new BigDecimal("93020"), new BigDecimal("10000"),
                        new BigDecimal("90000"), new BigDecimal("3020"), new BigDecimal("3.36"), new BigDecimal("2020"),
                        new BigDecimal("3.02"), new BigDecimal("1.505"), new BigDecimal("1.515"), 2, 86)
        );
        List<DailySnapshotPoint> week = PortfolioWeeklyReviewService.selectWeekCurve(curve, java.time.LocalDate.of(2026, 10, 5));
        assertEquals(2, week.size());
        assertEquals("2026-09-30", week.get(0).tradeDate());
        assertEquals("2026-10-08", week.get(1).tradeDate());
        assertEquals(new BigDecimal("2.00"), PortfolioWeeklyReviewService.computePeriodDiff(week, true, null));
    }
}

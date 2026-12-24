package com.ai.daily.portfolio;

import com.ai.daily.portfolio.PortfolioDTO.AccountSettingsView;
import com.ai.daily.portfolio.PortfolioDTO.PortfolioOverviewView;
import com.ai.daily.portfolio.PortfolioDTO.ScreenshotOcrCapabilityView;
import com.ai.daily.screener.MarketDataClient;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 个人持仓监控规则引擎、预警触发、再平衡核算与推送文案合规测试。
 */
class PortfolioRulesTest {

    private static final List<String> BANNED_WORDS = List.of(
            "必涨", "稳赚", "保证收益", "目标价", "建议满仓", "立即买入", "推荐股票", "上涨概率", "下跌概率"
    );

    @Test
    void detectsOverweightHighPremiumDrawdownAndComputesRebalance() {
        AccountSettingsView account = new AccountSettingsView(
                "中国银河证券（同花顺）",
                new BigDecimal("5000.00"),
                Map.of("overseas", new BigDecimal("20.00"), "stock_core", new BigDecimal("40.00")),
                new BigDecimal("25.00"),
                new BigDecimal("40.00"),
                new BigDecimal("1.50"),
                new BigDecimal("-12.00"),
                new BigDecimal("25.00"),
                true,
                List.of(),
                "THS_CSV",
                "2026-12-12 15:05",
                null);

        LocalDateTime now = LocalDateTime.of(2026, 12, 12, 15, 15);
        List<PortfolioRepository.HoldingRow> holdings = List.of(
                // 纳指 ETF：高溢价 +3.80%、浮盈 +30%、严重超配
                new PortfolioRepository.HoldingRow(1L, 1L, "ETF:513100", "513100", "ETF", "SH",
                        "纳指ETF", "overseas", 40000, 40000L, new BigDecimal("1.2000"),
                        new BigDecimal("48000.00"), null, "THS_CSV", null, now),
                // 个股：浮亏 -15% 触及复核线
                new PortfolioRepository.HoldingRow(2L, 1L, "STOCK:600519", "600519", "STOCK", "SH",
                        "贵州茅台", "stock_core", 20, 20L, new BigDecimal("1800.0000"),
                        new BigDecimal("36000.00"), null, "THS_CSV", null, now)
        );

        Map<String, PortfolioRules.HoldingLocalContext> contexts = Map.of(
                "513100", new PortfolioRules.HoldingLocalContext(
                        new MarketDataClient.EtfQuote("513100", "纳指ETF", new BigDecimal("1.560"),
                                new BigDecimal("1.20"), null, null, null, null, null,
                                new BigDecimal("1.503"), new BigDecimal("3.80"), "tencent"),
                        new BigDecimal("32.0"), new BigDecimal("88.0"), new BigDecimal("90.0"),
                        new BigDecimal("1.50"), new BigDecimal("1.45"), null, "HIGH_HARVEST", "高位利好·防兑现"),
                "600519", new PortfolioRules.HoldingLocalContext(
                        new MarketDataClient.EtfQuote("600519", "贵州茅台", new BigDecimal("1530.00"),
                                new BigDecimal("-0.80"), null, null, null, null, null, null, null, "tencent"),
                        new BigDecimal("21.0"), new BigDecimal("18.0"), new BigDecimal("20.0"),
                        new BigDecimal("1560.00"), new BigDecimal("1600.00"), "酿酒行业", null, null)
        );

        PortfolioOverviewView view = PortfolioRules.evaluate(
                false, false, account, holdings, contexts, List.of(),
                "腾讯实时行情", "2026-12-12 15:15",
                new ScreenshotOcrCapabilityView(false, false, "TEXT_PASTE_ONLY", "tip"));

        // 513100 市值 62400 + 600519 市值 30600 + 现金 5000 = 98000
        assertThat(view.totalMarketValue()).isEqualByComparingTo("93000.00");
        assertThat(view.totalAssets()).isEqualByComparingTo("98000.00");
        assertThat(view.alerts()).extracting(PortfolioDTO.PortfolioAlertView::category)
                .contains("CONCENTRATION", "PREMIUM", "DRAWDOWN", "PROFIT", "PULSE");
        assertThat(view.alerts().stream().filter(a -> "HIGH".equals(a.severity())).count())
                .isGreaterThanOrEqualTo(3);

        // 健康分受多重风险扣减，应低于 65
        assertThat(view.health().score()).isLessThan(65);

        // 再平衡：海外实际约 63.67% vs 目标 20% -> 应产出负的建议差额（超配）
        var overseasSlice = view.allocations().stream()
                .filter(s -> "overseas".equals(s.groupKey())).findFirst().orElseThrow();
        assertThat(overseasSlice.diffPct().signum()).isPositive();
        assertThat(overseasSlice.suggestedDeltaAmount().signum()).isNegative();

        // Markdown 体检报告与标题不含禁止词
        String md = PortfolioRules.formatHealthReportMarkdown(view, LocalDate.of(2026, 12, 12));
        String title = PortfolioRules.buildPushTitle(view, LocalDate.of(2026, 12, 12));
        for (String banned : BANNED_WORDS) {
            assertThat(md).doesNotContain(banned);
            assertThat(title).doesNotContain(banned);
        }
    }

    @Test
    void demoPortfolioFixtureIsSelfConsistentAndCompliant() {
        PortfolioOverviewView demo = DemoPortfolioFixtures.build(
                LocalDateTime.of(2026, 12, 12, 14, 0),
                new ScreenshotOcrCapabilityView(false, false, "TEXT_PASTE_ONLY", "tip"));

        assertThat(demo.demoMode()).isTrue();
        assertThat(demo.readOnly()).isTrue();
        assertThat(demo.holdings()).hasSize(5);
        assertThat(demo.alerts()).isNotEmpty();
        assertThat(demo.health().score()).isBetween(1, 100);
        String md = PortfolioRules.formatHealthReportMarkdown(demo, LocalDate.of(2026, 12, 12));
        for (String banned : BANNED_WORDS) {
            assertThat(md).doesNotContain(banned);
        }
    }

    @Test
    void detectsSuspectedCodeMismatchInsteadOfFalseDrawdownAlert() {
        AccountSettingsView account = new AccountSettingsView(
                "中国银河证券（同花顺）",
                new BigDecimal("542.87"),
                Map.of(),
                new BigDecimal("25.00"),
                new BigDecimal("40.00"),
                new BigDecimal("1.50"),
                new BigDecimal("-12.00"),
                new BigDecimal("25.00"),
                false,
                List.of(),
                "SCREENSHOT_OCR",
                "2026-12-23 08:51",
                null);

        LocalDateTime now = LocalDateTime.of(2026, 12, 23, 8, 51);
        // 复现真实场景：用户持仓地产ETF（512200，成本 1.071，现价 1.046，市值 1882.80，真实亏 -2.34%），
        // 若被错配成 159707（实时价 0.457），不应误报「浮亏触及复核线 (-57.33%)」，应精准报「疑似同名代码错配」。
        List<PortfolioRepository.HoldingRow> holdings = List.of(
                new PortfolioRepository.HoldingRow(1L, 1L, "ETF:159707", "159707", "ETF", "SZ",
                        "地产ETF", "cycle", 1800, 1800L, new BigDecimal("1.0710"),
                        new BigDecimal("1927.80"), new BigDecimal("1882.80"), "SCREENSHOT_OCR", null, now)
        );
        Map<String, PortfolioRules.HoldingLocalContext> contexts = Map.of(
                "159707", new PortfolioRules.HoldingLocalContext(
                        new MarketDataClient.EtfQuote("159707", "地产ETF华宝", new BigDecimal("0.457"),
                                new BigDecimal("1.56"), null, null, null, null, null, null, null, "tencent"),
                        null, null, null, null, null, null, null, null)
        );

        PortfolioOverviewView view = PortfolioRules.evaluate(
                false, false, account, holdings, contexts, List.of(),
                "腾讯实时行情", "2026-12-23 08:51",
                new ScreenshotOcrCapabilityView(true, false, "VISION_API", "tip"));

        assertThat(view.alerts()).extracting(PortfolioDTO.PortfolioAlertView::category)
                .contains("CODE_MISMATCH")
                .doesNotContain("DRAWDOWN");
        var mismatch = view.alerts().stream()
                .filter(a -> "CODE_MISMATCH".equals(a.category())).findFirst().orElseThrow();
        assertThat(mismatch.title()).contains("疑似同名代码错配");
        assertThat(mismatch.detail()).contains("1.046").contains("0.457").contains("-2.33%");
        assertThat(view.holdings().get(0).diagnosis().riskTags())
                .contains("疑似代码错配")
                .doesNotContain("触及浮亏复核");

        String md = PortfolioRules.formatHealthReportMarkdown(view, LocalDate.of(2026, 12, 23));
        for (String banned : BANNED_WORDS) {
            assertThat(md).doesNotContain(banned);
        }
    }

    @Test
    void differentiatesBroadVsNarrowDrawdownHintsAndEscalatesCriticalCashLowAlert() {
        AccountSettingsView account = new AccountSettingsView(
                "中国银河证券（同花顺）",
                new BigDecimal("542.87"),
                Map.of(),
                new BigDecimal("25.00"),
                new BigDecimal("40.00"),
                new BigDecimal("1.50"),
                new BigDecimal("-12.00"),
                new BigDecimal("25.00"),
                false,
                List.of(),
                "SCREENSHOT_OCR",
                "2026-12-23 15:00",
                null);
        LocalDateTime now = LocalDateTime.of(2026, 12, 23, 15, 0);
        // 构造 6 只持仓，总市值约 36,000，现金 542.87 -> 仓位 98.5% -> 应触发 HIGH 级现金弹药预警
        List<PortfolioRepository.HoldingRow> holdings = List.of(
                new PortfolioRepository.HoldingRow(1L, 1L, "ETF:159915", "159915", "ETF", "SZ",
                        "创业板ETF易方达", "chinext", 2200, 2200L, new BigDecimal("2.507"),
                        new BigDecimal("5515.40"), null, "SCREENSHOT_OCR", null, now),
                new PortfolioRepository.HoldingRow(2L, 1L, "ETF:588170", "588170", "ETF", "SH",
                        "科创半导体ETF华夏", "technology", 2400, 2400L, new BigDecimal("0.813"),
                        new BigDecimal("1951.20"), null, "SCREENSHOT_OCR", null, now),
                new PortfolioRepository.HoldingRow(3L, 1L, "ETF:510300", "510300", "ETF", "SH",
                        "沪深300ETF", "csi300", 2000, 2000L, new BigDecimal("4.080"),
                        new BigDecimal("8160.00"), null, "SCREENSHOT_OCR", null, now),
                new PortfolioRepository.HoldingRow(4L, 1L, "ETF:513050", "513050", "ETF", "SH",
                        "中概互联", "overseas", 8000, 8000L, new BigDecimal("0.912"),
                        new BigDecimal("7296.00"), null, "SCREENSHOT_OCR", null, now),
                new PortfolioRepository.HoldingRow(5L, 1L, "ETF:513180", "513180", "ETF", "SH",
                        "恒生科技", "overseas", 15000, 15000L, new BigDecimal("0.468"),
                        new BigDecimal("7020.00"), null, "SCREENSHOT_OCR", null, now),
                new PortfolioRepository.HoldingRow(6L, 1L, "ETF:159865", "159865", "ETF", "SZ",
                        "养殖ETF", "consumer", 12000, 12000L, new BigDecimal("0.526"),
                        new BigDecimal("6312.00"), null, "SCREENSHOT_OCR", null, now)
        );
        Map<String, PortfolioRules.HoldingLocalContext> contexts = Map.of(
                // 宽基低位 + 均线承压（浮亏约 -8.2%）
                "159915", new PortfolioRules.HoldingLocalContext(
                        new MarketDataClient.EtfQuote("159915", "创业板ETF易方达", new BigDecimal("2.300"),
                                new BigDecimal("-2.48"), null, null, null, null, null, null, null, "tencent"),
                        new BigDecimal("26.5"), new BigDecimal("8.0"), new BigDecimal("5.0"),
                        new BigDecimal("2.45"), new BigDecimal("2.60"), null, null, null),
                // 窄基主题低位 + 均线承压（浮亏约 -7.3%）
                "588170", new PortfolioRules.HoldingLocalContext(
                        new MarketDataClient.EtfQuote("588170", "科创半导体ETF华夏", new BigDecimal("0.754"),
                                new BigDecimal("-3.18"), null, null, null, null, null, null, null, "tencent"),
                        new BigDecimal("42.0"), new BigDecimal("22.0"), new BigDecimal("18.0"),
                        new BigDecimal("0.79"), new BigDecimal("0.83"), null, null, null)
        );

        PortfolioOverviewView view = PortfolioRules.evaluate(
                false, false, account, holdings, contexts, List.of(),
                "腾讯实时行情", "2026-12-23 15:00",
                new ScreenshotOcrCapabilityView(false, false, "TEXT_PASTE_ONLY", "tip"));

        var cashAlert = view.alerts().stream()
                .filter(a -> "CASH_LOW".equals(a.id())).findFirst().orElseThrow();
        assertThat(cashAlert.severity()).isEqualTo("HIGH");
        assertThat(cashAlert.detail()).contains("2,000").contains("0 次");

        var broad = view.holdings().stream().filter(h -> "159915".equals(h.rawCode())).findFirst().orElseThrow();
        var narrow = view.holdings().stream().filter(h -> "588170".equals(h.rawCode())).findFirst().orElseThrow();
        assertThat(broad.diagnosis().observationHint()).contains("拉大分批观察间距");
        assertThat(narrow.diagnosis().riskTags()).contains("窄基均线承压");
        assertThat(narrow.diagnosis().observationHint()).contains("站回 MA20");
    }
}

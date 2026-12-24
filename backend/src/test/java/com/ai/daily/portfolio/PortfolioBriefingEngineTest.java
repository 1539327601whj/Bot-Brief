package com.ai.daily.portfolio;

import com.ai.daily.portfolio.PortfolioBriefingDTO.BriefingEventItem;
import com.ai.daily.portfolio.PortfolioBriefingDTO.EtfOpportunityPick;
import com.ai.daily.portfolio.PortfolioBriefingDTO.HoldingBriefingImpact;
import com.ai.daily.portfolio.PortfolioDTO.PortfolioOverviewView;
import com.ai.daily.portfolio.PortfolioDTO.ScreenshotOcrCapabilityView;
import com.ai.daily.screener.IndexFundPool;
import com.ai.daily.screener.MarketPulseDTO;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 持仓三时段新闻政策研判与未持有优质 ETF 精选引擎单元测试（ADR-025）。
 */
class PortfolioBriefingEngineTest {

    private static final List<String> BANNED_WORDS = List.of(
            "必涨", "稳赚", "保证收益", "目标价", "建议满仓", "立即买入", "推荐股票", "上涨概率", "下跌概率"
    );

    @Test
    void mapsNewsPolicyAndGlobalMovesToHoldingsAndPicksUnheldComplementEtfs() {
        PortfolioOverviewView demo = DemoPortfolioFixtures.build(
                LocalDateTime.of(2026, 12, 12, 8, 40),
                new ScreenshotOcrCapabilityView(true, false, "VISION_API", "tip"));

        List<BriefingEventItem> events = List.of(
                new BriefingEventItem("E1", "央行宣布下调存款准备金率0.25个百分点，释放长期流动性",
                        "新浪7x24", "2026-12-12 08:10", MarketPulseDTO.TIER_L1, "L1 政策重磅",
                        "POSITIVE", "偏利好", List.of(), List.of(), "https://finance.sina.com.cn"),
                new BriefingEventItem("E2", "国际现货黄金隔夜承压回落，COMEX 黄金下跌 1.9%",
                        "全球外盘行情", "2026-12-12 08:00", "GLOBAL", "隔夜/外盘风向",
                        "NEGATIVE", "偏利空", List.of(), List.of(), null)
        );

        // 构造候选 ETF：1 只已持有（应排除）、1 只高溢价（应排除）、2 只未持有优质候选
        IndexFundPool.Fund heldFund = new IndexFundPool.Fund(
                "SH000300", "沪深300", "broad", "csindex", "CSI_PE_TTM_ROLLING_10Y",
                "000300", null, "510300", 1, "沪深300ETF", "full");
        IndexFundPool.Fund highPremFund = new IndexFundPool.Fund(
                "NDX", "纳斯达克100", "overseas", "danjuan", "DANJUAN_PE_TTM_PROVIDER",
                null, "NDX", "159941", 0, "纳指ETF广发", "full");
        IndexFundPool.Fund divFund = new IndexFundPool.Fund(
                "CSIH30269", "中证红利低波", "strategy", "csindex", "CSI_PE_TTM_ROLLING_10Y",
                "H30269", null, "512890", 1, "红利低波ETF", "full");
        IndexFundPool.Fund semiFund = new IndexFundPool.Fund(
                "CSIH30184", "中证全指半导体", "sector", "csindex", "CSI_PE_TTM_ROLLING_10Y",
                "H30184", null, "512480", 1, "半导体ETF", "full");

        List<PortfolioBriefingEngine.EtfCandidateFacts> candidates = List.of(
                new PortfolioBriefingEngine.EtfCandidateFacts(
                        heldFund, "csi300", new BigDecimal("4.12"), new BigDecimal("0.68"),
                        new BigDecimal("0.05"), new BigDecimal("12.0"), new BigDecimal("25.0"),
                        new BigDecimal("28.0"), "UP", "BULLISH", "已持有应排除"),
                new PortfolioBriefingEngine.EtfCandidateFacts(
                        highPremFund, "overseas", new BigDecimal("1.20"), new BigDecimal("1.50"),
                        new BigDecimal("3.20"), new BigDecimal("30.0"), new BigDecimal("20.0"),
                        new BigDecimal("25.0"), "UP", "BULLISH", "高溢价应排除"),
                new PortfolioBriefingEngine.EtfCandidateFacts(
                        divFund, "dividend", new BigDecimal("1.08"), new BigDecimal("0.45"),
                        new BigDecimal("0.08"), new BigDecimal("6.8"), new BigDecimal("18.0"),
                        new BigDecimal("22.0"), "SIDEWAYS", null, null),
                new PortfolioBriefingEngine.EtfCandidateFacts(
                        semiFund, "technology", new BigDecimal("0.98"), new BigDecimal("1.85"),
                        new BigDecimal("0.12"), new BigDecimal("45.0"), new BigDecimal("52.0"),
                        new BigDecimal("48.0"), "UP", "BULLISH", "国产算力芯片订单超预期")
        );

        PortfolioBriefingEngine.ComputedBriefing res = PortfolioBriefingEngine.compute(
                PortfolioBriefingDTO.SESSION_PRE_MARKET, demo, null, events, candidates);

        // 1. 央行降准 L1 应命中沪深300/红利等权益持仓
        assertThat(res.bullishCount()).isGreaterThanOrEqualTo(2);
        HoldingBriefingImpact nasdaq = res.holdingImpacts().stream()
                .filter(i -> "513100".equals(i.rawCode())).findFirst().orElseThrow();
        // 演示组合里 513100 实时溢价 +3.74% -> 短线必须给「高溢价防回撤」
        assertThat(nasdaq.shortTermStance()).isEqualTo("高溢价防回撤");

        // 2. 推荐 ETF 必须排除已持有的 510300 与高溢价的 159941，选出 512890(长线) 与 512480(短线)
        assertThat(res.etfPicks()).extracting(EtfOpportunityPick::code)
                .doesNotContain("510300", "159941")
                .contains("512890", "512480");

        // 3. 规则版总结与推送文案零禁止词
        String md = PortfolioBriefingEngine.buildRuleSummaryMarkdown(
                PortfolioBriefingDTO.SESSION_PRE_MARKET, LocalDate.of(2026, 12, 12), demo, res);
        var view = PortfolioBriefingEngine.toView(
                1L, LocalDate.of(2026, 12, 12), PortfolioBriefingDTO.SESSION_PRE_MARKET,
                res, md, false, false, LocalDateTime.of(2026, 12, 12, 8, 40), List.of());
        String pushTitle = PortfolioBriefingEngine.buildPushTitle(view);
        String pushMd = PortfolioBriefingEngine.formatPushMarkdown(view);
        for (String banned : BANNED_WORDS) {
            assertThat(md).doesNotContain(banned);
            assertThat(pushTitle).doesNotContain(banned);
            assertThat(pushMd).doesNotContain(banned);
        }
    }

    @Test
    void foreignCentralBankNewsNeverPollutesAllHoldingsEvenIfTaggedL1() {
        PortfolioOverviewView demo = DemoPortfolioFixtures.build(
                LocalDateTime.of(2026, 12, 23, 15, 30),
                new ScreenshotOcrCapabilityView(true, false, "VISION_API", "tip"));

        // 模拟历史缓存或外部源带 L1 标签的泰国央行新闻，以及带残留映射的同条新闻
        List<BriefingEventItem> events = List.of(
                new BriefingEventItem("THAI-1", "泰国央行维持基准利率不变 上调2027年经济增长预期",
                        "新浪7x24", "2026-12-23 15:00", MarketPulseDTO.TIER_L1, "L1 硬核·真金白银",
                        "POSITIVE", "偏利好", List.of(), List.of(), null),
                new BriefingEventItem("THAI-2", "泰国央行公布最新货币政策利率决议",
                        "实时资讯", "2026-12-23 15:05", MarketPulseDTO.TIER_L1, "L1 重磅政策",
                        "POSITIVE", "偏利好", List.of("510300"), List.of("沪深300ETF(利好)"), null)
        );

        PortfolioBriefingEngine.ComputedBriefing res = PortfolioBriefingEngine.compute(
                PortfolioBriefingDTO.SESSION_POST_MARKET, demo, null, events, List.of());

        assertThat(res.bullishCount()).isZero();
        assertThat(res.mixedCount()).isZero();
        assertThat(res.holdingImpacts()).allSatisfy(imp -> {
            assertThat(imp.impactKey()).isEqualTo("NEUTRAL");
            assertThat(imp.matchedHeadlines()).isEmpty();
        });
    }
}

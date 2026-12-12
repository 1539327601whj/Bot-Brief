package com.ai.daily.portfolio;

import com.ai.daily.portfolio.PortfolioDTO.CorrelationPairView;
import com.ai.daily.portfolio.PortfolioDTO.PortfolioOverviewView;
import com.ai.daily.portfolio.PortfolioDTO.ScreenshotOcrCapabilityView;
import com.ai.daily.portfolio.PortfolioDTO.StyleExposureView;
import com.ai.daily.screener.PricePositionCalculator;
import com.ai.daily.warehouse.InstrumentCode;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证细分行业归类、攻守风格暴露、60 日收益率相关性矩阵及深度诊断文案合规性。
 */
class PortfolioDeepDiagnosisTest {

    private static final List<String> BANNED_WORDS = List.of(
            "必涨", "稳赚", "保证收益", "目标价", "建议满仓", "立即买入", "推荐股票", "上涨概率", "下跌概率"
    );

    @Test
    void fineGrainedAssetGroupClassificationMatchesRealWorldSectorEtfs() {
        assertThat(TonghuashunHoldingsParser.inferAssetGroup(InstrumentCode.ETF, "159915", "创业板")).isEqualTo("chinext");
        assertThat(TonghuashunHoldingsParser.inferAssetGroup(InstrumentCode.ETF, "159865", "养殖ETF")).isEqualTo("consumer");
        assertThat(TonghuashunHoldingsParser.inferAssetGroup(InstrumentCode.ETF, "159928", "消费ETF")).isEqualTo("consumer");
        assertThat(TonghuashunHoldingsParser.inferAssetGroup(InstrumentCode.ETF, "513050", "中概互联")).isEqualTo("overseas");
        assertThat(TonghuashunHoldingsParser.inferAssetGroup(InstrumentCode.ETF, "513180", "恒生科技")).isEqualTo("overseas");
        assertThat(TonghuashunHoldingsParser.inferAssetGroup(InstrumentCode.ETF, "518880", "黄金ETF")).isEqualTo("gold");
        assertThat(TonghuashunHoldingsParser.inferAssetGroup(InstrumentCode.ETF, "512200", "地产ETF")).isEqualTo("cycle");
        assertThat(TonghuashunHoldingsParser.inferAssetGroup(InstrumentCode.ETF, "588170", "科创半导")).isEqualTo("technology");
        assertThat(TonghuashunHoldingsParser.inferAssetGroup(InstrumentCode.ETF, "159206", "卫星ETF")).isEqualTo("manufacturing");
        assertThat(TonghuashunHoldingsParser.inferAssetGroup(InstrumentCode.ETF, "510300", "沪深300ETF")).isEqualTo("csi300");
        assertThat(TonghuashunHoldingsParser.inferAssetGroup(InstrumentCode.ETF, "510880", "红利ETF")).isEqualTo("dividend");
        assertThat(TonghuashunHoldingsParser.inferAssetGroup(InstrumentCode.STOCK, "600519", "贵州茅台")).isEqualTo("stock_core");
    }

    @Test
    void computesSixtyDayCorrelationMatrixStyleExposureAndCompliantFallbackReport() {
        PortfolioOverviewView demo = DemoPortfolioFixtures.build(
                LocalDateTime.of(2026, 12, 12, 17, 50),
                new ScreenshotOcrCapabilityView(true, false, "VISION_API", "tip"));

        StyleExposureView style = PortfolioDeepDiagnosis.computeStyleExposure(demo);
        BigDecimal sum = style.growthPct().add(style.balancedPct()).add(style.defensePct());
        assertThat(sum).isEqualByComparingTo("100.0");
        assertThat(style.styleLabel()).isNotBlank();

        // 构造 45 根对齐日线：510300 与 510880 高度正相关，518880 反向波动
        List<PricePositionCalculator.Bar> barsA = new ArrayList<>();
        List<PricePositionCalculator.Bar> barsB = new ArrayList<>();
        List<PricePositionCalculator.Bar> barsC = new ArrayList<>();
        LocalDate start = LocalDate.of(2026, 10, 1);
        double pa = 4.0, pb = 3.0, pc = 6.0;
        for (int i = 0; i < 45; i++) {
            double wave = Math.sin(i * 0.45) * 0.02 + (i % 3 == 0 ? 0.008 : -0.004);
            pa *= (1.0 + wave);
            pb *= (1.0 + wave * 0.92 + 0.0005);
            pc *= (1.0 - wave * 0.8);
            LocalDate d = start.plusDays(i);
            barsA.add(new PricePositionCalculator.Bar(d, BigDecimal.valueOf(pa)));
            barsB.add(new PricePositionCalculator.Bar(d, BigDecimal.valueOf(pb)));
            barsC.add(new PricePositionCalculator.Bar(d, BigDecimal.valueOf(pc)));
        }

        PortfolioDeepDiagnosis.CorrelationMatrixResult res = PortfolioDeepDiagnosis.computeCorrelations(
                demo.holdings(),
                Map.of("510300", barsA, "510880", barsB, "518880", barsC),
                60);

        assertThat(res.codes()).hasSize(5);
        assertThat(res.matrix().get(0).get(0)).isEqualByComparingTo("1.00");
        assertThat(res.pairs()).isNotEmpty();
        CorrelationPairView top = res.pairs().get(0);
        assertThat(top.riskLevel()).isEqualTo("HIGH");
        assertThat(top.correlation()).isGreaterThanOrEqualTo(new BigDecimal("0.95"));

        String fallbackMd = PortfolioDeepDiagnosis.buildRuleFallbackMarkdown(demo, style, res.pairs());
        String userPrompt = PortfolioDeepDiagnosis.buildAiUserFactsPrompt(demo, style, res.pairs());
        assertThat(fallbackMd).contains("一、组合底色与风格画像").contains("二、隐性集中度与 60 日相关性体检");
        assertThat(userPrompt).contains("510300").contains("风格暴露");
        for (String banned : BANNED_WORDS) {
            assertThat(fallbackMd).doesNotContain(banned);
        }
    }
}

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

    @Test
    void correlationMatrixIncludesFifteenHoldingsWithoutTruncatingAtTwelve() {
        List<PortfolioDTO.HoldingView> holdings = new ArrayList<>();
        Map<String, List<PricePositionCalculator.Bar>> series = new java.util.LinkedHashMap<>();
        LocalDate start = LocalDate.of(2026, 9, 1);

        for (int idx = 1; idx <= 15; idx++) {
            String code = String.format("51%04d", idx);
            String name = "测试ETF" + idx;
            holdings.add(new PortfolioDTO.HoldingView(
                    (long) idx, "ETF:" + code, code, "ETF", "SH", name, "technology", "科技/半导体",
                    1000L, 1000L, BigDecimal.ONE, new BigDecimal("1000"), BigDecimal.ONE, BigDecimal.ONE,
                    BigDecimal.ZERO, null, null, BigDecimal.valueOf(2000 - idx * 50L),
                    BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, new BigDecimal("6.5"),
                    "MANUAL", null, null, null));

            List<PricePositionCalculator.Bar> bars = new ArrayList<>();
            double p = 1.0;
            for (int d = 0; d < 40; d++) {
                // 让第 14 和第 15 只高度同向波动，验证尾部持仓不再被 12 上限静默砍掉
                double wave = (idx == 14 || idx == 15)
                        ? Math.sin(d * 0.4) * 0.025 + (d % 2 == 0 ? 0.006 : -0.003)
                        : Math.cos((d + idx * 3) * 0.5) * 0.015;
                p *= (1.0 + wave);
                bars.add(new PricePositionCalculator.Bar(start.plusDays(d), BigDecimal.valueOf(p)));
            }
            series.put(code, bars);
        }

        PortfolioDeepDiagnosis.CorrelationMatrixResult res =
                PortfolioDeepDiagnosis.computeCorrelations(holdings, series, 60);
        assertThat(res.codes()).hasSize(15);
        assertThat(res.matrix()).hasSize(15);
        assertThat(res.pairs()).anySatisfy(pair -> {
            assertThat(pair.codeA()).isEqualTo("510014");
            assertThat(pair.codeB()).isEqualTo("510015");
            assertThat(pair.riskLevel()).isEqualTo("HIGH");
        });
    }

    @Test
    void freshestLocalBarSelectionOverridesStaleWarehouseWithPersistedMarketQuotes() {
        // 模拟 md_price_daily 停更在 2026-10-21（共 120 根），market_quotes_kline_daily 更新到 2026-12-23（共 160 根）
        List<com.ai.daily.warehouse.WarehouseRows.PriceBar> staleWarehouse = new ArrayList<>();
        LocalDate oldStart = LocalDate.of(2026, 5, 1);
        for (int i = 0; i < 120; i++) {
            LocalDate d = oldStart.plusDays(i);
            staleWarehouse.add(new com.ai.daily.warehouse.WarehouseRows.PriceBar(
                    "ETF:159915", d, "QFQ", BigDecimal.valueOf(2.8), BigDecimal.valueOf(2.9),
                    BigDecimal.valueOf(2.7), BigDecimal.valueOf(2.8), null, null, null, null,
                    "eastmoney-kline", LocalDateTime.now()));
        }
        List<com.ai.daily.warehouse.WarehouseRows.PriceBar> freshPersisted = new ArrayList<>();
        LocalDate newStart = LocalDate.of(2026, 7, 16);
        for (int i = 0; i < 160; i++) {
            LocalDate d = newStart.plusDays(i);
            freshPersisted.add(new com.ai.daily.warehouse.WarehouseRows.PriceBar(
                    "ETF:159915", d, "QFQ", BigDecimal.valueOf(2.2), BigDecimal.valueOf(2.3),
                    BigDecimal.valueOf(2.1), BigDecimal.valueOf(2.25), null, null, null, null,
                    "tencent-qfq-kline", LocalDateTime.now()));
        }

        List<com.ai.daily.warehouse.WarehouseRows.PriceBar> chosen =
                PortfolioService.pickBestSingleSourceBars(staleWarehouse, List.of(), freshPersisted);
        assertThat(chosen).hasSize(160);
        assertThat(chosen.get(chosen.size() - 1).source()).isEqualTo("tencent-qfq-kline");
        assertThat(chosen.get(chosen.size() - 1).tradeDate()).isEqualTo(newStart.plusDays(159));
    }
}

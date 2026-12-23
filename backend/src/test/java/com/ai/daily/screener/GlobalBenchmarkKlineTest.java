package com.ai.daily.screener;

import com.ai.daily.screener.GlobalBenchmarkKlineDTO.GlobalBenchmarkKlineView;
import com.ai.daily.screener.GlobalBenchmarkKlineRepository.DailyBarRow;
import com.ai.daily.screener.MarketPulseDTO.GlobalBenchmarkCard;
import com.ai.daily.screener.MarketPulseRuleEngine.GlobalSpec;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 全球跨市场 12 项风向指标日 K 解析器（含 OHLC 清洗）与多周期分位/均线诊断纯函数单测。
 */
class GlobalBenchmarkKlineTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 23, 10, 0);

    @Test
    void parsesSinaUsDailyJsonAndComputesPctChange() {
        String body = "/* comment */\nvar x=([{\"d\":\"2026-12-21\",\"o\":\"5400.00\",\"h\":\"5450.00\",\"l\":\"5380.00\",\"c\":\"5420.00\",\"v\":\"123456\"},"
                + "{\"d\":\"2026-12-22\",\"o\":\"5430.00\",\"h\":\"5500.00\",\"l\":\"5410.00\",\"c\":\"5474.20\",\"v\":\"234567\"}]);";
        List<DailyBarRow> rows = GlobalBenchmarkKlineClient.parseSinaUsDailyJson("usHXC", body, "sina-us-kline", NOW);
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0).tradeDate()).isEqualTo(LocalDate.of(2026, 12, 21));
        assertThat(rows.get(0).pctChange()).isNull();
        assertThat(rows.get(1).closePrice()).isEqualByComparingTo("5474.20");
        assertThat(rows.get(1).pctChange()).isEqualByComparingTo("1.0000");
    }

    @Test
    void parsesSinaFuturesAndSanitizesOhlcEnvelope() {
        // 模拟新浪日经期指偶发的 open > high 脏数据，验证 sanitizeBar 强制包络 high >= max(o,c) 且 low <= min(o,c)
        String body = "var x=([{\"date\":\"2026-12-22\",\"open\":\"39500.0\",\"high\":\"39400.0\",\"low\":\"39600.0\",\"close\":\"39450.0\",\"volume\":\"12000\"}]);";
        List<DailyBarRow> rows = GlobalBenchmarkKlineClient.parseSinaFuturesDailyJson("znb_NKY", body, "sina-nk-futures-kline", NOW);
        assertThat(rows).hasSize(1);
        DailyBarRow r = rows.get(0);
        assertThat(r.highPrice()).isEqualByComparingTo("39600.0");
        assertThat(r.lowPrice()).isEqualByComparingTo("39400.0");
    }

    @Test
    void parsesSinaForexFieldOrderCorrectly() {
        // 新浪外汇顺序：date, open, low, high, close
        String body = "var x=(\"2026-12-21,6.7100,6.7010,6.7180,6.7090|2026-12-22,6.7090,6.7050,6.7160,6.7110\");";
        List<DailyBarRow> rows = GlobalBenchmarkKlineClient.parseSinaForexDaily("fx_susdcnh", body, "sina-forex-kline", NOW);
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0).openPrice()).isEqualByComparingTo("6.7100");
        assertThat(rows.get(0).lowPrice()).isEqualByComparingTo("6.7010");
        assertThat(rows.get(0).highPrice()).isEqualByComparingTo("6.7180");
        assertThat(rows.get(0).closePrice()).isEqualByComparingTo("6.7090");
        assertThat(rows.get(1).pctChange()).isNotNull();
    }

    @Test
    void parsesTencentAndEastmoneyDailyFormats() {
        String tcBody = "{\"code\":0,\"data\":{\"hkHSTECH\":{\"qfqday\":[[\"2026-12-21\",\"3550\",\"3580\",\"3600\",\"3530\",\"99999\"],"
                + "[\"2026-12-22\",\"3585\",\"3610\",\"3620\",\"3570\",\"88888\"]]}}}";
        List<GlobalBenchmarkKlineClient.RawBar> tcBars = GlobalBenchmarkKlineClient.parseTencentDailyJson(tcBody, "hkHSTECH");
        assertThat(tcBars).hasSize(2);
        assertThat(tcBars.get(0).close()).isEqualByComparingTo("3580");
        assertThat(tcBars.get(0).high()).isEqualByComparingTo("3600");
        assertThat(tcBars.get(0).low()).isEqualByComparingTo("3530");

        String emBody = "{\"data\":{\"klines\":[\"2026-12-21,60200,60500,60600,60100,500000\",\"2026-12-22,60550,60800,60900,60400,520000\"]}}";
        List<DailyBarRow> emRows = GlobalBenchmarkKlineClient.parseEastmoneyDailyJson("znb_NKY", emBody, "eastmoney-global-kline", NOW);
        assertThat(emRows).hasSize(2);
        assertThat(emRows.get(1).closePrice()).isEqualByComparingTo("60800");
        assertThat(emRows.get(1).pctChange()).isNotNull();
    }

    @Test
    void buildsFullHistoryDiagnosisWithMultiHorizonPercentilesMaAndLiveOverlay() {
        // 构造 1400 根持续抬升后温和回撤的日 K，覆盖 1Y / 3Y / 5Y / 全历史与 MA60
        List<DailyBarRow> asc = new ArrayList<>();
        LocalDate start = LocalDate.of(2021, 1, 4);
        for (int i = 0; i < 1400; i++) {
            double c = 100.0 + i * 0.1; // 100.0 -> 239.9
            BigDecimal close = BigDecimal.valueOf(c);
            asc.add(new DailyBarRow(
                    "gb_sox",
                    start.plusDays(i),
                    close.subtract(BigDecimal.ONE),
                    close.add(BigDecimal.valueOf(2)),
                    close.subtract(BigDecimal.valueOf(2)),
                    close,
                    BigDecimal.valueOf(100000),
                    BigDecimal.valueOf(0.25),
                    "sina-us-kline",
                    NOW));
        }

        GlobalSpec spec = MarketPulseRuleEngine.GLOBAL_BENCHMARKS.stream()
                .filter(s -> s.symbol().equals("gb_sox"))
                .findFirst()
                .orElseThrow();

        GlobalBenchmarkCard live = new GlobalBenchmarkCard(
                "gb_sox", "费城半导体", "全球芯片",
                new BigDecimal("242.50"), new BigDecimal("1.08"), "2026-12-23 05:00");

        GlobalBenchmarkKlineView view1y = GlobalBenchmarkKlineRules.buildView(spec, "1y", asc, live, false);
        assertThat(view1y.bars()).hasSize(252);
        assertThat(view1y.totalStoredBars()).isEqualTo(1400);
        // 裁剪后第一根也必须携带完整 MA60（证明是在全序列上先算均线再截窗）
        assertThat(view1y.bars().get(0).ma60()).isNotNull();
        assertThat(view1y.latestPrice()).isEqualByComparingTo("242.50");
        assertThat(view1y.diagnosis().positionKey()).isEqualTo("HIGH");
        assertThat(view1y.diagnosis().trendKey()).isEqualTo("UP");
        assertThat(view1y.diagnosis().percentile1Y()).isEqualByComparingTo("100.0");
        assertThat(view1y.diagnosis().percentile3Y()).isEqualByComparingTo("100.0");
        assertThat(view1y.diagnosis().percentile5Y()).isEqualByComparingTo("100.0");
        assertThat(view1y.diagnosis().percentileAll()).isEqualByComparingTo("100.0");
        assertThat(view1y.diagnosis().inverseChinaRisk()).isFalse();
        assertThat(view1y.relatedEtfs()).isNotEmpty();

        GlobalBenchmarkKlineView viewAll = GlobalBenchmarkKlineRules.buildView(spec, "all", asc, null, false);
        assertThat(viewAll.bars()).hasSize(1400);
        assertThat(viewAll.bars().get(0).ma5()).isNull();
        assertThat(viewAll.bars().get(59).ma60()).isNotNull();
    }

    @Test
    void marksInverseChinaRiskForCnhAndDxyAndContainsZeroBannedWords() {
        List<String> banned = List.of("必涨", "稳赚", "保证收益", "目标价", "建议满仓", "立即买入",
                "推荐股票", "上涨概率", "下跌概率", "保本", "翻倍", "梭哈", "加杠杆", "无脑买");

        for (GlobalSpec spec : MarketPulseRuleEngine.GLOBAL_BENCHMARKS) {
            List<DailyBarRow> rows = new ArrayList<>();
            LocalDate start = LocalDate.of(2025, 1, 1);
            for (int i = 0; i < 300; i++) {
                BigDecimal close = BigDecimal.valueOf(100.0 - i * 0.1);
                rows.add(new DailyBarRow(spec.symbol(), start.plusDays(i), close, close, close, close, null, BigDecimal.ZERO, "test", NOW));
            }
            GlobalBenchmarkKlineView view = GlobalBenchmarkKlineRules.buildView(spec, "1y", rows, null, false);
            boolean expectedInverse = spec.symbol().equals("fx_susdcnh") || spec.symbol().equals("DINIW");
            assertThat(view.diagnosis().inverseChinaRisk()).isEqualTo(expectedInverse);
            assertThat(view.relatedEtfs()).isNotEmpty();

            String allText = view.diagnosis().summary() + view.diagnosis().directionNote() + view.disclaimer();
            for (String w : banned) {
                assertThat(allText).doesNotContain(w);
            }
        }
    }
}

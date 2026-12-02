package com.ai.daily.screener;

import com.ai.daily.warehouse.WarehouseRows;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class StockProspectRulesTest {

    private static final List<String> BANNED_WORDS = List.of(
            "买入", "卖出", "加仓", "减仓", "建议持仓", "目标价", "必涨", "建议关注", "适合入手", "可以建仓");

    @Test
    void strongUndervaluedGrowthWithWarehouseDataGetsStrongProspect() {
        StockRow row = stock("300750", "14.5", "18.0", "22.0", "18.5", "34.0", "2.1");
        PricePosition pos = position("12.5", "10.8", "24.0", true);
        EtfResearch.StockWarehouseData wh = new EtfResearch.StockWarehouseData(
                List.of(
                        annual("300750", LocalDate.of(2025, 12, 31), "1800", "260", "310", "50", "1000", "180", "900", "450"),
                        annual("300750", LocalDate.of(2022, 12, 31), "1100", "140", "150", "40", "700", "120", "600", "350")
                ),
                valuations("300750", 260, new BigDecimal("14.5"))
        );

        StockProspectRules.StockProspect p =
                StockProspectRules.assess(row, ScreeningRules.Bucket.GROWTH, pos, wh);

        assertThat(p.verdict()).isEqualTo("STRONG_PROSPECT");
        assertThat(p.sunsetRisk()).isFalse();
        assertThat(p.longTermTag()).isEqualTo("UP");
        assertThat(p.warehouseFinancialHit()).isTrue();
        assertThat(p.warehouseValuationHit()).isTrue();
        assertThat(p.revenueCagr3y()).isNotNull().isGreaterThan(new BigDecimal("15"));
        assertThat(p.profitCagr3y()).isNotNull().isGreaterThan(new BigDecimal("20"));
        assertThat(p.peg()).isNotNull().isLessThan(BigDecimal.ONE);
        assertThat(p.pegBasis()).isEqualTo("3年净利复合增速");
        assertThat(p.pePercentile()).isNotNull().isLessThan(new BigDecimal("25"));
        assertThat(p.ocfToNetProfit()).isEqualByComparingTo("1.19");
        assertThat(p.goodwillRatio()).isEqualByComparingTo("5.0");
        assertThat(p.receivableRatio()).isEqualByComparingTo("10.0");
        assertThat(p.currentRatio()).isEqualByComparingTo("2.00");
        assertThat(p.score()).isNotNull().isGreaterThanOrEqualTo(new BigDecimal("68"));
        assertNoBannedWords(p);
    }

    @Test
    void sustainedThreeYearFinancialContractionFlagsSunsetRisk() {
        StockRow row = stock("600100", "10.0", "5.0", "6.0", "12.0", "25.0", "3.2");
        PricePosition pos = position("2.0", "1.0", "30.0", true);
        EtfResearch.StockWarehouseData wh = new EtfResearch.StockWarehouseData(
                List.of(
                        annual("600100", LocalDate.of(2025, 12, 31), "800", "70", "80", "30", "1000", "100", "500", "300"),
                        annual("600100", LocalDate.of(2022, 12, 31), "1200", "150", "160", "30", "1000", "120", "600", "300")
                ),
                List.of()
        );

        StockProspectRules.StockProspect p =
                StockProspectRules.assess(row, ScreeningRules.Bucket.STEADY, pos, wh);

        assertThat(p.sunsetRisk()).isTrue();
        assertThat(p.verdict()).isEqualTo("WATCH_RISK");
        assertThat(p.longTermTag()).isEqualTo("FLAT_OR_DOWN");
        assertThat(p.revenueCagr3y()).isNegative();
        assertThat(p.profitCagr3y()).isNegative();
        assertThat(p.warnings()).anyMatch(w -> w.contains("多期基本面持续收缩"));
        assertNoBannedWords(p);
    }

    @Test
    void multiYearNegativePriceCagrFlagsSunsetRisk() {
        StockRow row = stock("600200", "9.0", "4.0", "5.0", "11.0", "28.0", "4.0");
        PricePosition pos = position("-6.5", "-2.1", "58.0", false);

        StockProspectRules.StockProspect p =
                StockProspectRules.assess(row, ScreeningRules.Bucket.STEADY, pos, null);

        assertThat(p.sunsetRisk()).isTrue();
        assertThat(p.verdict()).isEqualTo("WATCH_RISK");
        assertThat(p.longTermTag()).isEqualTo("FLAT_OR_DOWN");
        assertThat(p.warnings()).anyMatch(w -> w.contains("长期股价走弱"));
        assertNoBannedWords(p);
    }

    @Test
    void negativeCashFlowAndHighGoodwillTriggerWatchRiskWithoutSunset() {
        StockRow row = stock("300100", "16.0", "20.0", "25.0", "14.0", "35.0", "0.5");
        PricePosition pos = position("11.0", "8.0", "22.0", true);
        EtfResearch.StockWarehouseData wh = new EtfResearch.StockWarehouseData(
                List.of(
                        annual("300100", LocalDate.of(2025, 12, 31), "1000", "120", "-30", "420", "1000", "420", "350", "400")
                ),
                List.of()
        );

        StockProspectRules.StockProspect p =
                StockProspectRules.assess(row, ScreeningRules.Bucket.GROWTH, pos, wh);

        assertThat(p.sunsetRisk()).isFalse();
        assertThat(p.verdict()).isEqualTo("WATCH_RISK");
        assertThat(p.ocfToNetProfit()).isNegative();
        assertThat(p.goodwillRatio()).isEqualByComparingTo("42.0");
        assertThat(p.receivableRatio()).isEqualByComparingTo("42.0");
        assertThat(p.currentRatio()).isEqualByComparingTo("0.88");
        assertThat(p.warnings()).anyMatch(w -> w.contains("经营现金流为负"));
        assertThat(p.warnings()).anyMatch(w -> w.contains("商誉占净资产"));
        assertThat(p.warnings()).anyMatch(w -> w.contains("应收账款"));
        assertThat(p.warnings()).anyMatch(w -> w.contains("流动比率"));
        assertNoBannedWords(p);
    }

    @Test
    void missingWarehouseDegradesCleanlyWithoutFabricatingZeroes() {
        StockRow row = stock("600300", "12.0", "10.0", "12.0", "14.0", "30.0", "3.0");
        PricePosition pos = position(null, null, null, null);

        StockProspectRules.StockProspect p =
                StockProspectRules.assess(row, ScreeningRules.Bucket.STEADY, pos, null);

        assertThat(p.warehouseFinancialHit()).isFalse();
        assertThat(p.warehouseValuationHit()).isFalse();
        assertThat(p.pePercentile()).isNull();
        assertThat(p.revenueCagr3y()).isNull();
        assertThat(p.profitCagr3y()).isNull();
        assertThat(p.ocfToNetProfit()).isNull();
        assertThat(p.goodwillRatio()).isNull();
        assertThat(p.longTermTag()).isEqualTo("INSUFFICIENT");
        assertThat(p.peg()).isEqualByComparingTo("1.00");
        assertThat(p.pegBasis()).isEqualTo("单期净利同比");
        assertThat(p.coverage()).isLessThan(new BigDecimal("0.65"));
        assertNoBannedWords(p);
    }

    @Test
    void latestNegativeValuationPeDoesNotUseOlderPositivePeAsCurrent() {
        StockRow row = stock("600400", "15.0", "10.0", "12.0", "12.0", "25.0", "1.5");
        List<WarehouseRows.ValuationPoint> points = new ArrayList<>(
                valuations("600400", 120, new BigDecimal("15.0")));
        points.add(new WarehouseRows.ValuationPoint(
                "STOCK:600400", LocalDate.of(2026, 12, 1),
                new BigDecimal("-8.0"), new BigDecimal("1.5"), null, null,
                new BigDecimal("10.0"), null, StockProspectRules.VALUATION_SOURCE,
                LocalDateTime.of(2026, 12, 1, 18, 0)));

        StockProspectRules.StockProspect p = StockProspectRules.assess(
                row, ScreeningRules.Bucket.STEADY, null,
                new EtfResearch.StockWarehouseData(List.of(), points));

        assertThat(p.warehouseValuationHit()).isFalse();
        assertThat(p.pePercentile()).isNull();
        assertThat(p.valuationPeTtm()).isNull();
    }

    private static StockRow stock(String code, String pe, String revYoy, String profYoy,
                                  String roe, String gm, String div) {
        StockRow r = new StockRow();
        r.setCode(code);
        r.setName("测试" + code);
        r.setPeTtm(new BigDecimal(pe));
        r.setRevenueGrowth(new BigDecimal(revYoy));
        r.setProfitGrowth(new BigDecimal(profYoy));
        r.setRoe(new BigDecimal(roe));
        r.setGrossMargin(new BigDecimal(gm));
        r.setDividendYield(new BigDecimal(div));
        return r;
    }

    private static PricePosition position(String c3, String c5, String dd3, Boolean rec3) {
        PricePosition p = new PricePosition();
        p.setAvailable(true);
        p.setPricePercentile(new BigDecimal("25"));
        p.setDrawdownFromHigh(new BigDecimal("12"));
        p.setThreeYearCagr(c3 == null ? null : new BigDecimal(c3));
        p.setFiveYearCagr(c5 == null ? null : new BigDecimal(c5));
        p.setMaxDrawdownThreeYear(dd3 == null ? null : new BigDecimal(dd3));
        p.setThreeYearDrawdownRecovered(rec3);
        p.setLastTradeDate(LocalDate.of(2026, 12, 1));
        p.setBarCount(1250);
        p.setDegradations(List.of());
        return p;
    }

    private static WarehouseRows.FinancialReport annual(
            String code, LocalDate date, String rev, String prof, String ocf,
            String goodwill, String equity, String receivable, String currAssets, String currLiab) {
        return new WarehouseRows.FinancialReport(
                code, date, "ANNUAL", date.plusMonths(3), date.plusMonths(3),
                new BigDecimal(rev), new BigDecimal("12"),
                new BigDecimal(prof), new BigDecimal("15"),
                new BigDecimal("15"), new BigDecimal("30"), new BigDecimal("12"),
                new BigDecimal(ocf), new BigDecimal("2000"), new BigDecimal(equity),
                new BigDecimal("800"), new BigDecimal(currAssets), new BigDecimal(currLiab),
                null, null, new BigDecimal(goodwill), new BigDecimal(receivable),
                "eastmoney-financial", LocalDateTime.of(2026, 5, 1, 10, 0));
    }

    private static List<WarehouseRows.ValuationPoint> valuations(
            String code, int count, BigDecimal latestPe) {
        List<WarehouseRows.ValuationPoint> list = new ArrayList<>();
        LocalDate start = LocalDate.of(2025, 1, 1);
        for (int i = 0; i < count; i++) {
            BigDecimal pe = i == count - 1
                    ? latestPe
                    : BigDecimal.valueOf(12.0 + (i % 40) * 0.6);
            list.add(new WarehouseRows.ValuationPoint(
                    "STOCK:" + code, start.plusDays(i), pe, new BigDecimal("2.0"),
                    null, null, new BigDecimal("20.0"), null,
                    StockProspectRules.VALUATION_SOURCE,
                    LocalDateTime.of(2026, 11, 1, 18, 0)));
        }
        return list;
    }

    private static void assertNoBannedWords(StockProspectRules.StockProspect p) {
        List<String> all = new ArrayList<>();
        if (p.verdictLabel() != null) all.add(p.verdictLabel());
        if (p.longTermLabel() != null) all.add(p.longTermLabel());
        all.addAll(p.highlights());
        all.addAll(p.warnings());
        p.dimensions().forEach(d -> all.add(d.note()));
        for (String text : all) {
            for (String w : BANNED_WORDS) {
                assertThat(text).doesNotContain(w);
            }
        }
    }
}

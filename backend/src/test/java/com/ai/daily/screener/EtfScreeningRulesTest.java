package com.ai.daily.screener;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link EtfScreeningRules} 规则单元测试：覆盖五类策略角色、四维打分、
 * 夕阳/盈利收缩硬拦截、海外口径重归一与溢价提示、高位止盈观察及禁止词校验。
 */
class EtfScreeningRulesTest {

    private static final Pattern BANNED = Pattern.compile(
            "买入|卖出|加仓|减仓|建议持仓|目标价|必涨|建议关注|适合入手|可以建仓");

    private static EtfResearch.Earnings supportedEarnings(boolean growing3y) {
        EtfResearch.Growth growth = growing3y
                ? new EtfResearch.Growth(LocalDate.of(2023, 9, 30), LocalDate.of(2026, 9, 30),
                10, new BigDecimal("42.0"), new BigDecimal("12.5"), new BigDecimal("15.0"))
                : null;
        return new EtfResearch.Earnings("SUPPORTED", LocalDate.of(2026, 11, 1), LocalDate.of(2026, 9, 30),
                10, new BigDecimal("42.0"), new BigDecimal("50.0"),
                new BigDecimal("11.2"), new BigDecimal("14.8"), new BigDecimal("72.0"),
                "样本说明", growth);
    }

    private static EtfResearch.Earnings contracting3yEarnings() {
        EtfResearch.Growth contraction = new EtfResearch.Growth(
                LocalDate.of(2023, 9, 30), LocalDate.of(2026, 9, 30),
                10, new BigDecimal("40.0"), new BigDecimal("-6.0"), new BigDecimal("-11.0"));
        return new EtfResearch.Earnings("SUPPORTED", LocalDate.of(2026, 11, 1), LocalDate.of(2026, 9, 30),
                10, new BigDecimal("40.0"), new BigDecimal("50.0"),
                new BigDecimal("3.0"), new BigDecimal("4.0"), new BigDecimal("65.0"),
                "近期回升但三年双收缩", contraction);
    }

    private static EtfResearch.Earnings weakEarnings() {
        return new EtfResearch.Earnings("WEAK_OR_MIXED", LocalDate.of(2026, 11, 1), LocalDate.of(2026, 9, 30),
                10, new BigDecimal("40.0"), new BigDecimal("50.0"),
                new BigDecimal("-5.0"), new BigDecimal("-12.0"), new BigDecimal("35.0"),
                "盈利走弱", null);
    }

    @Test
    void mapsStrategyRolesForAllCoreUserTracks() {
        assertThat(EtfScreeningRules.roleOf("SZ399006", "broad"))
                .isEqualTo(EtfScreeningRules.StrategyRole.GROWTH_SWING);
        assertThat(EtfScreeningRules.roleOf("CSI930713", "theme"))
                .isEqualTo(EtfScreeningRules.StrategyRole.GROWTH_SWING);
        assertThat(EtfScreeningRules.roleOf("CSIH30184", "theme"))
                .isEqualTo(EtfScreeningRules.StrategyRole.GROWTH_SWING);
        assertThat(EtfScreeningRules.roleOf("SH000300", "broad"))
                .isEqualTo(EtfScreeningRules.StrategyRole.CORE_BROAD);
        assertThat(EtfScreeningRules.roleOf("CSIH30269", "strategy"))
                .isEqualTo(EtfScreeningRules.StrategyRole.DIVIDEND_HOLD);
        assertThat(EtfScreeningRules.roleOf("SH000922", "strategy"))
                .isEqualTo(EtfScreeningRules.StrategyRole.DIVIDEND_HOLD);
        assertThat(EtfScreeningRules.roleOf("NDX", "overseas"))
                .isEqualTo(EtfScreeningRules.StrategyRole.OVERSEAS_CORE);
        assertThat(EtfScreeningRules.roleOf("HKHSTECH", "overseas"))
                .isEqualTo(EtfScreeningRules.StrategyRole.OVERSEAS_CORE);
        assertThat(EtfScreeningRules.roleOf("CSI931775", "sector"))
                .isEqualTo(EtfScreeningRules.StrategyRole.SECTOR_OTHER);
        assertThat(EtfScreeningRules.roleOf("SH000827", "theme"))
                .isEqualTo(EtfScreeningRules.StrategyRole.SECTOR_OTHER);
    }

    @Test
    void undervaluedTechWithEarningsAndUpwardTrendBecomesLowPick() {
        var in = new EtfScreeningRules.Input(
                "SZ399006", "创业板", "broad", true,
                new BigDecimal("26.5"), new BigDecimal("18.0"), new BigDecimal("22.0"),
                new BigDecimal("16.0"), new BigDecimal("-3.0"),
                new BigDecimal("9.5"), new BigDecimal("8.2"),
                new BigDecimal("28.0"), true,
                new BigDecimal("420.0"), new BigDecimal("18.5"),
                supportedEarnings(true));

        var result = EtfScreeningRules.assess(in);

        assertThat(result.role()).isEqualTo("GROWTH_SWING");
        assertThat(result.stage()).isEqualTo("LOW_PICK");
        assertThat(result.sunsetFlag()).isFalse();
        assertThat(result.coverage()).isEqualByComparingTo("1.00");
        assertThat(result.score()).isGreaterThan(new BigDecimal("75"));
        assertThat(result.strategyTip()).contains("波段");
        assertThat(result.overseasPremiumNote()).isNull();
        assertNoBannedWords(result);
    }

    @Test
    void overseasIndexIsNotPenalizedForMissingAShareEarningsAndWarnsOnQdiiPremium() {
        var in = new EtfScreeningRules.Input(
                "NDX", "纳指100", "overseas", true,
                new BigDecimal("25.9"), new BigDecimal("20.0"), new BigDecimal("28.0"),
                new BigDecimal("12.0"), new BigDecimal("4.0"),
                new BigDecimal("18.5"), new BigDecimal("16.2"),
                new BigDecimal("22.0"), true,
                new BigDecimal("228.0"), new BigDecimal("12.0"),
                EtfResearch.missing("海外指数无 A 股成分股财报"));

        var result = EtfScreeningRules.assess(in);

        assertThat(result.role()).isEqualTo("OVERSEAS_CORE");
        assertThat(result.stage()).isEqualTo("LOW_PICK");
        assertThat(result.coverage()).isEqualByComparingTo("1.00");
        assertThat(result.score()).isGreaterThan(new BigDecimal("80"));
        assertThat(result.dimensions()).anySatisfy(d -> {
            assertThat(d.key()).isEqualTo("earnings");
            assertThat(d.notApplicable()).isTrue();
        });
        assertThat(result.overseasPremiumNote()).contains("溢价").contains("场外联接");
        assertNoBannedWords(result);
    }

    @Test
    void sunsetIndustryWithCheapPeIsStillBlockedFromLowPick() {
        var realEstate = new EtfScreeningRules.Input(
                "CSI931775", "房地产", "sector", true,
                new BigDecimal("10.0"), new BigDecimal("12.0"), new BigDecimal("15.0"),
                new BigDecimal("35.0"), new BigDecimal("-18.0"),
                new BigDecimal("-14.0"), new BigDecimal("-11.5"),
                new BigDecimal("58.0"), false,
                new BigDecimal("45.0"), new BigDecimal("3.2"),
                supportedEarnings(false));

        var result = EtfScreeningRules.assess(realEstate);

        assertThat(result.sunsetFlag()).isTrue();
        assertThat(result.stage()).isEqualTo("CAUTION_SUNSET");
        assertThat(result.risks()).anyMatch(r -> r.contains("长期下行") || r.contains("夕阳"));
        assertNoBannedWords(result);
    }

    @Test
    void threeYearEarningsContractionBlocksLowPickEvenWhenRecentQuarterRebounded() {
        var in = new EtfScreeningRules.Input(
                "SH000300", "沪深300", "broad", true,
                new BigDecimal("11.5"), new BigDecimal("18.0"), new BigDecimal("20.0"),
                new BigDecimal("15.0"), new BigDecimal("-2.0"),
                new BigDecimal("4.0"), new BigDecimal("5.0"),
                new BigDecimal("20.0"), true,
                new BigDecimal("1800.0"), new BigDecimal("35.0"),
                contracting3yEarnings());

        var result = EtfScreeningRules.assess(in);

        assertThat(result.sunsetFlag()).isTrue();
        assertThat(result.stage()).isEqualTo("CAUTION_SUNSET");
        assertThat(result.risks()).anyMatch(r -> r.contains("3 年营收与归母净利润均收缩"));
        assertNoBannedWords(result);
    }

    @Test
    void highValuationOrPriceTriggersHighTrimWithRoleSpecificGuidance() {
        var techHigh = new EtfScreeningRules.Input(
                "SH000688", "科创50", "broad", true,
                new BigDecimal("78.0"), new BigDecimal("82.0"), new BigDecimal("88.0"),
                new BigDecimal("3.0"), new BigDecimal("24.0"),
                new BigDecimal("11.0"), new BigDecimal("6.5"),
                new BigDecimal("32.0"), true,
                new BigDecimal("850.0"), new BigDecimal("42.0"),
                supportedEarnings(true));

        var techRes = EtfScreeningRules.assess(techHigh);
        assertThat(techRes.stage()).isEqualTo("HIGH_TRIM");
        assertThat(techRes.strategyTip()).contains("止盈").contains("底仓");
        assertNoBannedWords(techRes);

        var divHigh = new EtfScreeningRules.Input(
                "CSIH30269", "红利低波", "strategy", true,
                new BigDecimal("9.2"), new BigDecimal("85.0"), new BigDecimal("82.0"),
                new BigDecimal("2.0"), new BigDecimal("10.0"),
                new BigDecimal("13.0"), new BigDecimal("11.0"),
                new BigDecimal("14.0"), true,
                new BigDecimal("277.0"), new BigDecimal("5.5"),
                supportedEarnings(true));

        var divRes = EtfScreeningRules.assess(divHigh);
        assertThat(divRes.stage()).isEqualTo("HIGH_TRIM");
        assertThat(divRes.strategyTip()).contains("长期持有").contains("放缓");
        assertNoBannedWords(divRes);
    }

    @Test
    void illiquidTinyEtfIsFlaggedAsCaution() {
        var tiny = new EtfScreeningRules.Input(
                "SH000009", "上证380", "broad", true,
                new BigDecimal("14.0"), new BigDecimal("20.0"), new BigDecimal("20.0"),
                new BigDecimal("15.0"), new BigDecimal("-4.0"),
                new BigDecimal("6.0"), new BigDecimal("5.0"),
                new BigDecimal("18.0"), true,
                new BigDecimal("1.2"), new BigDecimal("0.04"),
                supportedEarnings(true));

        var result = EtfScreeningRules.assess(tiny);

        assertThat(result.stage()).isEqualTo("CAUTION_SUNSET");
        assertThat(result.risks()).anyMatch(r -> r.contains("2 亿"));
        assertThat(result.risks()).anyMatch(r -> r.contains("0.1 亿"));
        assertNoBannedWords(result);
    }

    @Test
    void missingValuationAndPriceYieldsInsufficientInsteadOfFakeScore() {
        var missing = new EtfScreeningRules.Input(
                "SH000300", "沪深300", "broad", true,
                null, null, null, null, null,
                null, null, null, null,
                null, null, EtfResearch.missing("待同步"));

        var result = EtfScreeningRules.assess(missing);

        assertThat(result.stage()).isEqualTo("INSUFFICIENT");
        assertThat(result.score()).isNull();
        assertThat(result.coverage()).isEqualByComparingTo("0.00");
        assertNoBannedWords(result);
    }

    @Test
    void weakEarningsWithNoPositiveLongTermTrendMarksCaution() {
        var weak = new EtfScreeningRules.Input(
                "SZ399989", "中证医疗", "sector", true,
                new BigDecimal("24.0"), new BigDecimal("15.0"), new BigDecimal("25.0"),
                new BigDecimal("20.0"), new BigDecimal("-6.0"),
                null, null, null, null,
                new BigDecimal("95.0"), new BigDecimal("5.0"),
                weakEarnings());

        var result = EtfScreeningRules.assess(weak);

        assertThat(result.stage()).isEqualTo("CAUTION_SUNSET");
        assertNoBannedWords(result);
    }

    @Test
    void growthEtfWithDeepPriceDrawdownButSupportedEarningsEntersTurnaroundWatch() {
        // 科技成长赛道虽近 3/5 年价格偏弱，但最新成分股盈利已正向支撑且非持续收缩 -> 归入「底部拐点观察」，不与真夕阳混为一谈
        var turnaround = new EtfScreeningRules.Input(
                "SH000688", "科创50", "broad", true,
                new BigDecimal("38.0"), new BigDecimal("28.0"), new BigDecimal("30.0"),
                new BigDecimal("35.0"), new BigDecimal("-4.0"),
                new BigDecimal("-8.0"), new BigDecimal("-3.0"),
                new BigDecimal("50.0"), false,
                new BigDecimal("850.0"), new BigDecimal("35.0"),
                supportedEarnings(true));

        var result = EtfScreeningRules.assess(turnaround);

        assertThat(result.stage()).isEqualTo("TURNAROUND_WATCH");
        assertThat(result.sunsetFlag()).isFalse();
        assertNoBannedWords(result);
    }

    @Test
    void allRolesAndStagesNeverEmitForbiddenWords() {
        List<EtfScreeningRules.Input> samples = List.of(
                new EtfScreeningRules.Input("SH000300", "沪深300", "broad", true,
                        new BigDecimal("12"), new BigDecimal("25"), new BigDecimal("30"),
                        new BigDecimal("12"), new BigDecimal("1"),
                        new BigDecimal("6"), new BigDecimal("5"), new BigDecimal("18"), true,
                        new BigDecimal("1500"), new BigDecimal("25"), supportedEarnings(true)),
                new EtfScreeningRules.Input("SH000300", "沪深300", "broad", true,
                        new BigDecimal("15"), new BigDecimal("55"), new BigDecimal("55"),
                        new BigDecimal("5"), new BigDecimal("4"),
                        new BigDecimal("6"), new BigDecimal("5"), new BigDecimal("18"), true,
                        new BigDecimal("1500"), new BigDecimal("25"), supportedEarnings(true)),
                new EtfScreeningRules.Input("SH000300", "沪深300", "broad", true,
                        new BigDecimal("20"), new BigDecimal("82"), new BigDecimal("85"),
                        new BigDecimal("2"), new BigDecimal("15"),
                        new BigDecimal("6"), new BigDecimal("5"), new BigDecimal("18"), true,
                        new BigDecimal("1500"), new BigDecimal("25"), supportedEarnings(true)),
                new EtfScreeningRules.Input("SP500", "标普500", "overseas", true,
                        new BigDecimal("23"), new BigDecimal("55"), new BigDecimal("60"),
                        new BigDecimal("4"), new BigDecimal("8"),
                        new BigDecimal("14"), new BigDecimal("12"), new BigDecimal("18"), true,
                        new BigDecimal("280"), new BigDecimal("8"), EtfResearch.missing("海外")),
                new EtfScreeningRules.Input("SP500", "标普500", "overseas", true,
                        new BigDecimal("29"), new BigDecimal("88"), new BigDecimal("92"),
                        new BigDecimal("1"), new BigDecimal("14"),
                        new BigDecimal("14"), new BigDecimal("12"), new BigDecimal("18"), true,
                        new BigDecimal("280"), new BigDecimal("8"), EtfResearch.missing("海外")),
                new EtfScreeningRules.Input("SH000922", "中证红利", "strategy", true,
                        new BigDecimal("7.5"), new BigDecimal("20"), new BigDecimal("25"),
                        new BigDecimal("12"), new BigDecimal("-1"),
                        new BigDecimal("8"), new BigDecimal("9"), new BigDecimal("14"), true,
                        new BigDecimal("120"), new BigDecimal("3"), supportedEarnings(true)),
                new EtfScreeningRules.Input("SH000986", "全指能源", "sector", true,
                        new BigDecimal("11"), new BigDecimal("30"), new BigDecimal("30"),
                        new BigDecimal("15"), new BigDecimal("-2"),
                        new BigDecimal("10"), new BigDecimal("9"), new BigDecimal("22"), true,
                        new BigDecimal("30"), new BigDecimal("1.5"), supportedEarnings(true))
        );
        for (var sample : samples) {
            assertNoBannedWords(EtfScreeningRules.assess(sample));
        }
    }

    private static void assertNoBannedWords(EtfScreeningRules.EtfAssessment a) {
        assertThat(BANNED.matcher(a.roleLabel()).find()).as("roleLabel: %s", a.roleLabel()).isFalse();
        assertThat(BANNED.matcher(a.stageLabel()).find()).as("stageLabel: %s", a.stageLabel()).isFalse();
        assertThat(BANNED.matcher(a.strategyTip()).find()).as("strategyTip: %s", a.strategyTip()).isFalse();
        if (a.overseasPremiumNote() != null) {
            assertThat(BANNED.matcher(a.overseasPremiumNote()).find())
                    .as("overseasPremiumNote: %s", a.overseasPremiumNote()).isFalse();
        }
        for (String h : a.highlights()) {
            assertThat(BANNED.matcher(h).find()).as("highlight: %s", h).isFalse();
        }
        for (String r : a.risks()) {
            assertThat(BANNED.matcher(r).find()).as("risk: %s", r).isFalse();
        }
        for (var d : a.dimensions()) {
            assertThat(BANNED.matcher(d.label()).find()).as("dimLabel: %s", d.label()).isFalse();
            assertThat(BANNED.matcher(d.note()).find()).as("dimNote: %s", d.note()).isFalse();
        }
    }
}

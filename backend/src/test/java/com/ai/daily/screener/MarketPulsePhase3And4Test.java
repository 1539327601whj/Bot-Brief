package com.ai.daily.screener;

import com.ai.daily.marketflow.MarketFlowDTO.EtfShareFlowRow;
import com.ai.daily.screener.MarketPulseDTO.EtfPulseCard;
import com.ai.daily.screener.MarketPulseDTO.FlowPersistenceView;
import com.ai.daily.screener.MarketPulseDTO.JournalAuditView;
import com.ai.daily.screener.MarketPulseDTO.ResearchEvidenceView;
import com.ai.daily.screener.MarketPulseDTO.SignalTrackRecordView;
import com.ai.daily.screener.MarketPulseDTO.ValuationQuadrantView;
import com.ai.daily.screener.MarketPulseJournalService.AuditRow;
import com.ai.daily.screener.MarketPulseJournalService.JournalRow;
import com.ai.daily.screener.SectorMoneyFlowDTO.SectorFlowItem;
import com.ai.daily.screener.SectorMoneyFlowRules.EtfFlowSummary;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 阶段三（真低估 vs 价值陷阱三层研究证据）与阶段四（多日资金持续性、代表股同步、干净样本门禁与只读审计）回归测试。
 */
class MarketPulsePhase3And4Test {

    private static final List<String> BANNED_COMPLIANCE_WORDS = List.of(
            "买入", "卖出", "加仓", "减仓", "建议持仓", "目标价", "必涨", "建议关注"
    );

    @Test
    void etfShareFlowSummaryAndPersistenceClassifyDualSustainedInflow() {
        List<EtfShareFlowRow> rows = new ArrayList<>();
        LocalDate d = LocalDate.of(2026, 12, 15);
        for (int i = 0; i < 6; i++) {
            rows.add(new EtfShareFlowRow(
                    "512480", d.plusDays(i), "SH", "半导体ETF",
                    new BigDecimal("1000000000"), new BigDecimal("50000000"),
                    new BigDecimal("1.00"), new BigDecimal("120000000"), // +1.2亿/天
                    new BigDecimal("500000000"), "sse-official"
            ));
        }

        EtfFlowSummary summary = SectorMoneyFlowRules.summarizeEtfFlows("512480", rows);
        assertThat(summary.validDays()).isEqualTo(6);
        assertThat(summary.netFlow3dYi()).isEqualByComparingTo("3.60");
        assertThat(summary.netFlow5dYi()).isEqualByComparingTo("6.00");
        assertThat(summary.streakDays()).isEqualTo(6);
        assertThat(summary.asOfDate()).isEqualTo("2026-12-20");

        var persistence = SectorMoneyFlowRules.classifyPersistence(
                new BigDecimal("5.20"), new BigDecimal("9.80"), 4,
                summary.netFlow5dYi(), summary.streakDays());
        assertThat(persistence.code()).isEqualTo(SectorMoneyFlowDTO.PERSISTENCE_STRONG_SUSTAINED);
        assertThat(persistence.label()).contains("双线持续流入");

        var syncStrong = SectorMoneyFlowRules.classifyLeaderSync(new BigDecimal("4.20"), new BigDecimal("1.90"));
        assertThat(syncStrong.code()).isEqualTo("SYNC_STRONG");

        var leaderSolo = SectorMoneyFlowRules.classifyLeaderSync(new BigDecimal("3.80"), new BigDecimal("-0.30"));
        assertThat(leaderSolo.code()).isEqualTo("LEADER_SOLO");
    }

    @Test
    void qualityEvidenceDistinguishesUndervaluedImprovingFromValueTrapAndPriceOnlyLow() {
        List<PricePositionCalculator.Bar> upBars = buildBars(1300, 1.0, 1.65);
        PricePosition upPos = PricePositionCalculator.compute(upBars);
        List<PricePositionCalculator.Bar> downBars = buildBars(1300, 1.8, 0.95);
        PricePosition downPos = PricePositionCalculator.compute(downBars);

        IndexFundPool.Fund semiFund = new IndexFundPool.Fund(
                "SH000993", "全指信息", "theme", "csindex", "daily-percentile",
                "000993", null, "512480", 1, "半导体ETF", "中证半导体");

        EtfResearch.Earnings strongEarnings = new EtfResearch.Earnings(
                "SUPPORTED", LocalDate.of(2026, 9, 30), LocalDate.of(2026, 9, 30),
                20, new BigDecimal("72.0"), new BigDecimal("75.0"),
                new BigDecimal("18.5"), new BigDecimal("26.2"), new BigDecimal("78.0"),
                "盈利有支撑",
                new EtfResearch.Growth(LocalDate.of(2023, 9, 30), LocalDate.of(2026, 9, 30),
                        18, new BigDecimal("68.0"), new BigDecimal("12.0"), new BigDecimal("15.0")),
                new BigDecimal("14.6"), new BigDecimal("72.0"));

        EtfResearch.Earnings contractingEarnings = new EtfResearch.Earnings(
                "WEAK_OR_MIXED", LocalDate.of(2026, 9, 30), LocalDate.of(2026, 9, 30),
                15, new BigDecimal("65.0"), new BigDecimal("70.0"),
                new BigDecimal("-12.0"), new BigDecimal("-28.0"), new BigDecimal("25.0"),
                "盈利收缩",
                new EtfResearch.Growth(LocalDate.of(2023, 9, 30), LocalDate.of(2026, 9, 30),
                        15, new BigDecimal("65.0"), new BigDecimal("-7.5"), new BigDecimal("-14.0")),
                new BigDecimal("4.2"), new BigDecimal("65.0"));

        // 1. 低估 + 基本面改善 + 利好 + 资金持续流入 => 长短共振
        EtfPulseCard bullLowCard = stubCard("512480", "半导体ETF", MarketPulseDTO.SIGNAL_BULLISH, "偏利好",
                new BigDecimal("2.10"),
                new ValuationQuadrantView("DOUBLE_RESONANCE", "低位利好共振", "UNDERVALUED",
                        new BigDecimal("28.5"), new BigDecimal("22.0"), "中证", new BigDecimal("25.0"),
                        "低位跟踪", MarketPulseDTO.METRIC_BASIS_PE, "UNKNOWN"));

        SectorFlowItem sectorItem = new SectorFlowItem(
                "new_dzqj", "电子器件",
                new BigDecimal("120.0"), new BigDecimal("105.0"), new BigDecimal("15.0"),
                new BigDecimal("6.5"), new BigDecimal("2.4"),
                "sh688981", "中芯国际", new BigDecimal("4.8"),
                SectorMoneyFlowDTO.QUADRANT_RESONANCE_UP, "量价共振",
                new BigDecimal("22.0"), new BigDecimal("35.0"), new BigDecimal("48.0"),
                4, false, List.of());
        EtfFlowSummary etfFlow = new EtfFlowSummary("512480",
                new BigDecimal("3.2"), new BigDecimal("5.5"), new BigDecimal("9.1"),
                4, "2026-12-28", 10);

        FlowPersistenceView flowView = MarketPulseResearchAssembler.buildFlowPersistence(bullLowCard, sectorItem, etfFlow);
        ResearchEvidenceView improving = MarketPulseResearchAssembler.buildQualityEvidence(
                bullLowCard, semiFund, upPos, strongEarnings, flowView);

        assertThat(improving.screeningStage()).isEqualTo(EtfScreeningRules.Stage.LOW_PICK.key());
        assertThat(improving.diagnosisCode()).isEqualTo(MarketPulseResearchAssembler.DIAG_UNDERVALUED_IMPROVING);
        assertThat(improving.alignmentCode()).isEqualTo(MarketPulseResearchAssembler.ALIGN_RESONANCE_BULL);
        assertThat(flowView.leaderCode()).isEqualTo("688981");
        assertThat(flowView.leaderSyncCode()).isEqualTo("SYNC_STRONG");
        assertNoBannedWords(improving);

        // 2. 低位但盈利双收缩 => 防价值陷阱
        ResearchEvidenceView trap = MarketPulseResearchAssembler.buildQualityEvidence(
                bullLowCard, semiFund, downPos, contractingEarnings, null);
        assertThat(trap.screeningStage()).isEqualTo(EtfScreeningRules.Stage.CAUTION_SUNSET.key());
        assertThat(trap.diagnosisCode()).isEqualTo(MarketPulseResearchAssembler.DIAG_UNDERVALUED_DETERIORATING);
        assertThat(trap.alignmentCode()).isEqualTo(MarketPulseResearchAssembler.ALIGN_TRAP_ALERT);
        assertNoBannedWords(trap);

        // 3. 无 PE 仅价格低位 => 价格低位·估值证据不足（不混入低估且有缺口说明）
        EtfPulseCard priceOnlyCard = stubCard("518880", "黄金ETF", MarketPulseDTO.SIGNAL_WAIT, "震荡等待",
                new BigDecimal("0.30"),
                new ValuationQuadrantView("PRICE_LOW_WAIT", "价格低位·观望（无PE）", "UNKNOWN",
                        null, null, null, new BigDecimal("18.0"),
                        "仅价格分位", MarketPulseDTO.METRIC_BASIS_PRICE_1Y, "LOW"));
        ResearchEvidenceView priceLow = MarketPulseResearchAssembler.buildQualityEvidence(
                priceOnlyCard, null, upPos, null, null);
        assertThat(priceLow.diagnosisCode()).isEqualTo(MarketPulseResearchAssembler.DIAG_PRICE_LOW_NO_PE);
        assertThat(priceLow.dataGaps()).anyMatch(g -> g.contains("非权益") || g.contains("商品"));
        assertNoBannedWords(priceLow);
    }

    @Test
    void journalCutoffIsolatesLegacyRowsEnforcesSampleGateAndAuditsAnomaliesReadOnly() {
        LocalDate cutoff = MarketPulseJournalService.CLEAN_JOURNAL_CUTOFF_DATE;
        List<JournalRow> mixed = new ArrayList<>();
        // 5 条门禁前旧记录（不计入干净胜率）
        for (int i = 1; i <= 5; i++) {
            mixed.add(new JournalRow((long) i, cutoff.minusDays(i), "510300",
                    MarketPulseDTO.SIGNAL_BULLISH, new BigDecimal("4.0"),
                    new BigDecimal("2.50"), new BigDecimal("3.00"), new BigDecimal("4.00")));
        }
        // 3 条门禁后干净记录（未满 20 期 -> statsReliable=false）
        for (int i = 0; i < 3; i++) {
            mixed.add(new JournalRow(100L + i, cutoff.plusDays(i), "510300",
                    MarketPulseDTO.SIGNAL_BULLISH, new BigDecimal("4.1"),
                    new BigDecimal("1.00"), null, null));
        }

        SignalTrackRecordView small = MarketPulseJournalService.summarizeWithCutoff(mixed, cutoff);
        assertThat(small.cleanSampleCount()).isEqualTo(3);
        assertThat(small.cleanSettledT1Count()).isEqualTo(3);
        assertThat(small.legacyRowCount()).isEqualTo(5);
        assertThat(small.statsReliable()).isFalse();
        assertThat(small.bullishStats().triggerCount()).isEqualTo(3);
        assertThat(small.ruleVersion()).isEqualTo(MarketPulseJournalService.CURRENT_RULE_VERSION);
        assertThat(small.methodologyBasis()).isEqualTo(MarketPulseJournalService.METHODOLOGY_BASIS);

        // 补齐至 20 条干净已结算记录 -> 解锁 statsReliable=true
        for (int i = 3; i < 20; i++) {
            mixed.add(new JournalRow(200L + i, cutoff.plusDays(i), "510300",
                    MarketPulseDTO.SIGNAL_BULLISH, new BigDecimal("4.1"),
                    i % 2 == 0 ? new BigDecimal("1.20") : new BigDecimal("-0.50"), null, null));
        }
        SignalTrackRecordView ready = MarketPulseJournalService.summarizeWithCutoff(mixed, cutoff);
        assertThat(ready.cleanSettledT1Count()).isEqualTo(20);
        assertThat(ready.statsReliable()).isTrue();
        assertThat(ready.legacyRowCount()).isEqualTo(5);

        // 只读审计识别门禁前非交易日与盘中写入
        List<AuditRow> auditRows = List.of(
                new AuditRow(LocalDate.of(2026, 12, 26), MarketPulseDTO.SIGNAL_BULLISH, null,
                        LocalDateTime.of(2026, 12, 26, 11, 0), LocalDateTime.of(2026, 12, 26, 11, 0)), // 周六
                new AuditRow(LocalDate.of(2026, 12, 25), MarketPulseDTO.SIGNAL_BULLISH, new BigDecimal("0.8"),
                        LocalDateTime.of(2026, 12, 25, 10, 30), LocalDateTime.of(2026, 12, 25, 10, 30)), // 盘中写入
                new AuditRow(LocalDate.of(2026, 12, 29), MarketPulseDTO.SIGNAL_BULLISH, new BigDecimal("1.1"),
                        LocalDateTime.of(2026, 12, 29, 15, 35), LocalDateTime.of(2026, 12, 29, 15, 35))  // 干净定稿
        );
        JournalAuditView audit = MarketPulseJournalService.summarizeAuditRows(auditRows, cutoff);
        assertThat(audit.totalRows()).isEqualTo(3);
        assertThat(audit.cleanRows()).isEqualTo(1);
        assertThat(audit.cleanSettledT1Rows()).isEqualTo(1);
        assertThat(audit.legacyRowsBeforeCutoff()).isEqualTo(2);
        assertThat(audit.legacyNonTradingDayRows()).isEqualTo(1);
        assertThat(audit.legacyPreCloseCreatedRows()).isEqualTo(1);
        assertThat(audit.statsReady()).isFalse();
    }

    private static EtfPulseCard stubCard(
            String code, String name, String signal, String signalLabel,
            BigDecimal pctChange, ValuationQuadrantView quadrant) {
        return new EtfPulseCard(
                code, "sh" + code, name, name, "TECH", "科技成长", "technology",
                false, false, new BigDecimal("1.200"), new BigDecimal("0.020"), pctChange,
                new BigDecimal("12.5"), new BigDecimal("85.0"),
                signal, signalLabel, 45, "测试结论", "测试依据", List.of(),
                quadrant, null, null, null, List.of());
    }

    private static List<PricePositionCalculator.Bar> buildBars(int count, double start, double end) {
        List<PricePositionCalculator.Bar> bars = new ArrayList<>(count);
        LocalDate base = LocalDate.of(2021, 6, 1);
        for (int i = 0; i < count; i++) {
            double ratio = (double) i / (count - 1);
            double price = start + (end - start) * ratio;
            bars.add(new PricePositionCalculator.Bar(base.plusDays((long) (i * 1.45)),
                    BigDecimal.valueOf(price).setScale(4, java.math.RoundingMode.HALF_UP)));
        }
        return bars;
    }

    private static void assertNoBannedWords(ResearchEvidenceView ev) {
        String joined = String.join(" ",
                ev.screeningStageLabel(), ev.diagnosisLabel(), ev.alignmentLabel(),
                ev.longTermSummary(), ev.valuationSummary(), ev.catalystSummary(),
                String.join(" ", ev.highlights()), String.join(" ", ev.risks()),
                String.join(" ", ev.dataGaps()));
        for (String w : BANNED_COMPLIANCE_WORDS) {
            assertThat(joined).doesNotContain(w);
        }
    }
}

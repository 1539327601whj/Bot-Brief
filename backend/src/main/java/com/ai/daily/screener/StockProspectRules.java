package com.ai.daily.screener;

import com.ai.daily.screener.v2.ValuationMath;
import com.ai.daily.screener.v2.analysis.FinancialMetricsMath;
import com.ai.daily.screener.v2.analysis.ScoreAnchors;
import com.ai.daily.warehouse.WarehouseRows;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 个股低估与前景绝对评估、多期财报质量核对与长期防夕阳判定（纯函数）。
 *
 * <p>规则章程见 {@code automation/agents/stock_screening_rules.md} §4.1，决策背景见
 * {@code docs/DECISIONS.md} ADR-016。无网络、无数据库、无系统时钟依赖。
 *
 * <p>严守两条纪律：
 * <ol>
 *   <li>本地自身 PE 历史分位只读单源 {@code eastmoney-valueanalysis} 序列并通过
 *       {@link ValuationMath#compute(List)} 计算，严禁拿行情快照 {@code f115} 拼历史或冒充；</li>
 *   <li>严守章程 §1 禁止词表（绝不出现「买入 / 卖出 / 加仓 / 减仓 / 建议持仓 / 目标价 / 必涨 / 建议关注 / 适合入手 / 可以建仓」）。</li>
 * </ol>
 */
public final class StockProspectRules {

    public static final String VALUATION_SOURCE = "eastmoney-valueanalysis";

    private static final BigDecimal HUNDRED = new BigDecimal("100");
    private static final BigDecimal FIFTY = new BigDecimal("50");
    private static final BigDecimal STRONG_SCORE_FLOOR = new BigDecimal("68");
    private static final BigDecimal STRONG_COVERAGE_FLOOR = new BigDecimal("0.65");
    private static final BigDecimal SOLID_SCORE_FLOOR = new BigDecimal("58");
    private static final BigDecimal GOODWILL_WARN_PCT = new BigDecimal("30");
    private static final BigDecimal GOODWILL_SEVERE_PCT = new BigDecimal("35");
    private static final BigDecimal RECEIVABLE_WARN_PCT = new BigDecimal("35");
    private static final BigDecimal OCF_WEAK_RATIO = new BigDecimal("0.5");
    private static final BigDecimal SEVERE_DRAWDOWN_PCT = new BigDecimal("50");
    private static final BigDecimal MODERATE_DRAWDOWN_PCT = new BigDecimal("25");
    private static final BigDecimal DEEP_NEGATIVE_CAGR = new BigDecimal("-5");

    private StockProspectRules() {}

    public enum Verdict {
        STRONG_PROSPECT("STRONG_PROSPECT", "低估且成长质量较强"),
        SOLID_VALUE("SOLID_VALUE", "估值偏低 · 质量稳健"),
        NEED_VERIFY("NEED_VERIFY", "符合基础条件 · 待补核深度财报"),
        WATCH_RISK("WATCH_RISK", "存在长期走弱或质量瑕疵 · 审慎核实");

        private final String key;
        private final String label;

        Verdict(String key, String label) {
            this.key = key;
            this.label = label;
        }

        public String key() { return key; }
        public String label() { return label; }
    }

    public enum LongTermTag {
        UP("UP", "长期向上"),
        MIXED("MIXED", "长短期分化"),
        FLAT_OR_DOWN("FLAT_OR_DOWN", "长期走弱 / 收缩风险"),
        INSUFFICIENT("INSUFFICIENT", "长周期样本不足");

        private final String key;
        private final String label;

        LongTermTag(String key, String label) {
            this.key = key;
            this.label = label;
        }

        public String key() { return key; }
        public String label() { return label; }
    }

    public record Dimension(
            String key,
            String label,
            int weight,
            BigDecimal score,
            BigDecimal coverage,
            String note
    ) {}

    public record StockProspect(
            String verdict,
            String verdictLabel,
            BigDecimal score,
            BigDecimal coverage,
            String longTermTag,
            String longTermLabel,
            boolean sunsetRisk,
            BigDecimal peg,
            String pegBasis,
            BigDecimal pePercentile,
            BigDecimal valuationPeTtm,
            Integer peHistoryCount,
            LocalDate peWindowFrom,
            LocalDate peAsOf,
            BigDecimal revenueCagr3y,
            BigDecimal profitCagr3y,
            BigDecimal ocfToNetProfit,
            BigDecimal goodwillRatio,
            BigDecimal receivableRatio,
            BigDecimal currentRatio,
            LocalDate latestReportDate,
            boolean warehouseFinancialHit,
            boolean warehouseValuationHit,
            List<Dimension> dimensions,
            List<String> highlights,
            List<String> warnings
    ) {}

    /**
     * 计算单只个股的前景与多期质量评估。
     *
     * @param row 行情快照行（必传）
     * @param bucket 所属档位（稳健 / 成长）
     * @param position 日线价格位置（可空）
     * @param warehouseData 本地仓库的已披露多期财报与同源估值历史（可空）
     */
    public static StockProspect assess(
            StockRow row,
            ScreeningRules.Bucket bucket,
            PricePosition position,
            EtfResearch.StockWarehouseData warehouseData) {
        List<WarehouseRows.FinancialReport> rawFinancials =
                warehouseData == null || warehouseData.financials() == null
                        ? List.of()
                        : warehouseData.financials();
        List<WarehouseRows.ValuationPoint> rawValuations =
                warehouseData == null || warehouseData.valuations() == null
                        ? List.of()
                        : warehouseData.valuations();

        // ---- 1. 多期财报（去重并按报告期降序）----
        List<WarehouseRows.FinancialReport> financials = sortAndDedupFinancials(rawFinancials);
        boolean warehouseFinancialHit = !financials.isEmpty();
        WarehouseRows.FinancialReport latestReport = warehouseFinancialHit ? financials.get(0) : null;
        LocalDate latestReportDate = latestReport == null ? null : latestReport.reportDate();

        List<WarehouseRows.FinancialReport> annualReports = financials.stream()
                .filter(r -> r.reportDate() != null && r.reportDate().getMonthValue() == 12)
                .toList();
        BigDecimal revenueCagr3y = annualCagr3y(annualReports, true);
        BigDecimal profitCagr3y = annualCagr3y(annualReports, false);

        FinancialMetricsMath.AnnualizedMetrics annualized = FinancialMetricsMath.compute(financials);
        BigDecimal ocfToNetProfit = annualized.ocfToNetProfit() == null ? null
                : annualized.ocfToNetProfit().setScale(2, RoundingMode.HALF_UP);
        BigDecimal goodwillRatio = latestReport == null ? null
                : ratio(latestReport.goodwill(), latestReport.totalEquity(), true, 1);
        BigDecimal receivableRatio = annualized.receivableToRevenuePct() == null ? null
                : annualized.receivableToRevenuePct().setScale(1, RoundingMode.HALF_UP);
        BigDecimal currentRatio = latestReport == null ? null
                : ratio(latestReport.currentAssets(), latestReport.currentLiabilities(), false, 2);

        // ---- 2. 本地仓库自身历史 PE 分位（严格同源 eastmoney-valueanalysis）----
        List<WarehouseRows.ValuationPoint> valuations = sortValuations(rawValuations);
        ValuationSnapshot valSnap = computeValuationSnapshot(valuations);
        boolean warehouseValuationHit = valSnap.pePercentile() != null;

        // ---- 3. PEG ----
        BigDecimal peg = null;
        String pegBasis = null;
        if (row.getPeTtm() != null && row.getPeTtm().signum() > 0) {
            if (profitCagr3y != null && profitCagr3y.signum() > 0) {
                peg = row.getPeTtm().divide(profitCagr3y, 2, RoundingMode.HALF_UP);
                pegBasis = "3年净利复合增速";
            } else if (row.getProfitGrowth() != null && row.getProfitGrowth().signum() > 0) {
                peg = row.getPeTtm().divide(row.getProfitGrowth(), 2, RoundingMode.HALF_UP);
                pegBasis = "单期净利同比";
            }
        }

        // ---- 4. 长期趋势与防夕阳判定 ----
        boolean posOk = position != null && position.isAvailable();
        BigDecimal cagr3 = posOk ? position.getThreeYearCagr() : null;
        BigDecimal cagr5 = posOk ? position.getFiveYearCagr() : null;
        BigDecimal dd3 = posOk ? position.getMaxDrawdownThreeYear() : null;
        Boolean dd3Recovered = posOk ? position.getThreeYearDrawdownRecovered() : null;

        boolean sustainedFinancialContraction =
                revenueCagr3y != null && revenueCagr3y.signum() < 0
                        && profitCagr3y != null && profitCagr3y.signum() < 0;
        boolean longTermPriceWeak = isLongTermPriceWeak(cagr3, cagr5, dd3, dd3Recovered);
        boolean sunsetRisk = sustainedFinancialContraction || longTermPriceWeak;
        LongTermTag longTermTag = classifyLongTerm(
                sunsetRisk, cagr3, cagr5, revenueCagr3y, profitCagr3y);

        // ---- 5. 四维绝对锚点打分 ----
        Dimension valDim = valuationDimension(row, bucket, valSnap.pePercentile(), peg);
        Dimension growthDim = growthDimension(row, revenueCagr3y, profitCagr3y);
        Dimension qualityDim = qualityDimension(row, ocfToNetProfit, goodwillRatio, receivableRatio);
        Dimension longTermDim = longTermDimension(cagr3, cagr5, dd3, dd3Recovered);
        List<Dimension> dimensions = List.of(valDim, growthDim, qualityDim, longTermDim);

        BigDecimal totalWeight = BigDecimal.ZERO;
        BigDecimal coveredWeight = BigDecimal.ZERO;
        BigDecimal weightedScore = BigDecimal.ZERO;
        BigDecimal scoredWeight = BigDecimal.ZERO;
        for (Dimension d : dimensions) {
            BigDecimal w = BigDecimal.valueOf(d.weight());
            totalWeight = totalWeight.add(w);
            if (d.coverage() != null) {
                coveredWeight = coveredWeight.add(w.multiply(d.coverage()));
            }
            if (d.score() != null) {
                weightedScore = weightedScore.add(w.multiply(d.score()));
                scoredWeight = scoredWeight.add(w);
            }
        }
        BigDecimal coverage = totalWeight.signum() > 0
                ? coveredWeight.divide(totalWeight, 2, RoundingMode.HALF_UP)
                : BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        BigDecimal score = null;
        if (scoredWeight.signum() > 0) {
            BigDecimal raw = weightedScore.divide(scoredWeight, 4, RoundingMode.HALF_UP);
            score = FIFTY.add(raw.subtract(FIFTY).multiply(coverage)).setScale(1, RoundingMode.HALF_UP);
        }

        // ---- 6. 亮点与质量/长期风险清单（严守禁止词表）----
        List<String> highlights = new ArrayList<>();
        List<String> warnings = new ArrayList<>();

        if (valSnap.pePercentile() != null) {
            if (valSnap.pePercentile().compareTo(new BigDecimal("35")) <= 0) {
                highlights.add("本地同源自身 PE 历史分位 " + fmt1(valSnap.pePercentile())
                        + "%（区间自 " + valSnap.windowFrom() + "，共 " + valSnap.historyCount() + " 个有效交易日）");
            } else if (valSnap.pePercentile().compareTo(new BigDecimal("75")) >= 0) {
                warnings.add("本地同源自身 PE 历史分位达 " + fmt1(valSnap.pePercentile())
                        + "%，相对自身历史估值偏贵");
            }
        }
        if (peg != null) {
            if (peg.compareTo(new BigDecimal("1.0")) <= 0) {
                highlights.add("PEG " + fmt2(peg) + "（按" + pegBasis + "），估值与成长匹配度较好");
            } else if (peg.compareTo(new BigDecimal("2.2")) >= 0) {
                warnings.add("PEG " + fmt2(peg) + "（按" + pegBasis + "）偏高，估值已透支较多增速预期");
            }
        }
        if (revenueCagr3y != null && profitCagr3y != null) {
            if (revenueCagr3y.compareTo(new BigDecimal("8")) >= 0
                    && profitCagr3y.compareTo(new BigDecimal("8")) >= 0) {
                highlights.add("年报近 3 年复合增速：营收 " + signed(revenueCagr3y)
                        + "、归母净利 " + signed(profitCagr3y) + "，多期成长延续性较好");
            } else if (sustainedFinancialContraction) {
                warnings.add("年报近 3 年营收复合增速 " + signed(revenueCagr3y)
                        + "、归母净利复合增速 " + signed(profitCagr3y)
                        + "，多期基本面持续收缩，需严查行业是否进入下行周期");
            }
        }
        if (ocfToNetProfit != null) {
            String ocfTag = annualized.ocfFullYear() ? "全年/TTM 口径，截至 " + latestReportDate
                    : "单季口径，截至 " + latestReportDate + "，易受季节性回款扰动";
            if (ocfToNetProfit.compareTo(BigDecimal.ONE) >= 0) {
                highlights.add("经营现金流 / 归母净利 " + fmt2(ocfToNetProfit)
                        + "x（" + ocfTag + "），盈利现金含金量充足");
            } else if (ocfToNetProfit.signum() < 0) {
                warnings.add("经营现金流 / 归母净利 " + fmt2(ocfToNetProfit)
                        + "x（" + ocfTag + "），经营现金流为负，需核实盈利真实性与回款");
            } else if (ocfToNetProfit.compareTo(OCF_WEAK_RATIO) < 0) {
                warnings.add("经营现金流 / 归母净利仅 " + fmt2(ocfToNetProfit)
                        + "x（" + ocfTag + "），利润转现金效率偏弱");
            }
        }
        if (goodwillRatio != null && goodwillRatio.compareTo(GOODWILL_WARN_PCT) > 0) {
            warnings.add("商誉占净资产 " + fmt1(goodwillRatio)
                    + "%（超过 30% 警戒线，报告期 " + latestReportDate + "），需防范商誉减值冲击");
        }
        if (receivableRatio != null && receivableRatio.compareTo(RECEIVABLE_WARN_PCT) > 0) {
            warnings.add("应收账款占营业收入 " + fmt1(receivableRatio)
                    + "%（" + annualized.receivableBasis() + "），需核实账龄与回款压力");
        }
        if (currentRatio != null && currentRatio.compareTo(BigDecimal.ONE) < 0) {
            warnings.add("流动比率 " + fmt2(currentRatio)
                    + "x 低于 1.0（报告期 " + latestReportDate + "），短期偿债安全垫偏薄");
        }
        if (cagr3 != null && cagr3.compareTo(new BigDecimal("5")) >= 0
                && (cagr5 == null || cagr5.signum() >= 0)) {
            highlights.add("近 3 年股价年化 " + signed(cagr3)
                    + (cagr5 == null ? "" : "、近 5 年年化 " + signed(cagr5))
                    + "，长期趋势保持向上");
        }
        if (longTermPriceWeak) {
            warnings.add(longTermPriceWeakMessage(cagr3, cagr5, dd3, dd3Recovered));
        }

        // ---- 7. 结论判定 ----
        // 仅当全年/TTM 口径经营现金流为负时才触发严重质量风险，避免 Q1-Q3 季节性回款误杀优质蓝筹。
        boolean severeQualityRisk =
                (annualized.ocfFullYear() && ocfToNetProfit != null && ocfToNetProfit.signum() < 0)
                        || (goodwillRatio != null && goodwillRatio.compareTo(GOODWILL_SEVERE_PCT) > 0);
        Verdict verdict;
        if (sunsetRisk || severeQualityRisk) {
            verdict = Verdict.WATCH_RISK;
        } else if (score != null
                && score.compareTo(STRONG_SCORE_FLOOR) >= 0
                && coverage.compareTo(STRONG_COVERAGE_FLOOR) >= 0) {
            verdict = Verdict.STRONG_PROSPECT;
        } else if (score != null && score.compareTo(SOLID_SCORE_FLOOR) >= 0) {
            verdict = Verdict.SOLID_VALUE;
        } else {
            verdict = Verdict.NEED_VERIFY;
        }

        return new StockProspect(
                verdict.key(),
                verdict.label(),
                score,
                coverage,
                longTermTag.key(),
                longTermTag.label(),
                sunsetRisk,
                peg,
                pegBasis,
                valSnap.pePercentile(),
                valSnap.latestPe(),
                valSnap.historyCount(),
                valSnap.windowFrom(),
                valSnap.asOf(),
                revenueCagr3y,
                profitCagr3y,
                ocfToNetProfit,
                goodwillRatio,
                receivableRatio,
                currentRatio,
                latestReportDate,
                warehouseFinancialHit,
                warehouseValuationHit,
                dimensions,
                List.copyOf(highlights),
                List.copyOf(warnings)
        );
    }

    // ==================================================================
    // 内部计算
    // ==================================================================

    private record SubMetric(BigDecimal score, double weight) {}

    private record ValuationSnapshot(
            BigDecimal pePercentile,
            BigDecimal latestPe,
            Integer historyCount,
            LocalDate windowFrom,
            LocalDate asOf
    ) {
        static final ValuationSnapshot EMPTY = new ValuationSnapshot(null, null, null, null, null);
    }

    private static Dimension valuationDimension(
            StockRow row, ScreeningRules.Bucket bucket, BigDecimal pePercentile, BigDecimal peg) {
        boolean steady = bucket == ScreeningRules.Bucket.STEADY;
        BigDecimal peScore = steady
                ? ScoreAnchors.lowerBetter(row.getPeTtm(), 30, 15, 8)
                : ScoreAnchors.lowerBetter(row.getPeTtm(), 45, 25, 12);
        BigDecimal pctScore = ScoreAnchors.lowerBetter(pePercentile, 85, 50, 20);
        BigDecimal pegScore = ScoreAnchors.lowerBetter(peg, 2.5, 1.2, 0.6);
        BigDecimal divScore = ScoreAnchors.higherBetter(row.getDividendYield(), 0, 1.5, 4.0);

        SubMetric[] subs = steady
                ? new SubMetric[]{
                        new SubMetric(peScore, 0.30),
                        new SubMetric(pctScore, 0.30),
                        new SubMetric(pegScore, 0.20),
                        new SubMetric(divScore, 0.20)
                }
                : new SubMetric[]{
                        new SubMetric(peScore, 0.30),
                        new SubMetric(pctScore, 0.30),
                        new SubMetric(pegScore, 0.30),
                        new SubMetric(divScore, 0.10)
                };
        String note = pePercentile == null
                ? "已核对绝对 PE 与 PEG/股息；自身 PE 历史分位待仓库同步"
                : "已结合绝对 PE、本地同源 PE 历史分位与 PEG 综合评估";
        return combineDimension("valuation", "估值性价比", 30, subs, note);
    }

    private static Dimension growthDimension(
            StockRow row, BigDecimal revenueCagr3y, BigDecimal profitCagr3y) {
        BigDecimal revYoy = ScoreAnchors.higherBetter(row.getRevenueGrowth(), -15, 5, 25);
        BigDecimal profYoy = ScoreAnchors.higherBetter(row.getProfitGrowth(), -20, 5, 30);
        BigDecimal rev3 = ScoreAnchors.higherBetter(revenueCagr3y, -5, 8, 20);
        BigDecimal prof3 = ScoreAnchors.higherBetter(profitCagr3y, -5, 8, 22);
        String note = revenueCagr3y == null && profitCagr3y == null
                ? "仅覆盖最新单期同比，年报 3 年复合增速待仓库补齐"
                : "已同时覆盖最新单期同比与年报 3 年复合增速";
        return combineDimension("growth", "成长持续性", 30,
                new SubMetric[]{
                        new SubMetric(revYoy, 0.20),
                        new SubMetric(profYoy, 0.25),
                        new SubMetric(rev3, 0.25),
                        new SubMetric(prof3, 0.30)
                }, note);
    }

    private static Dimension qualityDimension(
            StockRow row,
            BigDecimal ocfToNetProfit,
            BigDecimal goodwillRatio,
            BigDecimal receivableRatio) {
        BigDecimal roeScore = ScoreAnchors.higherBetter(row.getRoe(), 3, 10, 20);
        BigDecimal gmScore = ScoreAnchors.higherBetter(row.getGrossMargin(), 10, 25, 45);
        BigDecimal ocfScore = ScoreAnchors.higherBetter(ocfToNetProfit, 0.3, 0.8, 1.2);
        BigDecimal gwScore = ScoreAnchors.lowerBetter(goodwillRatio, 30, 10, 0);
        BigDecimal recScore = ScoreAnchors.lowerBetter(receivableRatio, 40, 20, 5);
        String note = ocfToNetProfit == null && goodwillRatio == null && receivableRatio == null
                ? "已核对 ROE 与毛利率；现金流、商誉与应收占比待仓库财报补齐"
                : "已结合 ROE、毛利率与本地财报现金流/商誉/应收质量核对";
        return combineDimension("quality", "盈利与现金流", 25,
                new SubMetric[]{
                        new SubMetric(roeScore, 0.30),
                        new SubMetric(gmScore, 0.20),
                        new SubMetric(ocfScore, 0.25),
                        new SubMetric(gwScore, 0.15),
                        new SubMetric(recScore, 0.10)
                }, note);
    }

    private static Dimension longTermDimension(
            BigDecimal cagr3, BigDecimal cagr5, BigDecimal dd3, Boolean dd3Recovered) {
        BigDecimal s3 = ScoreAnchors.higherBetter(cagr3, -5, 5, 15);
        BigDecimal s5 = ScoreAnchors.higherBetter(cagr5, -2, 6, 15);
        BigDecimal ddScore = drawdownResilienceScore(dd3, dd3Recovered);
        String note;
        if (s3 == null && s5 == null && ddScore == null) {
            note = "日线样本不足 3 年，暂不判定长期股价趋势";
        } else if (s5 == null) {
            note = "已覆盖近 3 年股价年化与回撤修复，5 年样本尚不足";
        } else {
            note = "已覆盖近 3 年 / 5 年股价年化与回撤修复情况";
        }
        return combineDimension("long_term", "长期趋势韧性", 15,
                new SubMetric[]{
                        new SubMetric(s3, 0.40),
                        new SubMetric(s5, 0.35),
                        new SubMetric(ddScore, 0.25)
                }, note);
    }

    private static Dimension combineDimension(
            String key, String label, int weight, SubMetric[] subs, String note) {
        double totalW = 0;
        double coveredW = 0;
        double acc = 0;
        for (SubMetric m : subs) {
            totalW += m.weight();
            if (m.score() != null) {
                coveredW += m.weight();
                acc += m.score().doubleValue() * m.weight();
            }
        }
        BigDecimal coverage = totalW > 0
                ? BigDecimal.valueOf(coveredW / totalW).setScale(2, RoundingMode.HALF_UP)
                : BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        BigDecimal score = coveredW > 0
                ? BigDecimal.valueOf(acc / coveredW).setScale(1, RoundingMode.HALF_UP)
                : null;
        return new Dimension(key, label, weight, score, coverage, note);
    }

    private static BigDecimal drawdownResilienceScore(BigDecimal maxDd3y, Boolean recovered) {
        if (maxDd3y == null) return null;
        if (Boolean.TRUE.equals(recovered)) {
            if (maxDd3y.compareTo(MODERATE_DRAWDOWN_PCT) <= 0) return new BigDecimal("92");
            if (maxDd3y.compareTo(SEVERE_DRAWDOWN_PCT) <= 0) return new BigDecimal("78");
            return new BigDecimal("62");
        }
        if (Boolean.FALSE.equals(recovered)) {
            if (maxDd3y.compareTo(SEVERE_DRAWDOWN_PCT) > 0) return new BigDecimal("15");
            if (maxDd3y.compareTo(MODERATE_DRAWDOWN_PCT) > 0) return new BigDecimal("35");
            return new BigDecimal("52");
        }
        return ScoreAnchors.lowerBetter(maxDd3y, 60, 35, 15);
    }

    private static boolean isLongTermPriceWeak(
            BigDecimal cagr3, BigDecimal cagr5, BigDecimal dd3, Boolean dd3Recovered) {
        if (cagr3 != null && cagr3.signum() <= 0 && cagr5 != null && cagr5.signum() <= 0) {
            return true;
        }
        if (cagr3 != null && cagr5 == null && cagr3.compareTo(DEEP_NEGATIVE_CAGR) <= 0) {
            return true;
        }
        return cagr3 != null && cagr3.signum() < 0
                && dd3 != null && dd3.compareTo(SEVERE_DRAWDOWN_PCT) > 0
                && Boolean.FALSE.equals(dd3Recovered);
    }

    private static LongTermTag classifyLongTerm(
            boolean sunsetRisk,
            BigDecimal cagr3,
            BigDecimal cagr5,
            BigDecimal revCagr3y,
            BigDecimal profCagr3y) {
        if (sunsetRisk) return LongTermTag.FLAT_OR_DOWN;
        if (cagr3 == null && cagr5 == null && revCagr3y == null && profCagr3y == null) {
            return LongTermTag.INSUFFICIENT;
        }
        if (cagr3 != null && cagr3.signum() > 0 && (cagr5 == null || cagr5.signum() >= 0)) {
            return LongTermTag.UP;
        }
        if (cagr3 == null && cagr5 != null && cagr5.signum() > 0) {
            return LongTermTag.UP;
        }
        if (cagr3 == null && cagr5 == null
                && revCagr3y != null && revCagr3y.signum() > 0
                && (profCagr3y == null || profCagr3y.signum() >= 0)) {
            return LongTermTag.UP;
        }
        return LongTermTag.MIXED;
    }

    private static String longTermPriceWeakMessage(
            BigDecimal cagr3, BigDecimal cagr5, BigDecimal dd3, Boolean dd3Recovered) {
        StringBuilder sb = new StringBuilder("长期股价走弱：");
        if (cagr3 != null) sb.append("近 3 年年化 ").append(signed(cagr3));
        if (cagr5 != null) sb.append("，近 5 年年化 ").append(signed(cagr5));
        if (dd3 != null && Boolean.FALSE.equals(dd3Recovered)) {
            sb.append("，近 3 年最大回撤 ").append(fmt1(dd3)).append("% 且未回到高点");
        }
        sb.append("；需严防夕阳行业或长期下行陷阱");
        return sb.toString();
    }

    private static List<WarehouseRows.FinancialReport> sortAndDedupFinancials(
            List<WarehouseRows.FinancialReport> raw) {
        if (raw == null || raw.isEmpty()) return List.of();
        List<WarehouseRows.FinancialReport> sorted = raw.stream()
                .filter(r -> r != null && r.reportDate() != null)
                .sorted(Comparator.comparing(WarehouseRows.FinancialReport::reportDate).reversed())
                .toList();
        Map<LocalDate, WarehouseRows.FinancialReport> dedup = new LinkedHashMap<>();
        for (WarehouseRows.FinancialReport r : sorted) {
            dedup.putIfAbsent(r.reportDate(), r);
        }
        return List.copyOf(dedup.values());
    }

    private static List<WarehouseRows.ValuationPoint> sortValuations(
            List<WarehouseRows.ValuationPoint> raw) {
        if (raw == null || raw.isEmpty()) return List.of();
        return raw.stream()
                .filter(v -> v != null && v.tradeDate() != null)
                .filter(v -> v.source() == null || VALUATION_SOURCE.equals(v.source()))
                .sorted(Comparator.comparing(WarehouseRows.ValuationPoint::tradeDate))
                .toList();
    }

    private static ValuationSnapshot computeValuationSnapshot(List<WarehouseRows.ValuationPoint> sorted) {
        if (sorted.isEmpty()) return ValuationSnapshot.EMPTY;
        WarehouseRows.ValuationPoint latest = sorted.get(sorted.size() - 1);
        // 与 InvestmentScoreModel 同口径：最新观测日 PE <= 0 时不拿更早一天的正 PE 冒充「当前分位」。
        if (latest.peTtm() == null || latest.peTtm().signum() <= 0) {
            return ValuationSnapshot.EMPTY;
        }
        ValuationMath.Percentiles pcts = ValuationMath.compute(sorted);
        BigDecimal latestPct = ValuationMath.latestPePercentile(pcts, latest.tradeDate());
        if (latestPct == null || pcts.pePoints() <= 0) {
            return ValuationSnapshot.EMPTY;
        }
        return new ValuationSnapshot(
                latestPct.setScale(2, RoundingMode.HALF_UP),
                latest.peTtm().setScale(2, RoundingMode.HALF_UP),
                pcts.pePoints(),
                pcts.windowFrom(),
                latest.tradeDate()
        );
    }

    private static BigDecimal annualCagr3y(List<WarehouseRows.FinancialReport> annual, boolean revenue) {
        if (annual == null || annual.size() < 2) return null;
        WarehouseRows.FinancialReport latest = annual.get(0);
        WarehouseRows.FinancialReport earlier = null;
        for (int i = 1; i < annual.size(); i++) {
            WarehouseRows.FinancialReport candidate = annual.get(i);
            if (candidate.reportDate().getYear() <= latest.reportDate().getYear() - 3) {
                earlier = candidate;
                break;
            }
        }
        if (earlier == null) return null;
        BigDecimal end = revenue ? latest.revenue() : latest.netProfit();
        BigDecimal start = revenue ? earlier.revenue() : earlier.netProfit();
        if (end == null || start == null || end.signum() <= 0 || start.signum() <= 0) {
            return null;
        }
        int years = latest.reportDate().getYear() - earlier.reportDate().getYear();
        if (years <= 0) return null;
        double rate = Math.pow(end.doubleValue() / start.doubleValue(), 1.0 / years) - 1.0;
        return BigDecimal.valueOf(rate * 100.0).setScale(2, RoundingMode.HALF_UP);
    }

    private static BigDecimal ratio(
            BigDecimal numerator, BigDecimal denominator, boolean percent, int scale) {
        if (numerator == null || denominator == null || denominator.signum() <= 0) {
            return null;
        }
        BigDecimal value = numerator.divide(denominator, 6, RoundingMode.HALF_UP);
        return (percent ? value.multiply(HUNDRED) : value).setScale(scale, RoundingMode.HALF_UP);
    }

    private static String fmt1(BigDecimal v) {
        return v.setScale(1, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }

    private static String fmt2(BigDecimal v) {
        return v.setScale(2, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }

    private static String signed(BigDecimal v) {
        String s = fmt1(v);
        return v.signum() > 0 ? "+" + s + "%" : s + "%";
    }
}

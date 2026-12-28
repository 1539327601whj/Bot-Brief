package com.ai.daily.screener;

import com.ai.daily.screener.v2.analysis.ScoreAnchors;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * ETF 策略角色、长期防夕阳与低估前景评估（纯函数）。
 *
 * <p>规则章程见 {@code automation/agents/stock_screening_rules.md} §5.12，决策背景见
 * {@code docs/DECISIONS.md} ADR-015。本类无网络、无数据库、无系统时钟依赖，输入相同输出完全一致。
 *
 * <p>严守两条纪律：
 * <ol>
 *   <li>不跨口径直接拿原始 PE 比大小——估值低位维度使用的是每个指数相对自身历史的分位，
 *       且前端每张卡继续标注估值来源（中证 / 蛋卷）；</li>
 *   <li>严守章程 §1 禁止词表（绝不出现「买入 / 卖出 / 加仓 / 减仓 / 建议持仓 / 目标价 / 必涨 / 建议关注」）。</li>
 * </ol>
 */
public final class EtfScreeningRules {

    private static final BigDecimal FIFTY = new BigDecimal("50");
    private static final BigDecimal SIXTY = new BigDecimal("60");
    private static final BigDecimal MIN_SCALE_YI = new BigDecimal("2");
    private static final BigDecimal MIN_AMOUNT_YI = new BigDecimal("0.1");
    private static final BigDecimal LOW_PE_PCT = new BigDecimal("45");
    private static final BigDecimal LOW_PRICE_PCT = new BigDecimal("35");
    private static final BigDecimal LOW_CAP_PCT = new BigDecimal("65");
    private static final BigDecimal HIGH_PE_PCT = new BigDecimal("75");
    private static final BigDecimal HIGH_PRICE_PCT = new BigDecimal("80");
    private static final BigDecimal SEVERE_DRAWDOWN_PCT = new BigDecimal("45");
    private static final BigDecimal MODERATE_DRAWDOWN_PCT = new BigDecimal("25");
    private static final BigDecimal DEEP_NEGATIVE_CAGR = new BigDecimal("-5");

    /** 宽基里偏高弹性成长/科技风格的指数代码。 */
    private static final Set<String> GROWTH_BROAD_CODES = Set.of(
            "SZ399006",  // 创业板
            "SH000688",  // 科创50
            "SH000698",  // 科创100
            "CSI931643"  // 科创创业50
    );

    /** 行业分类里属于科技/高弹性成长赛道的指数代码。 */
    private static final Set<String> GROWTH_SECTOR_CODES = Set.of(
            "SH000993",  // 全指信息
            "SZ399967",  // 中证军工
            "SZ399989"   // 中证医疗
    );

    /** 主题里偏传统/周期、按传统行业口径审视的代码。 */
    private static final Set<String> CYCLICAL_THEME_CODES = Set.of(
            "SH000827"   // 中证环保
    );

    /** 放在 sector 下但实质为跨行业核心宽基的代码。 */
    private static final Set<String> CORE_BROAD_OVERRIDE_CODES = Set.of(
            "SZ399550"   // 央视50
    );

    private EtfScreeningRules() {}

    /** ETF 策略角色，对应四类核心配置节奏与传统周期观察类。 */
    public enum StrategyRole {
        GROWTH_SWING("GROWTH_SWING", "科技与创业板",
                "偏波段低位布局、高位留意分批止盈（可留少量底仓或清掉波段仓等待下一轮低位机会）"),
        CORE_BROAD("CORE_BROAD", "核心宽基",
                "偏低位分批积累、高位核对兑现部分波段并持续保留底仓"),
        DIVIDEND_HOLD("DIVIDEND_HOLD", "红利与价值",
                "偏低位陆续收集筹码并长期持有，关注股息与盈利韧性，高位放缓新增节奏"),
        OVERSEAS_CORE("OVERSEAS_CORE", "海外优质",
                "全球分散与长期成长观察；QDII 场内易出现高溢价，操作前务必核对折溢价，溢价偏高时优先参考场外联接定投"),
        SECTOR_OTHER("SECTOR_OTHER", "传统与周期行业",
                "周期或传统行业，严查长期下行与盈利收缩风险，不因单纯低价纳入精选");

        private final String key;
        private final String label;
        private final String rhythm;

        StrategyRole(String key, String label, String rhythm) {
            this.key = key;
            this.label = label;
            this.rhythm = rhythm;
        }

        public String key() { return key; }
        public String label() { return label; }
        public String rhythm() { return rhythm; }
    }

    /** 六态阶段判定（细分「底部拐点观察」，避免把基本面已企稳的成长 ETF 与真夕阳产业混为一谈）。 */
    public enum Stage {
        LOW_PICK("LOW_PICK", "低估与前景精选观察"),
        TURNAROUND_WATCH("TURNAROUND_WATCH", "底部拐点观察"),
        WATCH_MID("WATCH_MID", "中性观察 · 定投跟踪"),
        HIGH_TRIM("HIGH_TRIM", "高位偏贵 · 波段止盈观察"),
        CAUTION_SUNSET("CAUTION_SUNSET", "长期走弱 / 风险警示"),
        INSUFFICIENT("INSUFFICIENT", "数据不足 · 待补齐");

        private final String key;
        private final String label;

        Stage(String key, String label) {
            this.key = key;
            this.label = label;
        }

        public String key() { return key; }
        public String label() { return label; }
    }

    /** 评估所需的只读事实输入。 */
    public record Input(
            String indexCode,
            String indexName,
            String category,
            boolean hasEtf,
            BigDecimal peTtm,
            BigDecimal pePercentile,
            BigDecimal pricePercentile,
            BigDecimal drawdownFromHigh,
            BigDecimal vsMa250,
            BigDecimal threeYearCagr,
            BigDecimal fiveYearCagr,
            BigDecimal maxDrawdownThreeYear,
            Boolean threeYearDrawdownRecovered,
            BigDecimal scaleYi,
            BigDecimal amountYi,
            EtfResearch.Earnings earnings
    ) {}

    /** 单个维度的打分与覆盖说明。 */
    public record Dimension(
            String key,
            String label,
            int weight,
            BigDecimal score,
            BigDecimal coverage,
            boolean notApplicable,
            String note
    ) {}

    /** 单只 ETF 的完整策略评估结果（序列化到 {@link ScreenerResultDTO.IndexFundItem}）。 */
    public record EtfAssessment(
            String role,
            String roleLabel,
            String stage,
            String stageLabel,
            BigDecimal score,
            BigDecimal coverage,
            List<Dimension> dimensions,
            List<String> highlights,
            List<String> risks,
            String strategyTip,
            String overseasPremiumNote,
            boolean sunsetFlag
    ) {}

    /** 按指数代码与类别映射策略角色。 */
    public static StrategyRole roleOf(String indexCode, String category) {
        String code = indexCode == null ? "" : indexCode.trim().toUpperCase();
        String cat = category == null ? "" : category.trim().toLowerCase();

        if ("overseas".equals(cat)) return StrategyRole.OVERSEAS_CORE;
        if ("strategy".equals(cat)) return StrategyRole.DIVIDEND_HOLD;
        if (GROWTH_BROAD_CODES.contains(code) || GROWTH_SECTOR_CODES.contains(code)) {
            return StrategyRole.GROWTH_SWING;
        }
        if ("theme".equals(cat)) {
            return CYCLICAL_THEME_CODES.contains(code)
                    ? StrategyRole.SECTOR_OTHER
                    : StrategyRole.GROWTH_SWING;
        }
        if ("broad".equals(cat) || CORE_BROAD_OVERRIDE_CODES.contains(code)) {
            return StrategyRole.CORE_BROAD;
        }
        return StrategyRole.SECTOR_OTHER;
    }

    /** 执行四维绝对锚点打分、夕阳排雷与阶段判定。 */
    public static EtfAssessment assess(Input in) {
        StrategyRole role = roleOf(in.indexCode(), in.category());
        String overseasNote = role == StrategyRole.OVERSEAS_CORE
                ? "海外 QDII 场内易出现高溢价，操作前请核对实时折溢价；溢价偏高时优先参考场外联接基金定投"
                : null;

        Dimension valDim = valuationDimension(in);
        Dimension longTermDim = longTermDimension(in);
        Dimension earningsDim = earningsDimension(in, role);
        Dimension liquidityDim = liquidityDimension(in);
        List<Dimension> dimensions = List.of(valDim, longTermDim, earningsDim, liquidityDim);

        BigDecimal applicableWeight = BigDecimal.ZERO;
        BigDecimal coveredWeight = BigDecimal.ZERO;
        BigDecimal weightedScoreSum = BigDecimal.ZERO;
        BigDecimal scoreWeightSum = BigDecimal.ZERO;

        for (Dimension d : dimensions) {
            if (d.notApplicable()) continue;
            BigDecimal w = BigDecimal.valueOf(d.weight());
            applicableWeight = applicableWeight.add(w);
            if (d.coverage() != null) {
                coveredWeight = coveredWeight.add(w.multiply(d.coverage()));
            }
            if (d.score() != null) {
                weightedScoreSum = weightedScoreSum.add(w.multiply(d.score()));
                scoreWeightSum = scoreWeightSum.add(w);
            }
        }

        BigDecimal coverage = applicableWeight.signum() > 0
                ? coveredWeight.divide(applicableWeight, 2, RoundingMode.HALF_UP)
                : BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);

        BigDecimal score = null;
        if (scoreWeightSum.signum() > 0) {
            BigDecimal raw = weightedScoreSum.divide(scoreWeightSum, 4, RoundingMode.HALF_UP);
            // 信息越完整分数越接近真实分；缺项时向中性 50 收敛，避免「只靠单一项便宜」盖过证据齐全的标的。
            score = FIFTY.add(raw.subtract(FIFTY).multiply(coverage)).setScale(1, RoundingMode.HALF_UP);
        }

        List<String> highlights = new ArrayList<>();
        List<String> risks = new ArrayList<>();

        collectEvidence(in, role, highlights, risks);

        // ---- 硬排雷与夕阳判断 ----
        boolean sustainedContraction = in.earnings() != null && in.earnings().sustainedContraction();
        boolean longTermDownward = isLongTermDownward(in);
        boolean lowScale = in.scaleYi() != null && in.scaleYi().compareTo(MIN_SCALE_YI) < 0;
        boolean lowAmount = in.amountYi() != null && in.amountYi().compareTo(MIN_AMOUNT_YI) < 0;
        boolean weakEarnings = role != StrategyRole.OVERSEAS_CORE
                && in.earnings() != null && "WEAK_OR_MIXED".equals(in.earnings().state());
        boolean hasPositiveLongTerm = hasPositiveLongTermTrend(in);
        boolean hasEarningsSupport = in.earnings() != null && in.earnings().supported() && !sustainedContraction;

        if (sustainedContraction) {
            risks.add("成分股样本近 3 年营收与归母净利润均收缩，存在基本面长期走弱风险");
        }
        if (longTermDownward) {
            risks.add(longTermDownwardMessage(in));
        }
        if (lowScale) {
            risks.add("代表 ETF 规模 " + fmt(in.scaleYi()) + " 亿低于 2 亿安全线，需留意流动性与清盘风险");
        }
        if (lowAmount) {
            risks.add("代表 ETF 当日成交额 " + fmt(in.amountYi()) + " 亿低于 0.1 亿，成交偏清淡");
        }
        if (weakEarnings) {
            risks.add("成分股可比财报盈利分化或走弱，暂未形成盈利支撑");
        }

        // 成长主线 ETF 前期深跌但最新成分股盈利已形成正向支撑且未持续收缩 → 细分为「底部拐点观察」，不与真夕阳混为一谈
        boolean turnaroundCandidate = longTermDownward
                && !sustainedContraction
                && !lowScale && !lowAmount
                && role == StrategyRole.GROWTH_SWING
                && hasEarningsSupport;

        boolean sunsetFlag = sustainedContraction || (longTermDownward && !turnaroundCandidate);
        boolean highZone = isHighZone(in);
        boolean lowZone = isLowZone(in);

        Stage stage;
        if (!in.hasEtf() || (in.pePercentile() == null && in.pricePercentile() == null)) {
            stage = Stage.INSUFFICIENT;
        } else if (turnaroundCandidate) {
            stage = Stage.TURNAROUND_WATCH;
        } else if (sunsetFlag || lowScale || lowAmount || (weakEarnings && !hasPositiveLongTerm)) {
            stage = Stage.CAUTION_SUNSET;
        } else if (highZone) {
            stage = Stage.HIGH_TRIM;
        } else if (lowZone
                && score != null && score.compareTo(SIXTY) >= 0
                && !weakEarnings
                && (role != StrategyRole.SECTOR_OTHER || hasEarningsSupport || hasPositiveLongTerm)) {
            stage = Stage.LOW_PICK;
        } else {
            stage = Stage.WATCH_MID;
        }

        String tip = strategyTip(role, stage, in, hasEarningsSupport, hasPositiveLongTerm);

        return new EtfAssessment(
                role.key(),
                role.label(),
                stage.key(),
                stage.label(),
                score,
                coverage,
                dimensions,
                List.copyOf(highlights),
                List.copyOf(risks),
                tip,
                overseasNote,
                sunsetFlag
        );
    }

    // ==================================================================
    // 四维打分
    // ==================================================================

    private static Dimension valuationDimension(Input in) {
        BigDecimal peScore = ScoreAnchors.lowerBetter(in.pePercentile(), 85, 50, 20);
        BigDecimal priceScore = ScoreAnchors.lowerBetter(in.pricePercentile(), 85, 50, 20);
        return combineDimension("valuation", "估值低位", 35,
                new SubMetric[]{new SubMetric(peScore, 0.60), new SubMetric(priceScore, 0.40)},
                false,
                peScore == null && priceScore == null ? "PE 分位与一年价格分位均缺失"
                        : peScore == null ? "缺 PE 历史分位，仅按一年价格分位评估"
                        : priceScore == null ? "缺一年价格分位，仅按 PE 历史分位评估"
                        : "PE 历史分位与一年价格分位均已核对");
    }

    private static Dimension longTermDimension(Input in) {
        BigDecimal cagr3 = ScoreAnchors.higherBetter(in.threeYearCagr(), -5, 5, 15);
        BigDecimal cagr5 = ScoreAnchors.higherBetter(in.fiveYearCagr(), -2, 6, 15);
        BigDecimal ddScore = drawdownResilienceScore(in.maxDrawdownThreeYear(), in.threeYearDrawdownRecovered());
        String note;
        if (cagr3 == null && cagr5 == null && ddScore == null) {
            note = "本地长周期日线不足 3 年，长期趋势待同步补齐";
        } else if (cagr5 == null) {
            note = "已覆盖 3 年周期，5 年样本尚不足（不拿短样本冒充 5 年）";
        } else {
            note = "已覆盖 3 年 / 5 年周期与回撤修复情况";
        }
        return combineDimension("longTerm", "长期趋势·防夕阳", 25,
                new SubMetric[]{
                        new SubMetric(cagr3, 0.40),
                        new SubMetric(cagr5, 0.35),
                        new SubMetric(ddScore, 0.25)
                }, false, note);
    }

    private static Dimension earningsDimension(Input in, StrategyRole role) {
        if (role == StrategyRole.OVERSEAS_CORE) {
            return new Dimension("earnings", "成分股盈利成长", 25, null, null, true,
                    "海外指数不适用 A 股成分股财报口径，由估值、长期趋势与流动性综合评估");
        }
        EtfResearch.Earnings e = in.earnings();
        if (e == null || "UNCONFIRMED".equals(e.state())) {
            String note = e == null || e.note() == null || e.note().isBlank()
                    ? "成分股可比财报待仓库补齐" : e.note();
            return new Dimension("earnings", "成分股盈利成长", 25, null,
                    BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP), false, note);
        }
        BigDecimal revScore = ScoreAnchors.higherBetter(e.revenueYoy(), -10, 5, 20);
        BigDecimal profitScore = ScoreAnchors.higherBetter(e.profitYoy(), -15, 5, 25);
        BigDecimal resilientScore = ScoreAnchors.higherBetter(e.resilientWeightShare(), 30, 60, 80);
        BigDecimal cagrScore = null;
        if (e.growth() != null && e.growth().revenueCagr() != null && e.growth().profitCagr() != null) {
            BigDecimal avg = e.growth().revenueCagr().add(e.growth().profitCagr())
                    .divide(BigDecimal.valueOf(2), 4, RoundingMode.HALF_UP);
            cagrScore = ScoreAnchors.higherBetter(avg, -5, 6, 18);
        }
        String note = e.growth() != null
                ? "已核对同报告期成分股同比与 3 年复合增速"
                : "已核对同报告期成分股同比（3 年可比样本待补齐）";
        return combineDimension("earnings", "成分股盈利成长", 25,
                new SubMetric[]{
                        new SubMetric(revScore, 0.25),
                        new SubMetric(profitScore, 0.35),
                        new SubMetric(resilientScore, 0.20),
                        new SubMetric(cagrScore, 0.20)
                }, false, note);
    }

    private static Dimension liquidityDimension(Input in) {
        BigDecimal scaleScore = ScoreAnchors.higherBetter(in.scaleYi(), 2, 20, 150);
        BigDecimal amtScore = ScoreAnchors.higherBetter(in.amountYi(), 0.1, 1, 10);
        String note = scaleScore == null && amtScore == null ? "规模与成交额均缺失"
                : scaleScore == null ? "基金规模缺失，仅按当日成交额评估"
                : amtScore == null ? "成交额缺失，仅按基金规模评估"
                : "规模与流动性已核对";
        return combineDimension("liquidity", "规模与流动性", 15,
                new SubMetric[]{new SubMetric(scaleScore, 0.55), new SubMetric(amtScore, 0.45)},
                false, note);
    }

    private record SubMetric(BigDecimal score, double weight) {}

    private static Dimension combineDimension(String key, String label, int classWeight,
                                              SubMetric[] metrics, boolean notApplicable, String note) {
        BigDecimal totalWeight = BigDecimal.ZERO;
        BigDecimal availWeight = BigDecimal.ZERO;
        BigDecimal scoreSum = BigDecimal.ZERO;
        for (SubMetric m : metrics) {
            BigDecimal w = BigDecimal.valueOf(m.weight());
            totalWeight = totalWeight.add(w);
            if (m.score() != null) {
                availWeight = availWeight.add(w);
                scoreSum = scoreSum.add(m.score().multiply(w));
            }
        }
        BigDecimal coverage = totalWeight.signum() > 0
                ? availWeight.divide(totalWeight, 2, RoundingMode.HALF_UP)
                : BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        BigDecimal dimScore = availWeight.signum() > 0
                ? scoreSum.divide(availWeight, 1, RoundingMode.HALF_UP)
                : null;
        return new Dimension(key, label, classWeight, dimScore, coverage, notApplicable, note);
    }

    private static BigDecimal drawdownResilienceScore(BigDecimal maxDd3y, Boolean recovered) {
        if (maxDd3y == null) return null;
        if (Boolean.TRUE.equals(recovered)) return new BigDecimal("85.00");
        if (maxDd3y.compareTo(MODERATE_DRAWDOWN_PCT) <= 0) return new BigDecimal("60.00");
        if (maxDd3y.compareTo(SEVERE_DRAWDOWN_PCT) <= 0) return new BigDecimal("35.00");
        return new BigDecimal("10.00");
    }

    // ==================================================================
    // 判定辅助
    // ==================================================================

    private static boolean isLongTermDownward(Input in) {
        if (in.threeYearCagr() == null) return false;
        boolean neg3 = in.threeYearCagr().signum() < 0;
        // 已有完整 5 年序列且 3 年与 5 年均走弱 → 判定长期下行/夕阳风险
        if (in.fiveYearCagr() != null && neg3 && in.fiveYearCagr().signum() <= 0) {
            return true;
        }
        // 尚缺 5 年数据的次新（3–4.5 年）成长 ETF：不因 3 年微跌(-0.1%)就一刀切错杀为夕阳产业，
        // 仅在深度下跌(<-5%)且伴随大回撤未修复、且缺乏成分盈利支撑时才触发夕阳红牌。
        boolean earningsSupported = in.earnings() != null
                && in.earnings().supported() && !in.earnings().sustainedContraction();
        if (in.fiveYearCagr() == null && neg3 && !earningsSupported) {
            boolean deepNeg = in.threeYearCagr().compareTo(DEEP_NEGATIVE_CAGR) < 0;
            boolean severeUnrecovered = in.maxDrawdownThreeYear() != null
                    && in.maxDrawdownThreeYear().compareTo(SEVERE_DRAWDOWN_PCT) > 0
                    && Boolean.FALSE.equals(in.threeYearDrawdownRecovered());
            if (deepNeg && severeUnrecovered) return true;
        }
        return in.threeYearCagr().compareTo(DEEP_NEGATIVE_CAGR) < 0
                && in.maxDrawdownThreeYear() != null
                && in.maxDrawdownThreeYear().compareTo(SEVERE_DRAWDOWN_PCT) > 0
                && Boolean.FALSE.equals(in.threeYearDrawdownRecovered());
    }

    private static String longTermDownwardMessage(Input in) {
        StringBuilder sb = new StringBuilder("近 3 年年化 ").append(signed(in.threeYearCagr()));
        if (in.fiveYearCagr() != null) {
            sb.append("、近 5 年年化 ").append(signed(in.fiveYearCagr()));
        }
        if (in.maxDrawdownThreeYear() != null) {
            sb.append("，近 3 年最大回撤 ").append(fmt(in.maxDrawdownThreeYear())).append("%");
            if (Boolean.FALSE.equals(in.threeYearDrawdownRecovered())) {
                sb.append("且尚未回到高点");
            }
        }
        sb.append("，存在长期下行或夕阳行业风险");
        return sb.toString();
    }

    private static boolean hasPositiveLongTermTrend(Input in) {
        if (in.threeYearCagr() != null && in.threeYearCagr().signum() > 0) return true;
        return in.fiveYearCagr() != null && in.fiveYearCagr().signum() > 0;
    }

    private static boolean isHighZone(Input in) {
        if (in.pePercentile() != null && in.pePercentile().compareTo(HIGH_PE_PCT) >= 0) {
            return true;
        }
        return in.pricePercentile() != null
                && in.pricePercentile().compareTo(HIGH_PRICE_PCT) >= 0
                && (in.pePercentile() == null || in.pePercentile().compareTo(FIFTY) >= 0);
    }

    private static boolean isLowZone(Input in) {
        boolean peLow = in.pePercentile() != null && in.pePercentile().compareTo(LOW_PE_PCT) <= 0;
        boolean priceLow = in.pricePercentile() != null && in.pricePercentile().compareTo(LOW_PRICE_PCT) <= 0;
        if (!peLow && !priceLow) return false;
        boolean peNotHigh = in.pePercentile() == null || in.pePercentile().compareTo(LOW_CAP_PCT) <= 0;
        boolean priceNotHigh = in.pricePercentile() == null || in.pricePercentile().compareTo(LOW_CAP_PCT) <= 0;
        return peNotHigh && priceNotHigh;
    }

    private static void collectEvidence(Input in, StrategyRole role,
                                        List<String> highlights, List<String> risks) {
        if (in.pePercentile() != null) {
            if (in.pePercentile().compareTo(LOW_PE_PCT) <= 0) {
                highlights.add("指数 PE 历史分位 " + fmt(in.pePercentile()) + "%，处于自身历史偏低区间");
            } else if (in.pePercentile().compareTo(HIGH_PE_PCT) >= 0) {
                risks.add("指数 PE 历史分位 " + fmt(in.pePercentile()) + "%，处于自身历史偏高区间");
            }
        }
        if (in.pricePercentile() != null) {
            if (in.pricePercentile().compareTo(LOW_PRICE_PCT) <= 0) {
                highlights.add("近一年价格分位 " + fmt(in.pricePercentile()) + "%，价格位于年内低区");
            } else if (in.pricePercentile().compareTo(HIGH_PRICE_PCT) >= 0) {
                risks.add("近一年价格分位 " + fmt(in.pricePercentile()) + "%，接近一年高位");
            }
        }
        if (in.threeYearCagr() != null && in.threeYearCagr().signum() > 0) {
            String extra = in.fiveYearCagr() != null ? "，近 5 年年化 " + signed(in.fiveYearCagr()) : "";
            highlights.add("近 3 年年化 " + signed(in.threeYearCagr()) + extra + "，中长期趋势向上");
        }
        if (Boolean.TRUE.equals(in.threeYearDrawdownRecovered()) && in.maxDrawdownThreeYear() != null) {
            highlights.add("近 3 年最大回撤 " + fmt(in.maxDrawdownThreeYear()) + "% 已修复至高点");
        } else if (Boolean.FALSE.equals(in.threeYearDrawdownRecovered())
                && in.maxDrawdownThreeYear() != null
                && in.maxDrawdownThreeYear().compareTo(SEVERE_DRAWDOWN_PCT) > 0
                && !isLongTermDownward(in)) {
            risks.add("近 3 年最大回撤 " + fmt(in.maxDrawdownThreeYear()) + "% 且尚未完全修复");
        }
        if (role != StrategyRole.OVERSEAS_CORE && in.earnings() != null) {
            EtfResearch.Earnings e = in.earnings();
            if (e.supported() && !e.sustainedContraction()) {
                highlights.add("成分股营收同比 " + signed(e.revenueYoy())
                        + "、归母净利同比 " + signed(e.profitYoy()) + "（权重覆盖 " + fmt(e.sampleWeight()) + "%）");
            }
            if (e.growth() != null && e.growth().revenueCagr().signum() > 0 && e.growth().profitCagr().signum() > 0) {
                highlights.add("成分股 3 年年化营收 " + signed(e.growth().revenueCagr())
                        + "、净利 " + signed(e.growth().profitCagr()));
            }
            if ("UNCONFIRMED".equals(e.state())) {
                risks.add("成分股盈利数据尚未确认（" + (e.note() == null ? "待仓库补齐" : e.note()) + "）");
            }
        }
        if (in.threeYearCagr() == null && in.hasEtf()) {
            risks.add("本地日线不足 3 年，长期趋势尚未完全确认");
        }
        if (in.scaleYi() != null && in.scaleYi().compareTo(new BigDecimal("50")) >= 0) {
            highlights.add("代表 ETF 规模 " + fmt(in.scaleYi()) + " 亿，流动性充足");
        }
    }

    private static String strategyTip(StrategyRole role, Stage stage, Input in,
                                      boolean hasEarningsSupport, boolean hasPositiveLongTerm) {
        if (stage == Stage.INSUFFICIENT) {
            return "估值与价格位置关键数据缺失，暂不归入精选，等待同步补齐后复核。";
        }
        if (stage == Stage.TURNAROUND_WATCH) {
            return "该成长赛道虽经历前期深幅回撤，但最新可比财报成分股盈利已现正向企稳支撑，暂不与真夕阳行业混为一谈；可结合后续景气度与资金回流分批核查。";
        }
        if (stage == Stage.CAUTION_SUNSET) {
            return "命中长期下行、盈利收缩或流动性风险，按「避开夕阳产业」原则暂不纳入低估精选，请重点核实基本面拐点。";
        }
        if (stage == Stage.HIGH_TRIM) {
            return switch (role) {
                case GROWTH_SWING ->
                        "当前处于历史或年内偏高区间；按科技/创业板波段节奏，重点核对分批止盈与留底仓或清波段窗口，避免追高。";
                case CORE_BROAD ->
                        "当前处于偏高区间；按核心宽基积累节奏，可核对兑现部分波段筹码、继续保留长期底仓。";
                case DIVIDEND_HOLD ->
                        "当前估值或价格位置偏高；红利以低位陆续收集、长期持有为主，高位放缓新增节奏并继续观察股息稳定性。";
                case OVERSEAS_CORE ->
                        "当前处于相对高位；叠加 QDII 场内溢价风险，定投需控制节奏并优先核对场外联接成本。";
                case SECTOR_OTHER ->
                        "周期/传统行业处于偏高位置，历史波动较大，注意高位回撤风险。";
            };
        }
        if (stage == Stage.LOW_PICK) {
            String confirmNote = role == StrategyRole.OVERSEAS_CORE
                    ? ""
                    : hasEarningsSupport ? "且成分股盈利已有支撑；"
                    : hasPositiveLongTerm ? "且中长期趋势向上（成分股财报待进一步补齐）；"
                    : "（长期日线与成分股财报仍在补齐，请结合代码查询页复核）；";
            return switch (role) {
                case GROWTH_SWING ->
                        "处于低估/低位区间，" + confirmNote + "符合科技/创业板低位布局观察条件；偏波段节奏，后续到达高位区间时留意分批止盈。";
                case CORE_BROAD ->
                        "处于低估/低位区间，" + confirmNote + "符合核心宽基低位积累观察条件；偏分批攒底仓节奏，高位再考虑兑现部分波段。";
                case DIVIDEND_HOLD ->
                        "处于低估/低位区间，" + confirmNote + "符合红利低位陆续收集观察条件；偏长期持有节奏，重点核对分红持续性。";
                case OVERSEAS_CORE ->
                        "处于相对低估/低位区间，已纳入全球精选观察；场内 QDII 若溢价偏高，优先通过场外联接基金定投布局。";
                case SECTOR_OTHER ->
                        "处于低估/低位区间，" + confirmNote + "属于行业周期类标的，需额外核实行业景气度与政策变化。";
            };
        }
        // WATCH_MID
        return switch (role) {
            case OVERSEAS_CORE ->
                    "估值与价格位于中性区间；若长期趋势向上，适合按既定场外定投计划持续跟踪，留意场内 QDII 溢价波动。";
            case GROWTH_SWING ->
                    "位于中性区间，尚未落入低位精选阈值；科技/创业板弹性较大，耐心等待更明确的估值或价格回落窗口。";
            case CORE_BROAD ->
                    "位于中性区间，可继续持有底仓观察，等待回落至低估区间再评估分批积累。";
            case DIVIDEND_HOLD ->
                    "位于中性区间，适合已有底仓长期持有，新增节奏可等回调至低位区间再陆续收集。";
            case SECTOR_OTHER ->
                    "位于中性区间，继续观察行业基本面与盈利趋势变化。";
        };
    }

    private static String fmt(BigDecimal v) {
        if (v == null) return "—";
        return v.setScale(1, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }

    private static String signed(BigDecimal v) {
        if (v == null) return "—";
        String text = fmt(v);
        return (v.signum() > 0 ? "+" : "") + text + "%";
    }
}

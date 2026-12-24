package com.ai.daily.portfolio;

import com.ai.daily.portfolio.PortfolioDTO.AllocationSliceView;
import com.ai.daily.portfolio.PortfolioDTO.CorrelationPairView;
import com.ai.daily.portfolio.PortfolioDTO.HoldingView;
import com.ai.daily.portfolio.PortfolioDTO.PortfolioAlertView;
import com.ai.daily.portfolio.PortfolioDTO.PortfolioOverviewView;
import com.ai.daily.portfolio.PortfolioDTO.StyleExposureView;
import com.ai.daily.screener.PricePositionCalculator;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 个人持仓「近 60 交易日相关性矩阵 + 攻守风格暴露 + DeepSeek 深度诊断 Prompt 与规则兜底」纯函数引擎。
 *
 * <p>严格遵守投研合规约束：所有数字 100% 来自本地真实统计，严禁确定性收益承诺与直接买卖指令。
 */
public final class PortfolioDeepDiagnosis {

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final int MIN_OVERLAP_RETURNS = 20;
    private static final int MAX_MATRIX_HOLDINGS = 25;

    /** 成长/高弹性进攻型类别。 */
    private static final Set<String> GROWTH_GROUPS = Set.of(
            "technology", "chinext", "manufacturing", "overseas");
    /** 防守/对冲/现金缓冲型类别。 */
    private static final Set<String> DEFENSE_GROUPS = Set.of(
            "dividend", "gold", "bond", "cash");

    private PortfolioDeepDiagnosis() {}

    public record CorrelationMatrixResult(
            List<String> codes,
            List<String> names,
            List<List<BigDecimal>> matrix,
            List<CorrelationPairView> pairs
    ) {}

    /**
     * 核算组合进攻成长 vs 均衡顺周期 vs 防守缓冲风格占比。
     */
    public static StyleExposureView computeStyleExposure(PortfolioOverviewView overview) {
        if (overview == null || overview.totalAssets() == null || overview.totalAssets().signum() <= 0) {
            return new StyleExposureView(BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, "尚无资产配置");
        }
        BigDecimal total = overview.totalAssets();
        BigDecimal growthAmt = BigDecimal.ZERO;
        BigDecimal defenseAmt = overview.cashBalance() == null ? BigDecimal.ZERO : overview.cashBalance().max(BigDecimal.ZERO);
        BigDecimal balancedAmt = BigDecimal.ZERO;

        for (HoldingView h : overview.holdings()) {
            BigDecimal mv = h.marketValue() == null ? BigDecimal.ZERO : h.marketValue().max(BigDecimal.ZERO);
            String g = h.assetGroup() == null ? "stock_core" : h.assetGroup();
            if (GROWTH_GROUPS.contains(g)) {
                growthAmt = growthAmt.add(mv);
            } else if (DEFENSE_GROUPS.contains(g)) {
                defenseAmt = defenseAmt.add(mv);
            } else {
                balancedAmt = balancedAmt.add(mv);
            }
        }

        BigDecimal growthPct = growthAmt.multiply(HUNDRED).divide(total, 1, RoundingMode.HALF_UP);
        BigDecimal defensePct = defenseAmt.multiply(HUNDRED).divide(total, 1, RoundingMode.HALF_UP);
        BigDecimal balancedPct = HUNDRED.subtract(growthPct).subtract(defensePct).max(BigDecimal.ZERO)
                .setScale(1, RoundingMode.HALF_UP);

        String label;
        if (growthPct.compareTo(new BigDecimal("65")) >= 0) {
            label = "高弹性进攻型（成长/科技/弹性仓位偏高）";
        } else if (growthPct.compareTo(new BigDecimal("45")) >= 0) {
            label = "偏成长进取型（弹性占主导，具备一定均衡/防守缓冲）";
        } else if (defensePct.compareTo(new BigDecimal("50")) >= 0) {
            label = "稳健防守型（红利/黄金/固收与现金占主导）";
        } else {
            label = "攻守均衡型（成长、消费/周期与防守资产相对平衡）";
        }
        return new StyleExposureView(growthPct, defensePct, balancedPct, label);
    }

    /**
     * 基于本地前复权日收盘序列计算近 {@code windowDays} 个交易日收益率两两皮尔逊相关系数矩阵。
     */
    public static CorrelationMatrixResult computeCorrelations(
            List<HoldingView> holdings,
            Map<String, List<PricePositionCalculator.Bar>> seriesByRawCode,
            int windowDays) {
        if (holdings == null || holdings.isEmpty()) {
            return new CorrelationMatrixResult(List.of(), List.of(), List.of(), List.of());
        }
        int limit = Math.min(holdings.size(), MAX_MATRIX_HOLDINGS);
        List<HoldingView> top = holdings.subList(0, limit);

        List<String> codes = new ArrayList<>(limit);
        List<String> names = new ArrayList<>(limit);
        List<Map<LocalDate, Double>> returnMaps = new ArrayList<>(limit);

        for (HoldingView h : top) {
            codes.add(h.rawCode());
            names.add(h.name());
            List<PricePositionCalculator.Bar> bars = seriesByRawCode == null
                    ? List.of()
                    : seriesByRawCode.getOrDefault(h.rawCode(), List.of());
            returnMaps.add(computeDailyReturnMap(bars, windowDays));
        }

        List<List<BigDecimal>> matrix = new ArrayList<>(limit);
        List<CorrelationPairView> pairs = new ArrayList<>();

        for (int i = 0; i < limit; i++) {
            List<BigDecimal> row = new ArrayList<>(limit);
            for (int j = 0; j < limit; j++) {
                if (i == j) {
                    row.add(BigDecimal.ONE.setScale(2, RoundingMode.HALF_UP));
                } else {
                    PairCorr corr = pearson(returnMaps.get(i), returnMaps.get(j));
                    if (corr == null) {
                        row.add(null);
                    } else {
                        BigDecimal bd = BigDecimal.valueOf(corr.r()).setScale(2, RoundingMode.HALF_UP);
                        row.add(bd);
                        if (j > i && corr.r() >= 0.55) {
                            String level = corr.r() >= 0.75 ? "HIGH" : "MEDIUM";
                            pairs.add(new CorrelationPairView(
                                    codes.get(i), names.get(i),
                                    codes.get(j), names.get(j),
                                    bd, corr.overlap(), level));
                        }
                    }
                }
            }
            matrix.add(row);
        }

        pairs.sort(Comparator.comparing(CorrelationPairView::correlation).reversed());
        return new CorrelationMatrixResult(codes, names, matrix, pairs);
    }

    private record PairCorr(double r, int overlap) {}

    private static Map<LocalDate, Double> computeDailyReturnMap(List<PricePositionCalculator.Bar> bars, int windowDays) {
        if (bars == null || bars.size() < 2) return Map.of();
        List<PricePositionCalculator.Bar> valid = bars.stream()
                .filter(b -> b != null && b.date() != null && b.close() != null && b.close().signum() > 0)
                .sorted(Comparator.comparing(PricePositionCalculator.Bar::date))
                .toList();
        if (valid.size() < 2) return Map.of();

        int maxBars = Math.max(windowDays + 1, 30);
        List<PricePositionCalculator.Bar> tail = valid.size() > maxBars
                ? valid.subList(valid.size() - maxBars, valid.size())
                : valid;

        Map<LocalDate, Double> out = new LinkedHashMap<>();
        for (int i = 1; i < tail.size(); i++) {
            double prev = tail.get(i - 1).close().doubleValue();
            double curr = tail.get(i).close().doubleValue();
            if (prev > 0 && curr > 0) {
                out.put(tail.get(i).date(), (curr - prev) / prev);
            }
        }
        return out;
    }

    private static PairCorr pearson(Map<LocalDate, Double> a, Map<LocalDate, Double> b) {
        if (a.size() < MIN_OVERLAP_RETURNS || b.size() < MIN_OVERLAP_RETURNS) return null;
        List<Double> xs = new ArrayList<>();
        List<Double> ys = new ArrayList<>();
        for (Map.Entry<LocalDate, Double> e : a.entrySet()) {
            Double y = b.get(e.getKey());
            if (y != null) {
                xs.add(e.getValue());
                ys.add(y);
            }
        }
        int n = xs.size();
        if (n < MIN_OVERLAP_RETURNS) return null;

        double sumX = 0, sumY = 0;
        for (int i = 0; i < n; i++) {
            sumX += xs.get(i);
            sumY += ys.get(i);
        }
        double meanX = sumX / n;
        double meanY = sumY / n;

        double cov = 0, varX = 0, varY = 0;
        for (int i = 0; i < n; i++) {
            double dx = xs.get(i) - meanX;
            double dy = ys.get(i) - meanY;
            cov += dx * dy;
            varX += dx * dx;
            varY += dy * dy;
        }
        if (varX <= 1e-12 || varY <= 1e-12) return null;
        double r = cov / Math.sqrt(varX * varY);
        r = Math.max(-1.0, Math.min(1.0, r));
        return new PairCorr(r, n);
    }

    /** 构造 DeepSeek 组合深度诊断提示词（事实严控 + 零禁止词约束）。 */
    public static String buildAiSystemPrompt() {
        return """
                你是 BriefMind 投研组合风控诊断助手。请严格基于用户提供的真实持仓事实快照，输出客观、直白、结构化的中文 Markdown 组合体检报告。
                必须遵守以下纪律：
                1. 只引用材料中给定的真实数字，绝不编造任何未给出的 PE、收益率或涨跌幅；
                2. 绝不出现「必涨、稳赚、保证收益、目标价、建议满仓、立即买入、推荐股票、上涨概率、下跌概率」等违规承诺措辞；
                3. 面向偏长期配置的个人投资者，重点揭示「表面分散但实质高相关」「成长弹性与防守缓冲失衡」「低位磨底与高位溢价分化」等真正容易踩的坑；
                4. 严格按以下 4 个小节输出，总字数控制在 650–1050 字，重点加粗，条理清晰：
                   ### 一、组合底色与风格画像
                   ### 二、隐性集中度与同涨同跌风险（结合 60 日相关性）
                   ### 三、逐类持仓估值位置与溢价/趋势体检
                   ### 四、下阶段仓位纪律与复核清单（3–5 条可执行观察动作）
                """;
    }

    public static String buildAiUserFactsPrompt(
            PortfolioOverviewView overview,
            StyleExposureView style,
            List<CorrelationPairView> highPairs) {
        StringBuilder sb = new StringBuilder();
        sb.append("【账户概览】\n");
        sb.append("- 总资产：").append(PortfolioRules.formatMoney(overview.totalAssets()))
                .append("，持仓市值：").append(PortfolioRules.formatMoney(overview.totalMarketValue()))
                .append("，可用现金：").append(PortfolioRules.formatMoney(overview.cashBalance()))
                .append("，总仓位水位：").append(overview.positionRatioPct()).append("%\n");
        sb.append("- 累计浮盈：").append(PortfolioRules.signedMoney(overview.totalPnl()))
                .append("（").append(PortfolioRules.signedPct(overview.totalPnlPct())).append("）")
                .append("，组合健康分：").append(overview.health().score()).append("/100（")
                .append(overview.health().gradeLabel()).append("）\n");
        sb.append("- 风格暴露：成长进攻 ").append(style.growthPct()).append("% / 均衡消费周期 ")
                .append(style.balancedPct()).append("% / 防守缓冲（红利黄金固收现金） ")
                .append(style.defensePct()).append("% → ").append(style.styleLabel()).append("\n\n");

        sb.append("【资产大类分布】\n");
        for (AllocationSliceView a : overview.allocations()) {
            sb.append("- ").append(a.groupLabel()).append("：占比 ").append(a.actualPct()).append("%");
            if (a.targetPct() != null && a.targetPct().signum() > 0) {
                sb.append("（目标 ").append(a.targetPct()).append("%，偏离 ").append(PortfolioRules.signedPct(a.diffPct())).append("）");
            }
            sb.append("\n");
        }

        sb.append("\n【持仓明细（按市值降序）】\n");
        for (HoldingView h : overview.holdings()) {
            sb.append("- ").append(h.name()).append("（").append(h.rawCode()).append("，")
                    .append(h.assetGroupLabel()).append("）：占比 ").append(h.weightPct()).append("%");
            if (h.pnlPct() != null) sb.append("，浮盈 ").append(PortfolioRules.signedPct(h.pnlPct()));
            if (h.premiumRatePct() != null) sb.append("，IOPV溢价 ").append(PortfolioRules.signedPct(h.premiumRatePct()));
            if (h.diagnosis() != null) {
                sb.append("，位置=").append(h.diagnosis().positionLabel())
                        .append("，趋势=").append(h.diagnosis().trendLabel());
                if (h.diagnosis().pePercentile() != null) sb.append("，PE分位=").append(h.diagnosis().pePercentile()).append("%");
                if (h.diagnosis().pricePercentile() != null) sb.append("，1年价位=").append(h.diagnosis().pricePercentile()).append("%");
            }
            sb.append("\n");
        }

        sb.append("\n【近 60 交易日高相关性持仓对（相关系数 ≥ 0.55）】\n");
        if (highPairs == null || highPairs.isEmpty()) {
            sb.append("- 暂无相关系数 ≥ 0.55 的显著重叠持仓对（或部分标的尚待补齐日线）。\n");
        } else {
            int limit = Math.min(highPairs.size(), 8);
            for (int i = 0; i < limit; i++) {
                CorrelationPairView p = highPairs.get(i);
                sb.append("- ").append(p.nameA()).append(" × ").append(p.nameB())
                        .append("：相关系数 **").append(p.correlation()).append("**（近 ")
                        .append(p.overlapDays()).append(" 个重叠交易日，")
                        .append("HIGH".equals(p.riskLevel()) ? "高度同涨同跌" : "中高度相关").append("）\n");
            }
        }

        if (!overview.alerts().isEmpty()) {
            sb.append("\n【系统已检出规则预警】\n");
            for (PortfolioAlertView a : overview.alerts()) {
                sb.append("- [").append(a.severity()).append("] ").append(a.title())
                        .append("：").append(a.detail()).append("\n");
            }
        }
        return sb.toString();
    }

    /** AI 不可用/Demo 模式下的确定性规则深度体检报告。 */
    public static String buildRuleFallbackMarkdown(
            PortfolioOverviewView overview,
            StyleExposureView style,
            List<CorrelationPairView> highPairs) {
        StringBuilder md = new StringBuilder();
        md.append("### 一、组合底色与风格画像\n");
        md.append("- 当前组合共持有 **").append(overview.totalCount()).append("** 只标的，总仓位水位 **")
                .append(overview.positionRatioPct()).append("%**，健康评分 **")
                .append(overview.health().score()).append(" / 100**（").append(overview.health().gradeLabel()).append("）。\n");
        md.append("- 风格拆分：成长弹性类 **").append(style.growthPct()).append("%**、均衡消费/周期类 **")
                .append(style.balancedPct()).append("%**、防守缓冲（红利/黄金/固收/现金） **")
                .append(style.defensePct()).append("%**，整体属于 **").append(style.styleLabel()).append("**。\n\n");

        md.append("### 二、隐性集中度与 60 日相关性体检\n");
        if (overview.holdings().size() > MAX_MATRIX_HOLDINGS) {
            md.append("- 注：当前持仓超过 ").append(MAX_MATRIX_HOLDINGS)
                    .append(" 只，相关性矩阵按市值前 ").append(MAX_MATRIX_HOLDINGS).append(" 只计算。\n");
        }
        if (highPairs == null || highPairs.isEmpty()) {
            md.append("- 当前已具备足够历史日线的标的之间，未检出相关系数 ≥ 0.55 的显著同涨同跌重叠对。\n");
        } else {
            int show = Math.min(highPairs.size(), 5);
            for (int i = 0; i < show; i++) {
                CorrelationPairView p = highPairs.get(i);
                md.append("- **").append(p.nameA()).append(" × ").append(p.nameB())
                        .append("** 近 60 日收益相关系数达 **").append(p.correlation())
                        .append("**（").append("HIGH".equals(p.riskLevel()) ? "高度共振，实质近似同一风险敞口" : "中高度联动")
                        .append("），核算风险时建议合并看待两只合计仓位。\n");
            }
        }

        md.append("\n### 三、持仓估值位置分布\n");
        List<String> lows = new ArrayList<>();
        List<String> highs = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        for (HoldingView h : overview.holdings()) {
            if (h.diagnosis() == null || "UNKNOWN".equals(h.diagnosis().positionKey())) {
                missing.add(h.name());
            } else if ("LOW".equals(h.diagnosis().positionKey())) {
                lows.add(h.name() + "（" + h.diagnosis().trendLabel() + "）");
            } else if ("HIGH".equals(h.diagnosis().positionKey())) {
                highs.add(h.name());
            }
        }
        md.append("- **相对低位观察区**：").append(lows.isEmpty() ? "暂无" : String.join("、", lows)).append("\n");
        md.append("- **相对高位风控区**：").append(highs.isEmpty() ? "暂无" : String.join("、", highs)).append("\n");
        if (!missing.isEmpty()) {
            md.append("- **待补历史分位**：").append(String.join("、", missing))
                    .append("（可点击页顶「一键补齐缺失分位」补入腾讯前复权历史日线）。\n");
        }

        md.append("\n### 四、下阶段仓位纪律复核清单\n");
        md.append("1. **先看整体风格再看单只涨跌**：若成长弹性仓位超过 60%，大盘风格切换时组合整体回撤会显著放大，可按自身波动承受力核对防守/现金垫厚度。\n");
        md.append("2. **低位磨底标的保持节奏**：处于相对低位但「均线承压」的标的，说明左侧仍在寻底，重点盯紧估值安全边际与分批节奏，避免情绪化操作。\n");
        md.append("3. **合并审查高相关持仓**：对 60 日相关系数 ≥ 0.75 的标的组合，定期核对其合计占比是否已超过单赛道上限。\n");
        return md.toString();
    }
}

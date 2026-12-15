package com.ai.daily.marketflow;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 「每日成交量与真实资金流账本」纯函数规则与统计计算引擎。
 *
 * <p>严格合规约束：只产出客观统计口径与情绪温度标签，不预测涨跌，不含任何操作建议措辞。
 */
public final class MarketFlowRules {

    public static final String SCOPE_A_INDUSTRY = "A_INDUSTRY";
    public static final String SCOPE_ETF_CATEGORY = "ETF_CATEGORY";

    public static final String DISCLAIMER =
            "本页展示沪深成交量/成交额、交易所公开 ETF 份额变化估算净申赎、两融余额、港股通南向资金与本地行业成交占比等客观历史统计，仅供市场研究参考，不构成任何投资意见。";

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100L);

    private MarketFlowRules() {
    }

    public record Temperature(String code, String label) {
    }

    public record Crowding(String code, String label) {
    }

    /**
     * 计算列表尾部窗口的算术均值（忽略 null）。样本数为 0 返回 null。
     */
    public static BigDecimal averageLast(List<BigDecimal> values, int window, int scale) {
        if (values == null || values.isEmpty() || window <= 0) {
            return null;
        }
        int start = Math.max(0, values.size() - window);
        BigDecimal sum = BigDecimal.ZERO;
        int count = 0;
        for (int i = start; i < values.size(); i++) {
            BigDecimal v = values.get(i);
            if (v != null) {
                sum = sum.add(v);
                count++;
            }
        }
        if (count == 0) {
            return null;
        }
        return sum.divide(BigDecimal.valueOf(count), scale, RoundingMode.HALF_UP);
    }

    /**
     * 计算尾部窗口求和（至少存在 1 个非空值时返回和，否则返回 null）。
     */
    public static BigDecimal sumLast(List<BigDecimal> values, int window) {
        if (values == null || values.isEmpty() || window <= 0) {
            return null;
        }
        int start = Math.max(0, values.size() - window);
        BigDecimal sum = BigDecimal.ZERO;
        int count = 0;
        for (int i = start; i < values.size(); i++) {
            BigDecimal v = values.get(i);
            if (v != null) {
                sum = sum.add(v);
                count++;
            }
        }
        return count == 0 ? null : sum;
    }

    /**
     * 计算当前值在给定样本中的历史分位（0~100）。至少需要 {@code minSamples} 个非空样本。
     */
    public static BigDecimal percentileRank(List<BigDecimal> history, BigDecimal current, int minSamples) {
        if (history == null || current == null) {
            return null;
        }
        List<BigDecimal> valid = new ArrayList<>();
        for (BigDecimal v : history) {
            if (v != null) {
                valid.add(v);
            }
        }
        if (valid.size() < minSamples) {
            return null;
        }
        int le = 0;
        for (BigDecimal v : valid) {
            if (v.compareTo(current) <= 0) {
                le++;
            }
        }
        return BigDecimal.valueOf(le)
                .multiply(HUNDRED)
                .divide(BigDecimal.valueOf(valid.size()), 1, RoundingMode.HALF_UP);
    }

    /**
     * 市场量能温度计判定：优先结合 1 年成交额分位与 20 日均量比。
     */
    public static Temperature evaluateTurnoverTemperature(BigDecimal percentile1Y, BigDecimal vsMa20Ratio) {
        if (percentile1Y != null) {
            double p = percentile1Y.doubleValue();
            if (p <= 15.0) {
                return new Temperature("ICE_COLD", "地量冷清区");
            }
            if (p <= 35.0) {
                return new Temperature("COOL", "缩量偏冷");
            }
            if (p < 70.0) {
                return new Temperature("BALANCED", "常态均衡");
            }
            if (p < 90.0) {
                return new Temperature("ACTIVE", "放量活跃");
            }
            return new Temperature("OVERHEATED", "天量过热区");
        }
        if (vsMa20Ratio != null) {
            double r = vsMa20Ratio.doubleValue();
            if (r < 0.78) {
                return new Temperature("COOL", "明显缩量");
            }
            if (r <= 1.22) {
                return new Temperature("BALANCED", "接近均量");
            }
            if (r <= 1.50) {
                return new Temperature("ACTIVE", "温和放量");
            }
            return new Temperature("OVERHEATED", "显著放量");
        }
        return new Temperature("INSUFFICIENT", "样本积累中");
    }

    /**
     * 行业/赛道交易拥挤度判定：历史满 20 天按成交占比分位，满 5 天按 20 日均占比偏离，否则标明样本积累中。
     */
    public static Crowding evaluateSectorCrowding(
            BigDecimal sharePercentile,
            BigDecimal currentSharePct,
            BigDecimal shareMa20Pct,
            int historyDays) {
        if (sharePercentile != null && historyDays >= 20) {
            double p = sharePercentile.doubleValue();
            if (p >= 90.0) {
                return new Crowding("EXTREME_HOT", "极度拥挤");
            }
            if (p >= 75.0) {
                return new Crowding("HOT", "偏热拥挤");
            }
            if (p <= 15.0) {
                return new Crowding("EXTREME_COLD", "极度冷清");
            }
            if (p <= 30.0) {
                return new Crowding("COLD", "成交偏冷");
            }
            return new Crowding("NEUTRAL", "常态均衡");
        }
        if (historyDays >= 5 && currentSharePct != null && shareMa20Pct != null && shareMa20Pct.signum() > 0) {
            double ratio = currentSharePct.doubleValue() / shareMa20Pct.doubleValue();
            if (ratio >= 1.35) {
                return new Crowding("HOT", "短期升温");
            }
            if (ratio <= 0.72) {
                return new Crowding("COLD", "短期降温");
            }
            return new Crowding("NEUTRAL", "接近近期均值");
        }
        return new Crowding("BUILDING", "样本积累中");
    }

    /**
     * 计算连续净申购（正数）或连续净赎回（负数）天数，遇到 0 或 null 即中止计数。
     */
    public static int computeFlowStreak(List<BigDecimal> chronologicalFlows) {
        if (chronologicalFlows == null || chronologicalFlows.isEmpty()) {
            return 0;
        }
        int streak = 0;
        int sign = 0;
        for (int i = chronologicalFlows.size() - 1; i >= 0; i--) {
            BigDecimal v = chronologicalFlows.get(i);
            if (v == null || v.signum() == 0) {
                break;
            }
            int currentSign = v.signum();
            if (sign == 0) {
                sign = currentSign;
                streak = currentSign;
            } else if (currentSign == sign) {
                streak += currentSign;
            } else {
                break;
            }
        }
        return streak;
    }

    /**
     * 安全比例计算（numerator / denominator），分母非正返回 null。
     */
    public static BigDecimal safeRatio(BigDecimal numerator, BigDecimal denominator, int scale) {
        if (numerator == null || denominator == null || denominator.signum() <= 0) {
            return null;
        }
        return numerator.divide(denominator, scale, RoundingMode.HALF_UP);
    }

    /**
     * 安全变化百分比计算（(cur - prev) / prev * 100）。
     */
    public static BigDecimal pctDelta(BigDecimal current, BigDecimal previous) {
        if (current == null || previous == null || previous.signum() <= 0) {
            return null;
        }
        return current.subtract(previous)
                .multiply(HUNDRED)
                .divide(previous, 2, RoundingMode.HALF_UP);
    }

    /**
     * 中文资产类别映射（与 EtfResearchBoard 保持一致）。
     */
    public static String categoryLabel(String category) {
        if (category == null || category.isBlank()) {
            return "场内其他";
        }
        return switch (category.toLowerCase()) {
            case "broad" -> "核心宽基";
            case "strategy" -> "红利策略";
            case "sector" -> "行业板块";
            case "theme" -> "科技主题";
            case "overseas" -> "跨境海外";
            case "gold" -> "黄金商品";
            default -> category;
        };
    }

    /**
     * 为列表计算滑动 20 日均线（与输入一一对应）。
     */
    public static List<BigDecimal> rollingMa(List<BigDecimal> values, int window, int scale) {
        List<BigDecimal> out = new ArrayList<>(values.size());
        for (int i = 0; i < values.size(); i++) {
            int start = Math.max(0, i - window + 1);
            BigDecimal sum = BigDecimal.ZERO;
            int cnt = 0;
            for (int j = start; j <= i; j++) {
                BigDecimal v = values.get(j);
                if (v != null) {
                    sum = sum.add(v);
                    cnt++;
                }
            }
            out.add(cnt >= Math.min(5, window)
                    ? sum.divide(BigDecimal.valueOf(cnt), scale, RoundingMode.HALF_UP)
                    : null);
        }
        return out;
    }

    public static final Comparator<MarketFlowDTO.EtfFlowItem> BY_FLOW_DESC =
            Comparator.comparing(MarketFlowDTO.EtfFlowItem::estNetFlow1D,
                    Comparator.nullsLast(Comparator.reverseOrder()));

    public static final Comparator<MarketFlowDTO.EtfFlowItem> BY_FLOW_ASC =
            Comparator.comparing(MarketFlowDTO.EtfFlowItem::estNetFlow1D,
                    Comparator.nullsLast(Comparator.naturalOrder()));
}

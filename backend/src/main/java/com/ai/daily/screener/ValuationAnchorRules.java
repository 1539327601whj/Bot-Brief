package com.ai.daily.screener;

import com.ai.daily.screener.GlobalBenchmarkKlineDTO.PeHorizonWindow;
import com.ai.daily.warehouse.InstrumentCode;
import com.ai.daily.warehouse.WarehouseRows;
import org.springframework.lang.Nullable;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Locale;

/**
 * 行业估值主锚分类与 PE × PB × ROE 客观交叉检验纯函数引擎（零 I/O、100% 确定性可单测）。
 *
 * <p>核心原则：不同行业的商业模式与盈利周期特征差异显著，单一 PE 指标在强周期、金融重资产或高研发成长板块
 * 容易产生误导；本规则仅提供客观估值口径提示与指标交叉核验，不构成任何投资意见或收益担保。
 */
public final class ValuationAnchorRules {

    public static final String ANCHOR_PB_ROE = "PB_ROE";
    public static final String ANCHOR_PE_ROE = "PE_ROE";
    public static final String ANCHOR_PE_GROWTH = "PE_GROWTH";
    public static final String ANCHOR_NON_EQUITY = "NON_EQUITY";

    public static final String SIGNAL_PE_HIGH_PB_LOW = "PE_HIGH_PB_LOW";
    public static final String SIGNAL_PE_LOW_PB_HIGH = "PE_LOW_PB_HIGH";
    public static final String SIGNAL_LOW_PB_LOW_ROE = "LOW_PB_LOW_ROE";
    public static final String SIGNAL_PB_ONLY_LOW_LOSS = "PB_ONLY_LOW_LOSS";
    public static final String SIGNAL_BOTH_LOW_SOLID_ROE = "BOTH_LOW_SOLID_ROE";
    public static final String SIGNAL_BOTH_HIGH = "BOTH_HIGH";

    private static final BigDecimal PCT_30 = new BigDecimal("30.0");
    private static final BigDecimal PCT_35 = new BigDecimal("35.0");
    private static final BigDecimal PCT_65 = new BigDecimal("65.0");
    private static final BigDecimal PCT_75 = new BigDecimal("75.0");
    private static final BigDecimal DIFF_30 = new BigDecimal("30.0");
    private static final BigDecimal ROE_LOW = new BigDecimal("6.0");
    private static final BigDecimal ROE_SOLID = new BigDecimal("10.0");

    public record Anchor(String code, String label, String note) {}

    public record CrossSignal(String code, String label, String note) {}

    private static final Anchor PB_ROE_ANCHOR = new Anchor(
            ANCHOR_PB_ROE,
            "主看 PB+ROE",
            "金融、强周期与重资产行业盈利波动大，低谷期 PE 易虚高钝化、高点期 PE 易显得偏低，宜优先用 PB 分位搭配 ROE 水平衡量。");

    private static final Anchor PE_ROE_ANCHOR = new Anchor(
            ANCHOR_PE_ROE,
            "PE+ROE 并重",
            "盈利与商业模式相对成熟稳健，宜以 PE 多周期分位结合 ROE 盈利质量并重观察，辅看 PB 分位交叉验证。");

    private static final Anchor PE_GROWTH_ANCHOR = new Anchor(
            ANCHOR_PE_GROWTH,
            "主看 PE/成长",
            "科技、互联网与高研发轻资产板块账面净资产占比偏低，PB 绝对值参考偏弱，宜主看 PE 分位、营收盈利增速与历史价格位置。");

    private static final Anchor NON_EQUITY_ANCHOR = new Anchor(
            ANCHOR_NON_EQUITY,
            "非权益资产",
            "商品、黄金现货、债券固收与外汇类品种不适用市盈率 PE、市净率 PB 与 ROE 口径，宜重点观察多周期历史价格分位与宏观驱动。");

    private ValuationAnchorRules() {}

    public static Anchor classifyForGlobalSymbol(@Nullable String symbol) {
        if (symbol == null || symbol.isBlank()) {
            return NON_EQUITY_ANCHOR;
        }
        return switch (symbol.trim()) {
            case "hf_GC", "hf_OIL", "DINIW", "fx_susdcnh", "hf_CHA50CFD" -> NON_EQUITY_ANCHOR;
            case "usIXIC", "gb_sox", "usHXC", "hkHSTECH" -> PE_GROWTH_ANCHOR;
            case "usINX", "hkHSI", "znb_NKY" -> PE_ROE_ANCHOR;
            default -> PE_ROE_ANCHOR;
        };
    }

    public static Anchor classifyForInstrument(
            @Nullable InstrumentCode instrument,
            @Nullable MarketQuotesEtfCatalog.Entry catalogEntry,
            @Nullable WarehouseRows.Instrument meta,
            @Nullable String displayName,
            @Nullable String trackingIndexName) {
        if (catalogEntry != null) {
            if (MarketQuotesEtfCatalog.PE_NON_EQUITY.equals(catalogEntry.peSource())) {
                return NON_EQUITY_ANCHOR;
            }
            if (MarketQuotesEtfCatalog.SEC_CYCLICAL.equals(catalogEntry.sector())) {
                return PB_ROE_ANCHOR;
            }
            if (MarketQuotesEtfCatalog.SEC_TECH.equals(catalogEntry.sector())) {
                return PE_GROWTH_ANCHOR;
            }
        }

        String industry = meta == null ? "" : safeText(meta.industry());
        String name = firstNonBlank(displayName, catalogEntry == null ? null : catalogEntry.name(),
                meta == null ? null : meta.name());
        String tracking = firstNonBlank(trackingIndexName,
                catalogEntry == null ? null : catalogEntry.peIndexName());
        String combined = (safeText(name) + " " + safeText(tracking) + " " + industry).trim();

        if (isNonEquityText(combined)) {
            return NON_EQUITY_ANCHOR;
        }

        // 先识别明确的轻资产金融科技/软件，避免被「金融」关键词误归入重资产金融 PB+ROE
        if (isExplicitPeGrowthText(combined)) {
            return PE_GROWTH_ANCHOR;
        }

        if (isPbRoeText(combined)) {
            return PB_ROE_ANCHOR;
        }

        if (isBroadOrMatureGrowthText(combined)) {
            return PE_GROWTH_ANCHOR;
        }

        return PE_ROE_ANCHOR;
    }

    /**
     * 客观交叉检验 PE 分位、PB 分位与 ROE（仅输出事实口径提示，不构成投资意见）。
     */
    @Nullable
    public static CrossSignal evaluateCrossSignal(
            @Nullable String anchorCode,
            boolean peAvailable,
            @Nullable BigDecimal pePercentile,
            @Nullable BigDecimal currentPb,
            @Nullable BigDecimal pbPercentile,
            @Nullable BigDecimal currentRoe) {
        if (ANCHOR_NON_EQUITY.equals(anchorCode)) {
            return null;
        }
        if (pePercentile != null && pbPercentile != null) {
            BigDecimal diffPeMinusPb = pePercentile.subtract(pbPercentile);
            if (pePercentile.compareTo(PCT_65) >= 0
                    && pbPercentile.compareTo(PCT_35) <= 0
                    && diffPeMinusPb.compareTo(DIFF_30) >= 0) {
                return new CrossSignal(
                        SIGNAL_PE_HIGH_PB_LOW,
                        "PE高·PB低",
                        String.format(Locale.ROOT,
                                "PE 历史分位（%.1f%%）显著高于 PB 分位（%.1f%%），常见于阶段性盈利低谷压薄 EPS；"
                                        + "若属周期或重资产方向，宜重点结合 PB 分位与 ROE 修复趋势交叉核验，勿单看 PE 误判偏贵。",
                                pePercentile.doubleValue(), pbPercentile.doubleValue()));
            }
            BigDecimal diffPbMinusPe = pbPercentile.subtract(pePercentile);
            if (pePercentile.compareTo(PCT_35) <= 0
                    && pbPercentile.compareTo(PCT_65) >= 0
                    && diffPbMinusPe.compareTo(DIFF_30) >= 0) {
                return new CrossSignal(
                        SIGNAL_PE_LOW_PB_HIGH,
                        "PE低·PB高",
                        String.format(Locale.ROOT,
                                "PE 历史分位（%.1f%%）显著低于 PB 分位（%.1f%%），常见于阶段性盈利高点摊薄 PE；"
                                        + "需核查高景气盈利与 ROE 是否具备持续性，防范周期高点 PE 钝化。",
                                pePercentile.doubleValue(), pbPercentile.doubleValue()));
            }
        }

        boolean lowPb = (pbPercentile != null && pbPercentile.compareTo(PCT_30) <= 0)
                || (pbPercentile == null && currentPb != null && currentPb.signum() > 0
                && currentPb.compareTo(BigDecimal.ONE) < 0);
        if (lowPb && currentRoe != null && currentRoe.compareTo(ROE_LOW) < 0) {
            String pbDesc = pbPercentile != null
                    ? String.format(Locale.ROOT, "PB 分位偏低（%.1f%%）", pbPercentile.doubleValue())
                    : String.format(Locale.ROOT, "PB 处于破净区间（%.2f）", currentPb.doubleValue());
            return new CrossSignal(
                    SIGNAL_LOW_PB_LOW_ROE,
                    "低PB·低ROE",
                    String.format(Locale.ROOT,
                            "%s，但当前 ROE 偏低（%.1f%% < 6%%）；低估值可能反映资本回报偏弱或盈利承压，需重点核查基本面拐点，防范估值陷阱。",
                            pbDesc, currentRoe.doubleValue()));
        }

        if (!peAvailable && pbPercentile != null && pbPercentile.compareTo(PCT_30) <= 0) {
            return new CrossSignal(
                    SIGNAL_PB_ONLY_LOW_LOSS,
                    "无PE·PB偏低",
                    String.format(Locale.ROOT,
                            "当前无有效正值 PE，但 PB 处于历史偏低分位（%.1f%%），可结合 ROE 与行业供需周期跟踪盈利修复节奏。",
                            pbPercentile.doubleValue()));
        }

        if (pePercentile != null && pbPercentile != null
                && pePercentile.compareTo(PCT_35) <= 0
                && pbPercentile.compareTo(PCT_35) <= 0
                && currentRoe != null && currentRoe.compareTo(ROE_SOLID) >= 0) {
            return new CrossSignal(
                    SIGNAL_BOTH_LOW_SOLID_ROE,
                    "PE/PB双低·ROE稳健",
                    String.format(Locale.ROOT,
                            "PE 分位（%.1f%%）与 PB 分位（%.1f%%）均处于历史偏低区间，且当前 ROE 维持 %.1f%%（≥10%%），估值与盈利质量相对匹配。",
                            pePercentile.doubleValue(), pbPercentile.doubleValue(), currentRoe.doubleValue()));
        }

        if (pePercentile != null && pbPercentile != null
                && pePercentile.compareTo(PCT_75) >= 0
                && pbPercentile.compareTo(PCT_75) >= 0) {
            return new CrossSignal(
                    SIGNAL_BOTH_HIGH,
                    "PE/PB双高",
                    String.format(Locale.ROOT,
                            "PE 分位（%.1f%%）与 PB 分位（%.1f%%）同步处于 75%% 以上历史高位区间，估值安全边际相对收窄，宜关注盈利增速能否消化估值。",
                            pePercentile.doubleValue(), pbPercentile.doubleValue()));
        }

        return null;
    }

    /** 取最长可用周期的分位值（10年 → 5年 → 3年 → 1年），与 buildPeValuation 的长期锚口径一致。 */
    @Nullable
    public static PeHorizonWindow pickAnchorWindow(@Nullable List<PeHorizonWindow> windows) {
        if (windows == null || windows.isEmpty()) return null;
        for (int i = windows.size() - 1; i >= 0; i--) {
            PeHorizonWindow w = windows.get(i);
            if (w != null && w.percentile() != null) {
                return w;
            }
        }
        return null;
    }

    @Nullable
    public static String windowPercentileLabel(@Nullable PeHorizonWindow window) {
        if (window == null || window.percentile() == null) return null;
        if (window.covered()) {
            return window.years() + "年分位";
        }
        if (window.actualSpanYears() != null) {
            return "约" + window.actualSpanYears().setScale(1, RoundingMode.HALF_UP) + "年分位";
        }
        return window.years() + "年分位";
    }

    private static boolean isNonEquityText(String text) {
        if (text.isEmpty()) return false;
        return text.matches(".*(?:黄金|金价|上海金|Au99|商品|豆粕|有色期货|能化期货|国债|政金债|城投债|信用债|可转债|货币|短融|REIT|债基|纯债).*")
                && !text.matches(".*(?:黄金股|黄金产业|金矿|贵金属矿).*");
    }

    private static boolean isExplicitPeGrowthText(String text) {
        if (text.isEmpty()) return false;
        return text.matches(".*(?:金融科技|半导体|芯片|人工智能|AI|软件|云计算|大数据|游戏|传媒|通信|5G|机器人|消费电子|科技龙头|计算机|互联网|电子|科创半导体|科创芯片|科创AI|创新药|生物科技|生物医药|恒生医疗|生物制品|医疗服务).*");
    }

    private static boolean isPbRoeText(String text) {
        if (text.isEmpty()) return false;
        return text.matches(".*(?:证券|券商|银行|保险|非银|多元金融|金融地产|有色|黄金股|金矿|贵金属|小金属|能源金属|化工|煤炭|稀土|房地产|地产|石油|油气|全指能源|能源化工|钢铁|建材|建筑材料|基建|建筑装饰|水泥|造纸|航运|港口|航空|机场|畜牧|养殖|生猪|光伏|电池|锂电|中证新能源|电力设备).*");
    }

    private static boolean isBroadOrMatureGrowthText(String text) {
        if (text.isEmpty()) return false;
        return text.matches(".*(?:科创50|科创100|科创200|科创创业|双创50|创业板|纳指|纳斯达克|费城半导体|恒生科技|恒生互联网|中概互联|港股通互联网).*");
    }

    private static String safeText(@Nullable String s) {
        return s == null ? "" : s.trim();
    }

    private static String firstNonBlank(@Nullable String... vals) {
        for (String v : vals) {
            if (v != null && !v.isBlank()) return v.trim();
        }
        return "";
    }
}

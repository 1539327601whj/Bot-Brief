package com.ai.daily.marketflow;

import com.ai.daily.marketflow.MarketFlowDTO.EtfBucketSummary;
import com.ai.daily.marketflow.MarketFlowDTO.EtfFlowItem;
import com.ai.daily.marketflow.MarketFlowDTO.VolumeQualityDay;
import com.ai.daily.marketflow.MarketFlowDTO.VolumeQualityOverview;
import org.springframework.lang.Nullable;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 「量能成色与资金结构拆解（宽基托底代理 vs 市场内生资金）」纯函数引擎。
 *
 * <p>设计原则：
 * <ul>
 *   <li>绝不伪称“识别出国家队/机构/游资/散户真实账户身份”，而是严格按公开可观测事实拆分
 *       「核心宽基护盘代理」与「行业主题 ETF + 融资盘 + 全市场宽度」两条独立资金线；</li>
 *   <li>明确区分 T+0 盘中/收盘指纹（核心宽基放量倍数/占比/溢价率 + 涨跌宽度 + 大小盘差）
 *       与 T+1 早间交易所官方份额净申赎 + 两融终值验真；</li>
 *   <li>全部缺失项保持 {@code null}，绝不补 0 误导统计；严守合规用语，不含任何操作建议词。</li>
 * </ul>
 */
public final class VolumeQualityRules {

    public static final String BUCKET_BROAD_SUPPORT = "BROAD_SUPPORT";
    public static final String BUCKET_SECTOR_THEME = "SECTOR_THEME";
    public static final String BUCKET_SAFE_HAVEN = "SAFE_HAVEN";

    // T+0 盘中/收盘结构指纹分类
    public static final String T0_ORGANIC_EXPAND = "ORGANIC_EXPAND";
    public static final String T0_SUPPORT_LED = "SUPPORT_LED";
    public static final String T0_RESONANCE_EXPAND = "RESONANCE_EXPAND";
    public static final String T0_LOCAL_ROTATION = "LOCAL_ROTATION";
    public static final String T0_SHRINK_CALM = "SHRINK_CALM";

    // T+1 次日官方实锤验真分类
    public static final String T1_VERIFIED_ORGANIC = "VERIFIED_ORGANIC";
    public static final String T1_VERIFIED_RESONANCE = "VERIFIED_RESONANCE";
    public static final String T1_VERIFIED_SUPPORT_SOLO = "VERIFIED_SUPPORT_SOLO";
    public static final String T1_VERIFIED_EXIT = "VERIFIED_EXIT";
    public static final String T1_VERIFIED_BALANCED = "VERIFIED_BALANCED";

    // 近 5~20 日接力演变态
    public static final String RELAY_SUPPORT_TO_ORGANIC = "SUPPORT_TO_ORGANIC";
    public static final String RELAY_ORGANIC_CONTINUOUS = "ORGANIC_CONTINUOUS";
    public static final String RELAY_SUPPORT_SOLO_STREAK = "SUPPORT_SOLO_STREAK";
    public static final String RELAY_CAPITAL_OUTFLOW = "CAPITAL_OUTFLOW";
    public static final String RELAY_STOCK_GAME = "STOCK_GAME";

    /**
     * 核心大宽基托底观察池（沪深300四大龙头 + 上证50 + 中证500 + 中证1000 + 创业板 + 科创50）。
     * 该池覆盖全市场最主要的大资金宽基申赎载体，同时用于 T+0 实时异常放量指纹与 T+1 宽基资金线聚合。
     */
    public static final List<String> CORE_SUPPORT_BROAD_CODES = List.of(
            "510300", "510310", "510330", "159919",
            "510050",
            "510500", "510510",
            "512100", "159845", "560010",
            "159915",
            "588000", "588080"
    );

    public static final Set<String> CORE_SUPPORT_BROAD_SET = Set.copyOf(CORE_SUPPORT_BROAD_CODES);

    private static final BigDecimal YI = BigDecimal.valueOf(100_000_000L);
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100L);

    private static final Pattern SAFE_HAVEN_NAME = Pattern.compile(
            ".*(?:黄金|金价|上海金|AU99|国债|政金债|城投债|信用债|公司债|可转债|短融|货币|添益|银华日利|现金|理财|豆粕|有色期货|能化期货|REIT|债).*");
    private static final Pattern GOLD_EQUITY_EXCEPTION = Pattern.compile(".*(?:黄金股|黄金产业|金矿).*");
    private static final Pattern BROAD_NAME = Pattern.compile(
            ".*(?:沪深300|上证50|上证180|中证500|中证1000|中证2000|中证A500|中证A50|A500|A50|创业板50|创业板指|创业板ETF|创业板|科创50|科创100|科创200|科创综指|双创50|深证100|深证50|深证成指|MSCI|富时A50|大盘ETF|中证800|上证综指|上证指数).*");
    private static final Pattern NON_BROAD_STYLE_HINT = Pattern.compile(
            ".*(?:半导体|芯片|人工智能|AI|医药|医疗|新能源|光伏|电池|汽车|消费|白酒|红利|银行|证券|券商|军工|传媒|游戏|软件|计算机|机器人|有色|煤炭|石油|化工|房地产|基建|养殖|电力|通信|恒生|港股|中概|纳斯达克|纳指|标普|日经|德国|法国|印度|越南|东南亚|沙特).*");

    private VolumeQualityRules() {
    }

    public record Verdict(String code, String label, String tone, String summary) {
    }

    public record RelayTrend(String code, String label, String tone, String summary) {
    }

    public record DailyInput(
            LocalDate tradeDate,
            @Nullable BigDecimal totalAmount,
            @Nullable BigDecimal prevTotalAmount,
            @Nullable BigDecimal totalAmountMa20,
            @Nullable BigDecimal shPctChange,
            @Nullable BigDecimal hs300PctChange,
            @Nullable BigDecimal csi1000PctChange,
            @Nullable BigDecimal upRatioPct,
            @Nullable BigDecimal coreBroadTurnover,
            @Nullable BigDecimal coreBroadTurnoverMa20,
            @Nullable BigDecimal coreBroadAvgPremiumPct,
            @Nullable BigDecimal broadEtfNetFlow,
            @Nullable BigDecimal sectorEtfNetFlow,
            @Nullable BigDecimal safeHavenEtfNetFlow,
            @Nullable BigDecimal marginNetBuy
    ) {
    }

    /**
     * 将任意场内 ETF 严格归类为三大互不重叠的资金属性桶：
     * {@link #BUCKET_BROAD_SUPPORT}（宽基护盘池）、{@link #BUCKET_SAFE_HAVEN}（固收/商品/货币避险）、
     * {@link #BUCKET_SECTOR_THEME}（行业与主题权益 ETF）。
     */
    public static String classifyEtfBucket(
            @Nullable String etfCode,
            @Nullable String poolCategory,
            @Nullable String etfName,
            @Nullable String indexName) {
        String code = etfCode == null ? "" : etfCode.trim();
        if (CORE_SUPPORT_BROAD_SET.contains(code)) {
            return BUCKET_BROAD_SUPPORT;
        }
        String cat = poolCategory == null ? "" : poolCategory.trim().toLowerCase(Locale.ROOT);
        if ("broad".equals(cat)) {
            return BUCKET_BROAD_SUPPORT;
        }
        if ("gold".equals(cat) || "bond".equals(cat) || "money".equals(cat)) {
            return BUCKET_SAFE_HAVEN;
        }
        String combined = ((etfName == null ? "" : etfName) + " " + (indexName == null ? "" : indexName))
                .toUpperCase(Locale.ROOT);
        if (!combined.isBlank()
                && SAFE_HAVEN_NAME.matcher(combined).matches()
                && !GOLD_EQUITY_EXCEPTION.matcher(combined).matches()) {
            return BUCKET_SAFE_HAVEN;
        }
        if ("sector".equals(cat) || "theme".equals(cat) || "strategy".equals(cat) || "overseas".equals(cat)) {
            return BUCKET_SECTOR_THEME;
        }
        if (!combined.isBlank()
                && BROAD_NAME.matcher(combined).matches()
                && !NON_BROAD_STYLE_HINT.matcher(combined).matches()) {
            return BUCKET_BROAD_SUPPORT;
        }
        return BUCKET_SECTOR_THEME;
    }

    public static String bucketLabel(String bucket) {
        if (BUCKET_BROAD_SUPPORT.equals(bucket)) return "宽基护盘观察池";
        if (BUCKET_SAFE_HAVEN.equals(bucket)) return "固收/商品避险";
        return "行业与主题 ETF";
    }

    public static boolean isCoreSupportBroad(@Nullable String etfCode) {
        return etfCode != null && CORE_SUPPORT_BROAD_SET.contains(etfCode.trim());
    }

    /**
     * T+0 盘中/收盘客观指纹判定：评估当日放量是全市场内生扩散，还是高度集中于大宽基与权重的护盘特征。
     */
    public static Verdict evaluateT0Fingerprint(
            @Nullable BigDecimal totalAmount,
            @Nullable BigDecimal prevTotalAmount,
            @Nullable BigDecimal vsMa20Ratio,
            @Nullable BigDecimal upRatioPct,
            @Nullable BigDecimal styleSpreadPct,
            @Nullable BigDecimal csi1000PctChange,
            @Nullable BigDecimal coreBroadVsMa20,
            @Nullable BigDecimal coreBroadSharePct,
            @Nullable BigDecimal coreBroadAvgPremiumPct) {
        boolean expandedVsPrev = totalAmount != null && prevTotalAmount != null
                && totalAmount.compareTo(prevTotalAmount) > 0;
        boolean expandedVsMa20 = vsMa20Ratio != null && vsMa20Ratio.doubleValue() >= 1.05;
        boolean significantExpand = expandedVsMa20
                || (expandedVsPrev && MarketFlowRules.pctDelta(totalAmount, prevTotalAmount) != null
                && MarketFlowRules.pctDelta(totalAmount, prevTotalAmount).doubleValue() >= 3.0);

        boolean broadSurge = (coreBroadVsMa20 != null && coreBroadVsMa20.doubleValue() >= 1.65)
                || (coreBroadSharePct != null && coreBroadSharePct.doubleValue() >= 4.20)
                || (coreBroadVsMa20 != null && coreBroadVsMa20.doubleValue() >= 1.35
                && coreBroadAvgPremiumPct != null && coreBroadAvgPremiumPct.doubleValue() >= 0.20);

        double up = upRatioPct == null ? Double.NaN : upRatioPct.doubleValue();
        double spread = styleSpreadPct == null ? Double.NaN : styleSpreadPct.doubleValue();
        double c1000 = csi1000PctChange == null ? Double.NaN : csi1000PctChange.doubleValue();

        boolean strongBreadth = !Double.isNaN(up) && up >= 55.0;
        boolean weakBreadth = !Double.isNaN(up) && up < 45.0;
        boolean weightOnlyDivergence = !Double.isNaN(spread) && spread >= 1.0
                && (weakBreadth || (!Double.isNaN(c1000) && c1000 < 0));

        // 1) 核心宽基显著异动放量：根据宽度与中小盘是否同步跟进，严格区分「疑似护盘托举」vs「宽基+内生共振」
        if (broadSurge) {
            if (strongBreadth && (Double.isNaN(c1000) || c1000 > 0) && (Double.isNaN(spread) || spread < 1.2)) {
                return new Verdict(
                        T0_RESONANCE_EXPAND,
                        "宽基+内生共振",
                        "resonance",
                        buildT0Note("核心宽基显著放量且全市场宽度与中小盘同步走强，呈宽基与内生资金共振特征",
                                upRatioPct, coreBroadVsMa20, coreBroadSharePct, styleSpreadPct));
            }
            if (weakBreadth || weightOnlyDivergence) {
                return new Verdict(
                        T0_SUPPORT_LED,
                        "疑似护盘托举",
                        "support",
                        buildT0Note("核心宽基 ETF 异常放量但全市场上涨宽度偏弱/小盘掉队，呈权重托底特征（待次日 09:05 官方份额验真）",
                                upRatioPct, coreBroadVsMa20, coreBroadSharePct, styleSpreadPct));
            }
        }

        // 2) 即使缺核心宽基成交基线，显著放量却出现“拉沪深300压中证1000 + 宽度<40%”也标明权重护盘分化
        if (significantExpand && !Double.isNaN(up) && up < 40.0 && !Double.isNaN(spread) && spread >= 1.2) {
            return new Verdict(
                    T0_SUPPORT_LED,
                    "疑似权重托举",
                    "support",
                    buildT0Note("两市放量但呈现明显大盘权重护指数、多数个股偏弱结构",
                            upRatioPct, coreBroadVsMa20, coreBroadSharePct, styleSpreadPct));
        }

        // 3) 放量 + 全市场宽度走强（且无权重单边挤压） -> 内生扩散放量（真量能）
        if ((significantExpand || expandedVsPrev) && strongBreadth) {
            return new Verdict(
                    T0_ORGANIC_EXPAND,
                    "内生扩散放量",
                    "organic",
                    buildT0Note("放量伴随较高上涨家数占比，非大宽基独角戏，属市场内生风险偏好回升",
                            upRatioPct, coreBroadVsMa20, coreBroadSharePct, styleSpreadPct));
        }

        // 4) 放量但宽度中性或偏弱 -> 局部结构放量/存量博弈
        if (significantExpand) {
            return new Verdict(
                    T0_LOCAL_ROTATION,
                    "局部结构放量",
                    "mixed",
                    buildT0Note("成交额抬升但全市场上涨扩散有限，资金偏向局部热点轮动或分歧换手",
                            upRatioPct, coreBroadVsMa20, coreBroadSharePct, styleSpreadPct));
        }

        return new Verdict(
                T0_SHRINK_CALM,
                "缩量/温和常态",
                "calm",
                buildT0Note("当日量能相对前日或 20 日均量处于温和/收缩状态",
                        upRatioPct, coreBroadVsMa20, coreBroadSharePct, styleSpreadPct));
    }

    /**
     * T+1 次日早间（09:05）官方真钱验真：结合宽基护盘池净申赎、行业主题 ETF 净申赎与两融融资净买入判定资金属性。
     * 若全部官方 T+1 字段均缺失，返回 {@code null}。
     */
    @Nullable
    public static Verdict evaluateT1Official(
            @Nullable BigDecimal broadEtfNetFlow,
            @Nullable BigDecimal sectorEtfNetFlow,
            @Nullable BigDecimal marginNetBuy,
            @Nullable BigDecimal upRatioPct) {
        if (broadEtfNetFlow == null && sectorEtfNetFlow == null && marginNetBuy == null) {
            return null;
        }
        BigDecimal organic = sumNonNull(sectorEtfNetFlow, marginNetBuy);
        double broadYi = toYiDouble(broadEtfNetFlow);
        double sectorYi = toYiDouble(sectorEtfNetFlow);
        double marginYi = toYiDouble(marginNetBuy);
        double organicYi = toYiDouble(organic);
        double up = upRatioPct == null ? Double.NaN : upRatioPct.doubleValue();

        boolean broadStrongIn = !Double.isNaN(broadYi) && broadYi >= 25.0;
        boolean broadStrongOut = !Double.isNaN(broadYi) && broadYi <= -20.0;

        boolean organicStrongIn = (!Double.isNaN(organicYi) && organicYi >= 20.0)
                || (!Double.isNaN(sectorYi) && sectorYi >= 8.0 && (Double.isNaN(marginYi) || marginYi >= -5.0))
                || (!Double.isNaN(marginYi) && marginYi >= 25.0 && (Double.isNaN(sectorYi) || sectorYi >= -5.0));
        boolean organicWeakOrOut = (!Double.isNaN(organicYi) && organicYi <= 0.0)
                || (!Double.isNaN(sectorYi) && sectorYi <= -5.0 && (Double.isNaN(marginYi) || marginYi <= 5.0));
        boolean organicStrongOut = (!Double.isNaN(organicYi) && organicYi <= -20.0)
                || (!Double.isNaN(sectorYi) && sectorYi <= -10.0 && !Double.isNaN(marginYi) && marginYi <= -10.0);

        // 1) 宽基独托：大宽基巨额净申购，但行业主题 ETF / 融资盘未跟进甚至流出（或宽度偏弱）
        if (broadStrongIn && (organicWeakOrOut || (!Double.isNaN(up) && up < 45.0 && !organicStrongIn))) {
            return new Verdict(
                    T1_VERIFIED_SUPPORT_SOLO,
                    "实锤宽基独托",
                    "support",
                    formatT1Summary("官方终值显示大宽基巨额净申购但行业 ETF 与两融未同步进场，属典型托底护盘特征",
                            broadEtfNetFlow, sectorEtfNetFlow, marginNetBuy));
        }

        // 2) 共振进场：宽基大买 + 内生资金（行业 ETF / 融资盘）同步净流入
        if (broadStrongIn && organicStrongIn) {
            return new Verdict(
                    T1_VERIFIED_RESONANCE,
                    "实锤共振进场",
                    "resonance",
                    formatT1Summary("宽基 ETF 与行业主题/两融资金双线显著净流入，资金合力较强",
                            broadEtfNetFlow, sectorEtfNetFlow, marginNetBuy));
        }

        // 3) 内生真进场：不靠宽基硬撑，行业主题 ETF 与两融融资主动净流入
        if (organicStrongIn) {
            return new Verdict(
                    T1_VERIFIED_ORGANIC,
                    "实锤内生进场",
                    "organic",
                    formatT1Summary("行业主题 ETF 与两融资金主导净流入，属市场主动风险偏好提升带动的真量能",
                            broadEtfNetFlow, sectorEtfNetFlow, marginNetBuy));
        }

        // 4) 双线净流出/兑现
        if ((broadStrongOut && (organicWeakOrOut || Double.isNaN(organicYi)))
                || organicStrongOut
                || (!Double.isNaN(broadYi) && !Double.isNaN(organicYi) && (broadYi + organicYi) <= -45.0)) {
            return new Verdict(
                    T1_VERIFIED_EXIT,
                    "资金净流出/兑现",
                    "exit",
                    formatT1Summary("官方份额或两融呈明显净流出，增量承接偏弱",
                            broadEtfNetFlow, sectorEtfNetFlow, marginNetBuy));
        }

        return new Verdict(
                T1_VERIFIED_BALANCED,
                "申赎均衡/存量博弈",
                "calm",
                formatT1Summary("宽基与行业/两融申赎幅度均较温和，以存量换手为主",
                        broadEtfNetFlow, sectorEtfNetFlow, marginNetBuy));
    }

    /**
     * 按时间正序计算完整的每日量能成色历史台账及最近 5/20 日资金接力演变摘要。
     */
    public static VolumeQualityOverview buildOverview(List<DailyInput> chronologicalInputs) {
        if (chronologicalInputs == null || chronologicalInputs.isEmpty()) {
            return new VolumeQualityOverview(
                    null, null,
                    new RelayTrend(RELAY_STOCK_GAME, "样本积累中", "calm", "尚无足够交易日历史，待数据同步后自动计算"),
                    null, null, null, null, null,
                    null, null, null, null, null,
                    List.of(), List.of());
        }

        List<VolumeQualityDay> days = new ArrayList<>(chronologicalInputs.size());
        for (DailyInput in : chronologicalInputs) {
            BigDecimal amountDelta = (in.totalAmount() != null && in.prevTotalAmount() != null)
                    ? in.totalAmount().subtract(in.prevTotalAmount()) : null;
            BigDecimal vsMa20 = MarketFlowRules.safeRatio(in.totalAmount(), in.totalAmountMa20(), 2);
            BigDecimal coreBroadVsMa20 = MarketFlowRules.safeRatio(in.coreBroadTurnover(), in.coreBroadTurnoverMa20(), 2);
            BigDecimal coreBroadSharePct = (in.coreBroadTurnover() != null && in.totalAmount() != null
                    && in.totalAmount().signum() > 0)
                    ? in.coreBroadTurnover().multiply(HUNDRED).divide(in.totalAmount(), 2, RoundingMode.HALF_UP)
                    : null;
            BigDecimal styleSpread = (in.hs300PctChange() != null && in.csi1000PctChange() != null)
                    ? in.hs300PctChange().subtract(in.csi1000PctChange()).setScale(2, RoundingMode.HALF_UP)
                    : null;
            BigDecimal organicNet = sumNonNull(in.sectorEtfNetFlow(), in.marginNetBuy());

            Verdict t0 = evaluateT0Fingerprint(
                    in.totalAmount(), in.prevTotalAmount(), vsMa20,
                    in.upRatioPct(), styleSpread, in.csi1000PctChange(),
                    coreBroadVsMa20, coreBroadSharePct, in.coreBroadAvgPremiumPct());
            Verdict t1 = evaluateT1Official(
                    in.broadEtfNetFlow(), in.sectorEtfNetFlow(), in.marginNetBuy(), in.upRatioPct());
            boolean verified = t1 != null;
            Verdict eff = verified ? t1 : t0;

            days.add(new VolumeQualityDay(
                    in.tradeDate().toString(),
                    in.totalAmount(),
                    amountDelta,
                    vsMa20,
                    in.shPctChange(),
                    in.upRatioPct(),
                    in.hs300PctChange(),
                    in.csi1000PctChange(),
                    styleSpread,
                    in.coreBroadTurnover(),
                    coreBroadSharePct,
                    coreBroadVsMa20,
                    in.coreBroadAvgPremiumPct(),
                    in.broadEtfNetFlow(),
                    in.sectorEtfNetFlow(),
                    in.safeHavenEtfNetFlow(),
                    in.marginNetBuy(),
                    organicNet,
                    t0.code(), t0.label(), t0.tone(), t0.summary(),
                    t1 == null ? null : t1.code(),
                    t1 == null ? null : t1.label(),
                    t1 == null ? null : t1.tone(),
                    t1 == null ? null : t1.summary(),
                    eff.code(), eff.label(), eff.tone(), eff.summary(),
                    verified
            ));
        }

        VolumeQualityDay latest = days.get(days.size() - 1);
        VolumeQualityDay latestVerified = null;
        for (int i = days.size() - 1; i >= 0; i--) {
            if (days.get(i).verifiedByT1()) {
                latestVerified = days.get(i);
                break;
            }
        }

        // 基于已有官方 T+1 数据的交易日汇总近 5 日 / 近 20 日宽基 vs 内生资金
        List<VolumeQualityDay> verifiedDays = days.stream().filter(VolumeQualityDay::verifiedByT1).toList();
        BigDecimal broad5D = sumTail(verifiedDays.stream().map(VolumeQualityDay::broadEtfNetFlow).toList(), 5);
        BigDecimal sector5D = sumTail(verifiedDays.stream().map(VolumeQualityDay::sectorEtfNetFlow).toList(), 5);
        BigDecimal safeHaven5D = sumTail(verifiedDays.stream().map(VolumeQualityDay::safeHavenEtfNetFlow).toList(), 5);
        BigDecimal margin5D = sumTail(verifiedDays.stream().map(VolumeQualityDay::marginNetBuy).toList(), 5);
        BigDecimal organic5D = sumTail(verifiedDays.stream().map(VolumeQualityDay::organicNetFlow).toList(), 5);

        BigDecimal broad20D = sumTail(verifiedDays.stream().map(VolumeQualityDay::broadEtfNetFlow).toList(), 20);
        BigDecimal sector20D = sumTail(verifiedDays.stream().map(VolumeQualityDay::sectorEtfNetFlow).toList(), 20);
        BigDecimal safeHaven20D = sumTail(verifiedDays.stream().map(VolumeQualityDay::safeHavenEtfNetFlow).toList(), 20);
        BigDecimal margin20D = sumTail(verifiedDays.stream().map(VolumeQualityDay::marginNetBuy).toList(), 20);
        BigDecimal organic20D = sumTail(verifiedDays.stream().map(VolumeQualityDay::organicNetFlow).toList(), 20);

        RelayTrend relay = evaluateRelayTrend(days, broad5D, organic5D, sector5D, margin5D);

        int recentStart = Math.max(0, days.size() - 10);
        List<VolumeQualityDay> recent10 = List.copyOf(days.subList(recentStart, days.size()));

        return new VolumeQualityOverview(
                latest,
                latestVerified,
                relay,
                broad5D, sector5D, safeHaven5D, margin5D, organic5D,
                broad20D, sector20D, safeHaven20D, margin20D, organic20D,
                recent10,
                List.copyOf(days)
        );
    }

    /**
     * 识别近 5~10 日资金演变接力状态（区分“托底→内生接棒”“内生持续进场”“宽基持续独托”“双线撤退”）。
     */
    public static RelayTrend evaluateRelayTrend(
            List<VolumeQualityDay> days,
            @Nullable BigDecimal broad5D,
            @Nullable BigDecimal organic5D,
            @Nullable BigDecimal sector5D,
            @Nullable BigDecimal margin5D) {
        if (days == null || days.isEmpty()) {
            return new RelayTrend(RELAY_STOCK_GAME, "样本积累中", "calm", "待积累足够历史交易日后自动评估近期演变");
        }
        int n = days.size();
        List<VolumeQualityDay> last5 = days.subList(Math.max(0, n - 5), n);
        List<VolumeQualityDay> prevWindow = days.subList(Math.max(0, n - 8), Math.max(0, n - 2));
        List<VolumeQualityDay> last2 = days.subList(Math.max(0, n - 2), n);

        boolean hadEarlierSupport = prevWindow.stream().anyMatch(d ->
                T1_VERIFIED_SUPPORT_SOLO.equals(d.effectiveCode()) || T0_SUPPORT_LED.equals(d.effectiveCode()));
        boolean latestOrganicOrResonance = last2.stream().anyMatch(d ->
                T1_VERIFIED_ORGANIC.equals(d.effectiveCode())
                        || T1_VERIFIED_RESONANCE.equals(d.effectiveCode())
                        || T0_ORGANIC_EXPAND.equals(d.effectiveCode())
                        || T0_RESONANCE_EXPAND.equals(d.effectiveCode()));

        long supportCount5 = last5.stream().filter(d ->
                T1_VERIFIED_SUPPORT_SOLO.equals(d.effectiveCode()) || T0_SUPPORT_LED.equals(d.effectiveCode())).count();
        long organicCount5 = last5.stream().filter(d ->
                T1_VERIFIED_ORGANIC.equals(d.effectiveCode())
                        || T1_VERIFIED_RESONANCE.equals(d.effectiveCode())
                        || T0_ORGANIC_EXPAND.equals(d.effectiveCode())
                        || T0_RESONANCE_EXPAND.equals(d.effectiveCode())).count();

        double b5 = toYiDouble(broad5D);
        double o5 = toYiDouble(organic5D);

        if (hadEarlierSupport && latestOrganicOrResonance && (Double.isNaN(o5) || o5 > 0)) {
            return new RelayTrend(
                    RELAY_SUPPORT_TO_ORGANIC,
                    "托底→内生接棒",
                    "resonance",
                    formatRelayText("前序交易日出现宽基托底后，最近 1–2 日行业/内生资金开始转强接力",
                            broad5D, sector5D, margin5D));
        }

        if ((!Double.isNaN(b5) && b5 >= 40.0 && !Double.isNaN(o5) && o5 <= 0.0)
                || (supportCount5 >= 2 && organicCount5 == 0 && (Double.isNaN(o5) || o5 <= 10.0))) {
            return new RelayTrend(
                    RELAY_SUPPORT_SOLO_STREAK,
                    "宽基持续独托·内生偏弱",
                    "support",
                    formatRelayText("近 5 日增量主要来自大宽基申购托举，行业 ETF 与两融未形成同步净流入",
                            broad5D, sector5D, margin5D));
        }

        if ((!Double.isNaN(o5) && o5 >= 40.0 && organicCount5 >= 2)
                || organicCount5 >= 3) {
            return new RelayTrend(
                    RELAY_ORGANIC_CONTINUOUS,
                    "内生资金持续进场",
                    "organic",
                    formatRelayText("近 5 日行业主题 ETF 与两融持续偏暖、上涨宽度配合良好，属内生增量主升阶段",
                            broad5D, sector5D, margin5D));
        }

        if ((!Double.isNaN(b5) && b5 <= -25.0 && !Double.isNaN(o5) && o5 <= -25.0)
                || (!Double.isNaN(o5) && o5 <= -50.0)) {
            return new RelayTrend(
                    RELAY_CAPITAL_OUTFLOW,
                    "双线净流出·偏好收缩",
                    "exit",
                    formatRelayText("近 5 日宽基与内生资金整体偏净流出，场外增量进场意愿偏低",
                            broad5D, sector5D, margin5D));
        }

        return new RelayTrend(
                RELAY_STOCK_GAME,
                "存量轮动/拉锯观察",
                "calm",
                formatRelayText("近 5 日宽基与内生资金互有进出，未出现单边托底或持续增量趋势",
                        broad5D, sector5D, margin5D));
    }

    /** 按三大资金属性桶汇总指定日的 ETF 净申赎概览（宽基护盘池 / 行业与主题 / 固收商品避险）。 */
    public static List<EtfBucketSummary> summarizeBuckets(List<EtfFlowItem> items) {
        Map<String, List<EtfFlowItem>> grouped = new LinkedHashMap<>();
        grouped.put(BUCKET_SECTOR_THEME, new ArrayList<>());
        grouped.put(BUCKET_BROAD_SUPPORT, new ArrayList<>());
        grouped.put(BUCKET_SAFE_HAVEN, new ArrayList<>());
        if (items != null) {
            for (EtfFlowItem item : items) {
                String b = item.bucket() != null ? item.bucket()
                        : classifyEtfBucket(item.etfCode(), item.category(), item.etfName(), item.indexName());
                grouped.computeIfAbsent(b, k -> new ArrayList<>()).add(item);
            }
        }
        List<EtfBucketSummary> out = new ArrayList<>(3);
        for (Map.Entry<String, List<EtfFlowItem>> e : grouped.entrySet()) {
            List<EtfFlowItem> list = e.getValue();
            out.add(new EtfBucketSummary(
                    e.getKey(),
                    bucketLabel(e.getKey()),
                    list.size(),
                    sumList(list.stream().map(EtfFlowItem::estNetFlow1D).toList()),
                    sumList(list.stream().map(EtfFlowItem::estNetFlow5D).toList()),
                    sumList(list.stream().map(EtfFlowItem::estNetFlow20D).toList()),
                    sumList(list.stream().map(EtfFlowItem::turnoverAmount).toList())
            ));
        }
        return List.copyOf(out);
    }

    @Nullable
    static BigDecimal sumNonNull(@Nullable BigDecimal a, @Nullable BigDecimal b) {
        if (a == null && b == null) return null;
        return (a == null ? BigDecimal.ZERO : a).add(b == null ? BigDecimal.ZERO : b);
    }

    @Nullable
    private static BigDecimal sumList(List<BigDecimal> values) {
        BigDecimal sum = BigDecimal.ZERO;
        int cnt = 0;
        for (BigDecimal v : values) {
            if (v != null) {
                sum = sum.add(v);
                cnt++;
            }
        }
        return cnt == 0 ? null : sum;
    }

    @Nullable
    private static BigDecimal sumTail(List<BigDecimal> values, int window) {
        return MarketFlowRules.sumLast(values, window);
    }

    private static double toYiDouble(@Nullable BigDecimal yuan) {
        if (yuan == null) return Double.NaN;
        return yuan.divide(YI, 4, RoundingMode.HALF_UP).doubleValue();
    }

    private static String fmtSignedYi(@Nullable BigDecimal yuan) {
        if (yuan == null) return "—";
        BigDecimal yi = yuan.divide(YI, 1, RoundingMode.HALF_UP);
        return (yi.signum() > 0 ? "+" : "") + yi + "亿";
    }

    private static String buildT0Note(
            String headline,
            @Nullable BigDecimal upRatioPct,
            @Nullable BigDecimal coreBroadVsMa20,
            @Nullable BigDecimal coreBroadSharePct,
            @Nullable BigDecimal styleSpreadPct) {
        List<String> parts = new ArrayList<>();
        if (upRatioPct != null) {
            parts.add("上涨占比 " + upRatioPct.setScale(1, RoundingMode.HALF_UP) + "%");
        }
        if (coreBroadVsMa20 != null) {
            parts.add("核心宽基量比 " + coreBroadVsMa20.setScale(2, RoundingMode.HALF_UP) + "x");
        }
        if (coreBroadSharePct != null) {
            parts.add("宽基成交占比 " + coreBroadSharePct.setScale(1, RoundingMode.HALF_UP) + "%");
        }
        if (styleSpreadPct != null) {
            String sign = styleSpreadPct.signum() > 0 ? "+" : "";
            parts.add("沪深300-中证1000 " + sign + styleSpreadPct.setScale(2, RoundingMode.HALF_UP) + "%");
        }
        return parts.isEmpty() ? headline : headline + "（" + String.join(" · ", parts) + "）";
    }

    private static String formatT1Summary(
            String headline,
            @Nullable BigDecimal broad,
            @Nullable BigDecimal sector,
            @Nullable BigDecimal margin) {
        return headline + "（宽基 " + fmtSignedYi(broad)
                + " · 行业ETF " + fmtSignedYi(sector)
                + " · 融资 " + fmtSignedYi(margin) + "）";
    }

    private static String formatRelayText(
            String headline,
            @Nullable BigDecimal broad5D,
            @Nullable BigDecimal sector5D,
            @Nullable BigDecimal margin5D) {
        return headline + "（近5日：宽基 " + fmtSignedYi(broad5D)
                + " / 行业ETF " + fmtSignedYi(sector5D)
                + " / 融资 " + fmtSignedYi(margin5D) + "）";
    }
}

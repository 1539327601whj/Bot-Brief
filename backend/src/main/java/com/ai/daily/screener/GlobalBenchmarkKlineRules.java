package com.ai.daily.screener;

import com.ai.daily.screener.GlobalBenchmarkKlineDTO.DailyBarView;
import com.ai.daily.screener.GlobalBenchmarkKlineDTO.GlobalBenchmarkKlineView;
import com.ai.daily.screener.GlobalBenchmarkKlineDTO.PeHorizonWindow;
import com.ai.daily.screener.GlobalBenchmarkKlineDTO.PeValuationSummary;
import com.ai.daily.screener.GlobalBenchmarkKlineDTO.PositionTrendDiagnosis;
import com.ai.daily.screener.GlobalBenchmarkKlineDTO.RelatedEtfLink;
import com.ai.daily.screener.GlobalBenchmarkKlineRepository.DailyBarRow;
import com.ai.daily.screener.MarketPulseDTO.GlobalBenchmarkCard;
import com.ai.daily.screener.MarketPulseRuleEngine.GlobalSpec;
import com.ai.daily.screener.v2.Quantiles;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * 全球跨市场风向日 K 均线、多周期历史分位与趋势纯函数引擎（零 I/O、100% 确定性可单测）。
 */
public final class GlobalBenchmarkKlineRules {

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final int TRADING_DAYS_3M = 66;
    private static final int TRADING_DAYS_1Y = 252;
    private static final int TRADING_DAYS_3Y = 756;
    private static final int TRADING_DAYS_5Y = 1260;
    /** 允许把当日实时报价拼装为最新预览柱的最大日历间隔（14 天可覆盖春节/国庆长假，超过说明历史日 K 存在长断档，严禁强拼伪造单日断崖柱）。 */
    static final int MAX_LIVE_BRIDGE_CALENDAR_DAYS = 14;

    private static final Map<String, List<RelatedEtfLink>> RELATED_ETFS = buildRelatedEtfs();

    private GlobalBenchmarkKlineRules() {}

    private static Map<String, List<RelatedEtfLink>> buildRelatedEtfs() {
        Map<String, List<RelatedEtfLink>> m = new LinkedHashMap<>();
        m.put("usIXIC", List.of(
                new RelatedEtfLink("513100", "纳指ETF国泰", "直接跟踪纳斯达克100"),
                new RelatedEtfLink("515070", "人工智能ETF", "美股科技/AI 情绪映射"),
                new RelatedEtfLink("512480", "半导体ETF", "全球科技风险偏好联动")));
        m.put("usINX", List.of(
                new RelatedEtfLink("513500", "标普500ETF博时", "直接跟踪标普500")));
        m.put("gb_sox", List.of(
                new RelatedEtfLink("588170", "科创半导体ETF华夏", "全球半导体产业链直接风向"),
                new RelatedEtfLink("512480", "半导体ETF国联安", "芯片板块隔夜强关联"),
                new RelatedEtfLink("588000", "科创50ETF华夏", "硬科技芯片权重较高")));
        m.put("usHXC", List.of(
                new RelatedEtfLink("513050", "中概互联网ETF易方达", "中概 ADR 核心映射"),
                new RelatedEtfLink("513180", "恒生科技ETF华夏", "港股科网同步定价锚")));
        m.put("hkHSI", List.of(
                new RelatedEtfLink("513180", "恒生科技ETF华夏", "港股整体风险偏好"),
                new RelatedEtfLink("510300", "沪深300ETF华泰柏瑞", "A/H 大盘蓝筹外资联动")));
        m.put("hkHSTECH", List.of(
                new RelatedEtfLink("513180", "恒生科技ETF华夏", "直接跟踪恒生科技指数"),
                new RelatedEtfLink("513050", "中概互联网ETF易方达", "核心互联网成分高度重合")));
        m.put("znb_NKY", List.of(
                new RelatedEtfLink("513520", "日经ETF华夏", "直接跟踪日经225（核对场内溢价）")));
        m.put("hf_CHA50CFD", List.of(
                new RelatedEtfLink("510300", "沪深300ETF华泰柏瑞", "A股核心蓝筹夜盘先手"),
                new RelatedEtfLink("510050", "上证50ETF华夏", "超大盘蓝筹高度重合")));
        m.put("hf_OIL", List.of(
                new RelatedEtfLink("159981", "能源化工ETF", "国际油价/地缘能源直接联动"),
                new RelatedEtfLink("518880", "黄金ETF华安", "战争/滞胀交易与油价交叉验证")));
        m.put("hf_GC", List.of(
                new RelatedEtfLink("518880", "黄金ETF华安", "直接跟踪黄金价格走势")));
        m.put("DINIW", List.of(
                new RelatedEtfLink("518880", "黄金ETF华安", "通常与美元强弱负相关"),
                new RelatedEtfLink("513180", "恒生科技ETF华夏", "美元走强易压制外资风险偏好")));
        m.put("fx_susdcnh", List.of(
                new RelatedEtfLink("510300", "沪深300ETF华泰柏瑞", "人民币走强偏利好核心蓝筹"),
                new RelatedEtfLink("513180", "恒生科技ETF华夏", "港股外资定价对汇率敏感")));
        return Collections.unmodifiableMap(m);
    }

    public static String normalizeRange(String rawRange) {
        if (rawRange == null || rawRange.isBlank()) return "1y";
        return switch (rawRange.trim().toLowerCase(Locale.ROOT)) {
            case "3m", "1y", "3y", "5y", "all" -> rawRange.trim().toLowerCase(Locale.ROOT);
            default -> "1y";
        };
    }

    public static int priceScaleOf(String symbol) {
        return "fx_susdcnh".equals(symbol) ? 4 : 2;
    }

    public static boolean isInverseChinaRisk(String symbol) {
        return "fx_susdcnh".equals(symbol) || "DINIW".equals(symbol);
    }

    public static List<RelatedEtfLink> relatedEtfsOf(String symbol) {
        return RELATED_ETFS.getOrDefault(symbol, List.of());
    }

    /**
     * 基于全历史升序日 K 与可选实时快照点位，计算全序列均线、多周期分位与客观位置趋势诊断（全球跨市场 12 项专用入口）。
     */
    public static GlobalBenchmarkKlineView buildView(
            GlobalSpec spec,
            String rangeInput,
            List<DailyBarRow> storedAsc,
            GlobalBenchmarkCard liveCard,
            boolean syncedOnDemand) {
        return buildInstrumentView(
                spec.symbol(),
                spec.name(),
                spec.regionTag(),
                rangeInput,
                priceScaleOf(spec.symbol()),
                storedAsc,
                liveCard,
                syncedOnDemand,
                isInverseChinaRisk(spec.symbol()),
                directionNoteOf(spec.symbol()),
                relatedEtfsOf(spec.symbol()));
    }

    /**
     * 通用全市场标的（A 股个股 / ETF / 指数 / 全球风向）全历史日 K 与多周期位置趋势诊断构建入口。
     */
    public static GlobalBenchmarkKlineView buildInstrumentView(
            String symbol,
            String name,
            String regionTag,
            String rangeInput,
            int priceScale,
            List<DailyBarRow> storedAsc,
            GlobalBenchmarkCard liveCard,
            boolean syncedOnDemand,
            boolean inverseChinaRisk,
            String customDirectionNote,
            List<RelatedEtfLink> relatedEtfs) {
        return buildInstrumentView(
                symbol, name, regionTag, rangeInput, priceScale, storedAsc, liveCard,
                syncedOnDemand, inverseChinaRisk, customDirectionNote, relatedEtfs, null);
    }

    /** 盘中实时报价的真实开/高/低/量覆盖（供 A 股/ETF/指数在开盘期间动态渲染完整当日实时 K 线，不污染收盘账本）。 */
    public record LiveBarOverride(
            BigDecimal openPrice,
            BigDecimal highPrice,
            BigDecimal lowPrice,
            BigDecimal volume
    ) {}

    /**
     * 通用全市场标的（A 股个股 / ETF / 指数 / 全球风向）全历史日 K、多周期位置趋势与 PE 估值构建入口。
     */
    public static GlobalBenchmarkKlineView buildInstrumentView(
            String symbol,
            String name,
            String regionTag,
            String rangeInput,
            int priceScale,
            List<DailyBarRow> storedAsc,
            GlobalBenchmarkCard liveCard,
            boolean syncedOnDemand,
            boolean inverseChinaRisk,
            String customDirectionNote,
            List<RelatedEtfLink> relatedEtfs,
            PeValuationSummary peValuation) {
        return buildInstrumentView(
                symbol, name, regionTag, rangeInput, priceScale, storedAsc, liveCard, null,
                syncedOnDemand, inverseChinaRisk, customDirectionNote, relatedEtfs, peValuation);
    }

    /**
     * 通用全市场标的（A 股个股 / ETF / 指数 / 全球风向）全历史日 K、盘中真实 OHLCV 实时叠加与 PE 估值构建入口。
     */
    public static GlobalBenchmarkKlineView buildInstrumentView(
            String symbol,
            String name,
            String regionTag,
            String rangeInput,
            int priceScale,
            List<DailyBarRow> storedAsc,
            GlobalBenchmarkCard liveCard,
            LiveBarOverride liveBar,
            boolean syncedOnDemand,
            boolean inverseChinaRisk,
            String customDirectionNote,
            List<RelatedEtfLink> relatedEtfs,
            PeValuationSummary peValuation) {
        String range = normalizeRange(rangeInput);
        int scale = Math.max(2, Math.min(4, priceScale));
        String dirNote = (customDirectionNote != null && !customDirectionNote.isBlank())
                ? customDirectionNote
                : "价格位置基于多周期历史前复权收盘分位与 MA20/MA60 均线结构综合刻画，适合辅助判断相对位置与趋势节奏。";
        List<RelatedEtfLink> safeRelated = relatedEtfs == null ? List.of() : relatedEtfs;

        List<DailyBarRow> working = new ArrayList<>(storedAsc == null ? List.of() : storedAsc);
        String source = working.isEmpty() ? "" : working.get(working.size() - 1).source();
        int totalStored = working.size();

        boolean liveGapSkipped = false;
        LocalDate skippedLiveDate = null;
        // 若有更鲜活的盘中/隔夜实时报价且日期不早于库内最后一日，拼装为当日动态预览柱（不改库）。
        // 若库内最后交易日与实时报价相隔超过 14 个自然日，则视为历史 K 线存在明显断档，严禁强行把今日实时价焊在旧日 K 右侧伪造单日大阴/大阳线。
        if (liveCard != null && liveCard.price() != null && liveCard.price().signum() > 0 && !working.isEmpty()) {
            DailyBarRow last = working.get(working.size() - 1);
            LocalDate liveDate = parseLiveDate(liveCard.quoteTime(), last.tradeDate());
            if (liveDate != null && !liveDate.isBefore(last.tradeDate())) {
                long gapDays = ChronoUnit.DAYS.between(last.tradeDate(), liveDate);
                BigDecimal lp = liveCard.price().setScale(scale, RoundingMode.HALF_UP);
                if (liveDate.equals(last.tradeDate())) {
                    BigDecimal open = (liveBar != null && liveBar.openPrice() != null && liveBar.openPrice().signum() > 0)
                            ? liveBar.openPrice().setScale(scale, RoundingMode.HALF_UP) : last.openPrice();
                    BigDecimal hi = last.highPrice().max(lp).max(open);
                    if (liveBar != null && liveBar.highPrice() != null && liveBar.highPrice().signum() > 0) {
                        hi = hi.max(liveBar.highPrice().setScale(scale, RoundingMode.HALF_UP));
                    }
                    BigDecimal lo = last.lowPrice().min(lp).min(open);
                    if (liveBar != null && liveBar.lowPrice() != null && liveBar.lowPrice().signum() > 0) {
                        lo = lo.min(liveBar.lowPrice().setScale(scale, RoundingMode.HALF_UP));
                    }
                    BigDecimal vol = last.volume();
                    if (liveBar != null && liveBar.volume() != null && liveBar.volume().signum() > 0) {
                        vol = (vol == null || liveBar.volume().compareTo(vol) > 0) ? liveBar.volume() : vol;
                    }
                    BigDecimal pct = liveCard.pctChange() != null ? liveCard.pctChange() : last.pctChange();
                    working.set(working.size() - 1, new DailyBarRow(
                            last.symbol(), liveDate, open, hi, lo, lp,
                            vol, pct, last.source(), last.fetchedAt()));
                } else if (gapDays <= MAX_LIVE_BRIDGE_CALENDAR_DAYS) {
                    BigDecimal prevC = last.closePrice();
                    BigDecimal open = (liveBar != null && liveBar.openPrice() != null && liveBar.openPrice().signum() > 0)
                            ? liveBar.openPrice().setScale(scale, RoundingMode.HALF_UP) : prevC;
                    BigDecimal hi = open.max(lp);
                    if (liveBar != null && liveBar.highPrice() != null && liveBar.highPrice().signum() > 0) {
                        hi = hi.max(liveBar.highPrice().setScale(scale, RoundingMode.HALF_UP));
                    }
                    BigDecimal lo = open.min(lp);
                    if (liveBar != null && liveBar.lowPrice() != null && liveBar.lowPrice().signum() > 0) {
                        lo = lo.min(liveBar.lowPrice().setScale(scale, RoundingMode.HALF_UP));
                    }
                    BigDecimal vol = (liveBar != null && liveBar.volume() != null && liveBar.volume().signum() > 0)
                            ? liveBar.volume() : null;
                    BigDecimal pct = liveCard.pctChange();
                    if (pct == null && prevC != null && prevC.signum() > 0) {
                        pct = lp.subtract(prevC).multiply(HUNDRED).divide(prevC, 2, RoundingMode.HALF_UP);
                    }
                    working.add(new DailyBarRow(
                            symbol, liveDate, open, hi, lo, lp,
                            vol, pct, source, last.fetchedAt()));
                } else {
                    liveGapSkipped = true;
                    skippedLiveDate = liveDate;
                }
            }
        }

        if (working.isEmpty()) {
            PositionTrendDiagnosis emptyDiag = new PositionTrendDiagnosis(
                    "UNKNOWN", "暂无历史日K", "UNKNOWN", "趋势待定",
                    null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                    inverseChinaRisk, dirNote,
                    "暂未获取到该标的的历史日 K，请稍后重试或检查代码是否正确。");
            return new GlobalBenchmarkKlineView(
                    symbol, name, regionTag, range, scale,
                    liveCard == null ? null : liveCard.price(),
                    liveCard == null ? null : liveCard.pctChange(),
                    null, null,
                    liveCard == null ? null : liveCard.quoteTime(),
                    0, source, syncedOnDemand, emptyDiag, peValuation, safeRelated,
                    List.of(), GlobalBenchmarkKlineDTO.DISCLAIMER);
        }

        // 全序列计算 MA5 / MA20 / MA60（确保裁剪区间首日也有完整均线）
        int n = working.size();
        BigDecimal[] closes = new BigDecimal[n];
        for (int i = 0; i < n; i++) closes[i] = working.get(i).closePrice();

        BigDecimal[] ma5 = rollingSma(closes, 5, scale);
        BigDecimal[] ma20 = rollingSma(closes, 20, scale);
        BigDecimal[] ma60 = rollingSma(closes, 60, scale);

        int keepCount = switch (range) {
            case "3m" -> Math.min(n, TRADING_DAYS_3M);
            case "1y" -> Math.min(n, TRADING_DAYS_1Y);
            case "3y" -> Math.min(n, TRADING_DAYS_3Y);
            case "5y" -> Math.min(n, TRADING_DAYS_5Y);
            default -> n; // all
        };
        int startIdx = Math.max(0, n - keepCount);
        List<DailyBarView> views = new ArrayList<>(n - startIdx);
        for (int i = startIdx; i < n; i++) {
            DailyBarRow r = working.get(i);
            views.add(new DailyBarView(
                    r.tradeDate().toString(),
                    r.openPrice().setScale(scale, RoundingMode.HALF_UP),
                    r.highPrice().setScale(scale, RoundingMode.HALF_UP),
                    r.lowPrice().setScale(scale, RoundingMode.HALF_UP),
                    r.closePrice().setScale(scale, RoundingMode.HALF_UP),
                    r.volume() == null ? null : r.volume().setScale(0, RoundingMode.HALF_UP),
                    r.pctChange() == null ? null : r.pctChange().setScale(2, RoundingMode.HALF_UP),
                    ma5[i], ma20[i], ma60[i]));
        }

        DailyBarRow latest = working.get(n - 1);
        BigDecimal latestClose = (liveGapSkipped && liveCard != null && liveCard.price() != null && liveCard.price().signum() > 0)
                ? liveCard.price().setScale(scale, RoundingMode.HALF_UP)
                : latest.closePrice().setScale(scale, RoundingMode.HALF_UP);
        BigDecimal latestPct = (liveGapSkipped && liveCard != null && liveCard.pctChange() != null)
                ? liveCard.pctChange().setScale(2, RoundingMode.HALF_UP)
                : (latest.pctChange() == null ? null : latest.pctChange().setScale(2, RoundingMode.HALF_UP));

        PositionTrendDiagnosis diag = diagnose(
                name, working, ma5[n - 1], ma20[n - 1], ma60[n - 1], scale, inverseChinaRisk, dirNote);
        if (liveGapSkipped) {
            diag = new PositionTrendDiagnosis(
                    diag.positionKey(), diag.positionLabel(), diag.trendKey(), diag.trendLabel(),
                    diag.percentile1Y(), diag.percentile3Y(), diag.percentile5Y(), diag.percentileAll(),
                    diag.high1Y(), diag.low1Y(), diag.drawdownFrom1YHighPct(), diag.reboundFrom1YLowPct(),
                    diag.change5dPct(), diag.change20dPct(), diag.change60dPct(),
                    diag.ma5(), diag.ma20(), diag.ma60(),
                    diag.inverseChinaRisk(), diag.directionNote(),
                    diag.summary() + "（提示：当前历史日 K 仅同步至 " + latest.tradeDate()
                            + "，与 " + skippedLiveDate + " 实时报价存在较长断档，已跳过拼接当日 K 线以防失真。）",
                    diag.reboundBasePrice(), diag.reboundBaseDate(), diag.reboundFromPostHigh());
        }

        return new GlobalBenchmarkKlineView(
                symbol,
                name,
                regionTag,
                range,
                scale,
                latestClose,
                latestPct,
                working.get(0).tradeDate().toString(),
                latest.tradeDate().toString(),
                liveCard == null ? null : liveCard.quoteTime(),
                totalStored,
                source,
                syncedOnDemand,
                diag,
                peValuation,
                safeRelated,
                views,
                GlobalBenchmarkKlineDTO.DISCLAIMER);
    }

    private static PositionTrendDiagnosis diagnose(
            String displayName,
            List<DailyBarRow> asc,
            BigDecimal ma5,
            BigDecimal ma20,
            BigDecimal ma60,
            int scale,
            boolean inverse,
            String dirNote) {
        int n = asc.size();
        BigDecimal latest = asc.get(n - 1).closePrice();

        BigDecimal pct1Y = percentileOfWindow(asc, TRADING_DAYS_1Y, 30);
        BigDecimal pct3Y = percentileOfWindow(asc, TRADING_DAYS_3Y, 380);
        BigDecimal pct5Y = percentileOfWindow(asc, TRADING_DAYS_5Y, 880);
        BigDecimal pctAll = percentileOfWindow(asc, n, 20);

        int w1YStart = Math.max(0, n - TRADING_DAYS_1Y);
        BigDecimal high1Y = null;
        int high1YIdx = w1YStart;
        BigDecimal low1Y = null;
        int low1YIdx = w1YStart;
        LocalDate low1YDate = null;
        for (int i = w1YStart; i < n; i++) {
            DailyBarRow bar = asc.get(i);
            BigDecimal h = bar.highPrice();
            BigDecimal l = bar.lowPrice();
            if (high1Y == null || h.compareTo(high1Y) >= 0) {
                high1Y = h;
                high1YIdx = i;
            }
            if (low1Y == null || l.compareTo(low1Y) <= 0) {
                low1Y = l;
                low1YIdx = i;
                low1YDate = bar.tradeDate();
            }
        }
        BigDecimal ddFromHigh = (high1Y != null && high1Y.signum() > 0)
                ? latest.subtract(high1Y).multiply(HUNDRED).divide(high1Y, 2, RoundingMode.HALF_UP)
                : null;
        // 固定近 1 年（252 交易日）窗口内各自独立取最高/最低点作为中长期锚点，不被近期小波段噪声牵引；
        // reboundFromPostHigh 标记低点是否晚于高点（先顶后底 = 距低反弹；先底后顶 = 高于低点），供前端精准区分文案。
        BigDecimal reboundBase = low1Y;
        LocalDate reboundBaseDate = low1YDate;
        boolean reboundFromPostHigh = low1YIdx > high1YIdx;
        BigDecimal reboundFromLow = (reboundBase != null && reboundBase.signum() > 0)
                ? latest.subtract(reboundBase).multiply(HUNDRED).divide(reboundBase, 2, RoundingMode.HALF_UP)
                : null;

        BigDecimal chg5 = periodChangePct(asc, 5);
        BigDecimal chg20 = periodChangePct(asc, 20);
        BigDecimal chg60 = periodChangePct(asc, 60);

        // 位置判定：优先综合近 1 年与近 3 年分位（若 3 年不足则用 1 年分位）
        BigDecimal anchorPct = (pct1Y != null && pct3Y != null)
                ? pct1Y.multiply(new BigDecimal("0.6")).add(pct3Y.multiply(new BigDecimal("0.4")))
                : (pct1Y != null ? pct1Y : pctAll);
        String posKey;
        String posLabel;
        if (anchorPct == null) {
            posKey = "UNKNOWN";
            posLabel = "样本不足";
        } else if (anchorPct.compareTo(new BigDecimal("25")) <= 0) {
            posKey = "LOW";
            posLabel = "相对低位";
        } else if (anchorPct.compareTo(new BigDecimal("75")) >= 0) {
            posKey = "HIGH";
            posLabel = "相对高位";
        } else {
            posKey = "NEUTRAL";
            posLabel = "合理中位";
        }

        // 趋势判定（现价 vs MA20 / MA60）
        String trendKey;
        String trendLabel;
        if (ma20 == null || ma60 == null) {
            trendKey = "UNKNOWN";
            trendLabel = "趋势待定";
        } else if (latest.compareTo(ma20) >= 0 && ma20.compareTo(ma60) >= 0) {
            trendKey = "UP";
            trendLabel = "多头偏强";
        } else if (latest.compareTo(ma20) < 0 && ma20.compareTo(ma60) < 0) {
            trendKey = "DOWN";
            trendLabel = "均线承压";
        } else {
            trendKey = "SIDEWAYS";
            trendLabel = "区间震荡";
        }

        String summary = buildSummary(displayName, posLabel, trendLabel, pct1Y, pct3Y, pctAll, ddFromHigh, chg20, inverse);

        return new PositionTrendDiagnosis(
                posKey,
                posLabel,
                trendKey,
                trendLabel,
                pct1Y,
                pct3Y,
                pct5Y,
                pctAll,
                high1Y == null ? null : high1Y.setScale(scale, RoundingMode.HALF_UP),
                low1Y == null ? null : low1Y.setScale(scale, RoundingMode.HALF_UP),
                ddFromHigh,
                reboundFromLow,
                chg5,
                chg20,
                chg60,
                ma5,
                ma20,
                ma60,
                inverse,
                dirNote,
                summary,
                reboundBase == null ? null : reboundBase.setScale(scale, RoundingMode.HALF_UP),
                reboundBaseDate == null ? null : reboundBaseDate.toString(),
                reboundFromPostHigh);
    }

    private static String buildSummary(
            String displayName,
            String posLabel,
            String trendLabel,
            BigDecimal pct1Y,
            BigDecimal pct3Y,
            BigDecimal pctAll,
            BigDecimal ddFromHigh,
            BigDecimal chg20,
            boolean inverse) {
        StringBuilder sb = new StringBuilder();
        sb.append(displayName).append("当前处于「").append(posLabel).append(" · ").append(trendLabel).append("」");
        if (pct1Y != null) {
            sb.append("，近 1 年价格分位 ").append(pct1Y).append("%");
            if (pct3Y != null) {
                sb.append("（近 3 年 ").append(pct3Y).append("%");
                if (pctAll != null) {
                    sb.append(" / 全历史 ").append(pctAll).append("%");
                }
                sb.append("）");
            }
        }
        if (ddFromHigh != null) {
            sb.append("，距近 1 年高点回撤 ").append(ddFromHigh).append("%");
        }
        if (chg20 != null) {
            sb.append("，近 20 日变动 ").append(chg20.signum() > 0 ? "+" : "").append(chg20).append("%");
        }
        sb.append("。");
        if (inverse) {
            sb.append(" 注意：该指标数值走低代表人民币升值或美元走弱，通常偏利好中国/港股资产，切勿看反方向。");
        }
        return sb.toString();
    }

    private static String directionNoteOf(String symbol) {
        return switch (symbol) {
            case "fx_susdcnh" -> "反向指标：汇率数值下跌（绿字）= 人民币升值，通常偏利好 A 股与港股；数值上涨 = 人民币贬值。";
            case "DINIW" -> "反向风向：美元指数走弱通常缓和全球流动性压力，偏利好黄金与港股/新兴市场；走强则易形成外资抽血。";
            case "hf_OIL" -> "能源与地缘温度计：单日暴涨（≥+2.5%）且黄金同涨时，需警惕地缘升级与再通胀对高估值成长股的压制。";
            case "gb_sox" -> "全球芯片隔夜风向：与 A 股半导体、科创半导体、科创50 高度共振，盘前用于预判科技线开盘承压还是催化。";
            case "usHXC" -> "中概隔夜定价锚：直接映射中概互联与恒生科技早盘基准，可辅助核验场内 ETF 开盘是否存在情绪溢价。";
            case "hf_CHA50CFD" -> "A 股超大盘夜盘先手：覆盖前 50 龙头蓝筹，用于预判沪深 300/上证 50 早盘开盘方向。";
            default -> "价格位置基于多周期历史收盘分位与 MA20/MA60 均线结构综合刻画，适合辅助判断节奏与风险暴露。";
        };
    }

    private static BigDecimal[] rollingSma(BigDecimal[] values, int window, int scale) {
        int n = values.length;
        BigDecimal[] out = new BigDecimal[n];
        BigDecimal sum = BigDecimal.ZERO;
        BigDecimal divisor = BigDecimal.valueOf(window);
        for (int i = 0; i < n; i++) {
            sum = sum.add(values[i]);
            if (i >= window) {
                sum = sum.subtract(values[i - window]);
            }
            if (i >= window - 1) {
                out[i] = sum.divide(divisor, scale, RoundingMode.HALF_UP);
            }
        }
        return out;
    }

    private static BigDecimal percentileOfWindow(List<DailyBarRow> asc, int windowBars, int minSamples) {
        int n = asc.size();
        int actual = Math.min(n, windowBars);
        if (actual < minSamples) return null;
        BigDecimal latest = asc.get(n - 1).closePrice();
        int start = n - actual;
        int le = 0;
        for (int i = start; i < n; i++) {
            if (asc.get(i).closePrice().compareTo(latest) <= 0) le++;
        }
        return BigDecimal.valueOf(le * 100.0 / actual).setScale(1, RoundingMode.HALF_UP);
    }

    private static BigDecimal periodChangePct(List<DailyBarRow> asc, int tradingDays) {
        int n = asc.size();
        if (n <= tradingDays) return null;
        BigDecimal base = asc.get(n - 1 - tradingDays).closePrice();
        BigDecimal latest = asc.get(n - 1).closePrice();
        if (base == null || base.signum() <= 0) return null;
        return latest.subtract(base).multiply(HUNDRED).divide(base, 2, RoundingMode.HALF_UP);
    }

    // ==================================================================
    // PE(TTM) 多周期（近 1 年 / 3 年 / 5 年 / 10 年）估值与历史分位纯函数引擎
    // ==================================================================

    private static final int[] PE_HORIZONS = {1, 3, 5, 10};
    private static final int PE_COVERAGE_BUFFER_DAYS = 45;
    private static final BigDecimal PE_LOW_THRESHOLD = new BigDecimal("30.0");
    private static final BigDecimal PE_HIGH_THRESHOLD = new BigDecimal("70.0");

    /**
     * 基于单一来源、升序正值 PE(TTM) 序列，精确计算当前 PE 以及近 1/3/5/10 年的
     * PE 中位数、均值、区间（低~高）及所处历史分位（复用 {@link RollingPercentile} 同口径）。
     */
    public static PeValuationSummary buildPeValuation(
            List<RollingPercentile.Point> rawPoints,
            String targetIndexCode,
            String targetIndexName,
            String source,
            String sourceLabel,
            String frequency,
            String customNote) {
        List<RollingPercentile.Point> clean = deduplicateAndCleanPe(rawPoints);
        if (clean.isEmpty()) {
            return peUnavailable(customNote != null && !customNote.isBlank()
                    ? customNote
                    : "当前标的暂无可用历史 PE(TTM) 序列。");
        }
        RollingPercentile.Point first = clean.get(0);
        RollingPercentile.Point latest = clean.get(clean.size() - 1);
        BigDecimal currentPe = latest.value().setScale(2, RoundingMode.HALF_UP);
        LocalDate firstDate = first.date();
        LocalDate latestDate = latest.date();

        if (clean.size() < 2) {
            return peSnapshotOnly(
                    currentPe,
                    latestDate.toString(),
                    targetIndexCode,
                    targetIndexName,
                    source,
                    sourceLabel,
                    customNote != null && !customNote.isBlank()
                            ? customNote
                            : "仅获取到单日 PE 快照，暂无法计算 1/3/5/10 年历史分位。");
        }

        boolean weekly = "weekly".equalsIgnoreCase(frequency);
        List<PeHorizonWindow> windows = new ArrayList<>(PE_HORIZONS.length);
        for (int years : PE_HORIZONS) {
            windows.add(computePeWindow(clean, firstDate, latestDate, years, weekly));
        }

        // 估值水位判定：结合长期锚（10年/5年）与中短期分位（1年/3年），显式标明口径并拦截「长低短高」误导
        PeHorizonWindow anchorWin = null;
        for (int i = windows.size() - 1; i >= 0; i--) {
            if (windows.get(i).percentile() != null) {
                anchorWin = windows.get(i);
                break;
            }
        }
        BigDecimal pct1Y = windows.get(0).percentile();
        BigDecimal pct3Y = windows.get(1).percentile();
        String zone;
        String zoneLabel;
        String divergenceHint = null;
        if (anchorWin == null) {
            zone = "UNKNOWN";
            zoneLabel = "样本不足";
        } else {
            BigDecimal longPct = anchorWin.percentile();
            String longPrefix = anchorWin.years() + "年";
            boolean shortHigh = (pct1Y != null && pct1Y.compareTo(PE_HIGH_THRESHOLD) >= 0)
                    || (pct3Y != null && pct3Y.compareTo(PE_HIGH_THRESHOLD) >= 0);
            boolean shortLow = pct1Y != null && pct1Y.compareTo(PE_LOW_THRESHOLD) <= 0
                    && (pct3Y == null || pct3Y.compareTo(new BigDecimal("40.0")) <= 0);

            if (longPct.compareTo(PE_LOW_THRESHOLD) <= 0) {
                if (anchorWin.years() >= 5 && shortHigh) {
                    zone = "DIVERGE";
                    zoneLabel = "长低短高";
                    divergenceHint = String.format("（%s分位 %.1f%% 偏低，但近1年 %.1f%%%s 处于短期高位，勿按单纯低估理解）",
                            longPrefix, longPct.doubleValue(),
                            pct1Y != null ? pct1Y.doubleValue() : longPct.doubleValue(),
                            pct3Y != null ? String.format("/近3年 %.1f%%", pct3Y.doubleValue()) : "");
                } else {
                    zone = "LOW";
                    zoneLabel = longPrefix + "偏低";
                }
            } else if (longPct.compareTo(PE_HIGH_THRESHOLD) >= 0) {
                if (anchorWin.years() >= 5 && shortLow) {
                    zone = "DIVERGE";
                    zoneLabel = "长高短低";
                    divergenceHint = String.format("（%s分位 %.1f%% 偏高，但近1年回落至 %.1f%% 低位）",
                            longPrefix, longPct.doubleValue(), pct1Y.doubleValue());
                } else {
                    zone = "HIGH";
                    zoneLabel = longPrefix + "偏高";
                }
            } else {
                boolean recentExtremeHigh = pct1Y != null && pct1Y.compareTo(new BigDecimal("80.0")) >= 0
                        && pct3Y != null && pct3Y.compareTo(new BigDecimal("75.0")) >= 0;
                boolean recentExtremeLow = pct1Y != null && pct1Y.compareTo(new BigDecimal("20.0")) <= 0
                        && pct3Y != null && pct3Y.compareTo(new BigDecimal("25.0")) <= 0;
                if (recentExtremeHigh) {
                    zone = "HIGH";
                    zoneLabel = "近3年偏高";
                } else if (recentExtremeLow) {
                    zone = "LOW";
                    zoneLabel = "近3年偏低";
                } else {
                    zone = "MID";
                    zoneLabel = longPrefix + "适中";
                }
            }
        }

        String note = customNote;
        if (note == null || note.isBlank()) {
            double totalYears = ChronoUnit.DAYS.between(firstDate, latestDate) / 365.25;
            String spanStr = String.format(Locale.ROOT, "%.1f", totalYears);
            String freqLabel = weekly ? "周频" : "日频";
            if (targetIndexName != null && !targetIndexName.isBlank()) {
                note = String.format("PE(TTM) 口径基于跟踪指数「%s」，%s %s序列共 %d 期（%s ~ %s，约 %s 年）。",
                        targetIndexName, sourceLabel == null ? "" : sourceLabel, freqLabel,
                        clean.size(), firstDate, latestDate, spanStr);
            } else {
                note = String.format("PE(TTM) 口径来自%s（%s共 %d 期，%s ~ %s，约 %s 年）。",
                        sourceLabel == null ? "同源估值库" : sourceLabel, freqLabel,
                        clean.size(), firstDate, latestDate, spanStr);
            }
            if (divergenceHint != null) {
                note = note + " " + divergenceHint;
            }
        }

        return new PeValuationSummary(
                true,
                true,
                currentPe,
                latestDate.toString(),
                zone,
                zoneLabel,
                targetIndexCode,
                targetIndexName,
                source,
                sourceLabel,
                frequency == null || frequency.isBlank() ? "daily" : frequency,
                clean.size(),
                firstDate.toString(),
                latestDate.toString(),
                note,
                List.copyOf(windows));
    }

    public static PeValuationSummary peSnapshotOnly(
            BigDecimal currentPe,
            String asOfDate,
            String targetIndexCode,
            String targetIndexName,
            String source,
            String sourceLabel,
            String note) {
        if (currentPe == null || currentPe.signum() <= 0) {
            return peUnavailable(note);
        }
        return new PeValuationSummary(
                true,
                false,
                currentPe.setScale(2, RoundingMode.HALF_UP),
                asOfDate,
                "UNKNOWN",
                "仅实时PE",
                targetIndexCode,
                targetIndexName,
                source,
                sourceLabel,
                "snapshot",
                1,
                asOfDate,
                asOfDate,
                note,
                emptyPeWindows());
    }

    public static PeValuationSummary peUnavailable(String note) {
        return new PeValuationSummary(
                false,
                false,
                null,
                null,
                "UNKNOWN",
                "暂无PE",
                null,
                null,
                null,
                null,
                null,
                0,
                null,
                null,
                note == null || note.isBlank()
                        ? "当前标的暂无市盈率 PE 口径（如商品/汇率或未入池指数），下方已保留多周期价格分位参考。"
                        : note,
                emptyPeWindows());
    }

    /**
     * 基于单一来源、升序正值估值序列（PE 或 PB 均可复用），精确计算近 1/3/5/10 年历史分位、中位与区间窗口。
     */
    public static List<PeHorizonWindow> buildHorizonWindows(
            List<RollingPercentile.Point> rawPoints, String frequency) {
        List<RollingPercentile.Point> clean = deduplicateAndCleanPe(rawPoints);
        if (clean.size() < 2) {
            return List.of();
        }
        LocalDate firstDate = clean.get(0).date();
        LocalDate latestDate = clean.get(clean.size() - 1).date();
        boolean weekly = "weekly".equalsIgnoreCase(frequency);
        List<PeHorizonWindow> windows = new ArrayList<>(PE_HORIZONS.length);
        for (int years : PE_HORIZONS) {
            windows.add(computePeWindow(clean, firstDate, latestDate, years, weekly));
        }
        return List.copyOf(windows);
    }

    private static List<PeHorizonWindow> emptyPeWindows() {
        List<PeHorizonWindow> out = new ArrayList<>(PE_HORIZONS.length);
        for (int y : PE_HORIZONS) {
            out.add(new PeHorizonWindow(y, "近" + y + "年", null, null, null, null, null, 0, null, false, null));
        }
        return List.copyOf(out);
    }

    private static List<RollingPercentile.Point> deduplicateAndCleanPe(List<RollingPercentile.Point> rawPoints) {
        if (rawPoints == null || rawPoints.isEmpty()) return List.of();
        TreeMap<LocalDate, BigDecimal> byDate = new TreeMap<>();
        for (RollingPercentile.Point p : rawPoints) {
            if (p == null || p.date() == null || p.value() == null || p.value().signum() <= 0) continue;
            byDate.put(p.date(), p.value());
        }
        List<RollingPercentile.Point> out = new ArrayList<>(byDate.size());
        for (Map.Entry<LocalDate, BigDecimal> e : byDate.entrySet()) {
            out.add(new RollingPercentile.Point(e.getKey(), e.getValue()));
        }
        return out;
    }

    private static PeHorizonWindow computePeWindow(
            List<RollingPercentile.Point> cleanAsc,
            LocalDate seriesFirstDate,
            LocalDate latestDate,
            int years,
            boolean weekly) {
        String label = "近" + years + "年";
        LocalDate cutoff = latestDate.minusYears(years);
        List<BigDecimal> vals = new ArrayList<>();
        LocalDate windowFirstDate = null;
        BigDecimal minPe = null;
        BigDecimal maxPe = null;
        BigDecimal sum = BigDecimal.ZERO;

        for (RollingPercentile.Point p : cleanAsc) {
            if (p.date().isBefore(cutoff)) continue;
            if (windowFirstDate == null) windowFirstDate = p.date();
            BigDecimal v = p.value();
            vals.add(v);
            sum = sum.add(v);
            if (minPe == null || v.compareTo(minPe) < 0) minPe = v;
            if (maxPe == null || v.compareTo(maxPe) > 0) maxPe = v;
        }
        if (vals.isEmpty() || windowFirstDate == null) {
            return new PeHorizonWindow(years, label, null, null, null, null, null, 0, null, false, null);
        }

        long actualSpanDays = Math.max(0L, ChronoUnit.DAYS.between(windowFirstDate, latestDate));
        BigDecimal actualSpanYears = BigDecimal.valueOf(actualSpanDays / 365.25).setScale(1, RoundingMode.HALF_UP);

        int minFullSamples = minFullPeSamples(years, weekly);
        boolean covered = !seriesFirstDate.isAfter(cutoff.plusDays(PE_COVERAGE_BUFFER_DAYS))
                && vals.size() >= minFullSamples;

        // 历史不够完整周期时：只有跨度严格长于上一档周期且样本数足够，才输出并标记 covered=false（供前端显式标注实际年数），
        // 避免短历史标的在 3年/5年/10年 三栏静默重复同一串失真数字。
        long minPartialDays = minPartialPeDays(years);
        int minPartialSamples = weekly ? 15 : 20;
        boolean usable = covered || (actualSpanDays >= minPartialDays && vals.size() >= minPartialSamples);
        if (!usable) {
            return new PeHorizonWindow(
                    years, label, null, null, null, null, null,
                    vals.size(), windowFirstDate.toString(), false, actualSpanYears);
        }

        BigDecimal rawPct = RollingPercentile.latest(cleanAsc, years).orElse(null);
        BigDecimal pct = rawPct == null ? null : rawPct.setScale(1, RoundingMode.HALF_UP);
        BigDecimal rawMed = Quantiles.quantile(vals, 0.50);
        BigDecimal medianPe = rawMed == null ? null : rawMed.setScale(2, RoundingMode.HALF_UP);
        BigDecimal avgPe = sum.divide(BigDecimal.valueOf(vals.size()), 2, RoundingMode.HALF_UP);

        return new PeHorizonWindow(
                years,
                label,
                pct,
                medianPe,
                avgPe,
                minPe.setScale(2, RoundingMode.HALF_UP),
                maxPe.setScale(2, RoundingMode.HALF_UP),
                vals.size(),
                windowFirstDate.toString(),
                covered,
                actualSpanYears);
    }

    private static int minFullPeSamples(int years, boolean weekly) {
        if (weekly) {
            return switch (years) {
                case 1 -> 20;
                case 3 -> 60;
                case 5 -> 100;
                default -> 180;
            };
        }
        return switch (years) {
            case 1 -> 60;
            case 3 -> 180;
            case 5 -> 360;
            default -> 600;
        };
    }

    private static long minPartialPeDays(int years) {
        return switch (years) {
            case 1 -> 180L;    // 至少半年
            case 3 -> 548L;    // 超过 1.5 年（严格长于 1 年）
            case 5 -> 1278L;   // 超过 3.5 年（严格长于 3 年）
            default -> 2008L;  // 超过 5.5 年（严格长于 5 年）
        };
    }

    private static LocalDate parseLiveDate(String quoteTime, LocalDate fallback) {
        if (quoteTime == null || quoteTime.isBlank()) return fallback;
        String s = quoteTime.trim().replace('/', '-');
        if (s.length() >= 10 && s.substring(0, 10).matches("\\d{4}-\\d{2}-\\d{2}")) {
            try {
                return LocalDate.parse(s.substring(0, 10));
            } catch (Exception ignored) {
                return fallback;
            }
        }
        return fallback;
    }
}

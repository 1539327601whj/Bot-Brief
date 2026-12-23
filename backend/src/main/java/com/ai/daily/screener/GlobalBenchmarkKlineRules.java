package com.ai.daily.screener;

import com.ai.daily.screener.GlobalBenchmarkKlineDTO.DailyBarView;
import com.ai.daily.screener.GlobalBenchmarkKlineDTO.GlobalBenchmarkKlineView;
import com.ai.daily.screener.GlobalBenchmarkKlineDTO.PositionTrendDiagnosis;
import com.ai.daily.screener.GlobalBenchmarkKlineDTO.RelatedEtfLink;
import com.ai.daily.screener.GlobalBenchmarkKlineRepository.DailyBarRow;
import com.ai.daily.screener.MarketPulseDTO.GlobalBenchmarkCard;
import com.ai.daily.screener.MarketPulseRuleEngine.GlobalSpec;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 全球跨市场风向日 K 均线、多周期历史分位与趋势纯函数引擎（零 I/O、100% 确定性可单测）。
 */
public final class GlobalBenchmarkKlineRules {

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final int TRADING_DAYS_3M = 66;
    private static final int TRADING_DAYS_1Y = 252;
    private static final int TRADING_DAYS_3Y = 756;
    private static final int TRADING_DAYS_5Y = 1260;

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
        String range = normalizeRange(rangeInput);
        int scale = Math.max(2, Math.min(4, priceScale));
        String dirNote = (customDirectionNote != null && !customDirectionNote.isBlank())
                ? customDirectionNote
                : "价格位置基于多周期历史前复权收盘分位与 MA20/MA60 均线结构综合刻画，适合辅助判断相对位置与趋势节奏。";
        List<RelatedEtfLink> safeRelated = relatedEtfs == null ? List.of() : relatedEtfs;

        List<DailyBarRow> working = new ArrayList<>(storedAsc == null ? List.of() : storedAsc);
        String source = working.isEmpty() ? "" : working.get(working.size() - 1).source();
        int totalStored = working.size();

        // 若有更鲜活的盘中/隔夜实时报价且日期不早于库内最后一日，拼装为当日动态预览柱（不改库）
        if (liveCard != null && liveCard.price() != null && liveCard.price().signum() > 0 && !working.isEmpty()) {
            DailyBarRow last = working.get(working.size() - 1);
            LocalDate liveDate = parseLiveDate(liveCard.quoteTime(), last.tradeDate());
            if (liveDate != null && !liveDate.isBefore(last.tradeDate())) {
                BigDecimal lp = liveCard.price().setScale(scale, RoundingMode.HALF_UP);
                if (liveDate.equals(last.tradeDate())) {
                    BigDecimal hi = last.highPrice().max(lp);
                    BigDecimal lo = last.lowPrice().min(lp);
                    BigDecimal pct = liveCard.pctChange() != null ? liveCard.pctChange() : last.pctChange();
                    working.set(working.size() - 1, new DailyBarRow(
                            last.symbol(), liveDate, last.openPrice(), hi, lo, lp,
                            last.volume(), pct, last.source(), last.fetchedAt()));
                } else {
                    BigDecimal prevC = last.closePrice();
                    BigDecimal pct = liveCard.pctChange();
                    if (pct == null && prevC != null && prevC.signum() > 0) {
                        pct = lp.subtract(prevC).multiply(HUNDRED).divide(prevC, 2, RoundingMode.HALF_UP);
                    }
                    working.add(new DailyBarRow(
                            symbol, liveDate, prevC, prevC.max(lp), prevC.min(lp), lp,
                            null, pct, source, last.fetchedAt()));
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
                    0, source, syncedOnDemand, emptyDiag, safeRelated,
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
        BigDecimal latestClose = latest.closePrice().setScale(scale, RoundingMode.HALF_UP);
        BigDecimal latestPct = latest.pctChange() == null ? null : latest.pctChange().setScale(2, RoundingMode.HALF_UP);

        PositionTrendDiagnosis diag = diagnose(
                name, working, ma5[n - 1], ma20[n - 1], ma60[n - 1], scale, inverseChinaRisk, dirNote);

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

        BigDecimal pct1Y = percentileOfWindow(asc, TRADING_DAYS_1Y, 60);
        BigDecimal pct3Y = percentileOfWindow(asc, TRADING_DAYS_3Y, 180);
        BigDecimal pct5Y = percentileOfWindow(asc, TRADING_DAYS_5Y, 360);
        BigDecimal pctAll = percentileOfWindow(asc, n, 60);

        int w1YStart = Math.max(0, n - TRADING_DAYS_1Y);
        BigDecimal high1Y = null;
        BigDecimal low1Y = null;
        for (int i = w1YStart; i < n; i++) {
            BigDecimal h = asc.get(i).highPrice();
            BigDecimal l = asc.get(i).lowPrice();
            if (high1Y == null || h.compareTo(high1Y) > 0) high1Y = h;
            if (low1Y == null || l.compareTo(low1Y) < 0) low1Y = l;
        }
        BigDecimal ddFromHigh = (high1Y != null && high1Y.signum() > 0)
                ? latest.subtract(high1Y).multiply(HUNDRED).divide(high1Y, 2, RoundingMode.HALF_UP)
                : null;
        BigDecimal reboundFromLow = (low1Y != null && low1Y.signum() > 0)
                ? latest.subtract(low1Y).multiply(HUNDRED).divide(low1Y, 2, RoundingMode.HALF_UP)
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
                summary);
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

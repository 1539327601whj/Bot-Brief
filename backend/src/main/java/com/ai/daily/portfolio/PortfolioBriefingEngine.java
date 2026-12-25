package com.ai.daily.portfolio;

import com.ai.daily.newsradar.NewsRadarRuleEngine;
import com.ai.daily.portfolio.PortfolioBriefingDTO.BriefingEventItem;
import com.ai.daily.portfolio.PortfolioBriefingDTO.BriefingHistorySlot;
import com.ai.daily.portfolio.PortfolioBriefingDTO.BriefingReportView;
import com.ai.daily.portfolio.PortfolioBriefingDTO.EtfOpportunityPick;
import com.ai.daily.portfolio.PortfolioBriefingDTO.HoldingBriefingImpact;
import com.ai.daily.portfolio.PortfolioDTO.HoldingDiagnosisView;
import com.ai.daily.portfolio.PortfolioDTO.HoldingView;
import com.ai.daily.portfolio.PortfolioDTO.PortfolioOverviewView;
import com.ai.daily.portfolio.PortfolioDTO.StyleExposureView;
import com.ai.daily.screener.IndexFundPool;
import com.ai.daily.screener.MarketPulseDTO;
import com.ai.daily.screener.MarketPulseDTO.GlobalBenchmarkCard;
import com.ai.daily.screener.MarketPulseDTO.IndexCard;
import com.ai.daily.screener.MarketPulseDTO.PulseNewsItem;
import com.ai.daily.screener.MarketPulseDTO.PulseSnapshot;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 个人持仓「盘前 / 午间盘中 / 盘后」三时段新闻政策研判与优质 ETF 精选纯函数引擎（ADR-025）。
 *
 * <p>零网络、零数据库依赖，100% 确定性可单测。严格遵守投研合规口径：仅做客观利好/利空映射、
 * 短线/长线策略参考与组合互补 ETF 观察筛选，不作确定性收益承诺。
 */
public final class PortfolioBriefingEngine {

    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final BigDecimal GLOBAL_MOVE_THRESHOLD = new BigDecimal("0.80");
    private static final BigDecimal PREMIUM_WARN = new BigDecimal("1.50");
    private static final BigDecimal PREMIUM_DANGER = new BigDecimal("3.00");

    /** 广谱宏观重磅关键词：命中且为 L1 时辐射全体 A 股/宽基持仓。 */
    private static final List<String> BROAD_MACRO_KEYWORDS = List.of(
            "降准", "降息", "政治局会议", "央行", "汇金", "平准", "特别国债", "社融", "GDP", "PMI",
            "财政政策", "货币政策", "稳股市", "资本市场", "印花税", "互换便利", "关税", "美联储"
    );

    /** 候选 ETF 评估输入（全部来自本地数仓 + 实时单次批量行情，零重复东财外呼）。 */
    public record EtfCandidateFacts(
            IndexFundPool.Fund fund,
            String assetGroup,
            BigDecimal livePrice,
            BigDecimal pctChange,
            BigDecimal premiumRatePct,
            BigDecimal peTtm,
            BigDecimal pePercentile,
            BigDecimal pricePercentile,
            String trendKey,           // UP / SIDEWAYS / DOWN / UNKNOWN
            String pulseSignal,        // BULLISH / BEARISH / WAIT / null
            String pulseHeadline
    ) {}

    public record ComputedBriefing(
            String marketSummary,
            int bullishCount,
            int bearishCount,
            int mixedCount,
            int neutralCount,
            List<BriefingEventItem> headlineEvents,
            List<HoldingBriefingImpact> holdingImpacts,
            List<EtfOpportunityPick> etfPicks,
            StyleExposureView styleExposure
    ) {}

    private PortfolioBriefingEngine() {}

    /**
     * 核心纯函数：融合持仓总览、实时消息面快照、全球隔夜风向与 47 池候选 ETF 事实，生成结构化时段研判底座。
     */
    public static ComputedBriefing compute(
            String sessionType,
            PortfolioOverviewView overview,
            PulseSnapshot pulse,
            List<BriefingEventItem> extraReportEvents,
            List<EtfCandidateFacts> etfCandidates) {

        List<HoldingView> holdings = overview == null || overview.holdings() == null
                ? List.of() : overview.holdings();
        StyleExposureView style = PortfolioDeepDiagnosis.computeStyleExposure(overview);

        // 1. 收集并标准化事件池（7x24 实时快讯 + 全球隔夜外盘显著异动 + 简报补充事件）
        List<BriefingEventItem> rawEvents = new ArrayList<>();
        if (pulse != null && pulse.overview() != null && pulse.overview().globalBenchmarks() != null) {
            for (GlobalBenchmarkCard g : pulse.overview().globalBenchmarks()) {
                if (g.pctChange() == null) continue;
                if (g.pctChange().abs().compareTo(GLOBAL_MOVE_THRESHOLD) < 0) continue;
                boolean inverseRisk = "fx_susdcnh".equals(g.symbol()) || "DINIW".equals(g.symbol());
                boolean positive = inverseRisk
                        ? g.pctChange().signum() < 0   // 离岸人民币升值或美元走弱偏利好中国/新兴市场资产
                        : g.pctChange().signum() > 0;
                String pctStr = (g.pctChange().signum() > 0 ? "+" : "") + g.pctChange().setScale(2, RoundingMode.HALF_UP) + "%";
                String title = g.name() + " " + pctStr + "（" + (g.regionTag() != null ? g.regionTag() : "外盘风向") + "）";
                rawEvents.add(new BriefingEventItem(
                        "GLOBAL:" + g.symbol(),
                        title,
                        "全球外盘行情",
                        pulse.generatedAt(),
                        "GLOBAL",
                        "隔夜/外盘风向",
                        positive ? "POSITIVE" : "NEGATIVE",
                        positive ? "偏利好" : "偏利空",
                        List.of(),
                        List.of(),
                        null));
            }
        }

        if (pulse != null && pulse.liveFeed() != null) {
            for (PulseNewsItem n : pulse.liveFeed()) {
                if (n.title() == null || n.title().isBlank()) continue;
                rawEvents.add(new BriefingEventItem(
                        n.id() != null ? n.id() : "NEWS:" + n.title().hashCode(),
                        n.title(),
                        n.source() != null ? n.source() : "7×24 财经快讯",
                        n.publishedAt(),
                        n.tier() != null ? n.tier() : MarketPulseDTO.TIER_L3,
                        n.tierLabel() != null ? n.tierLabel() : "市场快讯",
                        n.polarity() != null ? n.polarity() : "NEUTRAL",
                        n.polarityLabel() != null ? n.polarityLabel() : "中性",
                        List.of(),
                        List.of(),
                        n.url()));
            }
        }

        if (extraReportEvents != null) {
            rawEvents.addAll(extraReportEvents);
        }

        // 2. 为每只持仓建立主题关键词映射，匹配事件并打分
        Map<String, List<String>> holdingKeywords = new LinkedHashMap<>();
        for (HoldingView h : holdings) {
            holdingKeywords.put(h.rawCode(), keywordsForHolding(h));
        }

        Map<String, List<BriefingEventItem>> matchedByCode = new LinkedHashMap<>();
        for (HoldingView h : holdings) {
            matchedByCode.put(h.rawCode(), new ArrayList<>());
        }

        List<BriefingEventItem> annotatedEvents = new ArrayList<>();
        Set<String> seenTitles = new LinkedHashSet<>();

        for (BriefingEventItem ev : rawEvents) {
            String normTitle = ev.title().trim();
            if (!seenTitles.add(normTitle)) continue;
            if (!"GLOBAL".equals(ev.tier()) && NewsRadarRuleEngine.isHardNoise(normTitle, "")) continue;

            List<String> hitCodes = new ArrayList<>();
            List<String> hitNames = new ArrayList<>();
            boolean foreignDomestic = !"GLOBAL".equals(ev.tier())
                    && NewsRadarRuleEngine.isForeignDomesticContext(normTitle, "");
            boolean foreignCb = !"GLOBAL".equals(ev.tier())
                    && NewsRadarRuleEngine.isForeignCentralBank(normTitle, "");
            boolean isBroadL1 = MarketPulseDTO.TIER_L1.equals(ev.tier())
                    && !foreignDomestic
                    && !foreignCb
                    && containsAny(normTitle, BROAD_MACRO_KEYWORDS);
            boolean hasPreMapped = ev.affectedCodes() != null && !ev.affectedCodes().isEmpty();

            for (HoldingView h : holdings) {
                boolean matched = false;
                BriefingEventItem matchedEv = ev;
                if ("GLOBAL".equals(ev.tier())) {
                    matched = matchesGlobalToHolding(ev.id(), h);
                } else if (hasPreMapped) {
                    if (foreignDomestic || foreignCb) {
                        // 兜底拦截历史库残留误映射：外国本土/央行事件仅允许关键词直接命中的对应海外标的（如日本央行→日经ETF）
                        boolean globalPriced = "gold".equals(h.assetGroup()) || "overseas".equals(h.assetGroup());
                        if (globalPriced && containsAny(normTitle, holdingKeywords.getOrDefault(h.rawCode(), List.of()))) {
                            matched = true;
                        }
                    } else {
                        String canon = NewsRadarRuleEngine.canonicalTargetCode(h.rawCode(), h.name());
                        int idx = findMappedIndex(ev.affectedCodes(), h.rawCode(), canon);
                        if (idx >= 0) {
                            matched = true;
                            matchedEv = overridePolarityFromMappedName(ev, idx);
                        } else if (isBroadL1 && !"bond".equals(h.assetGroup()) && !"gold".equals(h.assetGroup())) {
                            matched = true;
                        }
                    }
                } else {
                    boolean globalPriced = "gold".equals(h.assetGroup()) || "overseas".equals(h.assetGroup());
                    if (!foreignDomestic || globalPriced) {
                        List<String> kws = holdingKeywords.getOrDefault(h.rawCode(), List.of());
                        if (containsAny(normTitle, kws)) {
                            matched = true;
                        } else if (isBroadL1 && !foreignDomestic && !foreignCb
                                && !"bond".equals(h.assetGroup()) && !"gold".equals(h.assetGroup())) {
                            matched = true;
                        }
                    }
                }
                if (matched) {
                    hitCodes.add(h.rawCode());
                    hitNames.add(h.name());
                    matchedByCode.get(h.rawCode()).add(matchedEv);
                }
            }

            annotatedEvents.add(new BriefingEventItem(
                    ev.id(), ev.title(), ev.source(), ev.publishedAt(),
                    ev.tier(), ev.tierLabel(), ev.polarity(), ev.polarityLabel(),
                    hitCodes, hitNames, ev.url()));
        }

        // 挑选顶部展示的 Top 12 重磅事件（优先：关联到用户持仓 > L1 政策 > 隔夜外盘 > L2 行业 > 其他）
        List<BriefingEventItem> topEvents = annotatedEvents.stream()
                .sorted(Comparator
                        .comparingInt((BriefingEventItem e) -> e.affectedCodes().isEmpty() ? 1 : 0)
                        .thenComparingInt(PortfolioBriefingEngine::tierPriority)
                        .thenComparingInt(e -> "NEUTRAL".equals(e.polarity()) ? 1 : 0))
                .limit(12)
                .toList();

        // 3. 逐只持仓生成利好/利空 + 短线/长线策略研判
        List<HoldingBriefingImpact> impacts = new ArrayList<>(holdings.size());
        int bullish = 0, bearish = 0, mixed = 0, neutral = 0;

        for (HoldingView h : holdings) {
            List<BriefingEventItem> hits = matchedByCode.getOrDefault(h.rawCode(), List.of());
            HoldingBriefingImpact imp = evaluateHoldingImpact(sessionType, h, hits);
            impacts.add(imp);
            switch (imp.impactKey()) {
                case "BULLISH" -> bullish++;
                case "BEARISH" -> bearish++;
                case "MIXED" -> mixed++;
                default -> neutral++;
            }
        }

        // 4. 筛选未持有的优质 ETF 观察推荐（短线催化 + 长线低估互补）
        Set<String> heldCodes = new LinkedHashSet<>();
        for (HoldingView h : holdings) heldCodes.add(h.rawCode());
        List<EtfOpportunityPick> picks = selectEtfOpportunities(heldCodes, style, etfCandidates);

        // 5. 生成大盘与隔夜外盘一句话总览
        String marketSummary = buildMarketSummary(sessionType, pulse, bullish, bearish, topEvents.size());

        return new ComputedBriefing(
                marketSummary, bullish, bearish, mixed, neutral, topEvents, impacts, picks, style);
    }

    private static HoldingBriefingImpact evaluateHoldingImpact(
            String sessionType, HoldingView h, List<BriefingEventItem> hits) {
        int posWeight = 0;
        int negWeight = 0;
        List<String> headlines = new ArrayList<>();

        // 按重要度排序匹配到的新闻/外盘事件
        List<BriefingEventItem> ordered = hits.stream()
                .sorted(Comparator.comparingInt(PortfolioBriefingEngine::tierPriority))
                .toList();

        for (BriefingEventItem e : ordered) {
            int w = MarketPulseDTO.TIER_L1.equals(e.tier()) ? 3
                    : ("GLOBAL".equals(e.tier()) || MarketPulseDTO.TIER_L2.equals(e.tier())) ? 2 : 1;
            if ("POSITIVE".equals(e.polarity())) posWeight += w;
            else if ("NEGATIVE".equals(e.polarity())) negWeight += w;
            if (headlines.size() < 3) {
                headlines.add("[" + e.tierLabel() + "·" + e.polarityLabel() + "] " + e.title());
            }
        }

        String impactKey;
        String impactLabel;
        String impactReason;
        if (posWeight == 0 && negWeight == 0) {
            impactKey = "NEUTRAL";
            impactLabel = "中性平稳";
            impactReason = ordered.isEmpty()
                    ? "当前暂无针对该板块的重大突发新闻或政策，行情以资金与技术面自身演进为主。"
                    : "当日相关资讯以常规中性信息为主，暂无显著单边催化或压制。";
        } else if (posWeight > 0 && negWeight == 0) {
            impactKey = "BULLISH";
            impactLabel = "偏利好";
            impactReason = "命中 " + ordered.size() + " 条关联事件（以偏暖催化/外盘走强为主），情绪面对该标的形成正面支撑。";
        } else if (negWeight > 0 && posWeight == 0) {
            impactKey = "BEARISH";
            impactLabel = "偏利空";
            impactReason = "命中 " + ordered.size() + " 条关联事件（以偏空压制/外盘走弱为主），需留意开盘或盘中情绪承压。";
        } else if (posWeight >= negWeight * 2) {
            impactKey = "BULLISH";
            impactLabel = "偏利好";
            impactReason = "多空消息并存但正面催化占优（利好权重高于利空），整体偏暖。";
        } else if (negWeight >= posWeight * 2) {
            impactKey = "BEARISH";
            impactLabel = "偏利空";
            impactReason = "多空消息并存但压制因素更重，短期情绪面偏谨慎。";
        } else {
            impactKey = "MIXED";
            impactLabel = "多空交织";
            impactReason = "同时出现正面催化与利空扰动，盘面容易震荡分化，建议结合量价走势辨真伪。";
        }

        // 基本面与估值位置一句话
        HoldingDiagnosisView d = h.diagnosis();
        String posKey = d == null ? "UNKNOWN" : d.positionKey();
        String trendKey = d == null ? "UNKNOWN" : d.trendKey();
        StringBuilder fb = new StringBuilder();
        fb.append(d == null ? "待补历史分位" : d.positionLabel());
        if (d != null && !"UNKNOWN".equals(d.trendKey())) {
            fb.append(" · ").append(d.trendLabel());
        }
        if (d != null && d.pePercentile() != null) {
            fb.append(" · PE分位 ").append(d.pePercentile().setScale(0, RoundingMode.HALF_UP)).append("%");
        }
        if (d != null && d.pricePercentile() != null) {
            fb.append(" · 1年价位 ").append(d.pricePercentile().setScale(0, RoundingMode.HALF_UP)).append("%");
        }
        if (h.premiumRatePct() != null) {
            fb.append(" · IOPV溢价 ").append(PortfolioRules.signedPct(h.premiumRatePct()));
        }

        // 短线观点（1–2 周波段视角）
        boolean highPremium = h.premiumRatePct() != null && h.premiumRatePct().compareTo(PREMIUM_DANGER) >= 0;
        boolean warnPremium = h.premiumRatePct() != null && h.premiumRatePct().compareTo(PREMIUM_WARN) >= 0;
        String shortStance;
        String shortDetail;
        if (highPremium) {
            shortStance = "高溢价防回撤";
            shortDetail = "场内相对 IOPV 溢价已超 3%，无论消息强弱均不宜场内追高，短线优先防范溢价收敛风险。";
        } else if ("BULLISH".equals(impactKey) && "HIGH".equals(posKey)) {
            shortStance = "高位利好防兑现";
            shortDetail = "消息面偏暖但位置已高，留意高开低走或放量滞涨的获利兑现信号，以移动保护为主。";
        } else if ("BULLISH".equals(impactKey) && "UP".equals(trendKey)) {
            shortStance = "催化顺势跟踪";
            shortDetail = "消息面偏暖且均线偏强，顺势观察放量延续性" + (warnPremium ? "（注意溢价偏高不追高）" : "") + "。";
        } else if ("BULLISH".equals(impactKey)) {
            shortStance = "观察企稳信号";
            shortDetail = "当日消息偏暖、位置不高，但均线尚未完全走强，观察能否借势放量站稳 20 日均线。";
        } else if ("BEARISH".equals(impactKey) && "HIGH".equals(posKey)) {
            shortStance = "高位承压防守";
            shortDetail = "高位叠加坡偏空消息，回撤弹性较大，严控仓位敞口、防范破位加速。";
        } else if ("BEARISH".equals(impactKey)) {
            shortStance = "左侧谨慎观望";
            shortDetail = "消息面偏空且短期承压，耐心等情绪消化与缩量止跌，不急于在弱势中抢反弹。";
        } else if ("MIXED".equals(impactKey)) {
            shortStance = "震荡分化观察";
            shortDetail = "多空消息拉锯，短线以区间震荡思路对待，重点看盘中承接力度。";
        } else if ("UP".equals(trendKey)) {
            shortStance = "右侧持仓跟踪";
            shortDetail = "无突发利空且均线保持多头结构，顺趋势持有跟踪即可。";
        } else if ("DOWN".equals(trendKey)) {
            shortStance = "均线承压等待";
            shortDetail = "短期仍处均线下方磨底，暂无急迫操作触发点，等待趋势企稳。";
        } else {
            shortStance = "平稳持有观察";
            shortDetail = PortfolioBriefingDTO.SESSION_PRE_MARKET.equals(sessionType)
                    ? "无明显隔夜异动，开盘按常态波动跟踪即可。"
                    : "盘面与消息面均较平稳，维持现有观察节奏。";
        }

        // 长线观点（6–24 个月配置视角）
        boolean overweight = h.weightPct() != null && h.weightPct().compareTo(new BigDecimal("25")) > 0;
        String longStance;
        String longDetail;
        if ("LOW".equals(posKey)) {
            if (overweight) {
                longStance = "低位但仓位已重";
                longDetail = "历史估值/价位处于低估区间具备安全垫，但单标的占比已超 25%，耐心持有即可无需继续集中加码。";
            } else if ("BEARISH".equals(impactKey)) {
                longStance = "低位磨底定投区";
                longDetail = "短期消息扰动不改低估值安全边际，长线可保持定力，按原定分批纪律慢慢消化波动。";
            } else {
                longStance = "低估配置观察区";
                longDetail = "估值或 1 年价位落在历史低位带，长期赔率相对友好，适合作为底仓耐心持有或按计划分批布局。";
            }
        } else if ("HIGH".equals(posKey)) {
            longStance = "高位注意风险收敛";
            longDetail = "历史估值或价位已处较高分位，长期赔率收窄，建议结合目标配比评估分批再平衡锁定收益。";
        } else if ("NEUTRAL".equals(posKey)) {
            longStance = overweight ? "中位超配防集中" : "中位按配比平衡";
            longDetail = overweight
                    ? "处于合理中位但单只占比偏高，长线建议通过新增资金向欠配类别倾斜以分散风险。"
                    : "估值与价位居中，不贵也不极端便宜，作为组合标准配比持续持有跟踪即可。";
        } else {
            longStance = "待补历史分位";
            longDetail = "本地历史日线尚不足以评估长期分位，建议先点击「一键补齐缺失分位」获取完整长期视角。";
        }

        return new HoldingBriefingImpact(
                h.rawCode(),
                h.name(),
                h.assetType(),
                h.assetGroupLabel(),
                h.weightPct(),
                h.pctChange(),
                h.pnlPct(),
                h.premiumRatePct(),
                d == null ? null : d.pePercentile(),
                d == null ? null : d.pricePercentile(),
                impactKey,
                impactLabel,
                impactReason,
                headlines,
                fb.toString(),
                shortStance,
                shortDetail,
                longStance,
                longDetail);
    }

    /**
     * 从本地 47 池中挑选「用户尚未持有」的优质 ETF 观察名单（短线催化 + 长线低估互补）。
     */
    static List<EtfOpportunityPick> selectEtfOpportunities(
            Set<String> heldCodes,
            StyleExposureView style,
            List<EtfCandidateFacts> candidates) {
        if (candidates == null || candidates.isEmpty()) return List.of();
        boolean needDefense = style != null
                && style.growthPct() != null && style.defensePct() != null
                && style.growthPct().compareTo(new BigDecimal("50")) >= 0
                && style.defensePct().compareTo(new BigDecimal("25")) < 0;

        record ScoredCandidate(EtfCandidateFacts c, double score, String complementTag) {}

        List<ScoredCandidate> longCandidates = new ArrayList<>();
        List<ScoredCandidate> shortCandidates = new ArrayList<>();

        for (EtfCandidateFacts c : candidates) {
            if (c.fund() == null || c.fund().etfCode() == null) continue;
            if (heldCodes != null && heldCodes.contains(c.fund().etfCode())) continue;
            // 严格拦截高溢价 ETF（>= 1.5% 绝不放进推荐列表）
            if (c.premiumRatePct() != null && c.premiumRatePct().compareTo(PREMIUM_WARN) >= 0) continue;

            // --- 长线低估 & 组合互补评分 ---
            double longScore = 0;
            boolean hasLongAnchor = false;
            if (c.pePercentile() != null && c.pePercentile().compareTo(new BigDecimal("45")) <= 0) {
                longScore += (50.0 - c.pePercentile().doubleValue()) * 1.1;
                hasLongAnchor = true;
            }
            if (c.pricePercentile() != null && c.pricePercentile().compareTo(new BigDecimal("40")) <= 0) {
                longScore += (45.0 - c.pricePercentile().doubleValue()) * 0.9;
                hasLongAnchor = true;
            }
            String compTag = "低估分散配置";
            if (needDefense && ("dividend".equals(c.assetGroup()) || "gold".equals(c.assetGroup()) || "csi300".equals(c.assetGroup()))) {
                longScore += 28.0;
                compTag = "dividend".equals(c.assetGroup()) ? "补齐红利防守垫"
                        : "gold".equals(c.assetGroup()) ? "避险资产对冲" : "宽基核心压舱石";
                hasLongAnchor = true;
            } else if ("overseas".equals(c.assetGroup())) {
                compTag = "跨市场低相关分散";
            } else if ("dividend".equals(c.assetGroup())) {
                compTag = "高股息稳健底仓";
            }
            if (c.premiumRatePct() != null && c.premiumRatePct().compareTo(new BigDecimal("0.30")) <= 0) {
                longScore += 5.0;
            }
            if (hasLongAnchor && longScore >= 22.0) {
                longCandidates.add(new ScoredCandidate(c, longScore, compTag));
            }

            // --- 短线催化观察评分 ---
            double shortScore = 0;
            boolean hasShortCatalyst = false;
            if ("BULLISH".equals(c.pulseSignal())) {
                shortScore += 35.0;
                hasShortCatalyst = true;
            }
            if ("UP".equals(c.trendKey())) {
                shortScore += 22.0;
                hasShortCatalyst = true;
            }
            if (c.pctChange() != null && c.pctChange().compareTo(new BigDecimal("0.60")) >= 0
                    && c.pctChange().compareTo(new BigDecimal("6.00")) <= 0) {
                shortScore += 14.0;
            }
            if (c.pricePercentile() != null && c.pricePercentile().compareTo(new BigDecimal("75")) <= 0) {
                shortScore += 8.0; // 不选极端高位
            } else if (c.pricePercentile() != null && c.pricePercentile().compareTo(new BigDecimal("85")) > 0) {
                shortScore -= 18.0;
            }
            if (hasShortCatalyst && shortScore >= 30.0) {
                String sTag = "BULLISH".equals(c.pulseSignal()) ? "消息催化顺势" : "右侧趋势走强";
                shortCandidates.add(new ScoredCandidate(c, shortScore, sTag));
            }
        }

        longCandidates.sort(Comparator.comparingDouble(ScoredCandidate::score).reversed());
        shortCandidates.sort(Comparator.comparingDouble(ScoredCandidate::score).reversed());

        List<EtfOpportunityPick> out = new ArrayList<>();
        Set<String> pickedCodes = new LinkedHashSet<>();

        // 先放最多 3 只「长线低估互补」
        for (ScoredCandidate sc : longCandidates) {
            if (out.size() >= 3) break;
            EtfCandidateFacts c = sc.c();
            pickedCodes.add(c.fund().etfCode());
            out.add(toOpportunityPick(c, "LONG_TERM", "长线低估互补", sc.complementTag()));
        }
        // 再放最多 3 只「短线催化观察」（避免和长线榜重复）
        int shortAdded = 0;
        for (ScoredCandidate sc : shortCandidates) {
            if (shortAdded >= 3) break;
            EtfCandidateFacts c = sc.c();
            if (!pickedCodes.add(c.fund().etfCode())) continue;
            shortAdded++;
            out.add(toOpportunityPick(c, "SHORT_TERM", "短线催化观察", sc.complementTag()));
        }
        return out;
    }

    private static EtfOpportunityPick toOpportunityPick(
            EtfCandidateFacts c, String track, String trackLabel, String complementTag) {
        String code = c.fund().etfCode();
        String name = c.fund().etfName() != null ? c.fund().etfName() : c.fund().indexName();
        String catLabel = PortfolioDTO.labelOfGroup(c.assetGroup());

        String shortView = "BULLISH".equals(c.pulseSignal())
                ? "当日消息面偏暖，关注趋势放量延续性"
                : "UP".equals(c.trendKey())
                    ? "短期均线多头排列，右侧波动相对占优"
                    : "左侧震荡期，短线不急于追高，留意企稳信号";

        String longView;
        if (c.pePercentile() != null && c.pePercentile().compareTo(new BigDecimal("30")) <= 0) {
            longView = "指数 PE 分位仅 " + c.pePercentile().setScale(0, RoundingMode.HALF_UP) + "%，处于历史低估区间，长期配置性价比突出";
        } else if (c.pricePercentile() != null && c.pricePercentile().compareTo(new BigDecimal("30")) <= 0) {
            longView = "近 1 年价格分位 " + c.pricePercentile().setScale(0, RoundingMode.HALF_UP) + "%，安全边际相对充足";
        } else {
            longView = "当前估值居中，适合作为" + complementTag + "的分散化观察标的";
        }

        List<String> reasons = new ArrayList<>();
        reasons.add("您尚未持有该标的，可发挥「" + complementTag + "」作用");
        if (c.pePercentile() != null) {
            reasons.add("PE分位 " + c.pePercentile().setScale(0, RoundingMode.HALF_UP) + "%");
        }
        if (c.pricePercentile() != null) {
            reasons.add("1年价位 " + c.pricePercentile().setScale(0, RoundingMode.HALF_UP) + "%");
        }
        if (c.premiumRatePct() != null) {
            reasons.add("实时IOPV溢价 " + PortfolioRules.signedPct(c.premiumRatePct()) + "（无高溢价风险）");
        }
        if (c.pulseHeadline() != null && !c.pulseHeadline().isBlank()) {
            reasons.add("关联催化：" + c.pulseHeadline());
        }

        return new EtfOpportunityPick(
                code, name, catLabel, track, trackLabel,
                c.livePrice(), c.pctChange(), c.premiumRatePct(),
                c.peTtm(), c.pePercentile(), c.pricePercentile(),
                complementTag, shortView, longView, String.join("；", reasons));
    }

    private static String buildMarketSummary(
            String sessionType, PulseSnapshot pulse, int bullish, int bearish, int eventCount) {
        StringBuilder sb = new StringBuilder();
        sb.append(PortfolioBriefingDTO.shortSessionLabel(sessionType)).append("扫描 ");
        sb.append(eventCount).append(" 条核心政策/快讯与外盘风向");
        if (pulse != null && pulse.overview() != null && pulse.overview().indices() != null) {
            for (IndexCard idx : pulse.overview().indices()) {
                if ("000001".equals(idx.code()) && idx.pctChange() != null) {
                    sb.append(" · 上证 ").append(PortfolioRules.signedPct(idx.pctChange()));
                } else if ("399006".equals(idx.code()) && idx.pctChange() != null) {
                    sb.append(" · 创业板 ").append(PortfolioRules.signedPct(idx.pctChange()));
                }
            }
        }
        sb.append(" · 持仓利好 ").append(bullish).append(" 只 / 偏空 ").append(bearish).append(" 只。");
        return sb.toString();
    }

    /** 构造 DeepSeek 三时段研判系统提示词。 */
    public static String buildAiSystemPrompt(String sessionType) {
        String focus = switch (sessionType) {
            case PortfolioBriefingDTO.SESSION_PRE_MARKET -> "当前为【盘前策略（09:00 前）】，请重点结合隔夜外盘与昨夜今晨政策，提醒今天开盘最需盯防的高开/低开风险与节奏应对。";
            case PortfolioBriefingDTO.SESSION_MIDDAY -> "当前为【午间盘中（11:30–13:00）】，请结合上午盘面涨跌、午间新出政策快讯与实时溢价率，点评下午需要防范追高还是耐心观察。";
            default -> "当前为【盘后复盘（15:00 后）】，请结合全天政策/新闻、收盘盈亏与历史估值位置，总结今天持仓得失、次日重点观察点与潜力 ETF 配置思路。";
        };
        return "你是 BriefMind 个人实盘持仓投研助手。" + focus + "\n"
                + "必须严格遵守：\n"
                + "1. 只能引用提供材料中的真实数据与真实新闻，严禁编造新闻或数据；\n"
                + "2. 严禁出现「必涨、稳赚、保证收益、目标价、建议满仓、立即买入、推荐股票、上涨概率、下跌概率」等违规承诺措辞；\n"
                + "3. 按以下 4 个小节输出清晰直白的中文 Markdown（约 700–1050 字），重点加粗：\n"
                + "   ### 一、本时段新闻政策与盘面总览\n"
                + "   ### 二、持仓利好与利空逐类拆解（重点点名受影响最大的几只）\n"
                + "   ### 三、短线应对 vs 长线配置建议（明确区分 1–2 周波段与 6–24 个月长线）\n"
                + "   ### 四、未持有潜力 ETF 观察点评（结合你当前组合短板点评候选 ETF）";
    }

    public static String buildAiUserFactsPrompt(
            String sessionType,
            LocalDate tradeDate,
            PortfolioOverviewView overview,
            ComputedBriefing computed) {
        StringBuilder sb = new StringBuilder();
        sb.append("【研判时段】").append(tradeDate).append(" ").append(PortfolioBriefingDTO.sessionLabel(sessionType)).append("\n");
        sb.append("【盘面总览】").append(computed.marketSummary()).append("\n");
        sb.append("【组合底色】持仓 ").append(overview.totalCount()).append(" 只，仓位 ").append(overview.positionRatioPct())
                .append("%，累计浮盈 ").append(PortfolioRules.signedPct(overview.totalPnlPct()))
                .append("，风格=").append(computed.styleExposure().styleLabel())
                .append("（成长 ").append(computed.styleExposure().growthPct())
                .append("% / 均衡 ").append(computed.styleExposure().balancedPct())
                .append("% / 防守 ").append(computed.styleExposure().defensePct()).append("%）\n\n");

        sb.append("【当日重要新闻、政策与外盘事件】\n");
        if (computed.headlineEvents().isEmpty()) {
            sb.append("- 当日暂无重大突发快讯。\n");
        } else {
            for (BriefingEventItem e : computed.headlineEvents()) {
                sb.append("- [").append(e.tierLabel()).append("·").append(e.polarityLabel()).append("] ")
                        .append(e.title());
                if (!e.affectedNames().isEmpty()) {
                    sb.append("（关联持仓：").append(String.join("、", e.affectedNames())).append("）");
                }
                sb.append("\n");
            }
        }

        sb.append("\n【逐只持仓影响与短/长线量化底座】\n");
        for (HoldingBriefingImpact h : computed.holdingImpacts()) {
            sb.append("- ").append(h.name()).append("（").append(h.rawCode()).append("，占比 ").append(h.weightPct())
                    .append("%，当日 ").append(PortfolioRules.signedPct(h.pctChange()))
                    .append("，浮盈 ").append(PortfolioRules.signedPct(h.pnlPct())).append("）：")
                    .append("消息倾向=【").append(h.impactLabel()).append("】；基本面=").append(h.fundamentalBrief())
                    .append("；短线底座=").append(h.shortTermStance()).append("；长线底座=").append(h.longTermStance()).append("\n");
        }

        sb.append("\n【未持有优质 ETF 候选清单（已剔除高溢价）】\n");
        if (computed.etfPicks().isEmpty()) {
            sb.append("- 当前无新增未持有高性价比候选。\n");
        } else {
            for (EtfOpportunityPick p : computed.etfPicks()) {
                sb.append("- [").append(p.trackLabel()).append("] ").append(p.name()).append("（").append(p.code())
                        .append("，").append(p.categoryLabel()).append("）：").append(p.rationale()).append("\n");
            }
        }
        return sb.toString();
    }

    /** DeepSeek 超时或 Demo 态时的完整纯规则版总结 Markdown。 */
    public static String buildRuleSummaryMarkdown(
            String sessionType,
            LocalDate tradeDate,
            PortfolioOverviewView overview,
            ComputedBriefing computed) {
        StringBuilder md = new StringBuilder();
        md.append("### 一、").append(PortfolioBriefingDTO.shortSessionLabel(sessionType)).append("新闻政策与盘面总览\n");
        md.append("- ").append(computed.marketSummary()).append("\n");
        md.append("- 当前组合风格：**").append(computed.styleExposure().styleLabel()).append("**（成长弹性 ")
                .append(computed.styleExposure().growthPct()).append("% / 均衡 ")
                .append(computed.styleExposure().balancedPct()).append("% / 防守缓冲 ")
                .append(computed.styleExposure().defensePct()).append("%）。\n\n");

        md.append("### 二、持仓利好与利空归纳\n");
        List<String> bullNames = computed.holdingImpacts().stream()
                .filter(i -> "BULLISH".equals(i.impactKey())).map(HoldingBriefingImpact::name).toList();
        List<String> bearNames = computed.holdingImpacts().stream()
                .filter(i -> "BEARISH".equals(i.impactKey())).map(HoldingBriefingImpact::name).toList();
        List<String> mixNames = computed.holdingImpacts().stream()
                .filter(i -> "MIXED".equals(i.impactKey())).map(HoldingBriefingImpact::name).toList();
        md.append("- **偏利好催化**：").append(bullNames.isEmpty() ? "本时段暂无显著单边利好" : String.join("、", bullNames)).append("\n");
        md.append("- **偏利空压制**：").append(bearNames.isEmpty() ? "本时段暂无显著单边利空" : String.join("、", bearNames)).append("\n");
        if (!mixNames.isEmpty()) {
            md.append("- **多空交织震荡**：").append(String.join("、", mixNames)).append("\n");
        }

        md.append("\n### 三、短线应对 vs 长线配置要点\n");
        md.append("- **短线（1–2 周）**：");
        List<String> shortNotes = computed.holdingImpacts().stream()
                .filter(i -> !"平稳持有观察".equals(i.shortTermStance()))
                .limit(4)
                .map(i -> i.name() + "（" + i.shortTermStance() + "）")
                .toList();
        md.append(shortNotes.isEmpty() ? "多数持仓消息面平稳，保持既有节奏即可。" : "重点盯防 " + String.join("、", shortNotes) + "。").append("\n");

        md.append("- **长线（6–24 个月）**：");
        List<String> lowLongs = computed.holdingImpacts().stream()
                .filter(i -> i.longTermStance().contains("低")).map(HoldingBriefingImpact::name).toList();
        List<String> highLongs = computed.holdingImpacts().stream()
                .filter(i -> i.longTermStance().contains("高")).map(HoldingBriefingImpact::name).toList();
        md.append("低估观察区：").append(lowLongs.isEmpty() ? "暂无" : String.join("、", lowLongs))
                .append("；高位风控区：").append(highLongs.isEmpty() ? "暂无" : String.join("、", highLongs)).append("。\n");

        md.append("\n### 四、未持有优质 ETF 观察建议\n");
        if (computed.etfPicks().isEmpty()) {
            md.append("- 当前持仓覆盖度较高，本时段暂无新增未持有高性价比候选。\n");
        } else {
            for (EtfOpportunityPick p : computed.etfPicks()) {
                md.append("- **").append(p.name()).append("（").append(p.code()).append(" · ").append(p.trackLabel())
                        .append("）**：").append(p.rationale()).append("\n");
            }
        }
        return md.toString();
    }

    /** 生成用于企业微信 / 飞书 / 钉钉 / 邮箱推送的时段简报 Markdown。 */
    public static String formatPushMarkdown(BriefingReportView report) {
        StringBuilder md = new StringBuilder();
        md.append("### ").append(report.tradeDate()).append(" 个人持仓【").append(report.sessionLabel()).append("】\n\n");
        md.append("> ").append(report.marketSummary()).append("\n\n");
        md.append(report.summaryMarkdown()).append("\n\n");
        md.append("> ").append(PortfolioDTO.DISCLAIMER);
        return md.toString();
    }

    public static String buildPushTitle(BriefingReportView report) {
        String icon = PortfolioBriefingDTO.SESSION_PRE_MARKET.equals(report.sessionType()) ? "🌅"
                : PortfolioBriefingDTO.SESSION_MIDDAY.equals(report.sessionType()) ? "☀️" : "🌙";
        return icon + "【持仓" + PortfolioBriefingDTO.shortSessionLabel(report.sessionType()) + "研判】"
                + report.tradeDate() + " · 利好" + report.bullishCount()
                + "/利空" + report.bearishCount()
                + (report.etfPicks().isEmpty() ? "" : " · 精选" + report.etfPicks().size() + "只ETF");
    }

    // ------------------------------------------------------------------
    // 关键词与跨市场映射规则
    // ------------------------------------------------------------------

    static List<String> keywordsForHolding(HoldingView h) {
        Set<String> kws = new LinkedHashSet<>();
        String name = h.name() == null ? "" : h.name().trim();
        if (name.length() >= 2) {
            kws.add(name);
            String stripped = name.replaceAll("(?i)(ETF|LOF|联接|基金|华泰柏瑞|华夏|易方达|南方|广发|嘉实|博时|富国|鹏华|国泰|天弘|华安|招商|工银)$", "").trim();
            if (stripped.length() >= 2) kws.add(stripped);
        }
        if (h.diagnosis() != null && h.diagnosis().industry() != null && h.diagnosis().industry().length() >= 2) {
            kws.add(h.diagnosis().industry());
        }

        String text = (name + " " + (h.assetGroup() == null ? "" : h.assetGroup())).toUpperCase(Locale.ROOT);
        if (containsAny(text, "养殖", "农业", "农牧", "畜牧")) {
            kws.addAll(List.of("养殖", "生猪", "猪价", "猪周期", "牧原", "温氏", "能繁母猪", "猪肉", "饲料", "农业农村部"));
        }
        if (containsAny(text, "卫星", "航天", "军工", "航空", "国防")) {
            kws.addAll(List.of("卫星", "商业航天", "航天", "火箭", "低空", "低空经济", "军工", "国防", "星网", "千帆", "航空"));
        }
        if (containsAny(text, "地产", "房地产")) {
            kws.addAll(List.of("地产", "房地产", "楼市", "房贷", "LPR", "城中村", "商品房", "二手房", "住建部", "土拍", "保交楼"));
        }
        if (containsAny(text, "半导", "芯片")) {
            kws.addAll(List.of("半导体", "芯片", "光刻机", "晶圆", "存储芯片", "HBM", "GPU", "算力芯片", "封测", "国产替代", "大基金", "英伟达", "中芯"));
        }
        if (containsAny(text, "恒生", "恒科", "中概", "港股")) {
            kws.addAll(List.of("恒生", "恒生科技", "港股", "中概", "中概股", "腾讯", "阿里", "美团", "小米", "拼多多", "南向资金", "平台经济", "互联网"));
        }
        if (containsAny(text, "黄金", "上海金") && !containsAny(text, "黄金股", "金矿")) {
            kws.addAll(List.of("黄金", "金价", "COMEX", "央行购金", "美联储", "美债", "美元", "避险", "地缘"));
        }
        if (containsAny(text, "消费", "白酒", "食品", "饮料", "家电")) {
            kws.addAll(List.of("消费", "促消费", "扩内需", "社零", "以旧换新", "白酒", "茅台", "食品饮料", "免税", "零售", "家电"));
        }
        if (containsAny(text, "创业板", "创业", "双创")) {
            kws.addAll(List.of("创业板", "双创", "宁德时代", "新能源", "光伏", "锂电", "成长股", "算力", "AI"));
        }
        if (containsAny(text, "科创")) {
            kws.addAll(List.of("科创板", "科创50", "硬科技", "半导体", "芯片", "自主可控", "AI", "国产替代"));
        }
        if (containsAny(text, "红利", "高股息", "低波")) {
            kws.addAll(List.of("红利", "高股息", "分红", "央企", "市值管理", "险资", "银行", "煤炭", "公用事业"));
        }
        if (containsAny(text, "纳指", "纳斯达克", "标普", "美股")) {
            kws.addAll(List.of("纳指", "纳斯达克", "标普", "美股", "英伟达", "苹果", "微软", "谷歌", "美联储", "非农", "美国CPI"));
        }
        if (containsAny(text, "日经", "日本")) {
            kws.addAll(List.of("日经", "日经225", "日股", "日本央行", "日央行", "日元", "东京股市"));
        }
        if (containsAny(text, "医药", "医疗", "创新药")) {
            kws.addAll(List.of("医药", "医疗", "创新药", "集采", "医保", "CXO", "药监局"));
        }
        if (containsAny(text, "机器人", "人形机器人", "具身智能")) {
            kws.addAll(List.of("机器人", "人形机器人", "具身智能", "宇树", "宇树科技", "Figure", "Optimus",
                    "智元机器人", "优必选", "灵巧手", "减速器", "丝杠", "空心杯电机", "工业机器人"));
        }
        if (containsAny(text, "人工智能", "AI", "算力", "通信", "软件")) {
            kws.addAll(List.of("人工智能", "AI", "大模型", "算力", "国产算力", "光模块", "CPO", "智能体", "DeepSeek", "数据中心"));
        }
        if (containsAny(text, "券商", "证券", "金融")) {
            kws.addAll(List.of("券商", "证券", "证监会", "资本市场", "并购重组", "印花税", "两市成交"));
        }
        if (containsAny(text, "沪深300", "中证500", "A500", "上证50")) {
            kws.addAll(List.of("沪深300", "大盘", "A股", "汇金", "险资", "社融", "PMI", "降准", "政治局会议"));
        }
        return new ArrayList<>(kws);
    }

    private static boolean matchesGlobalToHolding(String globalId, HoldingView h) {
        if (globalId == null || h == null) return false;
        String name = (h.name() == null ? "" : h.name()) + " " + (h.assetGroup() == null ? "" : h.assetGroup());
        if (globalId.contains("hf_GC")) {
            return "gold".equals(h.assetGroup()) || name.contains("黄金");
        }
        if (globalId.contains("hf_OIL")) {
            return name.contains("油") || name.contains("能源") || name.contains("化工")
                    || name.contains("煤炭") || name.contains("航运");
        }
        if (globalId.contains("usHXC")) {
            return name.contains("中概") || name.contains("恒生") || name.contains("恒指")
                    || name.contains("恒科") || name.contains("港股");
        }
        if (globalId.contains("gb_sox")) {
            return name.contains("半导体") || name.contains("芯片") || name.contains("科创")
                    || name.contains("人工智能") || name.contains("AI") || name.contains("算力")
                    || name.contains("纳指");
        }
        if (globalId.contains("znb_NKY")) {
            return name.contains("日经") || name.contains("日本");
        }
        if (globalId.contains("DINIW")) {
            return "overseas".equals(h.assetGroup()) || "gold".equals(h.assetGroup())
                    || name.contains("港股") || name.contains("恒生") || name.contains("恒指")
                    || name.contains("中概") || name.contains("黄金");
        }
        if (globalId.contains("hkHSTECH") || globalId.contains("hkHSI")) {
            return name.contains("恒生") || name.contains("恒指") || name.contains("恒科")
                    || name.contains("中概") || name.contains("港股");
        }
        if (globalId.contains("usIXIC") || globalId.contains("usINX")) {
            return name.contains("纳指") || name.contains("标普") || name.contains("中概")
                    || "technology".equals(h.assetGroup()) || "overseas".equals(h.assetGroup());
        }
        if (globalId.contains("hf_CHA50CFD") || globalId.contains("fx_susdcnh")) {
            return !"gold".equals(h.assetGroup()) && !"bond".equals(h.assetGroup());
        }
        return false;
    }

    private static int findMappedIndex(List<String> codes, String rawCode, String canonCode) {
        if (codes == null || codes.isEmpty()) return -1;
        for (int i = 0; i < codes.size(); i++) {
            String c = codes.get(i);
            if (c == null) continue;
            if (c.equals(rawCode) || (canonCode != null && c.equals(canonCode))) {
                return i;
            }
        }
        return -1;
    }

    private static BriefingEventItem overridePolarityFromMappedName(BriefingEventItem ev, int idx) {
        if (ev.affectedNames() == null || idx < 0 || idx >= ev.affectedNames().size()) return ev;
        String label = ev.affectedNames().get(idx);
        if (label == null) return ev;
        if (label.contains("(利好)")) {
            return new BriefingEventItem(ev.id(), ev.title(), ev.source(), ev.publishedAt(),
                    ev.tier(), ev.tierLabel(), "POSITIVE", "偏利好", ev.affectedCodes(), ev.affectedNames(), ev.url());
        }
        if (label.contains("(利空)")) {
            return new BriefingEventItem(ev.id(), ev.title(), ev.source(), ev.publishedAt(),
                    ev.tier(), ev.tierLabel(), "NEGATIVE", "偏利空", ev.affectedCodes(), ev.affectedNames(), ev.url());
        }
        return ev;
    }

    private static int tierPriority(BriefingEventItem e) {
        if (MarketPulseDTO.TIER_L1.equals(e.tier())) return 0;
        if ("GLOBAL".equals(e.tier())) return 1;
        if (MarketPulseDTO.TIER_L2.equals(e.tier())) return 2;
        return 3;
    }

    private static boolean containsAny(String text, String... keywords) {
        if (text == null || text.isBlank() || keywords == null) return false;
        String upper = text.toUpperCase(Locale.ROOT);
        for (String kw : keywords) {
            if (kw != null && kw.length() >= 2 && upper.contains(kw.toUpperCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsAny(String text, List<String> keywords) {
        if (text == null || text.isBlank() || keywords == null) return false;
        String upper = text.toUpperCase(Locale.ROOT);
        for (String kw : keywords) {
            if (kw != null && kw.length() >= 2 && upper.contains(kw.toUpperCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    public static BriefingReportView toView(
            Long id,
            LocalDate tradeDate,
            String sessionType,
            ComputedBriefing computed,
            String summaryMarkdown,
            boolean aiGenerated,
            boolean pushed,
            LocalDateTime generatedAt,
            List<BriefingHistorySlot> recentHistory) {
        return new BriefingReportView(
                id,
                tradeDate.toString(),
                sessionType,
                PortfolioBriefingDTO.sessionLabel(sessionType),
                computed.marketSummary(),
                computed.bullishCount(),
                computed.bearishCount(),
                computed.mixedCount(),
                computed.neutralCount(),
                computed.headlineEvents(),
                computed.holdingImpacts(),
                computed.etfPicks(),
                summaryMarkdown,
                aiGenerated,
                pushed,
                generatedAt.format(TIME_FMT),
                recentHistory == null ? List.of() : recentHistory,
                PortfolioDTO.DISCLAIMER);
    }
}

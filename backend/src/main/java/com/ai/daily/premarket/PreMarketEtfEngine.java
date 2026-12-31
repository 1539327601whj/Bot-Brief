package com.ai.daily.premarket;

import com.ai.daily.newsradar.NewsRadarDTO;
import com.ai.daily.newsradar.NewsRadarDTO.ImpactTarget;
import com.ai.daily.newsradar.NewsRadarRuleEngine;
import com.ai.daily.newsradar.NewsRadarRuleEngine.TargetSpec;
import com.ai.daily.premarket.PreMarketEtfDTO.AuctionCheckView;
import com.ai.daily.premarket.PreMarketEtfDTO.CalendarAlertItem;
import com.ai.daily.premarket.PreMarketEtfDTO.ContrarianFlowAlert;
import com.ai.daily.premarket.PreMarketEtfDTO.OvernightEventItem;
import com.ai.daily.premarket.PreMarketEtfDTO.OvernightSnapshot;
import com.ai.daily.premarket.PreMarketEtfDTO.OvernightWindow;
import com.ai.daily.premarket.PreMarketEtfDTO.PickTrackItem;
import com.ai.daily.premarket.PreMarketEtfDTO.PreMarketBriefingView;
import com.ai.daily.premarket.PreMarketEtfDTO.PreMarketEtfDecision;
import com.ai.daily.premarket.PreMarketEtfDTO.PreMarketTrackStats;
import com.ai.daily.premarket.PreMarketEtfDTO.SectorResonanceAlert;
import com.ai.daily.premarket.PreMarketEtfDTO.TrackBucketSummary;
import com.ai.daily.premarket.PreMarketEtfDTO.YesterdayFlowContext;
import com.ai.daily.screener.ChinaTradingCalendar;
import com.ai.daily.screener.MarketPulseDTO;
import com.ai.daily.screener.MarketPulseDTO.GlobalBenchmarkCard;
import com.ai.daily.screener.MarketPulseRuleEngine;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 交易日「盘前 ETF 作战简报」纯函数决策引擎（ADR-038）。
 *
 * <p>零网络、零数据库依赖，100% 确定性可单测：
 * <ol>
 *   <li>按 {@link ChinaTradingCalendar#previousTradingDay} 精准计算隔夜资讯窗口（自动跨周末与节假日）；</li>
 *   <li>融合隔夜五源精标资讯、隔夜外盘联动、昨日真实 ETF 份额净申赎、今日重磅财经日历、估值/价位分位与 3 年 CAGR；</li>
 *   <li>严格区分「长短共振」「短线波段催化（1–2 周）」「长线低估配置（6–24 月）」「今日避坑/防守」，
 *       并落地「反夕阳/长期下行长线熔断护栏」；</li>
 *   <li>内置 09:26 集合竞价防追高判定、近 30 天 T+0/T+3/T+5 事后验证聚合与企微 4096 字节防截断紧凑推送排版。</li>
 * </ol>
 */
public final class PreMarketEtfEngine {

    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final BigDecimal GLOBAL_MOVE_THRESHOLD = new BigDecimal("0.75");
    private static final BigDecimal PREMIUM_WARN = new BigDecimal("1.50");
    private static final BigDecimal PREMIUM_DANGER = new BigDecimal("3.00");

    /** 严禁在 AI 盘前总策略或推送中出现的违规承诺/荐股词。 */
    public static final List<String> BANNED_WORDS = List.of(
            "必涨", "稳赚", "保本", "保证收益", "目标价", "建议满仓", "满仓",
            "立即买入", "推荐股票", "上涨概率", "下跌概率", "翻倍", "梭哈", "加杠杆", "无脑买", "抄底满上"
    );

    /**
     * 长线底仓准入池（符合用户画像：长期向上宽基 / 全球成长 / 高景气核心科技与消费医药 / 红利黄金压舱石）。
     * 强周期/高波动/弱势行业（如地产、煤炭、能化、有色、养殖、纯题材、券商）不入长线底仓推荐，仅允许参与短线/周期波段催化。
     */
    public static final Set<String> LONG_TERM_ELIGIBLE_CODES = Set.of(
            "510300", "510050", "510500", "512100", "159915", "588000",
            "512480", "562500", "515070", "159994", "515030", "512660", "159206",
            "159672", "159847", "159253", "512890",
            "518880", "513180", "513050", "513100", "513500"
    );

    /** 跨境 QDII ETF 代码集合（需强化场内 IOPV 溢价熔断）。 */
    public static final Set<String> QDII_CODES = Set.of(
            "513180", "513050", "513100", "513500"
    );

    /** 单只 ETF 盘前事实输入（全部来自本地数仓 + 单次腾讯报价 + 资金流账本）。 */
    public record EtfFactsInput(
            String code,
            String name,
            String groupKey,
            String groupLabel,
            boolean qdii,
            boolean heldByUser,
            boolean watchedByUser,
            BigDecimal prevClose,
            BigDecimal prevPctChange,
            BigDecimal premiumRatePct,
            BigDecimal peTtm,
            BigDecimal pePercentile,
            BigDecimal pricePercentile1Y,
            String trendKey,          // UP / SIDEWAYS / DOWN / UNKNOWN
            BigDecimal cagr3Y,        // 近 3 年年化复合收益 %（用于反夕阳/长期下行校验）
            BigDecimal netFlow1dYi,   // 昨日官方份额估算净申赎（亿元）
            BigDecimal netFlow5dYi    // 近 5 日累计官方份额估算净申赎（亿元）
    ) {
    }

    /** 盘前决策引擎完整计算底座。 */
    public record ComputedPreMarket(
            LocalDate tradeDate,
            OvernightSnapshot overnight,
            String marketSummary,
            int resonanceCount,
            int shortTermCount,
            int longTermCount,
            int avoidCount,
            int bullishCount,
            List<OvernightEventItem> headlineEvents,
            List<PreMarketEtfDecision> etfDecisions
    ) {
    }

    private PreMarketEtfEngine() {
    }

    /**
     * 精准计算「上个交易日 15:00 → 目标交易日开盘前」隔夜时间窗（自动跨越周末与法定节假日）。
     */
    public static OvernightWindow computeOvernightWindow(LocalDate targetDate, LocalDateTime now) {
        LocalDate safeDate = targetDate != null ? targetDate : (now == null ? LocalDate.now() : now.toLocalDate());
        LocalDate prevTrading = ChinaTradingCalendar.previousTradingDay(safeDate);
        LocalDateTime start = prevTrading.atTime(15, 0);
        LocalDateTime preOpenCut = safeDate.atTime(9, 25);
        LocalDateTime end;
        if (now != null && safeDate.equals(now.toLocalDate()) && now.isBefore(preOpenCut)) {
            end = now.withSecond(0).withNano(0);
        } else {
            end = preOpenCut;
        }
        String label = prevTrading + " 15:00 → " + end.format(DT_FMT);
        return new OvernightWindow(
                prevTrading.toString(),
                start.format(DT_FMT),
                end.format(DT_FMT),
                label
        );
    }

    /** 判断某只 ETF 是否通过「反夕阳/长期向上」长线底仓准入护栏（P2-2）。 */
    public static boolean isLongTermEligible(String code, BigDecimal cagr3Y, String trendKey) {
        if (code == null || !LONG_TERM_ELIGIBLE_CODES.contains(code.trim())) {
            return false;
        }
        // 即使在核心白名单内，若近 3 年年化深度回撤 (< -10%) 且仍处于空头趋势，也暂停归入长线首选（防止弱势下行陷阱）
        if (cagr3Y != null && cagr3Y.doubleValue() < -10.0 && "DOWN".equals(trendKey)) {
            return false;
        }
        return true;
    }

    /**
     * 核心纯函数（兼容既有 7 参数签名，不传 7 日历史催化时自动回落至隔夜单窗评估）。
     */
    public static ComputedPreMarket compute(
            LocalDate tradeDate,
            OvernightWindow window,
            List<OvernightEventItem> rawEvents,
            List<GlobalBenchmarkCard> globals,
            YesterdayFlowContext yesterdayFlow,
            List<CalendarAlertItem> todayCalendars,
            List<EtfFactsInput> etfInputs) {
        return compute(tradeDate, window, rawEvents, List.of(), globals, yesterdayFlow, todayCalendars, etfInputs);
    }

    /**
     * 核心纯函数：综合隔夜消息面、近 7 日赛道多日催化共振、昨日 ETF 逆势资金吸筹、隔夜外盘、昨日资金流、今日宏观日历与各 ETF 估值/趋势/溢价，产出盘前全市场 ETF 决策（ADR-038 / ADR-042）。
     */
    public static ComputedPreMarket compute(
            LocalDate tradeDate,
            OvernightWindow window,
            List<OvernightEventItem> rawEvents,
            List<OvernightEventItem> recent7dEvents,
            List<GlobalBenchmarkCard> globals,
            YesterdayFlowContext yesterdayFlow,
            List<CalendarAlertItem> todayCalendars,
            List<EtfFactsInput> etfInputs) {

        List<GlobalBenchmarkCard> safeGlobals = globals == null ? List.of() : List.copyOf(globals);
        List<CalendarAlertItem> safeCalendars = todayCalendars == null ? List.of() : List.copyOf(todayCalendars);
        List<EtfFactsInput> safeInputs = etfInputs == null ? List.of() : etfInputs;

        // 1. 清洗去重隔夜事件并按「硬核等级 + AI精标 + 重要度分 + 时间」排序，提取 Top 15
        List<OvernightEventItem> cleanedEvents = filterAndSortEvents(rawEvents);
        List<OvernightEventItem> headlineEvents = cleanedEvents.size() <= 15
                ? List.copyOf(cleanedEvents)
                : List.copyOf(cleanedEvents.subList(0, 15));

        // 1.5 检测「近 7 日赛道多日催化共振」与「昨日 ETF 逆势资金吸筹异动」
        List<SectorResonanceAlert> sectorResonances = detectSectorResonances(cleanedEvents, recent7dEvents, safeInputs);
        Map<String, SectorResonanceAlert> resonanceByCode = new LinkedHashMap<>();
        for (SectorResonanceAlert r : sectorResonances) {
            resonanceByCode.put(r.code(), r);
        }
        List<ContrarianFlowAlert> contrarianFlows = detectContrarianFlows(safeInputs);
        Map<String, ContrarianFlowAlert> contrarianByCode = new LinkedHashMap<>();
        for (ContrarianFlowAlert cf : contrarianFlows) {
            contrarianByCode.put(cf.code(), cf);
        }

        // 2. 按 ETF 聚合事件催化得分、隔夜外盘联动与今日日历预警
        Map<String, List<EventHit>> hitsByCode = new LinkedHashMap<>();
        for (OvernightEventItem ev : cleanedEvents) {
            if (ev.impacts() == null) continue;
            for (ImpactTarget it : ev.impacts()) {
                if (it.code() == null || it.relevanceScore() < 74) continue;
                hitsByCode.computeIfAbsent(it.code(), k -> new ArrayList<>())
                        .add(new EventHit(ev, it));
            }
        }

        Map<String, List<GlobalMove>> globalMovesByCode = mapGlobalBenchmarksToEtfs(safeGlobals);
        Map<String, List<CalendarAlertItem>> calByCode = new LinkedHashMap<>();
        for (CalendarAlertItem c : safeCalendars) {
            if (c.affectedCodes() == null) continue;
            for (String code : c.affectedCodes()) {
                calByCode.computeIfAbsent(code, k -> new ArrayList<>()).add(c);
            }
        }

        // 3. 逐只评估全市场 ETF（不因昨日涨跌误杀隔夜新利好，且叠加 7 日多日共振与逆势资金吸筹）
        List<PreMarketEtfDecision> decisions = new ArrayList<>(safeInputs.size());
        for (EtfFactsInput input : safeInputs) {
            List<EventHit> hits = hitsByCode.getOrDefault(input.code(), List.of());
            List<GlobalMove> gMoves = globalMovesByCode.getOrDefault(input.code(), List.of());
            List<CalendarAlertItem> cals = calByCode.getOrDefault(input.code(), List.of());
            decisions.add(evaluateOneEtf(
                    input, hits, gMoves, cals,
                    resonanceByCode.get(input.code()),
                    contrarianByCode.get(input.code())));
        }

        // 4. 排序：长短共振 > 短线催化 > 长线低估 > 避坑警示 > 中性观察，组内按持仓优先 + 综合分降序
        decisions.sort(Comparator
                .comparingInt((PreMarketEtfDecision d) -> horizonRank(d.horizon()))
                .thenComparingInt(d -> (d.heldByUser() || d.watchedByUser()) ? 0 : 1)
                .thenComparingInt(d -> -Math.abs(d.score()))
                .thenComparing(PreMarketEtfDecision::code));

        int resonance = 0, shortCnt = 0, longCnt = 0, avoid = 0, bullish = 0;
        for (PreMarketEtfDecision d : decisions) {
            if (MarketPulseDTO.SIGNAL_BULLISH.equals(d.signal())) bullish++;
            switch (d.horizon()) {
                case PreMarketEtfDTO.HORIZON_RESONANCE -> resonance++;
                case PreMarketEtfDTO.HORIZON_SHORT -> shortCnt++;
                case PreMarketEtfDTO.HORIZON_LONG -> longCnt++;
                case PreMarketEtfDTO.HORIZON_AVOID -> avoid++;
                default -> { /* WATCH */ }
            }
        }

        String marketSummary = buildMarketSummary(
                window, headlineEvents, safeGlobals, yesterdayFlow,
                sectorResonances.size(), contrarianFlows.size(),
                resonance, shortCnt, longCnt, avoid);
        OvernightSnapshot snapshot = new OvernightSnapshot(
                window, safeGlobals, yesterdayFlow, safeCalendars,
                sectorResonances, contrarianFlows);

        return new ComputedPreMarket(
                tradeDate, snapshot, marketSummary,
                resonance, shortCnt, longCnt, avoid, bullish,
                headlineEvents, List.copyOf(decisions));
    }

    private record EventHit(OvernightEventItem event, ImpactTarget impact) {}
    private record GlobalMove(String name, BigDecimal pctChange, boolean positiveForEtf, String note) {}

    private static PreMarketEtfDecision evaluateOneEtf(
            EtfFactsInput in,
            List<EventHit> hits,
            List<GlobalMove> globalMoves,
            List<CalendarAlertItem> cals,
            SectorResonanceAlert multiDayResonance,
            ContrarianFlowAlert contrarianFlow) {

        double newsScore = 0.0;
        int bullHits = 0;
        int bearHits = 0;
        int l1BullHits = 0;
        List<String> matchedTitles = new ArrayList<>();
        List<String> catalysts = new ArrayList<>();

        for (EventHit h : hits) {
            OvernightEventItem ev = h.event();
            ImpactTarget it = h.impact();
            double base = NewsRadarDTO.TIER_L1.equals(ev.tier()) ? 20.0
                    : NewsRadarDTO.TIER_L2.equals(ev.tier()) ? 12.0 : 6.5;
            if (ev.aiRefined()) base *= 1.18;
            if (ev.corroboratedSources() != null && ev.corroboratedSources().size() >= 2) base *= 1.12;
            if (it.relevanceScore() >= 88) base *= 1.10;
            else if (it.relevanceScore() < 80) base *= 0.78;

            if (NewsRadarDTO.POLARITY_BULLISH.equals(it.direction())) {
                newsScore += base;
                bullHits++;
                if (NewsRadarDTO.TIER_L1.equals(ev.tier())) l1BullHits++;
            } else if (NewsRadarDTO.POLARITY_BEARISH.equals(it.direction())) {
                newsScore -= base;
                bearHits++;
            }
            if (matchedTitles.size() < 4) {
                String dirTag = NewsRadarDTO.POLARITY_BULLISH.equals(it.direction()) ? "利好"
                        : (NewsRadarDTO.POLARITY_BEARISH.equals(it.direction()) ? "利空" : "相关");
                String prefix = "[" + ev.tier() + "·" + dirTag + (ev.aiRefined() ? "·AI精标" : "") + "] ";
                matchedTitles.add(prefix + ev.title());
            }
        }

        // 近 7 日多日催化共振加权（无隔夜重大利空反杀时，把政策 + 海外 + 国内落地串联成明确催化信号）
        double multiDayBonus = 0.0;
        if (multiDayResonance != null && bearHits == 0) {
            multiDayBonus = 8.0
                    + (multiDayResonance.hasPolicy() ? 3.5 : 0.0)
                    + (multiDayResonance.hasIndustry() ? 3.0 : 0.0)
                    + (multiDayResonance.distinctDays() >= 3 ? 2.5 : 0.0);
            multiDayBonus = Math.min(16.0, multiDayBonus);
            bullHits++;
            catalysts.add("7日" + multiDayResonance.distinctDays() + "天" + multiDayResonance.eventCount() + "重共振");
            for (String t : multiDayResonance.recentTitles()) {
                if (matchedTitles.size() >= 4) break;
                boolean dup = matchedTitles.stream().anyMatch(ex -> ex.contains(t));
                if (!dup) matchedTitles.add("[近7日共振] " + t);
            }
        }

        // 隔夜外盘显著异动加权（直接作用于对应赛道 ETF）
        double globalScore = 0.0;
        for (GlobalMove gm : globalMoves) {
            double mag = Math.min(18.0, gm.pctChange().abs().doubleValue() * 7.5);
            if (gm.positiveForEtf()) {
                globalScore += mag;
                bullHits++;
            } else {
                globalScore -= mag;
                bearHits++;
            }
            if (catalysts.size() < 3) {
                catalysts.add(gm.note());
            }
        }

        // 昨日真实官方 ETF 份额净申赎佐证（大跌却大幅净申购的逆势吸筹信号，叠加催化时直接参与正向触发）
        double flowBonus = 0.0;
        double contrarianCatalystBonus = 0.0;
        if (contrarianFlow != null && "逆势吸筹".equals(contrarianFlow.flowTag())) {
            String tag = "昨跌逆势净申购+" + scale1(in.netFlow1dYi()) + "亿";
            if (!catalysts.contains(tag)) catalysts.add(0, tag);
            flowBonus += 8.0;
            if (bearHits == 0 && (bullHits > 0 || multiDayResonance != null)) {
                contrarianCatalystBonus = 7.5;
            }
        } else if (in.netFlow1dYi() != null) {
            double f1 = in.netFlow1dYi().doubleValue();
            if (f1 >= 1.0) {
                flowBonus += 7.0;
                if (catalysts.size() < 3) catalysts.add("昨净申购+" + scale1(in.netFlow1dYi()) + "亿");
            } else if (f1 <= -1.0) {
                flowBonus -= 6.0;
                if (catalysts.size() < 3) catalysts.add("昨净赎回" + scale1(in.netFlow1dYi()) + "亿");
            }
        } else if (in.netFlow5dYi() != null) {
            double f5 = in.netFlow5dYi().doubleValue();
            if (f5 >= 3.0) {
                flowBonus += 5.0;
                if (catalysts.size() < 3) catalysts.add("5日净申购+" + scale1(in.netFlow5dYi()) + "亿");
            } else if (f5 <= -3.0) {
                flowBonus -= 4.0;
            }
        }

        double rawCatalystScore = newsScore + multiDayBonus + globalScore + contrarianCatalystBonus;
        int totalScore = (int) Math.round(Math.max(-100.0, Math.min(100.0, rawCatalystScore + flowBonus)));

        // 确定隔夜消息面主方向（严禁拿昨日下跌去否决昨晚新利好）
        String signal;
        if (rawCatalystScore >= 12.0 && bullHits > 0 && rawCatalystScore >= Math.abs(Math.min(0.0, newsScore)) * 1.2) {
            signal = MarketPulseDTO.SIGNAL_BULLISH;
        } else if (rawCatalystScore <= -12.0 && bearHits > 0) {
            signal = MarketPulseDTO.SIGNAL_BEARISH;
        } else {
            signal = MarketPulseDTO.SIGNAL_WAIT;
        }
        String signalLabel = MarketPulseRuleEngine.signalLabelOf(signal);

        // 估值位置、长线反夕阳准入与场内溢价风控
        boolean longEligible = isLongTermEligible(in.code(), in.cagr3Y(), in.trendKey());
        boolean lowVal = isLowValuation(in.pePercentile(), in.pricePercentile1Y());
        boolean highVal = isHighValuation(in.pePercentile(), in.pricePercentile1Y());
        boolean premDanger = in.premiumRatePct() != null && in.premiumRatePct().compareTo(PREMIUM_DANGER) >= 0;
        boolean premWarn = in.premiumRatePct() != null && in.premiumRatePct().compareTo(PREMIUM_WARN) >= 0;
        String premiumLevel = premDanger ? "DANGER"
                : premWarn ? "WARN"
                : (in.premiumRatePct() != null && in.premiumRatePct().doubleValue() <= -0.8 ? "DISCOUNT" : "NORMAL");
        boolean surgedYesterday = in.prevPctChange() != null && in.prevPctChange().doubleValue() >= 3.0;
        boolean hasTodayCal = !cals.isEmpty();

        if (l1BullHits > 0 && catalysts.size() < 3) catalysts.add(0, "L1重磅催化");
        else if (MarketPulseDTO.SIGNAL_BULLISH.equals(signal) && catalysts.size() < 3) catalysts.add("隔夜消息偏暖");
        else if (MarketPulseDTO.SIGNAL_BEARISH.equals(signal) && catalysts.size() < 3) catalysts.add("隔夜利空压制");
        if (lowVal && longEligible && catalysts.size() < 3) catalysts.add("估值低位安全垫");
        if (premDanger || premWarn) catalysts.add(0, "溢价" + signedPct(in.premiumRatePct()));
        if (hasTodayCal && catalysts.size() < 3) catalysts.add("今日有重磅日程");
        if (catalysts.size() > 3) catalysts = new ArrayList<>(catalysts.subList(0, 3));

        // 4 档可操作决策分类（RESONANCE / SHORT_TERM / LONG_TERM / AVOID / WATCH）
        String horizon;
        String horizonLabel;
        String entryAction;
        String entryDetail;
        String shortTermNote;
        String longTermNote;

        if (premDanger) {
            horizon = PreMarketEtfDTO.HORIZON_AVOID;
            horizonLabel = "避坑 · 高溢价红灯";
            entryAction = "严禁场内高溢价追买";
            entryDetail = "场内相对 IOPV 溢价已达 " + signedPct(in.premiumRatePct()) + "，即便消息偏暖也存在显著溢价回吐风险，建议回避场内追高或改看场外联接。";
            shortTermNote = "短线回避：高溢价随时可能收敛回吐涨幅。";
            longTermNote = longEligible && lowVal
                    ? "长线逻辑尚可，但当前场内壳溢价过高，等溢价回落至 1% 以内再考虑分批。"
                    : "当前场内溢价过高，长短线均不建议场内进场。";
        } else if (MarketPulseDTO.SIGNAL_BEARISH.equals(signal)) {
            horizon = PreMarketEtfDTO.HORIZON_AVOID;
            horizonLabel = "避坑 · 隔夜偏空";
            entryAction = "隔夜利空压制 · 暂观望防守";
            entryDetail = "昨夜今晨命中 " + bearHits + " 项偏空催化/外盘走弱，开盘存在低开或抛压风险，短线切勿急于接飞刀，等情绪消化企稳后再看。";
            shortTermNote = "短线防守：避开开盘惯性抛压，关注下方均线支撑是否企稳。";
            longTermNote = longEligible && lowVal
                    ? "长线视角：估值处低位带，若因短期情绪错杀出现深跌，后续可按定投纪律慢吸（今日先观望）。"
                    : (longEligible ? "长线观望：暂未进入极端低估区，等待波动收敛。" : "强周期/波段品种，不作为长线底仓配置，短线偏空直接规避。");
        } else if (MarketPulseDTO.SIGNAL_BULLISH.equals(signal) && premWarn) {
            horizon = PreMarketEtfDTO.HORIZON_AVOID;
            horizonLabel = "谨慎 · 溢价偏高";
            entryAction = "消息虽暖但溢价偏高 · 暂不追高";
            entryDetail = "隔夜有正向催化，但场内溢价已达 " + signedPct(in.premiumRatePct()) + "，开盘易叠加情绪溢价拉升，建议等溢价回落或分时回踩再评估。";
            shortTermNote = "短线不追高：溢价消耗短线赔率，仅当盘中溢价回落至 1% 以内再看承接。";
            longTermNote = longEligible ? "长线不急于在高溢价日建仓，耐心等常态折溢价窗口。" : "波段赛道且溢价偏高，今日观望。";
        } else if (MarketPulseDTO.SIGNAL_BULLISH.equals(signal) && longEligible && lowVal) {
            horizon = PreMarketEtfDTO.HORIZON_RESONANCE;
            horizonLabel = "长短共振 · 重点关注";
            entryAction = surgedYesterday
                    ? "长短共振（昨已大涨 · 等开盘回踩分批）"
                    : "长短共振 · 可择机分批进场观察";
            entryDetail = buildResonanceDetail(in, bullHits, surgedYesterday, hasTodayCal);
            shortTermNote = surgedYesterday
                    ? "短线（1–2周）：昨日已涨 " + signedPct(in.prevPctChange()) + "，若今早高开 >2% 不追高，回踩分时均价线低吸观察。"
                    : "短线（1–2周）：隔夜利好催化 + 位置不高，温和开盘（-0.5%~+1.5%）可择机观察承接，高开 >2% 等回踩。";
            longTermNote = "长线（6–24月）：" + valuationDesc(in) + "，属长期向上核心池且安全边际充足，适合借催化分批建底仓。";
        } else if (MarketPulseDTO.SIGNAL_BULLISH.equals(signal)) {
            horizon = PreMarketEtfDTO.HORIZON_SHORT;
            horizonLabel = "短线波段催化（1–2周）";
            if (highVal) {
                entryAction = "短线催化但位置偏高 · 仅轻仓防兑现";
                entryDetail = "隔夜虽有利好催化，但当前估值/价位已处高位区，利好兑现期易出现高开低走，仅适合轻仓短线跟踪并严守止盈保护。";
                shortTermNote = "短线（1–2周）：高位利好防一日游兑现，绝不在高开 +2% 以上追价。";
            } else if (surgedYesterday) {
                entryAction = "短线利好但昨已大涨 · 等回踩不追高";
                entryDetail = "隔夜催化延续，但上一交易日已提前拉升 " + signedPct(in.prevPctChange()) + "，早盘防获利盘兑现，以回踩 5 日线或分时均价线承接为观察点。";
                shortTermNote = "短线（1–2周）：顺势但不追高，回踩企稳再分批介入。";
            } else {
                entryAction = "短线催化偏暖 · 温和开盘可择机观察";
                entryDetail = "昨夜今晨获明确正向催化" + (in.netFlow1dYi() != null && in.netFlow1dYi().doubleValue() > 0.5 ? "且昨日资金净申购共振" : "")
                        + "，若 09:25 竞价平开或温和红开（<+1.5%）可观察开盘承接；大幅高开 >2.5% 则等回踩。";
                shortTermNote = "短线（1–2周）：主看消息发酵与开盘量能持续性，设定 3%~5% 波段纪律止损。";
            }
            longTermNote = longEligible
                    ? "长线（6–24月）：当前处于" + (highVal ? "偏高位置，不宜重仓追建长线底仓。" : "合理中位区，可按定投节奏持有但当前以短线波段逻辑为主。")
                    : "长线（6–24月）：该标的属高波动/周期波段赛道，按反夕阳纪律不做长期躺平底仓，只按短线催化快进快出。";
        } else if (longEligible && lowVal && !premWarn) {
            horizon = PreMarketEtfDTO.HORIZON_LONG;
            horizonLabel = "长线低估配置（6–24月）";
            entryAction = "长线低估区 · 适合分批定投/建底仓";
            entryDetail = "隔夜暂无强突发短线催化，但" + valuationDesc(in) + "且无高溢价，长期赔率友好，适合按长线计划逢绿分批积累，不求当日爆发。";
            shortTermNote = "短线（1–2周）：暂缺单边消息催化，短期大概率延续区间震荡，不适合纯追涨短打。";
            longTermNote = "长线（6–24月）：核心白名单标的落入历史低估区，逢回调分 3~5 批建底仓性价比高。";
        } else if (highVal && !MarketPulseDTO.SIGNAL_BULLISH.equals(signal)) {
            horizon = PreMarketEtfDTO.HORIZON_AVOID;
            horizonLabel = "防守 · 高位缺催化";
            entryAction = "高位且无新催化 · 严控追高";
            entryDetail = valuationDesc(in) + "且昨夜今晨缺乏新增利好驱动，高位回撤风险大于赔率，建议观望或对已有浮盈仓位做好保护。";
            shortTermNote = "短线：高位无新催化，性价比偏低，避免盲目追高。";
            longTermNote = "长线：当前估值偏贵，耐心等回调消化后再评估配置窗口。";
        } else {
            horizon = PreMarketEtfDTO.HORIZON_WATCH;
            horizonLabel = "中性观察 · 多看少动";
            entryAction = "暂缺明确触发点 · 维持观望";
            entryDetail = "隔夜无强单边利好/利空，估值与位置亦居中枢，开盘以跟踪大盘量能为主，不必强行出手。";
            shortTermNote = "短线：等待新政策/数据催化或放量突破信号。";
            longTermNote = longEligible
                    ? "长线：中位区可保持既有仓位，新资金优先留给低估或共振标的。"
                    : "周期/题材赛道无催化时保持空仓观望。";
        }

        if (hasTodayCal) {
            CalendarAlertItem cal = cals.get(0);
            entryDetail = entryDetail + "【日程提醒：" + cal.eventTime() + " 将公布 " + cal.country() + " " + cal.title() + "，留意数据前后波动】";
        }

        // 确保总分与方向和分档视觉一致
        int finalScore = totalScore;
        if (PreMarketEtfDTO.HORIZON_RESONANCE.equals(horizon) && finalScore < 35) {
            finalScore = Math.max(finalScore + 18, 38);
        } else if (PreMarketEtfDTO.HORIZON_LONG.equals(horizon) && finalScore < 15) {
            finalScore = 24;
        }

        return new PreMarketEtfDecision(
                in.code(),
                in.name(),
                in.groupKey(),
                in.groupLabel(),
                in.qdii(),
                longEligible,
                in.heldByUser(),
                in.watchedByUser(),
                signal,
                signalLabel,
                horizon,
                horizonLabel,
                entryAction,
                entryDetail,
                shortTermNote,
                longTermNote,
                scale3(in.prevClose()),
                scale2(in.prevPctChange()),
                scale2(in.premiumRatePct()),
                premiumLevel,
                scale2(in.peTtm()),
                scale1(in.pePercentile()),
                scale1(in.pricePercentile1Y()),
                in.trendKey() == null ? "UNKNOWN" : in.trendKey(),
                scale1(in.cagr3Y()),
                scale2(in.netFlow1dYi()),
                scale2(in.netFlow5dYi()),
                Math.max(-100, Math.min(100, finalScore)),
                List.copyOf(catalysts),
                List.copyOf(matchedTitles),
                null
        );
    }

    /**
     * P2-1：09:26 集合竞价防追高纯函数判定。
     */
    public static AuctionCheckView evaluateAuctionCheck(
            LocalDateTime checkedAt,
            BigDecimal prevClose,
            BigDecimal openPrice,
            BigDecimal premiumRatePct,
            String preMarketSignal) {
        String ts = checkedAt == null ? "" : checkedAt.format(DT_FMT);
        if (prevClose == null || prevClose.signum() <= 0 || openPrice == null || openPrice.signum() <= 0) {
            return new AuctionCheckView(ts, scale3(openPrice), null, scale2(premiumRatePct),
                    PreMarketEtfDTO.AUCTION_RATIONAL, "竞价待确认", "暂未获取到有效集合竞价开盘价，请在 09:30 开盘后核对。");
        }
        BigDecimal gapPct = openPrice.subtract(prevClose)
                .multiply(BigDecimal.valueOf(100))
                .divide(prevClose, 2, RoundingMode.HALF_UP);
        double gap = gapPct.doubleValue();
        double prem = premiumRatePct == null ? 0.0 : premiumRatePct.doubleValue();

        if (prem >= 1.50) {
            return new AuctionCheckView(ts, scale3(openPrice), gapPct, scale2(premiumRatePct),
                    PreMarketEtfDTO.AUCTION_OVERHEATED,
                    "竞价高溢价红灯 · 勿追高",
                    "集合竞价开盘 " + signedPct(gapPct) + " 且场内实时溢价高达 " + signedPct(premiumRatePct) + "，存在明显壳溢价损耗，严禁开盘直接追买。");
        }
        if (gap >= 2.50) {
            return new AuctionCheckView(ts, scale3(openPrice), gapPct, scale2(premiumRatePct),
                    PreMarketEtfDTO.AUCTION_OVERHEATED,
                    "大幅高开透支 · 防高开低走",
                    "集合竞价直接高开 " + signedPct(gapPct) + "，隔夜利好已被大幅提前定价，切忌开盘一笔追高，耐心等盘中回踩分时均价线。");
        }
        if (gap >= 1.50) {
            return new AuctionCheckView(ts, scale3(openPrice), gapPct, scale2(premiumRatePct),
                    PreMarketEtfDTO.AUCTION_GAP_WARN,
                    "高开偏多 · 等回踩均价线",
                    "集合竞价高开 " + signedPct(gapPct) + "，短线赔率略收窄，建议观察开盘前 15 分钟换手与回踩承接再决定是否分批。");
        }
        if (MarketPulseDTO.SIGNAL_BULLISH.equals(preMarketSignal) && gap <= -1.20) {
            return new AuctionCheckView(ts, scale3(openPrice), gapPct, scale2(premiumRatePct),
                    PreMarketEtfDTO.AUCTION_GAP_DOWN,
                    "利好低开 · 先观承接防落空",
                    "隔夜利好却竞价低开 " + signedPct(gapPct) + "，说明资金存在分歧或利好出尽，先看开盘 15 分钟能否翻红企稳再行动。");
        }
        return new AuctionCheckView(ts, scale3(openPrice), gapPct, scale2(premiumRatePct),
                PreMarketEtfDTO.AUCTION_RATIONAL,
                "竞价定价理性 · 符合观察条件",
                "集合竞价开盘 " + signedPct(gapPct)
                        + (premiumRatePct != null ? "，实时溢价 " + signedPct(premiumRatePct) : "")
                        + "，未出现过度透支，可按盘前既定短/长线计划有序观察。");
    }

    /**
     * P2-3：聚合近 N 天盘前建议 T+0 / T+3 / T+5 事后验证统计。
     */
    public static PreMarketTrackStats aggregateTrackStats(int lookbackDays, List<PickTrackItem> rows) {
        List<PickTrackItem> safe = rows == null ? List.of() : rows;
        List<String> order = List.of(
                PreMarketEtfDTO.HORIZON_RESONANCE,
                PreMarketEtfDTO.HORIZON_SHORT,
                PreMarketEtfDTO.HORIZON_LONG,
                PreMarketEtfDTO.HORIZON_AVOID
        );
        List<TrackBucketSummary> buckets = new ArrayList<>();
        for (String h : order) {
            List<PickTrackItem> sub = safe.stream().filter(r -> h.equals(r.horizon())).toList();
            if (sub.isEmpty()) continue;
            List<BigDecimal> t0 = sub.stream().map(PickTrackItem::t0CloseReturnPct).filter(v -> v != null).toList();
            List<BigDecimal> t3 = sub.stream().map(PickTrackItem::t3ReturnPct).filter(v -> v != null).toList();
            List<BigDecimal> t5 = sub.stream().map(PickTrackItem::t5ReturnPct).filter(v -> v != null).toList();
            boolean isAvoid = PreMarketEtfDTO.HORIZON_AVOID.equals(h);
            buckets.add(new TrackBucketSummary(
                    h,
                    horizonShortLabel(h),
                    sub.size(),
                    t0.size(),
                    winRate(t0, isAvoid),
                    median(t0),
                    t3.size(),
                    winRate(t3, isAvoid),
                    median(t3),
                    t5.size(),
                    median(t5)
            ));
        }
        List<PickTrackItem> recent = safe.size() <= 20 ? List.copyOf(safe) : List.copyOf(safe.subList(0, 20));
        String note = safe.isEmpty()
                ? "盘前简报归档后，系统将在每日 15:35 零外呼自动回填 T+0 / T+3 / T+5 真实收益，沉淀客观胜率账本。"
                : String.format("近 %d 天累计记录 %d 笔盘前 ETF 建议（避坑组胜率按「事后确实下跌/回撤」统计），客观检验盘前信号含金量。",
                        lookbackDays, safe.size());
        return new PreMarketTrackStats(lookbackDays, safe.size(), List.copyOf(buckets), recent, note);
    }

    // ------------------------------------------------------------------
    // DeepSeek Prompt & 规则兜底总结 & 企微 4096 字节防截断紧凑推送
    // ------------------------------------------------------------------

    public static String buildAiSystemPrompt() {
        return """
                你是 BriefMind 盘前 ETF 首席投研参谋，服务于「只做 ETF、用闲钱偏长期配置兼顾高确定性短线波段、绝不选夕阳产业」的交易者。
                请严格基于提供的隔夜真实快讯、隔夜外盘、昨日真实资金流、今日财经日历以及全市场 ETF 盘前量化分级，用清晰直白的中文 Markdown 输出 450~700 字的今日开盘作战总结：
                ### 一、隔夜最关键 2~3 条主线（昨日收盘至今）
                ### 二、今日值得重点关注的 ETF（明确写清：适合短线 1–2 周还是长线 6–24 月，以及开盘防追高进场节奏）
                ### 三、今日明确避坑与风控提醒（利空压制 / 高溢价 QDII / 今日重磅日程波动）
                硬性纪律：
                1. 只能引用材料里真实出现的消息、ETF 代码与数字，严禁编造；
                2. 严禁出现「必涨、稳赚、保本、保证收益、目标价、建议满仓、满仓、立即买入、推荐股票、上涨概率、下跌概率、翻倍、梭哈、加杠杆」等违规承诺措辞；
                3. 结论必须鲜明干脆，帮用户开盘前 2 分钟就看清今日哪些 ETF 偏暖、长线还是短线、该等回踩还是直接观望。
                """;
    }

    public static String buildAiUserFactsPrompt(ComputedPreMarket computed) {
        StringBuilder sb = new StringBuilder();
        sb.append("【盘前交易日】").append(computed.tradeDate()).append("\n");
        sb.append("【隔夜资讯窗口】").append(computed.overnight().window().label()).append("\n");
        sb.append("【一句话总览】").append(computed.marketSummary()).append("\n");

        if (!computed.overnight().globalBenchmarks().isEmpty()) {
            sb.append("【隔夜全球外盘】");
            for (GlobalBenchmarkCard g : computed.overnight().globalBenchmarks()) {
                sb.append(g.name()).append(" ").append(signedPct(g.pctChange())).append("；");
            }
            sb.append("\n");
        }
        YesterdayFlowContext flow = computed.overnight().yesterdayFlow();
        if (flow != null && flow.summaryNote() != null) {
            sb.append("【昨日真实资金流】").append(flow.summaryNote()).append("\n");
        }
        if (!computed.overnight().todayCalendars().isEmpty()) {
            sb.append("【今日高星财经日程】\n");
            for (CalendarAlertItem c : computed.overnight().todayCalendars()) {
                sb.append("- ").append(c.eventTime()).append(" ").append(c.country()).append(" ")
                        .append(c.title()).append("（星级").append(c.importance()).append("）\n");
            }
        }

        if (!computed.overnight().sectorResonances().isEmpty()) {
            sb.append("\n【近 7 日赛道多日催化共振（政策/海外/产业/资金连续升温）】\n");
            for (SectorResonanceAlert r : computed.overnight().sectorResonances()) {
                sb.append("- ").append(r.name()).append("(").append(r.code()).append(")：")
                        .append(r.summary()).append("\n");
            }
        }
        if (!computed.overnight().contrarianFlows().isEmpty()) {
            sb.append("\n【昨日 ETF 官方份额逆势资金吸筹异动】\n");
            for (ContrarianFlowAlert cf : computed.overnight().contrarianFlows()) {
                sb.append("- [").append(cf.flowTag()).append("] ").append(cf.name()).append("(")
                        .append(cf.code()).append(")：").append(cf.note()).append("\n");
            }
        }

        sb.append("\n【隔夜最重要消息面（上个交易日 15:00 至今）】\n");
        if (computed.headlineEvents().isEmpty()) {
            sb.append("- 隔夜暂无 L1/L2 重大突发快讯。\n");
        } else {
            for (OvernightEventItem ev : computed.headlineEvents().stream().limit(10).toList()) {
                sb.append("- [").append(ev.tier()).append("·").append(ev.polarityLabel()).append("] ")
                        .append(ev.title());
                if (ev.aiRefined() && ev.aiNote() != null && !ev.aiNote().isBlank()) {
                    sb.append("（AI精标：").append(ev.aiNote()).append("）");
                }
                sb.append("\n");
            }
        }

        sb.append("\n【盘前 ETF 量化分级清单】\n");
        for (PreMarketEtfDecision d : computed.etfDecisions()) {
            if (PreMarketEtfDTO.HORIZON_WATCH.equals(d.horizon())) continue;
            sb.append("- [").append(d.horizonLabel()).append("] ")
                    .append(d.name()).append("(").append(d.code()).append(")")
                    .append(d.heldByUser() ? "【已持仓】" : "")
                    .append(" | 进场=").append(d.entryAction())
                    .append(" | PE分位=").append(d.pePercentile() == null ? "--" : d.pePercentile() + "%")
                    .append(" | 1年价位=").append(d.pricePercentile1Y() == null ? "--" : d.pricePercentile1Y() + "%")
                    .append(" | 溢价=").append(signedPct(d.premiumRatePct()))
                    .append(d.netFlow1dYi() != null ? " | 昨净申赎=" + signedYi(d.netFlow1dYi()) : "")
                    .append(" | 因子=").append(String.join("、", d.catalysts()))
                    .append("\n");
        }
        return sb.toString();
    }

    /** DeepSeek 不可用或触发合规拦截时的完整规则版盘前作战总结。 */
    public static String buildRuleSummaryMarkdown(ComputedPreMarket computed) {
        StringBuilder md = new StringBuilder();
        md.append("### 一、隔夜核心情报总览（").append(computed.overnight().window().label()).append("）\n");
        md.append("- ").append(computed.marketSummary()).append("\n");
        YesterdayFlowContext flow = computed.overnight().yesterdayFlow();
        if (flow != null && flow.summaryNote() != null && !flow.summaryNote().isBlank()) {
            md.append("- **昨日真实资金面**：").append(flow.summaryNote()).append("\n");
        }
        for (OvernightEventItem ev : computed.headlineEvents().stream().limit(4).toList()) {
            md.append("- [").append(ev.tier()).append("·**").append(ev.polarityLabel()).append("**] ")
                    .append(ev.title()).append("\n");
        }
        if (!computed.overnight().sectorResonances().isEmpty()) {
            md.append("- **近 7 日多日催化共振**：");
            List<String> parts = new ArrayList<>();
            for (SectorResonanceAlert r : computed.overnight().sectorResonances().stream().limit(3).toList()) {
                parts.add(r.name() + "（" + r.summary() + "）");
            }
            md.append(String.join("；", parts)).append("\n");
        }
        if (!computed.overnight().contrarianFlows().isEmpty()) {
            md.append("- **昨日 ETF 逆势资金吸筹**：");
            List<String> parts = new ArrayList<>();
            for (ContrarianFlowAlert cf : computed.overnight().contrarianFlows().stream().limit(3).toList()) {
                parts.add(cf.name() + "（" + cf.note() + "）");
            }
            md.append(String.join("；", parts)).append("\n");
        }

        md.append("\n### 二、今日值得重点关注的 ETF（短线 vs 长线清晰分档）\n");
        List<PreMarketEtfDecision> resList = filterByHorizon(computed.etfDecisions(), PreMarketEtfDTO.HORIZON_RESONANCE, 4);
        List<PreMarketEtfDecision> shortList = filterByHorizon(computed.etfDecisions(), PreMarketEtfDTO.HORIZON_SHORT, 4);
        List<PreMarketEtfDecision> longList = filterByHorizon(computed.etfDecisions(), PreMarketEtfDTO.HORIZON_LONG, 4);

        if (!resList.isEmpty()) {
            md.append("- **长短共振·优先观察**：");
            md.append(formatBulletList(resList)).append("\n");
        }
        if (!shortList.isEmpty()) {
            md.append("- **短线波段催化（1–2 周）**：");
            md.append(formatBulletList(shortList)).append("（注意：09:25 竞价高开 >2% 不追高，等分时回踩均价线）。\n");
        }
        if (!longList.isEmpty()) {
            md.append("- **长线低估配置（6–24 月）**：");
            md.append(formatBulletList(longList)).append("（适合逢绿分批建底仓，非当日爆发型）。\n");
        }
        if (resList.isEmpty() && shortList.isEmpty() && longList.isEmpty()) {
            md.append("- 隔夜缺乏单边强催化且多数主流 ETF 估值居中，今日以观望等待为主。\n");
        }

        md.append("\n### 三、今日避坑与风控提醒\n");
        List<PreMarketEtfDecision> avoidList = filterByHorizon(computed.etfDecisions(), PreMarketEtfDTO.HORIZON_AVOID, 5);
        if (avoidList.isEmpty()) {
            md.append("- 今日核心池未触发高溢价红灯或强隔夜利空警示，仍需于 09:26 关注集合竞价避免高开追买。\n");
        } else {
            for (PreMarketEtfDecision d : avoidList) {
                md.append("- **").append(d.name()).append("（").append(d.code()).append("）**：")
                        .append(d.entryAction()).append("\n");
            }
        }
        if (!computed.overnight().todayCalendars().isEmpty()) {
            CalendarAlertItem c = computed.overnight().todayCalendars().get(0);
            md.append("- **重磅宏观日程**：").append(c.eventTime()).append(" ")
                    .append(c.country()).append(" ").append(c.title()).append("，数据前后防范剧烈波动。\n");
        }
        return md.toString();
    }

    public static String buildPushTitle(PreMarketBriefingView view) {
        return "🌅【盘前ETF作战简报】" + view.tradeDate()
                + " · 共振" + view.resonanceCount()
                + "/短线" + view.shortTermCount()
                + "/长线" + view.longTermCount()
                + (view.avoidCount() > 0 ? "/避坑" + view.avoidCount() : "");
    }

    /**
     * 企微 4096 字节防截断紧凑推送格式：核心 ETF 建议与进场节奏排最前面，绝不把关键建议截断在尾部。
     */
    public static String formatCompactPushMarkdown(PreMarketBriefingView view) {
        StringBuilder md = new StringBuilder();
        md.append("### ").append(view.tradeDate()).append(" 盘前 ETF 作战简报\n");
        if (view.overnight() != null && view.overnight().window() != null) {
            md.append("> 隔夜窗：").append(view.overnight().window().label()).append("\n");
        }
        if (view.marketSummary() != null && !view.marketSummary().isBlank()) {
            md.append("> ").append(view.marketSummary()).append("\n\n");
        }

        // 1. 隔夜最重磅 TOP 5 要闻
        md.append("#### 一、昨收至今重磅消息面\n");
        List<OvernightEventItem> topEvs = view.headlineEvents() == null ? List.of()
                : view.headlineEvents().stream().limit(5).toList();
        if (topEvs.isEmpty()) {
            md.append("- 隔夜消息面平稳，无突发 L1/L2 重磅。\n");
        } else {
            for (OvernightEventItem ev : topEvs) {
                md.append("- [").append(ev.tier()).append("·").append(ev.polarityLabel()).append("] ")
                        .append(truncate(ev.title(), 46)).append("\n");
            }
        }

        // 2. 今日利好与机会 ETF 清单（最核心，绝不被截断）
        md.append("\n#### 二、今日 ETF 机会与进场节奏（短线 / 长线）\n");
        List<PreMarketEtfDecision> resList = filterByHorizon(view.etfDecisions(), PreMarketEtfDTO.HORIZON_RESONANCE, 3);
        List<PreMarketEtfDecision> shortList = filterByHorizon(view.etfDecisions(), PreMarketEtfDTO.HORIZON_SHORT, 4);
        List<PreMarketEtfDecision> longList = filterByHorizon(view.etfDecisions(), PreMarketEtfDTO.HORIZON_LONG, 3);

        for (PreMarketEtfDecision d : resList) {
            md.append("- **【长短共振】").append(d.name()).append("(").append(d.code()).append(")**：")
                    .append(d.entryAction()).append(compactMetrics(d)).append("\n");
        }
        for (PreMarketEtfDecision d : shortList) {
            md.append("- **【短线波段】").append(d.name()).append("(").append(d.code()).append(")**：")
                    .append(d.entryAction()).append(compactMetrics(d)).append("\n");
        }
        for (PreMarketEtfDecision d : longList) {
            md.append("- **【长线低估】").append(d.name()).append("(").append(d.code()).append(")**：")
                    .append(d.entryAction()).append(compactMetrics(d)).append("\n");
        }
        if (resList.isEmpty() && shortList.isEmpty() && longList.isEmpty()) {
            md.append("- 今日暂无强催化或低估共振 ETF，建议开盘多看少动。\n");
        }

        // 3. 今日避坑提醒
        List<PreMarketEtfDecision> avoidList = filterByHorizon(view.etfDecisions(), PreMarketEtfDTO.HORIZON_AVOID, 4);
        if (!avoidList.isEmpty()) {
            md.append("\n#### 三、今日避坑防守\n");
            for (PreMarketEtfDecision d : avoidList) {
                md.append("- **").append(d.name()).append("(").append(d.code()).append(")**：")
                        .append(d.entryAction()).append("\n");
            }
        }

        // 3.5 若已冻结当日美股隔夜摘要且字节充裕，附 3 行紧凑摘要（绝不挤压核心 ETF 列表或突破企微 4096 字节上限）
        if (view.overnight() != null && view.overnight().usOvernight() != null
                && view.overnight().usOvernight().summaryLines() != null
                && !view.overnight().usOvernight().summaryLines().isEmpty()) {
            StringBuilder usBlock = new StringBuilder("\n#### 四、美股隔夜摘要\n");
            for (String line : view.overnight().usOvernight().summaryLines().stream().limit(3).toList()) {
                usBlock.append("- ").append(truncate(line, 58)).append("\n");
            }
            if (utf8Bytes(md.toString() + usBlock) <= 3550) {
                md.append(usBlock);
            }
        }

        // 4. 若仍有字节余量，附一句简洁纪律提示与合规免责声明（严格控制在 3750 字节以内，留给企微颜色标签余量）
        String footer = "\n> 纪律：09:25 竞价高开 >2% 防兑现勿追高，跨境 ETF 溢价 ≥1.5% 谨慎。以上仅供研究参考，不构成投资建议。";
        if (utf8Bytes(md.toString() + footer) <= 3800) {
            md.append(footer);
        }
        return md.toString();
    }

    public static boolean containsBannedWord(String text) {
        if (text == null || text.isBlank()) return false;
        for (String w : BANNED_WORDS) {
            if (text.contains(w)) return true;
        }
        return false;
    }

    // ------------------------------------------------------------------
    // 内部辅助函数
    // ------------------------------------------------------------------

    private static List<OvernightEventItem> filterAndSortEvents(List<OvernightEventItem> rawEvents) {
        if (rawEvents == null || rawEvents.isEmpty()) return List.of();
        List<OvernightEventItem> clean = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (OvernightEventItem ev : rawEvents) {
            if (ev == null || ev.title() == null || ev.title().isBlank()) continue;
            if (NewsRadarRuleEngine.isHardNoise(ev.title(), "")) continue;
            String key = ev.title().trim();
            if (!seen.add(key)) continue;
            clean.add(ev);
        }
        clean.sort(Comparator
                .comparingInt((OvernightEventItem e) -> tierOrder(e.tier()))
                .thenComparingInt(e -> e.aiRefined() ? 0 : 1)
                .thenComparingInt(e -> -e.importanceScore())
                .thenComparing(e -> e.publishedAt() == null ? "" : e.publishedAt(), Comparator.reverseOrder()));
        return clean;
    }

    private static Map<String, List<GlobalMove>> mapGlobalBenchmarksToEtfs(List<GlobalBenchmarkCard> globals) {
        Map<String, List<GlobalMove>> map = new LinkedHashMap<>();
        for (GlobalBenchmarkCard g : globals) {
            if (g == null || g.pctChange() == null) continue;
            if (g.pctChange().abs().compareTo(GLOBAL_MOVE_THRESHOLD) < 0) continue;
            String sym = g.symbol();
            boolean up = g.pctChange().signum() > 0;
            String pctText = signedPct(g.pctChange());
            if ("usIXIC".equals(sym)) {
                addGlobal(map, "513100", g.name(), g.pctChange(), up, "纳指隔夜" + pctText);
                addGlobal(map, "515070", g.name(), g.pctChange(), up, "美股科技" + pctText);
                addGlobal(map, "512480", g.name(), g.pctChange(), up, "纳指隔夜" + pctText);
            } else if ("usINX".equals(sym)) {
                addGlobal(map, "513500", g.name(), g.pctChange(), up, "标普隔夜" + pctText);
            } else if ("gb_sox".equals(sym)) {
                addGlobal(map, "512480", g.name(), g.pctChange(), up, "费城半导体" + pctText);
                addGlobal(map, "588000", g.name(), g.pctChange(), up, "费城半导体" + pctText);
                addGlobal(map, "515070", g.name(), g.pctChange(), up, "全球芯片" + pctText);
            } else if ("usHXC".equals(sym)) {
                addGlobal(map, "513050", g.name(), g.pctChange(), up, "中国金龙" + pctText);
                addGlobal(map, "513180", g.name(), g.pctChange(), up, "中国金龙" + pctText);
            } else if ("hkHSTECH".equals(sym) || "hkHSI".equals(sym)) {
                addGlobal(map, "513180", g.name(), g.pctChange(), up, g.name() + pctText);
                addGlobal(map, "513050", g.name(), g.pctChange(), up, g.name() + pctText);
            } else if ("hf_OIL".equals(sym)) {
                // 油价大幅波动（>= 2%）才纳入能源与地缘避险联动，避免日常小幅波动产生噪音
                if (g.pctChange().abs().compareTo(new BigDecimal("2.00")) >= 0) {
                    addGlobal(map, "159981", g.name(), g.pctChange(), up, "布伦特原油" + pctText);
                    if (up) {
                        addGlobal(map, "518880", g.name(), g.pctChange(), true, "油价走高/地缘避险" + pctText);
                    }
                }
            } else if ("hf_GC".equals(sym)) {
                addGlobal(map, "518880", g.name(), g.pctChange(), up, "国际金价" + pctText);
            } else if ("hf_CHA50CFD".equals(sym)) {
                addGlobal(map, "510300", g.name(), g.pctChange(), up, "富时A50" + pctText);
                addGlobal(map, "510050", g.name(), g.pctChange(), up, "富时A50" + pctText);
            } else if ("DINIW".equals(sym)) {
                // 美元走弱（下跌）通常偏利好港股/新兴市场与黄金，美元走强偏压制
                boolean positiveRisk = !up;
                addGlobal(map, "513180", g.name(), g.pctChange(), positiveRisk,
                        positiveRisk ? "美元走弱" + pctText : "美元走强" + pctText);
                addGlobal(map, "518880", g.name(), g.pctChange(), positiveRisk,
                        positiveRisk ? "美元走弱" + pctText : "美元走强" + pctText);
            } else if ("fx_susdcnh".equals(sym)) {
                // 离岸人民币升值（USDCNH 下跌）偏利好中国核心资产
                boolean positiveChina = !up;
                addGlobal(map, "510300", g.name(), g.pctChange(), positiveChina,
                        positiveChina ? "人民币走强" : "人民币走弱");
                addGlobal(map, "513180", g.name(), g.pctChange(), positiveChina,
                        positiveChina ? "人民币走强" : "人民币走弱");
            }
        }
        return map;
    }

    private static void addGlobal(Map<String, List<GlobalMove>> map, String code,
                                  String name, BigDecimal pct, boolean positive, String note) {
        map.computeIfAbsent(code, k -> new ArrayList<>()).add(new GlobalMove(name, pct, positive, note));
    }

    private static String buildMarketSummary(
            OvernightWindow window,
            List<OvernightEventItem> headlines,
            List<GlobalBenchmarkCard> globals,
            YesterdayFlowContext flow,
            int multiDayResonanceCount,
            int contrarianFlowCount,
            int resonance, int shortCnt, int longCnt, int avoid) {
        StringBuilder sb = new StringBuilder();
        sb.append("隔夜精选 ").append(headlines.size()).append(" 条核心消息");
        if (multiDayResonanceCount > 0) {
            sb.append(" · 7日多日共振 ").append(multiDayResonanceCount).append(" 赛道");
        }
        if (contrarianFlowCount > 0) {
            sb.append(" · 昨逆势吸筹 ").append(contrarianFlowCount).append(" 只ETF");
        }
        for (GlobalBenchmarkCard g : globals) {
            boolean coreAnchor = "usIXIC".equals(g.symbol())
                    || "usHXC".equals(g.symbol())
                    || "hf_CHA50CFD".equals(g.symbol())
                    || "hf_OIL".equals(g.symbol())
                    || "hf_GC".equals(g.symbol());
            boolean strongChipMove = "gb_sox".equals(g.symbol())
                    && g.pctChange() != null
                    && g.pctChange().abs().compareTo(new BigDecimal("1.50")) >= 0;
            if ((coreAnchor || strongChipMove) && g.pctChange() != null) {
                sb.append(" · ").append(g.name()).append(" ").append(signedPct(g.pctChange()));
            }
        }
        if (flow != null && flow.totalAmountYi() != null) {
            sb.append(" · 昨两市 ").append(flow.totalAmountYi().setScale(0, RoundingMode.HALF_UP)).append("亿");
        }
        sb.append("｜盘前筛出：长短共振 ").append(resonance)
                .append(" / 短线催化 ").append(shortCnt)
                .append(" / 长线低估 ").append(longCnt)
                .append(" / 避坑 ").append(avoid).append(" 只。");
        return sb.toString();
    }

    /**
     * 检测「近 7 日赛道多日催化共振」（如 12/18 政策 + 12/22 海外龙头 + 12/23 国内落地 + 资金净申购）。
     */
    static List<SectorResonanceAlert> detectSectorResonances(
            List<OvernightEventItem> overnightEvents,
            List<OvernightEventItem> recent7dEvents,
            List<EtfFactsInput> etfInputs) {
        if (etfInputs == null || etfInputs.isEmpty()) return List.of();
        Map<String, EtfFactsInput> inputByCode = new LinkedHashMap<>();
        for (EtfFactsInput in : etfInputs) {
            if (in != null && in.code() != null) inputByCode.put(in.code(), in);
        }

        // 合并隔夜 + 近 7 日事件（按 fingerprint / 标题去重）
        Map<String, OvernightEventItem> merged = new LinkedHashMap<>();
        if (overnightEvents != null) {
            for (OvernightEventItem ev : overnightEvents) {
                if (ev == null || ev.title() == null || ev.title().isBlank()) continue;
                String k = (ev.fingerprint() != null && !ev.fingerprint().isBlank()) ? ev.fingerprint() : ev.title().trim();
                merged.putIfAbsent(k, ev);
            }
        }
        if (recent7dEvents != null) {
            for (OvernightEventItem ev : recent7dEvents) {
                if (ev == null || ev.title() == null || ev.title().isBlank()) continue;
                if (NewsRadarRuleEngine.isHardNoise(ev.title(), "")) continue;
                String k = (ev.fingerprint() != null && !ev.fingerprint().isBlank()) ? ev.fingerprint() : ev.title().trim();
                merged.putIfAbsent(k, ev);
            }
        }
        if (merged.isEmpty()) return List.of();

        // 跳过纯宽基兜底，聚焦有独立景气驱动的赛道与核心成长 ETF
        Set<String> genericBroad = Set.of("510300", "510050", "510500", "512100");
        Map<String, List<OvernightEventItem>> bullByCode = new LinkedHashMap<>();
        for (OvernightEventItem ev : merged.values()) {
            boolean highTier = NewsRadarDTO.TIER_L1.equals(ev.tier())
                    || NewsRadarDTO.TIER_L2.equals(ev.tier())
                    || ev.importanceScore() >= 58;
            if (!highTier || ev.impacts() == null) continue;
            for (ImpactTarget it : ev.impacts()) {
                if (it == null || it.code() == null || it.relevanceScore() < 76) continue;
                if (genericBroad.contains(it.code())) continue;
                if (!NewsRadarDTO.POLARITY_BULLISH.equals(it.direction())) continue;
                if (!inputByCode.containsKey(it.code())) continue;
                bullByCode.computeIfAbsent(it.code(), k -> new ArrayList<>()).add(ev);
            }
        }

        List<SectorResonanceAlert> out = new ArrayList<>();
        for (Map.Entry<String, List<OvernightEventItem>> e : bullByCode.entrySet()) {
            String code = e.getKey();
            EtfFactsInput in = inputByCode.get(code);
            List<OvernightEventItem> evs = e.getValue();
            evs.sort(Comparator
                    .comparingInt((OvernightEventItem x) -> tierOrder(x.tier()))
                    .thenComparing(x -> x.publishedAt() == null ? "" : x.publishedAt(), Comparator.reverseOrder()));

            Set<String> days = new LinkedHashSet<>();
            boolean hasPolicy = false;
            boolean hasIndustry = false;
            List<String> titles = new ArrayList<>();
            for (OvernightEventItem ev : evs) {
                if (ev.publishedAt() != null && ev.publishedAt().length() >= 10) {
                    days.add(ev.publishedAt().substring(0, 10));
                }
                if (NewsRadarDTO.TIER_L1.equals(ev.tier())) hasPolicy = true;
                if (ev.tierLabel() != null && ev.tierLabel().contains("产业商业化")) hasIndustry = true;
                if (titles.size() < 4) {
                    String dayTag = (ev.publishedAt() != null && ev.publishedAt().length() >= 10)
                            ? ev.publishedAt().substring(5, 10) + " "
                            : "";
                    titles.add(dayTag + ev.title());
                }
            }
            boolean hasFlow = in.netFlow1dYi() != null && in.netFlow1dYi().doubleValue() >= 0.8;
            int distinctDays = Math.max(1, days.size());
            boolean qualified = (distinctDays >= 2 && evs.size() >= 2)
                    || (hasPolicy && hasFlow)
                    || (hasIndustry && hasFlow)
                    || evs.size() >= 3;
            if (!qualified) continue;

            List<String> dims = new ArrayList<>();
            if (hasPolicy) dims.add("国家/部委政策");
            if (hasIndustry) dims.add("产业商业化落地");
            if (!hasPolicy && !hasIndustry) dims.add("多日行业利好");
            if (hasFlow) dims.add("昨净申购+" + scale1(in.netFlow1dYi()) + "亿");
            String summary = String.format("近7日跨%d天累积%d条正向催化（%s）",
                    distinctDays, evs.size(), String.join("+", dims));

            out.add(new SectorResonanceAlert(
                    code, in.name(), in.groupLabel(),
                    distinctDays, evs.size(),
                    hasPolicy, hasIndustry, hasFlow,
                    scale2(in.prevPctChange()), scale2(in.netFlow1dYi()),
                    summary, List.copyOf(titles)));
        }

        out.sort(Comparator
                .comparingInt((SectorResonanceAlert r) ->
                        -(r.distinctDays() * 10 + r.eventCount() * 4
                                + (r.hasPolicy() ? 6 : 0)
                                + (r.hasIndustry() ? 6 : 0)
                                + (r.hasFlowSupport() ? 8 : 0)))
                .thenComparing(SectorResonanceAlert::code));
        return out.size() <= 6 ? List.copyOf(out) : List.copyOf(out.subList(0, 6));
    }

    /**
     * 检测昨日官方 ETF 份额「逆势吸筹 / 持续净申购」异动（大跌却大幅净申购往往是资金左侧抢跑信号）。
     */
    static List<ContrarianFlowAlert> detectContrarianFlows(List<EtfFactsInput> etfInputs) {
        if (etfInputs == null || etfInputs.isEmpty()) return List.of();
        List<ContrarianFlowAlert> out = new ArrayList<>();
        for (EtfFactsInput in : etfInputs) {
            if (in == null || in.netFlow1dYi() == null) continue;
            double f1 = in.netFlow1dYi().doubleValue();
            double f5 = in.netFlow5dYi() == null ? 0.0 : in.netFlow5dYi().doubleValue();
            Double pct = in.prevPctChange() == null ? null : in.prevPctChange().doubleValue();

            if (pct != null && pct <= -1.0 && f1 >= 0.8) {
                String note = String.format("昨跌 %s 却获官方净申购 +%s亿%s（明显逆势资金吸筹）",
                        signedPct(in.prevPctChange()), scale1(in.netFlow1dYi()),
                        f5 >= 1.5 ? ("，5日累计 +" + scale1(in.netFlow5dYi()) + "亿") : "");
                out.add(new ContrarianFlowAlert(
                        in.code(), in.name(), in.groupLabel(),
                        scale2(in.prevPctChange()), scale2(in.netFlow1dYi()), scale2(in.netFlow5dYi()),
                        "逆势吸筹", note));
            } else if (f1 >= 2.0 && f5 >= 3.0 && (pct == null || pct < 2.0)) {
                String note = String.format("昨净申购 +%s亿、5日累计 +%s亿（昨收 %s，资金持续低位流入）",
                        scale1(in.netFlow1dYi()), scale1(in.netFlow5dYi()), signedPct(in.prevPctChange()));
                out.add(new ContrarianFlowAlert(
                        in.code(), in.name(), in.groupLabel(),
                        scale2(in.prevPctChange()), scale2(in.netFlow1dYi()), scale2(in.netFlow5dYi()),
                        "持续净申购", note));
            }
        }
        out.sort(Comparator
                .comparingInt((ContrarianFlowAlert a) -> "逆势吸筹".equals(a.flowTag()) ? 0 : 1)
                .thenComparing((ContrarianFlowAlert a) -> a.netFlow1dYi() == null ? BigDecimal.ZERO : a.netFlow1dYi(),
                        Comparator.reverseOrder()));
        return out.size() <= 6 ? List.copyOf(out) : List.copyOf(out.subList(0, 6));
    }

    private static String buildResonanceDetail(
            EtfFactsInput in, int bullHits, boolean surgedYesterday, boolean hasTodayCal) {
        StringBuilder sb = new StringBuilder();
        sb.append(valuationDesc(in)).append("，同时昨夜今晨命中 ").append(bullHits).append(" 项正向催化");
        if (in.netFlow1dYi() != null && in.netFlow1dYi().doubleValue() > 0.5) {
            sb.append("且昨日获官方净申购 +").append(scale1(in.netFlow1dYi())).append("亿");
        }
        sb.append("，赔率与时机共振。");
        if (surgedYesterday) {
            sb.append("因昨日已涨 ").append(signedPct(in.prevPctChange())).append("，今早若高开 >2% 建议等回踩分批。");
        } else {
            sb.append("可兼顾短线催化跟踪与长线底仓分批布局。");
        }
        return sb.toString();
    }

    private static String valuationDesc(EtfFactsInput in) {
        if (in.pePercentile() != null) {
            return "指数 PE 分位 " + scale1(in.pePercentile()) + "%";
        }
        if (in.pricePercentile1Y() != null) {
            return "近 1 年价格分位 " + scale1(in.pricePercentile1Y()) + "%";
        }
        return "估值数据待同步";
    }

    private static boolean isLowValuation(BigDecimal pePct, BigDecimal pricePct) {
        if (pePct != null && pePct.doubleValue() <= 38.0) return true;
        return pePct == null && pricePct != null && pricePct.doubleValue() <= 32.0;
    }

    private static boolean isHighValuation(BigDecimal pePct, BigDecimal pricePct) {
        if (pePct != null && pePct.doubleValue() >= 78.0) return true;
        return pricePct != null && pricePct.doubleValue() >= 84.0;
    }

    private static int horizonRank(String h) {
        return switch (h == null ? "" : h) {
            case PreMarketEtfDTO.HORIZON_RESONANCE -> 0;
            case PreMarketEtfDTO.HORIZON_SHORT -> 1;
            case PreMarketEtfDTO.HORIZON_LONG -> 2;
            case PreMarketEtfDTO.HORIZON_AVOID -> 3;
            default -> 4;
        };
    }

    public static String horizonShortLabel(String h) {
        return switch (h == null ? "" : h) {
            case PreMarketEtfDTO.HORIZON_RESONANCE -> "长短共振";
            case PreMarketEtfDTO.HORIZON_SHORT -> "短线催化";
            case PreMarketEtfDTO.HORIZON_LONG -> "长线低估";
            case PreMarketEtfDTO.HORIZON_AVOID -> "避坑防守";
            default -> "中性观察";
        };
    }

    private static int tierOrder(String tier) {
        if (NewsRadarDTO.TIER_L1.equals(tier)) return 0;
        if (NewsRadarDTO.TIER_L2.equals(tier)) return 1;
        return 2;
    }

    private static List<PreMarketEtfDecision> filterByHorizon(
            List<PreMarketEtfDecision> list, String horizon, int limit) {
        if (list == null) return List.of();
        return list.stream().filter(d -> horizon.equals(d.horizon())).limit(limit).toList();
    }

    private static String formatBulletList(List<PreMarketEtfDecision> list) {
        List<String> parts = new ArrayList<>();
        for (PreMarketEtfDecision d : list) {
            parts.add(d.name() + "（" + d.code() + "，" + d.entryAction() + "）");
        }
        return String.join("；", parts);
    }

    private static String compactMetrics(PreMarketEtfDecision d) {
        List<String> m = new ArrayList<>();
        if (d.pePercentile() != null) m.add("PE分位" + d.pePercentile().setScale(0, RoundingMode.HALF_UP) + "%");
        else if (d.pricePercentile1Y() != null) m.add("1年位" + d.pricePercentile1Y().setScale(0, RoundingMode.HALF_UP) + "%");
        if (d.netFlow1dYi() != null && d.netFlow1dYi().abs().doubleValue() >= 0.5) {
            m.add("昨流" + signedYi(d.netFlow1dYi()));
        }
        if (d.premiumRatePct() != null && d.premiumRatePct().abs().doubleValue() >= 0.8) {
            m.add("溢价" + signedPct(d.premiumRatePct()));
        }
        return m.isEmpty() ? "" : "（" + String.join("/", m) + "）";
    }

    private static BigDecimal winRate(List<BigDecimal> values, boolean avoidGroup) {
        if (values == null || values.isEmpty()) return null;
        long wins = values.stream()
                .filter(v -> avoidGroup ? v.signum() <= 0 : v.signum() > 0)
                .count();
        return BigDecimal.valueOf(wins * 100.0 / values.size()).setScale(1, RoundingMode.HALF_UP);
    }

    private static BigDecimal median(List<BigDecimal> values) {
        if (values == null || values.isEmpty()) return null;
        List<BigDecimal> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        int n = sorted.size();
        if (n % 2 == 1) return sorted.get(n / 2).setScale(2, RoundingMode.HALF_UP);
        return sorted.get(n / 2 - 1).add(sorted.get(n / 2))
                .divide(BigDecimal.valueOf(2), 2, RoundingMode.HALF_UP);
    }

    private static BigDecimal scale1(BigDecimal v) {
        return v == null ? null : v.setScale(1, RoundingMode.HALF_UP);
    }

    private static BigDecimal scale2(BigDecimal v) {
        return v == null ? null : v.setScale(2, RoundingMode.HALF_UP);
    }

    private static BigDecimal scale3(BigDecimal v) {
        return v == null ? null : v.setScale(3, RoundingMode.HALF_UP);
    }

    private static String signedPct(BigDecimal v) {
        if (v == null) return "--";
        BigDecimal s = v.setScale(2, RoundingMode.HALF_UP);
        return (s.signum() > 0 ? "+" : "") + s.toPlainString() + "%";
    }

    private static String signedYi(BigDecimal v) {
        if (v == null) return "--";
        BigDecimal s = v.setScale(1, RoundingMode.HALF_UP);
        return (s.signum() > 0 ? "+" : "") + s.toPlainString() + "亿";
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        String t = s.trim();
        return t.length() <= max ? t : t.substring(0, max - 1) + "…";
    }

    private static int utf8Bytes(String s) {
        return s == null ? 0 : s.getBytes(StandardCharsets.UTF_8).length;
    }

    /** 辅助：从 TARGET_CATALOG 返回全量 30 只标准盘前 ETF 清单。 */
    public static List<TargetSpec> canonicalEtfCatalog() {
        return NewsRadarRuleEngine.TARGET_CATALOG;
    }
}

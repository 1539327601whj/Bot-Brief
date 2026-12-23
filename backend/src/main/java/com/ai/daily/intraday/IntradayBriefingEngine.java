package com.ai.daily.intraday;

import com.ai.daily.intraday.IntradayBriefingDTO.IntradayEtfItem;
import com.ai.daily.intraday.IntradayBriefingDTO.IntradayMarketSnapshot;
import com.ai.daily.intraday.IntradayBriefingDTO.IntradayWindow;
import com.ai.daily.intraday.IntradayBriefingDTO.PreMarketVerifyItem;
import com.ai.daily.newsradar.NewsRadarDTO;
import com.ai.daily.newsradar.NewsRadarDTO.ImpactTarget;
import com.ai.daily.premarket.PreMarketEtfDTO;
import com.ai.daily.premarket.PreMarketEtfDTO.OvernightEventItem;
import com.ai.daily.premarket.PreMarketEtfDTO.PreMarketEtfDecision;
import com.ai.daily.premarket.PreMarketEtfEngine;
import com.ai.daily.screener.MarketPulseDTO.GlobalBenchmarkCard;
import com.ai.daily.screener.MarketPulseDTO.IndexCard;
import com.ai.daily.screener.MarketPulseDTO.TurnoverView;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 交易日「盘中实时 ETF 作战简报（09:00 → 15:00）」纯函数决策引擎（ADR-041，零 I/O、100% 可单测）。
 */
public final class IntradayBriefingEngine {

    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final BigDecimal PREMIUM_WARN = new BigDecimal("1.50");
    private static final BigDecimal PREMIUM_DANGER = new BigDecimal("3.00");

    public record EtfIntradayInput(
            String code,
            String name,
            String groupKey,
            String groupLabel,
            boolean qdii,
            boolean heldByUser,
            boolean watchedByUser,
            BigDecimal livePrice,
            BigDecimal pctChange,
            BigDecimal amountYi,
            BigDecimal premiumRatePct,
            BigDecimal pePercentile,
            BigDecimal pricePercentile1Y,
            String trendKey,
            String preMarketHorizon,
            String preMarketHorizonLabel
    ) {}

    public record ComputedIntraday(
            LocalDate tradeDate,
            IntradayMarketSnapshot snapshot,
            String marketSummary,
            int catalystUpCount,
            int lowAbsorbCount,
            int overheatWarnCount,
            int defensiveCount,
            int newNewsCount,
            List<OvernightEventItem> headlineEvents,
            List<IntradayEtfItem> etfItems
    ) {}

    private IntradayBriefingEngine() {}

    /**
     * 计算当日盘中实时窗口（严格从当日 09:00 开始，至当前时刻，收盘后定格 15:00）。
     */
    public static IntradayWindow computeIntradayWindow(LocalDate targetDate, LocalDateTime now) {
        LocalDate safeDate = targetDate != null ? targetDate : (now == null ? LocalDate.now() : now.toLocalDate());
        LocalDateTime start = safeDate.atTime(9, 0);
        LocalDateTime closeCut = safeDate.atTime(15, 0);

        String phase;
        String phaseLabel;
        LocalDateTime end;
        if (now == null || !safeDate.equals(now.toLocalDate())) {
            phase = "CLOSED";
            phaseLabel = "已收盘归档";
            end = closeCut;
        } else {
            LocalTime t = now.toLocalTime();
            if (t.isBefore(LocalTime.of(9, 0))) {
                phase = "PRE_OPEN";
                phaseLabel = "待 09:00 开盘";
                end = start;
            } else if (t.isBefore(LocalTime.of(11, 31))) {
                phase = "MORNING";
                phaseLabel = "早盘实时搜集中";
                end = now.withSecond(0).withNano(0);
            } else if (t.isBefore(LocalTime.of(13, 0))) {
                phase = "MIDDAY";
                phaseLabel = "午间休市复盘";
                end = now.withSecond(0).withNano(0);
            } else if (!t.isAfter(LocalTime.of(15, 0))) {
                phase = "AFTERNOON";
                phaseLabel = "午后实时搜集中";
                end = now.withSecond(0).withNano(0);
            } else {
                phase = "CLOSED";
                phaseLabel = "今日盘中已定稿";
                end = closeCut;
            }
        }
        String label = start.format(DT_FMT) + " → " + end.format(DT_FMT);
        return new IntradayWindow(
                safeDate.toString(),
                start.format(DT_FMT),
                end.format(DT_FMT),
                phase,
                phaseLabel,
                label);
    }

    /**
     * 核心纯函数：聚合今日 09:00 至今五源新增快讯、盘中实时大盘与 30 只 ETF 量价溢价、以及今早盘前预判兑现对照。
     */
    public static ComputedIntraday compute(
            LocalDate tradeDate,
            IntradayWindow window,
            List<OvernightEventItem> intradayEvents,
            List<IndexCard> indices,
            TurnoverView turnover,
            List<GlobalBenchmarkCard> globals,
            List<EtfIntradayInput> etfInputs,
            List<PreMarketEtfDecision> preMarketDecisions) {
        List<OvernightEventItem> safeEvents = intradayEvents == null ? List.of() : intradayEvents;
        List<IndexCard> safeIndices = indices == null ? List.of() : indices;
        List<GlobalBenchmarkCard> safeGlobals = globals == null ? List.of() : globals;
        List<EtfIntradayInput> safeInputs = etfInputs == null ? List.of() : etfInputs;

        // 按 ETF 代码聚合今日 09:00 至今新增利好/利空消息
        Map<String, List<OvernightEventItem>> bullEventsByCode = new LinkedHashMap<>();
        Map<String, List<OvernightEventItem>> bearEventsByCode = new LinkedHashMap<>();
        for (OvernightEventItem ev : safeEvents) {
            if (ev.impacts() == null) continue;
            for (ImpactTarget imp : ev.impacts()) {
                if (imp == null || imp.code() == null) continue;
                String dir = imp.direction() == null ? ev.polarity() : imp.direction();
                if (NewsRadarDTO.POLARITY_BULLISH.equalsIgnoreCase(dir)) {
                    bullEventsByCode.computeIfAbsent(imp.code(), k -> new ArrayList<>()).add(ev);
                } else if (NewsRadarDTO.POLARITY_BEARISH.equalsIgnoreCase(dir)) {
                    bearEventsByCode.computeIfAbsent(imp.code(), k -> new ArrayList<>()).add(ev);
                }
            }
        }

        // 实时行情查找表，用于盘前预判兑现验证
        Map<String, EtfIntradayInput> inputByCode = new LinkedHashMap<>();
        for (EtfIntradayInput in : safeInputs) {
            inputByCode.put(in.code(), in);
        }

        List<IntradayEtfItem> items = new ArrayList<>(safeInputs.size());
        int catalystUp = 0;
        int lowAbsorb = 0;
        int overheatWarn = 0;
        int defensive = 0;

        for (EtfIntradayInput in : safeInputs) {
            List<OvernightEventItem> bulls = bullEventsByCode.getOrDefault(in.code(), List.of());
            List<OvernightEventItem> bears = bearEventsByCode.getOrDefault(in.code(), List.of());
            double pct = in.pctChange() == null ? 0.0 : in.pctChange().doubleValue();
            BigDecimal prem = in.premiumRatePct();
            boolean premDanger = prem != null && prem.compareTo(PREMIUM_DANGER) >= 0;
            boolean premWarn = prem != null && prem.compareTo(PREMIUM_WARN) >= 0;
            String premLevel = premDanger ? "DANGER" : premWarn ? "WARN" : "NORMAL";

            boolean isLowVal = (in.pePercentile() != null && in.pePercentile().doubleValue() <= 35.0)
                    || (in.pricePercentile1Y() != null && in.pricePercentile1Y().doubleValue() <= 25.0);

            int score = 0;
            List<String> reasons = new ArrayList<>();
            Set<String> titles = new LinkedHashSet<>();

            if (!bulls.isEmpty()) {
                score += Math.min(36, bulls.size() * 14);
                reasons.add("盘中新增利好 " + bulls.size() + " 条");
                for (OvernightEventItem ev : bulls) {
                    if (titles.size() < 3) titles.add(ev.title());
                }
            }
            if (!bears.isEmpty()) {
                score -= Math.min(36, bears.size() * 15);
                reasons.add("盘中新增利空 " + bears.size() + " 条");
                for (OvernightEventItem ev : bears) {
                    if (titles.size() < 3) titles.add(ev.title());
                }
            }
            if (pct >= 1.2) {
                score += 14;
                reasons.add("盘中走强 " + signedPct(in.pctChange()));
            } else if (pct <= -1.5) {
                score -= 14;
                reasons.add("盘中走弱 " + signedPct(in.pctChange()));
            }
            if (isLowVal) {
                score += 10;
                reasons.add("处于历史相对低位区间");
            }
            if (premDanger) {
                reasons.add("高溢价预警 " + signedPct(prem));
            } else if (premWarn) {
                reasons.add("溢价偏高 " + signedPct(prem));
            }
            if (in.preMarketHorizonLabel() != null && !in.preMarketHorizonLabel().isBlank()
                    && !PreMarketEtfDTO.HORIZON_WATCH.equals(in.preMarketHorizon())) {
                reasons.add("今早盘前：" + in.preMarketHorizonLabel());
            }

            // 四档盘中态势判定（优先级：溢价/冲高预警 > 盘中利空防守 > 盘中催化走强 > 低位承接观察 > 观望）
            String stance;
            String stanceLabel;
            String actionHint;

            if (premDanger || pct >= 3.2 || (premWarn && pct >= 1.5)) {
                stance = IntradayBriefingDTO.STANCE_OVERHEAT_WARN;
                stanceLabel = "冲高/溢价预警";
                actionHint = premDanger
                        ? "场内溢价已超 3%，严防溢价收敛造成净值外回撤，避免盲目追高。"
                        : "盘中短线拉升或溢价偏高，切忌情绪化追涨，等待分时回踩均价线确认。";
                overheatWarn++;
            } else if (!bears.isEmpty() && pct <= -0.4 || pct <= -2.2) {
                stance = IntradayBriefingDTO.STANCE_DEFENSIVE;
                stanceLabel = "盘中利空/防守";
                actionHint = !bears.isEmpty()
                        ? "盘中出现新增利空且价格走弱，暂以防守观望为主，待尾盘企稳后再核查逻辑。"
                        : "盘中跌幅扩大，避免盘中盲目接飞刀，观察尾盘量能是否缩量止跌。";
                defensive++;
            } else if ((!bulls.isEmpty() && pct >= 0.0) || (pct >= 1.35 && bears.isEmpty())) {
                stance = IntradayBriefingDTO.STANCE_CATALYST_UP;
                stanceLabel = "盘中催化走强";
                actionHint = !bulls.isEmpty()
                        ? "盘中新增消息与量价形成正向共振，可重点跟踪分时承接与持续性。"
                        : "盘中资金主动走强且暂无利空干扰，留意是否伴随持续放量。";
                catalystUp++;
            } else if (isLowVal && bears.isEmpty() && pct >= -0.8 && (!bulls.isEmpty() || pct >= 0.25)) {
                stance = IntradayBriefingDTO.STANCE_LOW_ABSORB;
                stanceLabel = "低位承接观察";
                actionHint = "当前估值/价格处于相对低位区间且盘中承接稳健，可结合个人仓位纪律分批跟踪。";
                lowAbsorb++;
            } else {
                stance = IntradayBriefingDTO.STANCE_NEUTRAL;
                stanceLabel = "常规观察";
                actionHint = "盘中暂未出现强催化或显著异动，按原定计划耐心观察即可。";
            }

            items.add(new IntradayEtfItem(
                    in.code(), in.name(), in.groupKey(), in.groupLabel(), in.qdii(),
                    in.heldByUser(), in.watchedByUser(),
                    stance, stanceLabel, actionHint,
                    in.livePrice(), in.pctChange(), in.amountYi(),
                    prem, premLevel, in.pePercentile(), in.pricePercentile1Y(), in.trendKey(),
                    in.preMarketHorizon(), in.preMarketHorizonLabel(),
                    score, List.copyOf(reasons), List.copyOf(titles)));
        }

        // 按关注优先级排序：催化走强 → 冲高预警 → 利空防守 → 低位承接 → 常规观察，再按绝对涨跌幅与得分排序
        items.sort(Comparator
                .comparingInt((IntradayEtfItem i) -> stancePriority(i.stance()))
                .thenComparingInt((IntradayEtfItem i) -> -Math.abs(i.score()))
                .thenComparing((IntradayEtfItem i) -> i.pctChange() == null ? 0.0 : -Math.abs(i.pctChange().doubleValue())));

        List<PreMarketVerifyItem> verifyList = buildPreMarketVerification(preMarketDecisions, inputByCode);

        String marketSummary = buildMarketSummary(
                window, safeIndices, turnover, safeEvents.size(),
                catalystUp, lowAbsorb, overheatWarn, defensive);

        IntradayMarketSnapshot snapshot = new IntradayMarketSnapshot(
                window, safeIndices, turnover, safeGlobals, verifyList);

        return new ComputedIntraday(
                tradeDate, snapshot, marketSummary,
                catalystUp, lowAbsorb, overheatWarn, defensive,
                safeEvents.size(), safeEvents, items);
    }

    private static int stancePriority(String stance) {
        if (IntradayBriefingDTO.STANCE_CATALYST_UP.equals(stance)) return 1;
        if (IntradayBriefingDTO.STANCE_OVERHEAT_WARN.equals(stance)) return 2;
        if (IntradayBriefingDTO.STANCE_DEFENSIVE.equals(stance)) return 3;
        if (IntradayBriefingDTO.STANCE_LOW_ABSORB.equals(stance)) return 4;
        return 5;
    }

    private static List<PreMarketVerifyItem> buildPreMarketVerification(
            List<PreMarketEtfDecision> preDecisions, Map<String, EtfIntradayInput> liveByCode) {
        if (preDecisions == null || preDecisions.isEmpty()) return List.of();
        List<PreMarketVerifyItem> out = new ArrayList<>();
        for (PreMarketEtfDecision d : preDecisions) {
            if (d == null || PreMarketEtfDTO.HORIZON_WATCH.equals(d.horizon())) continue;
            EtfIntradayInput live = liveByCode.get(d.code());
            if (live == null || live.pctChange() == null) continue;
            double pct = live.pctChange().doubleValue();
            BigDecimal prem = live.premiumRatePct();
            String status;
            String label;
            if (PreMarketEtfDTO.HORIZON_AVOID.equals(d.horizon())) {
                if (pct <= -0.3 || (prem != null && prem.compareTo(PREMIUM_DANGER) >= 0)) {
                    status = "AVOID_HIT";
                    label = "避坑命中";
                } else {
                    status = "DIVERGED";
                    label = "盘中反抽";
                }
            } else {
                if (prem != null && prem.compareTo(PREMIUM_DANGER) >= 0 || pct >= 3.2) {
                    status = "OVERHEATED";
                    label = "冲高透支";
                } else if (pct >= 0.4) {
                    status = "REALIZED";
                    label = "盘前兑现";
                } else if (pct <= -0.8) {
                    status = "DIVERGED";
                    label = "高开分化";
                } else {
                    status = "FLAT";
                    label = "平盘震荡";
                }
            }
            out.add(new PreMarketVerifyItem(
                    d.code(), d.name(), d.horizon(), d.horizonLabel(),
                    live.pctChange(), prem, status, label));
            if (out.size() >= 10) break;
        }
        return out;
    }

    private static String buildMarketSummary(
            IntradayWindow window,
            List<IndexCard> indices,
            TurnoverView turnover,
            int newsCount,
            int catalystUp,
            int lowAbsorb,
            int overheatWarn,
            int defensive) {
        StringBuilder sb = new StringBuilder();
        sb.append(window.sessionPhaseLabel()).append("（").append(window.label()).append("）：");
        if (!indices.isEmpty()) {
            IndexCard sh = indices.get(0);
            sb.append(sh.name()).append(" ").append(signedPct(sh.pctChange()));
            if (indices.size() >= 3) {
                IndexCard cyb = indices.get(2);
                sb.append("、").append(cyb.name()).append(" ").append(signedPct(cyb.pctChange()));
            }
        }
        if (turnover != null && turnover.totalAmountYi() != null) {
            sb.append("，两市成交 ").append(turnover.totalAmountYi().setScale(0, RoundingMode.HALF_UP)).append(" 亿");
            if (turnover.changeLabel() != null && !turnover.changeLabel().isBlank()) {
                sb.append("（").append(turnover.changeLabel()).append("）");
            }
        }
        sb.append("。开盘至今搜集高价值盘中消息 ").append(newsCount).append(" 条，识别催化走强 ")
                .append(catalystUp).append(" / 低位承接 ").append(lowAbsorb)
                .append(" / 冲高预警 ").append(overheatWarn)
                .append(" / 利空防守 ").append(defensive).append(" 只。");
        return sb.toString();
    }

    public static String buildAiSystemPrompt() {
        return """
                你是资深 A 股与 ETF 盘中投研总监。请严格基于用户提供的「今日 09:00 至今盘中新增消息、实时指数与成交量、盘中 ETF 四档态势及盘前兑现对照」输出简明、克制、客观的盘中作战复盘（Markdown，控制在 550 字以内）。
                结构固定为四段：
                1. **盘面温度与主线切换**（结合大盘指数、实时成交放缩量与 09:00 后新消息主线）
                2. **盘中催化与低位承接焦点**（点出具体 ETF 名称与代码，说明是盘中新催化还是低位承接）
                3. **盘前预判兑现与证伪核查**（简述早盘方向哪些走强、哪些分化或溢价透支）
                4. **盘中纪律与防追高提示**（明确提示高溢价/冲高风险与尾盘观察重点）
                铁律：严禁出现任何收益承诺、确定性涨跌断言、具体价位预测、激进重仓鼓动或荐股交易指令，严禁编造未提供的数字。
                """;
    }

    public static String buildAiUserPrompt(ComputedIntraday c, String checkpointLabel) {
        StringBuilder sb = new StringBuilder();
        sb.append("交易日：").append(c.tradeDate())
                .append(" | 节点：").append(checkpointLabel == null ? "盘中实时" : checkpointLabel)
                .append(" | 窗口：").append(c.snapshot().window().label()).append("\n");
        sb.append("盘面总览：").append(c.marketSummary()).append("\n\n");

        sb.append("【今日 09:00 至今新增核心盘中快讯（前 10 条）】\n");
        if (c.headlineEvents().isEmpty()) {
            sb.append("- 开盘至今暂未出现高权重突发快讯。\n");
        } else {
            int max = Math.min(10, c.headlineEvents().size());
            for (int i = 0; i < max; i++) {
                OvernightEventItem ev = c.headlineEvents().get(i);
                sb.append("- [").append(ev.publishedAt()).append("][").append(ev.tierLabel()).append("/")
                        .append(ev.polarityLabel()).append("] ").append(ev.title()).append("\n");
            }
        }

        sb.append("\n【盘中 ETF 重点态势】\n");
        int shown = 0;
        for (IntradayEtfItem item : c.etfItems()) {
            if (IntradayBriefingDTO.STANCE_NEUTRAL.equals(item.stance())) continue;
            sb.append("- ").append(item.name()).append("(").append(item.code()).append(") [")
                    .append(item.stanceLabel()).append("] 涨跌 ").append(signedPct(item.pctChange()));
            if (item.premiumRatePct() != null) {
                sb.append(" 溢价 ").append(signedPct(item.premiumRatePct()));
            }
            if (!item.reasons().isEmpty()) {
                sb.append(" | ").append(String.join("；", item.reasons()));
            }
            sb.append("\n");
            if (++shown >= 12) break;
        }

        if (!c.snapshot().preMarketVerify().isEmpty()) {
            sb.append("\n【今早盘前预判 vs 盘中兑现】\n");
            for (PreMarketVerifyItem v : c.snapshot().preMarketVerify()) {
                sb.append("- ").append(v.name()).append("(").append(v.code()).append(") 盘前[")
                        .append(v.preMarketHorizonLabel()).append("] → 盘中 ")
                        .append(signedPct(v.intradayPct())).append("（").append(v.verifyLabel()).append("）\n");
            }
        }
        return sb.toString();
    }

    public static String buildRuleSummaryMarkdown(ComputedIntraday c) {
        StringBuilder sb = new StringBuilder();
        sb.append("### 盘中实时态势总览（").append(c.snapshot().window().label()).append("）\n\n");
        sb.append(c.marketSummary()).append("\n\n");

        List<IntradayEtfItem> upList = c.etfItems().stream()
                .filter(i -> IntradayBriefingDTO.STANCE_CATALYST_UP.equals(i.stance())).limit(4).toList();
        if (!upList.isEmpty()) {
            sb.append("**🔥 盘中催化走强**：");
            sb.append(String.join("、", upList.stream()
                    .map(i -> i.name() + "(" + i.code() + " " + signedPct(i.pctChange()) + ")").toList()));
            sb.append("\n\n");
        }

        List<IntradayEtfItem> warnList = c.etfItems().stream()
                .filter(i -> IntradayBriefingDTO.STANCE_OVERHEAT_WARN.equals(i.stance())).limit(4).toList();
        if (!warnList.isEmpty()) {
            sb.append("**⚡ 冲高 / 高溢价预警**：");
            sb.append(String.join("、", warnList.stream()
                    .map(i -> i.name() + "(" + i.code() + " " + signedPct(i.pctChange())
                            + (i.premiumRatePct() != null ? "/溢价" + signedPct(i.premiumRatePct()) : "") + ")").toList()));
            sb.append("\n\n");
        }

        List<IntradayEtfItem> defList = c.etfItems().stream()
                .filter(i -> IntradayBriefingDTO.STANCE_DEFENSIVE.equals(i.stance())).limit(4).toList();
        if (!defList.isEmpty()) {
            sb.append("**🛡️ 盘中利空 / 防守提示**：");
            sb.append(String.join("、", defList.stream()
                    .map(i -> i.name() + "(" + i.code() + " " + signedPct(i.pctChange()) + ")").toList()));
            sb.append("\n\n");
        }

        sb.append("> ").append(IntradayBriefingDTO.DISCLAIMER);
        return sb.toString();
    }

    /** 企微 4096 字节防截断紧凑版盘中推送正文。 */
    public static String buildCompactPushMarkdown(
            LocalDate tradeDate, String checkpointLabel, String marketSummary,
            List<OvernightEventItem> events, List<IntradayEtfItem> etfItems, String aiSummary) {
        StringBuilder sb = new StringBuilder();
        sb.append("## ⚡ ").append(tradeDate).append(" 盘中实时作战简报");
        if (checkpointLabel != null && !checkpointLabel.isBlank()) {
            sb.append("（").append(checkpointLabel).append("）");
        }
        sb.append("\n\n").append(marketSummary == null ? "" : marketSummary).append("\n\n");

        if (events != null && !events.isEmpty()) {
            sb.append("### 盘中新增核心消息\n");
            int max = Math.min(5, events.size());
            for (int i = 0; i < max; i++) {
                OvernightEventItem ev = events.get(i);
                sb.append("- `").append(ev.publishedAt().length() >= 16 ? ev.publishedAt().substring(11, 16) : ev.publishedAt())
                        .append("` [").append(ev.polarityLabel()).append("] ").append(ev.title()).append("\n");
            }
            sb.append("\n");
        }

        if (etfItems != null) {
            List<IntradayEtfItem> focus = etfItems.stream()
                    .filter(i -> !IntradayBriefingDTO.STANCE_NEUTRAL.equals(i.stance()))
                    .limit(6).toList();
            if (!focus.isEmpty()) {
                sb.append("### 盘中重点 ETF 态势\n");
                for (IntradayEtfItem it : focus) {
                    sb.append("- **").append(it.name()).append("**(").append(it.code()).append(") `")
                            .append(it.stanceLabel()).append("` ").append(signedPct(it.pctChange()));
                    if (it.premiumRatePct() != null && it.premiumRatePct().compareTo(PREMIUM_WARN) >= 0) {
                        sb.append(" · 溢价").append(signedPct(it.premiumRatePct()));
                    }
                    sb.append("\n");
                }
                sb.append("\n");
            }
        }

        if (aiSummary != null && !aiSummary.isBlank()) {
            sb.append("### 盘中策略要点\n").append(aiSummary.trim()).append("\n");
        }

        return truncateUtf8Bytes(sb.toString(), 3700);
    }

    public static boolean containsBannedWord(String text) {
        if (text == null || text.isBlank()) return false;
        for (String w : PreMarketEtfEngine.BANNED_WORDS) {
            if (text.contains(w)) return true;
        }
        return false;
    }

    private static String truncateUtf8Bytes(String s, int maxBytes) {
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= maxBytes) return s;
        StringBuilder sb = new StringBuilder();
        int used = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            int len = String.valueOf(c).getBytes(StandardCharsets.UTF_8).length;
            if (used + len > maxBytes - 30) break;
            sb.append(c);
            used += len;
        }
        sb.append("\n\n> 详情请在「市场观察 → 盘中实时作战简报」查看完整内容。");
        return sb.toString();
    }

    private static String signedPct(BigDecimal v) {
        if (v == null) return "--";
        BigDecimal scaled = v.setScale(2, RoundingMode.HALF_UP);
        return (scaled.signum() > 0 ? "+" : "") + scaled.toPlainString() + "%";
    }
}

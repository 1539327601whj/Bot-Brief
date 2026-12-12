package com.ai.daily.portfolio;

import java.math.BigDecimal;
import java.util.List;

/**
 * 个人持仓「每日三时段（盘前 / 午间盘中 / 盘后）新闻政策研判与优质 ETF 推荐」数据契约（ADR-025）。
 */
public final class PortfolioBriefingDTO {

    public static final String SESSION_PRE_MARKET = "PRE_MARKET";
    public static final String SESSION_MIDDAY = "MIDDAY";
    public static final String SESSION_POST_MARKET = "POST_MARKET";

    private PortfolioBriefingDTO() {}

    public static String sessionLabel(String sessionType) {
        if (SESSION_PRE_MARKET.equals(sessionType)) return "盘前策略（09:00 前）";
        if (SESSION_MIDDAY.equals(sessionType)) return "午间盘中（11:30–13:00）";
        if (SESSION_POST_MARKET.equals(sessionType)) return "盘后复盘（15:00 后）";
        return "实时研判";
    }

    public static String shortSessionLabel(String sessionType) {
        if (SESSION_PRE_MARKET.equals(sessionType)) return "盘前";
        if (SESSION_MIDDAY.equals(sessionType)) return "午间";
        if (SESSION_POST_MARKET.equals(sessionType)) return "盘后";
        return "研判";
    }

    /** 筛选出的当日重磅新闻 / 政策 / 隔夜外盘事件。 */
    public record BriefingEventItem(
            String id,
            String title,
            String source,
            String publishedAt,
            String tier,               // TIER_L1 / TIER_L2 / TIER_L3 / GLOBAL
            String tierLabel,          // L1 政策重磅 / L2 行业催化 / 隔夜外盘 / 市场快讯
            String polarity,           // POSITIVE / NEGATIVE / NEUTRAL
            String polarityLabel,      // 偏利好 / 偏利空 / 中性
            List<String> affectedCodes,
            List<String> affectedNames,
            String url
    ) {}

    /** 逐只持仓的当日消息面 × 基本面 × 短/长线策略研判。 */
    public record HoldingBriefingImpact(
            String rawCode,
            String name,
            String assetType,
            String assetGroupLabel,
            BigDecimal weightPct,
            BigDecimal pctChange,
            BigDecimal pnlPct,
            BigDecimal premiumRatePct,
            BigDecimal pePercentile,
            BigDecimal pricePercentile,
            String impactKey,          // BULLISH / BEARISH / MIXED / NEUTRAL
            String impactLabel,        // 偏利好 / 偏利空 / 多空交织 / 中性平稳
            String impactReason,       // 当日消息/政策/外盘影响说明
            List<String> matchedHeadlines,
            String fundamentalBrief,   // 估值/位置/均线/溢价一句话
            String shortTermStance,    // 短线标签（如 关注企稳 / 防溢价回撤 / 偏强跟踪 / 谨慎防压）
            String shortTermDetail,    // 短线操作/观察参考（1–2 周）
            String longTermStance,     // 长线标签（如 低位定投区 / 底仓持有 / 中位平衡 / 高位收敛）
            String longTermDetail      // 长线配置参考（6–24 个月）
    ) {}

    /** 未持有的优质 ETF 观察推荐（分短线催化 & 长线低估互补）。 */
    public record EtfOpportunityPick(
            String code,
            String name,
            String categoryLabel,
            String track,              // SHORT_TERM / LONG_TERM
            String trackLabel,         // 短线催化观察 / 长线低估互补
            BigDecimal livePrice,
            BigDecimal pctChange,
            BigDecimal premiumRatePct,
            BigDecimal peTtm,
            BigDecimal pePercentile,
            BigDecimal pricePercentile,
            String complementTag,      // 组合互补标签（如「补齐红利防守」「低相关分散」「政策催化顺势」）
            String shortTermView,      // 短线视角
            String longTermView,       // 长线视角
            String rationale           // 入选核心逻辑
    ) {}

    public record BriefingHistorySlot(
            Long id,
            String tradeDate,
            String sessionType,
            String sessionLabel,
            boolean aiGenerated,
            boolean pushed,
            String generatedAt
    ) {}

    /** 单份完整时段研判报告视图。 */
    public record BriefingReportView(
            Long id,
            String tradeDate,
            String sessionType,
            String sessionLabel,
            String marketSummary,
            int bullishCount,
            int bearishCount,
            int mixedCount,
            int neutralCount,
            List<BriefingEventItem> headlineEvents,
            List<HoldingBriefingImpact> holdingImpacts,
            List<EtfOpportunityPick> etfPicks,
            String summaryMarkdown,
            boolean aiGenerated,
            boolean pushed,
            String generatedAt,
            List<BriefingHistorySlot> recentHistory,
            String disclaimer
    ) {}
}

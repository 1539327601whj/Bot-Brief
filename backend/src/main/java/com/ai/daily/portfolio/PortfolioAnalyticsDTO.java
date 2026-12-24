package com.ai.daily.portfolio;

import com.ai.daily.portfolio.PortfolioDTO.StyleExposureView;

import java.math.BigDecimal;
import java.util.List;

/**
 * 个人实盘持仓复盘分析（每日净值曲线对比沪深300）、自动 diff 交易流水、单标的条件预警与 What-If 调仓沙盘 DTO（ADR-028）。
 */
public final class PortfolioAnalyticsDTO {

    public static final String COND_PRICE_BELOW = "PRICE_BELOW";
    public static final String COND_PRICE_ABOVE = "PRICE_ABOVE";
    public static final String COND_PE_PCT_BELOW = "PE_PCT_BELOW";
    public static final String COND_PREMIUM_BELOW = "PREMIUM_BELOW";
    public static final String COND_PREMIUM_ABOVE = "PREMIUM_ABOVE";
    public static final String COND_PNL_PCT_BELOW = "PNL_PCT_BELOW";
    public static final String COND_PNL_PCT_ABOVE = "PNL_PCT_ABOVE";
    public static final String COND_RECLAIM_MA20 = "RECLAIM_MA20";

    private PortfolioAnalyticsDTO() {}

    public static String labelOfCondition(String type) {
        if (type == null) return "条件提醒";
        return switch (type) {
            case COND_PRICE_BELOW -> "现价跌破（元）";
            case COND_PRICE_ABOVE -> "现价涨破（元）";
            case COND_PE_PCT_BELOW -> "PE 分位低于（%）";
            case COND_PREMIUM_BELOW -> "IOPV 溢价回落至（%）";
            case COND_PREMIUM_ABOVE -> "IOPV 溢价高于（%）";
            case COND_PNL_PCT_BELOW -> "累计浮亏触及（%）";
            case COND_PNL_PCT_ABOVE -> "累计浮盈达到（%）";
            case COND_RECLAIM_MA20 -> "企稳重新站上 MA20（偏离 %）";
            default -> type;
        };
    }

    public static String labelOfAction(String action) {
        if (action == null) return "调仓";
        return switch (action) {
            case "BUY_NEW" -> "新开仓";
            case "ADD" -> "加仓";
            case "REDUCE" -> "减仓";
            case "SELL_ALL" -> "清仓";
            default -> action;
        };
    }

    /** 每日收盘净值快照点（带相对首日的组合收益率 vs 沪深300基准收益率）。 */
    public record DailySnapshotPoint(
            String tradeDate,
            BigDecimal totalAssets,
            BigDecimal marketValue,
            BigDecimal cashBalance,
            BigDecimal totalCost,
            BigDecimal totalPnl,
            BigDecimal totalPnlPct,
            BigDecimal dayPnl,
            BigDecimal portfolioCumReturnPct,
            BigDecimal csi300CumReturnPct,
            BigDecimal excessReturnPct,
            int holdingsCount,
            int healthScore
    ) {}

    /** 单只持仓的盈亏贡献度条目。 */
    public record PnlContributionItem(
            String rawCode,
            String name,
            String assetGroupLabel,
            BigDecimal weightPct,
            BigDecimal pnlAmount,
            BigDecimal pnlPct,
            BigDecimal dayPnl
    ) {}

    /** 自动 diff 生成的交易流水记录。 */
    public record TradeLogItem(
            Long id,
            String tradeDate,
            String rawCode,
            String assetType,
            String name,
            String actionType,
            String actionLabel,
            long deltaShares,
            long beforeShares,
            long afterShares,
            BigDecimal refPrice,
            BigDecimal estAmount,
            BigDecimal beforeAvgCost,
            BigDecimal afterAvgCost,
            String syncSource,
            String note,
            String createdAt
    ) {}

    /** 单标的条件预警闹钟视图。 */
    public record PriceAlertView(
            Long id,
            String rawCode,
            String name,
            String conditionType,
            String conditionLabel,
            BigDecimal thresholdValue,
            String note,
            boolean enabled,
            String lastTriggeredDate,
            int triggeredCount,
            BigDecimal currentMetricValue,
            boolean currentlyTriggered,
            String statusText
    ) {}

    public record CreatePriceAlertRequest(
            String rawCode,
            String name,
            String conditionType,
            BigDecimal thresholdValue,
            String note
    ) {}

    /** 实盘复盘分析总览（净值曲线 + 沪深300对比 + 盈亏贡献 + 自动交易流水 + 条件预警）。 */
    public record PortfolioAnalyticsView(
            int snapshotDays,
            BigDecimal latestPortfolioReturnPct,
            BigDecimal latestCsi300ReturnPct,
            BigDecimal latestExcessReturnPct,
            BigDecimal maxDrawdownPct,
            List<DailySnapshotPoint> navCurve,
            List<PnlContributionItem> pnlContributions,
            List<TradeLogItem> tradeLogs,
            List<PriceAlertView> alerts
    ) {}

    /** What-If 调仓沙盘单条拟调仓指令。 */
    public record WhatIfAdjustment(
            String rawCode,
            String name,
            String assetGroup,
            Long deltaShares,          // 现有持仓增减份额（如 -1000 / +500）
            BigDecimal deltaAmountYuan // 或者直接填拟买入/卖出金额（元，新增 ETF 时尤为方便）
    ) {}

    public record WhatIfRequest(
            List<WhatIfAdjustment> adjustments
    ) {}

    public record WhatIfGroupShift(
            String groupKey,
            String groupLabel,
            BigDecimal beforePct,
            BigDecimal afterPct,
            BigDecimal deltaPct
    ) {}

    public record WhatIfSnapshotSummary(
            BigDecimal totalAssets,
            BigDecimal marketValue,
            BigDecimal cashBalance,
            BigDecimal positionRatioPct,
            int holdingsCount,
            int healthScore,
            BigDecimal maxSingleWeightPct,
            String topSingleName,
            StyleExposureView styleExposure,
            int highCorrelationPairCount
    ) {}

    public record WhatIfComparisonView(
            WhatIfSnapshotSummary before,
            WhatIfSnapshotSummary after,
            int healthScoreDelta,
            BigDecimal cashDelta,
            List<WhatIfGroupShift> groupShifts,
            List<String> summaryNotes
    ) {}

    /** 个人实盘每周五复盘周报视图（ADR-031）。 */
    public record WeeklyReviewView(
            String weekLabel,
            String fromDate,
            String toDate,
            int snapshotDays,
            BigDecimal weekReturnPct,
            BigDecimal csi300WeekReturnPct,
            BigDecimal excessReturnPct,
            BigDecimal maxDrawdownPct,
            BigDecimal latestTotalAssets,
            BigDecimal totalPnl,
            BigDecimal totalPnlPct,
            int healthScore,
            List<PnlContributionItem> topWinners,
            List<PnlContributionItem> topLosers,
            List<TradeLogItem> weekTrades,
            List<String> upcomingMacroAlerts,
            String summaryMarkdown,
            boolean aiGenerated,
            String generatedAt,
            String disclaimer
    ) {}
}

package com.ai.daily.marketflow;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 「每日成交量与真实资金流账本」数据传输对象。
 *
 * <p>严格单位约定：
 * <ul>
 *   <li>A 股成交额、两融、ETF 净申赎：人民币<b>元</b>；前端按亿/万格式化展示。</li>
 *   <li>港股通南向资金：<b>港元</b>；前端按亿港元展示，避免与人民币混算。</li>
 *   <li>A 股指数成交量：<b>手</b>；ETF 份额：<b>份</b>。</li>
 *   <li>所有缺失值保持 {@code null}，绝不写 0 伪装真实零值。</li>
 * </ul>
 */
public final class MarketFlowDTO {

    private MarketFlowDTO() {
    }

    public record MarketFlowRow(
            LocalDate tradeDate,
            BigDecimal shAmount,
            BigDecimal szAmount,
            BigDecimal bjAmount,
            BigDecimal totalAmount,
            BigDecimal shVolume,
            BigDecimal szVolume,
            BigDecimal totalVolume,
            BigDecimal shClose,
            BigDecimal shPctChange,
            BigDecimal szClose,
            BigDecimal szPctChange,
            Integer upCount,
            Integer downCount,
            Integer flatCount,
            BigDecimal mainNetInflow,
            BigDecimal marginBalance,
            BigDecimal marginFinanceBalance,
            BigDecimal marginShortBalance,
            BigDecimal marginBuyAmount,
            BigDecimal marginRepayAmount,
            BigDecimal marginNetBuy,
            BigDecimal southboundNetInflow,
            BigDecimal southboundShNet,
            BigDecimal southboundSzNet,
            BigDecimal southboundDealAmount,
            String turnoverSource,
            String breadthSource,
            String marginSource,
            String southboundSource
    ) {
    }

    public record MarketFlowPoint(
            String tradeDate,
            BigDecimal shAmount,
            BigDecimal szAmount,
            BigDecimal bjAmount,
            BigDecimal totalAmount,
            BigDecimal totalAmountMa20,
            BigDecimal totalVolume,
            BigDecimal shClose,
            BigDecimal shPctChange,
            BigDecimal szClose,
            BigDecimal szPctChange,
            Integer upCount,
            Integer downCount,
            Integer flatCount,
            BigDecimal upRatioPct,
            BigDecimal mainNetInflow,
            BigDecimal marginBalance,
            BigDecimal marginFinanceBalance,
            BigDecimal marginBuyAmount,
            BigDecimal marginBuyRatioPct,
            BigDecimal marginNetBuy,
            BigDecimal southboundNetInflow,
            BigDecimal southboundShNet,
            BigDecimal southboundSzNet,
            BigDecimal southboundDealAmount,
            BigDecimal hs300Close,
            BigDecimal csi1000Close,
            BigDecimal styleRatio,
            BigDecimal broadEtfNetFlow,
            BigDecimal top5IndustrySharePct
    ) {
    }

    /** 客观多维量能状态徽标（仅陈述统计口径与水位，不含任何操作建议）。 */
    public record RegimeSignalItem(
            String dimension,
            String label,
            String valueText,
            String tone
    ) {
    }

    public record MarketOverview(
            String earliestTurnoverDate,
            String latestTurnoverDate,
            BigDecimal latestTotalAmount,
            BigDecimal prevTotalAmount,
            BigDecimal amountDelta,
            BigDecimal amountDeltaPct,
            BigDecimal totalAmountMa20,
            BigDecimal vsMa20Ratio,
            BigDecimal turnoverPercentile1Y,
            BigDecimal turnoverPercentileAll,
            int turnoverHistoryDays,
            String temperatureCode,
            String temperatureLabel,
            BigDecimal latestTotalVolume,
            BigDecimal latestBjAmount,
            Integer upCount,
            Integer downCount,
            Integer flatCount,
            BigDecimal latestUpRatioPct,
            BigDecimal mainNetInflow,
            String latestMarginDate,
            BigDecimal latestMarginBalance,
            BigDecimal latestMarginFinanceBalance,
            BigDecimal latestMarginBuyRatioPct,
            BigDecimal latestMarginNetBuy,
            BigDecimal marginNetBuy5D,
            BigDecimal marginNetBuy20D,
            String latestSouthboundDate,
            BigDecimal latestSouthboundNet,
            BigDecimal southboundNet5D,
            BigDecimal southboundNet20D,
            BigDecimal broadEtfNetFlow5D,
            List<RegimeSignalItem> regimeSignals,
            List<MarketFlowPoint> series
    ) {
    }

    public record EtfShareFlowRow(
            String etfCode,
            LocalDate tradeDate,
            String exchange,
            String etfName,
            BigDecimal totalUnits,
            BigDecimal unitsDelta,
            BigDecimal refPrice,
            BigDecimal estNetFlow,
            BigDecimal turnoverAmount,
            String source
    ) {
    }

    public record EtfFlowItem(
            String etfCode,
            String etfName,
            String exchange,
            String category,
            String categoryLabel,
            String indexName,
            boolean inCorePool,
            String tradeDate,
            BigDecimal totalUnits,
            BigDecimal unitsDelta1D,
            BigDecimal refPrice,
            BigDecimal estNetFlow1D,
            BigDecimal estNetFlow5D,
            BigDecimal estNetFlow20D,
            int streakDays,
            BigDecimal turnoverAmount,
            int historyDays,
            String source
    ) {
    }

    public record EtfCategoryFlowSummary(
            String category,
            String categoryLabel,
            int etfCount,
            BigDecimal estNetFlow1D,
            BigDecimal estNetFlow5D,
            BigDecimal estNetFlow20D,
            BigDecimal totalTurnover1D
    ) {
    }

    public record EtfFlowOverview(
            String latestTradeDate,
            String sseLatestDate,
            String szseLatestDate,
            int trackedCount,
            int validFlowCount1D,
            BigDecimal totalEstNetFlow1D,
            BigDecimal totalEstNetFlow5D,
            List<EtfCategoryFlowSummary> categorySummaries,
            List<EtfFlowItem> topInflows,
            List<EtfFlowItem> topOutflows,
            List<EtfFlowItem> items
    ) {
    }

    public record EtfFlowHistoryPoint(
            String tradeDate,
            BigDecimal totalUnits,
            BigDecimal unitsDelta,
            BigDecimal refPrice,
            BigDecimal estNetFlow,
            BigDecimal turnoverAmount,
            String source
    ) {
    }

    public record EtfFlowHistoryView(
            String etfCode,
            String etfName,
            String exchange,
            List<EtfFlowHistoryPoint> points
    ) {
    }

    public record SectorFlowRecord(
            LocalDate tradeDate,
            String scope,
            String sectorName,
            int constituentCount,
            BigDecimal totalAmount,
            BigDecimal amountSharePct,
            BigDecimal avgTurnoverRate,
            BigDecimal avgPctChange,
            Integer upCount,
            Integer downCount,
            BigDecimal totalMarketCap,
            String source
    ) {
    }

    public record SectorCrowdingItem(
            String scope,
            String sectorName,
            String tradeDate,
            int constituentCount,
            BigDecimal totalAmount,
            BigDecimal amountSharePct,
            BigDecimal shareMa20Pct,
            BigDecimal shareDeltaVsMa20,
            BigDecimal sharePercentile,
            int historyDays,
            String crowdingCode,
            String crowdingLabel,
            BigDecimal avgTurnoverRate,
            BigDecimal avgPctChange,
            Integer upCount,
            Integer downCount
    ) {
    }

    public record SectorCrowdingOverview(
            String scope,
            String scopeLabel,
            String latestTradeDate,
            int historyDays,
            List<SectorCrowdingItem> topCrowded,
            List<SectorCrowdingItem> topCold,
            List<SectorCrowdingItem> items
    ) {
    }

    public record SectorTrendPoint(
            String tradeDate,
            BigDecimal totalAmount,
            BigDecimal amountSharePct,
            BigDecimal avgPctChange,
            int constituentCount
    ) {
    }

    public record SectorTrendView(
            String scope,
            String sectorName,
            List<SectorTrendPoint> points
    ) {
    }

    public record LedgerStatus(
            String generatedAt,
            int marketDaysCount,
            int etfFlowDaysCount,
            int industrySectorDaysCount,
            int etfCategoryDaysCount,
            boolean hasAnyData,
            List<String> notes
    ) {
    }

    public record LedgerDashboard(
            MarketOverview market,
            EtfFlowOverview etfFlows,
            SectorCrowdingOverview industryCrowding,
            SectorCrowdingOverview etfCategoryCrowding,
            LedgerStatus status,
            String disclaimer
    ) {
    }

    public record SyncReport(
            String runAt,
            boolean backfill,
            int turnoverDaysWritten,
            boolean breadthUpdated,
            int marginDaysWritten,
            int southboundDaysWritten,
            int sseEtfRowsWritten,
            int szseEtfRowsWritten,
            int etfFlowRecomputed,
            int industrySectorRowsWritten,
            int etfCategorySectorRowsWritten,
            List<String> notes
    ) {
    }
}

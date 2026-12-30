package com.ai.daily.screener;

import java.math.BigDecimal;
import java.util.List;

/**
 * 「全球与跨市场风向全历史日 K 与位置趋势」前后端数据契约（ADR-039）。
 */
public final class GlobalBenchmarkKlineDTO {

    public static final String DISCLAIMER =
            "免责声明：本页基于公开海外指数、国际期货与外汇全历史日 K 数据计算价格分位、均线趋势与区间回撤，"
                    + "仅作跨市场节奏观察与投研辅助，不构成任何证券投资建议或收益承诺。";

    private GlobalBenchmarkKlineDTO() {}

    public record DailyBarView(
            String tradeDate,
            BigDecimal open,
            BigDecimal high,
            BigDecimal low,
            BigDecimal close,
            BigDecimal volume,
            BigDecimal pctChange,
            BigDecimal ma5,
            BigDecimal ma20,
            BigDecimal ma60,
            BigDecimal netFlowYuan,
            BigDecimal flowAuxValue
    ) {
        public DailyBarView(
                String tradeDate,
                BigDecimal open,
                BigDecimal high,
                BigDecimal low,
                BigDecimal close,
                BigDecimal volume,
                BigDecimal pctChange,
                BigDecimal ma5,
                BigDecimal ma20,
                BigDecimal ma60) {
            this(tradeDate, open, high, low, close, volume, pctChange, ma5, ma20, ma60, null, null);
        }

        public DailyBarView withFlow(BigDecimal flow, BigDecimal aux) {
            return new DailyBarView(
                    tradeDate, open, high, low, close, volume, pctChange, ma5, ma20, ma60, flow, aux);
        }
    }

    /** K 线副图资金流口径与覆盖元数据（按 ETF / 个股 / 指数区分真实口径，严禁跨口径混用）。 */
    public record CapitalFlowMeta(
            boolean supported,
            boolean hasData,
            String kind,            // ETF_SHARE_FLOW / STOCK_MAIN_FLOW / INDEX_MARGIN_FLOW / NONE
            String label,           // 如：ETF官方净申赎 / 主力资金净流 / 两市融资净买
            String sourceLabel,     // 如：上交所官方份额 · T+1早间终值 / 东财主力资金 · 收盘更新
            String unitLabel,       // 元
            int validBars,
            String earliestDate,
            String latestDate,
            String note
    ) {}

    public record RelatedEtfLink(
            String code,
            String name,
            String relationNote
    ) {}

    public record PositionTrendDiagnosis(
            String positionKey,             // LOW / NEUTRAL / HIGH / UNKNOWN
            String positionLabel,
            String trendKey,                // UP / SIDEWAYS / DOWN / UNKNOWN
            String trendLabel,
            BigDecimal percentile1Y,
            BigDecimal percentile3Y,
            BigDecimal percentile5Y,
            BigDecimal percentileAll,
            BigDecimal high1Y,
            BigDecimal low1Y,
            BigDecimal drawdownFrom1YHighPct,
            BigDecimal reboundFrom1YLowPct,
            BigDecimal change5dPct,
            BigDecimal change20dPct,
            BigDecimal change60dPct,
            BigDecimal ma5,
            BigDecimal ma20,
            BigDecimal ma60,
            boolean inverseChinaRisk,
            String directionNote,
            String summary,
            BigDecimal reboundBasePrice,
            String reboundBaseDate,
            boolean reboundFromPostHigh
    ) {
        /** 兼容既有 21 参构造器。 */
        public PositionTrendDiagnosis(
                String positionKey,
                String positionLabel,
                String trendKey,
                String trendLabel,
                BigDecimal percentile1Y,
                BigDecimal percentile3Y,
                BigDecimal percentile5Y,
                BigDecimal percentileAll,
                BigDecimal high1Y,
                BigDecimal low1Y,
                BigDecimal drawdownFrom1YHighPct,
                BigDecimal reboundFrom1YLowPct,
                BigDecimal change5dPct,
                BigDecimal change20dPct,
                BigDecimal change60dPct,
                BigDecimal ma5,
                BigDecimal ma20,
                BigDecimal ma60,
                boolean inverseChinaRisk,
                String directionNote,
                String summary) {
            this(positionKey, positionLabel, trendKey, trendLabel,
                    percentile1Y, percentile3Y, percentile5Y, percentileAll,
                    high1Y, low1Y, drawdownFrom1YHighPct, reboundFrom1YLowPct,
                    change5dPct, change20dPct, change60dPct, ma5, ma20, ma60,
                    inverseChinaRisk, directionNote, summary,
                    null, null, false);
        }
    }

    public record PeHorizonWindow(
            int years,                      // 1 / 3 / 5 / 10
            String label,                   // 近1年 / 近3年 / 近5年 / 近10年
            BigDecimal percentile,          // 当前 PE 在该周期内的历史分位 (0.0~100.0)，样本不足时为 null
            BigDecimal medianPe,            // 该周期 PE 中位数
            BigDecimal avgPe,               // 该周期 PE 均值
            BigDecimal minPe,               // 该周期最低 PE
            BigDecimal maxPe,               // 该周期最高 PE
            int sampleCount,                // 该周期有效 PE 样本点数
            String fromDate,                // 该周期实际起始观测日
            boolean covered,                // 历史跨度是否完整覆盖该周期
            BigDecimal actualSpanYears      // 该周期实际覆盖年限（如 10.0 / 6.4）
    ) {}

    public record PeValuationSummary(
            boolean available,              // 是否有有效当前 PE(TTM)
            boolean hasHistory,             // 是否有可用于多周期分位计算的 PE 历史序列
            BigDecimal currentPe,           // 当前最新 PE(TTM)
            String asOfDate,                // 最新 PE 观测日期 (yyyy-MM-dd)
            String valuationZone,           // LOW / MID / HIGH / DIVERGE / UNKNOWN
            String valuationLabel,          // 估值偏低 / 估值适中 / 估值偏高 / 暂无PE
            String targetIndexCode,         // 跟踪指数代码（ETF/指数有值，个股为 null）
            String targetIndexName,         // 跟踪指数名称（如 中证500）
            String source,                  // csindex / danjuan / eastmoney-valueanalysis / tencent-quote
            String sourceLabel,             // 来源口径展示名
            String frequency,               // daily / weekly / snapshot
            int historyCount,               // 历史有效 PE 观测总数
            String historyFromDate,         // 历史最早观测日
            String historyToDate,           // 历史最晚观测日
            String note,                    // 口径或缺失说明
            List<PeHorizonWindow> windows,  // 固定 4 档：1年 / 3年 / 5年 / 10年
            String valuationAnchorCode,     // 行业估值主锚：PB_ROE / PE_ROE / PE_GROWTH / NON_EQUITY
            String valuationAnchorLabel,    // 主看 PB+ROE / PE+ROE 并重 / 主看 PE/成长 / 非权益资产
            String valuationAnchorNote,     // 行业估值主锚客观说明
            BigDecimal currentPb,           // 当前 PB(MRQ/指数口径)，缺失为 null
            String pbAsOfDate,              // PB 最新观测日 (yyyy-MM-dd)
            BigDecimal pbPercentile,        // 主口径 PB 历史分位 (0.0~100.0)，缺失为 null
            String pbPercentileLabel,       // 如：10年分位 / 5年分位 / 蛋卷历史分位
            String pbSourceLabel,           // PB 来源口径展示名
            List<PeHorizonWindow> pbWindows,// 1/3/5/10 年 PB 分位窗口（有完整 PB 历史时返回，否则空表）
            BigDecimal currentRoe,          // 当前 ROE(%)，如 10.38 表示 10.38%，缺失为 null
            String roeSourceLabel,          // ROE 来源口径展示名（如：蛋卷估值 / 东财财报(年报) / 成分股加权ROE）
            String roeReportDate,           // ROE 财报期或估值观测日 (yyyy-MM-dd)
            String pePbSignalCode,          // PE×PB×ROE 交叉检验代码（无触发时 null）
            String pePbSignalLabel,         // 如：PE高·PB低 / 低PB·低ROE / PE/PB双低·ROE稳健
            String pePbSignalNote           // 客观交叉检验说明
    ) {
        /** 兼容既有 16 参构造器。 */
        public PeValuationSummary(
                boolean available,
                boolean hasHistory,
                BigDecimal currentPe,
                String asOfDate,
                String valuationZone,
                String valuationLabel,
                String targetIndexCode,
                String targetIndexName,
                String source,
                String sourceLabel,
                String frequency,
                int historyCount,
                String historyFromDate,
                String historyToDate,
                String note,
                List<PeHorizonWindow> windows) {
            this(available, hasHistory, currentPe, asOfDate, valuationZone, valuationLabel,
                    targetIndexCode, targetIndexName, source, sourceLabel, frequency,
                    historyCount, historyFromDate, historyToDate, note, windows,
                    null, null, null,
                    null, null, null, null, null, List.of(),
                    null, null, null,
                    null, null, null);
        }

        public PeValuationSummary withPbRoeAndAnchor(
                String valuationAnchorCode,
                String valuationAnchorLabel,
                String valuationAnchorNote,
                BigDecimal currentPb,
                String pbAsOfDate,
                BigDecimal pbPercentile,
                String pbPercentileLabel,
                String pbSourceLabel,
                List<PeHorizonWindow> pbWindows,
                BigDecimal currentRoe,
                String roeSourceLabel,
                String roeReportDate,
                String pePbSignalCode,
                String pePbSignalLabel,
                String pePbSignalNote) {
            return new PeValuationSummary(
                    available, hasHistory, currentPe, asOfDate, valuationZone, valuationLabel,
                    targetIndexCode, targetIndexName, source, sourceLabel, frequency,
                    historyCount, historyFromDate, historyToDate, note, windows,
                    valuationAnchorCode, valuationAnchorLabel, valuationAnchorNote,
                    currentPb, pbAsOfDate, pbPercentile, pbPercentileLabel, pbSourceLabel,
                    pbWindows == null ? List.of() : List.copyOf(pbWindows),
                    currentRoe, roeSourceLabel, roeReportDate,
                    pePbSignalCode, pePbSignalLabel, pePbSignalNote);
        }
    }

    public record GlobalBenchmarkKlineView(
            String symbol,
            String name,
            String regionTag,
            String range,                   // 3m / 1y / 3y / 5y / all
            int priceScale,                 // 4 for fx_susdcnh, 2 for others
            BigDecimal latestPrice,
            BigDecimal latestPctChange,
            String firstTradeDate,
            String latestDate,
            String liveQuoteTime,
            int totalStoredBars,
            String source,
            boolean syncedOnDemand,
            PositionTrendDiagnosis diagnosis,
            PeValuationSummary peValuation,
            List<RelatedEtfLink> relatedEtfs,
            List<DailyBarView> bars,
            String disclaimer,
            CapitalFlowMeta capitalFlow
    ) {
        public GlobalBenchmarkKlineView(
                String symbol,
                String name,
                String regionTag,
                String range,
                int priceScale,
                BigDecimal latestPrice,
                BigDecimal latestPctChange,
                String firstTradeDate,
                String latestDate,
                String liveQuoteTime,
                int totalStoredBars,
                String source,
                boolean syncedOnDemand,
                PositionTrendDiagnosis diagnosis,
                PeValuationSummary peValuation,
                List<RelatedEtfLink> relatedEtfs,
                List<DailyBarView> bars,
                String disclaimer) {
            this(symbol, name, regionTag, range, priceScale,
                    latestPrice, latestPctChange, firstTradeDate, latestDate, liveQuoteTime,
                    totalStoredBars, source, syncedOnDemand, diagnosis, peValuation,
                    relatedEtfs, bars, disclaimer, null);
        }

        public GlobalBenchmarkKlineView withPeValuation(PeValuationSummary pe) {
            return new GlobalBenchmarkKlineView(
                    symbol, name, regionTag, range, priceScale,
                    latestPrice, latestPctChange, firstTradeDate, latestDate, liveQuoteTime,
                    totalStoredBars, source, syncedOnDemand, diagnosis, pe,
                    relatedEtfs, bars, disclaimer, capitalFlow);
        }

        public GlobalBenchmarkKlineView withCapitalFlow(CapitalFlowMeta meta, List<DailyBarView> enrichedBars) {
            return new GlobalBenchmarkKlineView(
                    symbol, name, regionTag, range, priceScale,
                    latestPrice, latestPctChange, firstTradeDate, latestDate, liveQuoteTime,
                    totalStoredBars, source, syncedOnDemand, diagnosis, peValuation,
                    relatedEtfs, enrichedBars, disclaimer, meta);
        }
    }

    public record SyncSummaryResponse(
            int totalSymbols,
            int syncedSymbols,
            int failedSymbols,
            int totalUpsertedBars,
            List<String> details
    ) {}
}

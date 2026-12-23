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
            BigDecimal ma60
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
            String summary
    ) {}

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
            List<RelatedEtfLink> relatedEtfs,
            List<DailyBarView> bars,
            String disclaimer
    ) {}

    public record SyncSummaryResponse(
            int totalSymbols,
            int syncedSymbols,
            int failedSymbols,
            int totalUpsertedBars,
            List<String> details
    ) {}
}

package com.ai.daily.screener;

import java.math.BigDecimal;
import java.util.List;

/**
 * 「市场行情（/market-quotes）」11 同质板块分类、板块轮动热力矩阵与历史日历复盘 DTO。
 */
public final class MarketQuotesSectorDTO {

    private MarketQuotesSectorDTO() {}

    public record SectorEtfHighlight(
            String code,
            String name,
            BigDecimal pctChange
    ) {}

    public record SectorEtfItem(
            String code,
            String name,
            String sectorName,
            String trackName,
            boolean representative,
            boolean growthMainline,
            BigDecimal price,
            BigDecimal pctChange,
            BigDecimal amountYi,
            BigDecimal marketCapYi,
            BigDecimal netFlowYi,
            int priceScale
    ) {}

    public record SectorRow(
            String sectorKey,
            String sectorName,
            boolean growthMainline,
            int trackCount,
            int catalogTrackCount,
            int etfCount,
            int catalogEtfCount,
            BigDecimal avgPctChange,
            int upCount,
            int flatCount,
            int downCount,
            SectorEtfHighlight leaderEtf,
            SectorEtfHighlight laggardEtf,
            BigDecimal totalAmountYi,
            BigDecimal totalMarketCapYi,
            BigDecimal totalNetFlowYi,
            int netFlowCoveredCount,
            List<SectorEtfItem> items
    ) {}

    public record SectorSnapshotView(
            String tradeDate,
            boolean intradayLive,
            boolean amountEstimated,
            int sectorCount,
            int trackCount,
            int totalTrackCount,
            int etfCount,
            int totalEtfCount,
            String earliestDate,
            String latestDate,
            String prevTradeDate,
            String nextTradeDate,
            List<String> availableDates,
            String netFlowNote,
            String updatedAt,
            List<SectorRow> sectors
    ) {}

    public record SectorRotationCell(
            String tradeDate,
            BigDecimal avgPctChange,
            int upCount,
            int flatCount,
            int downCount,
            int trackCount,
            boolean intradayLive
    ) {}

    public record SectorRotationRow(
            String sectorKey,
            String sectorName,
            boolean growthMainline,
            int catalogTrackCount,
            int catalogEtfCount,
            List<SectorRotationCell> cells,
            BigDecimal cumulativePct,
            int winDays,
            int lossDays,
            int flatDays,
            BigDecimal latestPct
    ) {}

    public record SectorRotationView(
            int days,
            int actualDays,
            String endDate,
            String earliestDate,
            String latestDate,
            boolean intradayIncluded,
            List<String> availableDates,
            List<String> dates,
            List<SectorRotationRow> rows,
            SectorSnapshotView selectedDaySnapshot
    ) {}
}

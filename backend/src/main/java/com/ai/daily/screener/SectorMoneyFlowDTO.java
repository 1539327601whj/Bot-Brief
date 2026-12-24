package com.ai.daily.screener;

import java.math.BigDecimal;
import java.util.List;

/**
 * 「市场观察 · 实时板块资金流向与收盘历史账本」前后端传输对象。
 */
public final class SectorMoneyFlowDTO {

    private SectorMoneyFlowDTO() {
    }

    public static final String MODE_LIVE = "LIVE";
    public static final String MODE_HISTORY = "HISTORY";
    public static final String MODE_FALLBACK_HISTORY = "FALLBACK_HISTORY";

    public static final String QUADRANT_RESONANCE_UP = "RESONANCE_UP";
    public static final String QUADRANT_DIVERGE_DISTRIBUTE = "DIVERGE_DISTRIBUTE";
    public static final String QUADRANT_DIP_ACCUMULATE = "DIP_ACCUMULATE";
    public static final String QUADRANT_PANIC_OUTFLOW = "PANIC_OUTFLOW";
    public static final String QUADRANT_NEUTRAL = "NEUTRAL";

    /** 与该行业板块对应的旗舰场内 ETF（来源：MarketQuotesEtfCatalog，点击直达 K 线与 1/3/5/10 年 PE 分位）。 */
    public record RelatedFlagshipEtf(
            String code,
            String name,
            String sector
    ) {
    }

    /** 单个行业板块资金流向条目（含四象限量价背离标签与多日持续性指标）。 */
    public record SectorFlowItem(
            String sectorCode,
            String sectorName,
            BigDecimal inflowYi,
            BigDecimal outflowYi,
            BigDecimal netYi,
            BigDecimal netRatioPct,
            BigDecimal pctChange,
            String leaderSymbol,
            String leaderName,
            BigDecimal leaderPctChange,
            String quadrantCode,
            String quadrantLabel,
            BigDecimal net3dYi,
            BigDecimal net5dYi,
            BigDecimal net10dYi,
            int streakDays,
            boolean turnPositive,
            List<RelatedFlagshipEtf> relatedEtfs
    ) {
    }

    /** 看板整体快照（支持「今日实时」与「历史收盘归档」无缝切换）。 */
    public record SectorFlowSnapshot(
            String mode,
            String tradeDate,
            String capturedAt,
            String sourceLabel,
            boolean archivedToday,
            int archivedDaysCount,
            List<String> historyDates,
            int totalInflowCount,
            int totalOutflowCount,
            BigDecimal totalNetYi,
            SectorFlowItem topInflowSector,
            SectorFlowItem topOutflowSector,
            List<SectorFlowItem> streakSectors,
            List<SectorFlowItem> turnPositiveSectors,
            List<SectorFlowItem> inflowTop,
            List<SectorFlowItem> outflowTop,
            List<SectorFlowItem> allSectors,
            String degradationNote,
            String methodologyNote
    ) {
    }

    /** 单个行业板块的日度历史点位（用于 20~30 交易日柱+线趋势图）。 */
    public record SectorHistoryPoint(
            String tradeDate,
            BigDecimal inflowYi,
            BigDecimal outflowYi,
            BigDecimal netYi,
            BigDecimal netRatioPct,
            BigDecimal pctChange,
            String leaderName
    ) {
    }

    /** 单个行业板块的历史趋势视图。 */
    public record SectorHistoryView(
            String sectorCode,
            String sectorName,
            List<RelatedFlagshipEtf> relatedEtfs,
            BigDecimal sum5dYi,
            BigDecimal sum10dYi,
            BigDecimal sum20dYi,
            int streakDays,
            List<SectorHistoryPoint> points
    ) {
    }

    /** 收盘归档结果。 */
    public record ArchiveResult(
            String tradeDate,
            int savedCount,
            String capturedAt,
            String message
    ) {
    }
}

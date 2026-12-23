package com.ai.daily.intraday;

import com.ai.daily.premarket.PreMarketEtfDTO.OvernightEventItem;
import com.ai.daily.screener.MarketPulseDTO.GlobalBenchmarkCard;
import com.ai.daily.screener.MarketPulseDTO.IndexCard;
import com.ai.daily.screener.MarketPulseDTO.TurnoverView;

import java.math.BigDecimal;
import java.util.List;

/**
 * 交易日「盘中实时 ETF 作战简报（09:00 → 15:00）」前后端数据契约（ADR-041）。
 */
public final class IntradayBriefingDTO {

    private IntradayBriefingDTO() {}

    public static final String STANCE_CATALYST_UP = "CATALYST_UP";
    public static final String STANCE_LOW_ABSORB = "LOW_ABSORB";
    public static final String STANCE_OVERHEAT_WARN = "OVERHEAT_WARN";
    public static final String STANCE_DEFENSIVE = "DEFENSIVE";
    public static final String STANCE_NEUTRAL = "NEUTRAL";

    public static final String DISCLAIMER =
            "盘中实时消息整理、ETF 态势分档、盘前兑现对照与 AI 摘要均基于公开财经快讯与实时行情规则生成，"
                    + "仅作交易时段节奏跟踪与投研辅助，不构成任何证券投资建议或收益承诺。";

    public record IntradayWindow(
            String tradeDate,
            String windowStart,
            String windowEnd,
            String sessionPhase,       // PRE_OPEN / MORNING / MIDDAY / AFTERNOON / CLOSED
            String sessionPhaseLabel,
            String label
    ) {}

    /** 今早盘前预判 vs 盘中实时表现对照条目。 */
    public record PreMarketVerifyItem(
            String code,
            String name,
            String preMarketHorizon,
            String preMarketHorizonLabel,
            BigDecimal intradayPct,
            BigDecimal premiumRatePct,
            String verifyStatus,       // REALIZED / OVERHEATED / DIVERGED / AVOID_HIT / FLAT
            String verifyLabel
    ) {}

    public record IntradayMarketSnapshot(
            IntradayWindow window,
            List<IndexCard> indices,
            TurnoverView turnover,
            List<GlobalBenchmarkCard> globalBenchmarks,
            List<PreMarketVerifyItem> preMarketVerify
    ) {}

    public record IntradayEtfItem(
            String code,
            String name,
            String groupKey,
            String groupLabel,
            boolean qdii,
            boolean heldByUser,
            boolean watchedByUser,
            String stance,             // CATALYST_UP / LOW_ABSORB / OVERHEAT_WARN / DEFENSIVE / NEUTRAL
            String stanceLabel,
            String actionHint,
            BigDecimal livePrice,
            BigDecimal pctChange,
            BigDecimal amountYi,
            BigDecimal premiumRatePct,
            String premiumLevel,
            BigDecimal pePercentile,
            BigDecimal pricePercentile1Y,
            String trendKey,
            String preMarketHorizon,
            String preMarketHorizonLabel,
            int score,
            List<String> reasons,
            List<String> matchedEventTitles
    ) {
        public IntradayEtfItem withUserFlags(boolean held, boolean watched) {
            return new IntradayEtfItem(
                    code, name, groupKey, groupLabel, qdii, held, watched,
                    stance, stanceLabel, actionHint, livePrice, pctChange, amountYi,
                    premiumRatePct, premiumLevel, pePercentile, pricePercentile1Y, trendKey,
                    preMarketHorizon, preMarketHorizonLabel, score, reasons, matchedEventTitles);
        }
    }

    public record IntradayHistorySlot(
            String tradeDate,
            String sessionPhase,
            boolean aiGenerated,
            String aiCheckpoint,
            boolean pushed,
            int newsCount,
            int catalystUpCount,
            int overheatWarnCount,
            int defensiveCount,
            String generatedAt
    ) {}

    public record IntradayBriefingView(
            String tradeDate,
            boolean available,
            boolean liveComputed,
            String marketSummary,
            IntradayMarketSnapshot snapshot,
            int catalystUpCount,
            int lowAbsorbCount,
            int overheatWarnCount,
            int defensiveCount,
            int newNewsCount,
            List<OvernightEventItem> headlineEvents,
            List<IntradayEtfItem> etfItems,
            String summaryMarkdown,
            boolean aiGenerated,
            String aiCheckpoint,
            boolean pushed,
            String lastPushedAt,
            String generatedAt,
            List<IntradayHistorySlot> recentHistory,
            String disclaimer
    ) {}

    public record IntradayPushResponse(
            String tradeDate,
            int sentChannels,
            int failedChannels,
            String markdownPreview
    ) {}
}

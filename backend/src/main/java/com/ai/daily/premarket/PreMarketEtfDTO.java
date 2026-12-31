package com.ai.daily.premarket;

import com.ai.daily.newsradar.NewsRadarDTO.ImpactTarget;
import com.ai.daily.screener.MarketPulseDTO.GlobalBenchmarkCard;
import com.ai.daily.usovernight.UsOvernightDTO.PreMarketUsOvernightExcerpt;

import java.math.BigDecimal;
import java.util.List;

/**
 * 交易日「盘前 ETF 作战简报」数据契约（ADR-038）。
 *
 * <p>覆盖：
 * <ol>
 *   <li>严格按中国 A 股交易日历计算的隔夜窗口（上一交易日 15:00 → 今日开盘前）；</li>
 *   <li>隔夜外盘风向、昨日两市量能/两融/南向资金流与今日高星宏观日程前瞻；</li>
 *   <li>全市场主流 ETF 盘前逐只决策：明确拆分「长短共振」「短线波段催化」「长线低估配置」「今日避坑/防守」与进场节奏；</li>
 *   <li>09:26 集合竞价防追高校验状态与近 30 天 T+0/T+3/T+5 事后验证胜率账本。</li>
 * </ol>
 */
public final class PreMarketEtfDTO {

    private PreMarketEtfDTO() {
    }

    public static final String HORIZON_RESONANCE = "RESONANCE";
    public static final String HORIZON_SHORT = "SHORT_TERM";
    public static final String HORIZON_LONG = "LONG_TERM";
    public static final String HORIZON_AVOID = "AVOID";
    public static final String HORIZON_WATCH = "WATCH";

    public static final String AUCTION_RATIONAL = "RATIONAL";
    public static final String AUCTION_GAP_WARN = "GAP_WARN";
    public static final String AUCTION_OVERHEATED = "OVERHEATED";
    public static final String AUCTION_GAP_DOWN = "GAP_DOWN";

    public static final String DISCLAIMER =
            "盘前消息面整理、短线/长线分档、估值分位、集合竞价核验及历史 T+N 兑现统计均基于公开市场信息与量化规则生成，"
                    + "仅供 ETF 研究与纪律参考，不构成投资建议、证券推荐或收益承诺。";

    /** 严格隔夜时间窗（自动跨周末与法定节假日回溯至上一交易日 15:00）。 */
    public record OvernightWindow(
            String prevTradingDate,
            String windowStart,
            String windowEnd,
            String label
    ) {
    }

    /** 昨日全市场成交量能、两融与港股通南向资金摘要（零外呼来自 /market-flow）。 */
    public record YesterdayFlowContext(
            String tradeDate,
            BigDecimal totalAmountYi,
            BigDecimal amountPct1Y,
            BigDecimal southboundNetYiHkd,
            BigDecimal marginNetBuyYi,
            String summaryNote
    ) {
    }

    /** 今日及未来 24h 重磅宏观财经日程提醒。 */
    public record CalendarAlertItem(
            String id,
            String eventTime,
            String countdownLabel,
            String country,
            String title,
            int importance,
            String forecast,
            List<String> affectedCodes,
            List<String> affectedNames
    ) {
    }

    /** 近 7 日赛道多日催化共振提示（解决单日隔夜窗割裂导致漏看政策+海外+产业连续升温，ADR-042）。 */
    public record SectorResonanceAlert(
            String code,
            String name,
            String groupLabel,
            int distinctDays,
            int eventCount,
            boolean hasPolicy,
            boolean hasIndustry,
            boolean hasFlowSupport,
            BigDecimal prevPctChange,
            BigDecimal netFlow1dYi,
            String summary,
            List<String> recentTitles
    ) {
    }

    /** 昨日 ETF 官方份额「逆势吸筹 / 持续净申购」异动（零外呼来自 /market-flow，ADR-042）。 */
    public record ContrarianFlowAlert(
            String code,
            String name,
            String groupLabel,
            BigDecimal prevPctChange,
            BigDecimal netFlow1dYi,
            BigDecimal netFlow5dYi,
            String flowTag,
            String note
    ) {
    }

    /** 隔夜环境快照（持久化存入 overnight_snapshot_json，向后兼容旧归档缺少共振/逆势吸筹/美股隔夜摘要字段）。 */
    public record OvernightSnapshot(
            OvernightWindow window,
            List<GlobalBenchmarkCard> globalBenchmarks,
            YesterdayFlowContext yesterdayFlow,
            List<CalendarAlertItem> todayCalendars,
            List<SectorResonanceAlert> sectorResonances,
            List<ContrarianFlowAlert> contrarianFlows,
            PreMarketUsOvernightExcerpt usOvernight
    ) {
        public OvernightSnapshot {
            globalBenchmarks = globalBenchmarks == null ? List.of() : globalBenchmarks;
            todayCalendars = todayCalendars == null ? List.of() : todayCalendars;
            sectorResonances = sectorResonances == null ? List.of() : sectorResonances;
            contrarianFlows = contrarianFlows == null ? List.of() : contrarianFlows;
        }

        public OvernightSnapshot(
                OvernightWindow window,
                List<GlobalBenchmarkCard> globalBenchmarks,
                YesterdayFlowContext yesterdayFlow,
                List<CalendarAlertItem> todayCalendars) {
            this(window, globalBenchmarks, yesterdayFlow, todayCalendars, List.of(), List.of(), null);
        }

        public OvernightSnapshot(
                OvernightWindow window,
                List<GlobalBenchmarkCard> globalBenchmarks,
                YesterdayFlowContext yesterdayFlow,
                List<CalendarAlertItem> todayCalendars,
                List<SectorResonanceAlert> sectorResonances,
                List<ContrarianFlowAlert> contrarianFlows) {
            this(window, globalBenchmarks, yesterdayFlow, todayCalendars, sectorResonances, contrarianFlows, null);
        }

        public OvernightSnapshot withUsOvernight(PreMarketUsOvernightExcerpt excerpt) {
            return new OvernightSnapshot(
                    window, globalBenchmarks, yesterdayFlow, todayCalendars,
                    sectorResonances, contrarianFlows, excerpt);
        }
    }

    /** 上一交易日收盘至今的重要消息面（保留逐 ETF 利好/利空映射与 AI 精标）。 */
    public record OvernightEventItem(
            String fingerprint,
            String title,
            String source,
            List<String> corroboratedSources,
            String publishedAt,
            String tier,
            String tierLabel,
            int importanceScore,
            String polarity,
            String polarityLabel,
            boolean aiRefined,
            String aiNote,
            String url,
            List<ImpactTarget> impacts
    ) {
    }

    /** 09:26 集合竞价防追高校验视图。 */
    public record AuctionCheckView(
            String checkedAt,
            BigDecimal openPrice,
            BigDecimal gapPct,
            BigDecimal premiumRatePct,
            String verdictCode,
            String verdictLabel,
            String advice
    ) {
    }

    /** 单只 ETF 的盘前作战决策卡。 */
    public record PreMarketEtfDecision(
            String code,
            String name,
            String groupKey,
            String groupLabel,
            boolean qdii,
            boolean longTermEligible,
            boolean heldByUser,
            boolean watchedByUser,
            String signal,
            String signalLabel,
            String horizon,
            String horizonLabel,
            String entryAction,
            String entryDetail,
            String shortTermNote,
            String longTermNote,
            BigDecimal prevClose,
            BigDecimal prevPctChange,
            BigDecimal premiumRatePct,
            String premiumLevel,
            BigDecimal peTtm,
            BigDecimal pePercentile,
            BigDecimal pricePercentile1Y,
            String trendKey,
            BigDecimal cagr3Y,
            BigDecimal netFlow1dYi,
            BigDecimal netFlow5dYi,
            int score,
            List<String> catalysts,
            List<String> matchedEventTitles,
            AuctionCheckView auctionCheck
    ) {
        public PreMarketEtfDecision withUserFlags(boolean held, boolean watched) {
            return new PreMarketEtfDecision(
                    code, name, groupKey, groupLabel, qdii, longTermEligible, held, watched,
                    signal, signalLabel, horizon, horizonLabel, entryAction, entryDetail,
                    shortTermNote, longTermNote, prevClose, prevPctChange, premiumRatePct, premiumLevel,
                    peTtm, pePercentile, pricePercentile1Y, trendKey, cagr3Y, netFlow1dYi, netFlow5dYi,
                    score, catalysts, matchedEventTitles, auctionCheck);
        }

        public PreMarketEtfDecision withAuctionCheck(AuctionCheckView check) {
            return new PreMarketEtfDecision(
                    code, name, groupKey, groupLabel, qdii, longTermEligible, heldByUser, watchedByUser,
                    signal, signalLabel, horizon, horizonLabel, entryAction, entryDetail,
                    shortTermNote, longTermNote, prevClose, prevPctChange, premiumRatePct, premiumLevel,
                    peTtm, pePercentile, pricePercentile1Y, trendKey, cagr3Y, netFlow1dYi, netFlow5dYi,
                    score, catalysts, matchedEventTitles, check);
        }
    }

    /** 盘前建议事后单笔复盘记录。 */
    public record PickTrackItem(
            String tradeDate,
            String etfCode,
            String etfName,
            String horizon,
            String horizonLabel,
            String actionStance,
            BigDecimal auctionGapPct,
            String auctionVerdict,
            BigDecimal t0CloseReturnPct,
            BigDecimal t0IntradayReturnPct,
            BigDecimal t3ReturnPct,
            BigDecimal t5ReturnPct
    ) {
    }

    /** 按分档汇总的近 30 日盘前建议事后兑现统计。 */
    public record TrackBucketSummary(
            String horizon,
            String label,
            int sampleCount,
            int settledT0Count,
            BigDecimal t0WinRatePct,
            BigDecimal t0MedianPct,
            int settledT3Count,
            BigDecimal t3WinRatePct,
            BigDecimal t3MedianPct,
            int settledT5Count,
            BigDecimal t5MedianPct
    ) {
    }

    /** 盘前建议事后验证胜率总览。 */
    public record PreMarketTrackStats(
            int lookbackDays,
            int totalTracked,
            List<TrackBucketSummary> buckets,
            List<PickTrackItem> recentTracks,
            String summaryNote
    ) {
    }

    /** 历史盘前归档切换槽位。 */
    public record PreMarketHistorySlot(
            String tradeDate,
            boolean aiGenerated,
            boolean auctionChecked,
            boolean pushed,
            String generatedAt,
            int resonanceCount,
            int shortCount,
            int longCount,
            int avoidCount
    ) {
    }

    /** 盘前 ETF 作战简报完整返回视图。 */
    public record PreMarketBriefingView(
            String tradeDate,
            boolean available,
            String marketSummary,
            OvernightSnapshot overnight,
            int resonanceCount,
            int shortTermCount,
            int longTermCount,
            int avoidCount,
            int bullishCount,
            List<OvernightEventItem> headlineEvents,
            List<PreMarketEtfDecision> etfDecisions,
            String summaryMarkdown,
            boolean aiGenerated,
            boolean auctionChecked,
            String auctionCheckedAt,
            boolean pushed,
            String generatedAt,
            List<PreMarketHistorySlot> recentHistory,
            PreMarketTrackStats trackStats,
            String disclaimer
    ) {
    }

    /** 09:26 集合竞价核验触发结果。 */
    public record AuctionCheckResponse(
            String tradeDate,
            String checkedAt,
            int checkedCount,
            int overheatedCount,
            int warnCount,
            int rationalCount,
            List<PreMarketEtfDecision> checkedEtfs,
            String summary
    ) {
    }

    /** 手动推送返回结果。 */
    public record PreMarketPushResponse(
            int sentChannels,
            int failedChannels,
            String title,
            String summary,
            String markdown
    ) {
    }
}

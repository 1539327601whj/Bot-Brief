package com.ai.daily.usovernight;

import java.math.BigDecimal;
import java.util.List;

/**
 * 「美股隔夜复盘与 A 股开盘观察」完整数据契约（ADR-043）。
 */
public final class UsOvernightDTO {

    private UsOvernightDTO() {
    }

    public static final String BUCKET_INDEX = "INDEX";
    public static final String BUCKET_SECTOR_SPDR = "SECTOR_SPDR";
    public static final String BUCKET_THEMATIC = "THEMATIC";
    public static final String BUCKET_CONTROL = "CONTROL";

    public static final String SIGNAL_STRONG_UP = "STRONG_UP";
    public static final String SIGNAL_STRONG_DOWN = "STRONG_DOWN";
    public static final String SIGNAL_RELATIVE_STRONG = "RELATIVE_STRONG";
    public static final String SIGNAL_NORMAL = "NORMAL";

    public static final String TIER_OPPORTUNITY = "OPPORTUNITY";
    public static final String TIER_AVOID = "AVOID";
    public static final String TIER_WAIT_CONFIRM = "WAIT_CONFIRM";

    public static final String DEDUP_CONFLICT_WAIT = "CONFLICT_WAIT";
    public static final String DEDUP_NO_SIGNAL = "NO_SIGNAL";

    public static final String COUPLING_STRONG = "STRONG";
    public static final String COUPLING_MEDIUM = "MEDIUM";
    public static final String COUPLING_WEAK = "WEAK";

    public static final String VOL_OK = "OK";
    public static final String VOL_SUSPENDED = "SUSPENDED";
    public static final String VOL_INSUFFICIENT = "INSUFFICIENT";

    public static final String EVIDENCE_OFFICIAL = "OFFICIAL";
    public static final String EVIDENCE_MEDIA = "MEDIA";
    public static final String EVIDENCE_AGGREGATOR = "AGGREGATOR";

    public static final String REASON_REPORTED = "REPORTED_CAUSE";
    public static final String REASON_CONCURRENT = "CONCURRENT_RELATED";
    public static final String REASON_PENDING = "PENDING_VERIFY";

    public static final String STAGE_PRE_OPEN_0815 = "PRE_OPEN_0815";
    public static final String STAGE_PRE_OPEN_AMEND_0835 = "PRE_OPEN_AMEND_0835";
    public static final String STAGE_MANUAL_REFRESH = "MANUAL_REFRESH";

    public static final String VALID_PRE_OPEN = "PRE_OPEN";
    public static final String VALID_CONTINUING = "CONTINUING";
    public static final String VALID_STILL_WEAK = "STILL_WEAK";
    public static final String VALID_REVERSED_UP = "REVERSED_UP";
    public static final String VALID_INVALIDATED = "INVALIDATED";
    public static final String VALID_PENDING = "PENDING";

    public static final String CLOSE_PENDING = "PENDING";
    public static final String CLOSE_SETTLED = "SETTLED";

    public static final String RULE_VERSION = "v1.0";

    public static final String DISCLAIMER =
            "美股隔夜行情、超额强弱、新闻证据归因及 A 股开盘三档观察与四栏核验均基于公开市场数据与确定性规则整理，"
                    + "仅反映海外先行线索与盘中验证状态，不构成投资建议、证券推荐或收益承诺；开盘跳空不等于开盘后可获延续收益。";

    /** 单只美股观察标的行情（严格区分常规盘日期与盘后延展时段）。 */
    public record UsQuoteItem(
            String symbol,
            String ticker,
            String name,
            String bucket,
            String marketExposure,
            BigDecimal closePrice,
            BigDecimal prevClose,
            BigDecimal pctChange,
            BigDecimal excessVsSpxPp,
            BigDecimal excessVsIxicPp,
            String quoteSource,
            String regularSessionDate,
            String regularSessionTimeEt,
            BigDecimal afterHoursPrice,
            BigDecimal afterHoursPct,
            String afterHoursTimeEt,
            String afterHoursPhase,
            String afterHoursCapturedAt,
            String volatilityStatus,
            BigDecimal sampleStd60dPp,
            BigDecimal zScore60d,
            String volatilityNote,
            String missingReason
    ) {
        public boolean hasValidRegularClose() {
            return closePrice != null && pctChange != null && regularSessionDate != null && !regularSessionDate.isBlank();
        }
    }

    /** 60 日超额波动率与公司行动隔离守卫计算结果（并行试算影子字段）。 */
    public record VolatilityShadowResult(
            String status,
            BigDecimal mean60dPp,
            BigDecimal sampleStd60dPp,
            BigDecimal zScore60d,
            String anomalyDate,
            BigDecimal anomalyJumpPct,
            String note
    ) {
    }

    /** 行业或细分主题榜单条目（含同业一致性、证据编号与归因分层）。 */
    public record RankedMoverItem(
            UsQuoteItem quote,
            String signalTag,
            String signalLabel,
            String peerConsensus,
            String peerSummary,
            String reasonTier,
            String reasonTierLabel,
            String reasonSummary,
            List<String> evidenceIds
    ) {
    }

    /** 盘后延展显著异动独立警示条（与常规盘严格隔离）。 */
    public record AfterHoursAlertItem(
            String ticker,
            String name,
            BigDecimal regularClose,
            BigDecimal afterHoursPrice,
            BigDecimal afterHoursPct,
            String afterHoursTimeEt,
            String afterHoursPhase,
            String capturedAt,
            String triggerReason,
            List<String> affectedThemes,
            List<String> affectedEtfs,
            List<String> evidenceIds
    ) {
    }

    /** 冻结的新闻证据条目（保留 4 个时间戳与来源类型，防未来污染与 AI 编造）。 */
    public record NewsEvidenceItem(
            String evidenceId,
            String title,
            String summary,
            String source,
            String evidenceClass,
            String evidenceClassLabel,
            String url,
            String eventTime,
            String disclosedAt,
            String publishedAt,
            String ingestedAt,
            List<String> matchedTickers,
            List<String> matchedThemes
    ) {
    }

    /** 映射到单只 A 股 ETF 的四栏时间轴核验（盘前原判不变，右侧逐点记录开盘/10:00/收盘）。 */
    public record EtfTimelineCheck(
            String etfCode,
            String etfName,
            BigDecimal prevClose,
            BigDecimal openPrice,
            String openSource,
            String openCapturedAt,
            BigDecimal openGapPct,
            BigDecimal openPremiumPct,
            BigDecimal price1000,
            String price1000Time,
            String price1000Source,
            BigDecimal ret1000VsOpenPct,
            BigDecimal turnover1000Yuan,
            BigDecimal latestPrice,
            String latestTime,
            boolean latestIsIntraday,
            BigDecimal closePrice,
            String closeStatus,
            BigDecimal intradayRetPct,
            BigDecimal fullDayRetPct,
            BigDecimal benchmarkFullDayPct,
            String validationStatus,
            String validationLabel,
            String validationNote
    ) {
    }

    /** A 股开盘三档观察卡（机会观察 / 暂避风险 / 等待确认）。 */
    public record ThemeObservationCard(
            String themeKey,
            String themeName,
            String tier,
            String tierLabel,
            String direction,
            String activeWindowLabel,
            String couplingStrength,
            String couplingLabel,
            String transmissionMechanism,
            String overseasSummary,
            String purityNote,
            String reverseScenario,
            String confirmCondition,
            String invalidateCondition,
            String domesticNote,
            String reasonTier,
            String reasonTierLabel,
            List<String> evidenceIds,
            List<EtfTimelineCheck> etfChecks,
            String cardValidationStatus,
            String cardValidationLabel,
            String cardValidationNote
    ) {
    }

    /** 国内长假多晚连乘累计与中途反转摘要。 */
    public record HolidayThemeMove(
            String ticker,
            String name,
            BigDecimal cumulativePct,
            BigDecimal lastNightPct,
            boolean reversed,
            String note
    ) {
    }

    public record HolidayWindowSummary(
            boolean multiNight,
            List<String> usTradeDates,
            List<String> missingUsDates,
            boolean hasReversal,
            String summaryNote,
            List<HolidayThemeMove> keyMoves
    ) {
    }

    /** 历史回看日期槽位（同时暴露目标 A 股日与美东常规盘日）。 */
    public record HistorySlot(
            String targetATradeDate,
            String latestUsTradeDate,
            int versionNo,
            boolean usMarketClosed,
            boolean aiGenerated,
            int opportunityCount,
            int avoidCount,
            int waitCount,
            String generatedAt
    ) {
    }

    /** 按去重分档统计的跨市场传导验证汇总（严格按 (date, etfCode) 去重）。 */
    public record VerificationBucketStat(
            String bucket,
            String label,
            int distinctDays,
            int sampleCount,
            boolean sufficientSample,
            BigDecimal openGapWinRatePct,
            BigDecimal openGapMedianPct,
            int settled1000Count,
            BigDecimal ret1000MedianPct,
            int settledCloseCount,
            BigDecimal intradayMedianPct,
            BigDecimal fullDayMedianPct,
            BigDecimal excessVsCsi300MedianPct
    ) {
    }

    public record VerificationOutcomeRow(
            String targetATradeDate,
            String etfCode,
            String etfName,
            String dedupBucket,
            String dedupBucketLabel,
            int themeCount,
            BigDecimal openGapPct,
            BigDecimal ret1000VsOpenPct,
            BigDecimal intradayRetPct,
            BigDecimal fullDayRetPct,
            BigDecimal csi300FullDayPct,
            String closeStatus,
            String validationLabel
    ) {
    }

    public record VerificationLedgerView(
            int lookbackDays,
            int totalDistinctSamples,
            List<VerificationBucketStat> buckets,
            List<VerificationOutcomeRow> recentOutcomes,
            String summaryNote
    ) {
    }

    /** 嵌入 08:40 现有盘前简报的 3–5 行紧凑摘要（绝不改变现有盘前评分/仓位规则）。 */
    public record PreMarketUsOvernightExcerpt(
            Long briefingId,
            String targetATradeDate,
            String latestUsTradeDate,
            boolean usMarketClosed,
            String infoCutoffAt,
            String headline,
            List<String> summaryLines,
            int opportunityCount,
            int avoidCount,
            int afterHoursAlertCount
    ) {
    }

    /** `/api/us-overnight/latest` 完整页面返回视图。 */
    public record UsOvernightBriefingView(
            boolean available,
            Long briefingId,
            int versionNo,
            String stage,
            String targetATradeDate,
            String latestUsTradeDate,
            List<String> sourceUsDates,
            boolean usMarketClosed,
            String usClosedReason,
            String infoCutoffAt,
            String latestVerifyAt,
            boolean latestVerifyIsIntraday,
            String ruleVersion,
            String headlineSummary,
            HolidayWindowSummary holidayWindow,
            List<UsQuoteItem> benchmarks,
            List<RankedMoverItem> sectorTopUp,
            List<RankedMoverItem> sectorTopDown,
            List<RankedMoverItem> allSectors,
            List<RankedMoverItem> thematicTopUp,
            List<RankedMoverItem> thematicTopDown,
            List<RankedMoverItem> allThematics,
            List<UsQuoteItem> controls,
            List<AfterHoursAlertItem> afterHoursAlerts,
            List<NewsEvidenceItem> evidences,
            List<ThemeObservationCard> opportunityCards,
            List<ThemeObservationCard> avoidCards,
            List<ThemeObservationCard> waitCards,
            String summaryMarkdown,
            boolean aiGenerated,
            String pushedAt,
            String pushedExcerptText,
            String generatedAt,
            List<HistorySlot> recentHistory,
            VerificationLedgerView verificationLedger,
            String disclaimer
    ) {
    }

    public record OutcomeRefreshResponse(
            String targetATradeDate,
            String phase,
            String capturedAt,
            int updatedCount,
            int pendingCloseCount,
            String summary
    ) {
    }

    public record PushResponse(
            int sentChannels,
            int failedChannels,
            String title,
            String summary,
            String markdown
    ) {
    }
}

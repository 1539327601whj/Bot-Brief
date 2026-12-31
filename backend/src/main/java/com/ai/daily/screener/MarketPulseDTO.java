package com.ai.daily.screener;

import java.math.BigDecimal;
import java.util.List;

/**
 * 「市场观察 · 大盘与 ETF 消息面看板」前后端契约 DTO（ADR-017 / ADR-018）。
 *
 * <p>涵盖：
 * <ol>
 *   <li>同花顺式大盘全景 + 全球隔夜跨市场风向条；</li>
 *   <li>各核心与自选 ETF 的三态消息面倾向（利好 / 利空 / 震荡等待）；</li>
 *   <li>消息面 × 估值分位四象限共振定性；</li>
 *   <li>跨境 QDII / ETF 实时 IOPV 折溢价率三级风控熔断灯；</li>
 *   <li>消息硬核度三级分类（L1 真金白银 / L2 规划动态 / L3 观点快讯）与量价真伪成色校验；</li>
 *   <li>历史信号 T+1 / T+3 / T+5 真实反应回测账本与盘中突发推送哨兵状态。</li>
 * </ol>
 */
public final class MarketPulseDTO {

    private MarketPulseDTO() {
    }

    public static final String SIGNAL_BULLISH = "BULLISH";
    public static final String SIGNAL_BEARISH = "BEARISH";
    public static final String SIGNAL_WAIT = "WAIT";

    public static final String MODE_AI_ENHANCED = "AI_ENHANCED";
    public static final String MODE_RULE_BASED = "RULE_BASED";

    public static final String TIER_L1 = "L1";
    public static final String TIER_L2 = "L2";
    public static final String TIER_L3 = "L3";

    public static final String DISCLAIMER =
            "消息面倾向（利好 / 利空 / 震荡等待）、估值四象限共振及历史 T+N 统计均基于公开资讯与历史行情计算，"
                    + "仅供研究参考，不构成投资建议、证券推荐、买卖依据或收益承诺。";

    /** 顶层看板快照。 */
    public record PulseSnapshot(
            String generatedAt,
            String marketDate,
            String weekdayLabel,
            String marketStatus,
            String marketStatusLabel,
            String analysisMode,
            boolean fromCache,
            MarketOverview overview,
            SignalSummary signalSummary,
            List<EtfPulseCard> etfs,
            List<PulseNewsItem> liveFeed,
            SentinelStatusView sentinelStatus,
            List<String> degradations,
            String disclaimer,
            Integer maxCustomCodes,
            List<String> truncatedCustomCodes
    ) {
        /** 向后兼容既有 14 参构造器。 */
        public PulseSnapshot(
                String generatedAt,
                String marketDate,
                String weekdayLabel,
                String marketStatus,
                String marketStatusLabel,
                String analysisMode,
                boolean fromCache,
                MarketOverview overview,
                SignalSummary signalSummary,
                List<EtfPulseCard> etfs,
                List<PulseNewsItem> liveFeed,
                SentinelStatusView sentinelStatus,
                List<String> degradations,
                String disclaimer) {
            this(generatedAt, marketDate, weekdayLabel, marketStatus, marketStatusLabel,
                    analysisMode, fromCache, overview, signalSummary, etfs, liveFeed,
                    sentinelStatus, degradations, disclaimer, 15, List.of());
        }

        public PulseSnapshot withFromCache(boolean cached) {
            return new PulseSnapshot(
                    generatedAt, marketDate, weekdayLabel, marketStatus, marketStatusLabel,
                    analysisMode, cached, overview, signalSummary, etfs, liveFeed,
                    sentinelStatus, degradations, disclaimer, maxCustomCodes, truncatedCustomCodes);
        }

        public PulseSnapshot withSentinelAndTracks(
                SentinelStatusView sentinel, List<EtfPulseCard> enrichedEtfs) {
            return new PulseSnapshot(
                    generatedAt, marketDate, weekdayLabel, marketStatus, marketStatusLabel,
                    analysisMode, fromCache, overview, signalSummary, enrichedEtfs, liveFeed,
                    sentinel, degradations, disclaimer, maxCustomCodes, truncatedCustomCodes);
        }

        public PulseSnapshot withTurnover(TurnoverView turnover) {
            if (overview == null) return this;
            return new PulseSnapshot(
                    generatedAt, marketDate, weekdayLabel, marketStatus, marketStatusLabel,
                    analysisMode, fromCache, overview.withTurnover(turnover), signalSummary, etfs, liveFeed,
                    sentinelStatus, degradations, disclaimer, maxCustomCodes, truncatedCustomCodes);
        }

        public PulseSnapshot withVolumeQuality(VolumeQualityBannerView volumeQuality) {
            if (overview == null) return this;
            return new PulseSnapshot(
                    generatedAt, marketDate, weekdayLabel, marketStatus, marketStatusLabel,
                    analysisMode, fromCache, overview.withVolumeQuality(volumeQuality), signalSummary, etfs, liveFeed,
                    sentinelStatus, degradations, disclaimer, maxCustomCodes, truncatedCustomCodes);
        }

        public PulseSnapshot withCustomCodeLimits(int maxCodes, List<String> truncated) {
            return new PulseSnapshot(
                    generatedAt, marketDate, weekdayLabel, marketStatus, marketStatusLabel,
                    analysisMode, fromCache, overview, signalSummary, etfs, liveFeed,
                    sentinelStatus, degradations, disclaimer,
                    maxCodes, truncated == null ? List.of() : List.copyOf(truncated));
        }
    }

    /** 顶部大盘概览区（含全球隔夜与跨市场风向条及当日量能成色/近5日资金接力）。 */
    public record MarketOverview(
            List<IndexCard> indices,
            List<GlobalBenchmarkCard> globalBenchmarks,
            BreadthView breadth,
            TurnoverView turnover,
            BigDecimal netInflowYi,
            StyleCompareView styleCompare,
            String marketHeadline,
            List<PulseNewsItem> spotlightNews,
            String netInflowDate,
            String netInflowCapturedAt,
            String netInflowStatus,
            String netInflowNote,
            BigDecimal netInflowReferenceYi,
            VolumeQualityBannerView volumeQuality
    ) {
        /** 向后兼容既有 13 参构造器。 */
        public MarketOverview(
                List<IndexCard> indices,
                List<GlobalBenchmarkCard> globalBenchmarks,
                BreadthView breadth,
                TurnoverView turnover,
                BigDecimal netInflowYi,
                StyleCompareView styleCompare,
                String marketHeadline,
                List<PulseNewsItem> spotlightNews,
                String netInflowDate,
                String netInflowCapturedAt,
                String netInflowStatus,
                String netInflowNote,
                BigDecimal netInflowReferenceYi) {
            this(indices, globalBenchmarks, breadth, turnover, netInflowYi, styleCompare,
                    marketHeadline, spotlightNews, netInflowDate, netInflowCapturedAt,
                    netInflowStatus, netInflowNote, netInflowReferenceYi, null);
        }

        /** 向后兼容既有 8 参构造器。 */
        public MarketOverview(
                List<IndexCard> indices,
                List<GlobalBenchmarkCard> globalBenchmarks,
                BreadthView breadth,
                TurnoverView turnover,
                BigDecimal netInflowYi,
                StyleCompareView styleCompare,
                String marketHeadline,
                List<PulseNewsItem> spotlightNews) {
            this(indices, globalBenchmarks, breadth, turnover, netInflowYi, styleCompare,
                    marketHeadline, spotlightNews, null, null,
                    netInflowYi != null ? "LIVE" : "UNAVAILABLE", null, null, null);
        }

        public MarketOverview withTurnover(TurnoverView nextTurnover) {
            return new MarketOverview(
                    indices, globalBenchmarks, breadth, nextTurnover,
                    netInflowYi, styleCompare, marketHeadline, spotlightNews,
                    netInflowDate, netInflowCapturedAt, netInflowStatus, netInflowNote, netInflowReferenceYi,
                    volumeQuality);
        }

        public MarketOverview withVolumeQuality(VolumeQualityBannerView nextVolumeQuality) {
            return new MarketOverview(
                    indices, globalBenchmarks, breadth, turnover,
                    netInflowYi, styleCompare, marketHeadline, spotlightNews,
                    netInflowDate, netInflowCapturedAt, netInflowStatus, netInflowNote, netInflowReferenceYi,
                    nextVolumeQuality);
        }
    }

    /** 首页大盘放量红框旁的「量能成色与近 5 日资金接力条」（区分宽基护盘代理 vs 市场内生资金）。 */
    public record VolumeQualityMiniDay(
            String tradeDate,
            String label,
            String tone,
            boolean verifiedByT1,
            BigDecimal broadEtfNetYi,
            BigDecimal organicNetYi,
            BigDecimal totalAmountYi,
            BigDecimal upRatioPct
    ) {
    }

    public record VolumeQualityBannerView(
            String tradeDate,
            String t0Code,
            String t0Label,
            String t0Tone,
            String t0Summary,
            BigDecimal coreBroadTurnoverYi,
            BigDecimal coreBroadTurnoverSharePct,
            BigDecimal coreBroadVsMa20,
            BigDecimal coreBroadAvgPremiumPct,
            BigDecimal styleSpreadPct,
            String lastVerifiedDate,
            String t1Code,
            String t1Label,
            String t1Tone,
            String t1Summary,
            BigDecimal lastBroadEtfNetYi,
            BigDecimal lastSectorEtfNetYi,
            BigDecimal lastMarginNetYi,
            BigDecimal lastOrganicNetYi,
            String relayCode,
            String relayLabel,
            String relayTone,
            String relaySummary,
            BigDecimal broad5dYi,
            BigDecimal sector5dYi,
            BigDecimal margin5dYi,
            BigDecimal organic5dYi,
            List<VolumeQualityMiniDay> recentDays
    ) {
    }

    /** 单张大盘指数点位卡。 */
    public record IndexCard(
            String symbol,
            String code,
            String name,
            BigDecimal price,
            BigDecimal changeAmount,
            BigDecimal pctChange,
            BigDecimal amountYi,
            String quoteTime
    ) {
    }

    /** 全球隔夜与跨市场风向指标卡（纳指、标普、费城半导体、中国金龙、恒指、恒科、日经、A50期指、原油、黄金、美元、离岸人民币）。 */
    public record GlobalBenchmarkCard(
            String symbol,
            String name,
            String regionTag,
            BigDecimal price,
            BigDecimal pctChange,
            String quoteTime,
            String quoteTimeBeijing,
            String marketTradeDate,
            String timeSourceNote
    ) {
        /** 向后兼容既有 6 参构造器（历史单测与既有调用零修改）。 */
        public GlobalBenchmarkCard(
                String symbol,
                String name,
                String regionTag,
                BigDecimal price,
                BigDecimal pctChange,
                String quoteTime) {
            this(symbol, name, regionTag, price, pctChange, quoteTime, null, null, null);
        }
    }

    /** 全市场涨跌家数分布进度条。 */
    public record BreadthView(
            Integer upCount,
            Integer downCount,
            Integer flatCount,
            BigDecimal upRatioPct,
            BigDecimal downRatioPct,
            String note
    ) {
        public boolean available() {
            return upCount != null && downCount != null && (upCount + downCount) > 0;
        }
    }

    /** 沪深两市成交额（独立附带北证50）、较上一交易日放缩量对比及历史量能水位。 */
    public record TurnoverView(
            BigDecimal totalAmountYi,
            BigDecimal bjAmountYi,
            BigDecimal prevAmountYi,
            BigDecimal changeVsPrevYi,
            String changeDirection,
            String changeLabel,
            boolean intradayEstimated,
            BigDecimal estimatedFullDayYi,
            BigDecimal vsMa20Ratio,
            BigDecimal percentile1Y,
            String temperatureCode,
            String temperatureLabel,
            boolean historicalFallback,
            BigDecimal referenceAmountYi,
            String referenceDate,
            String referenceNote
    ) {
        /** 兼容旧 12 参构造器。 */
        public TurnoverView(
                BigDecimal totalAmountYi,
                BigDecimal bjAmountYi,
                BigDecimal prevAmountYi,
                BigDecimal changeVsPrevYi,
                String changeDirection,
                String changeLabel,
                boolean intradayEstimated,
                BigDecimal estimatedFullDayYi,
                BigDecimal vsMa20Ratio,
                BigDecimal percentile1Y,
                String temperatureCode,
                String temperatureLabel) {
            this(totalAmountYi, bjAmountYi, prevAmountYi, changeVsPrevYi, changeDirection, changeLabel,
                    intradayEstimated, estimatedFullDayYi, vsMa20Ratio, percentile1Y,
                    temperatureCode, temperatureLabel, false, null, null, null);
        }

        /** 兼容旧 6 参构造器。 */
        public TurnoverView(
                BigDecimal totalAmountYi,
                BigDecimal prevAmountYi,
                BigDecimal changeVsPrevYi,
                String changeDirection,
                String changeLabel,
                boolean intradayEstimated) {
            this(totalAmountYi, null, prevAmountYi, changeVsPrevYi, changeDirection, changeLabel,
                    intradayEstimated, null, null, null, null, null, false, null, null, null);
        }

        public TurnoverView withTemperature(
                BigDecimal nextVsMa20Ratio,
                BigDecimal nextPercentile1Y,
                String nextTempCode,
                String nextTempLabel) {
            return new TurnoverView(
                    totalAmountYi, bjAmountYi, prevAmountYi, changeVsPrevYi,
                    changeDirection, changeLabel, intradayEstimated, estimatedFullDayYi,
                    nextVsMa20Ratio, nextPercentile1Y, nextTempCode, nextTempLabel,
                    historicalFallback, referenceAmountYi, referenceDate, referenceNote);
        }
    }

    /** 大小盘强弱对比（沪深300 vs 中证1000）。 */
    public record StyleCompareView(
            String largeLabel,
            BigDecimal largePctChange,
            String smallLabel,
            BigDecimal smallPctChange,
            String verdictLabel
    ) {
    }

    /** 下方 ETF 倾向分布汇总。 */
    public record SignalSummary(
            int totalCount,
            int bullishCount,
            int bearishCount,
            int waitCount
    ) {
    }

    /** 单只 ETF 的实时行情 + 消息面倾向 + 估值四象限 + IOPV 溢价风控 + 量价成色 + 历史回测账本 + 三层研究证据 + 多日资金持续性。 */
    public record EtfPulseCard(
            String code,
            String symbol,
            String name,
            String fullName,
            String category,
            String categoryLabel,
            String assetGroup,
            boolean custom,
            boolean qdii,
            BigDecimal price,
            BigDecimal changeAmount,
            BigDecimal pctChange,
            BigDecimal amountYi,
            BigDecimal scaleYi,
            String signal,
            String signalLabel,
            int sentimentScore,
            String headline,
            String rationale,
            List<String> catalysts,
            ValuationQuadrantView quadrant,
            PremiumRiskView premiumRisk,
            PriceVolumeVerifyView tapeVerify,
            SignalTrackRecordView trackRecord,
            List<PulseNewsItem> news,
            ResearchEvidenceView qualityEvidence,
            FlowPersistenceView flowPersistence
    ) {
        /** 兼容既有 25 参构造器。 */
        public EtfPulseCard(
                String code,
                String symbol,
                String name,
                String fullName,
                String category,
                String categoryLabel,
                String assetGroup,
                boolean custom,
                boolean qdii,
                BigDecimal price,
                BigDecimal changeAmount,
                BigDecimal pctChange,
                BigDecimal amountYi,
                BigDecimal scaleYi,
                String signal,
                String signalLabel,
                int sentimentScore,
                String headline,
                String rationale,
                List<String> catalysts,
                ValuationQuadrantView quadrant,
                PremiumRiskView premiumRisk,
                PriceVolumeVerifyView tapeVerify,
                SignalTrackRecordView trackRecord,
                List<PulseNewsItem> news) {
            this(code, symbol, name, fullName, category, categoryLabel, assetGroup,
                    custom, qdii, price, changeAmount, pctChange, amountYi, scaleYi,
                    signal, signalLabel, sentimentScore, headline, rationale, catalysts,
                    quadrant, premiumRisk, tapeVerify, trackRecord, news, null, null);
        }

        public EtfPulseCard withTrackRecord(SignalTrackRecordView record) {
            return new EtfPulseCard(
                    code, symbol, name, fullName, category, categoryLabel, assetGroup,
                    custom, qdii, price, changeAmount, pctChange, amountYi, scaleYi,
                    signal, signalLabel, sentimentScore, headline, rationale, catalysts,
                    quadrant, premiumRisk, tapeVerify, record, news, qualityEvidence, flowPersistence
            );
        }

        public EtfPulseCard withResearchAndFlow(ResearchEvidenceView evidence, FlowPersistenceView flow) {
            return new EtfPulseCard(
                    code, symbol, name, fullName, category, categoryLabel, assetGroup,
                    custom, qdii, price, changeAmount, pctChange, amountYi, scaleYi,
                    signal, signalLabel, sentimentScore, headline, rationale, catalysts,
                    quadrant, premiumRisk, tapeVerify, trackRecord, news, evidence, flow
            );
        }
    }

    public static final String METRIC_BASIS_PE = "PE_PERCENTILE";
    public static final String METRIC_BASIS_PRICE_1Y = "PRICE_1Y";
    public static final String METRIC_BASIS_NONE = "NONE";

    /** 功能 1：「消息面 × 估值/价格位置」四象限共振视图（明确区分 PE 估值分位与价格历史分位）。 */
    public record ValuationQuadrantView(
            String quadrantCode,
            String quadrantLabel,
            String valuationZone,
            BigDecimal peTtm,
            BigDecimal pePercentile,
            String valuationSource,
            BigDecimal pricePercentile1Y,
            String actionHint,
            String metricBasis,
            String priceZone
    ) {
        /** 兼容旧 8 参构造器。 */
        public ValuationQuadrantView(
                String quadrantCode,
                String quadrantLabel,
                String valuationZone,
                BigDecimal peTtm,
                BigDecimal pePercentile,
                String valuationSource,
                BigDecimal pricePercentile1Y,
                String actionHint) {
            this(quadrantCode, quadrantLabel, valuationZone, peTtm, pePercentile,
                    valuationSource, pricePercentile1Y, actionHint,
                    pePercentile != null ? METRIC_BASIS_PE
                            : (pricePercentile1Y != null ? METRIC_BASIS_PRICE_1Y : METRIC_BASIS_NONE),
                    pePercentile == null && pricePercentile1Y != null ? valuationZone : "UNKNOWN");
        }
    }

    /** 功能 2：ETF 实时 IOPV 参考净值与场内折溢价三级风控灯。 */
    public record PremiumRiskView(
            BigDecimal iopv,
            BigDecimal premiumRatePct,
            String level,
            String label,
            String advice
    ) {
    }

    /** 功能 3：当日量价成色校验（识别放量真认 vs 冲高回落一日游兑现）。 */
    public record PriceVolumeVerifyView(
            String verifyCode,
            String verifyLabel,
            BigDecimal volumeRatio,
            BigDecimal intradayRetainPct,
            String detail
    ) {
    }

    /** 功能 6：历史「利好 / 利空」T+1 / T+3 / T+5 真实反应回测账本（含干净样本门禁与口径标识）。 */
    public record SignalTrackRecordView(
            int totalRecordedDays,
            SignalBucketStats bullishStats,
            SignalBucketStats bearishStats,
            String summaryNote,
            String ruleVersion,
            String cleanCutoffDate,
            int cleanSampleCount,
            int cleanSettledT1Count,
            int minRequiredSamples,
            boolean statsReliable,
            String methodologyBasis,
            String methodologyNote,
            int legacyRowCount
    ) {
        /** 兼容既有 4 参构造器。 */
        public SignalTrackRecordView(
                int totalRecordedDays,
                SignalBucketStats bullishStats,
                SignalBucketStats bearishStats,
                String summaryNote) {
            this(totalRecordedDays, bullishStats, bearishStats, summaryNote,
                    null, null, totalRecordedDays,
                    (bullishStats == null ? 0 : bullishStats.settledT1Count())
                            + (bearishStats == null ? 0 : bearishStats.settledT1Count()),
                    20, false, "SIGNAL_CLOSE_TO_FUTURE_CLOSE",
                    "收盘定稿次日起 T+1/T+3/T+5 口径（与资讯雷达盘中即时反应口径独立分列）", 0);
        }
    }

    /** 阶段三：复用 EtfScreeningRules 六态的「真低估 vs 价值陷阱」三层研究证据视图。 */
    public record ResearchEvidenceView(
            String screeningStage,
            String screeningStageLabel,
            String strategyRole,
            String strategyRoleLabel,
            String diagnosisCode,
            String diagnosisLabel,
            String alignmentCode,
            String alignmentLabel,
            String longTermSummary,
            String valuationSummary,
            String catalystSummary,
            String earningsState,
            BigDecimal revenueYoyPct,
            BigDecimal profitYoyPct,
            BigDecimal weightedRoePct,
            BigDecimal earningsKnownWeightPct,
            BigDecimal threeYearCagrPct,
            BigDecimal fiveYearCagrPct,
            BigDecimal maxDrawdown3YPct,
            Boolean drawdownRecovered,
            List<String> highlights,
            List<String> risks,
            List<String> dataGaps
    ) {
    }

    /** 阶段四前半段：多日行业资金流 × 关联 ETF 官方份额净申赎 × 代表股同步性视图。 */
    public record FlowPersistenceView(
            String sectorCode,
            String sectorName,
            BigDecimal sectorNet3dYi,
            BigDecimal sectorNet5dYi,
            BigDecimal sectorNet10dYi,
            Integer sectorStreakDays,
            BigDecimal etfNetFlow3dYi,
            BigDecimal etfNetFlow5dYi,
            BigDecimal etfNetFlow10dYi,
            Integer etfFlowStreakDays,
            String etfFlowAsOfDate,
            String leaderCode,
            String leaderName,
            BigDecimal leaderPctChange,
            String leaderSyncCode,
            String leaderSyncLabel,
            String persistenceCode,
            String persistenceLabel,
            String summary
    ) {
    }

    /** 阶段四后半段只读底座：正式回测账本干净样本积累进度与历史存量只读自检摘要（零写库、零删改）。 */
    public record JournalAuditView(
            String ruleVersion,
            String cleanCutoffDate,
            int minRequiredSamples,
            int targetObservationDays,
            int totalRows,
            int cleanRows,
            int cleanTradingDays,
            int cleanSettledT1Rows,
            boolean statsReady,
            int legacyRowsBeforeCutoff,
            int legacyNonTradingDayRows,
            int legacyPreCloseCreatedRows,
            int legacyModifiedAfterSignalDateRows,
            String methodologyBasis,
            String methodologyNote,
            String auditSummary
    ) {
    }

    public record SignalBucketStats(
            String signal,
            int triggerCount,
            int settledT1Count,
            BigDecimal t1PositiveRatePct,
            BigDecimal t1MedianReturnPct,
            int settledT3Count,
            BigDecimal t3MedianReturnPct,
            int settledT5Count,
            BigDecimal t5MedianReturnPct,
            int settledT10Count,
            BigDecimal t10MedianReturnPct,
            int settledT20Count,
            BigDecimal t20MedianReturnPct,
            int settledT60Count,
            BigDecimal t60MedianReturnPct,
            BigDecimal t1MedianExcessPct,
            BigDecimal t3MedianExcessPct,
            BigDecimal t5MedianExcessPct,
            BigDecimal t10MedianExcessPct,
            BigDecimal t20MedianExcessPct,
            BigDecimal t60MedianExcessPct
    ) {
        /** 兼容既有 9 参构造器。 */
        public SignalBucketStats(
                String signal,
                int triggerCount,
                int settledT1Count,
                BigDecimal t1PositiveRatePct,
                BigDecimal t1MedianReturnPct,
                int settledT3Count,
                BigDecimal t3MedianReturnPct,
                int settledT5Count,
                BigDecimal t5MedianReturnPct) {
            this(signal, triggerCount, settledT1Count, t1PositiveRatePct, t1MedianReturnPct,
                    settledT3Count, t3MedianReturnPct, settledT5Count, t5MedianReturnPct,
                    0, null, 0, null, 0, null,
                    null, null, null, null, null, null);
        }
    }

    /** 单个验证时间窗（T+1 / T+3 / T+5 / T+10 / T+20 / T+60）的客观统计单元（含相对沪深300超额）。 */
    public record HorizonPerformanceCell(
            int tradingDays,
            String label,
            String horizonGroup,            // SHORT (1/3/5) / SWING (10/20) / MID (60)
            int settledCount,
            int excessSettledCount,
            BigDecimal directionHitRatePct, // 利好：收益>0占比；利空：收益<0占比
            BigDecimal positiveRatePct,     // 绝对收涨占比
            BigDecimal beatBenchmarkRatePct,// 利好：超额>0占比；利空：超额<0占比（跑输沪深300确认利空）
            BigDecimal medianReturnPct,     // 中位绝对涨跌幅%
            BigDecimal medianExcessPct,     // 中位相对沪深300超额收益%
            boolean sampleReliable          // 已结算期数是否达到可靠门槛
    ) {
    }

    /** 某类信号（利好 / 利空）在 6 个验证周期的完整表现行。 */
    public record SignalHorizonRow(
            String signalType,
            String signalLabel,
            int triggerCount,
            List<HorizonPerformanceCell> horizons
    ) {
    }

    /** 按信号发出当日估值/位置区间拆解的对照分组（验证「低估区利好 vs 高估区利好」差异）。 */
    public record ValuationZoneBreakdown(
            String zoneKey,                 // LOW / MID / HIGH / UNKNOWN
            String zoneLabel,
            int totalCount,
            SignalHorizonRow bullish,
            SignalHorizonRow bearish
    ) {
    }

    /** 按行业/板块汇总的信号验证表现。 */
    public record SectorTrackBreakdown(
            String sectorName,
            int etfCount,
            int totalSignals,
            SignalHorizonRow bullish,
            SignalHorizonRow bearish
    ) {
    }

    /** 按单只 ETF 汇总的信号验证表现。 */
    public record EtfTrackBreakdown(
            String etfCode,
            String etfName,
            String sectorName,
            int totalSignals,
            SignalHorizonRow bullish,
            SignalHorizonRow bearish
    ) {
    }

    /** 单条历史信号逐笔跟踪明细行。 */
    public record SignalJournalEntryView(
            Long id,
            String signalDate,
            String etfCode,
            String etfName,
            String sectorName,
            String signalType,
            String signalLabel,
            int sentimentScore,
            BigDecimal basePrice,
            String valuationZone,
            String valuationBasis,
            BigDecimal valuationPercentile,
            String leadNewsTitle,
            String leadNewsTier,
            boolean legacy,
            BigDecimal t1ReturnPct,
            BigDecimal t3ReturnPct,
            BigDecimal t5ReturnPct,
            BigDecimal t10ReturnPct,
            BigDecimal t20ReturnPct,
            BigDecimal t60ReturnPct,
            BigDecimal t1ExcessPct,
            BigDecimal t3ExcessPct,
            BigDecimal t5ExcessPct,
            BigDecimal t10ExcessPct,
            BigDecimal t20ExcessPct,
            BigDecimal t60ExcessPct
    ) {
    }

    /** 「行业/ETF 利好利空多周期验证复盘看板」完整响应契约（T+1/3/5/10/20/60 + 沪深300超额 + 估值分组）。 */
    public record SignalTrackingDashboardView(
            String ruleVersion,
            String cleanCutoffDate,
            int minRequiredSamples,
            int targetObservationDays,
            String benchmarkCode,
            String benchmarkName,
            String methodologyNote,
            boolean includeLegacy,
            int totalRowsInScope,
            int cleanRowsCount,
            int cleanTradingDays,
            int legacyRowsCount,
            java.util.Map<String, Integer> settledCountsByHorizon,
            SignalHorizonRow overallBullish,
            SignalHorizonRow overallBearish,
            List<ValuationZoneBreakdown> valuationBreakdowns,
            List<SectorTrackBreakdown> sectorBreakdowns,
            List<EtfTrackBreakdown> etfBreakdowns,
            List<SignalJournalEntryView> recentEntries,
            String disclaimer
    ) {
    }

    /** 功能 5：盘中重磅突发快讯与异动推送哨兵状态。 */
    public record SentinelStatusView(
            boolean enabled,
            int todayTriggeredCount,
            int dailyLimit,
            String lastAlertTime,
            String lastAlertTitle
    ) {
    }

    /** 新闻/快讯条目（含硬核度分级 L1/L2/L3 与完整详情正文）。 */
    public record PulseNewsItem(
            String id,
            String title,
            String content,
            String publishedAt,
            String source,
            String url,
            List<String> tags,
            String polarity,
            String polarityLabel,
            String tier,
            String tierLabel,
            boolean important,
            String impactNote
    ) {
    }

    /** 手动刷新或带自选 ETF 请求体。 */
    public record RefreshRequest(
            List<String> codes
    ) {
    }

    public static final String ARCHIVE_SAVED = "SAVED";
    public static final String ARCHIVE_ALREADY_FINALIZED = "ALREADY_FINALIZED";
    public static final String ARCHIVE_NOT_CLOSED = "NOT_CLOSED";
    public static final String ARCHIVE_NON_TRADING_DAY = "NON_TRADING_DAY";
    public static final String ARCHIVE_DATA_NOT_READY = "DATA_NOT_READY";
    public static final String ARCHIVE_FAILED = "FAILED";

    /** 正式日报与回测账本归档结果（保留 saved 字段兼容旧客户端，同时提供明确业务状态）。 */
    public record ArchiveOutcome(
            boolean saved,
            String status,
            String edition,
            String reportDate,
            boolean journalRecorded,
            int journalCount,
            String message
    ) {
    }

    /** 盘中/任意时段只读参考日报预览（零落库、零写入回测账本）。 */
    public record ReportPreviewView(
            String title,
            String reportDate,
            String marketStatus,
            String marketStatusLabel,
            String generatedAt,
            String summary,
            String markdown,
            boolean canFinalizeArchive,
            String archiveBlockReason
    ) {
    }
}

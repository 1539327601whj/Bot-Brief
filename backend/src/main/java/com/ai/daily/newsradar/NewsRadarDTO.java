package com.ai.daily.newsradar;

import java.math.BigDecimal;
import java.util.List;

/**
 * 「实时资讯雷达（/news-radar）」全量前后端 DTO 契约（ADR-026 / ADR-027）。
 */
public final class NewsRadarDTO {

    public static final String POLARITY_BULLISH = "BULLISH";
    public static final String POLARITY_BEARISH = "BEARISH";
    public static final String POLARITY_MIXED = "MIXED";
    public static final String POLARITY_NEUTRAL = "NEUTRAL";

    public static final String TIER_L1 = "L1";
    public static final String TIER_L2 = "L2";
    public static final String TIER_L3 = "L3";

    public static final String SOURCE_SINA = "新浪财经 7x24";
    public static final String SOURCE_THS = "同花顺快讯";
    public static final String SOURCE_WSCN = "华尔街见闻 7x24";
    public static final String SOURCE_EASTMONEY = "东财资讯";

    public static final String DISCLAIMER =
            "实时资讯、AI 精标与财经日历由多源公开信息自动抓取整理，利好/利空标识及有效时长为客观信息分类，仅供参考，不构成任何投资承诺或交易指令。";

    private NewsRadarDTO() {}

    /** 单条新闻对某个具体 ETF / 板块的定向利好/利空映射。 */
    public record ImpactTarget(
            String code,             // 6位代表 ETF 代码（如 510300）
            String name,             // 展示名（如 沪深300ETF）
            String sector,           // 所属分类（如 核心宽基 / 科技成长）
            String direction,        // BULLISH / BEARISH / NEUTRAL
            String directionLabel,   // 利好 / 利空 / 相关
            String reason,           // 简明利好/利空传导理由
            int relevanceScore       // 1..100
    ) {}

    /** 前端展示的标准化新闻卡片/时间线条目。 */
    public record NewsItemView(
            Long id,
            String fingerprint,
            String title,
            String content,
            String source,
            List<String> corroboratedSources,
            String url,
            String publishedAt,          // yyyy-MM-dd HH:mm
            String publishDate,          // yyyy-MM-dd
            String timeAgoLabel,         // 刚刚 / 12分钟前 / 3小时前 / 昨天 15:20
            String tier,                 // L1 / L2 / L3
            String tierLabel,
            int importanceScore,         // 0..100
            boolean sourceImportant,
            String polarity,             // BULLISH / BEARISH / MIXED / NEUTRAL
            String polarityLabel,        // 利好 / 利空 / 多空交织 / 中性
            String polarityReason,
            int validityHours,
            String validUntil,           // yyyy-MM-dd HH:mm
            boolean effectiveNow,        // 当前是否仍在有效窗口内
            String validityBadge,        // 生效中 · 剩5天 / 生效中 · 剩14h / 已过时效
            String validityLabel,        // 政策中期有效（7天）等
            List<ImpactTarget> impacts,
            List<String> rawTags,
            boolean hitsUserHolding,     // 是否命中当前用户实盘持仓
            List<String> matchedHoldingNames,
            boolean aiRefined,           // 是否已完成 DeepSeek 语义精标
            String aiNote,               // DeepSeek 一句话传导逻辑精解
            List<String> stockCodes,     // 关联个股 6 位代码
            String leadEtfCode,          // 头号代表 ETF 代码
            BigDecimal t1ReturnPct,      // 发布后 T+1 交易日涨跌幅%
            BigDecimal t3ReturnPct       // 发布后 T+3 交易日累计涨跌幅%
    ) {}

    /** 可筛选的 ETF / 标的字典项。 */
    public record TargetCatalogItem(
            String code,
            String name,
            String groupKey,
            String groupLabel,
            boolean inUserPortfolio,
            String holdingName,
            String canonicalCode
    ) {}

    /** 当前筛选范围内受影响最多的 ETF 热度榜项。 */
    public record TargetHeatItem(
            String code,
            String name,
            String sector,
            int totalCount,
            int bullishCount,
            int bearishCount,
            int neutralCount,
            boolean inUserPortfolio
    ) {}

    /** 单个爬取来源的最近状态。 */
    public record CrawlSourceStatus(
            String sourceName,
            boolean healthy,
            int lastFetchedCount,
            String lastCrawledAt,
            String note
    ) {}

    /** 当前筛选条件下的统计汇总。 */
    public record FeedStats(
            int totalMatched,
            int importantEffectiveCount,
            int effectiveCount,
            int bullishCount,
            int bearishCount,
            int mixedCount,
            int neutralCount,
            long totalStoredInDb
    ) {}

    /** 顶部目录与初始化响应。 */
    public record CatalogResponse(
            List<TargetCatalogItem> targets,
            List<TargetCatalogItem> userHoldings,
            List<String> availableDates,
            List<String> sources,
            String lastCrawledAt,
            long totalStoredCount,
            List<CrawlSourceStatus> sourceStatuses
    ) {}

    /** 主列表响应（清晰分为上下两块：精选重要有效 + 时间倒序全量时间线）。 */
    public record NewsRadarFeedResponse(
            String generatedAt,
            String lastCrawledAt,
            boolean autoBootstrapped,
            boolean readOnlyDemo,
            FeedStats stats,
            List<TargetHeatItem> hotTargets,
            List<NewsItemView> importantEffective,
            List<NewsItemView> timeline,
            boolean hasMoreTimeline,
            int timelineTotal,
            List<CrawlSourceStatus> sourceStatuses,
            String disclaimer
    ) {}

    /** 手动触发立即爬取结果。 */
    public record CrawlResultResponse(
            String crawledAt,
            int fetchedRawCount,
            int insertedCount,
            int updatedCount,
            String focusTarget,
            List<CrawlSourceStatus> sourceStatuses,
            String message
    ) {}

    /** AI 聚焦总结请求与响应。 */
    public record AiSummaryRequest(
            String date,
            String range,
            List<String> targets,
            boolean onlyHoldings,
            String polarity,
            String tier,
            String keyword
    ) {}

    public record AiSummaryResponse(
            String scopeLabel,
            int analyzedCount,
            boolean aiGenerated,
            String summaryMarkdown,
            String generatedAt,
            String disclaimer
    ) {}

    /** DeepSeek 重磅新闻异步精标结果。 */
    public record AiRefineResponse(
            int candidateCount,
            int refinedCount,
            int remainingDailyQuota,
            String message
    ) {}

    /** 未来 7 天重磅宏观财经日历条目（ADR-027）。 */
    public record MacroCalendarEvent(
            String id,
            String eventTime,           // yyyy-MM-dd HH:mm
            String eventDate,           // yyyy-MM-dd
            String countdownLabel,      // 今晚 20:30 / 明天 09:30 / 3 天后
            String country,
            String countryCode,
            String title,
            int importance,             // 1..4
            String actual,
            String forecast,
            String previous,
            String unit,
            String foresight,           // 前瞻要点
            List<String> affectedCodes,
            List<String> affectedNames,
            boolean hitsUserHolding,
            List<String> matchedHoldingNames
    ) {}

    public record MacroCalendarResponse(
            String generatedAt,
            int days,
            List<MacroCalendarEvent> events,
            int holdingHitCount,
            String note
    ) {}

    /** L1/L2 新闻事后 T+1 / T+3 真实涨跌幅回填结果（ADR-029）。 */
    public record TrackBackfillResponse(
            int scannedCount,
            int updatedCount,
            String message
    ) {}
}

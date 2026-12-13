package com.ai.daily.newsradar;

import com.ai.daily.dto.Result;
import com.ai.daily.newsradar.NewsRadarDTO.AiRefineResponse;
import com.ai.daily.newsradar.NewsRadarDTO.AiSummaryRequest;
import com.ai.daily.newsradar.NewsRadarDTO.AiSummaryResponse;
import com.ai.daily.newsradar.NewsRadarDTO.CalendarMonitorResultResponse;
import com.ai.daily.newsradar.NewsRadarDTO.CatalogResponse;
import com.ai.daily.newsradar.NewsRadarDTO.CrawlResultResponse;
import com.ai.daily.newsradar.NewsRadarDTO.MacroCalendarResponse;
import com.ai.daily.newsradar.NewsRadarDTO.NewsRadarFeedResponse;
import com.ai.daily.newsradar.NewsRadarDTO.OccurredCalendarResponse;
import com.ai.daily.newsradar.NewsRadarDTO.TargetCatalogItem;
import com.ai.daily.newsradar.NewsRadarDTO.TrackBackfillResponse;
import com.ai.daily.newsradar.NewsRadarDTO.TrackStatsResponse;
import com.ai.daily.security.SecurityUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Arrays;
import java.util.List;

/**
 * 「实时资讯雷达（/news-radar）」REST 控制器（ADR-026）。
 */
@Slf4j
@RestController
@RequestMapping("/api/news-radar")
@RequiredArgsConstructor
public class NewsRadarController {

    private final NewsRadarService newsRadarService;
    private final NewsRadarTrackBackfillService trackBackfillService;

    @GetMapping("/catalog")
    public Result<CatalogResponse> catalog() {
        try {
            boolean demo = SecurityUtils.isDemo() && !SecurityUtils.isAdmin();
            Long userId = demo ? null : SecurityUtils.requireUserId();
            return Result.ok(newsRadarService.catalog(userId, demo));
        } catch (RuntimeException e) {
            log.error("加载实时资讯目录失败", e);
            return Result.error(500, "加载实时资讯目录失败：" + e.getMessage());
        }
    }

    @GetMapping("/feed")
    public Result<NewsRadarFeedResponse> feed(
            @RequestParam(name = "date", required = false) String date,
            @RequestParam(name = "range", defaultValue = "3d") String range,
            @RequestParam(name = "targets", required = false) String targets,
            @RequestParam(name = "onlyHoldings", defaultValue = "false") boolean onlyHoldings,
            @RequestParam(name = "includeWatchlist", defaultValue = "false") boolean includeWatchlist,
            @RequestParam(name = "polarity", defaultValue = "ALL") String polarity,
            @RequestParam(name = "tier", defaultValue = "ALL") String tier,
            @RequestParam(name = "source", defaultValue = "ALL") String source,
            @RequestParam(name = "effectiveOnly", defaultValue = "false") boolean effectiveOnly,
            @RequestParam(name = "highValueOnly", defaultValue = "true") boolean highValueOnly,
            @RequestParam(name = "keyword", required = false) String keyword,
            @RequestParam(name = "limit", defaultValue = "50") int limit,
            @RequestParam(name = "offset", defaultValue = "0") int offset) {
        try {
            boolean demo = SecurityUtils.isDemo() && !SecurityUtils.isAdmin();
            Long userId = demo ? null : SecurityUtils.requireUserId();
            List<String> targetList = parseTargets(targets);
            return Result.ok(newsRadarService.queryFeed(
                    userId, demo, date, range, targetList, onlyHoldings, includeWatchlist,
                    polarity, tier, source, effectiveOnly, highValueOnly, keyword, limit, offset));
        } catch (RuntimeException e) {
            log.error("查询实时资讯列表失败", e);
            return Result.error(500, "查询实时资讯失败：" + e.getMessage());
        }
    }

    @PostMapping("/crawl")
    public Result<CrawlResultResponse> crawlNow(
            @RequestParam(name = "targetCode", required = false) String targetCode,
            @RequestParam(name = "deep", defaultValue = "false") boolean deep) {
        if (SecurityUtils.isDemo() && !SecurityUtils.isAdmin()) {
            return Result.error(403, "公开 Demo 账户为只读演示，登录正式账户后可手动触发实时抓取。");
        }
        try {
            return Result.ok(newsRadarService.crawlNow(targetCode, deep, true));
        } catch (RuntimeException e) {
            log.error("手动实时抓取失败", e);
            return Result.error(500, "实时抓取失败：" + e.getMessage());
        }
    }

    @GetMapping("/calendar")
    public Result<MacroCalendarResponse> calendar(
            @RequestParam(name = "days", defaultValue = "7") int days) {
        try {
            boolean demo = SecurityUtils.isDemo() && !SecurityUtils.isAdmin();
            Long userId = demo ? null : SecurityUtils.requireUserId();
            return Result.ok(newsRadarService.upcomingCalendar(userId, demo, days));
        } catch (RuntimeException e) {
            log.error("加载未来 7 天重磅财经日历失败", e);
            return Result.error(500, "加载财经日历失败：" + e.getMessage());
        }
    }

    @GetMapping("/calendar/occurred")
    public Result<OccurredCalendarResponse> occurredCalendar(
            @RequestParam(name = "days", defaultValue = "14") int days,
            @RequestParam(name = "date", required = false) String date,
            @RequestParam(name = "targets", required = false) String targets,
            @RequestParam(name = "polarity", defaultValue = "ALL") String polarity,
            @RequestParam(name = "onlyHoldings", defaultValue = "false") boolean onlyHoldings,
            @RequestParam(name = "keyword", required = false) String keyword) {
        try {
            boolean demo = SecurityUtils.isDemo() && !SecurityUtils.isAdmin();
            Long userId = demo ? null : SecurityUtils.requireUserId();
            List<String> targetList = parseTargets(targets);
            return Result.ok(newsRadarService.occurredCalendar(
                    userId, demo, days, date, targetList, polarity, onlyHoldings, keyword));
        } catch (RuntimeException e) {
            log.error("加载已发生重大财经事件复盘失败", e);
            return Result.error(500, "加载已发生重大事件失败：" + e.getMessage());
        }
    }

    @PostMapping("/calendar/monitor")
    public Result<CalendarMonitorResultResponse> monitorCalendar(
            @RequestParam(name = "days", defaultValue = "14") int days,
            @RequestParam(name = "aiRefine", defaultValue = "true") boolean aiRefine) {
        if (SecurityUtils.isDemo() && !SecurityUtils.isAdmin()) {
            return Result.error(403, "公开 Demo 账户为只读演示，登录正式账户后可手动触发重大事件监督核查。");
        }
        try {
            return Result.ok(newsRadarService.monitorCalendarNow(days, aiRefine));
        } catch (RuntimeException e) {
            log.error("手动触发财经日历事后监督失败", e);
            return Result.error(500, "重大事件监督核查失败：" + e.getMessage());
        }
    }

    @PostMapping("/ai-refine")
    public Result<AiRefineResponse> aiRefine(
            @RequestParam(name = "batch", defaultValue = "6") int batch) {
        if (SecurityUtils.isDemo() && !SecurityUtils.isAdmin()) {
            return Result.error(403, "公开 Demo 账户为只读演示，登录正式账户后可触发 AI 语义精标。");
        }
        try {
            return Result.ok(newsRadarService.refineHighPriorityNow(batch));
        } catch (RuntimeException e) {
            log.error("手动触发 L1 新闻 AI 精标失败", e);
            return Result.error(500, "AI 精标失败：" + e.getMessage());
        }
    }

    @PostMapping("/ai-summary")
    public Result<AiSummaryResponse> aiSummary(@RequestBody(required = false) AiSummaryRequest request) {
        try {
            boolean demo = SecurityUtils.isDemo() && !SecurityUtils.isAdmin();
            Long userId = demo ? null : SecurityUtils.requireUserId();
            return Result.ok(newsRadarService.summarizeFiltered(userId, demo, request));
        } catch (RuntimeException e) {
            log.error("生成实时资讯 AI 总结失败", e);
            return Result.error(500, "生成 AI 总结失败：" + e.getMessage());
        }
    }

    @GetMapping("/search-stocks")
    public Result<List<TargetCatalogItem>> searchStocks(
            @RequestParam(name = "q", defaultValue = "") String q,
            @RequestParam(name = "limit", defaultValue = "12") int limit) {
        try {
            boolean demo = SecurityUtils.isDemo() && !SecurityUtils.isAdmin();
            Long userId = demo ? null : SecurityUtils.requireUserId();
            return Result.ok(newsRadarService.searchStocks(userId, demo, q, limit));
        } catch (RuntimeException e) {
            log.warn("搜索全市场 A 股标的失败: {}", e.getMessage());
            return Result.ok(List.of());
        }
    }

    @PostMapping("/backfill-tracks")
    public Result<TrackBackfillResponse> backfillTracks(
            @RequestParam(name = "days", defaultValue = "14") int days) {
        if (SecurityUtils.isDemo() && !SecurityUtils.isAdmin()) {
            return Result.error(403, "公开 Demo 账户为只读演示，登录正式账户后可触发事后涨跌幅回填。");
        }
        try {
            return Result.ok(trackBackfillService.backfillRecentTracks(days, 150));
        } catch (RuntimeException e) {
            log.error("手动回填新闻 T+1/T+3 涨跌幅失败", e);
            return Result.error(500, "事后验证回填失败：" + e.getMessage());
        }
    }

    @GetMapping("/track-stats")
    public Result<TrackStatsResponse> trackStats(
            @RequestParam(name = "days", defaultValue = "30") int days) {
        try {
            return Result.ok(trackBackfillService.computeTrackStats(days));
        } catch (RuntimeException e) {
            log.warn("加载新闻事后兑现统计失败: {}", e.getMessage());
            return Result.error(500, "加载事后兑现统计失败：" + e.getMessage());
        }
    }

    public record KeywordWatchRequest(String keyword, String label) {}

    @GetMapping("/keywords")
    public Result<List<NewsRadarService.KeywordWatchView>> listKeywordWatches() {
        boolean demo = SecurityUtils.isDemo() && !SecurityUtils.isAdmin();
        Long userId = demo ? null : SecurityUtils.requireUserId();
        return Result.ok(newsRadarService.listKeywordWatches(userId, demo));
    }

    @PostMapping("/keywords")
    public Result<List<NewsRadarService.KeywordWatchView>> addKeywordWatch(@RequestBody KeywordWatchRequest req) {
        if (SecurityUtils.isDemo() && !SecurityUtils.isAdmin()) {
            return Result.error(403, "公开 Demo 账户不支持编辑自定义关键词监控");
        }
        try {
            return Result.ok(newsRadarService.addKeywordWatch(
                    SecurityUtils.requireUserId(),
                    req == null ? null : req.keyword(),
                    req == null ? null : req.label()));
        } catch (IllegalArgumentException e) {
            return Result.error(400, e.getMessage());
        }
    }

    @DeleteMapping("/keywords/{id}")
    public Result<List<NewsRadarService.KeywordWatchView>> deleteKeywordWatch(@PathVariable("id") Long id) {
        if (SecurityUtils.isDemo() && !SecurityUtils.isAdmin()) {
            return Result.error(403, "公开 Demo 账户不支持删除自定义关键词监控");
        }
        return Result.ok(newsRadarService.deleteKeywordWatch(SecurityUtils.requireUserId(), id));
    }

    private static List<String> parseTargets(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        return Arrays.stream(raw.split("[,，\\s]+"))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .distinct()
                .toList();
    }
}

package com.ai.daily.screener;

import com.ai.daily.dto.Result;
import com.ai.daily.screener.GlobalBenchmarkKlineDTO.GlobalBenchmarkKlineView;
import com.ai.daily.screener.GlobalBenchmarkKlineDTO.SyncSummaryResponse;
import com.ai.daily.screener.MarketPulseDTO.PulseSnapshot;
import com.ai.daily.screener.MarketPulseDTO.RefreshRequest;
import com.ai.daily.security.IngestTokens;
import com.ai.daily.security.SecurityUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 「市场观察 · 大盘与 ETF 消息面看板」REST 控制器（ADR-017）。
 *
 * <ul>
 *   <li>{@code GET /api/market-pulse}：管理员与公开 Demo 可读（共享短时缓存；Demo 被动过期刷新不调计费 LLM）。</li>
 *   <li>{@code POST /api/market-pulse/refresh}：仅管理员可强制穿透缓存实时重抓并运行 DeepSeek+规则双层研判。</li>
 *   <li>{@code POST /api/market-pulse/archive}：管理员手动将当前最新消息面研判归档为今日简报。</li>
 *   <li>{@code POST /api/market-pulse/ingest-daily}：受 {@code X-Ingest-Token} 保护的自动化每日归档触发口。</li>
 * </ul>
 */
@Slf4j
@RestController
@RequestMapping("/api/market-pulse")
@RequiredArgsConstructor
public class MarketPulseController {

    private final MarketPulseService marketPulseService;
    private final GlobalBenchmarkKlineService globalBenchmarkKlineService;

    @Value("${report.ingest-token:}")
    private String ingestToken;

    @GetMapping
    public Result<PulseSnapshot> getPulse(@RequestParam(value = "codes", required = false) List<String> codes) {
        if (!SecurityUtils.canReadPublicDigest()) {
            log.warn("非授权账号尝试访问大盘与 ETF 消息面看板 user={}", SecurityUtils.currentUserId());
            return Result.error(403, "市场观察仅管理员和公开 Demo 可见");
        }
        try {
            boolean allowAi = SecurityUtils.isAdmin();
            return Result.ok(marketPulseService.snapshot(codes, false, allowAi));
        } catch (MarketDataException.MarketDataRateLimitedException e) {
            log.warn("大盘与 ETF 消息面读取被数据源限流：{}", e.getMessage());
            return Result.error(429, e.getMessage());
        } catch (RuntimeException e) {
            log.error("获取大盘与 ETF 消息面失败", e);
            return Result.error(500, "获取市场消息面失败：" + e.getMessage());
        }
    }

    @PostMapping("/refresh")
    public Result<PulseSnapshot> refresh(@RequestBody(required = false) RefreshRequest request) {
        if (!SecurityUtils.isAdmin()) {
            log.warn("非管理员尝试强制刷新大盘与 ETF 消息面 user={}", SecurityUtils.currentUserId());
            return Result.error(403, "强制实时抓取与 AI 深度研判仅管理员可触发（公开 Demo 自动使用缓存与规则研判）");
        }
        try {
            List<String> codes = request == null ? List.of() : request.codes();
            return Result.ok(marketPulseService.snapshot(codes, true, true));
        } catch (MarketDataException.MarketDataRateLimitedException e) {
            log.warn("强制刷新消息面被限流：{}", e.getMessage());
            return Result.error(429, e.getMessage());
        } catch (RuntimeException e) {
            log.error("强制刷新大盘与 ETF 消息面失败", e);
            return Result.error(500, "实时刷新失败：" + e.getMessage());
        }
    }

    @PostMapping("/archive")
    public Result<Map<String, Object>> archiveToday() {
        if (!SecurityUtils.isAdmin()) {
            return Result.error(403, "仅管理员可手动生成消息面日报归档");
        }
        try {
            boolean saved = marketPulseService.archiveDailyReport("manual-admin");
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("saved", saved);
            body.put("edition", MarketPulseService.EDITION_MARKET_PULSE);
            return Result.ok(body);
        } catch (RuntimeException e) {
            log.error("手动归档消息面日报失败", e);
            return Result.error(500, "归档失败：" + e.getMessage());
        }
    }

    @PostMapping("/ingest-daily")
    public Result<Map<String, Object>> ingestDaily(
            @RequestHeader(value = "X-Ingest-Token", required = false) String providedToken,
            @RequestParam(value = "runId", required = false) String runId) {
        if (IngestTokens.invalid(ingestToken, providedToken)) {
            return Result.error(403, "无效的入库令牌");
        }
        try {
            boolean saved = marketPulseService.archiveDailyReport(
                    runId == null || runId.isBlank() ? "poller-daily" : runId);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("saved", saved);
            body.put("edition", MarketPulseService.EDITION_MARKET_PULSE);
            return Result.ok(body);
        } catch (RuntimeException e) {
            log.error("定时归档消息面日报失败", e);
            return Result.error(500, "定时归档失败：" + e.getMessage());
        }
    }

    @GetMapping("/global/{symbol}/kline")
    public Result<GlobalBenchmarkKlineView> getGlobalBenchmarkKline(
            @PathVariable("symbol") String symbol,
            @RequestParam(value = "range", defaultValue = "1y") String range) {
        if (!SecurityUtils.canReadPublicDigest()) {
            return Result.error(403, "全球跨市场日 K 仅管理员和公开 Demo 可见");
        }
        try {
            // 公开 Demo 严格只读本地库零外呼；管理员可触发单标的温和按需补齐
            boolean allowOnDemand = SecurityUtils.isAdmin();
            return Result.ok(globalBenchmarkKlineService.getKline(symbol, range, allowOnDemand));
        } catch (IllegalArgumentException e) {
            return Result.error(400, e.getMessage());
        } catch (RuntimeException e) {
            log.error("读取全球跨市场日 K 失败 symbol={}", symbol, e);
            return Result.error(500, "读取跨市场日 K 失败：" + e.getMessage());
        }
    }

    @PostMapping("/global/sync")
    public Result<SyncSummaryResponse> syncAllGlobalBenchmarks(
            @RequestParam(value = "full", defaultValue = "false") boolean full) {
        if (!SecurityUtils.isAdmin()) {
            return Result.error(403, "仅管理员可手工触发全球跨市场全量日 K 同步");
        }
        try {
            return Result.ok(globalBenchmarkKlineService.syncAll(full));
        } catch (RuntimeException e) {
            log.error("手工同步全球跨市场日 K 失败", e);
            return Result.error(500, "同步跨市场日 K 失败：" + e.getMessage());
        }
    }
}

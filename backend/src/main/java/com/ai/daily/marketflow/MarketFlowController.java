package com.ai.daily.marketflow;

import com.ai.daily.dto.Result;
import com.ai.daily.marketflow.MarketFlowDTO.EtfDailyRankingView;
import com.ai.daily.marketflow.MarketFlowDTO.EtfFlowHistoryView;
import com.ai.daily.marketflow.MarketFlowDTO.LedgerDashboard;
import com.ai.daily.marketflow.MarketFlowDTO.MarketOverview;
import com.ai.daily.marketflow.MarketFlowDTO.SectorTrendView;
import com.ai.daily.marketflow.MarketFlowDTO.SyncReport;
import com.ai.daily.marketflow.MarketFlowDTO.VolumeQualityOverview;
import com.ai.daily.security.SecurityUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;

/**
 * 「每日成交量与真实资金流账本」REST 控制器。
 *
 * <ul>
 *   <li>{@code GET /api/market-flow/dashboard}：管理员与公开 Demo 只读，100% 零外呼。</li>
 *   <li>{@code GET /api/market-flow/etf/{code}/history}：单只 ETF 官方份额与净申赎历史。</li>
 *   <li>{@code GET /api/market-flow/sector/trend}：单个行业/赛道成交占比与拥挤度走势。</li>
 *   <li>{@code POST /api/market-flow/sync}：仅管理员可触发实时采集与历史回补。</li>
 * </ul>
 */
@Slf4j
@RestController
@RequestMapping("/api/market-flow")
@RequiredArgsConstructor
public class MarketFlowController {

    private final MarketFlowService service;

    @GetMapping("/dashboard")
    public Result<LedgerDashboard> dashboard(@RequestParam(value = "days", defaultValue = "120") int days) {
        if (!SecurityUtils.canReadPublicDigest()) {
            return Result.error(403, "成交与资金流账本仅管理员和公开 Demo 可见");
        }
        try {
            return Result.ok(service.dashboard(days));
        } catch (RuntimeException e) {
            log.error("读取成交与资金流看板失败", e);
            return Result.error(500, "读取成交与资金流账本失败：" + e.getMessage());
        }
    }

    @GetMapping("/market")
    public Result<MarketOverview> marketOverview(@RequestParam(value = "days", defaultValue = "120") int days) {
        if (!SecurityUtils.canReadPublicDigest()) {
            return Result.error(403, "成交与资金流账本仅管理员和公开 Demo 可见");
        }
        try {
            return Result.ok(service.marketOverview(days));
        } catch (RuntimeException e) {
            log.error("读取成交量区间序列失败 days={}", days, e);
            return Result.error(500, "读取成交量区间数据失败：" + e.getMessage());
        }
    }

    @GetMapping("/volume-quality")
    public Result<VolumeQualityOverview> volumeQuality(@RequestParam(value = "days", defaultValue = "120") int days) {
        if (!SecurityUtils.canReadPublicDigest()) {
            return Result.error(403, "成交与资金流账本仅管理员和公开 Demo 可见");
        }
        try {
            return Result.ok(service.volumeQuality(days));
        } catch (RuntimeException e) {
            log.error("读取量能成色历史演变失败 days={}", days, e);
            return Result.error(500, "读取量能成色历史失败：" + e.getMessage());
        }
    }

    @GetMapping("/etf/ranking")
    public Result<EtfDailyRankingView> etfDailyRanking(
            @RequestParam(value = "date", required = false) String date,
            @RequestParam(value = "bucket", defaultValue = "SECTOR_THEME") String bucket,
            @RequestParam(value = "window", defaultValue = "1d") String window,
            @RequestParam(value = "limit", defaultValue = "20") int limit) {
        if (!SecurityUtils.canReadPublicDigest()) {
            return Result.error(403, "成交与资金流账本仅管理员和公开 Demo 可见");
        }
        LocalDate parsedDate = null;
        if (date != null && !date.isBlank()) {
            try {
                parsedDate = LocalDate.parse(date.trim());
            } catch (DateTimeParseException e) {
                return Result.error(400, "日期格式须为 YYYY-MM-DD");
            }
        }
        try {
            return Result.ok(service.etfDailyRanking(parsedDate, bucket, window, limit));
        } catch (RuntimeException e) {
            log.error("读取历史 ETF 净流入排行榜失败 date={} bucket={}", date, bucket, e);
            return Result.error(500, "读取历史 ETF 净流入排行榜失败：" + e.getMessage());
        }
    }

    @GetMapping("/etf/{code}/history")
    public Result<EtfFlowHistoryView> etfHistory(
            @PathVariable String code,
            @RequestParam(value = "days", defaultValue = "90") int days) {
        if (!SecurityUtils.canReadPublicDigest()) {
            return Result.error(403, "成交与资金流账本仅管理员和公开 Demo 可见");
        }
        try {
            return Result.ok(service.etfHistory(code, days));
        } catch (IllegalArgumentException e) {
            return Result.error(400, e.getMessage());
        } catch (RuntimeException e) {
            log.error("读取 ETF 份额净申赎历史失败 code={}", code, e);
            return Result.error(500, "读取 ETF 净申赎历史失败：" + e.getMessage());
        }
    }

    @GetMapping("/sector/trend")
    public Result<SectorTrendView> sectorTrend(
            @RequestParam(value = "scope", defaultValue = "A_INDUSTRY") String scope,
            @RequestParam("sector") String sector,
            @RequestParam(value = "days", defaultValue = "120") int days) {
        if (!SecurityUtils.canReadPublicDigest()) {
            return Result.error(403, "成交与资金流账本仅管理员和公开 Demo 可见");
        }
        try {
            return Result.ok(service.sectorTrend(scope, sector, days));
        } catch (IllegalArgumentException e) {
            return Result.error(400, e.getMessage());
        } catch (RuntimeException e) {
            log.error("读取行业成交占比走势失败 scope={} sector={}", scope, sector, e);
            return Result.error(500, "读取行业拥挤度走势失败：" + e.getMessage());
        }
    }

    @PostMapping("/sync")
    public Result<SyncReport> sync(@RequestParam(value = "backfill", defaultValue = "false") boolean backfill) {
        if (!SecurityUtils.isAdmin()) {
            return Result.error(403, "同步与回补成交资金流账本仅管理员可操作（公开 Demo 仅读取本地历史账本）");
        }
        try {
            return Result.ok(service.syncAll(backfill));
        } catch (RuntimeException e) {
            log.error("同步成交与资金流账本失败 backfill={}", backfill, e);
            return Result.error(500, "同步失败：" + e.getMessage());
        }
    }

    @PostMapping("/backfill-history")
    public Result<MarketFlowService.HistoryBackfillReport> backfillHistory(
            @RequestParam(value = "sseDays", defaultValue = "15") int sseDays,
            @RequestParam(value = "szseDays", defaultValue = "15") int szseDays,
            @RequestParam(value = "stockLimit", defaultValue = "20") int stockLimit) {
        if (!SecurityUtils.isAdmin()) {
            return Result.error(403, "触发资金流历史回补仅管理员可操作");
        }
        try {
            return Result.ok(service.runGentleHistoryBackfill(sseDays, szseDays, stockLimit));
        } catch (RuntimeException e) {
            log.error("触发资金流历史温和回补失败", e);
            return Result.error(500, "历史回补失败：" + e.getMessage());
        }
    }
}

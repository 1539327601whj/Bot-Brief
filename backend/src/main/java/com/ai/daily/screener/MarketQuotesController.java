package com.ai.daily.screener;

import com.ai.daily.dto.Result;
import com.ai.daily.screener.GlobalBenchmarkKlineDTO.GlobalBenchmarkKlineView;
import com.ai.daily.screener.MarketQuotesDTO.MarketQuotesBoardView;
import com.ai.daily.screener.MarketQuotesDTO.QuoteSearchHit;
import com.ai.daily.screener.MarketQuotesSectorDTO.SectorRotationView;
import com.ai.daily.screener.MarketQuotesSectorDTO.SectorSnapshotView;
import com.ai.daily.security.SecurityUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;

/**
 * 「市场行情（/market-quotes）」与全站通用 K 线看盘 REST 接口（ADR-040）。
 *
 * <p>开放给所有已登录用户（支持普通用户在「我的持仓」直接看个股/ETF K 线，也支持管理员与公开 Demo 在「市场行情」看盘）。
 */
@Slf4j
@RestController
@RequestMapping("/api/market-quotes")
@RequiredArgsConstructor
public class MarketQuotesController {

    private final MarketQuotesService marketQuotesService;

    @GetMapping("/board")
    public Result<MarketQuotesBoardView> board() {
        try {
            return Result.ok(marketQuotesService.getBoard());
        } catch (RuntimeException e) {
            log.error("加载市场行情看板失败", e);
            return Result.error(500, "加载市场行情看板失败：" + e.getMessage());
        }
    }

    @GetMapping("/search")
    public Result<List<QuoteSearchHit>> search(
            @RequestParam(value = "q", required = false) String q,
            @RequestParam(value = "limit", defaultValue = "12") int limit) {
        try {
            return Result.ok(marketQuotesService.search(q, limit));
        } catch (RuntimeException e) {
            log.warn("市场行情代码检索失败 q={}: {}", q, e.getMessage());
            return Result.error(500, "搜索标的失败：" + e.getMessage());
        }
    }

    @GetMapping("/kline")
    public Result<GlobalBenchmarkKlineView> kline(
            @RequestParam("code") String code,
            @RequestParam(value = "range", defaultValue = "all") String range) {
        try {
            boolean isAdmin = SecurityUtils.isAdmin();
            return Result.ok(marketQuotesService.getKline(code, range, isAdmin));
        } catch (IllegalArgumentException e) {
            return Result.error(400, e.getMessage());
        } catch (RuntimeException e) {
            log.error("读取通用 K 线失败 code={}", code, e);
            return Result.error(500, "读取 K 线失败：" + e.getMessage());
        }
    }

    @GetMapping("/sectors/snapshot")
    public Result<SectorSnapshotView> sectorSnapshot(
            @RequestParam(value = "date", required = false) String date) {
        try {
            LocalDate parsed = parseOptionalDate(date);
            return Result.ok(marketQuotesService.getSectorSnapshot(parsed));
        } catch (IllegalArgumentException e) {
            return Result.error(400, e.getMessage());
        } catch (RuntimeException e) {
            log.error("加载市场行情板块分类快照失败 date={}", date, e);
            return Result.error(500, "加载板块分类行情失败：" + e.getMessage());
        }
    }

    @GetMapping("/sectors/rotation")
    public Result<SectorRotationView> sectorRotation(
            @RequestParam(value = "days", defaultValue = "20") int days,
            @RequestParam(value = "endDate", required = false) String endDate) {
        try {
            LocalDate parsedEnd = parseOptionalDate(endDate);
            return Result.ok(marketQuotesService.getSectorRotation(days, parsedEnd));
        } catch (IllegalArgumentException e) {
            return Result.error(400, e.getMessage());
        } catch (RuntimeException e) {
            log.error("加载市场行情板块轮动矩阵失败 days={} endDate={}", days, endDate, e);
            return Result.error(500, "加载板块轮动数据失败：" + e.getMessage());
        }
    }

    private static LocalDate parseOptionalDate(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("日期格式不正确（需 YYYY-MM-DD）：" + raw);
        }
    }

    @GetMapping("/kline/sync-status")
    public Result<MarketQuotesService.KlinePersistStatus> klineSyncStatus() {
        return Result.ok(marketQuotesService.getKlinePersistStatus());
    }

    @PostMapping("/kline/sync")
    public Result<MarketQuotesService.KlinePersistStatus> triggerKlineSync(
            @RequestParam(value = "full", defaultValue = "false") boolean full) {
        if (!SecurityUtils.isAdmin()) {
            return Result.error(403, "仅管理员可手动触发全市场日 K 持久化补齐");
        }
        return Result.ok(marketQuotesService.triggerAsyncKlineSync(full));
    }
}

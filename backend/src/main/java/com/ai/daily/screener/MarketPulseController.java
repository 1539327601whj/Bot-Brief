package com.ai.daily.screener;

import com.ai.daily.dto.Result;
import com.ai.daily.screener.GlobalBenchmarkKlineDTO.GlobalBenchmarkKlineView;
import com.ai.daily.screener.GlobalBenchmarkKlineDTO.SyncSummaryResponse;
import com.ai.daily.screener.MarketPulseDTO.ArchiveOutcome;
import com.ai.daily.screener.MarketPulseDTO.JournalAuditView;
import com.ai.daily.screener.MarketPulseDTO.PulseSnapshot;
import com.ai.daily.screener.MarketPulseDTO.RefreshRequest;
import com.ai.daily.screener.MarketPulseDTO.ReportPreviewView;
import com.ai.daily.screener.MarketPulseDTO.SignalTrackingDashboardView;
import com.ai.daily.screener.MarketWatchPushSettingsDTO.PushSettingsView;
import com.ai.daily.screener.MarketWatchPushSettingsDTO.UpdatePushSettingsRequest;
import com.ai.daily.screener.SectorMoneyFlowDTO.ArchiveResult;
import com.ai.daily.screener.SectorMoneyFlowDTO.SectorFlowSnapshot;
import com.ai.daily.screener.SectorMoneyFlowDTO.SectorHistoryView;
import com.ai.daily.security.IngestTokens;
import com.ai.daily.security.SecurityUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.lang.Nullable;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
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
public class MarketPulseController {

    private final MarketPulseService marketPulseService;
    private final GlobalBenchmarkKlineService globalBenchmarkKlineService;
    private final SectorMoneyFlowService sectorMoneyFlowService;
    @Nullable
    private final MarketWatchPushSettingsService pushSettingsService;

    @Autowired
    public MarketPulseController(
            MarketPulseService marketPulseService,
            GlobalBenchmarkKlineService globalBenchmarkKlineService,
            SectorMoneyFlowService sectorMoneyFlowService,
            @Nullable MarketWatchPushSettingsService pushSettingsService) {
        this.marketPulseService = marketPulseService;
        this.globalBenchmarkKlineService = globalBenchmarkKlineService;
        this.sectorMoneyFlowService = sectorMoneyFlowService;
        this.pushSettingsService = pushSettingsService;
    }

    MarketPulseController(
            MarketPulseService marketPulseService,
            GlobalBenchmarkKlineService globalBenchmarkKlineService,
            SectorMoneyFlowService sectorMoneyFlowService) {
        this(marketPulseService, globalBenchmarkKlineService, sectorMoneyFlowService, null);
    }

    MarketPulseController(
            MarketPulseService marketPulseService,
            GlobalBenchmarkKlineService globalBenchmarkKlineService) {
        this(marketPulseService, globalBenchmarkKlineService, null, null);
    }

    @Value("${report.ingest-token:}")
    private String ingestToken;

    @GetMapping
    public Result<PulseSnapshot> getPulse(@RequestParam(value = "codes", required = false) List<String> codes) {
        if (!SecurityUtils.canReadPublicDigest()) {
            log.warn("非授权账号尝试访问大盘与 ETF 消息面看板 user={}", SecurityUtils.currentUserId());
            return Result.error(403, "市场观察仅管理员和公开 Demo 可见");
        }
        try {
            boolean isAdmin = SecurityUtils.isAdmin();
            return Result.ok(marketPulseService.snapshot(
                    isAdmin ? codes : List.of(), false, isAdmin, !isAdmin));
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

    @GetMapping("/journal-audit")
    public Result<JournalAuditView> journalAudit() {
        if (!SecurityUtils.canReadPublicDigest()) {
            return Result.error(403, "历史回测账本自检仅管理员和公开 Demo 可见");
        }
        try {
            return Result.ok(marketPulseService.auditJournalReadOnly());
        } catch (RuntimeException e) {
            log.error("只读核查回测账本失败", e);
            return Result.error(500, "读取账本自检信息失败：" + e.getMessage());
        }
    }

    @GetMapping("/signal-tracking")
    public Result<SignalTrackingDashboardView> signalTracking(
            @RequestParam(value = "includeLegacy", defaultValue = "false") boolean includeLegacy) {
        if (!SecurityUtils.canReadPublicDigest()) {
            return Result.error(403, "信号多周期跟踪复盘看板仅管理员和公开 Demo 可见");
        }
        try {
            boolean demoReadOnly = !SecurityUtils.isAdmin();
            return Result.ok(marketPulseService.signalTrackingDashboard(includeLegacy, demoReadOnly));
        } catch (RuntimeException e) {
            log.error("读取信号多周期跟踪复盘看板失败", e);
            return Result.error(500, "读取信号多周期跟踪复盘失败：" + e.getMessage());
        }
    }

    @GetMapping("/preview-report")
    public Result<ReportPreviewView> previewReport(
            @RequestParam(value = "codes", required = false) List<String> codes) {
        if (!SecurityUtils.isAdmin()) {
            return Result.error(403, "仅管理员可预览参考日报");
        }
        try {
            return Result.ok(marketPulseService.previewDailyReport(codes));
        } catch (MarketDataException.MarketDataRateLimitedException e) {
            return Result.error(429, e.getMessage());
        } catch (RuntimeException e) {
            log.error("生成参考日报预览失败", e);
            return Result.error(500, "生成参考日报预览失败：" + e.getMessage());
        }
    }

    @PostMapping("/archive")
    public Result<Map<String, Object>> archiveToday() {
        if (!SecurityUtils.isAdmin()) {
            return Result.error(403, "仅管理员可手动生成消息面日报归档");
        }
        try {
            ArchiveOutcome outcome = marketPulseService.archiveDailyReportWithOutcome("manual-admin");
            return Result.ok(toArchiveBody(outcome, false));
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
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Shanghai"));
        if (!ChinaTradingCalendar.isTradingDay(today)) {
            String reason = ChinaTradingCalendar.nonTradingReason(today);
            ArchiveOutcome skippedOutcome = new ArchiveOutcome(
                    false, MarketPulseDTO.ARCHIVE_NON_TRADING_DAY, MarketPulseService.EDITION_MARKET_PULSE,
                    today.toString(), false, 0,
                    "休市日跳过归档（" + reason + "）");
            Map<String, Object> body = toArchiveBody(skippedOutcome, true);
            body.put("reason", reason);
            return Result.ok(body);
        }
        try {
            String effectiveRun = (runId == null || runId.isBlank()) ? ("poller-" + today) : runId;
            ArchiveOutcome outcome = marketPulseService.archiveDailyReportWithOutcome(effectiveRun);
            return Result.ok(toArchiveBody(outcome, false));
        } catch (RuntimeException e) {
            log.error("定时归档消息面日报失败", e);
            return Result.error(500, "定时归档失败：" + e.getMessage());
        }
    }

    private static Map<String, Object> toArchiveBody(ArchiveOutcome outcome, boolean skipped) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (outcome == null) {
            body.put("saved", false);
            body.put("status", MarketPulseDTO.ARCHIVE_FAILED);
            body.put("edition", MarketPulseService.EDITION_MARKET_PULSE);
            body.put("journalRecorded", false);
            body.put("journalCount", 0);
            body.put("message", "归档未返回有效结果");
            return body;
        }
        body.put("saved", outcome.saved());
        body.put("status", outcome.status());
        body.put("edition", outcome.edition());
        body.put("reportDate", outcome.reportDate());
        body.put("journalRecorded", outcome.journalRecorded());
        body.put("journalCount", outcome.journalCount());
        body.put("message", outcome.message());
        if (skipped) {
            body.put("skipped", true);
        }
        return body;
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

    @GetMapping("/sector-flow")
    public Result<SectorFlowSnapshot> getSectorMoneyFlow(
            @RequestParam(value = "date", required = false) String date,
            @RequestParam(value = "refresh", defaultValue = "false") boolean refresh) {
        if (!SecurityUtils.canReadPublicDigest()) {
            return Result.error(403, "行业板块资金流向仅管理员和公开 Demo 可见");
        }
        if (sectorMoneyFlowService == null) {
            return Result.error(503, "板块资金流向服务暂不可用");
        }
        LocalDate requestedDate = null;
        if (date != null && !date.isBlank()) {
            try {
                requestedDate = LocalDate.parse(date.trim());
            } catch (DateTimeParseException e) {
                return Result.error(400, "日期格式须为 yyyy-MM-dd");
            }
        }
        try {
            boolean forceRefresh = refresh && SecurityUtils.isAdmin();
            return Result.ok(sectorMoneyFlowService.getSnapshot(requestedDate, forceRefresh));
        } catch (IllegalArgumentException e) {
            return Result.error(400, e.getMessage());
        } catch (MarketDataException.MarketDataRateLimitedException e) {
            log.warn("板块资金流向读取被限流：{}", e.getMessage());
            return Result.error(429, e.getMessage());
        } catch (RuntimeException e) {
            log.error("读取行业板块资金流向失败 date={}", date, e);
            return Result.error(500, "读取行业板块资金流向失败：" + e.getMessage());
        }
    }

    @GetMapping("/sector-flow/history")
    public Result<SectorHistoryView> getSectorMoneyFlowHistory(
            @RequestParam("sectorCode") String sectorCode,
            @RequestParam(value = "days", defaultValue = "30") int days) {
        if (!SecurityUtils.canReadPublicDigest()) {
            return Result.error(403, "行业板块资金流向历史仅管理员和公开 Demo 可见");
        }
        if (sectorMoneyFlowService == null) {
            return Result.error(503, "板块资金流向服务暂不可用");
        }
        try {
            return Result.ok(sectorMoneyFlowService.getSectorHistory(sectorCode, days));
        } catch (IllegalArgumentException e) {
            return Result.error(400, e.getMessage());
        } catch (RuntimeException e) {
            log.error("读取单板块资金流向历史失败 sectorCode={}", sectorCode, e);
            return Result.error(500, "读取板块历史资金流失败：" + e.getMessage());
        }
    }

    @PostMapping("/sector-flow/archive")
    public Result<ArchiveResult> archiveSectorMoneyFlow() {
        if (!SecurityUtils.isAdmin()) {
            return Result.error(403, "仅管理员可手动执行板块资金流向收盘归档");
        }
        if (sectorMoneyFlowService == null) {
            return Result.error(503, "板块资金流向服务暂不可用");
        }
        try {
            return Result.ok(sectorMoneyFlowService.archiveCurrentSnapshot("manual-admin"));
        } catch (MarketDataException.MarketDataRateLimitedException e) {
            return Result.error(429, e.getMessage());
        } catch (RuntimeException e) {
            log.error("手动归档板块资金流向失败", e);
            return Result.error(500, "收盘归档失败：" + e.getMessage());
        }
    }

    @GetMapping("/push-settings")
    public Result<PushSettingsView> getPushSettings() {
        Long uid = SecurityUtils.currentUserId();
        if (uid == null) {
            return Result.error(401, "请先登录后查看推送开关");
        }
        if (pushSettingsService == null) {
            return Result.error(503, "推送开关服务暂不可用");
        }
        try {
            // 公开 Demo 只读，正式注册用户与管理员均可查看与管理本人的盘前/盘中推送开关
            boolean readOnly = SecurityUtils.isDemo() && !SecurityUtils.isAdmin();
            return Result.ok(pushSettingsService.getForUser(uid, readOnly));
        } catch (RuntimeException e) {
            log.error("读取市场观察推送开关失败", e);
            return Result.error(500, "读取推送开关失败：" + e.getMessage());
        }
    }

    @PutMapping("/push-settings")
    public Result<PushSettingsView> updatePushSettings(@RequestBody(required = false) UpdatePushSettingsRequest req) {
        Long uid = SecurityUtils.currentUserId();
        if (uid == null) {
            return Result.error(401, "请先登录后修改推送开关");
        }
        if (SecurityUtils.isDemo() && !SecurityUtils.isAdmin()) {
            return Result.error(403, "公开 Demo 账户为只读体验模式，不可修改推送开关");
        }
        if (pushSettingsService == null) {
            return Result.error(503, "推送开关服务暂不可用");
        }
        try {
            return Result.ok(pushSettingsService.updateForUser(uid, req));
        } catch (IllegalArgumentException e) {
            return Result.error(400, e.getMessage());
        } catch (RuntimeException e) {
            log.error("保存市场观察推送开关失败", e);
            return Result.error(500, "保存推送开关失败：" + e.getMessage());
        }
    }
}

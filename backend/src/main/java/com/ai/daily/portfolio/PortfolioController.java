package com.ai.daily.portfolio;

import com.ai.daily.dto.Result;
import com.ai.daily.portfolio.PortfolioAnalyticsDTO.CreatePriceAlertRequest;
import com.ai.daily.portfolio.PortfolioAnalyticsDTO.PortfolioAnalyticsView;
import com.ai.daily.portfolio.PortfolioAnalyticsDTO.PriceAlertView;
import com.ai.daily.portfolio.PortfolioAnalyticsDTO.WeeklyReviewView;
import com.ai.daily.portfolio.PortfolioAnalyticsDTO.WhatIfComparisonView;
import com.ai.daily.portfolio.PortfolioAnalyticsDTO.WhatIfRequest;
import com.ai.daily.portfolio.PortfolioBriefingDTO.BriefingReportView;
import com.ai.daily.portfolio.PortfolioDTO.AccountSettingsView;
import com.ai.daily.portfolio.PortfolioDTO.BackfillHistoryResponse;
import com.ai.daily.portfolio.PortfolioDTO.ImportConfirmRequest;
import com.ai.daily.portfolio.PortfolioDTO.ImportConfirmResponse;
import com.ai.daily.portfolio.PortfolioDTO.ImportPreviewResponse;
import com.ai.daily.portfolio.PortfolioDTO.ImportTextRequest;
import com.ai.daily.portfolio.PortfolioDTO.PortfolioAiDiagnosisResponse;
import com.ai.daily.portfolio.PortfolioDTO.PortfolioOverviewView;
import com.ai.daily.portfolio.PortfolioDTO.PushReportResponse;
import com.ai.daily.portfolio.PortfolioDTO.ReclassifyResponse;
import com.ai.daily.portfolio.PortfolioDTO.SyncLogView;
import com.ai.daily.portfolio.PortfolioDTO.UpdateSettingsRequest;
import com.ai.daily.portfolio.PortfolioDTO.UpsertHoldingRequest;
import com.ai.daily.portfolio.CninfoAnnouncementService.AnnouncementRadarResponse;
import com.ai.daily.portfolio.PortfolioDisciplineService.CreateCashflowRequest;
import com.ai.daily.portfolio.PortfolioDisciplineService.DisciplineDashboardView;
import com.ai.daily.portfolio.PortfolioDisciplineService.UpsertHoldingPlanRequest;
import com.ai.daily.portfolio.PortfolioLookthroughService.LookthroughResponse;
import com.ai.daily.portfolio.WatchlistService.UpsertWatchlistRequest;
import com.ai.daily.portfolio.WatchlistService.WatchlistItemView;
import com.ai.daily.security.SecurityUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;

/**
 * 「我的持仓监控中心（/portfolio）」REST 控制器（ADR-024）。
 *
 * <h2>权限边界</h2>
 * <ul>
 *   <li>{@code GET /overview}、{@code GET /sample-csv}：已登录用户可见；公开 Demo 返回纯内存静态只读示例，不读写数据库。</li>
 *   <li>所有写操作、同花顺导入与推送触发：仅正式注册账户（含管理员）可操作自己的个人持仓；公开 Demo 返回 403 中文提示。</li>
 * </ul>
 */
@Slf4j
@RestController
@RequestMapping("/api/portfolio")
@RequiredArgsConstructor
public class PortfolioController {

    private static final long MAX_FILE_BYTES = 5 * 1024 * 1024;
    private static final long MAX_IMAGE_BYTES = 8 * 1024 * 1024;

    private final PortfolioService portfolioService;
    private final PortfolioBriefingService briefingService;
    private final PortfolioAnalyticsService analyticsService;
    private final PortfolioWeeklyReviewService weeklyReviewService;
    private final PortfolioLookthroughService lookthroughService;
    private final WatchlistService watchlistService;
    private final CninfoAnnouncementService cninfoAnnouncementService;
    private final PortfolioDisciplineService disciplineService;

    @GetMapping("/overview")
    public Result<PortfolioOverviewView> overview() {
        try {
            if (SecurityUtils.isDemo() && !SecurityUtils.isAdmin()) {
                return Result.ok(portfolioService.demoOverview());
            }
            Long userId = SecurityUtils.requireUserId();
            return Result.ok(portfolioService.overview(userId));
        } catch (RuntimeException e) {
            log.error("加载个人持仓总览失败", e);
            return Result.error(500, "加载个人持仓总览失败：" + e.getMessage());
        }
    }

    @GetMapping("/sync-logs")
    public Result<List<SyncLogView>> syncLogs(@RequestParam(name = "limit", defaultValue = "20") int limit) {
        if (SecurityUtils.isDemo() && !SecurityUtils.isAdmin()) {
            return Result.ok(portfolioService.demoOverview().syncLogs());
        }
        return Result.ok(portfolioService.listSyncLogs(SecurityUtils.requireUserId(), limit));
    }

    @GetMapping("/sample-csv")
    public ResponseEntity<byte[]> sampleCsv() {
        byte[] body = TonghuashunHoldingsParser.sampleCsv().getBytes(StandardCharsets.UTF_8);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"tonghuashun-portfolio-template.csv\"")
                .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .body(body);
    }

    @PutMapping("/settings")
    public Result<AccountSettingsView> updateSettings(@RequestBody UpdateSettingsRequest request) {
        if (isReadOnlyDemo()) {
            return Result.error(403, "公开演示账号为只读模式，请使用正式账号登录后保存您的持仓监控设置");
        }
        try {
            return Result.ok(portfolioService.updateSettings(SecurityUtils.requireUserId(), request));
        } catch (IllegalArgumentException e) {
            return Result.error(400, e.getMessage());
        } catch (RuntimeException e) {
            log.error("更新持仓监控设置失败", e);
            return Result.error(500, "更新持仓监控设置失败：" + e.getMessage());
        }
    }

    @PostMapping("/holdings")
    public Result<PortfolioOverviewView> upsertHolding(@RequestBody UpsertHoldingRequest request) {
        if (isReadOnlyDemo()) {
            return Result.error(403, "公开演示账号为只读模式，请登录后录入个人持仓");
        }
        try {
            Long userId = SecurityUtils.requireUserId();
            portfolioService.upsertHolding(userId, request);
            return Result.ok(portfolioService.overview(userId));
        } catch (IllegalArgumentException e) {
            return Result.error(400, e.getMessage());
        } catch (RuntimeException e) {
            log.error("保存持仓记录失败", e);
            return Result.error(500, "保存持仓失败：" + e.getMessage());
        }
    }

    @DeleteMapping("/holdings/{rawCode}")
    public Result<PortfolioOverviewView> deleteHolding(@PathVariable("rawCode") String rawCode) {
        if (isReadOnlyDemo()) {
            return Result.error(403, "公开演示账号为只读模式，不可删除示例持仓");
        }
        try {
            Long userId = SecurityUtils.requireUserId();
            portfolioService.deleteHolding(userId, rawCode);
            return Result.ok(portfolioService.overview(userId));
        } catch (IllegalArgumentException e) {
            return Result.error(400, e.getMessage());
        } catch (RuntimeException e) {
            log.error("删除持仓记录失败", e);
            return Result.error(500, "删除持仓失败：" + e.getMessage());
        }
    }

    @PostMapping(value = "/import/file", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Result<ImportPreviewResponse> previewFile(@RequestParam("file") MultipartFile file) {
        if (isReadOnlyDemo()) {
            return Result.error(403, "公开演示账号不支持导入持仓文件，请使用正式账号登录");
        }
        if (file == null || file.isEmpty()) {
            return Result.error(400, "请选择同花顺导出的 CSV / XLS / XLSX / TXT 文件");
        }
        if (file.getSize() > MAX_FILE_BYTES) {
            return Result.error(400, "导入文件大小不能超过 5MB");
        }
        try {
            return Result.ok(portfolioService.previewImportFile(file.getBytes(), file.getOriginalFilename()));
        } catch (IllegalArgumentException e) {
            return Result.error(400, e.getMessage());
        } catch (Exception e) {
            log.warn("解析同花顺持仓文件失败: {}", e.getMessage());
            return Result.error(400, "解析持仓文件失败：" + e.getMessage());
        }
    }

    @PostMapping("/import/text")
    public Result<ImportPreviewResponse> previewText(@RequestBody ImportTextRequest request) {
        if (isReadOnlyDemo()) {
            return Result.error(403, "公开演示账号不支持导入持仓文本，请使用正式账号登录");
        }
        try {
            String text = request == null ? "" : request.text();
            String source = request == null ? "THS_TEXT" : request.source();
            return Result.ok(portfolioService.previewImportText(text, source));
        } catch (IllegalArgumentException e) {
            return Result.error(400, e.getMessage());
        } catch (RuntimeException e) {
            log.warn("解析同花顺持仓文本失败: {}", e.getMessage());
            return Result.error(400, "解析持仓文本失败：" + e.getMessage());
        }
    }

    @PostMapping(value = "/import/screenshot", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Result<ImportPreviewResponse> previewScreenshot(@RequestParam("file") MultipartFile file) {
        if (isReadOnlyDemo()) {
            return Result.error(403, "公开演示账号不支持截图识图导入，请使用正式账号登录");
        }
        if (file == null || file.isEmpty()) {
            return Result.error(400, "请上传手机同花顺持仓截图");
        }
        if (file.getSize() > MAX_IMAGE_BYTES) {
            return Result.error(400, "持仓截图大小不能超过 8MB");
        }
        try {
            return Result.ok(portfolioService.previewImportScreenshot(
                    file.getBytes(), file.getContentType(), file.getOriginalFilename()));
        } catch (IllegalArgumentException e) {
            return Result.error(400, e.getMessage());
        } catch (IllegalStateException e) {
            return Result.error(422, e.getMessage());
        } catch (Exception e) {
            log.warn("识别持仓截图失败: {}", e.getMessage());
            return Result.error(500, "识别持仓截图失败：" + e.getMessage());
        }
    }

    @PostMapping("/import/confirm")
    public Result<ImportConfirmResponse> confirmImport(@RequestBody ImportConfirmRequest request) {
        if (isReadOnlyDemo()) {
            return Result.error(403, "公开演示账号为只读模式，不可写入云端持仓");
        }
        try {
            return Result.ok(portfolioService.confirmImport(SecurityUtils.requireUserId(), request));
        } catch (IllegalArgumentException e) {
            return Result.error(400, e.getMessage());
        } catch (RuntimeException e) {
            log.error("确认导入持仓失败", e);
            return Result.error(500, "确认导入失败：" + e.getMessage());
        }
    }

    @PostMapping("/push-now")
    public Result<PushReportResponse> pushNow() {
        if (isReadOnlyDemo()) {
            return Result.error(403, "公开演示账号不支持触发消息推送");
        }
        try {
            return Result.ok(portfolioService.pushHealthReportNow(SecurityUtils.requireUserId()));
        } catch (IllegalArgumentException e) {
            return Result.error(400, e.getMessage());
        } catch (RuntimeException e) {
            log.error("手动发送持仓体检报告失败", e);
            return Result.error(500, "发送持仓体检报告失败：" + e.getMessage());
        }
    }

    @PostMapping("/reclassify")
    public Result<ReclassifyResponse> reclassify() {
        if (isReadOnlyDemo()) {
            return Result.error(403, "公开演示账号不可修改持仓分类");
        }
        try {
            return Result.ok(portfolioService.reclassifyHoldings(SecurityUtils.requireUserId()));
        } catch (RuntimeException e) {
            log.error("智能校准持仓分类失败", e);
            return Result.error(500, "智能校准持仓分类失败：" + e.getMessage());
        }
    }

    @PostMapping("/backfill-history")
    public Result<BackfillHistoryResponse> backfillHistory() {
        if (isReadOnlyDemo()) {
            return Result.error(403, "公开演示账号不可触发外部历史行情补齐");
        }
        try {
            return Result.ok(portfolioService.backfillMissingHistory(SecurityUtils.requireUserId()));
        } catch (RuntimeException e) {
            log.error("一键补齐持仓历史数据失败", e);
            return Result.error(500, "补齐持仓历史数据失败：" + e.getMessage());
        }
    }

    @PostMapping("/ai-diagnosis")
    public Result<PortfolioAiDiagnosisResponse> aiDiagnosis() {
        try {
            boolean demo = isReadOnlyDemo();
            Long userId = demo ? 0L : SecurityUtils.requireUserId();
            return Result.ok(portfolioService.deepAiDiagnosis(userId, demo));
        } catch (IllegalArgumentException e) {
            return Result.error(400, e.getMessage());
        } catch (RuntimeException e) {
            log.error("执行持仓深度诊断失败", e);
            return Result.error(500, "执行持仓深度诊断失败：" + e.getMessage());
        }
    }

    @GetMapping("/briefing")
    public Result<BriefingReportView> getBriefing(
            @RequestParam(name = "sessionType", required = false) String sessionType,
            @RequestParam(name = "date", required = false) String date) {
        try {
            boolean demo = isReadOnlyDemo();
            Long userId = demo ? 0L : SecurityUtils.requireUserId();
            LocalDate parsedDate = (date == null || date.isBlank()) ? null : LocalDate.parse(date.trim());
            return Result.ok(briefingService.getPersisted(userId, sessionType, parsedDate, demo));
        } catch (IllegalArgumentException e) {
            return Result.error(400, e.getMessage());
        } catch (RuntimeException e) {
            log.error("读取持仓时段研判失败", e);
            return Result.error(500, "读取持仓时段研判失败：" + e.getMessage());
        }
    }

    @PostMapping("/briefing/generate")
    public Result<BriefingReportView> generateBriefing(
            @RequestParam(name = "sessionType", required = false) String sessionType,
            @RequestParam(name = "date", required = false) String date) {
        try {
            boolean demo = isReadOnlyDemo();
            Long userId = demo ? 0L : SecurityUtils.requireUserId();
            LocalDate parsedDate = (date == null || date.isBlank()) ? null : LocalDate.parse(date.trim());
            return Result.ok(briefingService.generate(userId, sessionType, parsedDate, demo));
        } catch (IllegalArgumentException e) {
            return Result.error(400, e.getMessage());
        } catch (RuntimeException e) {
            log.error("生成持仓时段研判失败", e);
            return Result.error(500, "生成持仓时段研判失败：" + e.getMessage());
        }
    }

    @PostMapping("/briefing/push")
    public Result<PushReportResponse> pushBriefing(
            @RequestParam(name = "sessionType", required = false) String sessionType,
            @RequestParam(name = "date", required = false) String date) {
        if (isReadOnlyDemo()) {
            return Result.error(403, "公开演示账号不支持推送研判报告");
        }
        try {
            LocalDate parsedDate = (date == null || date.isBlank()) ? null : LocalDate.parse(date.trim());
            return Result.ok(briefingService.pushBriefingNow(SecurityUtils.requireUserId(), sessionType, parsedDate));
        } catch (IllegalArgumentException e) {
            return Result.error(400, e.getMessage());
        } catch (RuntimeException e) {
            log.error("推送持仓时段研判失败", e);
            return Result.error(500, "推送持仓时段研判失败：" + e.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // 实盘复盘分析（净值曲线对比沪深300）、自动流水、条件预警闹钟与调仓沙盘（ADR-028）
    // ------------------------------------------------------------------

    @GetMapping("/analytics")
    public Result<PortfolioAnalyticsView> getAnalytics(
            @RequestParam(name = "days", defaultValue = "90") int days) {
        try {
            boolean demo = isReadOnlyDemo();
            Long userId = demo ? 0L : SecurityUtils.requireUserId();
            return Result.ok(analyticsService.getAnalytics(userId, demo, days));
        } catch (RuntimeException e) {
            log.error("加载实盘复盘分析失败", e);
            return Result.error(500, "加载实盘复盘分析失败：" + e.getMessage());
        }
    }

    @PostMapping("/alerts")
    public Result<List<PriceAlertView>> createAlert(@RequestBody CreatePriceAlertRequest req) {
        if (isReadOnlyDemo()) {
            return Result.error(403, "公开演示账号不支持创建条件预警闹钟");
        }
        try {
            return Result.ok(analyticsService.createAlert(SecurityUtils.requireUserId(), req));
        } catch (IllegalArgumentException e) {
            return Result.error(400, e.getMessage());
        } catch (RuntimeException e) {
            log.error("创建单标的条件预警失败", e);
            return Result.error(500, "创建预警失败：" + e.getMessage());
        }
    }

    @PutMapping("/alerts/{id}/toggle")
    public Result<String> toggleAlert(@PathVariable("id") Long id, @RequestParam("enabled") boolean enabled) {
        if (isReadOnlyDemo()) {
            return Result.error(403, "公开演示账号不支持修改预警状态");
        }
        analyticsService.toggleAlert(SecurityUtils.requireUserId(), id, enabled);
        return Result.ok("已更新预警开关");
    }

    @DeleteMapping("/alerts/{id}")
    public Result<String> deleteAlert(@PathVariable("id") Long id) {
        if (isReadOnlyDemo()) {
            return Result.error(403, "公开演示账号不支持删除预警");
        }
        analyticsService.deleteAlert(SecurityUtils.requireUserId(), id);
        return Result.ok("已删除预警");
    }

    @DeleteMapping("/trade-logs/{id}")
    public Result<Integer> deleteTradeLog(@PathVariable("id") Long id) {
        if (isReadOnlyDemo()) {
            return Result.error(403, "公开演示账号不支持删除自动交易流水");
        }
        try {
            return Result.ok(analyticsService.deleteTradeLog(SecurityUtils.requireUserId(), id));
        } catch (IllegalArgumentException e) {
            return Result.error(400, e.getMessage());
        } catch (RuntimeException e) {
            log.error("删除单条交易流水失败 id={}", id, e);
            return Result.error(500, "删除交易流水失败：" + e.getMessage());
        }
    }

    @DeleteMapping("/trade-logs")
    public Result<Integer> deleteTradeLogs(
            @RequestParam(name = "ids", required = false) List<Long> ids,
            @RequestParam(name = "date", required = false) String date,
            @RequestParam(name = "clearAll", defaultValue = "false") boolean clearAll) {
        if (isReadOnlyDemo()) {
            return Result.error(403, "公开演示账号不支持清理自动交易流水");
        }
        try {
            LocalDate parsedDate = (date == null || date.isBlank()) ? null : LocalDate.parse(date.trim());
            return Result.ok(analyticsService.deleteTradeLogs(
                    SecurityUtils.requireUserId(), ids, parsedDate, clearAll));
        } catch (IllegalArgumentException | java.time.format.DateTimeParseException e) {
            return Result.error(400, "清理交易流水参数无效：" + e.getMessage());
        } catch (RuntimeException e) {
            log.error("批量清理交易流水失败", e);
            return Result.error(500, "清理交易流水失败：" + e.getMessage());
        }
    }

    @PostMapping("/what-if")
    public Result<WhatIfComparisonView> simulateWhatIf(@RequestBody WhatIfRequest req) {
        try {
            boolean demo = isReadOnlyDemo();
            Long userId = demo ? 0L : SecurityUtils.requireUserId();
            return Result.ok(analyticsService.simulateWhatIf(userId, demo, req));
        } catch (IllegalArgumentException e) {
            return Result.error(400, e.getMessage());
        } catch (RuntimeException e) {
            log.error("调仓沙盘推演失败", e);
            return Result.error(500, "调仓沙盘推演失败：" + e.getMessage());
        }
    }

    @GetMapping("/weekly-review")
    public Result<WeeklyReviewView> weeklyReview(
            @RequestParam(name = "ai", defaultValue = "false") boolean ai) {
        try {
            boolean demo = isReadOnlyDemo();
            Long userId = demo ? 0L : SecurityUtils.requireUserId();
            return Result.ok(weeklyReviewService.generateWeeklyReview(userId, demo, ai));
        } catch (RuntimeException e) {
            log.error("生成个人实盘复盘周报失败", e);
            return Result.error(500, "生成实盘周报失败：" + e.getMessage());
        }
    }

    @PostMapping("/weekly-review/push")
    public Result<PushReportResponse> pushWeeklyReview() {
        if (isReadOnlyDemo()) {
            return Result.error(403, "公开演示账号不支持推送周报");
        }
        try {
            return Result.ok(weeklyReviewService.pushWeeklyReviewNow(SecurityUtils.requireUserId()));
        } catch (IllegalArgumentException e) {
            return Result.error(400, e.getMessage());
        } catch (RuntimeException e) {
            log.error("推送个人实盘复盘周报失败", e);
            return Result.error(500, "推送实盘周报失败：" + e.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // ETF 底层重仓股穿透、云端自选观察池与巨潮官方公告防雷雷达（ADR-034）
    // ------------------------------------------------------------------

    @GetMapping("/lookthrough")
    public Result<LookthroughResponse> lookthrough() {
        try {
            boolean demo = isReadOnlyDemo();
            Long userId = demo ? 0L : SecurityUtils.requireUserId();
            return Result.ok(lookthroughService.analyze(userId, demo));
        } catch (RuntimeException e) {
            log.error("持仓底层重仓股穿透分析失败", e);
            return Result.error(500, "底层重仓股穿透失败：" + e.getMessage());
        }
    }

    @GetMapping("/watchlist")
    public Result<List<WatchlistItemView>> listWatchlist() {
        try {
            boolean demo = isReadOnlyDemo();
            Long userId = demo ? 0L : SecurityUtils.requireUserId();
            return Result.ok(watchlistService.listWithLiveQuotes(userId, demo));
        } catch (RuntimeException e) {
            log.error("读取云端自选观察池失败", e);
            return Result.error(500, "读取自选观察池失败：" + e.getMessage());
        }
    }

    @PostMapping("/watchlist")
    public Result<List<WatchlistItemView>> upsertWatchlist(@RequestBody UpsertWatchlistRequest req) {
        if (isReadOnlyDemo()) {
            return Result.error(403, "公开演示账号不支持编辑云端自选观察池");
        }
        try {
            return Result.ok(watchlistService.upsert(SecurityUtils.requireUserId(), req));
        } catch (IllegalArgumentException e) {
            return Result.error(400, e.getMessage());
        } catch (RuntimeException e) {
            log.error("保存云端自选标的失败", e);
            return Result.error(500, "保存自选失败：" + e.getMessage());
        }
    }

    @PostMapping("/watchlist/batch")
    public Result<List<WatchlistItemView>> batchSyncWatchlist(@RequestBody List<UpsertWatchlistRequest> items) {
        if (isReadOnlyDemo()) {
            return Result.error(403, "公开演示账号不支持批量同步自选观察池");
        }
        try {
            return Result.ok(watchlistService.batchSync(SecurityUtils.requireUserId(), items));
        } catch (RuntimeException e) {
            log.error("批量同步云端自选池失败", e);
            return Result.error(500, "同步自选池失败：" + e.getMessage());
        }
    }

    @DeleteMapping("/watchlist/{rawCode}")
    public Result<List<WatchlistItemView>> deleteWatchlist(@PathVariable("rawCode") String rawCode) {
        if (isReadOnlyDemo()) {
            return Result.error(403, "公开演示账号不支持删除自选标的");
        }
        return Result.ok(watchlistService.delete(SecurityUtils.requireUserId(), rawCode));
    }

    @GetMapping("/announcements")
    public Result<AnnouncementRadarResponse> announcements(
            @RequestParam(name = "days", defaultValue = "30") int days,
            @RequestParam(name = "refresh", defaultValue = "false") boolean refresh) {
        try {
            boolean demo = isReadOnlyDemo();
            Long userId = demo ? 0L : SecurityUtils.requireUserId();
            return Result.ok(cninfoAnnouncementService.getUserRadar(userId, demo, days, refresh && !demo));
        } catch (RuntimeException e) {
            log.error("加载巨潮官方公告防雷雷达失败", e);
            return Result.error(500, "加载官方公告失败：" + e.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // 交易纪律（买入逻辑/冷静期/补仓台阶）与银证出入金/分红/已实现盈亏账本（V33 / ADR-043）
    // ------------------------------------------------------------------

    @GetMapping("/discipline")
    public Result<DisciplineDashboardView> disciplineDashboard() {
        try {
            boolean demo = isReadOnlyDemo();
            Long userId = demo ? 0L : SecurityUtils.requireUserId();
            return Result.ok(disciplineService.getDashboard(userId, demo));
        } catch (RuntimeException e) {
            log.error("加载实盘交易纪律与账本失败", e);
            return Result.error(500, "加载交易纪律与账本失败：" + e.getMessage());
        }
    }

    @PutMapping("/discipline/plan")
    public Result<DisciplineDashboardView> upsertDisciplinePlan(@RequestBody UpsertHoldingPlanRequest req) {
        if (isReadOnlyDemo()) {
            return Result.error(403, "公开演示账号不支持编辑实盘交易纪律计划");
        }
        try {
            return Result.ok(disciplineService.upsertPlan(SecurityUtils.requireUserId(), req));
        } catch (IllegalArgumentException e) {
            return Result.error(400, e.getMessage());
        } catch (RuntimeException e) {
            log.error("保存实盘交易纪律计划失败", e);
            return Result.error(500, "保存交易纪律计划失败：" + e.getMessage());
        }
    }

    @PostMapping("/discipline/cashflow")
    public Result<DisciplineDashboardView> addCashflowLedger(@RequestBody CreateCashflowRequest req) {
        if (isReadOnlyDemo()) {
            return Result.error(403, "公开演示账号不支持登记实盘资金/分红账本");
        }
        try {
            return Result.ok(disciplineService.addCashflow(SecurityUtils.requireUserId(), req));
        } catch (IllegalArgumentException e) {
            return Result.error(400, e.getMessage());
        } catch (RuntimeException e) {
            log.error("登记实盘资金/分红账本失败", e);
            return Result.error(500, "登记账本记录失败：" + e.getMessage());
        }
    }

    @DeleteMapping("/discipline/cashflow/{id}")
    public Result<DisciplineDashboardView> deleteCashflowLedger(@PathVariable("id") Long id) {
        if (isReadOnlyDemo()) {
            return Result.error(403, "公开演示账号不支持删除实盘资金/分红账本");
        }
        try {
            return Result.ok(disciplineService.deleteCashflow(SecurityUtils.requireUserId(), id));
        } catch (IllegalArgumentException e) {
            return Result.error(400, e.getMessage());
        } catch (RuntimeException e) {
            log.error("删除实盘账本记录失败 id={}", id, e);
            return Result.error(500, "删除账本记录失败：" + e.getMessage());
        }
    }

    private static boolean isReadOnlyDemo() {
        return SecurityUtils.isDemo() && !SecurityUtils.isAdmin();
    }
}

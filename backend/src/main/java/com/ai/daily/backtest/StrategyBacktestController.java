package com.ai.daily.backtest;

import com.ai.daily.backtest.StrategyBacktestDTO.AiGenerateRequest;
import com.ai.daily.backtest.StrategyBacktestDTO.AiGenerateResponse;
import com.ai.daily.backtest.StrategyBacktestDTO.BootstrapView;
import com.ai.daily.backtest.StrategyBacktestDTO.PaperTradingStateView;
import com.ai.daily.backtest.StrategyBacktestDTO.PortfolioEtfItem;
import com.ai.daily.backtest.StrategyBacktestDTO.RunBacktestRequest;
import com.ai.daily.backtest.StrategyBacktestDTO.RunDetail;
import com.ai.daily.backtest.StrategyBacktestDTO.RunSummary;
import com.ai.daily.backtest.StrategyBacktestDTO.SaveStrategyRequest;
import com.ai.daily.backtest.StrategyBacktestDTO.StrategyDetail;
import com.ai.daily.backtest.StrategyBacktestDTO.StrategySummary;
import com.ai.daily.backtest.StrategyBacktestDTO.ValidateRequest;
import com.ai.daily.backtest.StrategyBacktestDTO.ValidateResult;
import com.ai.daily.dto.Result;
import com.ai.daily.screener.MarketDataException;
import com.ai.daily.security.SecurityUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 「策略回测实验室（/strategy-lab）」REST 控制器。
 *
 * <h2>权限边界</h2>
 * <ul>
 *   <li>{@code GET /bootstrap}、{@code GET /strategies}、{@code GET /runs}：管理员与公开 Demo 可见
 *       （公开 Demo 返回静态只读示例，不触发任何代码执行、不读写用户策略表）。</li>
 *   <li>{@code POST /validate}、{@code POST /run}、{@code POST /strategies}、
 *       {@code DELETE /strategies/{id}}、{@code POST /ai-generate}：<b>仅管理员（ADMIN）可调用</b>。</li>
 * </ul>
 */
@Slf4j
@RestController
@RequestMapping("/api/strategy-backtest")
@RequiredArgsConstructor
public class StrategyBacktestController {

    private final StrategyBacktestService backtestService;
    private final PaperTradingService paperTradingService;

    @GetMapping("/bootstrap")
    public Result<BootstrapView> bootstrap() {
        if (!SecurityUtils.canReadPublicDigest()) {
            return Result.error(403, "策略回测实验室仅管理员与公开演示账号可见");
        }
        try {
            return Result.ok(backtestService.bootstrap(SecurityUtils.isAdmin(), SecurityUtils.isDemo()));
        } catch (RuntimeException e) {
            log.error("加载策略回测初始化信息失败", e);
            return Result.error(500, "加载策略回测初始化数据失败：" + e.getMessage());
        }
    }

    @PostMapping("/validate")
    public Result<ValidateResult> validate(@RequestBody ValidateRequest request) {
        if (!SecurityUtils.isAdmin()) {
            return Result.error(403, "自定义 Python 策略代码校验与执行仅管理员可用（公开演示账号为只读模式）");
        }
        try {
            String code = request == null ? "" : request.code();
            return Result.ok(backtestService.validateCode(code));
        } catch (RuntimeException e) {
            log.warn("策略代码静态校验异常: {}", e.getMessage());
            return Result.error(400, e.getMessage());
        }
    }

    @PostMapping("/run")
    public Result<RunDetail> run(@RequestBody RunBacktestRequest request) {
        if (!SecurityUtils.isAdmin()) {
            return Result.error(403, "执行自定义 Python 策略回测仅对管理员开放（公开演示模式仅展示预置示例）");
        }
        try {
            Long userId = SecurityUtils.requireUserId();
            return Result.ok(backtestService.runBacktest(userId, request));
        } catch (MarketDataException.MarketDataRateLimitedException e) {
            log.warn("策略回测拉取 ETF 日线遇到限流: {}", e.getMessage());
            return Result.error(429, e.getMessage());
        } catch (IllegalArgumentException e) {
            return Result.error(400, e.getMessage());
        } catch (RuntimeException e) {
            log.error("执行 ETF 策略回测失败", e);
            return Result.error(500, "策略回测执行失败：" + e.getMessage());
        }
    }

    @GetMapping("/strategies")
    public Result<List<StrategySummary>> listStrategies() {
        if (!SecurityUtils.canReadPublicDigest()) {
            return Result.error(403, "无权访问策略列表");
        }
        if (SecurityUtils.isDemo() && !SecurityUtils.isAdmin()) {
            return Result.ok(List.of());
        }
        return Result.ok(backtestService.listStrategies(SecurityUtils.requireUserId()));
    }

    @GetMapping("/strategies/{id}")
    public Result<StrategyDetail> getStrategy(@PathVariable("id") Long id) {
        if (!SecurityUtils.isAdmin()) {
            return Result.error(403, "仅管理员可读取已保存的自定义策略源码");
        }
        try {
            return Result.ok(backtestService.getStrategy(SecurityUtils.requireUserId(), id));
        } catch (IllegalArgumentException e) {
            return Result.error(404, e.getMessage());
        }
    }

    @PostMapping("/strategies")
    public Result<StrategyDetail> saveStrategy(@RequestBody SaveStrategyRequest request) {
        if (!SecurityUtils.isAdmin()) {
            return Result.error(403, "仅管理员可保存或修改自定义量化策略");
        }
        try {
            return Result.ok(backtestService.saveStrategy(SecurityUtils.requireUserId(), request));
        } catch (IllegalArgumentException e) {
            return Result.error(400, e.getMessage());
        } catch (RuntimeException e) {
            log.error("保存量化策略失败", e);
            return Result.error(500, "保存策略失败：" + e.getMessage());
        }
    }

    @DeleteMapping("/strategies/{id}")
    public Result<Map<String, Object>> deleteStrategy(@PathVariable("id") Long id) {
        if (!SecurityUtils.isAdmin()) {
            return Result.error(403, "仅管理员可删除量化策略");
        }
        try {
            backtestService.deleteStrategy(SecurityUtils.requireUserId(), id);
            return Result.ok(Map.of("deleted", true, "id", id));
        } catch (IllegalArgumentException e) {
            return Result.error(404, e.getMessage());
        }
    }

    @GetMapping("/runs")
    public Result<List<RunSummary>> listRuns(
            @RequestParam(value = "strategyId", required = false) Long strategyId,
            @RequestParam(value = "limit", defaultValue = "20") int limit) {
        if (!SecurityUtils.canReadPublicDigest()) {
            return Result.error(403, "无权访问回测记录");
        }
        if (SecurityUtils.isDemo() && !SecurityUtils.isAdmin()) {
            return Result.ok(List.of());
        }
        return Result.ok(backtestService.listRuns(SecurityUtils.requireUserId(), strategyId, limit));
    }

    @GetMapping("/runs/{id}")
    public Result<RunDetail> getRun(@PathVariable("id") Long id) {
        if (!SecurityUtils.isAdmin()) {
            return Result.error(403, "仅管理员可查看历史回测快照详情");
        }
        try {
            return Result.ok(backtestService.getRun(SecurityUtils.requireUserId(), id));
        } catch (IllegalArgumentException e) {
            return Result.error(404, e.getMessage());
        }
    }

    @PostMapping("/ai-generate")
    public Result<AiGenerateResponse> aiGenerate(@RequestBody AiGenerateRequest request) {
        if (!SecurityUtils.isAdmin()) {
            return Result.error(403, "AI 辅助生成策略代码仅对管理员开放");
        }
        try {
            return Result.ok(backtestService.generateCodeWithAi(request));
        } catch (IllegalArgumentException e) {
            return Result.error(400, e.getMessage());
        } catch (IllegalStateException e) {
            return Result.error(503, e.getMessage());
        } catch (RuntimeException e) {
            log.error("AI 生成回测策略代码异常", e);
            return Result.error(500, "AI 生成策略代码失败：" + e.getMessage());
        }
    }

    @GetMapping("/portfolio-etfs")
    public Result<List<PortfolioEtfItem>> listPortfolioEtfs() {
        if (!SecurityUtils.canReadPublicDigest()) {
            return Result.error(403, "无权访问持仓 ETF 列表");
        }
        if (SecurityUtils.isDemo() && !SecurityUtils.isAdmin()) {
            return Result.ok(List.of());
        }
        return Result.ok(paperTradingService.listUserPortfolioEtfs(SecurityUtils.requireUserId()));
    }

    @PutMapping("/strategies/{id}/paper-toggle")
    public Result<StrategyDetail> togglePaperTrading(
            @PathVariable("id") Long id,
            @RequestParam("enabled") boolean enabled) {
        if (!SecurityUtils.isAdmin()) {
            return Result.error(403, "仅管理员可切换策略模拟盘自动跟踪开关");
        }
        try {
            return Result.ok(paperTradingService.togglePaperTrading(SecurityUtils.requireUserId(), id, enabled));
        } catch (IllegalArgumentException e) {
            return Result.error(404, e.getMessage());
        }
    }

    @PostMapping("/strategies/{id}/paper-run")
    public Result<PaperTradingStateView> runPaperCheck(
            @PathVariable("id") Long id,
            @RequestParam(value = "push", defaultValue = "false") boolean push) {
        if (!SecurityUtils.isAdmin()) {
            return Result.error(403, "仅管理员可触发策略模拟盘信号核算");
        }
        try {
            return Result.ok(paperTradingService.runPaperCheck(SecurityUtils.requireUserId(), id, push));
        } catch (MarketDataException.MarketDataRateLimitedException e) {
            return Result.error(429, e.getMessage());
        } catch (IllegalArgumentException e) {
            return Result.error(404, e.getMessage());
        } catch (RuntimeException e) {
            log.error("运行模拟盘信号核算失败 id={}", id, e);
            return Result.error(500, "运行模拟盘信号核算失败：" + e.getMessage());
        }
    }

    @GetMapping("/strategies/{id}/paper-nav")
    public Result<PaperTradingService.PaperNavCurveView> getPaperNavCurve(
            @PathVariable("id") Long id,
            @RequestParam(value = "days", defaultValue = "120") int days) {
        if (!SecurityUtils.isAdmin()) {
            return Result.error(403, "仅管理员可查看模拟盘样本外跟踪净值曲线");
        }
        try {
            return Result.ok(paperTradingService.getPaperNavCurve(SecurityUtils.requireUserId(), id, days));
        } catch (IllegalArgumentException e) {
            return Result.error(404, e.getMessage());
        }
    }
}

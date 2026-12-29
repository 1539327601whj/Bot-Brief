package com.ai.daily.backtest;

import com.ai.daily.backtest.BacktestRepository.RunRow;
import com.ai.daily.backtest.BacktestRepository.StrategyRow;
import com.ai.daily.backtest.PythonSandboxExecutor.SandboxResponse;
import com.ai.daily.backtest.StrategyBacktestDTO.AiGenerateRequest;
import com.ai.daily.backtest.StrategyBacktestDTO.AiGenerateResponse;
import com.ai.daily.backtest.StrategyBacktestDTO.BootstrapView;
import com.ai.daily.backtest.StrategyBacktestDTO.FeeConfig;
import com.ai.daily.backtest.StrategyBacktestDTO.RunBacktestRequest;
import com.ai.daily.backtest.StrategyBacktestDTO.RunDetail;
import com.ai.daily.backtest.StrategyBacktestDTO.RunSummary;
import com.ai.daily.backtest.StrategyBacktestDTO.SaveStrategyRequest;
import com.ai.daily.backtest.StrategyBacktestDTO.StrategyDetail;
import com.ai.daily.backtest.StrategyBacktestDTO.StrategySummary;
import com.ai.daily.backtest.StrategyBacktestDTO.TemplateItem;
import com.ai.daily.backtest.StrategyBacktestDTO.ValidateResult;
import com.ai.daily.service.AiClientService;
import com.ai.daily.service.AiClientService.AiMessage;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 「策略回测实验室」核心业务编排：
 * 模板与 Prompt 下发、AST 静态校验、行情组装与 Python 沙箱回测、策略版本持久化及 AI 辅助生成代码。
 */
@Slf4j
@Service
public class StrategyBacktestService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final Pattern PYTHON_FENCE = Pattern.compile("```(?:python|py)?\\s*\\R([\\s\\S]*?)```", Pattern.CASE_INSENSITIVE);

    private final PythonSandboxExecutor sandboxExecutor;
    private final BacktestDataService dataService;
    private final BacktestRepository repository;
    private final AiClientService aiClientService;
    private final ObjectMapper objectMapper;
    private final String deepseekApiKey;

    private volatile CachedTemplates cachedTemplates;

    private record CachedTemplates(List<TemplateItem> templates, String aiPromptSpec) {}

    public StrategyBacktestService(
            PythonSandboxExecutor sandboxExecutor,
            BacktestDataService dataService,
            BacktestRepository repository,
            AiClientService aiClientService,
            ObjectMapper objectMapper,
            @Value("${deepseek.api-key:}") String deepseekApiKey) {
        this.sandboxExecutor = sandboxExecutor;
        this.dataService = dataService;
        this.repository = repository;
        this.aiClientService = aiClientService;
        this.objectMapper = objectMapper;
        this.deepseekApiKey = deepseekApiKey == null ? "" : deepseekApiKey.trim();
    }

    public BootstrapView bootstrap(boolean isAdmin, boolean isDemo) {
        CachedTemplates bundle = loadTemplatesCached();
        TemplateItem first = bundle.templates().isEmpty() ? null : bundle.templates().get(0);
        RunDetail demoSample = isDemo ? DemoBacktestFixtures.buildSampleRun(first) : null;
        return new BootstrapView(
                bundle.templates(),
                bundle.aiPromptSpec(),
                dataService.recommendedEtfs(),
                isAdmin,
                isDemo && !isAdmin,
                isAdmin && !deepseekApiKey.isEmpty(),
                FeeConfig.defaults(),
                demoSample
        );
    }

    public ValidateResult validateCode(String code) {
        SandboxResponse resp = sandboxExecutor.validate(code);
        if (!resp.ok()) {
            return new ValidateResult(
                    false,
                    Map.of(),
                    false,
                    0,
                    List.of(),
                    resp.error() != null ? resp.error() : "策略代码未通过安全或语法校验",
                    resp.line()
            );
        }
        Map<String, Object> data = resp.data() == null ? Map.of() : resp.data();
        @SuppressWarnings("unchecked")
        Map<String, Object> meta = (data.get("meta") instanceof Map<?, ?> m)
                ? (Map<String, Object>) m
                : Map.of();
        @SuppressWarnings("unchecked")
        List<String> warnings = (data.get("warnings") instanceof List<?> w)
                ? w.stream().map(String::valueOf).toList()
                : List.of();
        boolean hasInit = Boolean.TRUE.equals(data.get("hasInit"));
        int arity = (data.get("onBarArity") instanceof Number n) ? n.intValue() : 1;
        return new ValidateResult(true, meta, hasInit, arity, warnings, null, null);
    }

    public List<StrategySummary> listStrategies(Long userId) {
        List<StrategyRow> rows = repository.findStrategiesByUser(userId);
        List<StrategySummary> out = new ArrayList<>(rows.size());
        for (StrategyRow row : rows) {
            out.add(toStrategySummary(row));
        }
        return out;
    }

    public StrategyDetail getStrategy(Long userId, Long id) {
        StrategyRow row = repository.findStrategyByIdAndUser(id, userId)
                .orElseThrow(() -> new IllegalArgumentException("未找到该策略或无权访问（id=" + id + "）"));
        return toStrategyDetail(row);
    }

    public StrategyDetail saveStrategy(Long userId, SaveStrategyRequest req) {
        if (req == null || req.code() == null || req.code().isBlank()) {
            throw new IllegalArgumentException("策略代码不能为空");
        }
        ValidateResult validation = validateCode(req.code());
        if (!validation.valid()) {
            throw new IllegalArgumentException("策略代码校验未通过：" + validation.error());
        }

        String name = trimOrNull(req.name());
        if (name == null && validation.meta().get("name") instanceof String metaName) {
            name = trimOrNull(metaName);
        }
        if (name == null) {
            throw new IllegalArgumentException("请填写策略名称");
        }
        if (name.length() > 120) {
            name = name.substring(0, 120);
        }

        String description = trimOrNull(req.description());
        if (description == null && validation.meta().get("description") instanceof String metaDesc) {
            description = trimOrNull(metaDesc);
        }
        if (description != null && description.length() > 500) {
            description = description.substring(0, 500);
        }

        List<String> symbols = resolveSymbols(req.symbols(), validation.meta());
        String benchmark = resolveBenchmark(req.benchmark(), validation.meta(), symbols);
        Map<String, Object> params = req.params() != null ? req.params()
                : extractMetaParams(validation.meta());
        FeeConfig fee = (req.feeConfig() == null ? FeeConfig.defaults() : req.feeConfig()).normalized();
        boolean paperEnabled = Boolean.TRUE.equals(req.paperTradingEnabled());

        String sha = sha256(req.code());
        String symbolsJson = writeJson(symbols);
        String paramsJson = writeJson(params);
        String feeJson = writeJson(fee);

        Long targetId = req.id();
        if (targetId != null) {
            int updated = repository.updateStrategy(
                    targetId, userId, name, description, req.code(), sha,
                    symbolsJson, benchmark, paramsJson, feeJson, paperEnabled);
            if (updated == 0) {
                throw new IllegalArgumentException("待更新的策略不存在或无权限（id=" + targetId + "）");
            }
        } else {
            targetId = repository.insertStrategy(
                    userId, name, description, req.code(), sha,
                    symbolsJson, benchmark, paramsJson, feeJson, paperEnabled);
        }
        return getStrategy(userId, targetId);
    }

    public void deleteStrategy(Long userId, Long id) {
        int removed = repository.deleteStrategyByIdAndUser(id, userId);
        if (removed == 0) {
            throw new IllegalArgumentException("策略不存在或已删除（id=" + id + "）");
        }
    }

    public RunDetail runBacktest(Long userId, RunBacktestRequest req) {
        if (req == null || req.code() == null || req.code().isBlank()) {
            throw new IllegalArgumentException("请先上传或输入 Python 策略代码");
        }
        long t0 = System.currentTimeMillis();

        // 1. 先过静态 AST 白名单校验，避免无效代码去拉取行情数据
        ValidateResult validation = validateCode(req.code());
        if (!validation.valid()) {
            throw new IllegalArgumentException(validation.error());
        }

        List<String> symbols = resolveSymbols(req.symbols(), validation.meta());
        String benchmark = resolveBenchmark(req.benchmark(), validation.meta(), symbols);

        LocalDate today = LocalDate.now(SHANGHAI);
        LocalDate endDate = parseDateOrDefault(req.endDate(), today);
        LocalDate startDate = parseDateOrDefault(req.startDate(), endDate.minusYears(3));
        if (!startDate.isBefore(endDate)) {
            throw new IllegalArgumentException("回测开始日期（" + startDate + "）必须早于结束日期（" + endDate + "）");
        }
        if (startDate.isBefore(today.minusYears(15))) {
            startDate = today.minusYears(15);
        }

        BigDecimal initialCapital = req.initialCapital() == null
                ? BigDecimal.valueOf(100_000)
                : req.initialCapital();
        if (initialCapital.compareTo(BigDecimal.valueOf(1_000)) < 0
                || initialCapital.compareTo(BigDecimal.valueOf(1_000_000_000L)) > 0) {
            throw new IllegalArgumentException("初始资金需在 1,000 ~ 1,000,000,000 元之间");
        }

        String executionMode = "SAME_CLOSE".equalsIgnoreCase(trimOrNull(req.executionMode()))
                ? "SAME_CLOSE"
                : "NEXT_OPEN";
        FeeConfig fee = (req.feeConfig() == null ? FeeConfig.defaults() : req.feeConfig()).normalized();

        Map<String, Object> params = new LinkedHashMap<>(extractMetaParams(validation.meta()));
        if (req.params() != null) {
            params.putAll(req.params());
        }

        String strategyName = trimOrNull(req.strategyName());
        if (strategyName == null && validation.meta().get("name") instanceof String mn) {
            strategyName = trimOrNull(mn);
        }
        if (strategyName == null) {
            strategyName = "未命名 ETF 策略";
        }

        // 2. 准备前复权长日线与同源指数估值历史
        BacktestDataService.PreparedMarketData prepared = dataService.prepare(
                symbols, benchmark, startDate, endDate);

        // 3. 组装沙箱运行载荷并在隔离无凭据进程中执行
        Map<String, Object> sandboxPayload = new LinkedHashMap<>();
        sandboxPayload.put("strategyName", strategyName);
        sandboxPayload.put("code", req.code());
        sandboxPayload.put("symbols", symbols);
        sandboxPayload.put("benchmark", benchmark);
        sandboxPayload.put("startDate", startDate.toString());
        sandboxPayload.put("endDate", endDate.toString());
        sandboxPayload.put("initialCapital", initialCapital);
        sandboxPayload.put("executionMode", executionMode);
        sandboxPayload.put("params", params);
        sandboxPayload.put("feeConfig", fee);
        sandboxPayload.put("marketData", prepared.marketData());

        SandboxResponse resp = sandboxExecutor.runBacktest(sandboxPayload);
        int durationMs = (int) Math.max(1L, System.currentTimeMillis() - t0);
        String sha = sha256(req.code());
        String symbolsJson = writeJson(symbols);
        String paramsJson = writeJson(params);
        String feeJson = writeJson(fee);

        Long linkedStrategyId = null;
        if (req.strategyId() != null) {
            if (repository.findStrategyByIdAndUser(req.strategyId(), userId).isPresent()) {
                linkedStrategyId = req.strategyId();
            }
        }

        if (!resp.ok() || resp.data() == null) {
            String errMsg = resp.error() != null ? resp.error() : "策略回测运行失败";
            long failedId = repository.insertRun(
                    linkedStrategyId, userId, strategyName, req.code(), sha,
                    symbolsJson, benchmark, paramsJson, feeJson,
                    startDate, endDate, initialCapital, executionMode,
                    "FAILED", null, null, truncate(errMsg, 950), durationMs
            );
            return new RunDetail(
                    failedId, linkedStrategyId, strategyName, req.code(), sha,
                    symbols, benchmark, params, fee,
                    startDate.toString(), endDate.toString(), initialCapital, executionMode,
                    "FAILED", null, null, prepared.notes(), errMsg, durationMs,
                    formatTs(LocalDateTime.now(SHANGHAI))
            );
        }

        Map<String, Object> report = new LinkedHashMap<>(resp.data());
        report.put("dataNotes", prepared.notes());
        @SuppressWarnings("unchecked")
        Map<String, Object> metrics = (report.get("metrics") instanceof Map<?, ?> m)
                ? (Map<String, Object>) m
                : Map.of();

        LocalDate actualStart = parseDateOrDefault(String.valueOf(report.get("startDate")), startDate);
        LocalDate actualEnd = parseDateOrDefault(String.valueOf(report.get("endDate")), endDate);
        String metricsJson = writeJson(metrics);
        String resultJson = writeJson(report);

        long runId = repository.insertRun(
                linkedStrategyId, userId, strategyName, req.code(), sha,
                symbolsJson, benchmark, paramsJson, feeJson,
                actualStart, actualEnd, initialCapital, executionMode,
                "SUCCESS", metricsJson, resultJson, null, durationMs
        );
        if (linkedStrategyId != null) {
            repository.updateStrategyLatestRun(linkedStrategyId, userId, runId, metricsJson);
        }

        return new RunDetail(
                runId, linkedStrategyId, strategyName, req.code(), sha,
                symbols, benchmark, params, fee,
                actualStart.toString(), actualEnd.toString(), initialCapital, executionMode,
                "SUCCESS", metrics, report, prepared.notes(), null, durationMs,
                formatTs(LocalDateTime.now(SHANGHAI))
        );
    }

    public List<RunSummary> listRuns(Long userId, Long strategyId, int limit) {
        List<RunRow> rows = repository.findRunsByUser(userId, strategyId, limit);
        List<RunSummary> out = new ArrayList<>(rows.size());
        for (RunRow row : rows) {
            out.add(new RunSummary(
                    row.id(),
                    row.strategyId(),
                    row.strategyName(),
                    row.codeSha256(),
                    readStringList(row.symbolsJson()),
                    row.benchmarkCode(),
                    row.startDate() == null ? null : row.startDate().toString(),
                    row.endDate() == null ? null : row.endDate().toString(),
                    row.initialCapital(),
                    row.executionMode(),
                    row.status(),
                    readMap(row.metricsJson()),
                    row.errorMessage(),
                    row.durationMs(),
                    formatTs(row.createdAt())
            ));
        }
        return out;
    }

    public RunDetail getRun(Long userId, Long runId) {
        RunRow row = repository.findRunByIdAndUser(runId, userId)
                .orElseThrow(() -> new IllegalArgumentException("未找到该回测记录或无权访问（id=" + runId + "）"));
        Map<String, Object> report = readMap(row.resultJson());
        @SuppressWarnings("unchecked")
        List<String> notes = (report != null && report.get("dataNotes") instanceof List<?> dn)
                ? dn.stream().map(String::valueOf).toList()
                : List.of();
        return new RunDetail(
                row.id(),
                row.strategyId(),
                row.strategyName(),
                row.codeSnapshot(),
                row.codeSha256(),
                readStringList(row.symbolsJson()),
                row.benchmarkCode(),
                readMap(row.paramsSnapshotJson()),
                readFeeConfig(row.feeConfigJson()),
                row.startDate() == null ? null : row.startDate().toString(),
                row.endDate() == null ? null : row.endDate().toString(),
                row.initialCapital(),
                row.executionMode(),
                row.status(),
                readMap(row.metricsJson()),
                report,
                notes,
                row.errorMessage(),
                row.durationMs(),
                formatTs(row.createdAt())
        );
    }

    public AiGenerateResponse generateCodeWithAi(AiGenerateRequest req) {
        if (deepseekApiKey.isEmpty()) {
            throw new IllegalStateException("系统尚未配置 DEEPSEEK_API_KEY，暂无法调用内置 AI 生成代码；你可点击「复制 AI 写策略规范」在外部 AI 工具生成 .py 文件后直接上传");
        }
        if (req == null || req.prompt() == null || req.prompt().isBlank()) {
            throw new IllegalArgumentException("请输入你的策略思路或修改要求");
        }

        CachedTemplates bundle = loadTemplatesCached();
        String systemPrompt = bundle.aiPromptSpec()
                + "\n\n【额外输出格式要求】\n"
                + "1. 先用 2~4 句简明客观的中文说明该策略的入场/出场/风控逻辑与潜在回撤场景（严禁承诺收益或预测目标价）；\n"
                + "2. 紧接着输出且仅输出一个 ```python ... ``` 代码块，内含完整的策略代码（绝对不要出现双下划线 __，包括不要写 if __name__ == '__main__':）。";

        StringBuilder userMsg = new StringBuilder();
        userMsg.append("我的策略需求：\n").append(req.prompt().trim()).append("\n");
        if (req.symbols() != null && !req.symbols().isEmpty()) {
            userMsg.append("\n当前选定的 ETF 标的池：").append(String.join(", ", req.symbols())).append("\n");
        }
        if (req.currentCode() != null && !req.currentCode().isBlank()) {
            userMsg.append("\n可在此现有策略代码基础上修改或优化：\n```python\n")
                    .append(req.currentCode().trim())
                    .append("\n```\n");
        }

        String rawReply = aiClientService.chat(
                List.of(
                        new AiMessage("system", systemPrompt),
                        new AiMessage("user", userMsg.toString())
                ),
                0.2,
                3200,
                60_000
        );

        if (AiClientService.isErrorReply(rawReply)) {
            throw new IllegalStateException(
                    rawReply == null || rawReply.isBlank() ? "AI 暂未返回策略代码，请稍后重试。" : rawReply.trim());
        }
        Matcher matcher = PYTHON_FENCE.matcher(rawReply);
        if (!matcher.find()) {
            throw new IllegalStateException("AI 未能返回标准 Python 代码块：" + truncate(rawReply, 300));
        }
        String extractedCode = matcher.group(1).trim();
        String explanation = (rawReply.substring(0, matcher.start()) + "\n" + rawReply.substring(matcher.end()))
                .trim();
        explanation = sanitizeExplanation(explanation);

        ValidateResult val = validateCode(extractedCode);
        return new AiGenerateResponse(
                extractedCode,
                explanation,
                val.meta(),
                val.valid(),
                val.valid() ? null : val.error()
        );
    }

    private CachedTemplates loadTemplatesCached() {
        CachedTemplates local = cachedTemplates;
        if (local != null) {
            return local;
        }
        synchronized (this) {
            if (cachedTemplates != null) {
                return cachedTemplates;
            }
            SandboxResponse resp = sandboxExecutor.fetchTemplates();
            if (!resp.ok() || resp.data() == null) {
                throw new IllegalStateException("加载内置回测策略模板失败：" + resp.error());
            }
            String spec = String.valueOf(resp.data().getOrDefault("aiPromptSpec", ""));
            List<TemplateItem> items = new ArrayList<>();
            Object rawList = resp.data().get("templates");
            if (rawList instanceof List<?> list) {
                for (Object obj : list) {
                    if (obj instanceof Map<?, ?> m) {
                        @SuppressWarnings("unchecked")
                        List<String> syms = (m.get("symbols") instanceof List<?> s)
                                ? s.stream().map(String::valueOf).toList()
                                : List.of("510300");
                        @SuppressWarnings("unchecked")
                        Map<String, Object> params = (m.get("params") instanceof Map<?, ?> p)
                                ? (Map<String, Object>) p
                                : Map.of();
                        String category = m.get("category") != null ? String.valueOf(m.get("category")) : "策略模板";
                        String desc = m.get("description") != null ? String.valueOf(m.get("description")) : "";
                        String bench = m.get("benchmark") != null ? String.valueOf(m.get("benchmark")) : "510300";
                        items.add(new TemplateItem(
                                String.valueOf(m.get("key")),
                                String.valueOf(m.get("name")),
                                category,
                                desc,
                                syms,
                                bench,
                                params,
                                String.valueOf(m.get("code"))
                        ));
                    }
                }
            }
            cachedTemplates = new CachedTemplates(List.copyOf(items), spec);
            return cachedTemplates;
        }
    }

    private StrategySummary toStrategySummary(StrategyRow row) {
        return new StrategySummary(
                row.id(),
                row.name(),
                row.description(),
                readStringList(row.symbolsJson()),
                row.benchmarkCode(),
                readMap(row.paramsJson()),
                readFeeConfig(row.feeConfigJson()),
                row.status(),
                row.paperTradingEnabled(),
                row.latestRunId(),
                readMap(row.latestMetricsJson()),
                row.lastSignalDate() == null ? null : row.lastSignalDate().toString(),
                readMap(row.paperStateJson()),
                formatTs(row.updatedAt())
        );
    }

    private StrategyDetail toStrategyDetail(StrategyRow row) {
        return new StrategyDetail(
                row.id(),
                row.name(),
                row.description(),
                row.codeContent(),
                row.codeSha256(),
                readStringList(row.symbolsJson()),
                row.benchmarkCode(),
                readMap(row.paramsJson()),
                readFeeConfig(row.feeConfigJson()),
                row.status(),
                row.paperTradingEnabled(),
                row.latestRunId(),
                readMap(row.latestMetricsJson()),
                row.lastSignalDate() == null ? null : row.lastSignalDate().toString(),
                readMap(row.paperStateJson()),
                formatTs(row.createdAt()),
                formatTs(row.updatedAt())
        );
    }

    /**
     * 供二期模拟盘跟踪复用的只读沙箱执行（复用 100% 相同的 AST 校验、前复权数据准备与防未来函数撮合引擎，不污染手工回测记录表）。
     */
    record PaperSandboxResult(
            boolean ok,
            Map<String, Object> report,
            Map<String, Object> metrics,
            String errorMessage
    ) {}

    PaperSandboxResult executeForPaperTracking(StrategyRow row, LocalDate startDate, LocalDate endDate) {
        ValidateResult validation = validateCode(row.codeContent());
        if (!validation.valid()) {
            return new PaperSandboxResult(false, Map.of(), Map.of(), validation.error());
        }
        List<String> symbols = resolveSymbols(readStringList(row.symbolsJson()), validation.meta());
        String benchmark = resolveBenchmark(row.benchmarkCode(), validation.meta(), symbols);
        FeeConfig fee = readFeeConfig(row.feeConfigJson());
        Map<String, Object> params = new LinkedHashMap<>(extractMetaParams(validation.meta()));
        Map<String, Object> savedParams = readMap(row.paramsJson());
        if (savedParams != null) {
            params.putAll(savedParams);
        }

        BacktestDataService.PreparedMarketData prepared = dataService.prepare(
                symbols, benchmark, startDate, endDate);

        Map<String, Object> sandboxPayload = new LinkedHashMap<>();
        sandboxPayload.put("strategyName", row.name());
        sandboxPayload.put("code", row.codeContent());
        sandboxPayload.put("symbols", symbols);
        sandboxPayload.put("benchmark", benchmark);
        sandboxPayload.put("startDate", startDate.toString());
        sandboxPayload.put("endDate", endDate.toString());
        sandboxPayload.put("initialCapital", BigDecimal.valueOf(100_000));
        sandboxPayload.put("executionMode", "NEXT_OPEN");
        sandboxPayload.put("params", params);
        sandboxPayload.put("feeConfig", fee);
        sandboxPayload.put("marketData", prepared.marketData());

        SandboxResponse resp = sandboxExecutor.runBacktest(sandboxPayload);
        if (!resp.ok() || resp.data() == null) {
            return new PaperSandboxResult(false, Map.of(), Map.of(),
                    resp.error() != null ? resp.error() : "模拟盘沙箱运算失败");
        }
        Map<String, Object> report = new LinkedHashMap<>(resp.data());
        @SuppressWarnings("unchecked")
        Map<String, Object> metrics = (report.get("metrics") instanceof Map<?, ?> m)
                ? (Map<String, Object>) m
                : Map.of();
        return new PaperSandboxResult(true, report, metrics, null);
    }

    private static List<String> resolveSymbols(List<String> requested, Map<String, Object> meta) {
        List<String> source = requested;
        if ((source == null || source.isEmpty()) && meta.get("symbols") instanceof List<?> ms) {
            source = ms.stream().map(String::valueOf).toList();
        }
        if (source == null || source.isEmpty()) {
            throw new IllegalArgumentException("请至少选择 1 只沪深 ETF 标的");
        }
        List<String> clean = new ArrayList<>();
        for (String raw : source) {
            if (raw == null || raw.isBlank()) continue;
            String code = BacktestDataService.validateEtfCode(raw);
            if (!clean.contains(code)) {
                clean.add(code);
            }
        }
        if (clean.isEmpty()) {
            throw new IllegalArgumentException("请至少选择 1 只有效的 6 位沪深场内 ETF");
        }
        if (clean.size() > 15) {
            throw new IllegalArgumentException("单次组合回测最多支持 15 只 ETF 标的");
        }
        return clean;
    }

    private static String resolveBenchmark(String requested, Map<String, Object> meta, List<String> symbols) {
        String candidate = trimOrNull(requested);
        if (candidate == null && meta.get("benchmark") instanceof String mb) {
            candidate = trimOrNull(mb);
        }
        if (candidate == null) {
            candidate = "510300";
        }
        return BacktestDataService.validateEtfCode(candidate);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> extractMetaParams(Map<String, Object> meta) {
        if (meta != null && meta.get("params") instanceof Map<?, ?> p) {
            return new LinkedHashMap<>((Map<String, Object>) p);
        }
        return Map.of();
    }

    private static LocalDate parseDateOrDefault(String raw, LocalDate fallback) {
        String clean = trimOrNull(raw);
        if (clean == null) return fallback;
        try {
            return LocalDate.parse(clean);
        } catch (Exception e) {
            throw new IllegalArgumentException("日期格式错误（需为 YYYY-MM-DD）：" + raw);
        }
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (IOException e) {
            throw new IllegalStateException("JSON 序列化失败：" + e.getMessage(), e);
        }
    }

    private List<String> readStringList(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            return objectMapper.readValue(json, new TypeReference<List<String>>() {});
        } catch (IOException e) {
            return List.of();
        }
    }

    private Map<String, Object> readMap(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            return objectMapper.readValue(json, new TypeReference<Map<String, Object>>() {});
        } catch (IOException e) {
            return null;
        }
    }

    private FeeConfig readFeeConfig(String json) {
        if (json == null || json.isBlank()) return FeeConfig.defaults();
        try {
            return objectMapper.readValue(json, FeeConfig.class).normalized();
        } catch (IOException e) {
            return FeeConfig.defaults();
        }
    }

    private static String sha256(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest((text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (Exception e) {
            return "";
        }
    }

    private static String sanitizeExplanation(String text) {
        if (text == null || text.isBlank()) return "";
        return text
                .replace("稳赚", "历史表现")
                .replace("保本", "控制风险")
                .replace("必涨", "偏强")
                .replace("目标价", "参考位");
    }

    private static String formatTs(LocalDateTime ts) {
        return ts == null ? null : TS_FMT.format(ts);
    }

    private static String trimOrNull(String s) {
        if (s == null) return null;
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }

    private static String truncate(String s, int maxLen) {
        if (s == null || s.length() <= maxLen) return s;
        return s.substring(0, maxLen) + "...";
    }
}

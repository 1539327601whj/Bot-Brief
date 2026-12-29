package com.ai.daily.service.impl;

import com.ai.daily.service.AiClientService;
import com.ai.daily.service.AiUsageTracker;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.CloseableHttpResponse;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.apache.hc.core5.util.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

@Slf4j
@Service
public class AiClientServiceImpl implements AiClientService {

    /** 连接超时的上限。连不上就是连不上，不该陪着读超时一起等。 */
    private static final int CONNECT_TIMEOUT_MS = 5_000;

    /** 低于这个值等于「必然超时」，夹到边界而不是照配。 */
    private static final int MIN_TIMEOUT_MS = 1_000;

    /** 高于这个值等于「没有超时」，也就失去了这一段的意义。 */
    private static final int MAX_TIMEOUT_MS = 300_000;

    @Value("${deepseek.api-key:}")
    private String deepseekApiKey;

    /**
     * 模型名。默认值与 {@code application.yml}、以及仓库里其余几处（两个 workflow、
     * {@code daily_report.py}、{@code docker-compose.yml}）保持一致，都是 {@code deepseek-v4-flash}。
     *
     * <p>这里原来写的是 {@code deepseek-v4-pro}——一个整套发布链路里别处都没用过的名字。
     * 名字不对的症状很难认：**HTTP 200、没有 error、choices 是空的**，
     * 返回的是一句「AI 暂未返回内容」，从这个现象完全推不到模型名上去。
     */
    @Value("${deepseek.model:deepseek-v4-flash}")
    private String deepseekModel;

    @Value("${deepseek.base-url:https://api.deepseek.com}")
    private String deepseekBaseUrl;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Nullable
    private final AiUsageTracker usageTracker;

    public AiClientServiceImpl() {
        this(null);
    }

    @Autowired
    public AiClientServiceImpl(@Nullable AiUsageTracker usageTracker) {
        this.usageTracker = usageTracker;
    }

    private static final Map<String, String> CALLER_MODULE_MAP = Map.ofEntries(
            Map.entry("ChatServiceImpl", "chat"),
            Map.entry("ContentGrowthServiceImpl", "content_growth"),
            Map.entry("PortfolioWeeklyReviewService", "portfolio_weekly"),
            Map.entry("PortfolioBriefingService", "portfolio_briefing"),
            Map.entry("PortfolioService", "portfolio_diagnosis"),
            Map.entry("PreMarketEtfService", "pre_market"),
            Map.entry("IntradayBriefingService", "intraday"),
            Map.entry("MarketPulseService", "market_pulse"),
            Map.entry("NewsRadarAiRefiner", "news_radar_refiner"),
            Map.entry("NewsRadarService", "news_radar_summary"),
            Map.entry("MacroCalendarMonitorService", "macro_calendar"),
            Map.entry("ScreenerAiCompareService", "screener_compare"),
            Map.entry("CodeLookupAnalysisService", "code_lookup"),
            Map.entry("StrategyBacktestService", "strategy_backtest")
    );

    @Override
    public String chat(String prompt) {
        return chat(inferCallerModule(), List.of(new AiMessage("user", prompt == null ? "" : prompt)), 0.7, 2048, DEFAULT_TIMEOUT_MS);
    }

    @Override
    public String chat(List<AiMessage> messages, double temperature, int maxTokens, int timeoutMs) {
        return chat(inferCallerModule(), messages, temperature, maxTokens, timeoutMs);
    }

    @Override
    public String chat(String module, List<AiMessage> messages, double temperature, int maxTokens, int timeoutMs) {
        String resolvedModule = (module == null || module.isBlank()) ? inferCallerModule() : module.trim();
        long startNanos = System.nanoTime();

        if (deepseekApiKey == null || deepseekApiKey.isBlank()) {
            log.warn("AI 未配置，跳过调用 module={} model={}", resolvedModule, deepseekModel);
            String reply = "AI 服务暂未配置，请先配置 DEEPSEEK_API_KEY。";
            recordUsage(resolvedModule, false, "not_configured", elapsedMs(startNanos), 0, 0, 0, 0);
            return reply;
        }

        long promptTokens = 0;
        long completionTokens = 0;
        long cacheHitTokens = 0;
        long cacheMissTokens = 0;

        try (CloseableHttpClient client = httpClient(timeoutMs)) {
            HttpPost request = new HttpPost(deepseekBaseUrl + "/chat/completions");
            request.setHeader("Authorization", "Bearer " + deepseekApiKey);
            request.setHeader("Content-Type", "application/json");
            request.setEntity(new StringEntity(buildBody(messages, temperature, maxTokens), StandardCharsets.UTF_8));

            try (CloseableHttpResponse httpResponse = client.execute(request)) {
                String responseBody = EntityUtils.toString(httpResponse.getEntity());
                JsonNode root = objectMapper.readTree(responseBody);

                JsonNode usage = root.path("usage");
                if (usage.isObject()) {
                    promptTokens = Math.max(0L, usage.path("prompt_tokens").asLong(0L));
                    completionTokens = Math.max(0L, usage.path("completion_tokens").asLong(0L));
                    cacheHitTokens = usage.has("prompt_cache_hit_tokens")
                            ? Math.max(0L, usage.path("prompt_cache_hit_tokens").asLong(0L))
                            : Math.max(0L, usage.path("prompt_tokens_details").path("cached_tokens").asLong(0L));
                    cacheMissTokens = usage.has("prompt_cache_miss_tokens")
                            ? Math.max(0L, usage.path("prompt_cache_miss_tokens").asLong(0L))
                            : Math.max(0L, promptTokens - cacheHitTokens);
                }

                if (root.has("error")) {
                    String errorMessage = root.path("error").path("message").asText();
                    log.warn("AI 返回错误 module={} model={} error={}", resolvedModule, deepseekModel, errorMessage);
                    String reply = "AI 调用失败：" + errorMessage;
                    recordUsage(resolvedModule, false, AiClientService.classifyErrorReason(reply),
                            elapsedMs(startNanos), promptTokens, completionTokens, cacheHitTokens, cacheMissTokens);
                    return reply;
                }
                JsonNode choices = root.path("choices");
                if (!choices.isArray() || choices.isEmpty()) {
                    String body = snippet(responseBody);
                    log.warn("AI 返回里没有 choices module={} model={} httpStatus={} body={}",
                            resolvedModule, deepseekModel, httpResponse.getCode(), body);
                    String reply = "AI 返回里没有 choices（模型名 " + deepseekModel + " 可能不对）：" + body;
                    recordUsage(resolvedModule, false, "missing_choices",
                            elapsedMs(startNanos), promptTokens, completionTokens, cacheHitTokens, cacheMissTokens);
                    return reply;
                }

                JsonNode message = choices.path(0).path("message");
                String content = message.path("content").asText();
                if (content == null || content.isBlank()) {
                    String finishReason = choices.path(0).path("finish_reason").asText("");
                    String reasoning = message.path("reasoning_content").asText("");
                    String body = snippet(responseBody);
                    log.warn("AI 返回空正文 module={} model={} httpStatus={} messages={} finishReason={} "
                                    + "reasoningChars={} body={}",
                            resolvedModule, deepseekModel, httpResponse.getCode(), messages.size(),
                            finishReason.isBlank() ? "(没给)" : finishReason,
                            reasoning.length(), body);
                    String reply;
                    if ("length".equals(finishReason)) {
                        reply = "AI 输出被 max_tokens 截断了，正文没留下（本次上限 " + maxTokens
                                + "），把这个上限调大后重试。";
                    } else if (!reasoning.isBlank()) {
                        reply = "AI 只返回了思考过程、没有正文（推理占满了 max_tokens " + maxTokens
                                + " 的预算），把上限调大后重试。";
                    } else {
                        reply = "AI 暂未返回内容，请稍后重试。";
                    }
                    recordUsage(resolvedModule, false, AiClientService.classifyErrorReason(reply),
                            elapsedMs(startNanos), promptTokens, completionTokens, cacheHitTokens, cacheMissTokens);
                    return reply;
                }
                recordUsage(resolvedModule, true, "none",
                        elapsedMs(startNanos), promptTokens, completionTokens, cacheHitTokens, cacheMissTokens);
                return content;
            }
        } catch (Exception e) {
            log.error("AI 调用失败 module={} model={} baseUrl={} messages={}",
                    resolvedModule, deepseekModel, deepseekBaseUrl, messages.size(), e);
            String reply = "AI 调用失败：" + e.getMessage();
            String reason = (e instanceof java.net.SocketTimeoutException
                    || e.getClass().getSimpleName().toLowerCase(java.util.Locale.ROOT).contains("timeout"))
                    ? "timeout"
                    : AiClientService.classifyErrorReason(reply);
            recordUsage(resolvedModule, false, reason,
                    elapsedMs(startNanos), promptTokens, completionTokens, cacheHitTokens, cacheMissTokens);
            return reply;
        }
    }

    private void recordUsage(
            String module, boolean ok, String reason, long durationMs,
            long promptTokens, long completionTokens, long cacheHitTokens, long cacheMissTokens) {
        BigDecimal estCost = BigDecimal.ZERO;
        if (usageTracker != null) {
            estCost = usageTracker.record(
                    module, ok, reason, durationMs, promptTokens, completionTokens, cacheHitTokens, cacheMissTokens);
        }
        log.info("ai_usage module={} model={} ok={} reason={} durationMs={} promptTokens={} completionTokens={} cacheHitTokens={} estCostCny={}",
                module, deepseekModel, ok, reason, durationMs, promptTokens, completionTokens, cacheHitTokens, estCost);
    }

    private static long elapsedMs(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }

    static String inferCallerModule() {
        for (StackTraceElement frame : Thread.currentThread().getStackTrace()) {
            String cn = frame.getClassName();
            if (!cn.startsWith("com.ai.daily.")) continue;
            if (cn.endsWith("AiClientService") || cn.endsWith("AiClientServiceImpl")) continue;
            int dot = cn.lastIndexOf('.');
            String simple = dot >= 0 ? cn.substring(dot + 1) : cn;
            int dollar = simple.indexOf('$');
            if (dollar > 0) simple = simple.substring(0, dollar);
            return CALLER_MODULE_MAP.getOrDefault(simple, simple);
        }
        return "unknown";
    }

    /**
     * 一段响应体，压成一行、截短，够塞进日志。
     *
     * <p><b>「返回空正文」这一类失败，不留下原文就等于没法查。</b> HTTP 200、没有 error、
     * content 是空的——光凭这三个字排不出是模型名不对、被截断、还是有别的策略，
     * 而原文里 {@code finish_reason} 与 {@code reasoning_content} 一读就明白。
     *
     * <p>截到 800 字符：够看清结构，又不会把整段材料复述回日志。换行压成空格，
     * 否则一条日志会被拆成几十行，在日志文件里根本连不起来。
     */
    private static String snippet(String body) {
        if (body == null) {
            return "(空)";
        }
        String flat = body.replaceAll("\\s+", " ").strip();
        return flat.length() <= 800 ? flat : flat.substring(0, 800) + "…";
    }

    /**
     * 带超时的 HTTP 客户端。
     *
     * <p>{@code HttpClients.createDefault()} 原本是**没有超时的**——读超时取 Apache 默认值，
     * 也就是无限。对话页上那意味着「一直转圈」，还能忍；代码查询页不行：
     * 那个端点前面已经跑了四路新闻外呼，最后再挂一段没有上限的等待，
     * 表现是整页卡住到浏览器自己超时，而页面上看不出是哪一段慢。
     *
     * <p>连接超时**单独限死 5 秒**：连不上就是连不上，没有理由陪着读超时一起等 25 秒。
     * 读超时用调用方给的值——它是「模型思考 + 生成」的预算，要和连接分开算。
     *
     * <p>传进来的值先夹到 [{@value #MIN_TIMEOUT_MS}, {@value #MAX_TIMEOUT_MS}]：
     * 配成 0 或负数会让 socket 立刻超时（比不配还糟），配成一天会让这段失去意义。
     * 夹逼而不报错，是因为这是个运维参数，写错时「按边界跑」比「整页 500」合适。
     */
    private CloseableHttpClient httpClient(int timeoutMs) {
        int read = Math.max(MIN_TIMEOUT_MS, Math.min(MAX_TIMEOUT_MS, timeoutMs));
        RequestConfig config = RequestConfig.custom()
                .setConnectTimeout(Timeout.ofMilliseconds(Math.min(read, CONNECT_TIMEOUT_MS)))
                .setConnectionRequestTimeout(Timeout.ofMilliseconds(Math.min(read, CONNECT_TIMEOUT_MS)))
                .setResponseTimeout(Timeout.ofMilliseconds(read))
                .build();
        return HttpClients.custom().setDefaultRequestConfig(config).build();
    }

    private String buildBody(List<AiMessage> messages, double temperature, int maxTokens) throws Exception {
        ObjectNode body = objectMapper.createObjectNode();
        body.put("model", deepseekModel);
        body.put("temperature", temperature);
        body.put("max_tokens", Math.max(64, maxTokens));
        ArrayNode array = body.putArray("messages");
        if (messages != null) {
            for (AiMessage item : messages) {
                if (item == null || item.content() == null || item.content().isBlank()) continue;
                String role = switch (item.role() == null ? "" : item.role()) {
                    case "system", "assistant" -> item.role();
                    default -> "user";
                };
                ObjectNode message = array.addObject();
                message.put("role", role);
                message.put("content", item.content());
            }
        }
        return objectMapper.writeValueAsString(body);
    }
}

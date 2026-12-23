package com.ai.daily.portfolio;

import com.ai.daily.portfolio.PortfolioDTO.ImportPreviewResponse;
import com.ai.daily.portfolio.PortfolioDTO.ScreenshotOcrCapabilityView;
import com.ai.daily.warehouse.InstrumentResolver;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestTemplate;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * 手机同花顺持仓截图三层识图引擎（自动复用已有 DeepSeek 多模态 API，无需额外配置）。
 *
 * <ol>
 *   <li><b>第 1 层（多模态视觉 API）</b>：优先读取独立的 {@code PORTFOLIO_VISION_API_KEY}；
 *       若未单独配置，则<b>自动复用系统已有的 {@code DEEPSEEK_API_KEY}</b>（支持 {@code image_url} 原生多模态识图，
 *       如 {@code deepseek-v4-flash} / {@code deepseek-flash}）；</li>
 *   <li><b>第 2 层（0 元本地 OCR）</b>：若未配置任何 API Key，自动探测宿主机 {@code rapidocr_onnxruntime} 离线提取文字；</li>
 *   <li><b>第 3 层（0 元无缝兜底）</b>：提示用户用手机相册/微信「提取文字」粘贴至文本导入标签。</li>
 * </ol>
 */
@Slf4j
@Component
public class PortfolioVisionOcrClient {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int MAX_IMAGE_BYTES = 8 * 1024 * 1024;
    private static final String VISION_PROMPT = """
            你是中国A股与ETF持仓截图提取助手。请仔细读取这张同花顺/银河证券手机或PC持仓截图，仅提取当前持仓明细，并输出标准 CSV 文本（不要输出 Markdown 代码块标记，不要解释）：
            第一行固定表头：证券代码,证券名称,股票余额,可用余额,成本价,现价,参考市值
            规则：
            1. 手机同花顺四列布局对应：第1列上行=证券名称、下行=参考市值；第2列=单只盈亏与盈亏比例（不要输出）；第3列上行=股票余额(持仓)、下行=可用余额(可用)；第4列上行=成本价、下行=现价；
            2. 截图若没有6位证券代码，证券代码列留空（后端会结合证券名称与「现价 / 参考市值」精准反查唯一代码，因此务必如实准确提取「现价」和「参考市值」）；
            3. 股票余额与可用余额填纯整数，去掉逗号；成本价、现价和参考市值填纯数字，去掉逗号和单位；
            4. 严禁把顶部的「总资产 / 总市值 / 总盈亏 / 当日参考盈亏」汇总区当成单只持仓，并忽略清仓(数量为0)行；
            5. 如果截图顶部可见「可用 / 可用资金 / 可用金额 / 资金余额」（手机同花顺常简写为「可用」），请在 CSV 最前面单独加一行：可用资金:<数字>
            """;

    private final String effectiveApiKey;
    private final String effectiveBaseUrl;
    private final String effectiveModel;
    private final boolean usingDeepseekFallback;
    private final String pythonExecutable;
    private final RestTemplate restTemplate;
    private volatile Boolean cachedLocalRapidOcr;

    @Autowired
    public PortfolioVisionOcrClient(
            @Value("${portfolio.vision.api-key:}") String visionApiKey,
            @Value("${portfolio.vision.base-url:}") String visionBaseUrl,
            @Value("${portfolio.vision.model:}") String visionModel,
            @Value("${deepseek.api-key:}") String deepseekApiKey,
            @Value("${deepseek.base-url:https://api.deepseek.com}") String deepseekBaseUrl,
            @Value("${deepseek.model:deepseek-v4-flash}") String deepseekModel,
            @Value("${backtest.python-executable:python}") String pythonExecutable) {
        this(visionApiKey, visionBaseUrl, visionModel,
                deepseekApiKey, deepseekBaseUrl, deepseekModel,
                pythonExecutable, buildDefaultRestTemplate());
    }

    PortfolioVisionOcrClient(
            String visionApiKey,
            String visionBaseUrl,
            String visionModel,
            String deepseekApiKey,
            String deepseekBaseUrl,
            String deepseekModel,
            String pythonExecutable,
            RestTemplate restTemplate) {
        String customKey = trim(visionApiKey);
        String dsKey = trim(deepseekApiKey);
        if (!customKey.isEmpty()) {
            this.effectiveApiKey = customKey;
            this.effectiveBaseUrl = stripTrailingSlash(
                    trim(visionBaseUrl).isEmpty() ? "https://dashscope.aliyuncs.com/compatible-mode/v1" : trim(visionBaseUrl));
            this.effectiveModel = trim(visionModel).isEmpty() ? "qwen-vl-plus" : trim(visionModel);
            this.usingDeepseekFallback = false;
        } else if (!dsKey.isEmpty()) {
            this.effectiveApiKey = dsKey;
            this.effectiveBaseUrl = stripTrailingSlash(
                    trim(deepseekBaseUrl).isEmpty() ? "https://api.deepseek.com" : trim(deepseekBaseUrl));
            this.effectiveModel = trim(deepseekModel).isEmpty() ? "deepseek-v4-flash" : trim(deepseekModel);
            this.usingDeepseekFallback = true;
        } else {
            this.effectiveApiKey = "";
            this.effectiveBaseUrl = "";
            this.effectiveModel = "";
            this.usingDeepseekFallback = false;
        }
        this.pythonExecutable = trim(pythonExecutable).isEmpty() ? "python" : trim(pythonExecutable);
        this.restTemplate = restTemplate;
    }

    private static RestTemplate buildDefaultRestTemplate() {
        SimpleClientHttpRequestFactory rf = new SimpleClientHttpRequestFactory();
        rf.setConnectTimeout(10_000);
        rf.setReadTimeout(45_000);
        return new RestTemplate(rf);
    }

    public ScreenshotOcrCapabilityView capability() {
        boolean hasVision = !effectiveApiKey.isEmpty();
        boolean hasLocal = !hasVision && hasLocalRapidOcr();
        if (hasVision) {
            String providerTip = usingDeepseekFallback
                    ? "已自动复用系统配置的 DeepSeek API（" + effectiveModel + "）进行多模态识图，上传或 Ctrl+V 粘贴同花顺持仓截图后将自动提取持仓并进入核对预览。"
                    : "已启用多模态视觉识图（" + effectiveModel + "），上传或 Ctrl+V 粘贴同花顺持仓截图后将自动提取持仓并进入核对预览。";
            return new ScreenshotOcrCapabilityView(true, false, "VISION_API", providerTip);
        }
        if (hasLocal) {
            return new ScreenshotOcrCapabilityView(
                    false, true, "LOCAL_OCR",
                    "已检测到本机免费 RapidOCR 引擎，上传截图将在本地离线识图（0 元），识别后按名称自动反查代码。");
        }
        return new ScreenshotOcrCapabilityView(
                false, false, "TEXT_PASTE_ONLY",
                "当前运行环境未配置 DEEPSEEK_API_KEY / PORTFOLIO_VISION_API_KEY 且未安装本地 RapidOCR：您可直接用手机相册 / 微信「提取文字」复制截图文字，粘贴到右侧「文本粘贴」框即可 0 元自动匹配代码与成本。");
    }

    public ImportPreviewResponse parseScreenshot(
            byte[] imageBytes,
            String contentType,
            String filename,
            InstrumentResolver resolver,
            TonghuashunHoldingsParser.NameLookup lookup) {
        if (imageBytes == null || imageBytes.length == 0) {
            throw new IllegalArgumentException("请上传有效的持仓截图");
        }
        if (imageBytes.length > MAX_IMAGE_BYTES) {
            throw new IllegalArgumentException("截图大小不能超过 8MB");
        }
        String mime = normalizeImageMime(contentType, filename);

        if (!effectiveApiKey.isEmpty()) {
            VisionResult result = callVisionWithFallback(imageBytes, mime);
            String label = (usingDeepseekFallback ? "DeepSeek 识图 (" : "视觉模型识图 (") + result.modelUsed() + ")";
            return TonghuashunHoldingsParser.parseText(
                    result.content(), "SCREENSHOT_OCR", label, resolver, lookup);
        }

        if (hasLocalRapidOcr()) {
            String ocrText = runLocalRapidOcr(imageBytes, mime);
            return TonghuashunHoldingsParser.parseText(
                    ocrText, "SCREENSHOT_OCR", "本机免费 OCR 识图", resolver, lookup);
        }

        throw new IllegalStateException(
                "当前环境尚未配置 DEEPSEEK_API_KEY 或视觉 API（0 元替代方式：用手机相册/微信提取文字后，切到「文本粘贴导入」粘贴即可自动按名称匹配 6 位代码）。");
    }

    private record VisionResult(String content, String modelUsed) {}

    private VisionResult callVisionWithFallback(byte[] imageBytes, String mime) {
        Set<String> modelsToTry = new LinkedHashSet<>();
        modelsToTry.add(effectiveModel);
        // DeepSeek 2026 视觉模型常见别名兼容：若主配置模型不支持图像或返回空，自动补试一次 deepseek-flash
        if (usingDeepseekFallback && !"deepseek-flash".equalsIgnoreCase(effectiveModel)) {
            modelsToTry.add("deepseek-flash");
        }

        List<String> failures = new ArrayList<>();
        for (String model : modelsToTry) {
            try {
                String text = callVisionApiOnce(imageBytes, mime, model);
                if (text != null && !text.isBlank()) {
                    return new VisionResult(text, model);
                }
                failures.add(model + ": 返回内容为空");
            } catch (Exception e) {
                log.warn("视觉模型识图尝试失败 model={}: {}", model, e.getMessage());
                failures.add(model + ": " + e.getMessage());
            }
        }
        throw new IllegalStateException("截图识图调用失败（" + String.join("；", failures)
                + "）。若当前模型账号暂未开通图片理解，可先用手机/微信「提取文字」粘贴到「文本粘贴」标签秒速导入。");
    }

    private String callVisionApiOnce(byte[] imageBytes, String mime, String model) throws Exception {
        String dataUrl = "data:" + mime + ";base64," + Base64.getEncoder().encodeToString(imageBytes);
        Map<String, Object> imagePart = Map.of(
                "type", "image_url",
                "image_url", Map.of("url", dataUrl));
        Map<String, Object> textPart = Map.of(
                "type", "text",
                "text", VISION_PROMPT);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", model);
        payload.put("temperature", 0.0);
        payload.put("max_tokens", 2048);
        payload.put("messages", List.of(Map.of(
                "role", "user",
                "content", List.of(textPart, imagePart))));

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(effectiveApiKey);
        String url = effectiveBaseUrl + "/chat/completions";

        String body;
        try {
            ResponseEntity<String> resp = restTemplate.postForEntity(
                    url, new HttpEntity<>(MAPPER.writeValueAsString(payload), headers), String.class);
            body = resp.getBody() == null ? "{}" : resp.getBody();
        } catch (HttpStatusCodeException httpEx) {
            String errBody = httpEx.getResponseBodyAsString();
            String msg = extractErrorMessage(errBody);
            throw new IllegalStateException("HTTP " + httpEx.getStatusCode().value()
                    + (msg.isEmpty() ? "" : " - " + msg));
        }

        JsonNode root = MAPPER.readTree(body);
        if (root.has("error")) {
            String msg = root.path("error").path("message").asText(root.path("error").toString());
            throw new IllegalStateException(msg);
        }
        JsonNode choices = root.path("choices");
        if (!choices.isArray() || choices.isEmpty()) {
            throw new IllegalStateException("模型未返回 choices");
        }
        String content = choices.path(0).path("message").path("content").asText("");
        if (content.isBlank()) {
            throw new IllegalStateException("模型返回空内容");
        }
        return stripCodeFence(content);
    }

    private static String extractErrorMessage(String body) {
        if (body == null || body.isBlank()) return "";
        try {
            JsonNode root = MAPPER.readTree(body);
            String msg = root.path("error").path("message").asText("");
            if (!msg.isBlank()) return msg;
            return root.path("message").asText("");
        } catch (Exception ignored) {
            return body.length() > 160 ? body.substring(0, 160) : body;
        }
    }

    private boolean hasLocalRapidOcr() {
        Boolean cached = cachedLocalRapidOcr;
        if (cached != null) return cached;
        synchronized (this) {
            if (cachedLocalRapidOcr != null) return cachedLocalRapidOcr;
            boolean ok = false;
            for (String py : candidatePythons()) {
                try {
                    Process p = new ProcessBuilder(py, "-c", "import rapidocr_onnxruntime; print('OK')")
                            .redirectErrorStream(true)
                            .start();
                    if (p.waitFor(4, TimeUnit.SECONDS) && p.exitValue() == 0) {
                        ok = true;
                        break;
                    }
                    p.destroyForcibly();
                } catch (Exception ignored) {
                    // continue
                }
            }
            cachedLocalRapidOcr = ok;
            return ok;
        }
    }

    private String runLocalRapidOcr(byte[] imageBytes, String mime) {
        String ext = mime.contains("png") ? ".png" : ".jpg";
        Path tmp = null;
        try {
            tmp = Files.createTempFile("briefmind-ths-ocr-", ext);
            Files.write(tmp, imageBytes);
            String pyScript = "import sys; from rapidocr_onnxruntime import RapidOCR; "
                    + "ocr = RapidOCR(); res, _ = ocr(sys.argv[1]); "
                    + "rows = sorted(res or [], key=lambda x: (round(x[0][0][1] / 18), x[0][0][0])); "
                    + "print('\\n'.join(r[1] for r in rows if r and len(r) > 1))";
            for (String py : candidatePythons()) {
                try {
                    Process p = new ProcessBuilder(py, "-c", pyScript, tmp.toAbsolutePath().toString())
                            .redirectErrorStream(true)
                            .start();
                    StringBuilder out = new StringBuilder();
                    try (BufferedReader br = new BufferedReader(
                            new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = br.readLine()) != null) {
                            out.append(line).append('\n');
                        }
                    }
                    if (p.waitFor(15, TimeUnit.SECONDS) && p.exitValue() == 0) {
                        String text = out.toString().trim();
                        if (!text.isEmpty()) return text;
                    }
                    p.destroyForcibly();
                } catch (Exception ignored) {
                    // try next python
                }
            }
            throw new IllegalStateException("本地 RapidOCR 未提取出有效文字，请确认截图清晰或改用文本粘贴");
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("本地 OCR 识图失败：" + e.getMessage());
        } finally {
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (Exception ignored) {
                    // ignore cleanup failure
                }
            }
        }
    }

    private List<String> candidatePythons() {
        if ("python3".equalsIgnoreCase(pythonExecutable)) {
            return List.of("python3", "python");
        }
        return List.of(pythonExecutable, "python3");
    }

    private static String normalizeImageMime(String contentType, String filename) {
        if (contentType != null && contentType.toLowerCase(Locale.ROOT).startsWith("image/")) {
            return contentType.toLowerCase(Locale.ROOT);
        }
        String lower = filename == null ? "" : filename.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".webp")) return "image/webp";
        return "image/jpeg";
    }

    private static String stripCodeFence(String content) {
        String s = content.trim();
        if (s.startsWith("```")) {
            int firstNewline = s.indexOf('\n');
            if (firstNewline > 0) s = s.substring(firstNewline + 1);
            if (s.endsWith("```")) s = s.substring(0, s.length() - 3);
        }
        return s.trim();
    }

    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }

    private static String stripTrailingSlash(String s) {
        return s == null ? "" : s.replaceAll("/+$", "");
    }
}

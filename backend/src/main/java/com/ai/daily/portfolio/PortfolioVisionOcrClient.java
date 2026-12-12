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
import org.springframework.web.client.RestTemplate;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 手机同花顺持仓截图三层识图引擎（默认 0 元本地优先，可选接视觉大模型 API）。
 *
 * <ol>
 *   <li><b>第 1 层（可选视觉 API）</b>：若配置了 {@code PORTFOLIO_VISION_API_KEY}（兼容 OpenAI 多模态接口，
 *       如通义千问 Qwen-VL / 智谱 GLM-4V），直接抽取结构化 JSON 并转为预览表；</li>
 *   <li><b>第 2 层（0 元本地 OCR）</b>：自动探测宿主机是否安装 {@code rapidocr_onnxruntime}（Python）或 {@code tesseract}，
 *       纯本地 CPU 提取文字并喂给 {@link TonghuashunHoldingsParser} 按名称/代码匹配本地 5000+ 标的库；</li>
 *   <li><b>第 3 层（0 元无缝兜底）</b>：若两层均未就绪，明确返回友好指引，提示用户可用手机相册/微信「提取文字」直接粘贴到文本导入框。</li>
 * </ol>
 */
@Slf4j
@Component
public class PortfolioVisionOcrClient {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int MAX_IMAGE_BYTES = 8 * 1024 * 1024;
    private static final String VISION_PROMPT = """
            你是中国A股与ETF持仓截图提取助手。请仔细读取这张同花顺/券商持仓截图，仅提取当前持仓明细，并输出标准 CSV 文本（不要输出 Markdown 代码块标记，不要解释）：
            第一行固定表头：证券代码,证券名称,股票余额,可用余额,成本价,参考市值
            规则：
            1. 截图若没有6位证券代码，证券代码列留空（后端会按证券名称自动匹配代码）；
            2. 股票余额与可用余额填纯整数，去掉逗号；成本价和参考市值填纯数字，去掉逗号和单位；
            3. 忽略总资产、浮动盈亏汇总行与清仓(数量为0)行；
            4. 如果截图顶部可见「可用资金/可用金额/资金余额」，请在 CSV 最前面单独加一行：可用资金:<数字>
            """;

    private final String visionApiKey;
    private final String visionBaseUrl;
    private final String visionModel;
    private final String pythonExecutable;
    private final RestTemplate restTemplate;
    private volatile Boolean cachedLocalRapidOcr;

    @Autowired
    public PortfolioVisionOcrClient(
            @Value("${portfolio.vision.api-key:}") String visionApiKey,
            @Value("${portfolio.vision.base-url:https://dashscope.aliyuncs.com/compatible-mode/v1}") String visionBaseUrl,
            @Value("${portfolio.vision.model:qwen-vl-plus}") String visionModel,
            @Value("${backtest.python-executable:python}") String pythonExecutable) {
        this.visionApiKey = visionApiKey == null ? "" : visionApiKey.trim();
        this.visionBaseUrl = visionBaseUrl == null ? "" : visionBaseUrl.trim().replaceAll("/+$", "");
        this.visionModel = visionModel == null || visionModel.isBlank() ? "qwen-vl-plus" : visionModel.trim();
        this.pythonExecutable = pythonExecutable == null || pythonExecutable.isBlank() ? "python" : pythonExecutable.trim();
        SimpleClientHttpRequestFactory rf = new SimpleClientHttpRequestFactory();
        rf.setConnectTimeout(8000);
        rf.setReadTimeout(30000);
        this.restTemplate = new RestTemplate(rf);
    }

    public ScreenshotOcrCapabilityView capability() {
        boolean hasVision = !visionApiKey.isEmpty();
        boolean hasLocal = !hasVision && hasLocalRapidOcr();
        if (hasVision) {
            return new ScreenshotOcrCapabilityView(
                    true, false, "VISION_API",
                    "已启用多模态视觉识图（" + visionModel + "），上传手机同花顺持仓截图后将自动识别并进入核对预览。");
        }
        if (hasLocal) {
            return new ScreenshotOcrCapabilityView(
                    false, true, "LOCAL_OCR",
                    "已检测到本机免费 RapidOCR 引擎，上传截图将在本地离线识图（0 元），识别后按名称自动反查代码。");
        }
        return new ScreenshotOcrCapabilityView(
                false, false, "TEXT_PASTE_ONLY",
                "当前运行环境未配置视觉 API 且未安装本地 RapidOCR：您可直接用手机相册 / 微信「提取文字」复制截图文字，粘贴到右侧「文本粘贴」框即可 0 元自动匹配代码与成本；如需直接传图，可在本机执行 pip install rapidocr-onnxruntime 或配置 PORTFOLIO_VISION_API_KEY。");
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

        if (!visionApiKey.isEmpty()) {
            String extracted = callVisionApi(imageBytes, mime);
            return TonghuashunHoldingsParser.parseText(
                    extracted, "SCREENSHOT_OCR", "视觉模型识图 (" + visionModel + ")", resolver, lookup);
        }

        if (hasLocalRapidOcr()) {
            String ocrText = runLocalRapidOcr(imageBytes, mime);
            return TonghuashunHoldingsParser.parseText(
                    ocrText, "SCREENSHOT_OCR", "本机免费 OCR 识图", resolver, lookup);
        }

        throw new IllegalStateException(
                "当前环境尚未启用图片直传 OCR（0 元免费替代方式：用手机相册/微信/Windows 截图工具提取文字后，切到「文本粘贴导入」标签粘贴，即可自动按名称匹配 6 位代码并预览入库；若要开启直传识图，可在宿主机执行 pip install rapidocr-onnxruntime 或配置 PORTFOLIO_VISION_API_KEY）。");
    }

    private String callVisionApi(byte[] imageBytes, String mime) {
        String dataUrl = "data:" + mime + ";base64," + Base64.getEncoder().encodeToString(imageBytes);
        Map<String, Object> imagePart = Map.of(
                "type", "image_url",
                "image_url", Map.of("url", dataUrl));
        Map<String, Object> textPart = Map.of(
                "type", "text",
                "text", VISION_PROMPT);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", visionModel);
        payload.put("temperature", 0.0);
        payload.put("messages", List.of(Map.of(
                "role", "user",
                "content", List.of(textPart, imagePart))));

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(visionApiKey);
        String url = visionBaseUrl + "/chat/completions";
        try {
            ResponseEntity<String> resp = restTemplate.postForEntity(
                    url, new HttpEntity<>(MAPPER.writeValueAsString(payload), headers), String.class);
            JsonNode root = MAPPER.readTree(resp.getBody() == null ? "{}" : resp.getBody());
            String content = root.path("choices").path(0).path("message").path("content").asText("");
            if (content.isBlank()) {
                throw new IllegalStateException("视觉模型未返回可识别内容，请换一张清晰持仓截图重试");
            }
            return stripCodeFence(content);
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            log.warn("调用视觉模型识别同花顺截图失败: {}", e.getMessage());
            throw new IllegalStateException("视觉识图调用失败：" + e.getMessage());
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
}

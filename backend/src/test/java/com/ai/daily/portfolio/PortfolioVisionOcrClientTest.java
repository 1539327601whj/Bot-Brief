package com.ai.daily.portfolio;

import com.ai.daily.portfolio.PortfolioDTO.ImportPreviewResponse;
import com.ai.daily.portfolio.PortfolioDTO.ScreenshotOcrCapabilityView;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestTemplate;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 验证持仓截图识别客户端自动复用系统已有 DEEPSEEK_API_KEY 及模型别名回退逻辑。
 */
class PortfolioVisionOcrClientTest {

    private static final TonghuashunHoldingsParser.NameLookup LOOKUP = new TonghuashunHoldingsParser.NameLookup() {
        private final Map<String, TonghuashunHoldingsParser.DictEntry> byName = Map.of(
                "沪深300ETF", new TonghuashunHoldingsParser.DictEntry("510300", "沪深300ETF", "ETF", "SH")
        );

        @Override
        public Optional<TonghuashunHoldingsParser.DictEntry> findByCode(String rawCode) {
            return Optional.empty();
        }

        @Override
        public Optional<TonghuashunHoldingsParser.DictEntry> findByName(String rawName) {
            return Optional.ofNullable(byName.get(rawName == null ? "" : rawName.trim()));
        }
    };

    @Test
    void automaticallyReusesDeepseekApiKeyAndFallsBackToDeepseekFlashWhenPrimaryEmpty() {
        RestTemplate rt = mock(RestTemplate.class);
        AtomicInteger calls = new AtomicInteger();
        when(rt.postForEntity(eq("https://api.deepseek.com/chat/completions"), any(HttpEntity.class), eq(String.class)))
                .thenAnswer(inv -> {
                    int n = calls.incrementAndGet();
                    if (n == 1) {
                        // 第一次用 deepseek-v4-flash 模拟返回空 choices，触发自动补试 deepseek-flash
                        return ResponseEntity.ok("{\"choices\":[]}");
                    }
                    String csv = "可用资金:8800.00\\n证券代码,证券名称,股票余额,可用余额,成本价,参考市值\\n,沪深300ETF,10000,10000,3.950,41200.00";
                    return ResponseEntity.ok("{\"choices\":[{\"message\":{\"content\":\"```csv\\n" + csv + "\\n```\"}}]}");
                });

        PortfolioVisionOcrClient client = new PortfolioVisionOcrClient(
                "", "", "",
                "sk-test-deepseek", "https://api.deepseek.com", "deepseek-v4-flash",
                "python", rt);

        ScreenshotOcrCapabilityView cap = client.capability();
        assertThat(cap.visionApiConfigured()).isTrue();
        assertThat(cap.activeMode()).isEqualTo("VISION_API");
        assertThat(cap.tip()).contains("DeepSeek");

        ImportPreviewResponse res = client.parseScreenshot(
                "fake-png-bytes".getBytes(StandardCharsets.UTF_8), "image/png", "ths.png", null, LOOKUP);

        assertThat(calls.get()).isEqualTo(2);
        assertThat(res.detectedFormat()).contains("deepseek-flash");
        assertThat(res.detectedCashBalance()).isEqualByComparingTo("8800.00");
        assertThat(res.rows()).hasSize(1);
        assertThat(res.rows().get(0).rawCode()).isEqualTo("510300");
        assertThat(res.rows().get(0).shares()).isEqualTo(10000L);
        assertThat(res.rows().get(0).avgCost()).isEqualByComparingTo("3.9500");
    }
}

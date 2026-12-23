package com.ai.daily.screener;

import com.ai.daily.dto.Result;
import com.ai.daily.entity.User;
import com.ai.daily.screener.MarketPulseDTO.PulseSnapshot;
import com.ai.daily.screener.MarketPulseRuleEngine.RawBreadthFlow;
import com.ai.daily.screener.MarketPulseRuleEngine.RawNews;
import com.ai.daily.screener.MarketPulseRuleEngine.RawQuote;
import com.ai.daily.security.UserPrincipal;
import com.ai.daily.service.AiClientService;
import com.ai.daily.service.ReportService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MarketPulseServiceAndControllerTest {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    @AfterEach
    void clearSecurity() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void serviceCachesSnapshotAppliesValidAiAndRendersDailyMarkdown() {
        MarketPulseClient client = mock(MarketPulseClient.class);
        AiClientService ai = mock(AiClientService.class);
        ReportService reportService = mock(ReportService.class);
        IndexFundPool pool = new IndexFundPool(new ClassPathResource("screener/index-pool.json"));
        Clock fixedClock = Clock.fixed(Instant.parse("2026-12-07T08:00:00Z"), SHANGHAI); // 16:00 北京时间

        LocalDateTime qt = LocalDateTime.of(2026, 12, 7, 15, 0, 0);
        when(client.fetchQuotes(anyList(), anyList())).thenReturn(Map.of(
                "sh000001", new RawQuote("sh000001", "000001", "上证指数",
                        new BigDecimal("3600.62"), new BigDecimal("3618.69"),
                        new BigDecimal("-18.07"), new BigDecimal("-0.50"),
                        new BigDecimal("733220670000"), null, qt, "tencent"),
                "sh512480", new RawQuote("sh512480", "512480", "半导体ETF",
                        new BigDecimal("1.028"), new BigDecimal("1.012"),
                        new BigDecimal("0.016"), new BigDecimal("1.58"),
                        new BigDecimal("2600000000"), new BigDecimal("24500000000"), qt, "tencent")
        ));
        when(client.fetchMarketBreadthAndFlow(anyList()))
                .thenReturn(new RawBreadthFlow(1556, 3887, 120, new BigDecimal("-46184000000"), null));
        when(client.fetchSina7x24Feed(anyList())).thenReturn(List.of(
                new RawNews("", "【半导体国产算力订单提振】芯片景气回暖。",
                        qt.minusMinutes(30), "新浪财经 7x24", "https://finance.sina.cn/7x24/1.html",
                        List.of("行业", "焦点"))
        ));
        when(client.fetchEastMoneyNewsWithContent(anyString(), anyInt())).thenReturn(List.of());

        when(ai.chat(anyList(), anyDouble(), anyInt(), anyInt())).thenReturn("""
                ```json
                {
                  "marketHeadline": "大盘缩量回调但国产算力半导体方向逆势获消息催化走强",
                  "etfs": {
                    "512480": {
                      "signal": "BULLISH",
                      "headline": "国产算力订单催化逆势活跃",
                      "rationale": "算力芯片订单回暖快讯与半导体ETF当日+1.58%表现形成正向印证，短线消息面偏积极。",
                      "catalysts": ["算力芯片订单", "逆势红盘"]
                    }
                  }
                }
                ```
                """);
        when(reportService.saveReport(any(), anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(true);

        MarketPulseService service = new MarketPulseService(
                client, pool, ai, reportService, 3, 10, 10000, true, fixedClock);

        PulseSnapshot first = service.snapshot(List.of(), false, true);
        assertThat(first.fromCache()).isFalse();
        assertThat(first.analysisMode()).isEqualTo(MarketPulseDTO.MODE_AI_ENHANCED);
        assertThat(first.overview().marketHeadline()).contains("国产算力半导体");

        // 第二次非强制调用命中短时缓存，不再重复外呼
        PulseSnapshot second = service.snapshot(List.of(), false, true);
        assertThat(second.fromCache()).isTrue();
        verify(client, times(1)).fetchQuotes(anyList(), anyList());

        // 每日归档入库与 Markdown 生成校验
        boolean archived = service.archiveDailyReport("unit-test-run");
        assertThat(archived).isTrue();
        verify(reportService).saveReport(
                eq(LocalDate.of(2026, 12, 7)),
                eq(MarketPulseService.EDITION_MARKET_PULSE),
                anyString(),
                anyString(),
                anyString(),
                eq("unit-test-run")
        );

        String md = MarketPulseService.renderDailyMarkdown(first);
        assertThat(md).contains("上证指数").contains("半导体ETF").contains("查看原文");
    }

    @Test
    void controllerEnforcesAdminDemoAndIngestTokenBoundaries() {
        MarketPulseService service = mock(MarketPulseService.class);
        PulseSnapshot dummy = MarketPulseRuleEngine.evaluate(
                LocalDateTime.of(2026, 12, 7, 16, 0),
                Map.of(), null, null, List.of(), Map.of(),
                List.of(MarketPulseRuleEngine.DEFAULT_ETFS.get(0)), List.of(), null
        );
        when(service.snapshot(any(), eq(false), eq(false))).thenReturn(dummy);
        when(service.snapshot(any(), eq(true), eq(true))).thenReturn(dummy);
        when(service.archiveDailyReport(anyString())).thenReturn(true);

        GlobalBenchmarkKlineService klineService = mock(GlobalBenchmarkKlineService.class);
        when(klineService.getKline(anyString(), anyString(), eq(false))).thenReturn(
                GlobalBenchmarkKlineRules.buildView(
                        MarketPulseRuleEngine.GLOBAL_BENCHMARKS.get(0), "1y", List.of(), null, false));
        when(klineService.syncAll(eq(true))).thenReturn(
                new GlobalBenchmarkKlineDTO.SyncSummaryResponse(12, 12, 0, 1000, List.of()));

        MarketPulseController controller = new MarketPulseController(service, klineService);
        ReflectionTestUtils.setField(controller, "ingestToken", "secret-token-123");

        // 1. 普通非管理员账号不可读市场观察与跨市场日 K
        setPrincipal(10L, "USER", User.ACCOUNT_NORMAL);
        assertThat(controller.getPulse(null).getCode()).isEqualTo(403);
        assertThat(controller.getGlobalBenchmarkKline("usIXIC", "1y").getCode()).isEqualTo(403);

        // 2. 公开 Demo 可读（且 allowAi=false、跨市场日 K 只读不触发外部同步），但不可强制刷新/归档/全量同步
        setPrincipal(20L, "USER", User.ACCOUNT_DEMO);
        Result<PulseSnapshot> demoGet = controller.getPulse(List.of("512660"));
        assertThat(demoGet.getCode()).isEqualTo(200);
        assertThat(controller.getGlobalBenchmarkKline("usIXIC", "1y").getCode()).isEqualTo(200);
        assertThat(controller.refresh(null).getCode()).isEqualTo(403);
        assertThat(controller.archiveToday().getCode()).isEqualTo(403);
        assertThat(controller.syncAllGlobalBenchmarks(true).getCode()).isEqualTo(403);

        // 3. 管理员可读、可强制刷新、可手动归档、可触发全量日 K 同步
        setPrincipal(1L, "ADMIN", User.ACCOUNT_NORMAL);
        assertThat(controller.refresh(new MarketPulseDTO.RefreshRequest(List.of("512660"))).getCode())
                .isEqualTo(200);
        assertThat(controller.archiveToday().getCode()).isEqualTo(200);
        assertThat(controller.syncAllGlobalBenchmarks(true).getCode()).isEqualTo(200);

        // 4. 定时入库令牌校验
        SecurityContextHolder.clearContext();
        assertThat(controller.ingestDaily("wrong-token", "r1").getCode()).isEqualTo(403);
        assertThat(controller.ingestDaily("secret-token-123", "r1").getCode()).isEqualTo(200);
    }

    private static void setPrincipal(Long userId, String role, String accountType) {
        UserPrincipal principal = new UserPrincipal(
                userId, "test@example.com", role, accountType, "", true
        );
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));
    }
}

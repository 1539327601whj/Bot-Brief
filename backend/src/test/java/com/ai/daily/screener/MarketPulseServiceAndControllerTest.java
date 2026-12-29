package com.ai.daily.screener;

import com.ai.daily.dto.Result;
import com.ai.daily.entity.User;
import com.ai.daily.marketflow.MarketFlowDTO;
import com.ai.daily.marketflow.MarketFlowRepository;
import com.ai.daily.screener.MarketPulseDTO.ArchiveOutcome;
import com.ai.daily.screener.MarketPulseDTO.PulseSnapshot;
import com.ai.daily.screener.MarketPulseDTO.ReportPreviewView;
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
import static org.mockito.Mockito.never;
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
        when(service.archiveDailyReportWithOutcome(anyString())).thenReturn(
                new ArchiveOutcome(true, MarketPulseDTO.ARCHIVE_SAVED, MarketPulseService.EDITION_MARKET_PULSE,
                        "2026-12-07", true, 16, "已归档"));
        when(service.previewDailyReport(any())).thenReturn(
                new ReportPreviewView("预览标题", "2026-12-07", "TRADING", "交易中",
                        "2026-12-07 10:30:00", "摘要", "## 预览", false, "盘中仅预览"));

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

        // 3. 管理员可读、可强制刷新、可预览参考日报、可手动归档、可触发全量日 K 同步
        setPrincipal(1L, "ADMIN", User.ACCOUNT_NORMAL);
        assertThat(controller.refresh(new MarketPulseDTO.RefreshRequest(List.of("512660"))).getCode())
                .isEqualTo(200);
        assertThat(controller.previewReport(null).getCode()).isEqualTo(200);
        assertThat(controller.archiveToday().getCode()).isEqualTo(200);
        assertThat(controller.syncAllGlobalBenchmarks(true).getCode()).isEqualTo(200);

        // 4. 定时入库令牌校验
        SecurityContextHolder.clearContext();
        assertThat(controller.ingestDaily("wrong-token", "r1").getCode()).isEqualTo(403);
        assertThat(controller.ingestDaily("secret-token-123", "r1").getCode()).isEqualTo(200);
    }

    @Test
    void enforcesOfficialArchiveGatesSentinelIsolationFallbackNetFlowAndCustomCodeLimits() {
        MarketPulseClient client = mock(MarketPulseClient.class);
        AiClientService ai = mock(AiClientService.class);
        ReportService reportService = mock(ReportService.class);
        MarketPulseJournalService journal = mock(MarketPulseJournalService.class);
        SectorMoneyFlowService sectorFlow = mock(SectorMoneyFlowService.class);
        MarketFlowRepository flowRepo = mock(MarketFlowRepository.class);
        IndexFundPool pool = new IndexFundPool(new ClassPathResource("screener/index-pool.json"));

        // 1) 盘中 10:30：归档被 NOT_CLOSED 拦截，盘中预览只读且不写库/不写账本；昨日资金流回退不冒充今日实时
        Clock intradayClock = Clock.fixed(Instant.parse("2026-12-08T02:30:00Z"), SHANGHAI); // 周二 10:30
        LocalDateTime qt1030 = LocalDateTime.of(2026, 12, 8, 10, 30);
        when(client.fetchQuotes(anyList(), anyList())).thenReturn(Map.of(
                "sh000001", new RawQuote("sh000001", "000001", "上证指数",
                        new BigDecimal("3610.00"), new BigDecimal("3600.00"),
                        new BigDecimal("10.00"), new BigDecimal("0.28"),
                        new BigDecimal("210000000000"), null, qt1030, "tencent"),
                "sh512480", new RawQuote("sh512480", "512480", "半导体ETF",
                        new BigDecimal("1.050"), new BigDecimal("1.028"),
                        new BigDecimal("0.022"), new BigDecimal("2.14"),
                        new BigDecimal("1200000000"), new BigDecimal("24500000000"), qt1030, "tencent")
        ));
        when(client.fetchMarketBreadthAndFlow(anyList()))
                .thenReturn(new RawBreadthFlow(2200, 2800, 120, null, "财联社"));
        when(client.fetchSina7x24Feed(anyList())).thenReturn(List.of());
        when(client.fetchEastMoneyNewsWithContent(anyString(), anyInt())).thenReturn(List.of());
        when(sectorFlow.getLiveTotalNetSummarySafe()).thenReturn(
                new SectorMoneyFlowService.LiveTotalNetSummary(
                        new BigDecimal("-18650000000"),
                        LocalDate.of(2026, 12, 7),
                        LocalDateTime.of(2026, 12, 7, 15, 5),
                        SectorMoneyFlowService.LIVE_NET_STATUS_FALLBACK_HISTORY,
                        true,
                        "新浪节点尚未切换至今日，按昨日收盘参考展示"));
        when(flowRepo.findRecentMarketDays(anyInt())).thenReturn(List.of());

        MarketPulseService intradaySvc = new MarketPulseService(
                client, pool, null, null, null, journal, null, null, sectorFlow, flowRepo,
                ai, reportService, 5, 10, 10000, true, intradayClock);

        ArchiveOutcome intradayArchive = intradaySvc.archiveDailyReportWithOutcome("manual-admin");
        assertThat(intradayArchive.saved()).isFalse();
        assertThat(intradayArchive.status()).isEqualTo(MarketPulseDTO.ARCHIVE_NOT_CLOSED);
        verify(reportService, never()).saveReport(any(), anyString(), anyString(), anyString(), anyString(), anyString());
        verify(journal, never()).recordSignalsIfAbsent(any(), anyList());

        ReportPreviewView preview = intradaySvc.previewDailyReport(List.of());
        assertThat(preview.canFinalizeArchive()).isFalse();
        assertThat(preview.markdown()).contains("当日实时资金流暂缺").doesNotContain("大盘主力资金净流向**：-186.50 亿");

        PulseSnapshot intradaySnap = intradaySvc.snapshot(List.of(), false, false);
        assertThat(intradaySnap.overview().netInflowYi()).isNull();
        assertThat(intradaySnap.overview().netInflowStatus()).isEqualTo("FALLBACK_HISTORY");
        assertThat(intradaySnap.overview().netInflowReferenceYi()).isEqualByComparingTo("-186.50");
        assertThat(intradaySnap.overview().turnover().historicalFallback()).isTrue();
        assertThat(intradaySnap.overview().turnover().temperatureLabel()).isNull();

        // 2) 周末（周六）：归档返回 NON_TRADING_DAY，普通刷新绝不写回测信号
        Clock weekendClock = Clock.fixed(Instant.parse("2026-12-12T08:00:00Z"), SHANGHAI); // 周六 16:00
        MarketPulseService weekendSvc = new MarketPulseService(
                client, pool, null, null, null, journal, null, null, sectorFlow, flowRepo,
                ai, reportService, 5, 10, 10000, true, weekendClock);
        assertThat(weekendSvc.archiveDailyReportWithOutcome("manual-admin").status())
                .isEqualTo(MarketPulseDTO.ARCHIVE_NON_TRADING_DAY);
        weekendSvc.snapshot(List.of(), true, true);
        verify(journal, never()).recordSignalsIfAbsent(any(), anyList());

        // 3) 15:00:20 盘中哨兵运行（allowAi=false）：即使市场状态已 CLOSED，也不得抢跑写入默认池信号
        Clock sentinel150020 = Clock.fixed(Instant.parse("2026-12-08T07:00:20Z"), SHANGHAI); // 15:00:20
        LocalDateTime qtClose = LocalDateTime.of(2026, 12, 8, 15, 0, 0);
        when(client.fetchQuotes(anyList(), anyList())).thenReturn(Map.of(
                "sh000001", new RawQuote("sh000001", "000001", "上证指数",
                        new BigDecimal("3620.00"), new BigDecimal("3600.00"),
                        new BigDecimal("20.00"), new BigDecimal("0.56"),
                        new BigDecimal("700000000000"), null, qtClose, "tencent"),
                "sz399001", new RawQuote("sz399001", "399001", "深证成指",
                        new BigDecimal("10700.00"), new BigDecimal("10600.00"),
                        new BigDecimal("100.00"), new BigDecimal("0.94"),
                        new BigDecimal("820000000000"), null, qtClose, "tencent"),
                "sh512480", new RawQuote("sh512480", "512480", "半导体ETF",
                        new BigDecimal("1.060"), new BigDecimal("1.028"),
                        new BigDecimal("0.032"), new BigDecimal("3.11"),
                        new BigDecimal("2500000000"), new BigDecimal("24500000000"), qtClose, "tencent")
        ));
        MarketPulseService closeSvc = new MarketPulseService(
                client, pool, null, null, null, journal, null, null, sectorFlow, flowRepo,
                ai, reportService, 5, 10, 10000, true, sentinel150020);
        closeSvc.snapshot(List.of(), false, false);
        verify(journal, never()).recordSignalsIfAbsent(any(), anyList());

        // 4) 正式收盘归档：首次成功写入日报和回测账本（runId 带业务日期防跨日误撞），二次触发返回 ALREADY_FINALIZED
        when(reportService.publicReportExists(MarketPulseService.EDITION_MARKET_PULSE, LocalDate.of(2026, 12, 8)))
                .thenReturn(false)
                .thenReturn(true);
        when(reportService.saveReport(eq(LocalDate.of(2026, 12, 8)), eq(MarketPulseService.EDITION_MARKET_PULSE),
                anyString(), anyString(), anyString(), eq("manual-admin-2026-12-08")))
                .thenReturn(true);
        when(journal.recordSignalsIfAbsent(eq(LocalDate.of(2026, 12, 8)), anyList())).thenReturn(1);

        ArchiveOutcome firstOfficial = closeSvc.archiveDailyReportWithOutcome("manual-admin");
        assertThat(firstOfficial.saved()).isTrue();
        assertThat(firstOfficial.status()).isEqualTo(MarketPulseDTO.ARCHIVE_SAVED);
        assertThat(firstOfficial.journalRecorded()).isTrue();
        assertThat(firstOfficial.journalCount()).isEqualTo(1);

        // 模拟重启后的新实例检查 DB 持久化幂等：直接返回 ALREADY_FINALIZED
        MarketPulseService restartedSvc = new MarketPulseService(
                client, pool, null, null, null, journal, null, null, sectorFlow, flowRepo,
                ai, reportService, 5, 10, 10000, true, sentinel150020);
        ArchiveOutcome secondOfficial = restartedSvc.archiveDailyReportWithOutcome("manual-admin");
        assertThat(secondOfficial.saved()).isFalse();
        assertThat(secondOfficial.status()).isEqualTo(MarketPulseDTO.ARCHIVE_ALREADY_FINALIZED);

        // 5) 15:35 但上证指数缺少 quoteTime（行情未就绪）：返回 DATA_NOT_READY
        when(reportService.publicReportExists(MarketPulseService.EDITION_MARKET_PULSE, LocalDate.of(2026, 12, 9)))
                .thenReturn(false);
        when(client.fetchQuotes(anyList(), anyList())).thenReturn(Map.of(
                "sh000001", new RawQuote("sh000001", "000001", "上证指数",
                        new BigDecimal("3620.00"), new BigDecimal("3600.00"),
                        new BigDecimal("20.00"), new BigDecimal("0.56"),
                        new BigDecimal("700000000000"), null, null, "tencent")
        ));
        Clock nextDayClose = Clock.fixed(Instant.parse("2026-12-09T07:35:00Z"), SHANGHAI);
        MarketPulseService notReadySvc = new MarketPulseService(
                client, pool, null, null, null, journal, null, null, sectorFlow, flowRepo,
                ai, reportService, 5, 10, 10000, true, nextDayClose);
        assertThat(notReadySvc.archiveDailyReportWithOutcome("poller-2026-12-09").status())
                .isEqualTo(MarketPulseDTO.ARCHIVE_DATA_NOT_READY);

        // 6) 自选超过 15 只：先排除全部 16 只默认池（含 562500），再截断并返回 truncatedCustomCodes
        List<String> mixedCodes = new java.util.ArrayList<>();
        mixedCodes.add("510300"); // 默认池
        mixedCodes.add("562500"); // 默认池第 16 只机器人 ETF
        for (int i = 0; i < 17; i++) {
            mixedCodes.add("51" + (1100 + i));
        }
        MarketPulseService.NormalizedCustomCodes norm = MarketPulseService.normalizeCustomCodesWithMeta(mixedCodes);
        assertThat(norm.accepted()).hasSize(15).doesNotContain("510300", "562500");
        assertThat(norm.truncated()).containsExactly("511115", "511116");
    }

    private static void setPrincipal(Long userId, String role, String accountType) {
        UserPrincipal principal = new UserPrincipal(
                userId, "test@example.com", role, accountType, "", true
        );
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));
    }
}

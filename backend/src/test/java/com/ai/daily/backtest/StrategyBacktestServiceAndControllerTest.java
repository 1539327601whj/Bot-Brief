package com.ai.daily.backtest;

import com.ai.daily.backtest.StrategyBacktestDTO.AiGenerateRequest;
import com.ai.daily.backtest.StrategyBacktestDTO.AiGenerateResponse;
import com.ai.daily.backtest.StrategyBacktestDTO.BootstrapView;
import com.ai.daily.backtest.StrategyBacktestDTO.FeeConfig;
import com.ai.daily.backtest.StrategyBacktestDTO.RunBacktestRequest;
import com.ai.daily.backtest.StrategyBacktestDTO.RunDetail;
import com.ai.daily.backtest.StrategyBacktestDTO.SaveStrategyRequest;
import com.ai.daily.backtest.StrategyBacktestDTO.ValidateRequest;
import com.ai.daily.backtest.StrategyBacktestDTO.ValidateResult;
import com.ai.daily.dto.Result;
import com.ai.daily.entity.EtfPriceHistory;
import com.ai.daily.entity.MarketValuationHistory;
import com.ai.daily.entity.User;
import com.ai.daily.screener.IndexFundPool;
import com.ai.daily.screener.v2.EtfLiveKlineService;
import com.ai.daily.security.UserPrincipal;
import com.ai.daily.service.AiClientService;
import com.ai.daily.service.EtfPriceHistoryService;
import com.ai.daily.service.MarketValuationHistoryService;
import com.ai.daily.warehouse.WarehouseRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class StrategyBacktestServiceAndControllerTest {

    @AfterEach
    void clearSecurity() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void endToEndSandboxValidationExecutionAndAiGeneration() {
        ObjectMapper mapper = new ObjectMapper();
        PythonSandboxExecutor sandbox = new PythonSandboxExecutor(mapper, "", 15);
        WarehouseRepository warehouseRepo = mock(WarehouseRepository.class);
        EtfPriceHistoryService etfHistoryService = mock(EtfPriceHistoryService.class);
        EtfLiveKlineService liveKlineService = mock(EtfLiveKlineService.class);
        MarketValuationHistoryService valuationService = mock(MarketValuationHistoryService.class);
        IndexFundPool pool = new IndexFundPool(new ClassPathResource("screener/index-pool.json"));
        BacktestRepository backtestRepo = mock(BacktestRepository.class);
        AiClientService aiClient = mock(AiClientService.class);

        when(warehouseRepo.findInstrumentByRaw(anyString(), anyString())).thenReturn(Optional.empty());
        when(warehouseRepo.pricesBetween(anyString(), anyString(), any(), any())).thenReturn(List.of());
        when(etfHistoryService.latestBatch(anyList(), any(), eq("QFQ")))
                .thenAnswer(inv -> {
                    @SuppressWarnings("unchecked")
                    List<String> codes = inv.getArgument(0);
                    return buildSyntheticHistory(codes.get(0));
                });
        when(valuationService.historyBetween(anyString(), anyString(), any(), any()))
                .thenReturn(buildSyntheticValuation());
        when(backtestRepo.insertRun(any(), anyLong(), anyString(), anyString(), anyString(),
                anyString(), anyString(), anyString(), anyString(), any(), any(), any(),
                anyString(), anyString(), any(), any(), any(), anyInt()))
                .thenReturn(101L);

        BacktestDataService dataService = new BacktestDataService(
                warehouseRepo, etfHistoryService, liveKlineService, valuationService, pool);
        StrategyBacktestService service = new StrategyBacktestService(
                sandbox, dataService, backtestRepo, aiClient, mapper, "sk-test-key");

        // 1. Bootstrap 返回 4 套实战模板与外部 AI 提示词规范
        BootstrapView boot = service.bootstrap(true, false);
        assertThat(boot.canExecute()).isTrue();
        assertThat(boot.aiAvailable()).isTrue();
        assertThat(boot.templates()).hasSize(4);
        assertThat(boot.aiPromptSpec()).contains("STRATEGY_META").contains("on_bar");
        assertThat(boot.recommendedEtfs()).isNotEmpty();

        // 2. AST 安全拦截危险代码并定位行号
        ValidateResult bad = service.validateCode("import os\ndef on_bar(ctx):\n    pass\n");
        assertThat(bad.valid()).isFalse();
        assertThat(bad.line()).isEqualTo(1);
        assertThat(bad.error()).contains("禁止导入模块");

        // 3. 真实启动零凭据 Python 沙箱子进程运行内置模板 1
        var tpl = boot.templates().get(0);
        RunDetail detail = service.runBacktest(1L, new RunBacktestRequest(
                null,
                tpl.name(),
                tpl.code(),
                tpl.symbols(),
                tpl.benchmark(),
                "2024-06-03",
                "2025-06-03",
                BigDecimal.valueOf(100_000),
                "NEXT_OPEN",
                tpl.params(),
                FeeConfig.defaults()
        ));
        assertThat(detail.status()).isEqualTo("SUCCESS");
        assertThat(detail.id()).isEqualTo(101L);
        assertThat(detail.metrics()).containsKeys("totalReturnPct", "cagrPct", "maxDrawdownPct", "sharpeRatio");
        assertThat(detail.report()).containsKeys("equityCurve", "trades", "yearlyReturns", "symbolSeries");
        // 本地数据充足时不应触发额外外呼
        verify(liveKlineService, never()).fetchAndStore(any(), anyString(), anyBoolean());

        // 4. AI 辅助生成策略代码并自动通过 AST 校验与违规词清洗
        when(aiClient.chat(anyList(), anyDouble(), anyInt(), anyInt())).thenReturn("""
                该策略基于均线趋势持仓，历史表现稳健，不设目标价。
                ```python
                STRATEGY_META = {
                    "name": "AI 均线测试策略",
                    "symbols": ["510300"],
                    "benchmark": "510300",
                    "params": {"ma_len": 20}
                }
                def on_bar(ctx):
                    px = ctx.price("510300")
                    ma = ctx.ma("510300", int(ctx.params.get("ma_len", 20)))
                    if px is not None and ma is not None:
                        if px > ma and not ctx.has_position("510300"):
                            ctx.order_target_percent("510300", 0.95, reason="站上均线")
                        elif px < ma and ctx.has_position("510300"):
                            ctx.close_position("510300", reason="跌破均线")
                ```
                """);
        AiGenerateResponse aiResp = service.generateCodeWithAi(
                new AiGenerateRequest("写一个沪深300的20日均线择时策略", null, List.of("510300")));
        assertThat(aiResp.valid()).isTrue();
        assertThat(aiResp.explanation()).doesNotContain("目标价");
        assertThat(aiResp.meta()).containsEntry("name", "AI 均线测试策略");
    }

    @Test
    void controllerStrictlySeparatesAdminDemoAndNormalAccounts() {
        StrategyBacktestService service = mock(StrategyBacktestService.class);
        when(service.bootstrap(anyBoolean(), anyBoolean())).thenAnswer(inv -> {
            boolean admin = inv.getArgument(0);
            boolean demo = inv.getArgument(1);
            return new BootstrapView(List.of(), "spec", List.of(), admin, demo && !admin, admin,
                    FeeConfig.defaults(), demo ? DemoBacktestFixtures.buildSampleRun(null) : null);
        });

        StrategyBacktestController controller = new StrategyBacktestController(service, mock(PaperTradingService.class));

        // 1. 普通非管理员账号完全不可访问投研回测实验室
        setPrincipal(10L, "USER", User.ACCOUNT_NORMAL);
        assertThat(controller.bootstrap().getCode()).isEqualTo(403);
        assertThat(controller.run(null).getCode()).isEqualTo(403);

        // 2. 公开 Demo 账号可只读打开 bootstrap 查看静态演示，但一切代码校验/运行/保存/AI生成均 403 硬拦截
        setPrincipal(20L, "USER", User.ACCOUNT_DEMO);
        Result<BootstrapView> demoBoot = controller.bootstrap();
        assertThat(demoBoot.getCode()).isEqualTo(200);
        assertThat(demoBoot.getData().demoReadOnly()).isTrue();
        assertThat(demoBoot.getData().demoSampleRun()).isNotNull();
        assertThat(controller.listStrategies().getData()).isEmpty();
        assertThat(controller.listRuns(null, 10).getData()).isEmpty();

        assertThat(controller.validate(new ValidateRequest("def on_bar(ctx): pass")).getCode()).isEqualTo(403);
        assertThat(controller.run(mock(RunBacktestRequest.class)).getCode()).isEqualTo(403);
        assertThat(controller.saveStrategy(mock(SaveStrategyRequest.class)).getCode()).isEqualTo(403);
        assertThat(controller.deleteStrategy(1L).getCode()).isEqualTo(403);
        assertThat(controller.aiGenerate(new AiGenerateRequest("test", null, null)).getCode()).isEqualTo(403);
        assertThat(controller.togglePaperTrading(1L, true).getCode()).isEqualTo(403);
        assertThat(controller.runPaperCheck(1L, false).getCode()).isEqualTo(403);
        verify(service, never()).runBacktest(anyLong(), any());
        verify(service, never()).validateCode(anyString());

        // 3. 管理员账号可正常校验与执行
        setPrincipal(1L, "ADMIN", User.ACCOUNT_NORMAL);
        when(service.validateCode(anyString()))
                .thenReturn(new ValidateResult(true, java.util.Map.of(), false, 1, List.of(), null, null));
        assertThat(controller.validate(new ValidateRequest("def on_bar(ctx): pass")).getCode()).isEqualTo(200);
    }

    private static List<EtfPriceHistory> buildSyntheticHistory(String code) {
        List<EtfPriceHistory> list = new ArrayList<>();
        LocalDate d = LocalDate.of(2023, 1, 3);
        LocalDate end = LocalDate.of(2025, 6, 10);
        int idx = 0;
        double base = "513100".equals(code) ? 1.15 : "518880".equals(code) ? 4.50 : 3.60;
        while (!d.isAfter(end)) {
            if (d.getDayOfWeek() != DayOfWeek.SATURDAY && d.getDayOfWeek() != DayOfWeek.SUNDAY) {
                double px = base * Math.exp(0.0004 * idx + 0.05 * Math.sin(idx / 16.0 + code.hashCode() % 5));
                EtfPriceHistory row = new EtfPriceHistory();
                row.setFundCode(code);
                row.setFundName("ETF-" + code);
                row.setTradeDate(d);
                row.setOpen(BigDecimal.valueOf(px * 0.998));
                row.setHigh(BigDecimal.valueOf(px * 1.005));
                row.setLow(BigDecimal.valueOf(px * 0.994));
                row.setClose(BigDecimal.valueOf(px));
                row.setAdjustmentType("QFQ");
                row.setSource("腾讯前复权日线");
                row.setFetchedAt(LocalDateTime.of(2025, 6, 10, 16, 0));
                list.add(row);
                idx++;
            }
            d = d.plusDays(1);
        }
        return list;
    }

    private static List<MarketValuationHistory> buildSyntheticValuation() {
        List<MarketValuationHistory> out = new ArrayList<>();
        LocalDate d = LocalDate.of(2023, 1, 3);
        for (int i = 0; i < 300; i++) {
            MarketValuationHistory v = new MarketValuationHistory();
            v.setIndexCode("SH000300");
            v.setTradeDate(d.plusDays(i * 2L));
            v.setPeTtm(BigDecimal.valueOf(12.0 + Math.sin(i / 20.0)));
            v.setPb(BigDecimal.valueOf(1.35));
            v.setDividendYield(BigDecimal.valueOf(2.8));
            v.setPePercentile(BigDecimal.valueOf(40.0 + 25.0 * Math.sin(i / 20.0)));
            out.add(v);
        }
        return out;
    }

    private static void setPrincipal(Long userId, String role, String accountType) {
        UserPrincipal principal = new UserPrincipal(
                userId, "user@example.com", role, accountType, "", true
        );
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));
    }
}

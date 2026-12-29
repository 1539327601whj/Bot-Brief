package com.ai.daily.screener;

import com.ai.daily.controller.WarehouseHealthController;
import com.ai.daily.dto.Result;
import com.ai.daily.screener.v2.OnDemandSyncService;
import com.ai.daily.security.UserPrincipal;
import com.ai.daily.warehouse.InstrumentCode;
import com.ai.daily.warehouse.SharedRateLimitStore;
import com.ai.daily.warehouse.WarehouseHealthService;
import com.ai.daily.warehouse.WarehouseProperties;
import com.ai.daily.warehouse.WarehouseRepository;
import com.ai.daily.warehouse.WarehouseRows;
import com.ai.daily.warehouse.WarehouseSchemaGuard;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DataFetchOptimizationTest {

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void screenerCacheOffHoursEtfQuotesReuseAcrossEveningAndWeekendOnly() {
        ScreenerCache cache = new ScreenerCache(15, 20, 60, 10);
        Map<String, MarketDataClient.EtfQuote> quotes = Map.of(
                "510300", new MarketDataClient.EtfQuote(
                        "510300", "沪深300ETF", new BigDecimal("4.10"), BigDecimal.ZERO,
                        new BigDecimal("100000000"), new BigDecimal("200000000000"),
                        null, null, MarketDataClient.PROVIDER_EASTMONEY));

        // 盘中不写休市缓存
        LocalDateTime fridayMorning = LocalDateTime.of(2026, 12, 4, 10, 30);
        cache.putEtfQuotes(quotes, fridayMorning);
        assertThat(cache.etfQuotesOffHours(fridayMorning.plusMinutes(5))).isEmpty();

        // 周五 16:00 写入，周六与周一 09:15 均命中缓存，周一 09:20 开盘失效
        LocalDateTime fridayEvening = LocalDateTime.of(2026, 12, 4, 16, 0);
        cache.putEtfQuotes(quotes, fridayEvening);
        assertThat(cache.etfQuotesOffHours(LocalDateTime.of(2026, 12, 5, 14, 0))).isPresent();
        assertThat(cache.etfQuotesOffHours(LocalDateTime.of(2026, 12, 7, 9, 15))).isPresent();
        assertThat(cache.etfQuotesOffHours(LocalDateTime.of(2026, 12, 7, 9, 20))).isEmpty();
    }

    @Test
    void sharedRateLimitStoreUnifiesDomainFamilyCooldownKeysWithPython() {
        assertThat(SharedRateLimitStore.lane("eastmoney")).isEqualTo("eastmoney:interactive");
        assertThat(SharedRateLimitStore.lane("eastmoney-kline")).isEqualTo("eastmoney:push2his");
        assertThat(SharedRateLimitStore.lane("eastmoney-datacenter")).isEqualTo("eastmoney:datacenter-web");
        assertThat(SharedRateLimitStore.cooldownKeys("eastmoney"))
                .containsExactly("eastmoney:interactive", "eastmoney:push2");

        WarehouseProperties props = new WarehouseProperties();
        props.setSharedRateLimitEnabled(true);
        props.setSharedCooldownCacheMs(0);
        WarehouseRepository repo = mock(WarehouseRepository.class);
        when(repo.cooldownState("eastmoney:interactive")).thenReturn(Optional.empty());
        when(repo.cooldownState("eastmoney:push2"))
                .thenReturn(Optional.of(new WarehouseRepository.CooldownState(
                        "eastmoney:push2", true, 120_000L, "python push2 429")));

        SharedRateLimitStore store = new SharedRateLimitStore(props, repo);
        Optional<SharedRateLimitStore.CooldownInfo> info = store.cooldown("eastmoney");
        assertThat(info).isPresent();
        assertThat(info.get().cooling()).isTrue();
        assertThat(info.get().remainingMs()).isEqualTo(120_000L);

        store.enterCooldown("eastmoney-kline", 600, "kline throttled");
        verify(repo).enterCooldown("eastmoney:push2his", 600, "kline throttled");
    }

    @Test
    void saveWarehouseStockBarsRespectsSingleSourceLock() {
        WarehouseRepository repo = mock(WarehouseRepository.class);
        WarehouseSchemaGuard guard = mock(WarehouseSchemaGuard.class);
        when(guard.isReady()).thenReturn(true);
        EtfResearch research = new EtfResearch(repo, guard);

        List<PricePositionCalculator.Bar> bars = new ArrayList<>();
        LocalDate d = LocalDate.of(2026, 1, 2);
        for (int i = 0; i < 80; i++) {
            bars.add(new PricePositionCalculator.Bar(d.plusDays(i), BigDecimal.valueOf(10 + i * 0.1)));
        }

        // 已锁定 eastmoney-kline 时，拒绝混写 tencent-kline
        when(repo.existingPriceSources("STOCK:600519", "QFQ")).thenReturn(List.of("eastmoney-kline"));
        int skipped = research.saveWarehouseStockBars("600519", bars, AltQuoteSource.PROVIDER_TENCENT);
        assertThat(skipped).isZero();
        verify(repo, never()).upsertPrices(anyList());

        // 未锁源时正常沉淀写入
        when(repo.existingPriceSources("STOCK:000333", "QFQ")).thenReturn(List.of());
        int saved = research.saveWarehouseStockBars("000333", bars, AltQuoteSource.PROVIDER_TENCENT);
        assertThat(saved).isEqualTo(80);
        verify(repo).upsertPrices(anyList());
    }

    @Test
    void stockValuationClientBuildsIncrementalRecentHistoryUrl() {
        String url = StockValuationClient.historyUrl("600519", 40);
        assertThat(url).contains("pageSize=40");
        assertThat(url).contains("filter=(SECURITY_CODE=600519)");
    }

    @Test
    void onDemandSyncUsesIncrementalKlineAndValuationWhenLongLocalHistoryExists() {
        MarketDataClient marketDataClient = mock(MarketDataClient.class);
        AltQuoteSource altQuoteSource = mock(AltQuoteSource.class);
        StockValuationClient valuationClient = mock(StockValuationClient.class);
        StockFinancialClient financialClient = mock(StockFinancialClient.class);
        WarehouseRepository repo = mock(WarehouseRepository.class);
        ScreenerCache cache = new ScreenerCache(15, 20, 60, 10);
        WarehouseProperties props = new WarehouseProperties();
        props.setOnDemandEnabled(true);
        props.setCoreBudgetMs(3500);
        IndexFundPool pool = new IndexFundPool(new ClassPathResource("screener/index-pool.json"));

        LocalDate today = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"));
        LocalDate tenDaysAgo = today.minusDays(10);

        StockRow quote = new StockRow();
        quote.setCode("600519");
        quote.setName("贵州茅台");
        quote.setPrice(new BigDecimal("1520.00"));
        when(marketDataClient.fetchQuotes(List.of("1.600519"))).thenReturn(Map.of("600519", quote));

        when(repo.latestPriceDate("STOCK:600519")).thenReturn(tenDaysAgo.toString());
        when(repo.latestPriceDate("ETF:510300")).thenReturn(today.toString());
        when(repo.countPrices("STOCK:600519")).thenReturn(1500L);
        when(repo.existingPriceSources("STOCK:600519", "QFQ")).thenReturn(List.of("eastmoney-kline"));
        when(marketDataClient.fetchKlineRows(eq("1.600519"), eq(90)))
                .thenReturn(MarketDataClient.KlineRowsOutcome.ok(List.of(
                        new MarketDataClient.KlineRow(today, new BigDecimal("1510"), new BigDecimal("1530"),
                                new BigDecimal("1500"), new BigDecimal("1520"),
                                new BigDecimal("1000"), null, null, null))));

        when(repo.latestValuation(eq("STOCK:600519"), anyString()))
                .thenReturn(Optional.of(new WarehouseRows.ValuationPoint(
                        "STOCK:600519", tenDaysAgo, new BigDecimal("21.0"), new BigDecimal("7.5"),
                        null, null, new BigDecimal("1500"), null,
                        StockProspectRules.VALUATION_SOURCE, LocalDateTime.now())));
        when(repo.countValuations("STOCK:600519", StockProspectRules.VALUATION_SOURCE)).thenReturn(1200L);
        when(valuationClient.fetchRecentHistory("600519", 40))
                .thenReturn(new StockValuationClient.History("600519", "贵州茅台",
                        List.of(new StockValuationClient.Point(today, new BigDecimal("21.5"),
                                new BigDecimal("7.6"), new BigDecimal("1520"))),
                        1, null));

        WarehouseRows.FinancialReport freshFin = new WarehouseRows.FinancialReport(
                "600519", today.minusMonths(2), "Q3", today.minusMonths(1), today.minusMonths(1),
                BigDecimal.TEN, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE,
                BigDecimal.TEN, BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ONE,
                BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ONE, BigDecimal.TEN, BigDecimal.ONE,
                null, null, null, null, StockFinancialClient.SOURCE_FINANCIAL, LocalDateTime.now());
        when(repo.financialsAvailableAsOf(eq("600519"), any(), anyInt())).thenReturn(List.of(freshFin));
        when(repo.moneyflow("600519", 1)).thenReturn(List.of());

        OnDemandSyncService svc = new OnDemandSyncService(
                marketDataClient, altQuoteSource, valuationClient, financialClient, repo, cache, props, pool);

        svc.sync(InstrumentCode.stock("600519", "SH"), null);

        // 走增量 90 根日线 & 40 条估值，绝不重拉 2600 根 / 5000 条全量
        verify(marketDataClient).fetchKlineRows("1.600519", 90);
        verify(valuationClient).fetchRecentHistory("600519", 40);
        verify(valuationClient, never()).fetchHistory(anyString());
    }

    @Test
    void warehouseHealthControllerEnforcesAdminRoleAndReturnsSummary() {
        WarehouseHealthService healthService = mock(WarehouseHealthService.class);
        WarehouseHealthService.HealthSummary sample = new WarehouseHealthService.HealthSummary(
                "2026-12-07 22:00:00", true, 47, 45, 41, 41, 38,
                5500, 1700, 120, 150, 220, "2026-12-07", "2026-12-07",
                Map.of("PENDING", 0L, "DONE", 10L), List.of());
        when(healthService.summarize()).thenReturn(sample);
        WarehouseHealthController controller = new WarehouseHealthController(healthService);

        // 未登录 / 非管理员返回 403
        Result<WarehouseHealthService.HealthSummary> denied = controller.health();
        assertThat(denied.getCode()).isEqualTo(403);

        // 管理员正常返回
        UserPrincipal principal = new UserPrincipal(1L, "admin@brief.ai", "ADMIN", "NORMAL", "x", true);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));

        Result<WarehouseHealthService.HealthSummary> ok = controller.health();
        assertThat(ok.getCode()).isEqualTo(200);
        assertThat(ok.getData().poolEtfFiveYearReady()).isEqualTo(45);

        // AI 用量统计接口同样执行管理员鉴权
        com.ai.daily.service.AiUsageTracker tracker = new com.ai.daily.service.AiUsageTracker(
                new java.math.BigDecimal("0.20"),
                new java.math.BigDecimal("2.00"),
                new java.math.BigDecimal("3.00"));
        tracker.record("chat", true, "none", 420, 1000, 200, 500, 500);
        WarehouseHealthController withTracker = new WarehouseHealthController(healthService, tracker);
        assertThat(withTracker.aiUsage(7).getCode()).isEqualTo(200);
        assertThat(withTracker.aiUsage(7).getData().total().calls()).isEqualTo(1);

        SecurityContextHolder.clearContext();
        assertThat(withTracker.aiUsage(7).getCode()).isEqualTo(403);
    }
}

package com.ai.daily.marketflow;

import com.ai.daily.dto.Result;
import com.ai.daily.marketflow.MarketFlowDTO.*;
import com.ai.daily.security.UserPrincipal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MarketFlowServiceAndControllerTest {

    @AfterEach
    void clearSecurity() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void demoCanReadDashboardButCannotTriggerSync() {
        MarketFlowService service = mock(MarketFlowService.class);
        LedgerDashboard stub = new LedgerDashboard(
                null, null, null, null,
                new LedgerStatus("2026-12-15 16:00:00", 10, 5, 10, 10, true, List.of()),
                MarketFlowRules.DISCLAIMER
        );
        when(service.dashboard(anyInt())).thenReturn(stub);
        when(service.syncAll(anyBoolean())).thenReturn(new SyncReport(
                "2026-12-15 16:00:00", false, 10, true, 10, 10, 80, 80, 160, 20, 6, List.of()));

        MarketFlowController controller = new MarketFlowController(service);

        // 普通账号禁止读取
        setAuth("USER", "NORMAL");
        Result<LedgerDashboard> userResp = controller.dashboard(120);
        assertThat(userResp.getCode()).isEqualTo(403);

        // 公开 Demo 可读账本但禁止触发同步
        setAuth("USER", "DEMO");
        Result<LedgerDashboard> demoDash = controller.dashboard(120);
        assertThat(demoDash.getCode()).isEqualTo(200);
        assertThat(demoDash.getData()).isNotNull();

        Result<SyncReport> demoSync = controller.sync(false);
        assertThat(demoSync.getCode()).isEqualTo(403);
        verify(service, never()).syncAll(anyBoolean());

        // 管理员可读写同步
        setAuth("ADMIN", "NORMAL");
        Result<SyncReport> adminSync = controller.sync(true);
        assertThat(adminSync.getCode()).isEqualTo(200);
        verify(service).syncAll(true);
    }

    @Test
    void marketEndpointRespectsPermissionsAndSkipsEtfAndSectorQueries() {
        MarketFlowService mockService = mock(MarketFlowService.class);
        MarketOverview stubMarket = new MarketOverview(
                "2021-09-17", "2026-12-30", null, null, null, null, null, null, null, null, 1250,
                "COOL", "缩量偏冷", null, null, null, null, null, null, null,
                null, null, null, null, null, null, null,
                null, null, null, null, null, List.of(), List.of()
        );
        when(mockService.marketOverview(1250)).thenReturn(stubMarket);
        MarketFlowController controller = new MarketFlowController(mockService);

        setAuth("USER", "NORMAL");
        assertThat(controller.marketOverview(1250).getCode()).isEqualTo(403);

        setAuth("USER", "DEMO");
        Result<MarketOverview> demoRes = controller.marketOverview(1250);
        assertThat(demoRes.getCode()).isEqualTo(200);
        assertThat(demoRes.getData().turnoverHistoryDays()).isEqualTo(1250);

        // 验证轻量 marketOverview 绝不触发 90 天 ETF 份额全表查询与行业拥挤度聚合查询
        MarketFlowRepository repo = mock(MarketFlowRepository.class);
        when(repo.findRecentMarketDays(anyInt())).thenReturn(List.of());
        when(repo.findDailyEtfNetFlowSum(org.mockito.ArgumentMatchers.anyCollection(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(java.util.Map.of());
        when(repo.findTopNIndustryShareByDate(org.mockito.ArgumentMatchers.any(), anyInt()))
                .thenReturn(java.util.Map.of());

        MarketFlowService realService = new MarketFlowService(repo, null, null, null);
        MarketOverview emptyOverview = realService.marketOverview(1250);
        assertThat(emptyOverview.series()).isEmpty();
        verify(repo, never()).findEtfShareFlowsSince(org.mockito.ArgumentMatchers.any());
        verify(repo, never()).findSectorFlowsSince(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    void buildsEtfOverviewAndSectorCrowdingAccurately() {
        MarketFlowService service = new MarketFlowService(null, null, null, null);

        List<EtfShareFlowRow> etfRows = List.of(
                new EtfShareFlowRow("510300", LocalDate.of(2026, 12, 13), "SSE", "300ETF",
                        new BigDecimal("59000000000"), null, new BigDecimal("4.00"), null,
                        new BigDecimal("3500000000"), "sse-official"),
                new EtfShareFlowRow("510300", LocalDate.of(2026, 12, 14), "SSE", "300ETF",
                        new BigDecimal("59500000000"), new BigDecimal("500000000"), new BigDecimal("4.00"),
                        new BigDecimal("2000000000"), new BigDecimal("4200000000"), "sse-official"),
                new EtfShareFlowRow("159915", LocalDate.of(2026, 12, 13), "SZSE", "创业板ETF",
                        new BigDecimal("63000000000"), null, new BigDecimal("2.30"), null,
                        new BigDecimal("7000000000"), "szse-official"),
                new EtfShareFlowRow("159915", LocalDate.of(2026, 12, 14), "SZSE", "创业板ETF",
                        new BigDecimal("62500000000"), new BigDecimal("-500000000"), new BigDecimal("2.30"),
                        new BigDecimal("-1150000000"), new BigDecimal("7100000000"), "szse-official")
        );

        EtfFlowOverview etfView = service.buildEtfFlowOverview(etfRows);
        assertThat(etfView.trackedCount()).isEqualTo(2);
        assertThat(etfView.validFlowCount1D()).isEqualTo(2);
        assertThat(etfView.totalEstNetFlow1D()).isEqualByComparingTo("850000000");
        assertThat(etfView.topInflows()).extracting(EtfFlowItem::etfCode).containsExactly("510300");
        assertThat(etfView.topOutflows()).extracting(EtfFlowItem::etfCode).containsExactly("159915");
        assertThat(etfView.sseLatestDate()).isEqualTo("2026-12-14");
        assertThat(etfView.szseLatestDate()).isEqualTo("2026-12-14");

        // 验证行业拥挤度排序与分位计算
        List<SectorFlowRecord> sectorRows = new java.util.ArrayList<>();
        LocalDate baseDate = LocalDate.of(2026, 11, 1);
        for (int i = 0; i < 25; i++) {
            LocalDate d = baseDate.plusDays(i);
            BigDecimal semiShare = i == 24 ? new BigDecimal("14.50") : new BigDecimal("8.00");
            BigDecimal bankShare = i == 24 ? new BigDecimal("3.00") : new BigDecimal("6.50");
            sectorRows.add(new SectorFlowRecord(d, MarketFlowRules.SCOPE_A_INDUSTRY, "半导体",
                    40, new BigDecimal("90000000000"), semiShare, new BigDecimal("4.2"),
                    new BigDecimal("1.8"), 30, 10, new BigDecimal("3000000000000"), "screener-prefetch"));
            sectorRows.add(new SectorFlowRecord(d, MarketFlowRules.SCOPE_A_INDUSTRY, "银行",
                    35, new BigDecimal("25000000000"), bankShare, new BigDecimal("0.6"),
                    new BigDecimal("-0.3"), 10, 25, new BigDecimal("8000000000000"), "screener-prefetch"));
        }
        SectorCrowdingOverview sectorView = service.buildSectorCrowding(
                MarketFlowRules.SCOPE_A_INDUSTRY, "A股细分行业", sectorRows);
        assertThat(sectorView.historyDays()).isEqualTo(25);
        assertThat(sectorView.topCrowded().get(0).sectorName()).isEqualTo("半导体");
        assertThat(sectorView.topCrowded().get(0).crowdingCode()).isEqualTo("EXTREME_HOT");
        assertThat(sectorView.topCold().get(0).sectorName()).isEqualTo("银行");
        assertThat(sectorView.topCold().get(0).crowdingCode()).isEqualTo("EXTREME_COLD");
    }

    @Test
    void buildsMultiDimensionalMarketOverviewAndFullHistoryPercentiles() {
        MarketFlowService service = new MarketFlowService(null, null, null, null);
        List<MarketFlowRow> rows = new java.util.ArrayList<>();
        java.util.Map<LocalDate, BigDecimal> broadFlows = new java.util.LinkedHashMap<>();
        java.util.Map<LocalDate, BigDecimal> hs300 = new java.util.LinkedHashMap<>();
        java.util.Map<LocalDate, BigDecimal> csi1000 = new java.util.LinkedHashMap<>();
        java.util.Map<LocalDate, BigDecimal> top5 = new java.util.LinkedHashMap<>();

        LocalDate base = LocalDate.of(2025, 1, 2);
        for (int i = 0; i < 270; i++) {
            LocalDate d = base.plusDays(i);
            BigDecimal totalAmt = BigDecimal.valueOf((10000L + i * 20L) * 100_000_000L);
            BigDecimal marginBuy = BigDecimal.valueOf((900L + i * 2L) * 100_000_000L);
            rows.add(new MarketFlowRow(
                    d,
                    totalAmt.multiply(new BigDecimal("0.45")),
                    totalAmt.multiply(new BigDecimal("0.55")),
                    new BigDecimal("8000000000"),
                    totalAmt,
                    null, null, null,
                    new BigDecimal("3500"), new BigDecimal("0.35"),
                    new BigDecimal("10500"), new BigDecimal("0.50"),
                    3200, 1800, 100, null,
                    new BigDecimal("2100000000000"), new BigDecimal("2080000000000"), null,
                    marginBuy, null, new BigDecimal("3500000000"),
                    new BigDecimal("5000000000"), null, null, null,
                    "sohu-index", "cls-breadth", "eastmoney-rzrq", "eastmoney-southbound"
            ));
            hs300.put(d, BigDecimal.valueOf(3800 + i));
            csi1000.put(d, BigDecimal.valueOf(6000 + i * 2));
            if (i >= 260) {
                broadFlows.put(d, new BigDecimal("1200000000"));
                top5.put(d, new BigDecimal("34.50"));
            }
        }

        MarketOverview ov = service.buildMarketOverview(rows, 5000, broadFlows, hs300, csi1000, top5);
        assertThat(ov.earliestTurnoverDate()).isEqualTo(base.toString());
        assertThat(ov.series()).hasSize(270);
        assertThat(ov.turnoverPercentile1Y()).isEqualByComparingTo("100.0");
        assertThat(ov.turnoverPercentileAll()).isEqualByComparingTo("100.0");
        assertThat(ov.latestUpRatioPct()).isEqualByComparingTo("64.00");
        assertThat(ov.latestMarginBuyRatioPct()).isNotNull();
        assertThat(ov.broadEtfNetFlow5D()).isEqualByComparingTo("6000000000");
        assertThat(ov.regimeSignals()).hasSize(4);

        MarketFlowPoint first = ov.series().get(0);
        MarketFlowPoint last = ov.series().get(ov.series().size() - 1);
        assertThat(first.styleRatio()).isEqualByComparingTo("100.00");
        // 中证1000 涨幅快于沪深300 -> 大小盘比值低于 100
        assertThat(last.styleRatio()).isLessThan(new BigDecimal("100.00"));
        assertThat(last.broadEtfNetFlow()).isEqualByComparingTo("1200000000");
        assertThat(last.top5IndustrySharePct()).isEqualByComparingTo("34.50");
    }

    private static void setAuth(String role, String accountType) {
        UserPrincipal principal = new UserPrincipal(1L, "tester@example.com", role, accountType, "x", true);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));
    }
}

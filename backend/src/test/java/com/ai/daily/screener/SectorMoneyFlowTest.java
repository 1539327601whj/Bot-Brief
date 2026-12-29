package com.ai.daily.screener;

import com.ai.daily.dto.Result;
import com.ai.daily.entity.User;
import com.ai.daily.screener.SectorMoneyFlowClient.RawSectorFlow;
import com.ai.daily.screener.SectorMoneyFlowDTO.ArchiveResult;
import com.ai.daily.screener.SectorMoneyFlowDTO.SectorFlowItem;
import com.ai.daily.screener.SectorMoneyFlowDTO.SectorFlowSnapshot;
import com.ai.daily.screener.SectorMoneyFlowDTO.SectorHistoryView;
import com.ai.daily.screener.SectorMoneyFlowRules.DailySectorRow;
import com.ai.daily.screener.SectorMoneyFlowRules.QuadrantTag;
import com.ai.daily.security.UserPrincipal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SectorMoneyFlowTest {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    @AfterEach
    void clearSecurity() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void parseSinaSectorFlowsParsesAmountsRatiosAndLeaderCorrectly() {
        String sample = """
                [
                  {
                    "category":"new_jrhy",
                    "name":"金融行业",
                    "inamount":"12000000000.00",
                    "outamount":"7486602959.89",
                    "netamount":"4513397040.1100",
                    "ratioamount":"0.127963",
                    "avg_changeratio":"0.0103503",
                    "ts_symbol":"sh600036",
                    "ts_name":"招商银行",
                    "ts_changeratio":"0.0230608"
                  },
                  {
                    "category":"new_dzqj",
                    "name":"电子器件",
                    "inamount":"21000000000.00",
                    "outamount":"26060433560.32",
                    "netamount":"-5060433560.3200",
                    "ratioamount":"-0.0615898",
                    "avg_changeratio":"-0.0305166",
                    "ts_symbol":"sz002104",
                    "ts_name":"恒宝股份",
                    "ts_changeratio":"0.100099"
                  },
                  {
                    "category":"new_jrhy",
                    "name":"重复项应被去重",
                    "netamount":"100"
                  }
                ]
                """;

        List<RawSectorFlow> list = SectorMoneyFlowClient.parseSinaSectorFlows(sample);
        assertThat(list).hasSize(2);

        RawSectorFlow fin = list.get(0);
        assertThat(fin.sectorCode()).isEqualTo("new_jrhy");
        assertThat(fin.sectorName()).isEqualTo("金融行业");
        assertThat(fin.netAmount()).isEqualByComparingTo("4513397040.11");
        assertThat(fin.netRatioPct()).isEqualByComparingTo("12.7963");
        assertThat(fin.pctChange()).isEqualByComparingTo("1.0350");
        assertThat(fin.leaderSymbol()).isEqualTo("sh600036");
        assertThat(fin.leaderName()).isEqualTo("招商银行");
        assertThat(fin.leaderPctChange()).isEqualByComparingTo("2.3061");

        RawSectorFlow elec = list.get(1);
        assertThat(elec.sectorCode()).isEqualTo("new_dzqj");
        assertThat(elec.netAmount()).isEqualByComparingTo("-5060433560.32");
        assertThat(elec.pctChange()).isEqualByComparingTo("-3.0517");
    }

    @Test
    void all48SectorMappingsResolveToVerifiedFlagshipEtfs() {
        assertThat(SectorMoneyFlowRules.SECTOR_ETF_CODES).hasSize(48);
        for (Map.Entry<String, List<String>> entry : SectorMoneyFlowRules.SECTOR_ETF_CODES.entrySet()) {
            assertThat(entry.getValue()).as("sector=%s", entry.getKey()).isNotEmpty();
            for (String code : entry.getValue()) {
                assertThat(MarketQuotesEtfCatalog.byCode(code))
                        .as("sector=%s mapped code=%s must exist in MarketQuotesEtfCatalog", entry.getKey(), code)
                        .isNotNull();
            }
            assertThat(SectorMoneyFlowRules.resolveRelatedEtfs(entry.getKey()))
                    .hasSameSizeAs(entry.getValue());
        }
    }

    @Test
    void classifyQuadrantIdentifiesAllFiveStates() {
        QuadrantTag up = SectorMoneyFlowRules.classifyQuadrant(
                bd("1.20"), bd("15.00"), bd("8.00"));
        assertThat(up.code()).isEqualTo(SectorMoneyFlowDTO.QUADRANT_RESONANCE_UP);

        QuadrantTag dist = SectorMoneyFlowRules.classifyQuadrant(
                bd("1.10"), bd("-6.50"), bd("-4.20"));
        assertThat(dist.code()).isEqualTo(SectorMoneyFlowDTO.QUADRANT_DIVERGE_DISTRIBUTE);

        QuadrantTag dip = SectorMoneyFlowRules.classifyQuadrant(
                bd("-0.55"), bd("12.30"), bd("6.10"));
        assertThat(dip.code()).isEqualTo(SectorMoneyFlowDTO.QUADRANT_DIP_ACCUMULATE);

        QuadrantTag panic = SectorMoneyFlowRules.classifyQuadrant(
                bd("-2.40"), bd("-35.00"), bd("-7.20"));
        assertThat(panic.code()).isEqualTo(SectorMoneyFlowDTO.QUADRANT_PANIC_OUTFLOW);

        QuadrantTag neutral = SectorMoneyFlowRules.classifyQuadrant(
                bd("0.15"), bd("0.40"), bd("0.50"));
        assertThat(neutral.code()).isEqualTo(SectorMoneyFlowDTO.QUADRANT_NEUTRAL);
    }

    @Test
    void buildSnapshotComputesMultiDayPersistenceWithoutDoubleCountingSameDay() {
        LocalDate d1 = LocalDate.of(2026, 12, 21);
        LocalDate d2 = LocalDate.of(2026, 12, 22);
        LocalDate d3 = LocalDate.of(2026, 12, 23);
        LocalDateTime cap = LocalDateTime.of(2026, 12, 23, 14, 30);

        // 金融行业：连入 3 日（d1=+10亿, d2=+20亿, d3实时=+45亿；库里 d3 旧快照=+30亿应被实时覆盖不重复累加）
        // 农林牧渔：昨出今入拐点（d2=-5亿, d3=+13亿）
        // 电子器件：连出 2 日（d2=-10亿, d3=-50亿）
        List<DailySectorRow> history = List.of(
                row(d1, "new_jrhy", "金融行业", 10.0, 0.8),
                row(d2, "new_jrhy", "金融行业", 20.0, 1.1),
                row(d3, "new_jrhy", "金融行业", 30.0, 0.9),
                row(d2, "new_nlmy", "农林牧渔", -5.0, -0.8),
                row(d2, "new_dzqj", "电子器件", -10.0, -1.2)
        );
        List<DailySectorRow> liveToday = List.of(
                row(d3, "new_jrhy", "金融行业", 45.0, 1.05),
                row(d3, "new_nlmy", "农林牧渔", 13.0, -0.40),
                row(d3, "new_dzqj", "电子器件", -50.0, -3.05)
        );

        SectorFlowSnapshot snap = SectorMoneyFlowRules.buildSnapshot(
                SectorMoneyFlowDTO.MODE_LIVE,
                d3,
                cap,
                liveToday,
                history,
                List.of(d3, d2, d1),
                true,
                null
        );

        assertThat(snap.totalInflowCount()).isEqualTo(2);
        assertThat(snap.totalOutflowCount()).isEqualTo(1);
        assertThat(snap.totalNetYi()).isEqualByComparingTo("8.00");
        assertThat(snap.inflowTop()).hasSize(2);
        assertThat(snap.outflowTop()).hasSize(1);

        SectorFlowItem fin = snap.allSectors().stream()
                .filter(i -> i.sectorCode().equals("new_jrhy")).findFirst().orElseThrow();
        assertThat(fin.streakDays()).isEqualTo(3);
        assertThat(fin.net3dYi()).isEqualByComparingTo("75.00"); // 10 + 20 + 45（非 10+20+30+45）
        assertThat(fin.net5dYi()).isEqualByComparingTo("75.00");
        assertThat(fin.net10dYi()).isNull(); // 仅 3 日历史不足 5 日门槛，诚实置空
        assertThat(fin.turnPositive()).isFalse();
        assertThat(fin.quadrantCode()).isEqualTo(SectorMoneyFlowDTO.QUADRANT_RESONANCE_UP);

        SectorFlowItem agri = snap.allSectors().stream()
                .filter(i -> i.sectorCode().equals("new_nlmy")).findFirst().orElseThrow();
        assertThat(agri.turnPositive()).isTrue();
        assertThat(agri.streakDays()).isEqualTo(1);
        assertThat(agri.quadrantCode()).isEqualTo(SectorMoneyFlowDTO.QUADRANT_DIP_ACCUMULATE);
        assertThat(agri.relatedEtfs()).extracting(SectorMoneyFlowDTO.RelatedFlagshipEtf::code)
                .contains("159865", "159825");

        SectorFlowItem elec = snap.allSectors().stream()
                .filter(i -> i.sectorCode().equals("new_dzqj")).findFirst().orElseThrow();
        assertThat(elec.streakDays()).isEqualTo(-2);
        assertThat(elec.quadrantCode()).isEqualTo(SectorMoneyFlowDTO.QUADRANT_PANIC_OUTFLOW);
    }

    @Test
    void serviceCachesLiveFallsBackToHistoryAndHonorsTradingCalendar() {
        SectorMoneyFlowClient client = mock(SectorMoneyFlowClient.class);
        SectorMoneyFlowRepository repo = mock(SectorMoneyFlowRepository.class);
        Clock tradingClock = Clock.fixed(Instant.parse("2026-12-23T06:00:00Z"), SHANGHAI); // 周三 14:00
        LocalDate d = LocalDate.of(2026, 12, 23);

        List<RawSectorFlow> raw = List.of(
                new RawSectorFlow("new_jrhy", "金融行业",
                        bd("10000000000"), bd("5500000000"), bd("4500000000"),
                        bd("12.80"), bd("1.04"), "sh600036", "招商银行", bd("2.31")),
                new RawSectorFlow("new_dzqj", "电子器件",
                        bd("10000000000"), bd("15000000000"), bd("-5000000000"),
                        bd("-6.15"), bd("-3.05"), "sz002104", "恒宝股份", bd("10.00"))
        );
        when(client.fetchLiveSectors()).thenReturn(raw);
        when(repo.findRecentArchivedDates(anyInt())).thenReturn(List.of());
        when(repo.findRowsUpToDate(any(), anyInt())).thenReturn(List.of());
        when(repo.batchUpsert(anyList())).thenReturn(2);

        SectorMoneyFlowService service = new SectorMoneyFlowService(client, repo, 60, true, tradingClock);

        // 1. 两次非强制查询命中 60 秒缓存，只外呼 1 次；强制刷新穿透缓存再外呼 1 次
        SectorFlowSnapshot first = service.getSnapshot(null, false);
        SectorFlowSnapshot second = service.getSnapshot(null, false);
        assertThat(first.mode()).isEqualTo(SectorMoneyFlowDTO.MODE_LIVE);
        assertThat(second.tradeDate()).isEqualTo("2026-12-23");
        verify(client, times(1)).fetchLiveSectors();

        service.getSnapshot(null, true);
        verify(client, times(2)).fetchLiveSectors();

        // 2. 单板块历史趋势在首日未归档时仍叠加当日实时点位
        when(repo.findSectorHistory(eq("new_jrhy"), anyInt())).thenReturn(List.of());
        SectorHistoryView hist = service.getSectorHistory("new_jrhy", 30);
        assertThat(hist.points()).hasSize(1);
        assertThat(hist.points().get(0).netYi()).isEqualByComparingTo("45.00");

        // 3. 归档接口落库
        ArchiveResult archived = service.archiveCurrentSnapshot("unit-test");
        assertThat(archived.savedCount()).isEqualTo(2);
        assertThat(archived.tradeDate()).isEqualTo("2026-12-23");
        verify(repo, times(1)).batchUpsert(anyList());

        // 4. 休市日（周六）定时收盘任务直接跳过，零外呼零入库
        SectorMoneyFlowClient weekendClient = mock(SectorMoneyFlowClient.class);
        Clock weekendClock = Clock.fixed(Instant.parse("2026-12-26T07:05:00Z"), SHANGHAI); // 周六 15:05
        SectorMoneyFlowService weekendService =
                new SectorMoneyFlowService(weekendClient, repo, 60, true, weekendClock);
        weekendService.scheduledCloseArchive();
        verify(weekendClient, never()).fetchLiveSectors();

        // 5. 实时拉取限流且无内存缓存时，平滑降级到数据库最近收盘归档
        SectorMoneyFlowClient limitedClient = mock(SectorMoneyFlowClient.class);
        when(limitedClient.fetchLiveSectors()).thenThrow(
                new MarketDataException.MarketDataRateLimitedException("新浪限流冷却中", null));
        when(repo.findRecentArchivedDates(anyInt())).thenReturn(List.of(d));
        when(repo.findByTradeDate(d)).thenReturn(List.of(row(d, "new_jrhy", "金融行业", 22.0, 0.9)));
        SectorMoneyFlowService fallbackService =
                new SectorMoneyFlowService(limitedClient, repo, 60, true, tradingClock);
        SectorFlowSnapshot fallback = fallbackService.getSnapshot(null, false);
        assertThat(fallback.mode()).isEqualTo(SectorMoneyFlowDTO.MODE_FALLBACK_HISTORY);
        assertThat(fallback.degradationNote()).contains("最近收盘归档");
        assertThat(fallback.allSectors()).hasSize(1);

        // 6. 归属交易日判定：开盘前与周末回溯上一交易日
        assertThat(SectorMoneyFlowService.resolveEffectiveTradeDate(LocalDateTime.of(2026, 12, 23, 9, 10)))
                .isEqualTo(LocalDate.of(2026, 12, 22));
        assertThat(SectorMoneyFlowService.resolveEffectiveTradeDate(LocalDateTime.of(2026, 12, 23, 9, 30)))
                .isEqualTo(LocalDate.of(2026, 12, 23));
        assertThat(SectorMoneyFlowService.resolveEffectiveTradeDate(LocalDateTime.of(2026, 12, 27, 15, 0)))
                .isEqualTo(LocalDate.of(2026, 12, 25));

        // 7. 昨日回退与全零初始化节点：getLiveTotalNetSummarySafe 透出降级态且 getLiveTotalNetYuanSafe 返回 null
        SectorMoneyFlowClient zeroClient = mock(SectorMoneyFlowClient.class);
        when(zeroClient.fetchLiveSectors()).thenReturn(List.of(
                rawZero("new_jrhy", "金融行业"), rawZero("new_dzqj", "电子器件")));
        SectorMoneyFlowRepository emptyRepo = mock(SectorMoneyFlowRepository.class);
        when(emptyRepo.findRecentArchivedDates(anyInt())).thenReturn(List.of());
        SectorMoneyFlowService zeroSvc =
                new SectorMoneyFlowService(zeroClient, emptyRepo, 60, true, tradingClock);
        SectorMoneyFlowService.LiveTotalNetSummary zeroSummary = zeroSvc.getLiveTotalNetSummarySafe();
        assertThat(zeroSummary.status()).isEqualTo(SectorMoneyFlowService.LIVE_NET_STATUS_ALL_ZERO_INIT);
        assertThat(zeroSummary.totalNetYuan()).isNull();
        assertThat(zeroSummary.staleFallback()).isTrue();
        assertThat(zeroSvc.getLiveTotalNetYuanSafe()).isNull();

        SectorMoneyFlowClient stalePrevClient = mock(SectorMoneyFlowClient.class);
        LocalDate prevDay = LocalDate.of(2026, 12, 22);
        List<DailySectorRow> prevRows = List.of(
                row(prevDay, "new_jrhy", "金融行业", 18.0, 0.8),
                row(prevDay, "new_dzqj", "电子器件", -6.0, -0.5));
        when(stalePrevClient.fetchLiveSectors()).thenReturn(List.of(
                raw("new_jrhy", "金融行业", 18.0, 0.8),
                raw("new_dzqj", "电子器件", -6.0, -0.5)));
        SectorMoneyFlowRepository prevRepo = mock(SectorMoneyFlowRepository.class);
        when(prevRepo.findRecentArchivedDates(anyInt())).thenReturn(List.of(prevDay));
        when(prevRepo.findByTradeDate(prevDay)).thenReturn(prevRows);
        SectorMoneyFlowService staleSvc =
                new SectorMoneyFlowService(stalePrevClient, prevRepo, 60, true, tradingClock);
        SectorMoneyFlowService.LiveTotalNetSummary staleSummary = staleSvc.getLiveTotalNetSummarySafe();
        assertThat(staleSummary.status()).isEqualTo(SectorMoneyFlowService.LIVE_NET_STATUS_FALLBACK_HISTORY);
        assertThat(staleSummary.tradeDate()).isEqualTo(prevDay);
        assertThat(staleSummary.staleFallback()).isTrue();
        assertThat(staleSvc.getLiveTotalNetYuanSafe()).isNull();
    }

    @Test
    void controllerEnforcesSectorFlowPermissionsAndDateValidation() {
        MarketPulseService pulseService = mock(MarketPulseService.class);
        GlobalBenchmarkKlineService klineService = mock(GlobalBenchmarkKlineService.class);
        SectorMoneyFlowService flowService = mock(SectorMoneyFlowService.class);

        SectorFlowSnapshot dummy = SectorMoneyFlowRules.buildSnapshot(
                SectorMoneyFlowDTO.MODE_LIVE,
                LocalDate.of(2026, 12, 23),
                LocalDateTime.of(2026, 12, 23, 14, 30),
                List.of(), List.of(), List.of(), false, null
        );
        when(flowService.getSnapshot(null, false)).thenReturn(dummy);
        when(flowService.getSnapshot(null, true)).thenReturn(dummy);
        when(flowService.getSectorHistory("new_jrhy", 30))
                .thenReturn(new SectorHistoryView("new_jrhy", "金融行业", List.of(), null, null, null, 0, List.of()));
        when(flowService.archiveCurrentSnapshot("manual-admin"))
                .thenReturn(new ArchiveResult("2026-12-23", 48, "2026-12-23 15:05:00", "ok"));

        MarketPulseController controller = new MarketPulseController(pulseService, klineService, flowService);

        // 普通账号拒绝
        setPrincipal(10L, "USER", User.ACCOUNT_NORMAL);
        assertThat(controller.getSectorMoneyFlow(null, false).getCode()).isEqualTo(403);
        assertThat(controller.getSectorMoneyFlowHistory("new_jrhy", 30).getCode()).isEqualTo(403);
        assertThat(controller.archiveSectorMoneyFlow().getCode()).isEqualTo(403);

        // Demo 可读，但传 refresh=true 不会穿透缓存，且禁止手动归档
        setPrincipal(20L, "USER", User.ACCOUNT_DEMO);
        Result<SectorFlowSnapshot> demoRes = controller.getSectorMoneyFlow(null, true);
        assertThat(demoRes.getCode()).isEqualTo(200);
        verify(flowService).getSnapshot(null, false);
        assertThat(controller.getSectorMoneyFlow("bad-date", false).getCode()).isEqualTo(400);
        assertThat(controller.getSectorMoneyFlowHistory("new_jrhy", 30).getCode()).isEqualTo(200);
        assertThat(controller.archiveSectorMoneyFlow().getCode()).isEqualTo(403);

        // 管理员可强制刷新与手动归档
        setPrincipal(1L, "ADMIN", User.ACCOUNT_NORMAL);
        assertThat(controller.getSectorMoneyFlow(null, true).getCode()).isEqualTo(200);
        verify(flowService).getSnapshot(null, true);
        assertThat(controller.archiveSectorMoneyFlow().getCode()).isEqualTo(200);
    }

    @Test
    void retriesPastSinaStaleAndAllZeroPodsAndNeverRegressesOrPollutesArchive() {
        LocalDate yesterday = LocalDate.of(2026, 12, 28);
        LocalDate today = LocalDate.of(2026, 12, 29);
        Clock morningClock = Clock.fixed(Instant.parse("2026-12-29T01:36:00Z"), SHANGHAI); // 周二 09:36

        List<DailySectorRow> prevArchive = List.of(
                row(yesterday, "new_jxhy", "机械行业", 29.30, 0.31),
                row(yesterday, "new_fdsb", "发电设备", 18.98, 0.23),
                row(yesterday, "new_jdhy", "家电行业", -9.96, -0.60)
        );
        List<RawSectorFlow> staleYesterdayPod = List.of(
                raw("new_jxhy", "机械行业", 29.30, 0.31),
                raw("new_fdsb", "发电设备", 18.98, 0.23),
                raw("new_jdhy", "家电行业", -9.96, -0.60)
        );
        List<RawSectorFlow> allZeroPod = List.of(
                rawZero("new_jxhy", "机械行业"),
                rawZero("new_fdsb", "发电设备"),
                rawZero("new_jdhy", "家电行业")
        );
        List<RawSectorFlow> freshTodayPod = List.of(
                raw("new_dzxx", "电子信息", 22.64, 1.45),
                raw("new_jxhy", "机械行业", -3.20, -0.40),
                raw("new_fdsb", "发电设备", 5.10, 0.80)
        );

        // 校验纯指纹识别规则
        assertThat(SectorMoneyFlowRules.isAllZeroSnapshot(allZeroPod)).isTrue();
        assertThat(SectorMoneyFlowRules.isAllZeroSnapshot(freshTodayPod)).isFalse();
        assertThat(SectorMoneyFlowRules.matchesPreviousArchiveFingerprint(staleYesterdayPod, prevArchive)).isTrue();
        assertThat(SectorMoneyFlowRules.matchesPreviousArchiveFingerprint(freshTodayPod, prevArchive)).isFalse();

        // 场景 1：前 2 次分别命中昨日僵尸节点与全零重置节点，第 3 次命中今日真节点 -> 自动换节点成功返回今日实时
        SectorMoneyFlowClient client = mock(SectorMoneyFlowClient.class);
        SectorMoneyFlowRepository repo = mock(SectorMoneyFlowRepository.class);
        when(repo.findRecentArchivedDates(anyInt())).thenReturn(List.of(yesterday));
        when(repo.findByTradeDate(yesterday)).thenReturn(prevArchive);
        when(repo.findRowsUpToDate(any(), anyInt())).thenReturn(prevArchive);
        when(client.fetchLiveSectors())
                .thenReturn(staleYesterdayPod)
                .thenReturn(allZeroPod)
                .thenReturn(freshTodayPod);

        SectorMoneyFlowService service = new SectorMoneyFlowService(client, repo, 60, true, morningClock, 0L);
        SectorFlowSnapshot snap = service.getSnapshot(null, true);
        assertThat(snap.mode()).isEqualTo(SectorMoneyFlowDTO.MODE_LIVE);
        assertThat(snap.tradeDate()).isEqualTo(today.toString());
        assertThat(snap.degradationNote()).isNull();
        assertThat(snap.inflowTop().get(0).sectorCode()).isEqualTo("new_dzxx");
        verify(client, times(3)).fetchLiveSectors();

        // 场景 2：已有今日真缓存，再次强制刷新连续 4 次命中昨日旧节点 -> 绝不倒退回昨天，保留今日真数据并提示
        when(client.fetchLiveSectors()).thenReturn(staleYesterdayPod);
        SectorFlowSnapshot afterStaleRefresh = service.getSnapshot(null, true);
        assertThat(afterStaleRefresh.mode()).isEqualTo(SectorMoneyFlowDTO.MODE_LIVE);
        assertThat(afterStaleRefresh.tradeDate()).isEqualTo(today.toString());
        assertThat(afterStaleRefresh.inflowTop().get(0).sectorCode()).isEqualTo("new_dzxx");
        assertThat(afterStaleRefresh.degradationNote()).contains("今日有效实时数据");

        // 场景 3：冷缓存且连续 4 次只命中昨日僵尸节点 -> 诚实按昨日归档兜底（标昨日日期，不冒充今日造成假连入）
        SectorMoneyFlowClient alwaysStaleClient = mock(SectorMoneyFlowClient.class);
        when(alwaysStaleClient.fetchLiveSectors()).thenReturn(staleYesterdayPod);
        SectorMoneyFlowService coldService =
                new SectorMoneyFlowService(alwaysStaleClient, repo, 60, true, morningClock, 0L);
        SectorFlowSnapshot honestFallback = coldService.getSnapshot(null, true);
        assertThat(honestFallback.mode()).isEqualTo(SectorMoneyFlowDTO.MODE_FALLBACK_HISTORY);
        assertThat(honestFallback.tradeDate()).isEqualTo(yesterday.toString());
        assertThat(honestFallback.archivedToday()).isFalse();
        assertThat(honestFallback.degradationNote()).contains(yesterday.toString());
        // 核验连入天数仍为 1（绝不把昨日重复计成今日造成假连入 2 日）
        SectorFlowItem mach = honestFallback.allSectors().stream()
                .filter(i -> i.sectorCode().equals("new_jxhy")).findFirst().orElseThrow();
        assertThat(mach.streakDays()).isEqualTo(1);

        // 场景 4：收盘归档若连续 4 次命中僵尸或全零节点 -> 拒绝落库，保护历史账本不被污染
        assertThatThrownBy(() -> coldService.archiveCurrentSnapshot("scheduled-1505"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("已拦截写入");
        verify(repo, never()).batchUpsert(anyList());
    }

    private static RawSectorFlow raw(String code, String name, double netYi, double pctChange) {
        BigDecimal netYuan = BigDecimal.valueOf(netYi).multiply(BigDecimal.valueOf(100_000_000L));
        BigDecimal inflow = BigDecimal.valueOf(20_000_000_000L);
        return new RawSectorFlow(
                code, name, inflow, inflow.subtract(netYuan), netYuan,
                BigDecimal.valueOf(netYi > 0 ? 8.0 : -6.0),
                BigDecimal.valueOf(pctChange),
                "sh600036", "代表股", BigDecimal.valueOf(pctChange)
        );
    }

    private static RawSectorFlow rawZero(String code, String name) {
        return new RawSectorFlow(
                code, name, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                BigDecimal.ZERO, BigDecimal.ZERO,
                "sh600103", "青山纸业", BigDecimal.ONE
        );
    }

    private static BigDecimal bd(String s) {
        return new BigDecimal(s);
    }

    private static DailySectorRow row(LocalDate date, String code, String name, double netYi, double pctChange) {
        BigDecimal netYuan = BigDecimal.valueOf(netYi).multiply(BigDecimal.valueOf(100_000_000L));
        return new DailySectorRow(
                date,
                code,
                name,
                BigDecimal.valueOf(20_000_000_000L),
                BigDecimal.valueOf(20_000_000_000L).subtract(netYuan),
                netYuan,
                BigDecimal.valueOf(netYi > 0 ? 8.0 : -6.0),
                BigDecimal.valueOf(pctChange),
                "sh600036",
                "代表股",
                BigDecimal.valueOf(pctChange),
                SectorMoneyFlowClient.PROVIDER_SINA_MONEYFLOW,
                date.atTime(15, 5)
        );
    }

    private static void setPrincipal(Long userId, String role, String accountType) {
        UserPrincipal principal = new UserPrincipal(
                userId, "test@example.com", role, accountType, "", true
        );
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));
    }
}

package com.ai.daily.screener;

import com.ai.daily.marketflow.MarketFlowDTO;
import com.ai.daily.marketflow.MarketFlowRepository;
import com.ai.daily.screener.GlobalBenchmarkKlineRepository.DailyBarRow;
import com.ai.daily.screener.MarketQuotesSectorDTO.SectorRotationRow;
import com.ai.daily.screener.MarketQuotesSectorDTO.SectorRotationView;
import com.ai.daily.screener.MarketQuotesSectorDTO.SectorRow;
import com.ai.daily.screener.MarketQuotesSectorDTO.SectorSnapshotView;
import com.ai.daily.screener.MarketQuotesSectorRules.EtfDailyObservation;
import com.ai.daily.service.EtfPriceHistoryService;
import com.ai.daily.warehouse.InstrumentResolver;
import com.ai.daily.warehouse.WarehouseRepository;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 市场行情 11 同质板块分类、同指数赛道去重均涨跌、板块轮动热力矩阵与历史日历复盘单测。
 */
class MarketQuotesSectorTest {

    @Test
    void splitsOverseasAndBondsIntoElevenHomogeneousSectorsWithDeduplicatedTracks() {
        assertThat(MarketQuotesEtfCatalog.ROTATION_SECTOR_ORDER).hasSize(11);

        Map<String, Long> countBySector = MarketQuotesEtfCatalog.ALL.stream()
                .collect(Collectors.groupingBy(MarketQuotesEtfCatalog.Entry::rotationSector, Collectors.counting()));

        // 所有 138 只旗舰 ETF 均精准落入 11 个同质板块
        assertThat(countBySector.keySet()).containsExactlyInAnyOrderElementsOf(MarketQuotesEtfCatalog.ROTATION_SECTOR_ORDER);
        assertThat(countBySector.get(MarketQuotesEtfCatalog.RSEC_HK_CN)).isEqualTo(7L);
        assertThat(countBySector.get(MarketQuotesEtfCatalog.RSEC_OVERSEAS_DM)).isEqualTo(10L);
        assertThat(countBySector.get(MarketQuotesEtfCatalog.RSEC_GOLD_COMMODITY)).isEqualTo(4L);
        assertThat(countBySector.get(MarketQuotesEtfCatalog.RSEC_BOND_FIXED)).isEqualTo(5L);

        // 4 只沪深300 ETF 共享同一赛道键，3 只黄金 ETF 共享同一赛道键，5 只不同债券 ETF 各自独立
        assertThat(MarketQuotesEtfCatalog.byCode("510300").trackKey())
                .isEqualTo(MarketQuotesEtfCatalog.byCode("510310").trackKey())
                .isEqualTo(MarketQuotesEtfCatalog.byCode("510330").trackKey())
                .isEqualTo(MarketQuotesEtfCatalog.byCode("159919").trackKey());
        assertThat(MarketQuotesEtfCatalog.byCode("518880").trackKey())
                .isEqualTo(MarketQuotesEtfCatalog.byCode("159937").trackKey())
                .isEqualTo(MarketQuotesEtfCatalog.byCode("159934").trackKey());
        assertThat(MarketQuotesEtfCatalog.byCode("518880").trackKey())
                .isNotEqualTo(MarketQuotesEtfCatalog.byCode("159985").trackKey());
        assertThat(MarketQuotesEtfCatalog.byCode("511090").trackKey())
                .isNotEqualTo(MarketQuotesEtfCatalog.byCode("511360").trackKey());
    }

    @Test
    void deduplicatesSisterEtfsForSectorAverageWhileSummingAllEtfsForLiquidityAndFlow() {
        LocalDate d1 = LocalDate.of(2026, 12, 24);
        LocalDate d2 = LocalDate.of(2026, 12, 25);
        LocalDate d3 = LocalDate.of(2026, 12, 28);

        // 构造：4 只沪深300 ETF（+2.00%）+ 1 只创业板 ETF（-2.00%）
        // 若不去重等权会偏为 +1.20%（4涨/1跌）；去重赛道后必须精确为 0.00%（1涨/0平/1跌）！
        Map<String, EtfDailyObservation> obs = new LinkedHashMap<>();
        obs.put("510300", new EtfDailyObservation("510300", new BigDecimal("4.000"), new BigDecimal("2.00"),
                new BigDecimal("50.00"), new BigDecimal("2700.0"), new BigDecimal("10.50")));
        obs.put("510310", new EtfDailyObservation("510310", new BigDecimal("3.900"), new BigDecimal("2.10"),
                new BigDecimal("20.00"), new BigDecimal("1400.0"), new BigDecimal("4.20")));
        obs.put("510330", new EtfDailyObservation("510330", new BigDecimal("4.100"), new BigDecimal("2.05"),
                new BigDecimal("15.00"), new BigDecimal("1000.0"), null));
        obs.put("159919", new EtfDailyObservation("159919", new BigDecimal("4.050"), new BigDecimal("2.02"),
                new BigDecimal("10.00"), new BigDecimal("900.0"), new BigDecimal("-1.70")));
        obs.put("159915", new EtfDailyObservation("159915", new BigDecimal("2.250"), new BigDecimal("-2.00"),
                new BigDecimal("30.00"), new BigDecimal("600.0"), new BigDecimal("-3.00")));

        // 黄金与商品：3 只黄金全涨，豆粕未交易 -> 无领跌 ETF（laggardEtf 必须为 null）
        obs.put("518880", new EtfDailyObservation("518880", new BigDecimal("6.100"), new BigDecimal("1.50"),
                new BigDecimal("18.00"), null, null));
        obs.put("159937", new EtfDailyObservation("159937", new BigDecimal("6.080"), new BigDecimal("1.55"),
                new BigDecimal("8.00"), null, null));

        SectorSnapshotView snap = MarketQuotesSectorRules.buildSnapshot(
                d2, false, false, obs, List.of(d1, d2, d3), "2026-12-25 15:20:00");

        assertThat(snap.sectorCount()).isEqualTo(11);
        assertThat(snap.prevTradeDate()).isEqualTo("2026-12-24");
        assertThat(snap.nextTradeDate()).isEqualTo("2026-12-28");

        SectorRow broad = snap.sectors().stream()
                .filter(s -> MarketQuotesEtfCatalog.SEC_BROAD.equals(s.sectorKey()))
                .findFirst().orElseThrow();
        assertThat(broad.trackCount()).isEqualTo(2);
        assertThat(broad.etfCount()).isEqualTo(5);
        assertThat(broad.avgPctChange()).isEqualByComparingTo("0.00");
        assertThat(broad.upCount()).isEqualTo(1);
        assertThat(broad.flatCount()).isEqualTo(0);
        assertThat(broad.downCount()).isEqualTo(1);
        // 全部 ETF 成交额合计 50+20+15+10+30 = 125.00 亿；官方净申赎 10.50+4.20-1.70-3.00 = 10.00 亿（覆盖 4 只）
        assertThat(broad.totalAmountYi()).isEqualByComparingTo("125.00");
        assertThat(broad.totalNetFlowYi()).isEqualByComparingTo("10.00");
        assertThat(broad.netFlowCoveredCount()).isEqualTo(4);
        assertThat(broad.leaderEtf()).isNotNull();
        assertThat(broad.leaderEtf().code()).isEqualTo("510310");
        assertThat(broad.laggardEtf()).isNotNull();
        assertThat(broad.laggardEtf().code()).isEqualTo("159915");

        // 展开明细保留板块内全部 23 只旗舰 ETF，510300 标为代表而同指数姐妹 ETF 510310 为 false
        assertThat(broad.items()).hasSize(23);
        assertThat(broad.items().stream().filter(i -> "510300".equals(i.code())).findFirst().orElseThrow().representative())
                .isTrue();
        assertThat(broad.items().stream().filter(i -> "510310".equals(i.code())).findFirst().orElseThrow().representative())
                .isFalse();

        // 黄金与商品：无下跌标的 -> laggardEtf 为 null；无净申赎数据 -> totalNetFlowYi 为 null（绝不补 0）
        SectorRow gold = snap.sectors().stream()
                .filter(s -> MarketQuotesEtfCatalog.RSEC_GOLD_COMMODITY.equals(s.sectorKey()))
                .findFirst().orElseThrow();
        assertThat(gold.avgPctChange()).isEqualByComparingTo("1.50");
        assertThat(gold.leaderEtf().code()).isEqualTo("159937");
        assertThat(gold.laggardEtf()).isNull();
        assertThat(gold.totalNetFlowYi()).isNull();
        assertThat(gold.netFlowCoveredCount()).isEqualTo(0);
    }

    @Test
    void compoundsCumulativeRotationReturnAndCountsWinLossDaysAccurately() {
        LocalDate d1 = LocalDate.of(2026, 12, 24);
        LocalDate d2 = LocalDate.of(2026, 12, 25);
        LocalDate d3 = LocalDate.of(2026, 12, 28);

        Map<LocalDate, Map<String, EtfDailyObservation>> obsByDate = new LinkedHashMap<>();
        // 黄金：+2.00%, -1.00%, +3.00% -> 复利 (1.02 * 0.99 * 1.03 - 1) * 100 = +4.0094% -> +4.01%，2胜/1负
        obsByDate.put(d1, Map.of(
                "518880", new EtfDailyObservation("518880", new BigDecimal("6.000"), new BigDecimal("2.00"), null, null, null),
                "512480", new EtfDailyObservation("512480", new BigDecimal("1.000"), new BigDecimal("-1.50"), null, null, null)));
        obsByDate.put(d2, Map.of(
                "518880", new EtfDailyObservation("518880", new BigDecimal("5.940"), new BigDecimal("-1.00"), null, null, null),
                "512480", new EtfDailyObservation("512480", new BigDecimal("0.990"), new BigDecimal("-1.00"), null, null, null)));
        obsByDate.put(d3, Map.of(
                "518880", new EtfDailyObservation("518880", new BigDecimal("6.118"), new BigDecimal("3.00"), null, null, null),
                "512480", new EtfDailyObservation("512480", new BigDecimal("0.995"), new BigDecimal("0.50"), null, null, null)));

        SectorSnapshotView endSnap = MarketQuotesSectorRules.buildSnapshot(
                d3, true, false, obsByDate.get(d3), List.of(d1, d2, d3), "2026-12-28 14:30:00");
        SectorRotationView rot = MarketQuotesSectorRules.buildRotation(
                20, List.of(d1, d2, d3), d3, obsByDate, List.of(d1, d2, d3), endSnap);

        assertThat(rot.intradayIncluded()).isTrue();
        assertThat(rot.dates()).containsExactly("2026-12-24", "2026-12-25", "2026-12-28");

        // 黄金排第 1（+4.01%）
        SectorRotationRow first = rot.rows().get(0);
        assertThat(first.sectorKey()).isEqualTo(MarketQuotesEtfCatalog.RSEC_GOLD_COMMODITY);
        assertThat(first.cumulativePct()).isEqualByComparingTo("4.01");
        assertThat(first.winDays()).isEqualTo(2);
        assertThat(first.lossDays()).isEqualTo(1);
        assertThat(first.latestPct()).isEqualByComparingTo("3.00");
        assertThat(first.cells().get(2).intradayLive()).isTrue();

        // 科技与AI：-1.50%, -1.00%, +0.50% -> (0.985 * 0.99 * 1.005 - 1) * 100 = -2.00%
        SectorRotationRow tech = rot.rows().stream()
                .filter(r -> MarketQuotesEtfCatalog.SEC_TECH.equals(r.sectorKey()))
                .findFirst().orElseThrow();
        assertThat(tech.cumulativePct()).isEqualByComparingTo("-2.00");
        assertThat(tech.winDays()).isEqualTo(1);
        assertThat(tech.lossDays()).isEqualTo(2);
    }

    @Test
    void serviceServesHistoricalSnapshotAndRotationFromDbWithZeroLiveQuoteCalls() {
        GlobalBenchmarkKlineService globalSvc = mock(GlobalBenchmarkKlineService.class);
        IndexFundPool pool = new IndexFundPool(new ClassPathResource("screener/index-pool.json"));
        InstrumentResolver resolver = new InstrumentResolver(pool);
        WarehouseRepository warehouseRepo = mock(WarehouseRepository.class);
        EtfPriceHistoryService etfHist = mock(EtfPriceHistoryService.class);
        AltQuoteSource altQuote = mock(AltQuoteSource.class);
        TencentInstrumentSearchClient searchClient = mock(TencentInstrumentSearchClient.class);
        ScreenerCache cache = new ScreenerCache(15, 20, 60, 10);
        MarketPulseClient pulseClient = mock(MarketPulseClient.class);
        MarketQuotesKlineRepository klineRepo = mock(MarketQuotesKlineRepository.class);
        MarketFlowRepository flowRepo = mock(MarketFlowRepository.class);

        LocalDate d1 = LocalDate.of(2025, 11, 18);
        LocalDate d2 = LocalDate.of(2025, 11, 19);
        LocalDate d3 = LocalDate.of(2025, 11, 20);
        when(klineRepo.findDistinctTradeDatesAsc(anyCollection())).thenReturn(List.of(d1, d2, d3));

        // 510300 在 d2 的 pct_change 刻意留 null，验证自动由 d1 收盘价 4.000 -> d2 4.100 推算 +2.50%，并用 volume 估算成交额
        List<DailyBarRow> bars510300 = List.of(
                new DailyBarRow("sh510300", d1, new BigDecimal("3.980"), new BigDecimal("4.020"),
                        new BigDecimal("3.970"), new BigDecimal("4.000"), BigDecimal.valueOf(10_000_000L),
                        new BigDecimal("0.50"), "tencent-qfq-kline", LocalDateTime.now()),
                new DailyBarRow("sh510300", d2, new BigDecimal("4.010"), new BigDecimal("4.120"),
                        new BigDecimal("4.000"), new BigDecimal("4.100"), BigDecimal.valueOf(12_000_000L),
                        null, "tencent-qfq-kline", LocalDateTime.now()),
                new DailyBarRow("sh510300", d3, new BigDecimal("4.100"), new BigDecimal("4.150"),
                        new BigDecimal("4.080"), new BigDecimal("4.141"), BigDecimal.valueOf(11_000_000L),
                        new BigDecimal("1.00"), "tencent-qfq-kline", LocalDateTime.now())
        );
        when(klineRepo.findBetweenBatchAsc(anyCollection(), any(), any()))
                .thenReturn(Map.of("sh510300", bars510300));
        when(flowRepo.findEtfShareFlowsByDate(anyCollection(), eq(d2))).thenReturn(Map.of(
                "510300", new MarketFlowDTO.EtfShareFlowRow("510300", d2, "SSE", "沪深300ETF华泰柏瑞",
                        new BigDecimal("60000000000"), new BigDecimal("200000000"), new BigDecimal("4.100"),
                        new BigDecimal("820000000"), null, "sse-official")
        ));

        MarketQuotesService service = new MarketQuotesService(
                globalSvc, resolver, pool, warehouseRepo, etfHist, altQuote, searchClient,
                cache, pulseClient, null, null, klineRepo, flowRepo, null, false);

        // 1) 历史单日快照：纯读库零外呼、补算 pct_change +2.50%、估算成交额 4.100 * 12_000_000 * 100 / 1e8 = 49.20 亿、对齐 T+1 净申赎 +8.20 亿
        SectorSnapshotView snap = service.getSectorSnapshot(d2);
        assertThat(snap.tradeDate()).isEqualTo("2025-11-19");
        assertThat(snap.intradayLive()).isFalse();
        assertThat(snap.amountEstimated()).isTrue();
        SectorRow broad = snap.sectors().stream()
                .filter(s -> MarketQuotesEtfCatalog.SEC_BROAD.equals(s.sectorKey()))
                .findFirst().orElseThrow();
        assertThat(broad.avgPctChange()).isEqualByComparingTo("2.50");
        assertThat(broad.totalAmountYi()).isEqualByComparingTo("49.20");
        assertThat(broad.totalNetFlowYi()).isEqualByComparingTo("8.20");

        // 2) 历史轮动查询：传入周末 2025-11-22 自动吸附到最近交易日 2025-11-20
        SectorRotationView rot = service.getSectorRotation(10, LocalDate.of(2025, 11, 22));
        assertThat(rot.endDate()).isEqualTo("2025-11-20");
        assertThat(rot.intradayIncluded()).isFalse();
        assertThat(rot.dates()).containsExactly("2025-11-18", "2025-11-19", "2025-11-20");

        // 3) 确认纯历史查询绝不触发实时行情外呼
        verify(altQuote, never()).fetchTencentQuotesBySymbols(anyList());

        // 4) 早于库最早交易日的请求给出清晰业务异常
        assertThatThrownBy(() -> service.getSectorRotation(20, LocalDate.of(2020, 1, 1)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("早于本地历史库起始交易日");
    }
}

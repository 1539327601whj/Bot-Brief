package com.ai.daily.marketflow;

import com.ai.daily.dto.Result;
import com.ai.daily.marketflow.MarketFlowDTO.EtfDailyRankingView;
import com.ai.daily.marketflow.MarketFlowDTO.EtfShareFlowRow;
import com.ai.daily.marketflow.MarketFlowDTO.VolumeQualityOverview;
import com.ai.daily.security.UserPrincipal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 量能成色（宽基托底代理 vs 市场内生资金）、近 5~20 日接力演变与历史 ETF 净流入三分榜回放单测。
 */
class VolumeQualityAndRankingTest {

    private static final BigDecimal YI = BigDecimal.valueOf(100_000_000L);

    @AfterEach
    void clearSecurity() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void classifiesEtfBucketsAccuratelyWithoutConfusingGoldMinersOrBroadEtfs() {
        assertThat(VolumeQualityRules.classifyEtfBucket("510300", null, "沪深300ETF", null))
                .isEqualTo(VolumeQualityRules.BUCKET_BROAD_SUPPORT);
        assertThat(VolumeQualityRules.classifyEtfBucket("512050", null, "中证A500ETF", "中证A500指数"))
                .isEqualTo(VolumeQualityRules.BUCKET_BROAD_SUPPORT);
        assertThat(VolumeQualityRules.classifyEtfBucket("518880", "gold", "黄金ETF华安", "上海金"))
                .isEqualTo(VolumeQualityRules.BUCKET_SAFE_HAVEN);
        assertThat(VolumeQualityRules.classifyEtfBucket("511360", null, "短融ETF海富通", null))
                .isEqualTo(VolumeQualityRules.BUCKET_SAFE_HAVEN);
        // 黄金股 ETF 属于权益行业板块，绝不能被误判为黄金商品避险
        assertThat(VolumeQualityRules.classifyEtfBucket("159562", "sector", "黄金股ETF", "中证沪深港黄金产业股票"))
                .isEqualTo(VolumeQualityRules.BUCKET_SECTOR_THEME);
        assertThat(VolumeQualityRules.classifyEtfBucket("512480", "sector", "半导体ETF", "中华半导体芯片"))
                .isEqualTo(VolumeQualityRules.BUCKET_SECTOR_THEME);
    }

    @Test
    void distinguishesSupportLedFakeVolumeFromOrganicExpansionAndResonance() {
        // 1) 典型“护盘托举” T+0 指纹：核心宽基 2.1x 爆量且占两市 4.8%，但上涨占比仅 32%、沪深300 跑赢中证1000 +1.8%
        VolumeQualityRules.Verdict t0Support = VolumeQualityRules.evaluateT0Fingerprint(
                yi(14500), yi(12000), new BigDecimal("1.18"),
                new BigDecimal("32.0"), new BigDecimal("1.80"), new BigDecimal("-1.20"),
                new BigDecimal("2.10"), new BigDecimal("4.80"), new BigDecimal("0.32"));
        assertThat(t0Support.code()).isEqualTo(VolumeQualityRules.T0_SUPPORT_LED);
        assertThat(t0Support.tone()).isEqualTo("support");

        // 2) 典型“内生扩散放量” T+0 指纹（类似 12-31）：温和放量 + 上涨占比 86% + 宽基量比正常
        VolumeQualityRules.Verdict t0Organic = VolumeQualityRules.evaluateT0Fingerprint(
                yi(13094), yi(12502), new BigDecimal("0.92"),
                new BigDecimal("86.6"), new BigDecimal("-1.29"), new BigDecimal("2.18"),
                new BigDecimal("1.05"), new BigDecimal("2.10"), new BigDecimal("0.02"));
        assertThat(t0Organic.code()).isEqualTo(VolumeQualityRules.T0_ORGANIC_EXPAND);
        assertThat(t0Organic.tone()).isEqualTo("organic");

        // 3) 典型“宽基+内生共振” T+0 指纹：核心宽基放量 2.0x 且全市场上涨占比 74%、中证1000 大涨
        VolumeQualityRules.Verdict t0Res = VolumeQualityRules.evaluateT0Fingerprint(
                yi(18500), yi(14000), new BigDecimal("1.42"),
                new BigDecimal("74.0"), new BigDecimal("0.25"), new BigDecimal("2.10"),
                new BigDecimal("2.05"), new BigDecimal("4.30"), new BigDecimal("0.28"));
        assertThat(t0Res.code()).isEqualTo(VolumeQualityRules.T0_RESONANCE_EXPAND);

        // 4) T+1 官方实锤：宽基巨额净申购 +60 亿，但行业主题 ETF -12 亿、融资 -18 亿 -> 实锤宽基独托
        VolumeQualityRules.Verdict t1Solo = VolumeQualityRules.evaluateT1Official(
                yi(60), yi(-12), yi(-18), new BigDecimal("35.0"));
        assertThat(t1Solo).isNotNull();
        assertThat(t1Solo.code()).isEqualTo(VolumeQualityRules.T1_VERIFIED_SUPPORT_SOLO);

        // 5) T+1 官方实锤：行业主题 ETF +22 亿 + 融资 +35 亿，宽基仅 +3 亿 -> 实锤内生进场
        VolumeQualityRules.Verdict t1Organic = VolumeQualityRules.evaluateT1Official(
                yi(3), yi(22), yi(35), new BigDecimal("72.0"));
        assertThat(t1Organic).isNotNull();
        assertThat(t1Organic.code()).isEqualTo(VolumeQualityRules.T1_VERIFIED_ORGANIC);

        // 6) T+1 全缺失严格返回 null，绝不造假
        assertThat(VolumeQualityRules.evaluateT1Official(null, null, null, new BigDecimal("50.0"))).isNull();
    }

    @Test
    void detectsSupportToOrganicRelayTransitionAcrossRecentDays() {
        LocalDate start = LocalDate.of(2026, 12, 22);
        List<VolumeQualityRules.DailyInput> inputs = new ArrayList<>();
        // 前 3 日：宽基巨额托底 (+50亿/日)，行业 ETF 与融资净流出 -> 实锤宽基独托
        for (int i = 0; i < 3; i++) {
            inputs.add(new VolumeQualityRules.DailyInput(
                    start.plusDays(i), yi(13000), yi(12000), yi(12500),
                    new BigDecimal("0.10"), new BigDecimal("0.60"), new BigDecimal("-0.90"),
                    new BigDecimal("34.0"), yi(560), yi(280), null,
                    yi(50), yi(-10), yi(5), yi(-15)));
        }
        // 中间 1 日：缩量企稳
        inputs.add(new VolumeQualityRules.DailyInput(
                start.plusDays(3), yi(11500), yi(13000), yi(12400),
                new BigDecimal("0.20"), new BigDecimal("0.10"), new BigDecimal("0.30"),
                new BigDecimal("52.0"), yi(260), yi(285), null,
                yi(5), yi(3), yi(-2), yi(4)));
        // 最近 2 日：行业主题 ETF 与融资盘大幅净流入，宽基退居温和 -> 托底→内生接棒
        for (int i = 4; i < 6; i++) {
            inputs.add(new VolumeQualityRules.DailyInput(
                    start.plusDays(i), yi(14800), yi(12500), yi(12600),
                    new BigDecimal("1.20"), new BigDecimal("0.90"), new BigDecimal("2.20"),
                    new BigDecimal("81.0"), yi(310), yi(290), null,
                    yi(4), yi(26), yi(-8), yi(42)));
        }

        VolumeQualityOverview overview = VolumeQualityRules.buildOverview(inputs);
        assertThat(overview.series()).hasSize(6);
        assertThat(overview.latestVerified()).isNotNull();
        assertThat(overview.latestVerified().t1Code()).isEqualTo(VolumeQualityRules.T1_VERIFIED_ORGANIC);
        assertThat(overview.relay()).isNotNull();
        assertThat(overview.relay().code()).isEqualTo(VolumeQualityRules.RELAY_SUPPORT_TO_ORGANIC);
        assertThat(overview.organicNetFlow5D()).isGreaterThan(BigDecimal.ZERO);
    }

    @Test
    void replaysHistoricalEtfDailyRankingByBucketAndComputesForwardReturns() {
        MarketFlowRepository repo = mock(MarketFlowRepository.class);
        LocalDate target = LocalDate.of(2026, 12, 10);
        when(repo.findDistinctEtfFlowDatesDesc(anyInt())).thenReturn(List.of(
                LocalDate.of(2026, 12, 20), target, LocalDate.of(2026, 12, 9)));
        when(repo.findEtfShareFlowsBetween(target.minusDays(55), target)).thenReturn(List.of(
                // 宽基护盘池：沪深300ETF 单日 +30亿
                new EtfShareFlowRow("510300", LocalDate.of(2026, 12, 9), "SSE", "沪深300ETF",
                        new BigDecimal("80000000000"), null, new BigDecimal("4.00"), new BigDecimal("500000000"),
                        new BigDecimal("4000000000"), "sse-official"),
                new EtfShareFlowRow("510300", target, "SSE", "沪深300ETF",
                        new BigDecimal("80750000000"), new BigDecimal("750000000"), new BigDecimal("4.00"), yi(30),
                        new BigDecimal("6000000000"), "sse-official"),
                // 行业与主题：半导体ETF 单日 +12亿，连申 2 日
                new EtfShareFlowRow("512480", LocalDate.of(2026, 12, 9), "SSE", "半导体ETF",
                        new BigDecimal("20000000000"), null, new BigDecimal("1.00"), yi(4),
                        new BigDecimal("1500000000"), "sse-official"),
                new EtfShareFlowRow("512480", target, "SSE", "半导体ETF",
                        new BigDecimal("21200000000"), new BigDecimal("1200000000"), new BigDecimal("1.00"), yi(12),
                        new BigDecimal("2200000000"), "sse-official"),
                // 行业与主题：消费ETF 单日 -6亿
                new EtfShareFlowRow("159928", target, "SZSE", "消费ETF",
                        new BigDecimal("15000000000"), new BigDecimal("-600000000"), new BigDecimal("1.00"), yi(-6),
                        new BigDecimal("900000000"), "szse-official"),
                // 避险固收：短融ETF 单日 +45亿（不得污染行业主题榜）
                new EtfShareFlowRow("511360", target, "SSE", "短融ETF海富通",
                        new BigDecimal("5000000000"), new BigDecimal("45000000"), new BigDecimal("100.00"), yi(45),
                        new BigDecimal("12000000000"), "sse-official")
        ));

        when(repo.loadEtfClosesFrom(anyCollection(), any())).thenReturn(Map.of(
                "512480", List.of(
                        Map.entry(target, new BigDecimal("1.000")),
                        Map.entry(target.plusDays(1), new BigDecimal("1.030")),
                        Map.entry(target.plusDays(2), new BigDecimal("1.040")),
                        Map.entry(target.plusDays(3), new BigDecimal("1.050")),
                        Map.entry(target.plusDays(4), new BigDecimal("1.070")),
                        Map.entry(target.plusDays(5), new BigDecimal("1.100"))
                ),
                "159928", List.of(
                        Map.entry(target, new BigDecimal("1.000")),
                        Map.entry(target.plusDays(1), new BigDecimal("0.980"))
                )
        ));

        MarketFlowService service = new MarketFlowService(repo, null, null, null);
        EtfDailyRankingView sectorView = service.etfDailyRanking(target, VolumeQualityRules.BUCKET_SECTOR_THEME, "1d", 15);

        assertThat(sectorView.tradeDate()).isEqualTo("2026-12-10");
        assertThat(sectorView.bucketSummaries()).hasSize(3);
        // 行业榜只出现半导体 ETF 和消费 ETF，彻底隔离 510300（宽基）与 511360（短融避险）
        assertThat(sectorView.topInflows()).hasSize(1);
        assertThat(sectorView.topInflows().get(0).etfCode()).isEqualTo("512480");
        assertThat(sectorView.topInflows().get(0).streakDays()).isEqualTo(2);
        assertThat(sectorView.topInflows().get(0).next1dPctChange()).isEqualByComparingTo("3.00");
        assertThat(sectorView.topInflows().get(0).next5dPctChange()).isEqualByComparingTo("10.00");

        assertThat(sectorView.topOutflows()).hasSize(1);
        assertThat(sectorView.topOutflows().get(0).etfCode()).isEqualTo("159928");
        assertThat(sectorView.topOutflows().get(0).next1dPctChange()).isEqualByComparingTo("-2.00");
        // 不足 5 个后续交易日时严格留 null，绝不补 0
        assertThat(sectorView.topOutflows().get(0).next5dPctChange()).isNull();
    }

    @Test
    void controllerEnforcesPermissionsAndDateValidationOnNewEndpoints() {
        MarketFlowService mockService = mock(MarketFlowService.class);
        when(mockService.volumeQuality(120)).thenReturn(VolumeQualityRules.buildOverview(List.of()));
        when(mockService.etfDailyRanking(any(), any(), any(), anyInt())).thenReturn(
                new EtfDailyRankingView("2026-12-10", "2026-12-10", "SECTOR_THEME", "1d", 0, 0,
                        List.of(), List.of(), List.of(), List.of()));
        MarketFlowController controller = new MarketFlowController(mockService);

        setAuth("USER", "NORMAL");
        assertThat(controller.volumeQuality(120).getCode()).isEqualTo(403);
        assertThat(controller.etfDailyRanking(null, "SECTOR_THEME", "1d", 15).getCode()).isEqualTo(403);

        setAuth("USER", "DEMO");
        assertThat(controller.volumeQuality(120).getCode()).isEqualTo(200);
        Result<EtfDailyRankingView> badDate = controller.etfDailyRanking("2026/12/10", "SECTOR_THEME", "1d", 15);
        assertThat(badDate.getCode()).isEqualTo(400);
        assertThat(controller.etfDailyRanking("2026-12-10", "SECTOR_THEME", "1d", 15).getCode()).isEqualTo(200);
    }

    private static BigDecimal yi(double v) {
        return BigDecimal.valueOf(v).multiply(YI);
    }

    private static void setAuth(String role, String accountType) {
        UserPrincipal principal = new UserPrincipal(1L, "tester@example.com", role, accountType, "x", true);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));
    }
}

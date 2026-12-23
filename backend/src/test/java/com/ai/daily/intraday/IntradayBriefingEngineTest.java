package com.ai.daily.intraday;

import com.ai.daily.intraday.IntradayBriefingDTO.IntradayEtfItem;
import com.ai.daily.intraday.IntradayBriefingDTO.IntradayWindow;
import com.ai.daily.intraday.IntradayBriefingEngine.ComputedIntraday;
import com.ai.daily.intraday.IntradayBriefingEngine.EtfIntradayInput;
import com.ai.daily.newsradar.NewsRadarDTO;
import com.ai.daily.newsradar.NewsRadarDTO.ImpactTarget;
import com.ai.daily.premarket.PreMarketEtfDTO;
import com.ai.daily.premarket.PreMarketEtfDTO.OvernightEventItem;
import com.ai.daily.premarket.PreMarketEtfDTO.PreMarketEtfDecision;
import com.ai.daily.screener.MarketPulseDTO.IndexCard;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 盘中实时 ETF 作战简报纯函数引擎单测（窗口分段、四档判定、盘前兑现对照、防截断与合规词）。
 */
class IntradayBriefingEngineTest {

    @Test
    void computesStrictIntradayWindowsAcrossTradingSession() {
        LocalDate d = LocalDate.of(2026, 12, 23);
        IntradayWindow pre = IntradayBriefingEngine.computeIntradayWindow(d, LocalDateTime.of(2026, 12, 23, 8, 40));
        assertThat(pre.sessionPhase()).isEqualTo("PRE_OPEN");
        assertThat(pre.windowStart()).isEqualTo("2026-12-23 09:00");

        IntradayWindow morning = IntradayBriefingEngine.computeIntradayWindow(d, LocalDateTime.of(2026, 12, 23, 10, 15));
        assertThat(morning.sessionPhase()).isEqualTo("MORNING");
        assertThat(morning.windowEnd()).isEqualTo("2026-12-23 10:15");

        IntradayWindow midday = IntradayBriefingEngine.computeIntradayWindow(d, LocalDateTime.of(2026, 12, 23, 12, 10));
        assertThat(midday.sessionPhase()).isEqualTo("MIDDAY");

        IntradayWindow afternoon = IntradayBriefingEngine.computeIntradayWindow(d, LocalDateTime.of(2026, 12, 23, 14, 25));
        assertThat(afternoon.sessionPhase()).isEqualTo("AFTERNOON");
        assertThat(afternoon.windowEnd()).isEqualTo("2026-12-23 14:25");

        IntradayWindow closed = IntradayBriefingEngine.computeIntradayWindow(d, LocalDateTime.of(2026, 12, 23, 16, 10));
        assertThat(closed.sessionPhase()).isEqualTo("CLOSED");
        assertThat(closed.windowEnd()).isEqualTo("2026-12-23 15:00");
    }

    @Test
    void classifiesFourIntradayStancesVerifiesPreMarketAndEnforcesCompliance() {
        LocalDate d = LocalDate.of(2026, 12, 23);
        IntradayWindow win = IntradayBriefingEngine.computeIntradayWindow(d, LocalDateTime.of(2026, 12, 23, 13, 30));

        List<OvernightEventItem> events = List.of(
                new OvernightEventItem("fp1", "半导体设备国产替代订单放量", "新浪7x24", List.of("同花顺7x24"),
                        "2026-12-23 10:12", "L1", "L1重磅", 90, NewsRadarDTO.POLARITY_BULLISH, "利好", true, "利好半导体", "",
                        List.of(new ImpactTarget("512480", "半导体ETF", "科技成长", NewsRadarDTO.POLARITY_BULLISH, "利好", "订单催化", 90))),
                new OvernightEventItem("fp2", "房地产销售单月数据不及预期", "财联社", List.of(),
                        "2026-12-23 11:05", "L2", "L2重要", 75, NewsRadarDTO.POLARITY_BEARISH, "利空", false, null, "",
                        List.of(new ImpactTarget("512200", "房地产ETF", "行业主题", NewsRadarDTO.POLARITY_BEARISH, "利空", "销售偏弱", 75)))
        );

        List<EtfIntradayInput> inputs = List.of(
                new EtfIntradayInput("512480", "半导体ETF", "tech", "科技/半导体", false, true, false,
                        new BigDecimal("1.050"), new BigDecimal("1.85"), new BigDecimal("25.0"),
                        new BigDecimal("0.10"), new BigDecimal("42"), new BigDecimal("48"), "UP",
                        PreMarketEtfDTO.HORIZON_SHORT, "短线波段催化"),
                new EtfIntradayInput("513050", "中概互联网ETF", "overseas", "海外/港股", true, true, false,
                        new BigDecimal("0.910"), new BigDecimal("2.10"), new BigDecimal("18.0"),
                        new BigDecimal("3.75"), new BigDecimal("25"), new BigDecimal("10"), "SIDEWAYS",
                        PreMarketEtfDTO.HORIZON_RESONANCE, "长短共振"),
                new EtfIntradayInput("512200", "房地产ETF", "cycle", "周期/地产", false, false, false,
                        new BigDecimal("1.020"), new BigDecimal("-1.35"), new BigDecimal("6.0"),
                        new BigDecimal("-0.10"), new BigDecimal("80"), new BigDecimal("15"), "DOWN",
                        PreMarketEtfDTO.HORIZON_AVOID, "避坑/防守"),
                new EtfIntradayInput("159915", "创业板ETF", "growth", "创业/科创宽基", false, true, false,
                        new BigDecimal("2.310"), new BigDecimal("0.45"), new BigDecimal("32.0"),
                        new BigDecimal("0.04"), new BigDecimal("8"), new BigDecimal("5"), "SIDEWAYS",
                        PreMarketEtfDTO.HORIZON_LONG, "长线低估配置")
        );

        List<PreMarketEtfDecision> preDecisions = List.of(
                new PreMarketEtfDecision("512480", "半导体ETF", "tech", "科技", false, true, false, false,
                        "BULLISH", "利好", PreMarketEtfDTO.HORIZON_SHORT, "短线波段催化", "", "", "", "",
                        BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ZERO, "NORMAL", null, null, null, "UP",
                        null, null, null, 70, List.of(), List.of(), null),
                new PreMarketEtfDecision("513050", "中概互联网ETF", "overseas", "海外", true, true, false, false,
                        "BULLISH", "利好", PreMarketEtfDTO.HORIZON_RESONANCE, "长短共振", "", "", "", "",
                        BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ZERO, "NORMAL", null, null, null, "SIDEWAYS",
                        null, null, null, 80, List.of(), List.of(), null),
                new PreMarketEtfDecision("512200", "房地产ETF", "cycle", "地产", false, false, false, false,
                        "BEARISH", "利空", PreMarketEtfDTO.HORIZON_AVOID, "避坑/防守", "", "", "", "",
                        BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ZERO, "NORMAL", null, null, null, "DOWN",
                        null, null, null, -50, List.of(), List.of(), null)
        );

        ComputedIntraday computed = IntradayBriefingEngine.compute(
                d, win, events,
                List.of(new IndexCard("sh000001", "000001", "上证指数", new BigDecimal("3590"), new BigDecimal("-10"), new BigDecimal("-0.28"), new BigDecimal("3800"), "2026-12-23 13:30")),
                null, List.of(), inputs, preDecisions);

        assertThat(computed.catalystUpCount()).isEqualTo(1);
        assertThat(computed.overheatWarnCount()).isEqualTo(1);
        assertThat(computed.defensiveCount()).isEqualTo(1);
        assertThat(computed.lowAbsorbCount()).isEqualTo(1);

        assertThat(computed.etfItems()).extracting(IntradayEtfItem::code, IntradayEtfItem::stance)
                .contains(
                        org.assertj.core.groups.Tuple.tuple("512480", IntradayBriefingDTO.STANCE_CATALYST_UP),
                        org.assertj.core.groups.Tuple.tuple("513050", IntradayBriefingDTO.STANCE_OVERHEAT_WARN),
                        org.assertj.core.groups.Tuple.tuple("512200", IntradayBriefingDTO.STANCE_DEFENSIVE),
                        org.assertj.core.groups.Tuple.tuple("159915", IntradayBriefingDTO.STANCE_LOW_ABSORB));

        assertThat(computed.snapshot().preMarketVerify()).hasSize(3);
        assertThat(computed.snapshot().preMarketVerify().get(0).verifyStatus()).isEqualTo("REALIZED");
        assertThat(computed.snapshot().preMarketVerify().get(1).verifyStatus()).isEqualTo("OVERHEATED");
        assertThat(computed.snapshot().preMarketVerify().get(2).verifyStatus()).isEqualTo("AVOID_HIT");

        String ruleMd = IntradayBriefingEngine.buildRuleSummaryMarkdown(computed);
        assertThat(IntradayBriefingEngine.containsBannedWord(ruleMd)).isFalse();

        String pushMd = IntradayBriefingEngine.buildCompactPushMarkdown(
                d, "11:35 午间复盘", computed.marketSummary(), events, computed.etfItems(), ruleMd);
        assertThat(pushMd.getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(3900);
        assertThat(IntradayBriefingEngine.containsBannedWord(pushMd)).isFalse();
    }
}

package com.ai.daily.premarket;

import com.ai.daily.config.PreMarketSchemaRepair;
import com.ai.daily.newsradar.NewsRadarDTO;
import com.ai.daily.newsradar.NewsRadarDTO.ImpactTarget;
import com.ai.daily.premarket.PreMarketEtfDTO.AuctionCheckView;
import com.ai.daily.premarket.PreMarketEtfDTO.OvernightEventItem;
import com.ai.daily.premarket.PreMarketEtfDTO.OvernightWindow;
import com.ai.daily.premarket.PreMarketEtfDTO.PickTrackItem;
import com.ai.daily.premarket.PreMarketEtfDTO.PreMarketBriefingView;
import com.ai.daily.premarket.PreMarketEtfDTO.PreMarketEtfDecision;
import com.ai.daily.premarket.PreMarketEtfDTO.PreMarketTrackStats;
import com.ai.daily.premarket.PreMarketEtfDTO.YesterdayFlowContext;
import com.ai.daily.premarket.PreMarketEtfEngine.ComputedPreMarket;
import com.ai.daily.premarket.PreMarketEtfEngine.EtfFactsInput;
import com.ai.daily.screener.MarketPulseDTO;
import com.ai.daily.screener.MarketPulseDTO.GlobalBenchmarkCard;
import com.ai.daily.service.push.PushReportFormat;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 交易日盘前 ETF 作战简报引擎、集合竞价哨兵、事后验证聚合与企微 4096 字节防截断单元测试（ADR-038）。
 */
class PreMarketEtfEngineTest {

    @Test
    void computesOvernightWindowAcrossWeekendAndNationalHolidays() {
        // 1. 普通周二 08:40 -> 周一 15:00 到周二 08:40
        OvernightWindow tue = PreMarketEtfEngine.computeOvernightWindow(
                LocalDate.of(2026, 12, 22), LocalDateTime.of(2026, 12, 22, 8, 40));
        assertThat(tue.prevTradingDate()).isEqualTo("2026-12-21");
        assertThat(tue.windowStart()).isEqualTo("2026-12-21 15:00");
        assertThat(tue.windowEnd()).isEqualTo("2026-12-22 08:40");

        // 2. 周一 08:40 -> 自动跨过周末回到上周五 15:00，绝不丢失周末重磅消息
        OvernightWindow mon = PreMarketEtfEngine.computeOvernightWindow(
                LocalDate.of(2026, 12, 21), LocalDateTime.of(2026, 12, 21, 8, 40));
        assertThat(mon.prevTradingDate()).isEqualTo("2026-12-18");
        assertThat(mon.windowStart()).isEqualTo("2026-12-18 15:00");

        // 3. 国庆长假后首个交易日（2026-10-08，10-01~10-07 休市）-> 自动回到 2026-09-30 15:00
        OvernightWindow postHoliday = PreMarketEtfEngine.computeOvernightWindow(
                LocalDate.of(2026, 10, 8), LocalDateTime.of(2026, 10, 8, 8, 40));
        assertThat(postHoliday.prevTradingDate()).isEqualTo("2026-09-30");
        assertThat(postHoliday.windowStart()).isEqualTo("2026-09-30 15:00");
    }

    @Test
    void classifiesResonanceShortLongAvoidEnforcesAntiSunsetAndDoesNotVetoWithYesterdayDrop() {
        LocalDate today = LocalDate.of(2026, 12, 22);
        OvernightWindow win = PreMarketEtfEngine.computeOvernightWindow(today, LocalDateTime.of(2026, 12, 22, 8, 40));

        List<OvernightEventItem> events = List.of(
                // L1 利好半导体，即使半导体昨日跌 -2.4% 也不应被昨日盘面否决
                new OvernightEventItem("fp-semi", "工信部印发国产算力芯片采购行动方案，规模超千亿元",
                        "人民财讯", List.of("人民财讯", "新浪财经"), "2026-12-21 20:30",
                        NewsRadarDTO.TIER_L1, "L1 重磅政策", 90, NewsRadarDTO.POLARITY_BULLISH, "利好",
                        true, "直接拉动国产半导体与算力采购需求", "https://example.com/1",
                        List.of(new ImpactTarget("512480", "半导体ETF", "科技成长", "BULLISH", "利好", "国产算力订单增量", 94))),
                // L1 利好券商（周期波段品种 -> 进入短线而非长线底仓）
                new OvernightEventItem("fp-broker", "证监会发布并购重组与资本市场优化政策，支持头部券商做优做强",
                        "证券时报", List.of("证券时报"), "2026-12-21 19:15",
                        NewsRadarDTO.TIER_L1, "L1 重磅政策", 84, NewsRadarDTO.POLARITY_BULLISH, "利好",
                        false, null, "https://example.com/2",
                        List.of(new ImpactTarget("512000", "券商ETF", "金融地产", "BULLISH", "利好", "并购重组业务增量", 90))),
                // 利空黄金
                new OvernightEventItem("fp-gold", "美联储官员释放强鹰派信号，美元指数走强压制国际金价",
                        "华尔街见闻", List.of("华尔街见闻"), "2026-12-22 04:10",
                        NewsRadarDTO.TIER_L2, "L2 行业与数据", 76, NewsRadarDTO.POLARITY_BEARISH, "利空",
                        true, "鹰派推高美债收益率，短线压制黄金", "https://example.com/3",
                        List.of(new ImpactTarget("518880", "黄金ETF", "黄金与海外", "BEARISH", "利空", "强美元压制金价", 88)))
        );

        List<EtfFactsInput> inputs = List.of(
                // 半导体：低估值 + 昨跌 -2.4% + 隔夜 L1 利好 + 昨净申购 2.8 亿 -> 必须进 RESONANCE（长短共振）
                new EtfFactsInput("512480", "半导体ETF", "tech", "科技成长", false, false, false,
                        new BigDecimal("1.020"), new BigDecimal("-2.40"), new BigDecimal("0.05"),
                        new BigDecimal("40.0"), new BigDecimal("26.0"), new BigDecimal("30.0"),
                        "UP", new BigDecimal("9.2"), new BigDecimal("2.8"), new BigDecimal("6.5")),
                // 券商：低价但属于周期波段（反夕阳护栏）+ 隔夜 L1 利好 -> 只能进 SHORT_TERM，绝不进 RESONANCE / LONG_TERM
                new EtfFactsInput("512000", "券商ETF", "finance", "金融地产", false, false, false,
                        new BigDecimal("0.980"), new BigDecimal("0.30"), new BigDecimal("0.02"),
                        new BigDecimal("18.0"), new BigDecimal("22.0"), new BigDecimal("25.0"),
                        "SIDEWAYS", new BigDecimal("-1.5"), new BigDecimal("1.2"), new BigDecimal("2.0")),
                // 房地产：极低价位、无隔夜利好、周期弱势 -> 反夕阳护栏拦截，不得推荐为 LONG_TERM
                new EtfFactsInput("512200", "房地产ETF", "finance", "金融地产", false, false, false,
                        new BigDecimal("0.450"), new BigDecimal("-0.50"), new BigDecimal("0.01"),
                        new BigDecimal("10.0"), new BigDecimal("12.0"), new BigDecimal("15.0"),
                        "DOWN", new BigDecimal("-16.0"), null, null),
                // 沪深300：无隔夜强催化 + 低估值 + 核心白名单 -> LONG_TERM（长线低估配置）
                new EtfFactsInput("510300", "沪深300ETF", "broad", "核心宽基", false, false, false,
                        new BigDecimal("3.980"), new BigDecimal("-0.10"), new BigDecimal("0.01"),
                        new BigDecimal("11.8"), new BigDecimal("24.0"), new BigDecimal("28.0"),
                        "SIDEWAYS", new BigDecimal("3.5"), new BigDecimal("4.2"), new BigDecimal("9.0")),
                // 纳指：隔夜纳指大涨 +1.8% 但场内溢价 +3.85% -> 高溢价红灯强制进 AVOID
                new EtfFactsInput("513100", "纳指ETF", "overseas_gold", "黄金与海外", true, false, false,
                        new BigDecimal("1.920"), new BigDecimal("0.80"), new BigDecimal("3.85"),
                        new BigDecimal("31.0"), new BigDecimal("60.0"), new BigDecimal("68.0"),
                        "UP", new BigDecimal("21.0"), null, null),
                // 黄金：隔夜利空 -> AVOID
                new EtfFactsInput("518880", "黄金ETF", "overseas_gold", "黄金与海外", false, false, false,
                        new BigDecimal("6.120"), new BigDecimal("0.20"), new BigDecimal("0.03"),
                        null, null, new BigDecimal("60.0"),
                        "SIDEWAYS", new BigDecimal("14.0"), new BigDecimal("-1.8"), null)
        );

        List<GlobalBenchmarkCard> globals = List.of(
                new GlobalBenchmarkCard("usIXIC", "纳斯达克", "美股隔夜", new BigDecimal("20100.00"), new BigDecimal("1.80"), "05:00")
        );
        YesterdayFlowContext flow = new YesterdayFlowContext(
                "2026-12-21", new BigDecimal("16200"), new BigDecimal("62"),
                new BigDecimal("54.2"), new BigDecimal("32.5"), "2026-12-21 两市成交 16200亿 · 南向 +54.2亿港元");

        ComputedPreMarket res = PreMarketEtfEngine.compute(today, win, events, globals, flow, List.of(), inputs);

        PreMarketEtfDecision semi = find(res, "512480");
        assertThat(semi.signal()).isEqualTo(MarketPulseDTO.SIGNAL_BULLISH);
        assertThat(semi.horizon()).isEqualTo(PreMarketEtfDTO.HORIZON_RESONANCE);
        assertThat(semi.catalysts()).anyMatch(c -> c.contains("净申购"));

        PreMarketEtfDecision broker = find(res, "512000");
        assertThat(broker.longTermEligible()).isFalse();
        assertThat(broker.horizon()).isEqualTo(PreMarketEtfDTO.HORIZON_SHORT);

        PreMarketEtfDecision estate = find(res, "512200");
        assertThat(estate.longTermEligible()).isFalse();
        assertThat(estate.horizon()).isNotEqualTo(PreMarketEtfDTO.HORIZON_LONG);

        PreMarketEtfDecision csi300 = find(res, "510300");
        assertThat(csi300.horizon()).isEqualTo(PreMarketEtfDTO.HORIZON_LONG);

        PreMarketEtfDecision ndx = find(res, "513100");
        assertThat(ndx.horizon()).isEqualTo(PreMarketEtfDTO.HORIZON_AVOID);
        assertThat(ndx.entryAction()).contains("溢价");

        PreMarketEtfDecision gold = find(res, "518880");
        assertThat(gold.horizon()).isEqualTo(PreMarketEtfDTO.HORIZON_AVOID);

        // 企微 4096 字节紧凑推送与合规词检验
        String ruleMd = PreMarketEtfEngine.buildRuleSummaryMarkdown(res);
        PreMarketBriefingView view = new PreMarketBriefingView(
                today.toString(), true, res.marketSummary(), res.overnight(),
                res.resonanceCount(), res.shortTermCount(), res.longTermCount(),
                res.avoidCount(), res.bullishCount(),
                res.headlineEvents(), res.etfDecisions(), ruleMd, false, false, null, false,
                "2026-12-22 08:40", List.of(), null, PreMarketEtfDTO.DISCLAIMER);
        String pushTitle = PreMarketEtfEngine.buildPushTitle(view);
        String pushMd = PreMarketEtfEngine.formatCompactPushMarkdown(view);
        String wecom = PushReportFormat.wecomMarkdown(pushTitle, pushMd, 4096);

        assertThat(wecom.getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(4096);
        assertThat(pushMd).contains("半导体ETF").contains("券商ETF").contains("沪深300ETF");
        assertThat(PreMarketEtfEngine.containsBannedWord(ruleMd)).isFalse();
        assertThat(PreMarketEtfEngine.containsBannedWord(pushMd)).isFalse();
        assertThat(PreMarketEtfEngine.containsBannedWord(pushTitle)).isFalse();
    }

    @Test
    void evaluatesAuctionAntiChaseGuardAndAggregatesTrackStats() {
        LocalDateTime t = LocalDateTime.of(2026, 12, 22, 9, 26);

        AuctionCheckView overheatedGap = PreMarketEtfEngine.evaluateAuctionCheck(
                t, new BigDecimal("1.000"), new BigDecimal("1.032"), new BigDecimal("0.10"), "BULLISH");
        assertThat(overheatedGap.verdictCode()).isEqualTo(PreMarketEtfDTO.AUCTION_OVERHEATED);

        AuctionCheckView overheatedPrem = PreMarketEtfEngine.evaluateAuctionCheck(
                t, new BigDecimal("1.000"), new BigDecimal("1.005"), new BigDecimal("2.10"), "BULLISH");
        assertThat(overheatedPrem.verdictCode()).isEqualTo(PreMarketEtfDTO.AUCTION_OVERHEATED);

        AuctionCheckView rational = PreMarketEtfEngine.evaluateAuctionCheck(
                t, new BigDecimal("1.000"), new BigDecimal("1.008"), new BigDecimal("0.08"), "BULLISH");
        assertThat(rational.verdictCode()).isEqualTo(PreMarketEtfDTO.AUCTION_RATIONAL);

        AuctionCheckView gapDown = PreMarketEtfEngine.evaluateAuctionCheck(
                t, new BigDecimal("1.000"), new BigDecimal("0.985"), new BigDecimal("0.02"), "BULLISH");
        assertThat(gapDown.verdictCode()).isEqualTo(PreMarketEtfDTO.AUCTION_GAP_DOWN);

        // 事后验证账本聚合校验
        List<PickTrackItem> tracks = List.of(
                new PickTrackItem("2026-12-18", "512480", "半导体ETF", "RESONANCE", "长短共振", "进场",
                        new BigDecimal("0.8"), "RATIONAL", new BigDecimal("1.90"), new BigDecimal("1.10"),
                        new BigDecimal("3.40"), new BigDecimal("4.20")),
                new PickTrackItem("2026-12-19", "518880", "黄金ETF", "AVOID", "避坑", "防守",
                        null, null, new BigDecimal("-1.20"), null, new BigDecimal("-2.10"), null)
        );
        PreMarketTrackStats stats = PreMarketEtfEngine.aggregateTrackStats(30, tracks);
        assertThat(stats.totalTracked()).isEqualTo(2);
        assertThat(stats.buckets()).hasSize(2);
        // 避坑组收益为负计为“成功避坑”胜率 100%
        assertThat(stats.buckets().get(1).t0WinRatePct()).isEqualByComparingTo("100.0");

        // 表自愈检查校验
        assertThat(PreMarketSchemaRepair.missingTables(List.of())).containsExactly(
                PreMarketSchemaRepair.TABLE_BRIEFING, PreMarketSchemaRepair.TABLE_PICK_TRACK);
        assertThat(PreMarketSchemaRepair.missingTables(PreMarketSchemaRepair.allTables())).isEmpty();
    }

    @Test
    void detectsSevenDaySectorResonanceAndContrarianEtfFlowForRobotics() {
        LocalDate today = LocalDate.of(2026, 12, 24);
        OvernightWindow win = PreMarketEtfEngine.computeOvernightWindow(today, LocalDateTime.of(2026, 12, 24, 8, 40));

        // 1. 隔夜事件：12月23日晚宇树科技进厂（L2 产业商业化）
        List<OvernightEventItem> overnightEvents = List.of(
                new OvernightEventItem("fp-unitree", "宇树科技G1-D双臂人形机器人部署到汽车零部件工厂产线",
                        NewsRadarDTO.SOURCE_TECH_RSS, List.of(NewsRadarDTO.SOURCE_TECH_RSS), "2026-12-23 21:10",
                        NewsRadarDTO.TIER_L2, "L2 产业商业化", 68, NewsRadarDTO.POLARITY_BULLISH, "利好",
                        false, null, "https://example.com/unitree",
                        List.of(new ImpactTarget("562500", "机器人ETF", "科技成长", "BULLISH", "利好", "人形机器人进入工业产线", 90)))
        );

        // 2. 近 7 日前置催化：12月18日九部门标准体系指南（L1 产业政策）+ 12月22日 Figure The Loop（L2 产业商业化）
        List<OvernightEventItem> recent7d = List.of(
                new OvernightEventItem("fp-miit", "工信部等九部门发布《国家人形机器人产业标准体系建设指南（2026版）》",
                        NewsRadarDTO.SOURCE_STCN, List.of(NewsRadarDTO.SOURCE_STCN), "2026-12-18 17:00",
                        NewsRadarDTO.TIER_L1, "L1 产业政策", 88, NewsRadarDTO.POLARITY_BULLISH, "利好",
                        false, null, "https://example.com/miit",
                        List.of(new ImpactTarget("562500", "机器人ETF", "科技成长", "BULLISH", "利好", "国家标准体系落地", 90))),
                new OvernightEventItem("fp-figure", "美国Figure发布The Loop项目，400台人形机器人集中真实环境训练",
                        NewsRadarDTO.SOURCE_WSCN, List.of(NewsRadarDTO.SOURCE_WSCN), "2026-12-22 22:00",
                        NewsRadarDTO.TIER_L2, "L2 产业商业化", 68, NewsRadarDTO.POLARITY_BULLISH, "利好",
                        false, null, "https://example.com/figure",
                        List.of(new ImpactTarget("562500", "机器人ETF", "科技成长", "BULLISH", "利好", "海外商业化训练提速", 90)))
        );

        // 3. 562500 昨日大跌 -2.99%，却获 1.4 亿元官方净申购（逆势资金吸筹），PE 分位 69.9%（非低估但具备强波段催化）
        List<EtfFactsInput> inputs = List.of(
                new EtfFactsInput("562500", "机器人ETF", "tech", "科技成长", false, true, false,
                        new BigDecimal("0.876"), new BigDecimal("-2.99"), new BigDecimal("0.04"),
                        new BigDecimal("41.71"), new BigDecimal("69.9"), new BigDecimal("42.0"),
                        "SIDEWAYS", new BigDecimal("7.1"), new BigDecimal("1.40"), new BigDecimal("2.60"))
        );

        ComputedPreMarket res = PreMarketEtfEngine.compute(
                today, win, overnightEvents, recent7d, List.of(), null, List.of(), inputs);

        // 精准检出近 7 日跨 3 天 3 重共振（国家政策 + 产业商业化 + 昨日净申购）
        assertThat(res.overnight().sectorResonances()).hasSize(1);
        var resonance = res.overnight().sectorResonances().get(0);
        assertThat(resonance.code()).isEqualTo("562500");
        assertThat(resonance.distinctDays()).isEqualTo(3);
        assertThat(resonance.eventCount()).isEqualTo(3);
        assertThat(resonance.hasPolicy()).isTrue();
        assertThat(resonance.hasIndustry()).isTrue();
        assertThat(resonance.hasFlowSupport()).isTrue();

        // 精准检出昨日 ETF 逆势吸筹异动
        assertThat(res.overnight().contrarianFlows()).hasSize(1);
        var cf = res.overnight().contrarianFlows().get(0);
        assertThat(cf.code()).isEqualTo("562500");
        assertThat(cf.flowTag()).isEqualTo("逆势吸筹");

        // 562500 盘前决策不再漏网，明确给出短线波段催化 + 逆势吸筹/多日共振因子，且零禁用词
        PreMarketEtfDecision robot = find(res, "562500");
        assertThat(robot.signal()).isEqualTo(MarketPulseDTO.SIGNAL_BULLISH);
        assertThat(robot.horizon()).isEqualTo(PreMarketEtfDTO.HORIZON_SHORT);
        assertThat(robot.catalysts()).anyMatch(c -> c.contains("逆势净申购") || c.contains("共振"));
        String ruleMd = PreMarketEtfEngine.buildRuleSummaryMarkdown(res);
        assertThat(ruleMd).contains("机器人ETF");
        assertThat(PreMarketEtfEngine.containsBannedWord(ruleMd)).isFalse();
    }

    private static PreMarketEtfDecision find(ComputedPreMarket res, String code) {
        return res.etfDecisions().stream().filter(d -> code.equals(d.code())).findFirst().orElseThrow();
    }
}

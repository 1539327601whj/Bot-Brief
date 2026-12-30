package com.ai.daily.screener;

import com.ai.daily.config.MarketPulseSchemaRepair;
import com.ai.daily.dto.SubscriptionDTO;
import com.ai.daily.entity.PushChannel;
import com.ai.daily.entity.Subscription;
import com.ai.daily.screener.MarketPulseDTO.EtfPulseCard;
import com.ai.daily.screener.MarketPulseDTO.GlobalBenchmarkCard;
import com.ai.daily.screener.MarketPulseDTO.PremiumRiskView;
import com.ai.daily.screener.MarketPulseDTO.PriceVolumeVerifyView;
import com.ai.daily.screener.MarketPulseDTO.PulseNewsItem;
import com.ai.daily.screener.MarketPulseDTO.PulseSnapshot;
import com.ai.daily.screener.MarketPulseDTO.SentinelStatusView;
import com.ai.daily.screener.MarketPulseDTO.SignalTrackRecordView;
import com.ai.daily.screener.MarketPulseDTO.ValuationQuadrantView;
import com.ai.daily.screener.MarketPulseJournalService.JournalRow;
import com.ai.daily.screener.MarketPulseRuleEngine.EtfValuationContext;
import com.ai.daily.screener.MarketPulseRuleEngine.GlobalSpec;
import com.ai.daily.screener.MarketPulseRuleEngine.RawNews;
import com.ai.daily.screener.MarketPulseRuleEngine.RawQuote;
import com.ai.daily.service.PushChannelService;
import com.ai.daily.service.PushLogService;
import com.ai.daily.service.SubscriptionPreferences;
import com.ai.daily.service.SubscriptionService;
import com.ai.daily.service.push.PushDispatcher;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MarketPulseAdvancedFeaturesTest {

    private static final LocalDateTime INTRADAY_NOW = LocalDateTime.of(2026, 12, 7, 10, 40, 0);

    @Test
    void evaluatesValuationQuadrantsAcrossFourCornersAndGoldPriceFallback() {
        EtfValuationContext lowPe = new EtfValuationContext(
                new BigDecimal("11.5"), new BigDecimal("18.4"), "csindex", new BigDecimal("22.0"));
        ValuationQuadrantView q1 = MarketPulseRuleEngine.evaluateQuadrant(MarketPulseDTO.SIGNAL_BULLISH, lowPe, false);
        assertThat(q1.quadrantCode()).isEqualTo("LOW_BULLISH");
        assertThat(q1.quadrantLabel()).isEqualTo("底部共振·重点关注");

        ValuationQuadrantView q2 = MarketPulseRuleEngine.evaluateQuadrant(MarketPulseDTO.SIGNAL_BEARISH, lowPe, false);
        assertThat(q2.quadrantCode()).isEqualTo("LOW_ACCUMULATE");
        assertThat(q2.quadrantLabel()).isEqualTo("左侧磨底·底仓钝化观察");

        EtfValuationContext highPe = new EtfValuationContext(
                new BigDecimal("42.0"), new BigDecimal("86.5"), "danjuan", new BigDecimal("90.0"));
        ValuationQuadrantView q3 = MarketPulseRuleEngine.evaluateQuadrant(MarketPulseDTO.SIGNAL_BULLISH, highPe, false);
        assertThat(q3.quadrantCode()).isEqualTo("HIGH_HARVEST");
        assertThat(q3.quadrantLabel()).isEqualTo("高位利好·谨防波段兑现");

        ValuationQuadrantView q4 = MarketPulseRuleEngine.evaluateQuadrant(MarketPulseDTO.SIGNAL_BEARISH, highPe, false);
        assertThat(q4.quadrantCode()).isEqualTo("HIGH_DEFEND");

        // 黄金 ETF 无 PE 分位，使用近 1 年价格分位，但严格标明 PRICE_1Y 且不冒充 PE 低估区
        EtfValuationContext goldLow = new EtfValuationContext(null, null, null, new BigDecimal("24.0"));
        ValuationQuadrantView qGold = MarketPulseRuleEngine.evaluateQuadrant(MarketPulseDTO.SIGNAL_BULLISH, goldLow, true);
        assertThat(qGold.quadrantCode()).isEqualTo("LOW_BULLISH");
        assertThat(qGold.metricBasis()).isEqualTo(MarketPulseDTO.METRIC_BASIS_PRICE_1Y);
        assertThat(qGold.valuationZone()).isEqualTo("UNKNOWN");
        assertThat(qGold.priceZone()).isEqualTo("LOW");
        assertThat(qGold.quadrantLabel()).contains("价格低位").doesNotContain("低估");
        assertThat(qGold.actionHint()).contains("近1年价格分位 24.00%").contains("暂无PE估值");

        // 无 PE 的普通 ETF 处于价格低位且震荡：不能标为低估区，因子标签也不得标“长线低估区”
        ValuationQuadrantView qNoPeWait = MarketPulseRuleEngine.evaluateQuadrant(MarketPulseDTO.SIGNAL_WAIT, goldLow, false);
        assertThat(qNoPeWait.metricBasis()).isEqualTo(MarketPulseDTO.METRIC_BASIS_PRICE_1Y);
        assertThat(qNoPeWait.valuationZone()).isEqualTo("UNKNOWN");
        assertThat(qNoPeWait.quadrantLabel()).contains("价格低位").contains("缺PE");

        PulseSnapshot noPeSnap = MarketPulseRuleEngine.evaluate(
                INTRADAY_NOW, Map.of(), Map.of(), Map.of("512480", goldLow),
                null, null, List.of(), Map.of(),
                List.of(MarketPulseRuleEngine.DEFAULT_ETFS.get(4)), List.of(), null);
        assertThat(noPeSnap.etfs().get(0).catalysts()).doesNotContain("长线低估区").contains("价格低位·无PE");
    }

    @Test
    void detectsQdiiHighPremiumDangerAndPrependsRiskWarning() {
        // 实测形态：现价 2.116，IOPV 1.7954，溢价率 +17.86%
        RawQuote qdiiQuote = new RawQuote(
                "sh513100", "513100", "纳指ETF国泰",
                new BigDecimal("2.116"), new BigDecimal("2.090"),
                new BigDecimal("2.100"), new BigDecimal("2.120"), new BigDecimal("2.095"),
                new BigDecimal("0.026"), new BigDecimal("1.24"),
                new BigDecimal("239220000"), new BigDecimal("20493000000"),
                new BigDecimal("1.35"), new BigDecimal("1.7954"), new BigDecimal("17.86"),
                INTRADAY_NOW, "tencent"
        );
        PremiumRiskView risk = MarketPulseRuleEngine.evaluatePremiumRisk(qdiiQuote, true);
        assertThat(risk).isNotNull();
        assertThat(risk.level()).isEqualTo("DANGER");
        assertThat(risk.label()).contains("+17.86%").contains("高溢价红灯");

        List<RawNews> news = List.of(new RawNews(
                "", "【纳斯达克科技龙头业绩超预期大涨，美股走强】英伟达与微软领涨。",
                INTRADAY_NOW.minusMinutes(20), "新浪财经 7x24", "https://example.com/ndx", List.of("国际", "焦点")
        ));
        PulseSnapshot snap = MarketPulseRuleEngine.evaluate(
                INTRADAY_NOW, Map.of("sh513100", qdiiQuote), Map.of(), Map.of(),
                null, null, news, Map.of(),
                List.of(MarketPulseRuleEngine.DEFAULT_ETFS.get(13)), List.of(), null
        );
        EtfPulseCard ndxCard = snap.etfs().get(0);
        assertThat(ndxCard.rationale()).startsWith("【高溢价风控：");
        assertThat(ndxCard.headline()).contains("高溢价风险");
    }

    @Test
    void classifiesNewsTiersAndCatchesIntradayFadeOneDayTrap() {
        List<RawNews> raw = List.of(
                new RawNews("", "【央行宣布降准0.5个百分点释放长期资金约1万亿元】支持实体经济稳增长。",
                        INTRADAY_NOW.minusMinutes(10), "新浪财经 7x24", "https://example.com/l1", List.of("宏观", "焦点")),
                new RawNews("", "【工信部印发人工智能行业行动方案指导意见】推动算力基础设施建设。",
                        INTRADAY_NOW.minusMinutes(20), "新浪财经 7x24", "https://example.com/l2", List.of("行业")),
                new RawNews("", "【外围机构观点称算力人工智能热度回暖提振关注】市场讨论升温。",
                        INTRADAY_NOW.minusMinutes(30), "新浪财经 7x24", "https://example.com/l3", List.of("市场"))
        );
        List<PulseNewsItem> cleaned = MarketPulseRuleEngine.cleanAndDeduplicateNews(raw, false);
        assertThat(cleaned).hasSize(3);
        assertThat(cleaned.get(0).tier()).isEqualTo(MarketPulseDTO.TIER_L1);
        assertThat(cleaned.get(1).tier()).isEqualTo(MarketPulseDTO.TIER_L2);
        assertThat(cleaned.get(2).tier()).isEqualTo(MarketPulseDTO.TIER_L3);

        // 模拟 L3 题材吹风 + 日内曾冲高至 1.035 (+3.5%) 后大幅回落至 1.003 (+0.3%，最低 1.000) -> 留存度仅 9%，触发防一日游警示并降为震荡等待
        RawQuote fadeQuote = new RawQuote(
                "sh515070", "515070", "人工智能ETF",
                new BigDecimal("1.003"), new BigDecimal("1.000"),
                new BigDecimal("1.015"), new BigDecimal("1.035"), new BigDecimal("1.000"),
                new BigDecimal("0.003"), new BigDecimal("0.30"),
                new BigDecimal("500000000"), new BigDecimal("6000000000"),
                new BigDecimal("1.85"), new BigDecimal("1.002"), new BigDecimal("0.10"),
                INTRADAY_NOW, "tencent"
        );
        PriceVolumeVerifyView tape = MarketPulseRuleEngine.evaluateTapeVerify(fadeQuote, 15.0);
        assertThat(tape.verifyCode()).isEqualTo("FADE_WARNING");
        assertThat(tape.verifyLabel()).contains("冲高回落");

        PulseSnapshot snap = MarketPulseRuleEngine.evaluate(
                INTRADAY_NOW, Map.of("sh515070", fadeQuote), Map.of(), Map.of(),
                null, null, List.of(raw.get(2)), Map.of(),
                List.of(MarketPulseRuleEngine.DEFAULT_ETFS.get(5)), List.of(), null
        );
        assertThat(snap.etfs().get(0).signal()).isEqualTo(MarketPulseDTO.SIGNAL_WAIT);
        assertThat(snap.etfs().get(0).headline()).contains("一日游");
    }

    @Test
    void parsesTencentIopvAndGlobalOvernightBenchmarks() {
        String[] f = new String[88];
        for (int i = 0; i < f.length; i++) f[i] = "0";
        f[1] = "纳指ETF国泰";
        f[2] = "513100";
        f[3] = "2.116";
        f[4] = "2.137";
        f[5] = "2.137";
        f[30] = "20261207150000";
        f[31] = "-0.021";
        f[32] = "-0.98";
        f[33] = "2.137";
        f[34] = "2.106";
        f[37] = "23922";
        f[45] = "204.93";
        f[49] = "0.66";
        f[77] = "17.86";
        f[78] = "1.7954";
        Map<String, RawQuote> quotes = new LinkedHashMap<>();
        MarketPulseClient.parseTencentQuotes("v_sh513100=\"" + String.join("~", f) + "\";", quotes);
        RawQuote q = quotes.get("sh513100");
        assertThat(q.volumeRatio()).isEqualByComparingTo("0.66");
        assertThat(q.iopv()).isEqualByComparingTo("1.7954");
        assertThat(q.premiumRatePct()).isEqualByComparingTo("17.86");

        Map<String, GlobalSpec> specBySym = new LinkedHashMap<>();
        for (GlobalSpec gs : MarketPulseRuleEngine.GLOBAL_BENCHMARKS) specBySym.put(gs.symbol(), gs);
        Map<String, GlobalBenchmarkCard> globals = new LinkedHashMap<>();

        String[] gf = new String[36];
        for (int i = 0; i < gf.length; i++) gf[i] = "0";
        gf[1] = "纳斯达克";
        gf[2] = ".IXIC";
        gf[3] = "24186.78";
        gf[30] = "2026-12-04 17:15:59";
        gf[32] = "-2.37";
        String[] hxc = new String[36];
        for (int i = 0; i < hxc.length; i++) hxc[i] = "0";
        hxc[1] = "纳斯达克中国金龙指数";
        hxc[2] = ".HXC";
        hxc[3] = "5492.09";
        hxc[30] = "2026-12-22 17:15:59";
        hxc[32] = "1.24";
        String[] hsi = new String[36];
        for (int i = 0; i < hsi.length; i++) hsi[i] = "0";
        hsi[1] = "恒生指数";
        hsi[2] = "HSI";
        hsi[3] = "22496.090";
        hsi[30] = "2026/12/29 18:31:05";
        hsi[32] = "0.50";
        MarketPulseClient.parseTencentGlobalQuotes(
                "v_usIXIC=\"" + String.join("~", gf) + "\";\nv_usHXC=\"" + String.join("~", hxc)
                        + "\";\nv_hkHSI=\"" + String.join("~", hsi) + "\";",
                specBySym, globals);

        String sinaGlobal = """
                var hq_str_gb_sox="费交所半导体股指数,9662.6352,-4.57,2026-12-23 06:16:01,-462.9811";
                var hq_str_znb_NKY="日经225,60413.3100,-600.29,-0.98,2:12 AM,1759126320,2026-12-23,09:50:05";
                var hq_str_hf_CHA50CFD="12673.090,,12670.000,12672.000,12690.000,12651.000,20:34:44,12660.000,12662.000,982777,59,22,2026-12-07,富时中国A50期货";
                var hq_str_hf_OIL="90.966,,90.970,90.980,91.440,90.920,09:50:28,91.340,91.300,0,1,12,2026-12-23,布伦特原油,4609";
                var hq_str_DINIW="09:50:40,106.1664,106.1664,106.1310,885,106.1468,106.1825,106.0940,106.1664,美元指数,2026-12-23";
                var hq_str_fx_susdcnh="08:56:37,6.669700,6.670000,6.670800,34,6.671600,6.671700,6.668300,6.669700,离岸人民币（香港）,-0.020000,-0.001100,0.0005096,,6.995700,6.642700,,2026-12-30";
                """;
        MarketPulseClient.parseSinaGlobalQuotes(sinaGlobal, specBySym, globals);

        assertThat(globals).containsKeys("usIXIC", "usHXC", "hkHSI", "gb_sox", "znb_NKY", "hf_CHA50CFD", "hf_OIL", "DINIW", "fx_susdcnh");
        assertThat(globals.get("usIXIC").pctChange()).isEqualByComparingTo("-2.37");
        // 美股冬令时 EST -> 北京时间 +13h，且保留美东交易日 2026-12-04 防止 K 线跨日错位
        assertThat(globals.get("usIXIC").quoteTime()).isEqualTo("2026-12-04 17:15:59");
        assertThat(globals.get("usIXIC").quoteTimeBeijing()).isEqualTo("2026-12-05 06:15:59");
        assertThat(globals.get("usIXIC").marketTradeDate()).isEqualTo("2026-12-04");
        assertThat(globals.get("usIXIC").timeSourceNote()).contains("美东 2026-12-04").contains("北京时间 2026-12-05 06:15");
        assertThat(globals.get("usHXC").price()).isEqualByComparingTo("5492.09");
        assertThat(globals.get("usHXC").pctChange()).isEqualByComparingTo("1.24");
        assertThat(globals.get("usHXC").quoteTimeBeijing()).isEqualTo("2026-12-23 06:15:59");
        assertThat(globals.get("usHXC").marketTradeDate()).isEqualTo("2026-12-22");
        // 港股斜杠格式归一化为连字符标准北京时间
        assertThat(globals.get("hkHSI").quoteTime()).isEqualTo("2026-12-29 18:31:05");
        assertThat(globals.get("hkHSI").quoteTimeBeijing()).isEqualTo("2026-12-29 18:31:05");
        // 费城半导体原始为北京时间 2026-12-23 06:16:01，反推美东交易日 2026-12-22 与 usHXC 完全一致
        assertThat(globals.get("gb_sox").price()).isEqualByComparingTo("9662.64");
        assertThat(globals.get("gb_sox").pctChange()).isEqualByComparingTo("-4.57");
        assertThat(globals.get("gb_sox").quoteTimeBeijing()).isEqualTo("2026-12-23 06:16:01");
        assertThat(globals.get("gb_sox").marketTradeDate()).isEqualTo("2026-12-22");
        assertThat(globals.get("znb_NKY").price()).isEqualByComparingTo("60413.31");
        assertThat(globals.get("znb_NKY").pctChange()).isEqualByComparingTo("-0.98");
        assertThat(globals.get("hf_OIL").price()).isEqualByComparingTo("90.97");
        assertThat(globals.get("hf_OIL").pctChange()).isEqualByComparingTo("-0.41");
        assertThat(globals.get("DINIW").price()).isEqualByComparingTo("106.17");
        assertThat(globals.get("DINIW").pctChange()).isEqualByComparingTo("0.03");
        assertThat(globals.get("DINIW").quoteTimeBeijing()).isEqualTo("2026-12-23 09:50:40");
        assertThat(globals.get("hf_CHA50CFD").price()).isEqualByComparingTo("12673.09");
        // 离岸人民币 18 字段尾部日期 [17] 正确提取，不再丢失日期
        assertThat(globals.get("fx_susdcnh").price()).isEqualByComparingTo("6.6697");
        assertThat(globals.get("fx_susdcnh").quoteTime()).isEqualTo("2026-12-30 08:56:37");
        assertThat(globals.get("fx_susdcnh").quoteTimeBeijing()).isEqualTo("2026-12-30 08:56:37");
        assertThat(globals.get("fx_susdcnh").marketTradeDate()).isEqualTo("2026-12-30");

        // 历史 6 字段 JSON 反序列化向后兼容验证
        try {
            var om = new com.fasterxml.jackson.databind.ObjectMapper();
            GlobalBenchmarkCard legacy = om.readValue(
                    "{\"symbol\":\"usIXIC\",\"name\":\"纳斯达克\",\"regionTag\":\"美股隔夜\",\"price\":24936.33,\"pctChange\":-0.61,\"quoteTime\":\"2026-12-29 17:15:59\"}",
                    GlobalBenchmarkCard.class);
            assertThat(legacy.symbol()).isEqualTo("usIXIC");
            assertThat(legacy.quoteTime()).isEqualTo("2026-12-29 17:15:59");
            assertThat(legacy.quoteTimeBeijing()).isNull();
        } catch (Exception e) {
            throw new AssertionError("旧版 6 字段 GlobalBenchmarkCard JSON 反序列化失败", e);
        }
    }

    @Test
    void settlesJournalForwardReturnsAndSummarizesTrackRecord() {
        assertThat(MarketPulseSchemaRepair.missingTables(List.of())).containsExactly("market_pulse_signal_journal");
        assertThat(MarketPulseSchemaRepair.createSql("market_pulse_signal_journal")).contains("uk_market_pulse_journal_day_etf");

        List<PricePositionCalculator.Bar> bars = List.of(
                new PricePositionCalculator.Bar(LocalDate.of(2026, 11, 20), new BigDecimal("1.000")),
                new PricePositionCalculator.Bar(LocalDate.of(2026, 11, 23), new BigDecimal("1.020")), // T+1: +2.00%
                new PricePositionCalculator.Bar(LocalDate.of(2026, 11, 24), new BigDecimal("1.010")),
                new PricePositionCalculator.Bar(LocalDate.of(2026, 11, 25), new BigDecimal("1.045")), // T+3: +4.50%
                new PricePositionCalculator.Bar(LocalDate.of(2026, 11, 26), new BigDecimal("1.030")),
                new PricePositionCalculator.Bar(LocalDate.of(2026, 11, 27), new BigDecimal("1.060"))  // T+5: +6.00%
        );

        JournalRow unsettled = new JournalRow(
                1L, LocalDate.of(2026, 11, 20), "512480",
                MarketPulseDTO.SIGNAL_BULLISH, new BigDecimal("1.000"), null, null, null
        );
        JournalRow settled = MarketPulseJournalService.trySettleRow(unsettled, bars);
        assertThat(settled.t1ReturnPct()).isEqualByComparingTo("2.00");
        assertThat(settled.t3ReturnPct()).isEqualByComparingTo("4.50");
        assertThat(settled.t5ReturnPct()).isEqualByComparingTo("6.00");

        JournalRow secondBull = new JournalRow(
                2L, LocalDate.of(2026, 11, 10), "512480",
                MarketPulseDTO.SIGNAL_BULLISH, new BigDecimal("1.000"),
                new BigDecimal("-1.00"), new BigDecimal("1.50"), new BigDecimal("2.00")
        );
        SignalTrackRecordView summary = MarketPulseJournalService.summarizeRows(List.of(settled, secondBull));
        assertThat(summary.totalRecordedDays()).isEqualTo(2);
        assertThat(summary.bullishStats().triggerCount()).isEqualTo(2);
        assertThat(summary.bullishStats().t1PositiveRatePct()).isEqualByComparingTo("50");
        assertThat(summary.bullishStats().t3MedianReturnPct()).isEqualByComparingTo("3.00");
        assertThat(summary.bullishStats().t5MedianReturnPct()).isEqualByComparingTo("4.00");

        // 缺失信号基准日（2026-11-20 缺失）时严禁顺延到 11-23 当基准
        List<PricePositionCalculator.Bar> missingBaseBars = bars.subList(1, bars.size());
        JournalRow missingBaseSettled = MarketPulseJournalService.trySettleRow(unsettled, missingBaseBars);
        assertThat(missingBaseSettled.t1ReturnPct()).isNull();
        assertThat(missingBaseSettled.t3ReturnPct()).isNull();

        // 缺失 T+1（2026-11-23）时，t1 必须留 null 严禁拿 T+2 顶替，而 T+3/T+5 仍按精确交易日结算
        List<PricePositionCalculator.Bar> missingT1Bars = List.of(
                bars.get(0), bars.get(2), bars.get(3), bars.get(4), bars.get(5));
        JournalRow missingT1Settled = MarketPulseJournalService.trySettleRow(unsettled, missingT1Bars);
        assertThat(missingT1Settled.t1ReturnPct()).isNull();
        assertThat(missingT1Settled.t3ReturnPct()).isEqualByComparingTo("4.50");
        assertThat(missingT1Settled.t5ReturnPct()).isEqualByComparingTo("6.00");
    }

    @Test
    void intradaySentinelDispatchesBreakingMacroOnceWithIdempotentClaim() throws Exception {
        SubscriptionService subService = mock(SubscriptionService.class);
        SubscriptionPreferences prefs = mock(SubscriptionPreferences.class);
        PushChannelService channelService = mock(PushChannelService.class);
        PushLogService logService = mock(PushLogService.class);
        PushDispatcher dispatcher = mock(PushDispatcher.class);

        Subscription sub = new Subscription();
        sub.setUserId(7L);
        when(subService.listEnabled()).thenReturn(List.of(sub));

        SubscriptionDTO.TopicScheduleItemDTO topicItem = new SubscriptionDTO.TopicScheduleItemDTO();
        topicItem.setTopic("ETF消息面");
        topicItem.setEnabled(true);
        topicItem.setChannelIds(List.of(101L));
        when(prefs.enabledTopicItems(sub)).thenReturn(List.of(topicItem));

        PushChannel ch = new PushChannel();
        ch.setId(101L);
        ch.setChannelType("wechat");
        ch.setEnabled(true);
        when(channelService.listEnabledByUser(7L)).thenReturn(List.of(ch));
        when(logService.claimScheduled(eq(7L), any(), eq(101L), eq("wechat"), anyString())).thenReturn(999L);

        MarketPulseAlertSentinel sentinel = new MarketPulseAlertSentinel(
                subService, prefs, channelService, logService, dispatcher, true, 2, 2.5);

        List<RawNews> breakingNews = List.of(new RawNews(
                "", "【央行决定降准0.5个百分点支持经济稳增长】释放长期流动性约1万亿元。",
                INTRADAY_NOW.minusMinutes(5), "新浪财经 7x24", "https://finance.sina.cn/7x24/rr.html",
                List.of("宏观", "焦点")
        ));
        PulseSnapshot snap = MarketPulseRuleEngine.evaluate(
                INTRADAY_NOW, Map.of(), Map.of(), Map.of(),
                null, null, breakingNews, Map.of(),
                List.of(MarketPulseRuleEngine.DEFAULT_ETFS.get(0)), List.of(), null
        );

        SentinelStatusView status1 = sentinel.inspectAndDispatch(snap, INTRADAY_NOW);
        assertThat(status1.todayTriggeredCount()).isEqualTo(1);
        assertThat(status1.lastAlertTitle()).contains("央行决定降准");
        verify(dispatcher, times(1)).sendOne(eq(ch), any());
        verify(logService, times(1)).markSuccess(999L);

        // 同一突发再次巡检不会重复外推
        SentinelStatusView status2 = sentinel.inspectAndDispatch(snap, INTRADAY_NOW.plusMinutes(5));
        assertThat(status2.todayTriggeredCount()).isEqualTo(1);
        verify(dispatcher, times(1)).sendOne(any(), any());
    }
}

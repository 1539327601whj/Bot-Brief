package com.ai.daily.screener;

import com.ai.daily.screener.MarketPulseDTO.EtfPulseCard;
import com.ai.daily.screener.MarketPulseDTO.PulseNewsItem;
import com.ai.daily.screener.MarketPulseDTO.PulseSnapshot;
import com.ai.daily.screener.MarketPulseRuleEngine.AiEnhancement;
import com.ai.daily.screener.MarketPulseRuleEngine.AiEtfOpinion;
import com.ai.daily.screener.MarketPulseRuleEngine.EtfSpec;
import com.ai.daily.screener.MarketPulseRuleEngine.RawBreadthFlow;
import com.ai.daily.screener.MarketPulseRuleEngine.RawNews;
import com.ai.daily.screener.MarketPulseRuleEngine.RawQuote;
import com.ai.daily.screener.MarketPulseRuleEngine.RawTurnoverHistory;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class MarketPulseRuleEngineTest {

    private static final LocalDateTime CLOSED_NOW = LocalDateTime.of(2026, 12, 7, 16, 15, 0);

    @Test
    void evaluatesMarketOverviewAndEtfSignalsAccurately() {
        Map<String, RawQuote> quotes = sampleQuotes();
        RawBreadthFlow breadth = new RawBreadthFlow(
                1582, 3925, 148,
                new BigDecimal("-38424518112"),
                null
        );
        RawTurnoverHistory turnoverHistory = new RawTurnoverHistory(
                LocalDate.of(2026, 12, 7),
                new BigDecimal("1574319230000"),
                LocalDate.of(2026, 12, 4),
                new BigDecimal("2029319230000")
        );

        List<RawNews> rawNews = List.of(
                new RawNews("",
                        "【A股收评：双创指数震荡走低均跌超2%，市场缩量超4500亿元】A股三大指数今日集体下跌，截至收盘，上证指数跌0.5%，深证成指跌0.95%，创业板指跌2.25%。",
                        LocalDateTime.of(2026, 12, 7, 15, 1, 0),
                        "新浪财经 7x24",
                        "https://finance.sina.cn/7x24/detail-1.html",
                        List.of("市场", "焦点", "A股")),
                // 近似重复快讯：应被 3-gram 去重滤除
                new RawNews("",
                        "【A股收评：双创指数震荡走低均跌超2% 市场缩量超4500亿元】三大指数集体下跌。",
                        LocalDateTime.of(2026, 12, 7, 15, 2, 0),
                        "转载源",
                        "https://other.example.com/dup.html",
                        List.of("A股")),
                new RawNews("",
                        "【半导体大基金持续支持国产算力芯片突破，晶圆订单超预期大增】国产半导体芯片产业链订单回暖，多家龙头获大单中标，行业景气度持续提振。",
                        LocalDateTime.of(2026, 12, 7, 14, 20, 0),
                        "新浪财经 7x24",
                        "https://finance.sina.cn/7x24/detail-chip.html",
                        List.of("行业", "焦点")),
                new RawNews("",
                        "【创业板权重股遭大幅减持净流出，光伏锂电短期走弱承压】双创板块今日明显走低，部分成长权重资金净流出。",
                        LocalDateTime.of(2026, 12, 7, 14, 10, 0),
                        "新浪财经 7x24",
                        "https://finance.sina.cn/7x24/detail-cyb.html",
                        List.of("行业")),
                new RawNews("",
                        "【央行购金连续推进叠加地缘避险升温，国际金价走高突破关口】全球避险情绪升温，黄金配置需求增长。",
                        LocalDateTime.of(2026, 12, 7, 13, 30, 0),
                        "新浪财经 7x24",
                        "https://finance.sina.cn/7x24/detail-gold.html",
                        List.of("国际", "焦点"))
        );

        List<EtfSpec> specs = new ArrayList<>(MarketPulseRuleEngine.DEFAULT_ETFS);
        specs.add(MarketPulseRuleEngine.buildCustomEtfSpec("512660", "军工ETF国泰", "中证军工"));

        Map<String, List<RawNews>> extra = Map.of(
                "512660", List.of(new RawNews(
                        "商业航天与低空经济获批新试点，军工订单加快落地",
                        "多地推进商业航天与国防军工高端装备配套扶持政策，龙头订单超预期增长。",
                        LocalDateTime.of(2026, 12, 7, 11, 0, 0),
                        "证券时报",
                        "https://finance.eastmoney.com/a/jg1.html",
                        List.of("军工")
                ))
        );

        PulseSnapshot snap = MarketPulseRuleEngine.evaluate(
                CLOSED_NOW, quotes, breadth, turnoverHistory, rawNews, extra, specs, List.of(), null
        );

        assertThat(snap.marketStatus()).isEqualTo("CLOSED");
        assertThat(snap.marketStatusLabel()).isEqualTo("已收盘");
        assertThat(snap.weekdayLabel()).isEqualTo("星期一");
        assertThat(snap.analysisMode()).isEqualTo(MarketPulseDTO.MODE_RULE_BASED);

        // 大盘点位、成交额缩量、涨跌家数与大小盘强弱核验
        assertThat(snap.overview().indices()).hasSize(6);
        assertThat(snap.overview().indices().get(0).price()).isEqualByComparingTo("3600.62");
        assertThat(snap.overview().breadth().upCount()).isEqualTo(1582);
        assertThat(snap.overview().breadth().downCount()).isEqualTo(3925);
        assertThat(snap.overview().netInflowYi()).isEqualByComparingTo("-384.25");
        // 主口径统一为沪深两市（7332.21 + 8410.99 = 15743 亿），北证50（109 亿）独立列示
        assertThat(snap.overview().turnover().totalAmountYi()).isEqualByComparingTo("15743");
        assertThat(snap.overview().turnover().bjAmountYi()).isEqualByComparingTo("109");
        assertThat(snap.overview().turnover().changeDirection()).isEqualTo("SHRINK");
        assertThat(snap.overview().turnover().changeLabel()).contains("缩量 -4550亿");
        assertThat(snap.overview().styleCompare().verdictLabel()).isEqualTo("小盘股更弱");

        // 快讯去重核验：5 条原始快讯中 1 条近似重复被剔除，剩余 4 条
        assertThat(snap.liveFeed()).hasSize(4);

        // 半导体 ETF：正向重磅催化 + 盘面红盘 -> BULLISH（利好）
        EtfPulseCard semi = findCard(snap, "512480");
        assertThat(semi.signal()).isEqualTo(MarketPulseDTO.SIGNAL_BULLISH);
        assertThat(semi.signalLabel()).isEqualTo("利好");
        assertThat(semi.news()).isNotEmpty();
        assertThat(semi.news().get(0).content()).contains("国产半导体芯片产业链订单回暖");

        // 创业板 ETF：负面消息 + 盘面跌 2.25% -> BEARISH（利空）
        EtfPulseCard cyb = findCard(snap, "159915");
        assertThat(cyb.signal()).isEqualTo(MarketPulseDTO.SIGNAL_BEARISH);
        assertThat(cyb.signalLabel()).isEqualTo("利空");

        // 黄金 ETF：避险与央行购金专属极性 -> BULLISH（利好）
        EtfPulseCard gold = findCard(snap, "518880");
        assertThat(gold.signal()).isEqualTo(MarketPulseDTO.SIGNAL_BULLISH);

        // 自定义自选军工 ETF：补充源匹配 + 正向消息 -> BULLISH（利好）且标记 custom=true
        EtfPulseCard defense = findCard(snap, "512660");
        assertThat(defense.custom()).isTrue();
        assertThat(defense.signal()).isEqualTo(MarketPulseDTO.SIGNAL_BULLISH);
        assertThat(defense.news()).hasSize(1);
    }

    @Test
    void positiveNewsWithSharpPriceDropDowngradesToWait() {
        Map<String, RawQuote> quotes = Map.of(
                "sh512480", new RawQuote("sh512480", "512480", "半导体ETF",
                        new BigDecimal("0.950"), new BigDecimal("0.980"),
                        new BigDecimal("-0.030"), new BigDecimal("-3.06"),
                        new BigDecimal("1800000000"), new BigDecimal("22000000000"),
                        CLOSED_NOW, "tencent")
        );
        List<RawNews> rawNews = List.of(
                new RawNews("",
                        "【半导体行业获扶持补贴利好，订单超预期增长】芯片国产替代加快推进。",
                        CLOSED_NOW.minusHours(1),
                        "新浪财经 7x24",
                        "https://finance.sina.cn/7x24/chip2.html",
                        List.of("行业", "焦点"))
        );

        PulseSnapshot snap = MarketPulseRuleEngine.evaluate(
                CLOSED_NOW, quotes, null, null, rawNews, Map.of(),
                List.of(MarketPulseRuleEngine.DEFAULT_ETFS.get(4)), List.of(), null
        );
        EtfPulseCard semi = findCard(snap, "512480");
        assertThat(semi.signal()).isEqualTo(MarketPulseDTO.SIGNAL_WAIT);
        assertThat(semi.signalLabel()).isEqualTo("震荡等待");
        assertThat(semi.rationale()).contains("盘面下跌");
    }

    @Test
    void rejectsAiOpinionContainingBannedTargetPriceOrPromiseWords() {
        Map<String, RawQuote> quotes = sampleQuotes();
        List<RawNews> rawNews = List.of(
                new RawNews("", "【沪深300核心资产企稳】A股窄幅波动。",
                        CLOSED_NOW.minusHours(1), "新浪财经 7x24", "https://example.com/1", List.of("A股"))
        );

        AiEnhancement badAi = new AiEnhancement(
                "明日必涨，建议满仓抄底，目标价4000点",
                Map.of(
                        "510300", new AiEtfOpinion("BULLISH", "满仓必涨", "目标价5.50元稳赚不赔", List.of("抄底")),
                        "512480", new AiEtfOpinion("WAIT", "多空均衡观察量能", "芯片端消息温和，结合盘面窄幅震荡，建议耐心观察后续成交配合。", List.of("芯片订单"))
                )
        );

        PulseSnapshot snap = MarketPulseRuleEngine.evaluate(
                CLOSED_NOW, quotes, null, null, rawNews, Map.of(),
                List.of(MarketPulseRuleEngine.DEFAULT_ETFS.get(0), MarketPulseRuleEngine.DEFAULT_ETFS.get(4)),
                List.of(), badAi
        );

        // 含违规词的大盘主线与 510300 解读被拦截回退，合规的 512480 解读正常采纳
        assertThat(snap.overview().marketHeadline()).doesNotContain("必涨").doesNotContain("目标价");
        EtfPulseCard csi300 = findCard(snap, "510300");
        assertThat(csi300.rationale()).doesNotContain("目标价").doesNotContain("稳赚");

        EtfPulseCard semi = findCard(snap, "512480");
        assertThat(semi.signal()).isEqualTo(MarketPulseDTO.SIGNAL_WAIT);
        assertThat(semi.headline()).isEqualTo("多空均衡观察量能");
        assertThat(snap.analysisMode()).isEqualTo(MarketPulseDTO.MODE_AI_ENHANCED);
    }

    @Test
    void intradayTurnoverUsesElapsedTradingMinutesProportionally() {
        LocalDateTime morningTrading = LocalDateTime.of(2026, 12, 7, 10, 30, 0); // 开盘 60 分钟：U 型曲线累计占比 39%
        Map<String, RawQuote> quotes = Map.of(
                "sh000001", new RawQuote("sh000001", "000001", "上证指数",
                        new BigDecimal("3610.00"), new BigDecimal("3600.00"),
                        new BigDecimal("10.00"), new BigDecimal("0.28"),
                        new BigDecimal("300000000000"), null, morningTrading, "tencent"),
                "sz399001", new RawQuote("sz399001", "399001", "深证成指",
                        new BigDecimal("10650.00"), new BigDecimal("10600.00"),
                        new BigDecimal("50.00"), new BigDecimal("0.47"),
                        new BigDecimal("350000000000"), null, morningTrading, "tencent")
        );
        // 上一交易日全天 20000 亿 -> 开盘 60 分钟 U 型同期基准为 7800 亿；当前 6500 亿 -> 较上日同期估算缩量 -1300亿
        RawTurnoverHistory history = new RawTurnoverHistory(
                LocalDate.of(2026, 12, 7), new BigDecimal("650000000000"),
                LocalDate.of(2026, 12, 4), new BigDecimal("2000000000000")
        );

        PulseSnapshot snap = MarketPulseRuleEngine.evaluate(
                morningTrading, quotes, null, history, List.of(), Map.of(),
                List.of(MarketPulseRuleEngine.DEFAULT_ETFS.get(0)), List.of(), null
        );
        assertThat(snap.marketStatus()).isEqualTo("TRADING");
        assertThat(snap.overview().turnover().intradayEstimated()).isTrue();
        assertThat(snap.overview().turnover().changeDirection()).isEqualTo("SHRINK");
        assertThat(snap.overview().turnover().changeLabel()).contains("较上日同期估算缩量 -1300亿");
        assertThat(snap.overview().turnover().estimatedFullDayYi()).isEqualByComparingTo("16667");
    }

    @Test
    void filtersRealWorldForeignNoiseSportsNoiseAndPreOpenDoesNotVetoWithYesterdayDrop() {
        // 还原线上截图中的真实误匹配样本：
        // 1. 菲律宾证监会 -> 不得误贴到 A 股券商 ETF (512000)
        // 2. 全国体育局长会议整治假赌黑/饭圈 -> 不得误贴到主要消费 ETF (159672)
        // 3. 今日科普要闻 / A股收评 -> 不得误贴到红利低波 ETF (512890)
        // 4. 盘前 08:40 时段，半导体昨跌 -2.4% 但隔夜出 L1 利好 -> 不得拿昨日下跌否决今日盘前利好
        LocalDateTime preOpenNow = LocalDateTime.of(2026, 12, 22, 8, 40, 0);
        LocalDateTime prevCloseTime = LocalDateTime.of(2026, 12, 21, 15, 0, 0);
        Map<String, RawQuote> quotes = Map.of(
                "sh000001", new RawQuote("sh000001", "000001", "上证指数",
                        new BigDecimal("3400.00"), new BigDecimal("3410.00"),
                        new BigDecimal("-10.00"), new BigDecimal("-0.29"),
                        new BigDecimal("600000000000"), null, prevCloseTime, "tencent"),
                "sh512000", new RawQuote("sh512000", "512000", "券商ETF",
                        new BigDecimal("0.459"), new BigDecimal("0.461"),
                        new BigDecimal("-0.002"), new BigDecimal("-0.43"),
                        new BigDecimal("350000000"), new BigDecimal("32170000000"), prevCloseTime, "tencent"),
                "sz159672", new RawQuote("sz159672", "159672", "主要消费ETF",
                        new BigDecimal("0.689"), new BigDecimal("0.683"),
                        new BigDecimal("0.006"), new BigDecimal("0.88"),
                        new BigDecimal("6000000"), new BigDecimal("70000000"), prevCloseTime, "tencent"),
                "sh512890", new RawQuote("sh512890", "512890", "红利低波ETF",
                        new BigDecimal("1.237"), new BigDecimal("1.226"),
                        new BigDecimal("0.011"), new BigDecimal("0.90"),
                        new BigDecimal("700000000"), new BigDecimal("29240000000"), prevCloseTime, "tencent"),
                "sh512480", new RawQuote("sh512480", "512480", "半导体ETF",
                        new BigDecimal("0.980"), new BigDecimal("1.005"),
                        new BigDecimal("-0.025"), new BigDecimal("-2.49"),
                        new BigDecimal("1800000000"), new BigDecimal("22000000000"), prevCloseTime, "tencent")
        );

        List<RawNews> rawNews = List.of(
                new RawNews("", "【菲律宾证监会推出费用优惠 鼓励企业公开发行】菲律宾证券监管机构宣布新规。",
                        LocalDateTime.of(2026, 12, 21, 14, 45), "新浪财经 7x24", "https://example.com/ph", List.of("国际")),
                new RawNews("", "【全国体育局长会议召开：稳步整治“假赌黑”、“饭圈”等突出问题】推动体育消费健康发展。",
                        LocalDateTime.of(2026, 12, 21, 14, 24), "新浪财经 7x24", "https://example.com/sport", List.of("宏观")),
                new RawNews("", "【今日科普要闻】科普活动在多地举办，关注健康生活。",
                        LocalDateTime.of(2026, 12, 21, 14, 0), "新浪财经 7x24", "https://example.com/sci", List.of("焦点")),
                new RawNews("", "【A股收评：创业板指、科创50指数双双跌超3%】两市成交额缩量。",
                        LocalDateTime.of(2026, 12, 21, 15, 2), "新浪财经 7x24", "https://example.com/close", List.of("A股", "焦点")),
                new RawNews("", "【国务院印发半导体国产芯片千亿元专项补贴扶持方案】算力芯片国产替代超预期加速。",
                        LocalDateTime.of(2026, 12, 21, 20, 30), "人民财讯", "https://example.com/semi-l1", List.of("宏观", "焦点"))
        );

        List<EtfSpec> specs = List.of(
                MarketPulseRuleEngine.DEFAULT_ETFS.get(9),  // 512000 券商
                MarketPulseRuleEngine.DEFAULT_ETFS.get(8),  // 159672 主要消费
                MarketPulseRuleEngine.DEFAULT_ETFS.get(10), // 512890 红利低波
                MarketPulseRuleEngine.DEFAULT_ETFS.get(4)   // 512480 半导体
        );

        PulseSnapshot snap = MarketPulseRuleEngine.evaluate(
                preOpenNow, quotes, null, null, rawNews, Map.of(), specs, List.of(), null);

        assertThat(snap.marketStatus()).isEqualTo("PRE_OPEN");
        assertThat(findCard(snap, "512000").news()).isEmpty();
        assertThat(findCard(snap, "159672").news()).isEmpty();
        assertThat(findCard(snap, "159672").signal()).isEqualTo(MarketPulseDTO.SIGNAL_WAIT);
        assertThat(findCard(snap, "512890").news()).isEmpty();

        // 盘前时段，半导体虽昨跌 -2.49%，但昨晚获 L1 重磅利好 -> 仍应判 BULLISH，且量价标明「盘前·待开盘确认」
        EtfPulseCard semi = findCard(snap, "512480");
        assertThat(semi.signal()).isEqualTo(MarketPulseDTO.SIGNAL_BULLISH);
        assertThat(semi.tapeVerify().verifyLabel()).contains("盘前");
    }

    @Test
    void demotesYesterdayClosingSummaryInSpotlightWhenTodayHasFreshNews() {
        LocalDateTime todayAfternoon = LocalDateTime.of(2026, 12, 23, 13, 31, 0);
        Map<String, RawQuote> quotes = Map.of(
                "sh000001", new RawQuote("sh000001", "000001", "上证指数",
                        new BigDecimal("3586.13"), new BigDecimal("3603.06"),
                        new BigDecimal("-16.93"), new BigDecimal("-0.47"),
                        new BigDecimal("383900000000"), null, todayAfternoon, "tencent")
        );
        List<RawNews> rawNews = List.of(
                new RawNews("", "【A股收评：创业板指、科创50指数双双跌超3%，CPO、PCB等算力硬件股跌幅居前】昨日复盘。",
                        LocalDateTime.of(2026, 12, 22, 15, 2), "新浪财经 7x24", "https://example.com/yday-close", List.of("A股", "焦点")),
                new RawNews("", "【工信部发布算力基础设施高质量发展行动方案】盘中光模块与国产芯片走强。",
                        LocalDateTime.of(2026, 12, 23, 10, 28), "新浪财经 7x24", "https://example.com/today-1", List.of("A股", "焦点"))
        );

        PulseSnapshot snap = MarketPulseRuleEngine.evaluate(
                todayAfternoon, quotes, null, null, rawNews, Map.of(),
                List.of(MarketPulseRuleEngine.DEFAULT_ETFS.get(0)), List.of(), null);

        assertThat(snap.overview().spotlightNews()).isNotEmpty();
        assertThat(snap.overview().spotlightNews().get(0).title()).contains("工信部");
        assertThat(snap.overview().spotlightNews().get(0).publishedAt()).startsWith("2026-12-23");
        assertThat(snap.overview().marketHeadline()).doesNotContain("A股收评");
    }

    @Test
    void intradayTurnoverUsesUShapeCurveInsteadOfLinearWeighting() {
        // 验证 U 型曲线关键节点（开盘首30分钟 23%、首小时 39%、午休 61%、收盘 100%）
        assertThat(MarketPulseRuleEngine.intradayVolumeFraction(0)).isEqualTo(0.0);
        assertThat(MarketPulseRuleEngine.intradayVolumeFraction(30)).isEqualTo(0.23);
        assertThat(MarketPulseRuleEngine.intradayVolumeFraction(60)).isEqualTo(0.39);
        assertThat(MarketPulseRuleEngine.intradayVolumeFraction(120)).isEqualTo(0.61);
        assertThat(MarketPulseRuleEngine.intradayVolumeFraction(240)).isEqualTo(1.0);

        // 10:00（开盘 30 分钟）：昨日全天 10000 亿，按 U 型同期基准为 2300 亿（而非线性的 1250 亿）
        // 当日开盘半小时成交 2250 亿 -> 与 U 型基准几乎持平/略缩，不会像线性算法那样误判为“暴涨放量 +1000亿”
        LocalDateTime tenAm = LocalDateTime.of(2026, 12, 8, 10, 0, 0);
        Map<String, RawQuote> intradayQuotes = new LinkedHashMap<>();
        intradayQuotes.put("sh000001", new RawQuote("sh000001", "000001", "上证指数",
                new BigDecimal("3610"), new BigDecimal("3600"), new BigDecimal("10"), new BigDecimal("0.28"),
                new BigDecimal("105000000000"), null, tenAm, "tencent"));
        intradayQuotes.put("sz399001", new RawQuote("sz399001", "399001", "深证成指",
                new BigDecimal("10650"), new BigDecimal("10600"), new BigDecimal("50"), new BigDecimal("0.47"),
                new BigDecimal("120000000000"), null, tenAm, "tencent"));
        RawTurnoverHistory prevHist = new RawTurnoverHistory(
                LocalDate.of(2026, 12, 7), new BigDecimal("1000000000000"),
                LocalDate.of(2026, 12, 4), new BigDecimal("950000000000"));

        PulseSnapshot snap = MarketPulseRuleEngine.evaluate(
                tenAm, intradayQuotes, null, prevHist, List.of(), Map.of(),
                List.of(MarketPulseRuleEngine.DEFAULT_ETFS.get(0)), List.of(), null);

        assertThat(snap.overview().turnover().intradayEstimated()).isTrue();
        assertThat(snap.overview().turnover().totalAmountYi()).isEqualByComparingTo("2250");
        assertThat(snap.overview().turnover().changeDirection()).isEqualTo("SHRINK");
        assertThat(snap.overview().turnover().changeLabel()).contains("估算缩量 -50亿");
        assertThat(snap.overview().turnover().estimatedFullDayYi()).isEqualByComparingTo("9783");

        // 09:35（开盘 5 分钟 < 10 分钟）应等待确认，不输出预估全天量
        LocalDateTime earlyMorning = LocalDateTime.of(2026, 12, 8, 9, 35, 0);
        PulseSnapshot earlySnap = MarketPulseRuleEngine.evaluate(
                earlyMorning, intradayQuotes, null, prevHist, List.of(), Map.of(),
                List.of(MarketPulseRuleEngine.DEFAULT_ETFS.get(0)), List.of(), null);
        assertThat(earlySnap.overview().turnover().changeDirection()).isEqualTo("UNKNOWN");
        assertThat(earlySnap.overview().turnover().estimatedFullDayYi()).isNull();
    }

    @Test
    void missingZeroOrDateMismatchedMarketTurnoverNeverProducesFakeIntradaySurge() {
        // 复现 10:00（累计占比 23%）沪市有数、深市成交额缺失，昨日全天成交额 1 万亿 -> 绝不能算出 4.35 万亿虚假放量
        LocalDateTime tenAm = LocalDateTime.of(2026, 12, 8, 10, 0, 0);
        RawTurnoverHistory hist = new RawTurnoverHistory(
                LocalDate.of(2026, 12, 7), new BigDecimal("1000000000000"),
                LocalDate.of(2026, 12, 4), new BigDecimal("980000000000")
        );

        // 1) 单市场成交额缺失（sz399001 缺）
        Map<String, RawQuote> missingSz = Map.of(
                "sh000001", new RawQuote("sh000001", "000001", "上证指数",
                        new BigDecimal("3610.00"), new BigDecimal("3600.00"),
                        new BigDecimal("10.00"), new BigDecimal("0.28"),
                        new BigDecimal("110000000000"), null, tenAm, "tencent")
        );
        PulseSnapshot snapMissing = MarketPulseRuleEngine.evaluate(
                tenAm, missingSz, null, hist, List.of(), Map.of(),
                List.of(MarketPulseRuleEngine.DEFAULT_ETFS.get(0)), List.of(), null);
        assertThat(snapMissing.overview().turnover().historicalFallback()).isTrue();
        assertThat(snapMissing.overview().turnover().totalAmountYi()).isNull();
        assertThat(snapMissing.overview().turnover().referenceAmountYi()).isEqualByComparingTo("10000");
        assertThat(snapMissing.overview().turnover().referenceDate()).isEqualTo("2026-12-07");
        assertThat(snapMissing.overview().turnover().estimatedFullDayYi()).isNull();
        assertThat(snapMissing.overview().turnover().intradayEstimated()).isFalse();
        assertThat(snapMissing.overview().turnover().changeDirection()).isEqualTo("UNKNOWN");

        // 2) 单市场成交额为 0
        Map<String, RawQuote> zeroSz = Map.of(
                "sh000001", missingSz.get("sh000001"),
                "sz399001", new RawQuote("sz399001", "399001", "深证成指",
                        new BigDecimal("10600.00"), new BigDecimal("10600.00"),
                        BigDecimal.ZERO, BigDecimal.ZERO,
                        BigDecimal.ZERO, null, tenAm, "tencent")
        );
        PulseSnapshot snapZero = MarketPulseRuleEngine.evaluate(
                tenAm, zeroSz, null, hist, List.of(), Map.of(),
                List.of(MarketPulseRuleEngine.DEFAULT_ETFS.get(0)), List.of(), null);
        assertThat(snapZero.overview().turnover().historicalFallback()).isTrue();
        assertThat(snapZero.overview().turnover().estimatedFullDayYi()).isNull();

        // 3) 沪深行情日期不一致（上证今日、深证昨日全天）
        Map<String, RawQuote> mismatchedDate = Map.of(
                "sh000001", missingSz.get("sh000001"),
                "sz399001", new RawQuote("sz399001", "399001", "深证成指",
                        new BigDecimal("10600.00"), new BigDecimal("10600.00"),
                        BigDecimal.ZERO, BigDecimal.ZERO,
                        new BigDecimal("550000000000"), null, LocalDateTime.of(2026, 12, 7, 15, 0), "tencent")
        );
        PulseSnapshot snapMismatch = MarketPulseRuleEngine.evaluate(
                tenAm, mismatchedDate, null, hist, List.of(), Map.of(),
                List.of(MarketPulseRuleEngine.DEFAULT_ETFS.get(0)), List.of(), null);
        assertThat(snapMismatch.overview().turnover().historicalFallback()).isTrue();
        assertThat(snapMismatch.overview().turnover().totalAmountYi()).isNull();
        assertThat(snapMismatch.overview().turnover().estimatedFullDayYi()).isNull();
    }

    private static EtfPulseCard findCard(PulseSnapshot snap, String code) {
        return snap.etfs().stream()
                .filter(c -> code.equals(c.code()))
                .findFirst()
                .orElseThrow();
    }

    private static Map<String, RawQuote> sampleQuotes() {
        Map<String, RawQuote> m = new LinkedHashMap<>();
        m.put("sh000001", quote("sh000001", "000001", "上证指数", "3600.62", "-18.07", "-0.50", "733220670000", null));
        m.put("sz399001", quote("sz399001", "399001", "深证成指", "10599.24", "-101.82", "-0.95", "841098560000", null));
        m.put("sz399006", quote("sz399006", "399006", "创业板指", "2301.07", "-53.02", "-2.25", "382000360000", null));
        m.put("sh000688", quote("sh000688", "000688", "科创50", "1328.37", "-32.71", "-2.40", "102107570000", null));
        m.put("sh000300", quote("sh000300", "000300", "沪深300", "3994.11", "-11.68", "-0.29", "426995040000", null));
        m.put("sh000852", quote("sh000852", "000852", "中证1000", "5980.25", "-89.75", "-1.48", "299824570000", null));
        m.put("bj899050", quote("bj899050", "899050", "北证50", "795.82", "-33.30", "-4.02", "10920920000", null));

        m.put("sh510300", quote("sh510300", "510300", "沪深300ETF", "4.012", "-0.012", "-0.30", "4500000000", "280000000000"));
        m.put("sz159915", quote("sz159915", "159915", "创业板ETF", "2.185", "-0.050", "-2.24", "3200000000", "85000000000"));
        m.put("sh512480", quote("sh512480", "512480", "半导体ETF", "1.028", "0.016", "1.58", "2600000000", "24500000000"));
        m.put("sh518880", quote("sh518880", "518880", "黄金ETF", "6.125", "0.068", "1.12", "1900000000", "31000000000"));
        m.put("sh512660", quote("sh512660", "512660", "军工ETF", "1.105", "0.019", "1.75", "980000000", "11200000000"));
        return m;
    }

    private static RawQuote quote(String symbol, String code, String name,
                                  String price, String change, String pct,
                                  String amountYuan, String capYuan) {
        BigDecimal p = new BigDecimal(price);
        BigDecimal c = new BigDecimal(change);
        return new RawQuote(
                symbol, code, name, p, p.subtract(c), c, new BigDecimal(pct),
                amountYuan == null ? null : new BigDecimal(amountYuan),
                capYuan == null ? null : new BigDecimal(capYuan),
                CLOSED_NOW, "tencent"
        );
    }
}

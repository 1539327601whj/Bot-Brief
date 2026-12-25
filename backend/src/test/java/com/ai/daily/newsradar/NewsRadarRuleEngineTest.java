package com.ai.daily.newsradar;

import com.ai.daily.newsradar.NewsRadarCrawlerClient.RawCrawledNews;
import com.ai.daily.newsradar.NewsRadarDTO.ImpactTarget;
import com.ai.daily.newsradar.NewsRadarDTO.NewsItemView;
import com.ai.daily.newsradar.NewsRadarRuleEngine.AnalyzedNews;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NewsRadarRuleEngineTest {

    @Test
    void centralBankPolicyMapsToCsi300AsBullishWithSevenDayValidity() {
        LocalDateTime pub = LocalDateTime.of(2026, 12, 12, 9, 30);
        AnalyzedNews news = NewsRadarRuleEngine.analyzeSingle(
                "fp1",
                "央行：支持中央汇金公司发挥类平准基金功能，坚定维护金融市场稳定运行",
                "央行召开会议表示支持中央汇金发挥类平准基金功能，稳股市并推动中长期资金入市。",
                NewsRadarDTO.SOURCE_SINA,
                "https://finance.sina.com.cn/1",
                pub,
                List.of("宏观", "A股"),
                true,
                List.of());

        assertEquals(NewsRadarDTO.TIER_L1, news.tier());
        assertEquals(NewsRadarDTO.POLARITY_BULLISH, news.polarity());
        assertEquals(168, news.validityHours());
        assertTrue(news.importanceScore() >= 80);

        ImpactTarget csi300 = news.impacts().stream()
                .filter(i -> "510300".equals(i.code()))
                .findFirst()
                .orElseThrow();
        assertEquals(NewsRadarDTO.POLARITY_BULLISH, csi300.direction());
        assertEquals("利好", csi300.directionLabel());
    }

    @Test
    void fedHawkishNewsMapsToBearishForGoldNasdaqAndHstech() {
        LocalDateTime pub = LocalDateTime.of(2026, 12, 12, 7, 15);
        AnalyzedNews news = NewsRadarRuleEngine.analyzeSingle(
                "fp2",
                "美联储释放鹰派信号推迟降息，美元走强且美债收益率飙升",
                "多位美联储官员表态鹰派，推迟降息预期，美元走强压制风险资产与无息黄金。",
                NewsRadarDTO.SOURCE_WSCN,
                "https://wallstreetcn.com/livenews/2",
                pub,
                List.of("全球宏观"),
                true,
                List.of());

        assertEquals(NewsRadarDTO.POLARITY_BEARISH, news.polarity());
        assertTrue(news.impacts().stream().anyMatch(i -> "518880".equals(i.code()) && "BEARISH".equals(i.direction())));
        assertTrue(news.impacts().stream().anyMatch(i -> "513100".equals(i.code()) && "BEARISH".equals(i.direction())));
        assertTrue(news.impacts().stream().anyMatch(i -> "513180".equals(i.code()) && "BEARISH".equals(i.direction())));
    }

    @Test
    void strictTargetFilterIsolatesCsi300AndExcludesUnrelatedNoise() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 12, 18, 0);
        AnalyzedNews csiNews = NewsRadarRuleEngine.analyzeSingle(
                "fp-csi",
                "国常会：靠前发力稳增长，推动沪深300蓝筹估值修复",
                "国务院常务会议强调靠前发力保持明年经济平稳运行，推动已明确政策落地。",
                NewsRadarDTO.SOURCE_SINA, null, now.minusHours(2), List.of("宏观"), true, List.of());
        AnalyzedNews pigNews = NewsRadarRuleEngine.analyzeSingle(
                "fp-pig",
                "生猪价格反弹，能繁母猪存栏同比下降",
                "农业农村部最新数据显示能繁母猪产能去化持续，猪价上涨改善养殖企业盈利。",
                NewsRadarDTO.SOURCE_THS, null, now.minusHours(1), List.of("A股"), false, List.of());
        AnalyzedNews noise = NewsRadarRuleEngine.analyzeSingle(
                "fp-noise",
                "某国宣布取消地方选举竞选活动",
                "当地时间12日，某国宣布取消竞选活动。",
                NewsRadarDTO.SOURCE_WSCN, null, now.minusMinutes(10), List.of(), false, List.of());

        NewsItemView vCsi = NewsRadarRuleEngine.toView(1L, csiNews, now, Map.of());
        NewsItemView vPig = NewsRadarRuleEngine.toView(2L, pigNews, now, Map.of());
        NewsItemView vNoise = NewsRadarRuleEngine.toView(3L, noise, now, Map.of());

        Set<String> onlyCsi300 = Set.of("510300");
        assertTrue(NewsRadarRuleEngine.matchesTargetFilter(vCsi, onlyCsi300, Set.of()));
        assertFalse(NewsRadarRuleEngine.matchesTargetFilter(vPig, onlyCsi300, Set.of()));
        assertFalse(NewsRadarRuleEngine.matchesTargetFilter(vNoise, onlyCsi300, Set.of()));
    }

    @Test
    void dualZoneExcludesExpiredItemsFromTopBlockWhilePreservingThemInTimeline() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 12, 18, 0);
        // 1. 昨天午评（12h 时效，已过时效）
        AnalyzedNews expiredTape = NewsRadarRuleEngine.analyzeSingle(
                "fp-exp",
                "A股收评：沪深300小幅收涨，两市成交1.7万亿元",
                "收盘两市成交额放大，沪深300指数翻红。",
                NewsRadarDTO.SOURCE_SINA, null, now.minusHours(26), List.of("A股"), true, List.of());
        // 2. 3 天前国常会重磅（168h 时效，依然生效中！）
        AnalyzedNews activePolicy = NewsRadarRuleEngine.analyzeSingle(
                "fp-pol",
                "国务院印发扩内需促消费行动方案，支持家电与主要消费",
                "国务院正式印发行动方案，加力扩围实施以旧换新与促消费政策。",
                NewsRadarDTO.SOURCE_THS, null, now.minusDays(2), List.of("宏观"), true, List.of());

        NewsItemView vExp = NewsRadarRuleEngine.toView(1L, expiredTape, now, Map.of());
        NewsItemView vAct = NewsRadarRuleEngine.toView(2L, activePolicy, now, Map.of());

        assertFalse(vExp.effectiveNow());
        assertEquals("已过时效", vExp.validityBadge());
        assertTrue(vAct.effectiveNow());
        assertTrue(vAct.validityBadge().startsWith("生效中"));

        List<NewsItemView> top = NewsRadarRuleEngine.selectImportantEffective(List.of(vExp, vAct), 10);
        assertEquals(1, top.size());
        assertEquals("fp-pol", top.get(0).fingerprint());
    }

    @Test
    void multiSourceBatchMergesDuplicateNewsAndBoostsImportance() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 12, 15, 0);
        RawCrawledNews sina = new RawCrawledNews(
                "",
                "【央行宣布下调存款准备金率0.5个百分点】央行表示降准将向市场释放长期流动性约1万亿元。",
                now.minusMinutes(5),
                NewsRadarDTO.SOURCE_SINA,
                "https://finance.sina.com.cn/a",
                List.of("宏观"),
                true,
                List.of());
        RawCrawledNews ths = new RawCrawledNews(
                "央行宣布下调存款准备金率0.5个百分点",
                "中国人民银行宣布下调金融机构存款准备金率0.5个百分点，释放长期流动性约1万亿元支持实体经济。",
                now.minusMinutes(4),
                NewsRadarDTO.SOURCE_THS,
                "https://news.10jqka.com.cn/a",
                List.of("A股"),
                true,
                List.of());

        List<AnalyzedNews> res = NewsRadarRuleEngine.analyzeBatch(List.of(sina, ths), now);
        assertEquals(1, res.size());
        assertEquals(2, res.get(0).corroboratedSources().size());
        assertTrue(res.get(0).corroboratedSources().contains(NewsRadarDTO.SOURCE_SINA));
        assertTrue(res.get(0).corroboratedSources().contains(NewsRadarDTO.SOURCE_THS));
    }

    @Test
    void holdingAliasMapsSisterEtfCodesAccuratelyAndRuleSummaryHasNoBannedWords() {
        assertEquals("159672", NewsRadarRuleEngine.canonicalTargetCode("159928", "消费ETF"));
        assertEquals("518880", NewsRadarRuleEngine.canonicalTargetCode("518800", "黄金ETF"));
        assertEquals("512480", NewsRadarRuleEngine.canonicalTargetCode("588170", "科创半导体"));

        LocalDateTime now = LocalDateTime.of(2026, 12, 12, 18, 0);
        AnalyzedNews n = NewsRadarRuleEngine.analyzeSingle(
                "fp-chip", "大基金加码国产半导体光刻机研发，自主可控加速",
                "大基金三期加大半导体核心设备投资，助力芯片产业链自主可控与国产替代。",
                NewsRadarDTO.SOURCE_SINA, null, now.minusMinutes(30), List.of("行业"), true, List.of());
        NewsItemView v = NewsRadarRuleEngine.toView(1L, n, now, Map.of("588170", "科创半导体"));

        assertTrue(v.hitsUserHolding());
        assertTrue(v.matchedHoldingNames().contains("科创半导体"));

        String summary = NewsRadarRuleEngine.buildRuleSummaryMarkdown(
                "今日 · 半导体ETF", List.of(v), List.of(v),
                NewsRadarRuleEngine.computeHotTargets(List.of(v), Map.of("588170", "科创半导体"), 5));
        assertFalse(NewsRadarRuleEngine.containsBannedAdviceWord(summary));
    }

    @Test
    void noiseGateFiltersScreenshotNoiseAndPreventsFalseHoldingMatches() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 13, 15, 0);
        Map<String, String> userHoldings = Map.of(
                "159928", "消费ETF",
                "513050", "中概互联",
                "159206", "卫星ETF"
        );

        List<RawCrawledNews> noisyBatch = List.of(
                new RawCrawledNews(
                        "韩国零售业正遭遇网络攻击潮 乐天旗下电商平台约714万名会员信息遭外泄",
                        "韩国零售业正遭遇网络攻击潮，乐天旗下电商平台约714万名会员信息遭外泄，消费者信息安全受关注。",
                        now.minusMinutes(10), NewsRadarDTO.SOURCE_SINA, null, List.of(), false, List.of()),
                new RawCrawledNews(
                        "日本全日空遭网络攻击 暂停网上会员服务",
                        "日本全日空航空公司表示遭到网络攻击，暂时停止网上会员相关服务。",
                        now.minusMinutes(12), NewsRadarDTO.SOURCE_SINA, null, List.of(), false, List.of()),
                new RawCrawledNews(
                        "全长33641.0米 合武高铁沪安特大桥主体结构贯通",
                        "12月13日，新建合武高铁关键控制性工程沪安特大桥主体结构顺利贯通。",
                        now.minusMinutes(14), NewsRadarDTO.SOURCE_SINA, null, List.of(), false, List.of()),
                new RawCrawledNews(
                        "OpenAI连发12篇手稿，涉及黎曼猜想新证法、abc猜想等",
                        "OpenAI一口气公开12篇数学手稿，涉及黎曼猜想新证法与abc猜想等纯数学领域。",
                        now.minusMinutes(16), NewsRadarDTO.SOURCE_THS, null, List.of(), false, List.of()),
                new RawCrawledNews(
                        "阿玛尼接近向欧莱雅和依视路陆逊梯卡出售股份",
                        "知情人士称阿玛尼正接近向欧莱雅等企业出售部分股权。",
                        now.minusMinutes(18), NewsRadarDTO.SOURCE_WSCN, null, List.of(), false, List.of()),
                new RawCrawledNews(
                        "国际电信联盟通过通信海缆新决议",
                        "近日国际电信联盟全会通过海缆与通信基础设施新决议，报告顺带提及卫星与海底光缆协同。",
                        now.minusMinutes(20), NewsRadarDTO.SOURCE_SINA, null, List.of(), false, List.of()),
                new RawCrawledNews(
                        "财政部：加大力度实施扩内需促消费与以旧换新政策",
                        "财政部表示将靠前发力实施更加积极的财政政策，支持家电以旧换新与居民消费复苏。",
                        now.minusMinutes(5), NewsRadarDTO.SOURCE_STCN, "https://www.stcn.com/1", List.of("焦点"), true, List.of())
        );

        NewsRadarRuleEngine.BatchAnalyzeResult res = NewsRadarRuleEngine.analyzeBatchWithStats(noisyBatch, now);
        // 仅最后一条真实政策消息通过门禁，其余 6 条噪音/无实质关联消息全部被拦截
        assertEquals(1, res.accepted().size());
        assertEquals(6, res.filteredNoiseCount());
        assertTrue(res.accepted().get(0).title().contains("财政部"));

        // 单测直接分析国际电信联盟通信海缆，确认不会误贴 5G通信ETF 或 卫星ETF，更不会误报命中持仓
        AnalyzedNews itu = NewsRadarRuleEngine.analyzeSingle(
                "fp-itu",
                "国际电信联盟通过通信海缆新决议",
                "近日国际电信联盟全会通过海缆与通信基础设施新决议，报告顺带提及卫星与海底光缆协同。",
                NewsRadarDTO.SOURCE_SINA, null, now.minusMinutes(20), List.of(), false, List.of());
        assertTrue(itu.impacts().isEmpty());
        NewsItemView ituView = NewsRadarRuleEngine.toView(99L, itu, now, userHoldings);
        assertFalse(ituView.hitsUserHolding());
        assertFalse(NewsRadarRuleEngine.isHighValue(ituView));
    }

    @Test
    void foreignDomesticIsolationAndAsciiWordBoundaryWorkAccurately() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 13, 15, 0);

        // 1. 纯海外非中资零售/医药事件不误贴中国消费/医药ETF
        AnalyzedNews japanRetail = NewsRadarRuleEngine.analyzeSingle(
                "fp-jp",
                "日本百货零售商上季促销活动带动门店客流回升",
                "日本多家百货公司发布冬季门店客流报告，百货消费温和回升。",
                NewsRadarDTO.SOURCE_WSCN, null, now, List.of(), false, List.of());
        assertTrue(japanRetail.impacts().stream().noneMatch(i -> "159672".equals(i.code())));

        // 2. 但含“对华”锚点的海外半导体管制依然精准命中半导体ETF
        AnalyzedNews dutchChip = NewsRadarRuleEngine.analyzeSingle(
                "fp-nl",
                "荷兰收紧光刻机对华出口管制，国内半导体国产替代进程加速",
                "荷兰方面更新高端光刻机对华出口限制清单，推动中国半导体产业链自主可控与国产替代。",
                NewsRadarDTO.SOURCE_WSCN, null, now, List.of("国际"), true, List.of());
        assertTrue(dutchChip.impacts().stream().anyMatch(i -> "512480".equals(i.code())));

        // 3. 英文单词内部包含 AI（如 AIRBUS / DETAIL / RAIL）不会误命中人工智能ETF
        AnalyzedNews airbus = NewsRadarRuleEngine.analyzeSingle(
                "fp-air",
                "AIRBUS公布最新航空货运RAIL联运DETAIL方案",
                "AIRBUS与欧洲RAIL货运公司披露联运DETAIL计划。",
                NewsRadarDTO.SOURCE_WSCN, null, now, List.of(), false, List.of());
        assertTrue(airbus.impacts().stream().noneMatch(i -> "515070".equals(i.code())));
    }

    @Test
    void adaptiveCrawlIntervalThrottlesOffHoursWeekendsAndHolidays() {
        // 交易日盘中（2026-12-14 周一 10:30）：3 分钟
        LocalDateTime tradingIntraday = LocalDateTime.of(2026, 12, 14, 10, 30);
        assertEquals(3, NewsRadarService.resolveMinCrawlIntervalMinutes(tradingIntraday));
        assertTrue(NewsRadarService.shouldSkipScheduledCrawl(tradingIntraday, tradingIntraday.minusMinutes(2)));
        assertFalse(NewsRadarService.shouldSkipScheduledCrawl(tradingIntraday, tradingIntraday.minusMinutes(3)));

        // 交易日晚间（2026-12-14 周一 20:30）：8 分钟
        LocalDateTime tradingEvening = LocalDateTime.of(2026, 12, 14, 20, 30);
        assertEquals(8, NewsRadarService.resolveMinCrawlIntervalMinutes(tradingEvening));
        assertTrue(NewsRadarService.shouldSkipScheduledCrawl(tradingEvening, tradingEvening.minusMinutes(5)));
        assertFalse(NewsRadarService.shouldSkipScheduledCrawl(tradingEvening, tradingEvening.minusMinutes(8)));

        // 周末休市（2026-12-13 周日 14:45）：15 分钟
        LocalDateTime sundayAfternoon = LocalDateTime.of(2026, 12, 13, 14, 45);
        assertEquals(15, NewsRadarService.resolveMinCrawlIntervalMinutes(sundayAfternoon));
        assertTrue(NewsRadarService.shouldSkipScheduledCrawl(sundayAfternoon, sundayAfternoon.minusMinutes(10)));
        assertFalse(NewsRadarService.shouldSkipScheduledCrawl(sundayAfternoon, sundayAfternoon.minusMinutes(15)));

        // 国庆法定节假日（2026-10-01 周四 10:30）：15 分钟
        LocalDateTime nationalDay = LocalDateTime.of(2026, 10, 1, 10, 30);
        assertEquals(15, NewsRadarService.resolveMinCrawlIntervalMinutes(nationalDay));
    }

    @Test
    void foreignCentralBankIsNotMisclassifiedAsChinaBroadMacroL1() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 23, 15, 30);

        // 1. 泰国央行维持利率不变：必须判定为海外本土/外国央行，不得抬升为 L1，也不得映射到中国宽基
        AnalyzedNews thaiCb = NewsRadarRuleEngine.analyzeSingle(
                "fp-thai-cb",
                "泰国央行维持基准利率不变 上调2027年经济增长预期",
                "泰国央行宣布维持基准利率不变，同时小幅上调2027年经济增长预期。",
                NewsRadarDTO.SOURCE_SINA, null, now, List.of("宏观"), false, List.of());
        assertTrue(NewsRadarRuleEngine.isForeignCentralBank(thaiCb.title(), thaiCb.content()));
        assertTrue(NewsRadarRuleEngine.isForeignDomesticContext(thaiCb.title(), thaiCb.content()));
        assertEquals(NewsRadarDTO.TIER_L3, thaiCb.tier());
        assertTrue(thaiCb.impacts().isEmpty());

        // 2. 韩国央行降息：同样归海外央行快讯 L3，不污染 A 股宽基
        AnalyzedNews koreaCb = NewsRadarRuleEngine.analyzeSingle(
                "fp-kr-cb",
                "韩国央行宣布降息25个基点以提振内需",
                "韩国央行货币政策委员会决定下调基准利率25个基点。",
                NewsRadarDTO.SOURCE_WSCN, null, now, List.of(), false, List.of());
        assertTrue(NewsRadarRuleEngine.isForeignCentralBank(koreaCb.title(), koreaCb.content()));
        assertEquals(NewsRadarDTO.TIER_L3, koreaCb.tier());
        assertTrue(koreaCb.impacts().stream().noneMatch(i -> "510300".equals(i.code())));

        // 3. 日本央行作为海外主要央行保留 L2，但同样不污染 A 股宽基
        AnalyzedNews boj = NewsRadarRuleEngine.analyzeSingle(
                "fp-boj",
                "日本央行维持政策利率不变，日元短线波动",
                "日本央行结束货币政策会议，维持短期政策利率目标不变。",
                NewsRadarDTO.SOURCE_WSCN, null, now, List.of(), false, List.of());
        assertTrue(NewsRadarRuleEngine.isForeignCentralBank(boj.title(), boj.content()));
        assertEquals(NewsRadarDTO.TIER_L2, boj.tier());
        assertTrue(boj.impacts().stream().noneMatch(i -> "510300".equals(i.code())));

        // 4. 中国央行逆回购/降准依然稳妥判为 L1 并映射 A 股宽基
        AnalyzedNews pboc = NewsRadarRuleEngine.analyzeSingle(
                "fp-pboc",
                "央行今日开展3000亿元逆回购操作，维护流动性合理充裕",
                "中国人民银行公告称，为维护银行体系流动性合理充裕，今日开展3000亿元逆回购操作。",
                NewsRadarDTO.SOURCE_SINA, null, now, List.of("宏观"), true, List.of());
        assertFalse(NewsRadarRuleEngine.isForeignCentralBank(pboc.title(), pboc.content()));
        assertEquals(NewsRadarDTO.TIER_L1, pboc.tier());
        assertTrue(pboc.impacts().stream().anyMatch(i -> "510300".equals(i.code())));
    }

    @Test
    void roboticsPolicyAndCommercialMilestonesMapTo562500AndReachHighPriority() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 24, 8, 40);

        // 0. 姐妹代码与名称归一化独立映射至 562500（不再混入 515070 人工智能ETF）
        assertEquals("562500", NewsRadarRuleEngine.canonicalTargetCode("562500", "机器人ETF华夏"));
        assertEquals("562500", NewsRadarRuleEngine.canonicalTargetCode("159530", "机器人ETF易方达"));
        assertEquals("562500", NewsRadarRuleEngine.canonicalTargetCode("159770", "机器人ETF天弘"));

        // 1. 12月18日：工信部等九部门《国家人形机器人产业标准体系建设指南（2026版）》→ L1 产业政策 + 7天有效（24日仍生效！）
        AnalyzedNews policy = NewsRadarRuleEngine.analyzeSingle(
                "fp-robot-policy",
                "工信部等九部门发布《国家人形机器人产业标准体系建设指南（2026版）》",
                "提出到2028年建成相关产业标准体系，完成至少100项关键标准制定，推动机器人规模化生产。",
                NewsRadarDTO.SOURCE_STCN, "https://www.stcn.com/robot-policy",
                LocalDateTime.of(2026, 12, 18, 17, 0), List.of("行业"), false, List.of());
        assertEquals(NewsRadarDTO.TIER_L1, policy.tier());
        assertEquals(168, policy.validityHours());
        assertEquals(NewsRadarDTO.POLARITY_BULLISH, policy.polarity());
        assertTrue(policy.impacts().stream().anyMatch(i -> "562500".equals(i.code()) && "BULLISH".equals(i.direction())));
        NewsItemView policyView = NewsRadarRuleEngine.toView(101L, policy, now, Map.of("562500", "机器人ETF华夏"));
        assertTrue(policyView.effectiveNow());
        assertTrue(policyView.hitsUserHolding());

        // 2. 12月23日晚：宇树科技 G1-D 双臂机器人部署到汽车零部件工厂 → L2 产业商业化 + 利好 + 得分>=62（直通置顶与 AI 精标）
        AnalyzedNews unitree = NewsRadarRuleEngine.analyzeSingle(
                "fp-unitree",
                "宇树科技公布G1-D双臂人形机器人部署到汽车零部件工厂，承担生产线多种上下料工作",
                "宇树科技披露G1-D双臂人形机器人已正式进入汽车零部件工厂产线，承担多种上下料作业验证工业商业化落地。",
                NewsRadarDTO.SOURCE_TECH_RSS, "https://www.qbitai.com/unitree",
                LocalDateTime.of(2026, 12, 23, 21, 10), List.of("前沿科技"), false, List.of());
        assertEquals(NewsRadarDTO.TIER_L2, unitree.tier());
        assertEquals("L2 产业商业化", unitree.tierLabel());
        assertEquals(NewsRadarDTO.POLARITY_BULLISH, unitree.polarity());
        assertTrue(unitree.importanceScore() >= 62);
        assertTrue(unitree.impacts().stream().anyMatch(i -> "562500".equals(i.code()) && "BULLISH".equals(i.direction())));
        NewsItemView unitreeView = NewsRadarRuleEngine.toView(102L, unitree, now, Map.of("562500", "机器人ETF华夏"));
        assertTrue(NewsRadarRuleEngine.isHighValue(unitreeView));
        assertFalse(NewsRadarRuleEngine.selectImportantEffective(List.of(unitreeView), 10).isEmpty());

        // 3. 12月22日：美国 Figure 发布 The Loop（400 台人形机器人真实环境集中训练）→ 跨市场映射到 562500 + L2 产业商业化
        AnalyzedNews figure = NewsRadarRuleEngine.analyzeSingle(
                "fp-figure",
                "美国人形机器人公司Figure发布The Loop项目，400台人形机器人集中进行真实环境训练",
                "Figure启动The Loop项目，通过400台人形机器人集中训练共享学习经验提升自主操作能力。",
                NewsRadarDTO.SOURCE_WSCN, "https://wallstreetcn.com/livenews/figure",
                LocalDateTime.of(2026, 12, 22, 22, 0), List.of("美股"), false, List.of());
        assertEquals(NewsRadarDTO.TIER_L2, figure.tier());
        assertEquals(NewsRadarDTO.POLARITY_BULLISH, figure.polarity());
        assertTrue(figure.impacts().stream().anyMatch(i -> "562500".equals(i.code())));

        // 4. 家电扫地机器人促销仍被排除，不误贴 562500
        AnalyzedNews vacuum = NewsRadarRuleEngine.analyzeSingle(
                "fp-vacuum",
                "某品牌扫地机器人双十二家电促销活动开启",
                "扫地机器人限时补贴优惠。",
                NewsRadarDTO.SOURCE_SINA, null, now, List.of(), false, List.of());
        assertTrue(vacuum.impacts().stream().noneMatch(i -> "562500".equals(i.code())));
    }

    @Test
    void customWatchedKeywordsExemptIngestPruningAndBoostPriority() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 24, 9, 0);
        // 模拟一条未上市前沿新题材（无 30 ETF 命中、无 A 股代码、非标红 L3），未设监控词时会被剪枝；设监控词后豁免并提权
        RawCrawledNews niche = new RawCrawledNews(
                "脑控外骨骼初创团队公布临床验证新进展",
                "某脑控外骨骼团队公布阶段性康复验证演示视频。",
                now.minusMinutes(10),
                NewsRadarDTO.SOURCE_TECH_RSS,
                "https://www.qbitai.com/niche",
                List.of("前沿科技"),
                false,
                List.of());

        NewsRadarRuleEngine.BatchAnalyzeResult withoutWatch =
                NewsRadarRuleEngine.analyzeBatchWithStats(List.of(niche), now, Set.of());
        assertEquals(0, withoutWatch.accepted().size());

        NewsRadarRuleEngine.BatchAnalyzeResult withWatch =
                NewsRadarRuleEngine.analyzeBatchWithStats(List.of(niche), now, Set.of("脑控外骨骼"));
        assertEquals(1, withWatch.accepted().size());
        AnalyzedNews kept = withWatch.accepted().get(0);
        assertTrue(NewsRadarRuleEngine.hasWatchKeywordTag(kept.rawTags()));
        assertTrue(kept.importanceScore() >= 64);
        NewsItemView view = NewsRadarRuleEngine.toView(201L, kept, now, Map.of());
        assertTrue(NewsRadarRuleEngine.isHighValue(view));
    }
}

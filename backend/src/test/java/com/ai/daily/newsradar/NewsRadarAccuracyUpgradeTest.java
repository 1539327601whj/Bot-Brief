package com.ai.daily.newsradar;

import com.ai.daily.entity.PushChannel;
import com.ai.daily.newsradar.NewsRadarCrawlerClient.RawCrawledNews;
import com.ai.daily.newsradar.NewsRadarDTO.AiRefineResponse;
import com.ai.daily.newsradar.NewsRadarDTO.ImpactTarget;
import com.ai.daily.newsradar.NewsRadarDTO.NewsItemView;
import com.ai.daily.newsradar.NewsRadarRepository.StoredNewsRow;
import com.ai.daily.newsradar.NewsRadarRuleEngine.AnalyzedNews;
import com.ai.daily.portfolio.PortfolioRepository;
import com.ai.daily.portfolio.PortfolioRepository.AccountRow;
import com.ai.daily.portfolio.PortfolioRepository.HoldingRow;
import com.ai.daily.service.AiClientService;
import com.ai.daily.service.PushChannelService;
import com.ai.daily.service.push.PushDispatcher;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 实时资讯利好/利空准确率专项升级回归单测（覆盖真实截图误判案例、同事件聚类、AI 精标重试与突发推送强门禁）。
 */
class NewsRadarAccuracyUpgradeTest {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    @Test
    void screenshotCase1_morningRoundupDoesNotBroadcastBullishToFallingHstech() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 28, 12, 33);
        AnalyzedNews roundup = NewsRadarRuleEngine.analyzeSingle(
                "fp-morning-roundup",
                "早间要闻汇总",
                "创业板指半日涨0.48%，算力硬件股集体反弹。恒指半日跌1%，恒生科技指数跌2.5%，智谱跌超8%，小米跌近5%。人工智能法草案提请全国人大常委会会议初次审议。金融法草案二审稿进一步规范金融产品营销行为。",
                NewsRadarDTO.SOURCE_WSCN,
                "https://wallstreetcn.com/1",
                now,
                List.of("宏观"),
                true,
                List.of());

        assertTrue(NewsRadarRuleEngine.isRoundupDigest(roundup.title(), roundup.content()));
        assertEquals(NewsRadarDTO.TIER_L2, roundup.tier(), "聚合要闻汇总不得误升格为 L1 挤占单事件置顶位");
        assertEquals(NewsRadarDTO.POLARITY_MIXED, roundup.polarity(), "创业板涨、恒科跌应判为多空交织而非单边利好");

        ImpactTarget hstech = roundup.impacts().stream()
                .filter(i -> "513180".equals(i.code()))
                .findFirst()
                .orElseThrow();
        assertEquals(NewsRadarDTO.POLARITY_BEARISH, hstech.direction(), "恒生科技指数跌2.5%绝不能被判成利好");

        ImpactTarget cyb = roundup.impacts().stream()
                .filter(i -> "159915".equals(i.code()))
                .findFirst()
                .orElseThrow();
        assertEquals(NewsRadarDTO.POLARITY_BULLISH, cyb.direction(), "创业板指涨0.48%应局部判为利好");
    }

    @Test
    void screenshotCase2_pricedInRateHikeResearchReportDoesNotTriggerBearishBroadcast() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 28, 7, 43);
        AnalyzedNews report = NewsRadarRuleEngine.analyzeSingle(
                "fp-csc-al",
                "中信建投：铝价已逼近18000第一目标位",
                "【中信建投：铝价已逼近18000第一目标位】中信建投研报称，本周海外传统节日假日，缺少重要宏观数据指引，已经充分计量明年2次加息的金价走势较为平稳，黄金股亦呈现整理态势，等待12月底的FOMC纪要及1月加息落地，金价或逐渐走出右侧。",
                NewsRadarDTO.SOURCE_SINA,
                "https://finance.sina.com.cn/csc",
                now,
                List.of("行业"),
                false,
                List.of());

        assertFalse(NewsRadarDTO.POLARITY_BEARISH.equals(report.polarity()),
                "“已充分计量加息、等待加息落地走出右侧”不应触发利空");
        assertTrue(report.impacts().stream().anyMatch(i -> "159944".equals(i.code())),
                "标题主角铝价应映射到有色材料ETF(159944)");
        assertTrue(report.impacts().stream().noneMatch(i -> "518880".equals(i.code()) && "BEARISH".equals(i.direction())),
                "黄金ETF绝不能因背景提及已计价加息而被标利空");
        assertTrue(report.impacts().stream().noneMatch(i -> "513100".equals(i.code()) && "BEARISH".equals(i.direction())),
                "纳指ETF绝不能因背景提及已计价加息而被误贴利空");
        assertTrue(report.impacts().stream().noneMatch(i -> "513180".equals(i.code()) && "BEARISH".equals(i.direction())),
                "恒生科技ETF绝不能因背景提及已计价加息而被误贴利空");
    }

    @Test
    void screenshotCase3_trumpChipBillNegationDoubleReversalAndEventClustering() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 28, 8, 30);

        // 1. 纯否定不签芯片限制法案（含长定语与书名号《2026年出口管制现代化法案》及二次引用）：绝不判利空半导体
        AnalyzedNews n1 = NewsRadarRuleEngine.analyzeSingle(
                "fp-t1",
                "特朗普改口不签芯片限制法案",
                "当地时间12月27日，美国总统特朗普在社交媒体上发文，一改此前说法，宣布他不会签署美国国会日前通过的《2026年出口管制现代化法案》。特朗普表示，这项出口管制法案毫无必要。",
                NewsRadarDTO.SOURCE_SINA, null, now.minusMinutes(4), List.of("国际"), true, List.of());
        assertFalse(NewsRadarDTO.POLARITY_BEARISH.equals(n1.polarity()), "明确不签芯片限制法案不得判为利空");
        assertTrue(n1.impacts().stream().noneMatch(i -> "512480".equals(i.code()) && "BEARISH".equals(i.direction())));

        // 2. 双重反转（拒绝签署但允许自动生效）：保持保守中性待 AI 精标拆解，不草率判反
        AnalyzedNews n4 = NewsRadarRuleEngine.analyzeSingle(
                "fp-t4",
                "特朗普态度再反转：拒绝签署涉华AI芯片出口管制法案 但允许其自动生效",
                "特朗普在社交媒体上表示，该法案没有必要，但他拒绝签署《2026年出口管制现代化法案》的同时允许其自动生效成为法律。",
                NewsRadarDTO.SOURCE_EM_7X24, null, now.minusMinutes(70), List.of("国际"), true, List.of());
        assertEquals(NewsRadarDTO.POLARITY_NEUTRAL, n4.polarity(), "双重反转在规则层应保守中性等待 AI 精标拆解");
        assertTrue(NewsRadarRuleEngine.isHighAmbiguityForUnrefinedPush(n4.title(), n4.content()));

        // 3. 4 条跨源改写标题新闻应聚类合并为 1 条多源印证事件，并保留含“自动生效”的完整进展
        List<RawCrawledNews> batch = List.of(
                new RawCrawledNews(
                        "特朗普改口不签芯片限制法案",
                        "特朗普宣布不会签署《2026年出口管制现代化法案》。",
                        now.minusMinutes(4), NewsRadarDTO.SOURCE_SINA, "https://sina/1", List.of("国际"), true, List.of()),
                new RawCrawledNews(
                        "特朗普态度反转：不签署涉华芯片出口管制法案 警告或引发第三次世界大战",
                        "据《联合早报》报道，特朗普12月27日改口称不会签署针对中国的芯片出口管制相关法案。",
                        now.minusMinutes(19), NewsRadarDTO.SOURCE_EM_7X24, "https://em/2", List.of("国际"), true, List.of()),
                new RawCrawledNews(
                        "特朗普发文称不会签署芯片管制法案，因为它“没有必要”且会严重损害中美关系",
                        "美国总统特朗普发文称自己不会签署《2026年出口管制现代化法案》，理由是它没有必要。",
                        now.minusMinutes(66), NewsRadarDTO.SOURCE_WSCN, "https://wscn/3", List.of("国际"), true, List.of()),
                new RawCrawledNews(
                        "特朗普态度再反转：拒绝签署涉华AI芯片出口管制法案 但允许其自动生效",
                        "特朗普在社交媒体Truth Social上表示拒绝签署涉华AI芯片出口管制法案，但允许其自动生效成为立法。",
                        now.minusMinutes(70), NewsRadarDTO.SOURCE_THS, "https://ths/4", List.of("国际"), true, List.of())
        );
        List<AnalyzedNews> merged = NewsRadarRuleEngine.analyzeBatch(batch, now);
        assertEquals(1, merged.size(), "同一事件的 4 条改写快讯必须聚合成 1 条多源印证记录");
        assertEquals(4, merged.get(0).corroboratedSources().size());
        assertTrue(merged.get(0).content().contains("自动生效") || merged.get(0).title().contains("自动生效"),
                "同事件聚类必须保留包含「自动生效」实质反转进展的内容");

        // 4. 互斥主体护栏：不同国家央行或不同机器人公司绝不误合并
        assertFalse(NewsRadarRuleEngine.isSameEvent(
                "泰国央行维持基准利率不变", "韩国央行维持基准利率不变", now, now.minusMinutes(10)));
        assertFalse(NewsRadarRuleEngine.isSameEvent(
                "宇树科技公布人形机器人进入汽车工厂部署", "Figure公布400台人形机器人集中训练", now, now.minusMinutes(10)));
    }

    @Test
    void screenshotCase4_breakfastDigestRanksBelowSingleEventInImportantEffective() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 28, 9, 0);
        AnalyzedNews breakfast = NewsRadarRuleEngine.analyzeSingle(
                "fp-breakfast",
                "华尔街见闻早餐 | 2026年12月28日",
                "欧美主要金融市场上周五休市。特朗普暗示让芯片管制法案自动成为立法。中东紧张局势周末升级。",
                NewsRadarDTO.SOURCE_WSCN, null, now.minusHours(1), List.of("宏观"), true, List.of());
        AnalyzedNews singlePolicy = NewsRadarRuleEngine.analyzeSingle(
                "fp-single",
                "国务院印发扩内需促消费行动方案，加力支持主要消费与大盘蓝筹",
                "国务院印发行动方案，财政靠前发力加大力度支持居民消费复苏。",
                NewsRadarDTO.SOURCE_STCN, null, now.minusHours(2), List.of("宏观"), true, List.of());

        NewsItemView vBreakfast = NewsRadarRuleEngine.toView(1L, breakfast, now, Map.of("518880", "黄金ETF"));
        NewsItemView vSingle = NewsRadarRuleEngine.toView(2L, singlePolicy, now, Map.of());

        assertTrue(NewsRadarRuleEngine.isRoundupDigest(breakfast.title(), breakfast.content()));
        assertEquals(NewsRadarDTO.TIER_L2, breakfast.tier());

        List<NewsItemView> top = NewsRadarRuleEngine.selectImportantEffective(List.of(vBreakfast, vSingle), 10);
        assertEquals("fp-single", top.get(0).fingerprint(), "未 AI 精标的聚合早餐必须排在高价值单事件之后");
    }

    @Test
    void aiRefinerConfidenceDowngradeMarkdownFencesPromptAndRetryStateMachine() {
        // 1. 验证 System Prompt 包含市场底仓属性与防反转铁律
        String sysPrompt = NewsRadarAiRefiner.buildSystemPrompt();
        assertTrue(sysPrompt.contains("512480=半导体ETF(A股国产半导体芯片与设备)"));
        assertTrue(sysPrompt.contains("513100=纳指ETF(美股纳斯达克科技(英伟达/苹果/微软等海外链))"));
        assertTrue(sysPrompt.contains("双重否定"));
        assertTrue(sysPrompt.contains("Price-in"));
        assertTrue(sysPrompt.contains("confidence"));

        // 2. 验证 parseAiJson 兼容 Markdown 代码块、并对 confidence < 65 的方向自动降级为 NEUTRAL
        String fencedReply = """
                ```json
                {"items":[
                  {"id":101,"polarity":"BEARISH","validityHours":72,
                   "note":"涉华芯片法案拒签但允许自动生效，海外链承压而A股国产替代存在多空博弈",
                   "impacts":[
                     {"code":"513100","direction":"BEARISH","confidence":84,"reason":"美股芯片对华出口预期受抑"},
                     {"code":"512480","direction":"BEARISH","confidence":52,"reason":"短期扰动与国产替代拉锯"}
                   ]}
                ]}
                ```
                """;
        Map<Long, NewsRadarAiRefiner.RefinedItem> parsed = NewsRadarAiRefiner.parseAiJson(fencedReply);
        assertEquals(1, parsed.size());
        NewsRadarAiRefiner.RefinedItem item = parsed.get(101L);
        assertEquals(2, item.impacts().size());
        ImpactTarget ndx = item.impacts().get(0);
        ImpactTarget semi = item.impacts().get(1);
        assertEquals("BEARISH", ndx.direction(), "confidence=84 应保留 BEARISH");
        assertEquals("NEUTRAL", semi.direction(), "confidence=52 (<65) 必须自动降级为 NEUTRAL 防错标反方向");
        assertEquals("相关", semi.directionLabel());

        // 3. 验证单条漏返走重试状态机且不白扣配额；成功条扣配额
        LocalDateTime now = LocalDateTime.of(2026, 12, 28, 10, 0);
        Clock fixedClock = Clock.fixed(now.atZone(SHANGHAI).toInstant(), SHANGHAI);
        NewsRadarRepository repo = mock(NewsRadarRepository.class);
        AiClientService aiClient = mock(AiClientService.class);

        StoredNewsRow r1 = sampleRow(101L, "央行宣布降准0.5个百分点", "L1", 90, false, "BULLISH", "510300", now);
        StoredNewsRow r2 = sampleRow(102L, "财政部出台稳增长增量政策", "L1", 88, false, "BULLISH", "510300", now);
        when(repo.countAiRefinedOnDate(any(LocalDate.class))).thenReturn(0);
        when(repo.findUnrefinedHighPriority(any(), anyInt(), any(), any())).thenReturn(List.of(r1, r2));
        // AI 只返回了 101，漏返了 102
        when(aiClient.chat(any(), anyDouble(), eq(NewsRadarAiRefiner.AI_MAX_TOKENS), anyInt()))
                .thenReturn("{\"items\":[{\"id\":101,\"polarity\":\"BULLISH\",\"validityHours\":168,\"note\":\"降准直接释放长期流动性利好权重蓝筹估值修复\",\"impacts\":[{\"code\":\"510300\",\"direction\":\"BULLISH\",\"confidence\":92,\"reason\":\"降准改善市场流动性\"}]}]}");

        NewsRadarAiRefiner refiner = new NewsRadarAiRefiner(repo, aiClient, null, 200, 40000, false, fixedClock);
        AiRefineResponse resp = refiner.refinePendingBatch(8);

        assertEquals(2, resp.candidateCount());
        assertEquals(1, resp.refinedCount());
        assertEquals(199, resp.remainingDailyQuota(), "仅成功精标的 1 条消耗配额，漏返条不得白扣配额");
        verify(repo, times(1)).applyAiRefinement(eq(101L), eq("BULLISH"), eq("利好"), any(), eq(168), any(), any(), any(), anyInt());
        verify(repo, times(1)).markAiRefineRetryOrGiveUp(102L, false);
    }

    @Test
    void refinePriorityQueuePrioritizesUserHoldingsOverGeneralL1AndRoundups() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 28, 10, 0);
        StoredNewsRow generalL1 = sampleRow(1L, "财政部召开年度工作会议", "L1", 95, false, "BULLISH", "510300", now);
        StoredNewsRow holdingL2 = sampleRow(2L, "半导体设备订单大增", "L2", 72, false, "BULLISH", "512480", now.minusMinutes(5));
        StoredNewsRow roundup = sampleRow(3L, "早间要闻汇总", "L2", 63, false, "MIXED", "512480", now);

        List<StoredNewsRow> ordered = NewsRadarRepository.sortRefineCandidatesByPriority(
                List.of(roundup, generalL1, holdingL2), Set.of("512480"), 3);

        assertEquals(2L, ordered.get(0).id(), "命中用户实盘持仓的单事件必须排在 AI 精标队列第 1 位");
        assertEquals(1L, ordered.get(1).id(), "通用 L1 单事件排第 2 位");
        assertEquals(3L, ordered.get(2).id(), "聚合要闻汇总排在单事件之后");
    }

    @Test
    void breakingAlertForcesAiRefinementBeforePushAndBlocksFalseAlarms() throws Exception {
        LocalDateTime now = LocalDateTime.of(2026, 12, 28, 11, 0);
        PortfolioRepository portfolioRepo = mock(PortfolioRepository.class);
        PushChannelService channelService = mock(PushChannelService.class);
        PushDispatcher dispatcher = mock(PushDispatcher.class);
        NewsRadarAiRefiner refiner = mock(NewsRadarAiRefiner.class);
        NewsRadarRepository newsRepo = mock(NewsRadarRepository.class);

        AccountRow acc = new AccountRow(
                1L, 10L, "华泰", BigDecimal.ZERO, null,
                BigDecimal.valueOf(30), BigDecimal.valueOf(60), BigDecimal.valueOf(2),
                BigDecimal.valueOf(10), BigDecimal.valueOf(20),
                true, null, "manual", now, null, false, 22, 7);
        HoldingRow holding = new HoldingRow(
                1L, 10L, "SH512480", "512480", "ETF", "SH", "半导体ETF", "tech",
                1000L, 1000L, BigDecimal.ONE, BigDecimal.valueOf(1000), BigDecimal.valueOf(1000),
                "manual", null, now);
        PushChannel ch = new PushChannel();
        ch.setId(7L);
        ch.setChannelType("wecom");

        when(portfolioRepo.findPushEnabledAccounts()).thenReturn(List.of(acc));
        when(portfolioRepo.listHoldings(10L)).thenReturn(List.of(holding));
        when(channelService.listEnabledByUser(10L)).thenReturn(List.of(ch));

        // 场景 A：未 AI 精标的 L1 突发新闻，经即时 AI 精标后纠偏为 NEUTRAL -> 必须拦截不推送！
        StoredNewsRow unrefinedFalseBear = sampleRow(501L, "特朗普改口不签芯片限制法案", "L1", 92, false, "BEARISH", "512480", now.minusMinutes(10));
        StoredNewsRow aiCorrectedNeutral = sampleRow(501L, "特朗普改口不签芯片限制法案", "L1", 70, true, "NEUTRAL", "512480", now.minusMinutes(10));
        when(newsRepo.findById(501L)).thenReturn(Optional.of(aiCorrectedNeutral));

        NewsRadarBreakingAlertService alertSvc = new NewsRadarBreakingAlertService(
                portfolioRepo, channelService, dispatcher, null, refiner, newsRepo);
        int sentFalse = alertSvc.inspectAndDispatch(List.of(unrefinedFalseBear), now);

        assertEquals(0, sentFalse, "AI 即时精标纠偏为中性后必须拦截推送");
        verify(refiner, times(1)).refineSpecificRows(List.of(unrefinedFalseBear));
        verify(dispatcher, never()).sendOne(any(), any());

        // 场景 B：未 AI 精标的真实重大利好，经即时 AI 精标确认 BULLISH 且命中持仓 -> 正常推送 1 次！
        StoredNewsRow unrefinedTrueBull = sampleRow(502L, "国家大基金三期注资3000亿元加码国产半导体设备", "L1", 95, false, "BULLISH", "512480", now.minusMinutes(5));
        StoredNewsRow aiVerifiedBull = sampleRow(502L, "国家大基金三期注资3000亿元加码国产半导体设备", "L1", 98, true, "BULLISH", "512480", now.minusMinutes(5));
        when(newsRepo.findById(502L)).thenReturn(Optional.of(aiVerifiedBull));

        int sentTrue = alertSvc.inspectAndDispatch(List.of(unrefinedTrueBull), now);
        assertEquals(1, sentTrue, "经 AI 精标确认单边方向且命中持仓的 L1 重磅应正常推送");
        verify(refiner, times(1)).refineSpecificRows(List.of(unrefinedTrueBull));
        verify(dispatcher, times(1)).sendOne(eq(ch), any());
    }

    private static StoredNewsRow sampleRow(
            Long id, String title, String tier, int score, boolean aiRefined,
            String polarity, String etfCode, LocalDateTime pubAt) {
        ImpactTarget target = new ImpactTarget(
                etfCode,
                NewsRadarRuleEngine.findTarget(etfCode) != null ? NewsRadarRuleEngine.findTarget(etfCode).name() : etfCode,
                "科技成长",
                "NEUTRAL".equals(polarity) ? "NEUTRAL" : polarity,
                "BULLISH".equals(polarity) ? "利好" : ("BEARISH".equals(polarity) ? "利空" : "相关"),
                "测试映射",
                90);
        AnalyzedNews news = new AnalyzedNews(
                "fp-" + id, title, title + "详细正文内容。", NewsRadarDTO.SOURCE_SINA,
                List.of(NewsRadarDTO.SOURCE_SINA, NewsRadarDTO.SOURCE_WSCN), null,
                pubAt, pubAt.toLocalDate(), tier, tier + " 重磅", score, true,
                polarity, "BULLISH".equals(polarity) ? "利好" : ("BEARISH".equals(polarity) ? "利空" : "中性"),
                "测试依据", 72, pubAt.plusHours(72), "3天有效",
                List.of(target), "," + etfCode + ",", List.of("宏观"),
                aiRefined, aiRefined ? "AI 精标传导测试" : null, List.of(), etfCode, null, null);
        return new StoredNewsRow(id, news, pubAt);
    }
}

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
}

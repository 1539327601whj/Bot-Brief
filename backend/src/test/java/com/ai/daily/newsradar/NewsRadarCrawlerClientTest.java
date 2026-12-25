package com.ai.daily.newsradar;

import com.ai.daily.newsradar.NewsRadarCrawlerClient.RawCrawledNews;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NewsRadarCrawlerClientTest {

    @Test
    void parsesSinaThsAndWscnJsonPayloads() {
        String sinaJson = """
                {"result":{"data":{"feed":{"list":[
                  {"rich_text":"【央行：支持中央汇金发挥类平准基金功能】坚定维护金融市场稳定运行。",
                   "create_time":"2026-12-12 18:10:00",
                   "docurl":"https://finance.sina.com.cn/stock/123.shtml",
                   "tag":[{"name":"焦点"},{"name":"A股"}]}
                ]}}}}
                """;
        List<RawCrawledNews> sina = NewsRadarCrawlerClient.parseSinaJson(sinaJson);
        assertEquals(1, sina.size());
        assertEquals(NewsRadarDTO.SOURCE_SINA, sina.get(0).source());
        assertTrue(sina.get(0).sourceImportant());
        assertNotNull(sina.get(0).publishedAt());

        String thsJson = """
                {"code":"200","data":{"list":[
                  {"title":"国常会：靠前发力保持经济平稳运行",
                   "digest":"对已经明确的举措抓紧推动实施。",
                   "url":"https://news.10jqka.com.cn/20261212/c100.shtml",
                   "ctime":"1797072629",
                   "import":"1",
                   "color":"2",
                   "tags":[{"name":"A股"}],
                   "stock":[{"stockCode":"510300"}]}
                ]}}
                """;
        List<RawCrawledNews> ths = NewsRadarCrawlerClient.parseThsJson(thsJson);
        assertEquals(1, ths.size());
        assertEquals(NewsRadarDTO.SOURCE_THS, ths.get(0).source());
        assertTrue(ths.get(0).sourceImportant());
        assertTrue(ths.get(0).stockCodeHints().contains("510300"));
        assertNotNull(ths.get(0).publishedAt());

        String wscnJson = """
                {"code":20000,"data":{"items":[
                  {"id":3214393,
                   "title":"美联储官员放鹰",
                   "content_text":"美联储官员表示不急于进一步降息。",
                   "display_time":1797072544,
                   "score":2,
                   "tags":[{"name":"美联储"}]}
                ]}}
                """;
        List<RawCrawledNews> wscn = NewsRadarCrawlerClient.parseWscnJson(wscnJson, "global-channel");
        assertEquals(1, wscn.size());
        assertEquals(NewsRadarDTO.SOURCE_WSCN, wscn.get(0).source());
        assertTrue(wscn.get(0).sourceImportant());
        assertEquals("https://wallstreetcn.com/livenews/3214393", wscn.get(0).url());
        assertFalse(wscn.get(0).tags().isEmpty());
    }

    @Test
    void parsesEastMoney7x24AndStcnJsonPayloads() {
        String emJson = """
                {"code":"1","message":"success","data":{"fastNewsList":[
                  {"title":"周末要闻汇总：国常会重磅部署 靠前发力保持经济平稳运行",
                   "summary":"【周末要闻汇总】国常会重磅部署，央行支持中央汇金发挥类平准基金功能。",
                   "code":"202612133954304639",
                   "titleColor":3,
                   "showTime":"2026-12-13 14:00:12",
                   "stockList":["90.BK0481","1.600519","0.000858","116.00100"]}
                ]}}
                """;
        List<RawCrawledNews> em = NewsRadarCrawlerClient.parseEastMoney7x24Json(emJson, 101);
        assertEquals(1, em.size());
        assertEquals(NewsRadarDTO.SOURCE_EM_7X24, em.get(0).source());
        assertTrue(em.get(0).sourceImportant());
        assertEquals("https://finance.eastmoney.com/a/202612133954304639.html", em.get(0).url());
        assertTrue(em.get(0).stockCodeHints().contains("600519"));
        assertTrue(em.get(0).stockCodeHints().contains("000858"));
        assertEquals(2, em.get(0).stockCodeHints().size());
        assertNotNull(em.get(0).publishedAt());

        String stcnJson = """
                {"state":1,"msg":"操作成功","data":[
                  {"id":4378910,
                   "title":"央行：坚定维护资本市场平稳运行",
                   "content":"人民财讯12月13日电，央行强调支持汇金公司发挥类平准基金作用。",
                   "web_url":"/article/detail/4378910.html",
                   "show_time":1797145970,
                   "isRed":1,
                   "isTop":0}
                ]}
                """;
        List<RawCrawledNews> stcn = NewsRadarCrawlerClient.parseStcnJson(stcnJson, 20);
        assertEquals(1, stcn.size());
        assertEquals(NewsRadarDTO.SOURCE_STCN, stcn.get(0).source());
        assertTrue(stcn.get(0).sourceImportant());
        assertEquals("https://www.stcn.com/article/detail/4378910.html", stcn.get(0).url());
        assertNotNull(stcn.get(0).publishedAt());
    }

    @Test
    void parsesTechIndustryRssAndFiltersConsumerGadgetNoise() {
        String rssXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <rss version="2.0"><channel><title>科技快讯</title>
                  <item>
                    <title>宇树科技G1-D双臂人形机器人进入汽车零部件工厂产线</title>
                    <link>https://www.ithome.com/1/046/900.htm</link>
                    <description><![CDATA[<p>宇树科技公布G1-D人形机器人已部署到汽车零部件工厂承担上下料工作。</p>]]></description>
                    <pubDate>Wed, 23 Dec 2026 13:15:00 GMT</pubDate>
                  </item>
                  <item>
                    <title>某品牌手机A7 Ultra发布：首销国补价2549元起，赠送手机壳</title>
                    <link>https://www.ithome.com/1/046/901.htm</link>
                    <description><![CDATA[<p>搭载新芯片，首销国补价2549元。</p>]]></description>
                    <pubDate>Thu, 24 Dec 2026 06:59:00 GMT</pubDate>
                  </item>
                  <item>
                    <title>面向物理AI规模化落地打造基础设施 百度百舸让具身模型更快跑起来</title>
                    <link>https://www.qbitai.com/2026/12/519073.html</link>
                    <description><![CDATA[具身智能基础设施加速落地。]]></description>
                    <pubDate>Wed, 23 Dec 2026 14:10:35 +0000</pubDate>
                  </item>
                </channel></rss>
                """;
        // IT之家开启硬科技白名单：放行宇树机器人，精准屏蔽国补价手机促销，也过滤不含硬科技白名单的泛资讯
        List<RawCrawledNews> ithomeFiltered = NewsRadarCrawlerClient.parseTechRssXml(rssXml, "IT之家", true, 20);
        assertEquals(1, ithomeFiltered.size());
        assertEquals(NewsRadarDTO.SOURCE_TECH_RSS, ithomeFiltered.get(0).source());
        assertTrue(ithomeFiltered.get(0).rawTitle().contains("宇树科技"));
        assertNotNull(ithomeFiltered.get(0).publishedAt());

        // 量子位垂直科技媒体（不强制白名单，仍剔除消费数码促销词）
        List<RawCrawledNews> qbit = NewsRadarCrawlerClient.parseTechRssXml(rssXml, "量子位", false, 20);
        assertEquals(2, qbit.size());
        assertTrue(qbit.stream().noneMatch(i -> i.rawTitle().contains("国补价")));
    }
}

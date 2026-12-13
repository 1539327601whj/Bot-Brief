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
}

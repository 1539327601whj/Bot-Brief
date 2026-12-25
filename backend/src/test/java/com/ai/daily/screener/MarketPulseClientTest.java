package com.ai.daily.screener;

import com.ai.daily.config.MarketHttpClientConfig;
import com.ai.daily.screener.MarketPulseRuleEngine.RawBreadthFlow;
import com.ai.daily.screener.MarketPulseRuleEngine.RawNews;
import com.ai.daily.screener.MarketPulseRuleEngine.RawQuote;
import com.ai.daily.screener.MarketPulseRuleEngine.RawTurnoverHistory;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestTemplate;

import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class MarketPulseClientTest {

    @Test
    void parsesTencentAndSinaQuotesWithoutCodeCollision() {
        String[] fields = new String[50];
        for (int i = 0; i < fields.length; i++) fields[i] = "0";
        fields[1] = "上证指数";
        fields[2] = "000001";
        fields[3] = "3600.62";
        fields[4] = "3618.69";
        fields[30] = "20261207150000";
        fields[31] = "-18.07";
        fields[32] = "-0.50";
        fields[37] = "73322067";
        fields[45] = "0";
        String shStmt = "v_sh000001=\"" + String.join("~", fields) + "\";";

        fields[1] = "半导体ETF";
        fields[2] = "512480";
        fields[3] = "1.028";
        fields[4] = "1.012";
        fields[31] = "0.016";
        fields[32] = "1.58";
        fields[37] = "260000";
        fields[45] = "245.5";
        String etfStmt = "v_sh512480=\"" + String.join("~", fields) + "\";";

        Map<String, RawQuote> out = new LinkedHashMap<>();
        MarketPulseClient.parseTencentQuotes(shStmt + "\n" + etfStmt, out);

        assertThat(out).containsKeys("sh000001", "sh512480");
        assertThat(out.get("sh000001").price()).isEqualByComparingTo("3600.62");
        assertThat(out.get("sh000001").amountYuan()).isEqualByComparingTo("733220670000");
        assertThat(out.get("sh512480").marketCapYuan()).isEqualByComparingTo("24550000000");

        // 新浪兜底解析
        String[] sf = new String[33];
        for (int i = 0; i < sf.length; i++) sf[i] = "0";
        sf[0] = "创业板ETF";
        sf[2] = "2.200";
        sf[3] = "2.156";
        sf[9] = "3150000000";
        sf[30] = "2026-12-07";
        sf[31] = "15:00:03";
        String sinaBody = "var hq_str_sz159915=\"" + String.join(",", sf) + "\";";

        Map<String, RawQuote> sinaOut = new LinkedHashMap<>();
        MarketPulseClient.parseSinaQuotes(sinaBody, sinaOut);
        assertThat(sinaOut).containsKey("sz159915");
        assertThat(sinaOut.get("sz159915").pctChange()).isEqualByComparingTo("-2.00");
    }

    @Test
    void parsesSohuTurnoverAndEastMoneyBreadthAndSina7x24() {
        String sohuJson = """
                [
                  {"status":0,"code":"zs_000001","hq":[
                    ["2026-12-07","3606.14","3600.62","-18.07","-0.50%","3578.00","3622.40","455226336","73322000.00","-"],
                    ["2026-12-04","3685.62","3618.69","-45.33","-1.24%","3607.62","3685.62","538890752","93416000.00","-"]
                  ]},
                  {"status":0,"code":"zs_399001","hq":[
                    ["2026-12-07","10605.19","10599.24","-101.82","-0.95%","10500.00","10741.21","579843106","84110000.00","-"],
                    ["2026-12-04","11090.49","10701.06","-150.00","-1.38%","10701.06","11147.61","710847893","109516000.00","-"]
                  ]}
                ]
                """;
        RawTurnoverHistory history = MarketPulseClient.parseSohuTurnoverHistory(sohuJson);
        assertThat(history).isNotNull();
        assertThat(history.latestDate()).isEqualTo(LocalDate.of(2026, 12, 7));
        assertThat(history.latestShSzAmountYuan()).isEqualByComparingTo("1574320000000");
        assertThat(history.prevShSzAmountYuan()).isEqualByComparingTo("2029320000000");

        String emBreadth = """
                {"data":{"diff":[
                  {"f12":"000001","f62":-19364732928.0,"f104":743,"f105":1543,"f106":72},
                  {"f12":"399001","f62":-18809335808.0,"f104":817,"f105":2050,"f106":73},
                  {"f12":"899050","f62":-250449376.0,"f104":22,"f105":332,"f106":3}
                ]}}
                """;
        RawBreadthFlow bf = MarketPulseClient.parseEastMoneyBreadth(emBreadth);
        assertThat(bf.upCount()).isEqualTo(1582);
        assertThat(bf.downCount()).isEqualTo(3925);
        assertThat(bf.flatCount()).isEqualTo(148);
        assertThat(bf.netInflowYuan()).isEqualByComparingTo("-38424518112.0");

        String sina7x24 = """
                {"result":{"data":{"feed":{"list":[
                  {
                    "create_time":"2026-12-07 15:00:55",
                    "rich_text":"【A股收评：三大指数集体回调】截至收盘，上证指数跌0.5%。",
                    "docurl":"https://finance.sina.cn/7x24/2026-12-07/detail-1.d.html",
                    "tag":[{"id":"10","name":"A股"},{"id":"9","name":"焦点"}]
                  }
                ]}}}}
                """;
        List<RawNews> feed = MarketPulseClient.parseSina7x24Json(sina7x24);
        assertThat(feed).hasSize(1);
        assertThat(feed.get(0).tags()).containsExactly("A股", "焦点");
        assertThat(feed.get(0).url()).isEqualTo("https://finance.sina.cn/7x24/2026-12-07/detail-1.d.html");
    }

    @Test
    void parsesClsBreadthAccurately() {
        String clsJson = """
                {
                  "code": 200,
                  "data": {
                    "up_down_dis": {
                      "up_num": 25,
                      "down_num": 38,
                      "average_rise": -0.0209,
                      "rise_num": 785,
                      "fall_num": 4352,
                      "flat_num": 88,
                      "status": true
                    }
                  }
                }
                """;
        RawBreadthFlow bf = MarketPulseClient.parseClsBreadth(clsJson);
        assertThat(bf).isNotNull();
        assertThat(bf.upCount()).isEqualTo(785);
        assertThat(bf.downCount()).isEqualTo(4352);
        assertThat(bf.flatCount()).isEqualTo(88);
        assertThat(bf.netInflowYuan()).isNull();
        assertThat(bf.note()).contains("涨停 25").contains("跌停 38").contains("-2.09%").contains("财联社");
    }

    @Test
    void skipsBreadthCallsWhenClsAndEastMoneyBothInCooldown() {
        RestTemplate rt = new MarketHttpClientConfig().marketRestTemplate(
                Duration.ofSeconds(2), Duration.ofSeconds(2));
        ScreenerCache cache = new ScreenerCache(15, 20, 60, 10);
        cache.enterCooldown(MarketPulseClient.PROVIDER_CLS_BREADTH, 10);
        cache.enterCooldown(MarketDataClient.PROVIDER_EASTMONEY, 10);

        MarketPulseClient client = new MarketPulseClient(rt, cache);
        List<String> degradations = new ArrayList<>();
        RawBreadthFlow bf = client.fetchMarketBreadthAndFlow(degradations);

        assertThat(bf.upCount()).isZero();
        assertThat(degradations).anyMatch(msg -> msg.contains("冷却期"));
    }
}

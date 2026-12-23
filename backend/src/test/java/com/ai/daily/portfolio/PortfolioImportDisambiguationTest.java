package com.ai.daily.portfolio;

import com.ai.daily.portfolio.PortfolioDTO.ImportPreviewResponse;
import com.ai.daily.portfolio.PortfolioDTO.ImportPreviewRow;
import com.ai.daily.screener.AltQuoteSource;
import com.ai.daily.screener.IndexFundPool;
import com.ai.daily.screener.MarketDataClient;
import com.ai.daily.service.EtfPriceHistoryService;
import com.ai.daily.service.MarketValuationHistoryService;
import com.ai.daily.service.PushChannelService;
import com.ai.daily.service.push.PushDispatcher;
import com.ai.daily.warehouse.InstrumentCode;
import com.ai.daily.warehouse.InstrumentResolver;
import com.ai.daily.warehouse.WarehouseRepository;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 手机同花顺无代码截图：同名/近名 ETF 按现价交叉消歧、截断名称与多图重叠解析回归测试。
 */
class PortfolioImportDisambiguationTest {

    private static MarketDataClient.EtfQuote quote(String code, String name, String price) {
        return new MarketDataClient.EtfQuote(
                code, name, new BigDecimal(price), BigDecimal.ZERO,
                null, null, null, null, null, null, null, "tencent");
    }

    private PortfolioService buildService(
            List<TonghuashunHoldingsParser.DictEntry> warehouseEntries,
            Map<String, MarketDataClient.EtfQuote> liveQuotes) {
        PortfolioRepository repo = mock(PortfolioRepository.class);
        when(repo.loadWarehouseInstrumentsForLookup()).thenReturn(warehouseEntries);

        InstrumentResolver resolver = mock(InstrumentResolver.class);
        when(resolver.resolve(org.mockito.ArgumentMatchers.anyString())).thenAnswer(inv -> {
            String raw = inv.getArgument(0, String.class);
            if (raw.startsWith("5") || raw.startsWith("1")) {
                return InstrumentCode.etf(raw, raw.startsWith("5") ? "SH" : "SZ");
            }
            return InstrumentCode.stock(raw, InstrumentCode.guessMarket(raw));
        });

        IndexFundPool pool = mock(IndexFundPool.class);
        when(pool.funds()).thenReturn(List.of());

        AltQuoteSource altQuoteSource = mock(AltQuoteSource.class);
        when(altQuoteSource.fetchTencentQuotesBySymbols(anyList())).thenAnswer(inv -> {
            List<String> syms = inv.getArgument(0);
            Map<String, MarketDataClient.EtfQuote> out = new LinkedHashMap<>();
            for (String s : syms) {
                String code = s.length() >= 6 ? s.substring(s.length() - 6) : s;
                if (liveQuotes.containsKey(code)) {
                    out.put(code, liveQuotes.get(code));
                }
            }
            return out;
        });

        return new PortfolioService(
                repo,
                resolver,
                pool,
                altQuoteSource,
                mock(WarehouseRepository.class),
                mock(MarketValuationHistoryService.class),
                mock(EtfPriceHistoryService.class),
                null,
                null,
                mock(PortfolioVisionOcrClient.class),
                mock(PushChannelService.class),
                mock(PushDispatcher.class),
                Clock.fixed(Instant.parse("2026-12-23T01:00:00Z"), ZoneId.of("Asia/Shanghai")));
    }

    @Test
    void disambiguatesAllFourteenTonghuashunMobileEtfsByLivePriceWithoutWrongCodeMapping() {
        // 故意将“价格不同但简称更短/排在前面的兄弟 ETF”放在仓库靠前位置，验证必须按截图现价锁定正确代码
        List<TonghuashunHoldingsParser.DictEntry> warehouse = List.of(
                // 地产：159707(0.457) 排在 512200(1.046) 前面
                new TonghuashunHoldingsParser.DictEntry("159707", "地产ETF华宝", "ETF", "SZ"),
                new TonghuashunHoldingsParser.DictEntry("515060", "房地产ETF华夏", "ETF", "SH"),
                new TonghuashunHoldingsParser.DictEntry("512200", "房地产ETF南方", "ETF", "SH"),
                // 消费：510150(0.519) 排在 159928(0.733) 前面
                new TonghuashunHoldingsParser.DictEntry("510150", "消费ETF招商", "ETF", "SH"),
                new TonghuashunHoldingsParser.DictEntry("512600", "消费ETF嘉实", "ETF", "SH"),
                new TonghuashunHoldingsParser.DictEntry("159928", "消费ETF汇添富", "ETF", "SZ"),
                // 中概：159607(0.672) / 159605(0.675) 排在 513050(0.867) 前面
                new TonghuashunHoldingsParser.DictEntry("159607", "中概互联网ETF嘉实", "ETF", "SZ"),
                new TonghuashunHoldingsParser.DictEntry("159605", "中概互联ETF广发", "ETF", "SZ"),
                new TonghuashunHoldingsParser.DictEntry("513050", "中概互联网ETF易方达", "ETF", "SH"),
                // 机器人：562500(0.903) 排在 159530(1.385) 前面，且截图截断为「机器人E」
                new TonghuashunHoldingsParser.DictEntry("562500", "机器人ETF华夏", "ETF", "SH"),
                new TonghuashunHoldingsParser.DictEntry("159530", "机器人ETF易方达", "ETF", "SZ"),
                // 卫星：159206(1.081) 排在 563230(0.852) 前面
                new TonghuashunHoldingsParser.DictEntry("159206", "卫星ETF永赢", "ETF", "SZ"),
                new TonghuashunHoldingsParser.DictEntry("563230", "卫星ETF富国", "ETF", "SH"),
                // 其余 9 只真实标的及干扰兄弟
                new TonghuashunHoldingsParser.DictEntry("159919", "沪深300ETF嘉实", "ETF", "SZ"),
                new TonghuashunHoldingsParser.DictEntry("510300", "沪深300ETF华泰柏瑞", "ETF", "SH"),
                new TonghuashunHoldingsParser.DictEntry("513880", "日经225ETF华安", "ETF", "SH"),
                new TonghuashunHoldingsParser.DictEntry("513520", "日经ETF华夏", "ETF", "SH"),
                new TonghuashunHoldingsParser.DictEntry("159635", "基建ETF华夏", "ETF", "SZ"),
                new TonghuashunHoldingsParser.DictEntry("516970", "基建ETF广发", "ETF", "SH"),
                new TonghuashunHoldingsParser.DictEntry("588080", "科创50ETF易方达", "ETF", "SH"),
                new TonghuashunHoldingsParser.DictEntry("588000", "科创50ETF华夏", "ETF", "SH"),
                new TonghuashunHoldingsParser.DictEntry("588710", "科创半导体设备ETF华泰柏瑞", "ETF", "SH"),
                new TonghuashunHoldingsParser.DictEntry("588170", "科创半导体ETF华夏", "ETF", "SH"),
                new TonghuashunHoldingsParser.DictEntry("516760", "养殖ETF平安", "ETF", "SH"),
                new TonghuashunHoldingsParser.DictEntry("159865", "养殖ETF国泰", "ETF", "SZ"),
                new TonghuashunHoldingsParser.DictEntry("159952", "创业板ETF广发", "ETF", "SZ"),
                new TonghuashunHoldingsParser.DictEntry("159915", "创业板ETF易方达", "ETF", "SZ"),
                new TonghuashunHoldingsParser.DictEntry("513010", "恒生科技ETF易方达", "ETF", "SH"),
                new TonghuashunHoldingsParser.DictEntry("513180", "恒生科技ETF华夏", "ETF", "SH"),
                new TonghuashunHoldingsParser.DictEntry("159934", "黄金ETF易方达", "ETF", "SZ"),
                new TonghuashunHoldingsParser.DictEntry("518880", "黄金ETF华安", "ETF", "SH")
        );

        Map<String, MarketDataClient.EtfQuote> quotes = new LinkedHashMap<>();
        quotes.put("159707", quote("159707", "地产ETF华宝", "0.457"));
        quotes.put("515060", quote("515060", "房地产ETF华夏", "0.506"));
        quotes.put("512200", quote("512200", "房地产ETF南方", "1.046"));
        quotes.put("510150", quote("510150", "消费ETF招商", "0.519"));
        quotes.put("512600", quote("512600", "消费ETF嘉实", "0.630"));
        quotes.put("159928", quote("159928", "消费ETF汇添富", "0.733"));
        quotes.put("159607", quote("159607", "中概互联网ETF嘉实", "0.672"));
        quotes.put("159605", quote("159605", "中概互联ETF广发", "0.675"));
        quotes.put("513050", quote("513050", "中概互联网ETF易方达", "0.867"));
        quotes.put("562500", quote("562500", "机器人ETF华夏", "0.903"));
        quotes.put("159530", quote("159530", "机器人ETF易方达", "1.385"));
        quotes.put("159206", quote("159206", "卫星ETF永赢", "1.081"));
        quotes.put("563230", quote("563230", "卫星ETF富国", "0.852"));
        quotes.put("159919", quote("159919", "沪深300ETF嘉实", "4.209"));
        quotes.put("510300", quote("510300", "沪深300ETF华泰柏瑞", "4.032"));
        quotes.put("513880", quote("513880", "日经225ETF华安", "1.899"));
        quotes.put("513520", quote("513520", "日经ETF华夏", "2.044"));
        quotes.put("159635", quote("159635", "基建ETF华夏", "0.919"));
        quotes.put("516970", quote("516970", "基建ETF广发", "0.984"));
        quotes.put("588080", quote("588080", "科创50ETF易方达", "1.307"));
        quotes.put("588000", quote("588000", "科创50ETF华夏", "1.353"));
        quotes.put("588710", quote("588710", "科创半导体设备ETF华泰柏瑞", "0.778"));
        quotes.put("588170", quote("588170", "科创半导体ETF华夏", "0.754"));
        quotes.put("516760", quote("516760", "养殖ETF平安", "0.576"));
        quotes.put("159865", quote("159865", "养殖ETF国泰", "0.532"));
        quotes.put("159952", quote("159952", "创业板ETF广发", "1.396"));
        quotes.put("159915", quote("159915", "创业板ETF易方达", "2.300"));
        quotes.put("513010", quote("513010", "恒生科技ETF易方达", "0.462"));
        quotes.put("513180", quote("513180", "恒生科技ETF华夏", "0.445"));
        quotes.put("159934", quote("159934", "黄金ETF易方达", "7.711"));
        quotes.put("518880", quote("518880", "黄金ETF华安", "7.380"));

        PortfolioService service = buildService(warehouse, quotes);

        String csv = """
                可用资金:542.87
                证券代码,证券名称,股票余额,可用余额,成本价,现价,参考市值
                ,机器人E,1400,1400,1.417,1.385,1939.00
                ,300ETF,400,400,4.080,4.032,1612.80
                ,日经ETF,900,900,2.046,2.044,1839.60
                ,基建50,2000,2000,0.993,0.984,1968.00
                ,科创50,1400,1400,1.426,1.353,1894.20
                ,科创半导体,2400,2400,0.813,0.754,1809.60
                ,地产ETF,1800,1800,1.071,1.046,1882.80
                ,消费ETF,2700,2700,0.737,0.733,1979.10
                ,卫星ETF,2100,2100,0.912,0.852,1789.20
                ,养殖ETF,7500,7500,0.526,0.532,3990.00
                ,创业板,2200,2200,2.507,2.300,5060.00
                ,中概互联,4300,4300,0.912,0.867,3728.10
                ,恒指科技,8500,8500,0.468,0.445,3782.50
                ,黄金ETF,400,400,7.919,7.380,2952.00
                """;

        ImportPreviewResponse res = service.previewImportText(csv, "SCREENSHOT_OCR");

        assertThat(res.detectedCashBalance()).isEqualByComparingTo("542.87");
        assertThat(res.rows()).hasSize(14);
        assertThat(res.rows()).extracting(ImportPreviewRow::rawCode).containsExactly(
                "159530", "510300", "513520", "516970", "588000", "588170", "512200",
                "159928", "563230", "159865", "159915", "513050", "513180", "518880");

        // 重点核对曾经错配的三只：地产ETF / 消费ETF / 中概互联
        ImportPreviewRow estate = res.rows().get(6);
        assertThat(estate.rawCode()).isEqualTo("512200");
        assertThat(estate.status()).isEqualTo("READY");
        assertThat(estate.priceDiffPct()).isEqualByComparingTo("0.00");
        assertThat(estate.candidates()).hasSizeGreaterThanOrEqualTo(2);

        ImportPreviewRow consumer = res.rows().get(7);
        assertThat(consumer.rawCode()).isEqualTo("159928");
        assertThat(consumer.status()).isEqualTo("READY");
        assertThat(consumer.priceDiffPct()).isEqualByComparingTo("0.00");

        ImportPreviewRow chinaTech = res.rows().get(11);
        assertThat(chinaTech.rawCode()).isEqualTo("513050");
        assertThat(chinaTech.status()).isEqualTo("READY");
        assertThat(chinaTech.priceDiffPct()).isEqualByComparingTo("0.00");

        ImportPreviewRow hstech = res.rows().get(12);
        assertThat(hstech.rawCode()).isEqualTo("513180");
        assertThat(hstech.assetGroup()).isEqualTo("overseas");
        assertThat(TonghuashunHoldingsParser.inferAssetGroup("ETF", "513180", "恒指科技"))
                .isEqualTo("overseas");
    }

    @Test
    void flagsLargePriceDeviationWarningWhenMatchingCodePriceDiffersFromScreenshot() {
        List<TonghuashunHoldingsParser.DictEntry> warehouse = List.of(
                new TonghuashunHoldingsParser.DictEntry("159707", "地产ETF华宝", "ETF", "SZ")
        );
        Map<String, MarketDataClient.EtfQuote> quotes = Map.of(
                "159707", quote("159707", "地产ETF华宝", "0.457")
        );
        PortfolioService service = buildService(warehouse, quotes);

        String csv = """
                证券代码,证券名称,股票余额,可用余额,成本价,参考市值
                ,地产ETF,1800,1800,1.071,1882.80
                """;
        ImportPreviewResponse res = service.previewImportText(csv, "SCREENSHOT_OCR");
        assertThat(res.rows()).hasSize(1);
        ImportPreviewRow row = res.rows().get(0);
        assertThat(row.status()).isEqualTo("WARNING");
        assertThat(row.screenshotPrice()).isEqualByComparingTo("1.0460");
        assertThat(row.matchedLivePrice()).isEqualByComparingTo("0.4570");
        assertThat(row.message()).contains("现价偏差过大").contains("疑似同名代码错配");
    }

    @Test
    void parsesMobileOcrUnsignedPositivePnlAndShortCashLabelAccurately() {
        List<TonghuashunHoldingsParser.DictEntry> warehouse = List.of(
                new TonghuashunHoldingsParser.DictEntry("159865", "养殖ETF国泰", "ETF", "SZ"),
                new TonghuashunHoldingsParser.DictEntry("512200", "房地产ETF南方", "ETF", "SH")
        );
        Map<String, MarketDataClient.EtfQuote> quotes = Map.of(
                "159865", quote("159865", "养殖ETF国泰", "0.532"),
                "512200", quote("512200", "房地产ETF南方", "1.046")
        );
        PortfolioService service = buildService(warehouse, quotes);

        // 模拟手机相册直接提取的纯文字：含顶部「可用 逆回购 542.87」及无 '+' 号的正盈亏「45.30」
        String mobileRawOcr = """
                总资产 36,769.77
                总盈亏 -1,529.95
                总市值 36,226.90
                可用 逆回购 542.87
                持仓/可用
                养殖ETF
                3,990.00
                45.30
                1.148%
                7500
                7500
                0.526
                0.532
                地产ETF
                1,882.80
                -45.10
                -2.339%
                1800
                1800
                1.071
                1.046
                """;

        ImportPreviewResponse res = service.previewImportText(mobileRawOcr, "THS_TEXT");
        assertThat(res.detectedCashBalance()).isEqualByComparingTo("542.87");
        assertThat(res.rows()).hasSize(2);

        ImportPreviewRow farming = res.rows().get(0);
        assertThat(farming.rawCode()).isEqualTo("159865");
        assertThat(farming.shares()).isEqualTo(7500L);
        assertThat(farming.avgCost()).isEqualByComparingTo("0.5260");
        assertThat(farming.screenshotPrice()).isEqualByComparingTo("0.5320");
        assertThat(farming.status()).isEqualTo("READY");

        ImportPreviewRow estate = res.rows().get(1);
        assertThat(estate.rawCode()).isEqualTo("512200");
        assertThat(estate.shares()).isEqualTo(1800L);
        assertThat(estate.avgCost()).isEqualByComparingTo("1.0710");
        assertThat(estate.screenshotPrice()).isEqualByComparingTo("1.0460");
        assertThat(estate.status()).isEqualTo("READY");
    }
}

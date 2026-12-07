package com.ai.daily.screener;

import com.ai.daily.config.MarketHttpClientConfig;
import com.ai.daily.service.EtfPriceHistoryService;
import com.ai.daily.service.MarketValuationHistoryService;
import com.ai.daily.warehouse.WarehouseRepository;
import com.ai.daily.warehouse.WarehouseRows;
import com.ai.daily.warehouse.WarehouseSchemaGuard;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class DataCoverageBackfillTest {

    private static final MediaType PLAIN_UTF8 = MediaType.parseMediaType("text/plain;charset=UTF-8");

    @Test
    void stockFinancialClientMergesMainBalanceAndIncomeWithAntiLookahead() {
        RestTemplate restTemplate = new MarketHttpClientConfig()
                .marketRestTemplate(Duration.ofSeconds(5), Duration.ofSeconds(10));
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);

        server.expect(requestTo(containsString("reportName=RPT_F10_FINANCE_MAINFINADATA")))
                .andRespond(withSuccess("""
                        {"success":true,"result":{"data":[
                          {"REPORT_DATE":"2026-09-30 00:00:00","NOTICE_DATE":"2026-10-28 00:00:00",
                           "TOTALOPERATEREVE":null,"OPERATE_INCOME_PK":12500000000,"OI_YOYRATIO_PK":12.5,
                           "PARENTNETPROFIT":2100000000,"PARENTNETPROFITTZ":16.2,"ROEJQ":14.8,
                           "XSMLL":35.4,"XSJLL":null,"NETCASH_OPERATE_PK":2600000000}
                        ]}}""", PLAIN_UTF8));
        server.expect(requestTo(containsString("reportName=RPT_F10_FINANCE_GBALANCE")))
                .andRespond(withSuccess("""
                        {"success":true,"result":{"data":[
                          {"REPORT_DATE":"2026-09-30 00:00:00","NOTICE_DATE":"2026-10-28 00:00:00",
                           "TOTAL_ASSETS":52000000000,"TOTAL_LIABILITIES":22000000000,
                           "TOTAL_PARENT_EQUITY":30000000000,"TOTAL_CURRENT_ASSETS":18000000000,
                           "TOTAL_CURRENT_LIAB":9000000000,"GOODWILL":1200000000,"ACCOUNTS_RECE":2500000000}
                        ]}}""", PLAIN_UTF8));
        server.expect(requestTo(containsString("reportName=RPT_DMSK_FN_INCOME")))
                .andRespond(withSuccess("""
                        {"success":true,"result":{"data":[
                          {"REPORT_DATE":"2026-09-30 00:00:00","NOTICE_DATE":"2026-10-29 00:00:00",
                           "FINANCE_EXPENSE":80000000,"TOTAL_PROFIT":2500000000}
                        ]}}""", PLAIN_UTF8));

        StockFinancialClient client = new StockFinancialClient(restTemplate);
        StockFinancialClient.Outcome outcome = client.fetchReports("600036");

        server.verify();
        assertThat(outcome.ok()).isTrue();
        assertThat(outcome.reports()).hasSize(1);
        WarehouseRows.FinancialReport r = outcome.reports().get(0);
        assertThat(r.reportDate()).isEqualTo(LocalDate.of(2026, 9, 30));
        assertThat(r.reportType()).isEqualTo("Q3");
        assertThat(r.availableFrom()).isEqualTo(LocalDate.of(2026, 10, 29));
        assertThat(r.revenue()).isEqualByComparingTo("12500000000");
        assertThat(r.revenueYoy()).isEqualByComparingTo("12.5");
        assertThat(r.currentAssets()).isEqualByComparingTo("18000000000");
        assertThat(r.currentLiabilities()).isEqualByComparingTo("9000000000");
        assertThat(r.goodwill()).isEqualByComparingTo("1200000000");
        assertThat(r.accountsReceivable()).isEqualByComparingTo("2500000000");
        assertThat(r.interestExpense()).isEqualByComparingTo("80000000");
        assertThat(r.ebit()).isEqualByComparingTo("2580000000");
        assertThat(r.netMargin()).isNotNull();
    }

    @Test
    void stockFinancialClientPropagatesRateLimitImmediatelyWithoutRetrying() {
        RestTemplate restTemplate = new MarketHttpClientConfig()
                .marketRestTemplate(Duration.ofSeconds(5), Duration.ofSeconds(10));
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        server.expect(requestTo(containsString("reportName=RPT_F10_FINANCE_MAINFINADATA")))
                .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));

        StockFinancialClient client = new StockFinancialClient(restTemplate);
        assertThatThrownBy(() -> client.fetchReports("600519"))
                .isInstanceOf(MarketDataException.MarketDataRateLimitedException.class);
        server.verify();
    }

    @Test
    void parseTencentQuotesExtractsStockPePbAndBj87ColsWhileKeepingEtfPePbNull() {
        String[] shFields = new String[88];
        for (int i = 0; i < shFields.length; i++) shFields[i] = "";
        shFields[1] = "贵州茅台";
        shFields[2] = "600519";
        shFields[3] = "1500.00";
        shFields[32] = "1.25";
        shFields[37] = "350000";
        shFields[38] = "0.28";
        shFields[39] = "22.40";
        shFields[45] = "18800.0";
        shFields[46] = "7.85";

        String[] bjFields = new String[87];
        for (int i = 0; i < bjFields.length; i++) bjFields[i] = "";
        bjFields[1] = "锦波生物";
        bjFields[2] = "920982";
        bjFields[3] = "210.50";
        bjFields[32] = "2.10";
        bjFields[37] = "12000";
        bjFields[38] = "1.95";
        bjFields[39] = "26.30";
        bjFields[45] = "242.0";
        bjFields[46] = "9.10";

        String[] etfFields = new String[88];
        for (int i = 0; i < etfFields.length; i++) etfFields[i] = "";
        etfFields[1] = "沪深300ETF";
        etfFields[2] = "510300";
        etfFields[3] = "4.100";
        etfFields[32] = "0.50";
        etfFields[37] = "500000";
        etfFields[38] = "1.40";
        etfFields[39] = "";
        etfFields[45] = "2900.0";
        etfFields[46] = "0.00";
        etfFields[77] = "0.12";
        etfFields[78] = "4.095";

        String body = "v_sh600519=\"" + String.join("~", shFields) + "\";"
                + "v_bj920982=\"" + String.join("~", bjFields) + "\";"
                + "v_sh510300=\"" + String.join("~", etfFields) + "\";";

        Map<String, MarketDataClient.EtfQuote> out = new LinkedHashMap<>();
        AltQuoteSource.parseTencentQuotes(body, out);

        MarketDataClient.EtfQuote sh = out.get("600519");
        assertThat(sh).isNotNull();
        assertThat(sh.peTtm()).isEqualByComparingTo("22.40");
        assertThat(sh.pb()).isEqualByComparingTo("7.85");
        assertThat(sh.turnoverRate()).isEqualByComparingTo("0.28");

        MarketDataClient.EtfQuote bj = out.get("920982");
        assertThat(bj).isNotNull();
        assertThat(bj.peTtm()).isEqualByComparingTo("26.30");
        assertThat(bj.pb()).isEqualByComparingTo("9.10");

        MarketDataClient.EtfQuote etf = out.get("510300");
        assertThat(etf).isNotNull();
        assertThat(etf.peTtm()).isNull();
        assertThat(etf.pb()).isNull();
        assertThat(etf.iopv()).isEqualByComparingTo("4.095");
    }

    @Test
    void etfResearchBackfillsMissingStockFinancialsAndValuationsAndStopsOnRateLimit() {
        WarehouseRepository repo = mock(WarehouseRepository.class);
        WarehouseSchemaGuard guard = mock(WarehouseSchemaGuard.class);
        when(guard.isReady()).thenReturn(true);
        StockFinancialClient finClient = mock(StockFinancialClient.class);
        StockValuationClient valClient = mock(StockValuationClient.class);
        ScreenerCache cache = new ScreenerCache(15, 20, 60, 10);

        LocalDate asOf = LocalDate.of(2026, 12, 7);
        WarehouseRows.FinancialReport r1 = new WarehouseRows.FinancialReport(
                "600519", LocalDate.of(2026, 9, 30), "Q3",
                LocalDate.of(2026, 10, 25), LocalDate.of(2026, 10, 25),
                new BigDecimal("1200"), new BigDecimal("15"),
                new BigDecimal("600"), new BigDecimal("16"),
                new BigDecimal("24"), new BigDecimal("91"), new BigDecimal("50"),
                new BigDecimal("650"), new BigDecimal("2800"), new BigDecimal("2200"),
                new BigDecimal("600"), new BigDecimal("2000"), new BigDecimal("500"),
                null, null, BigDecimal.ZERO, new BigDecimal("10"),
                StockFinancialClient.SOURCE_FINANCIAL, LocalDateTime.of(2026, 12, 7, 20, 0));
        when(finClient.fetchReports("600519")).thenReturn(new StockFinancialClient.Outcome(List.of(r1), null));
        when(valClient.fetchHistory("600519")).thenReturn(StockValuationClient.History.ok(
                "600519", "贵州茅台",
                List.of(new StockValuationClient.Point(LocalDate.of(2026, 12, 5),
                        new BigDecimal("21.5"), new BigDecimal("7.5"), new BigDecimal("1500"))),
                1));
        when(finClient.fetchReports("000333"))
                .thenThrow(new MarketDataException.MarketDataRateLimitedException("datacenter 429", null));

        when(repo.financialsAvailableAsOfBatch(anyList(), eq(asOf), any(LocalDate.class)))
                .thenReturn(List.of(r1));
        when(repo.valuationSeriesBatch(anyList(), eq(StockProspectRules.VALUATION_SOURCE), any(LocalDate.class)))
                .thenReturn(List.of(new WarehouseRows.ValuationPoint(
                        "STOCK:600519", LocalDate.of(2026, 12, 5),
                        new BigDecimal("21.5"), new BigDecimal("7.5"), null, null,
                        new BigDecimal("1500"), null, StockProspectRules.VALUATION_SOURCE,
                        LocalDateTime.of(2026, 12, 7, 20, 0))));

        StockRow s1 = new StockRow();
        s1.setCode("600519");
        s1.setName("贵州茅台");
        StockRow s2 = new StockRow();
        s2.setCode("000333");
        s2.setName("美的集团");
        StockRow s3 = new StockRow();
        s3.setCode("300750");
        s3.setName("宁德时代");

        EtfResearch research = new EtfResearch(repo, guard, finClient, valClient, cache);
        Map<String, EtfResearch.StockWarehouseData> refreshed = research.backfillMissingStockData(
                List.of(s1, s2, s3), Map.of(), List.of("600519", "000333", "300750"), asOf, 5);

        verify(repo).upsertFinancials(List.of(r1));
        verify(repo).upsertValuations(anyList());
        assertThat(cache.inCooldown(MarketDataClient.PROVIDER_EASTMONEY_DATACENTER)).isTrue();
        assertThat(cache.inCooldown(MarketDataClient.PROVIDER_EASTMONEY)).isFalse();
        // 000333 触发限流后立即停止，不再继续请求 300750
        verify(finClient, never()).fetchReports("300750");
        assertThat(refreshed).containsKey("600519");
    }

    @Test
    void stockScreenerFallsBackToTencentForShortlistedStockKlinesWhenEastmoneyKlineCools() {
        MarketDataClient client = mock(MarketDataClient.class);
        MarketValuationHistoryService valuationService = mock(MarketValuationHistoryService.class);
        EtfPriceHistoryService priceService = mock(EtfPriceHistoryService.class);
        AltQuoteSource alt = mock(AltQuoteSource.class);
        ScreenerPrefetchService prefetch = mock(ScreenerPrefetchService.class);
        EtfResearch research = mock(EtfResearch.class);
        IndexFundPool pool = new IndexFundPool(new ClassPathResource("screener/index-pool.json"));

        List<StockRow> rows = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            StockRow r = new StockRow();
            r.setCode(String.format("6006%02d", i));
            r.setName("样本股" + i);
            r.setMarket(1);
            r.setIndustry("制造" + i);
            r.setPrice(new BigDecimal("15.0"));
            r.setAmount(new BigDecimal("300000000"));
            r.setTurnoverRate(new BigDecimal("1.8"));
            r.setTotalMarketCap(new BigDecimal("45000000000"));
            r.setFloatMarketCap(new BigDecimal("38000000000"));
            r.setPb(new BigDecimal("1.6"));
            r.setPeTtm(new BigDecimal(8 + i));
            r.setRoe(new BigDecimal("14"));
            r.setRevenueGrowth(new BigDecimal("9"));
            r.setProfitGrowth(new BigDecimal("11"));
            r.setGrossMargin(new BigDecimal("28"));
            r.setDebtRatio(new BigDecimal("42"));
            r.setDividendYield(new BigDecimal("3.0"));
            r.setListDate(LocalDate.of(2012, 1, 1));
            rows.add(r);
        }
        when(client.fetchUniverse()).thenReturn(new MarketDataClient.UniverseSnapshot(
                rows, rows.size(), 0, LocalDate.of(2026, 12, 5), new BigDecimal("38000000000")));
        when(client.klineLimit()).thenReturn(250);

        List<PricePositionCalculator.Bar> txBars = new ArrayList<>();
        LocalDate start = LocalDate.of(2025, 11, 1);
        for (int i = 0; i < 250; i++) {
            txBars.add(new PricePositionCalculator.Bar(start.plusDays(i), BigDecimal.valueOf(20.0 - i * 0.02)));
        }
        when(alt.fetchTencentKlineBySymbol(anyString(), any(), anyInt()))
                .thenReturn(MarketDataClient.KlineOutcome.ok(txBars, AltQuoteSource.PROVIDER_TENCENT));

        ScreenerCache cache = new ScreenerCache(15, 20, 60, 10);
        // 仅东财日线子域处于冷却，不影响 push2/datacenter 取全市场清单，且短名单个股日线平滑走腾讯兜底
        cache.enterCooldown(MarketDataClient.PROVIDER_EASTMONEY_KLINE);

        StockScreenerService svc = new StockScreenerService(
                client, cache, valuationService, priceService, pool, alt, prefetch, true, 3, 10, research);
        ScreenerParams params = new ScreenerParams();
        params.setMode("stock_only");
        params.setBucket("steady");
        params.setPerBucket(3);

        ScreenerResultDTO result = svc.scan(params);

        verify(client, never()).fetchKline(anyString());
        assertThat(result.steadyStocks()).isNotEmpty();
        assertThat(result.steadyStocks())
                .allSatisfy(s -> assertThat(s.position().isAvailable()).isTrue());
        assertThat(result.summary().notes())
                .anyMatch(n -> n.contains("日线来自腾讯兜底源"));
    }

    @Test
    void poolDataWarmupRunnerParsesCsindexTop10AndFundJjccHoldings() {
        LocalDateTime stamp = LocalDateTime.of(2026, 12, 7, 21, 0);
        Map<String, Object> csiBody = Map.of(
                "code", "200",
                "success", true,
                "data", Map.of(
                        "updateDate", "2026-12-05",
                        "top10Sum", 52.4,
                        "weightList", List.of(
                                Map.of("securityCode", "688981", "securityName", "中芯国际", "weight", 11.25),
                                Map.of("securityCode", "688256", "securityName", "寒武纪", "weight", 8.40)
                        )
                )
        );
        PoolDataWarmupRunner.ParsedTop10 csi = PoolDataWarmupRunner.parseCsindexTop10(
                "CSIH30184", "半导体", csiBody, stamp);
        assertThat(csi.constituents()).hasSize(2);
        assertThat(csi.constituents().get(0).stockCode()).isEqualTo("688981");
        assertThat(csi.constituents().get(0).weight()).isEqualByComparingTo("11.25");
        assertThat(csi.profile()).isNotNull();
        assertThat(csi.profile().top10Weight()).isEqualByComparingTo("52.4");

        String jjccHtml = """
                var apidata={ content:"<div class='box'><label class='right'>截止至：<font class='px12'>2026-09-30</font></label>
                <table class='w782 comm tzxq'><thead><tr><th>序号</th><th>股票代码</th><th>股票名称</th><th>最新价</th><th>占净值比例</th></tr></thead>
                <tbody>
                <tr><td>1</td><td><a href='#'>300750</a></td><td>宁德时代</td><td>248.5</td><td>13.85%</td></tr>
                <tr><td>2</td><td><a href='#'>300059</a></td><td>东方财富</td><td>24.1</td><td>7.62%</td></tr>
                <tr><td>3</td><td><a href='#'>00700</a></td><td>腾讯控股</td><td>410.0</td><td>4.10%</td></tr>
                </tbody></table></div>"};
                """;
        PoolDataWarmupRunner.ParsedTop10 jjcc = PoolDataWarmupRunner.parseFundJjccHtml(
                "SZ399006", "创业板", jjccHtml, stamp);
        // 自动过滤 5 位港股代码，仅保留 6 位 A 股持仓
        assertThat(jjcc.constituents()).hasSize(2);
        assertThat(jjcc.constituents().get(0).stockCode()).isEqualTo("300750");
        assertThat(jjcc.constituents().get(0).weight()).isEqualByComparingTo("13.85");
        assertThat(jjcc.profile()).isNotNull();
        assertThat(jjcc.profile().top10Weight()).isEqualByComparingTo("21.47");
    }
}

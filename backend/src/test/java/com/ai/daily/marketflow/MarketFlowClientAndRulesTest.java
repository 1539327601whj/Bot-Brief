package com.ai.daily.marketflow;

import com.ai.daily.marketflow.MarketFlowClient.DailyMarginBar;
import com.ai.daily.marketflow.MarketFlowClient.DailySouthboundBar;
import com.ai.daily.marketflow.MarketFlowClient.DailyTurnoverBar;
import com.ai.daily.marketflow.MarketFlowClient.ExchangeEtfShareRow;
import com.ai.daily.warehouse.WarehouseRows;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

class MarketFlowClientAndRulesTest {

    private static final List<String> BANNED_WORDS = List.of(
            "买入", "卖出", "加仓", "减仓", "建议持仓", "目标价", "必涨"
    );

    @Test
    void parsesSohuTurnoverWithShSzSumAndSeparateBj() {
        String json = """
                [
                  {"status":0,"code":"zs_000001","hq":[
                    ["2026-12-15","3615.52","3627.56","-5.02","-0.14%","3615.52","3642.43","442483328","64950652.00","-"]
                  ]},
                  {"status":0,"code":"zs_399001","hq":[
                    ["2026-12-15","10690.60","10771.87","22.99","0.21%","10637.37","10816.48","504930720","70203936.00","-"]
                  ]},
                  {"status":0,"code":"zs_899050","hq":[
                    ["2026-12-15","817.73","824.55","3.92","0.48%","808.84","828.14","5084712","909481.69","-"]
                  ]}
                ]
                """;
        List<DailyTurnoverBar> bars = MarketFlowClient.parseSohuTurnoverHistory(json);
        assertThat(bars).hasSize(1);
        DailyTurnoverBar b = bars.get(0);
        assertThat(b.tradeDate()).isEqualTo(LocalDate.of(2026, 12, 15));
        assertThat(b.shAmount()).isEqualByComparingTo("649506520000");
        assertThat(b.szAmount()).isEqualByComparingTo("702039360000");
        assertThat(b.totalAmount()).isEqualByComparingTo("1351545880000");
        assertThat(b.bjAmount()).isEqualByComparingTo("9094816900");
        assertThat(b.totalVolume()).isEqualByComparingTo("947414048");
        assertThat(b.shClose()).isEqualByComparingTo("3627.56");
        assertThat(b.shPctChange()).isEqualByComparingTo("-0.14");
    }

    @Test
    void parsesMarginAndSouthboundWithExactUnitConversion() {
        String marginJson = """
                {
                  "success": true,
                  "result": {
                    "data": [
                      {
                        "DIM_DATE": "2026-12-14 00:00:00",
                        "RZYE": 2201322988732,
                        "RZMRE": 135888608556,
                        "RZCHE": 131541644275,
                        "RZJME": 4346964281,
                        "RQYE": 29980343866,
                        "RZRQYE": 2231303332598
                      }
                    ]
                  }
                }
                """;
        List<DailyMarginBar> margin = MarketFlowClient.parseMarginHistory(marginJson);
        assertThat(margin).hasSize(1);
        assertThat(margin.get(0).tradeDate()).isEqualTo(LocalDate.of(2026, 12, 14));
        assertThat(margin.get(0).marginBalance()).isEqualByComparingTo("2231303332598");
        assertThat(margin.get(0).netBuy()).isEqualByComparingTo("4346964281");

        String southJson = """
                {
                  "success": true,
                  "result": {
                    "data": [
                      {"MUTUAL_TYPE":"002","TRADE_DATE":"2026-12-15 00:00:00","NET_DEAL_AMT":7313.23,"BUY_AMT":27015.09,"SELL_AMT":19701.86,"DEAL_AMT":46716.95},
                      {"MUTUAL_TYPE":"004","TRADE_DATE":"2026-12-15 00:00:00","NET_DEAL_AMT":2963.97,"BUY_AMT":13285.14,"SELL_AMT":10321.17,"DEAL_AMT":23606.31}
                    ]
                  }
                }
                """;
        List<DailySouthboundBar> south = MarketFlowClient.parseSouthboundHistory(southJson);
        assertThat(south).hasSize(1);
        DailySouthboundBar sb = south.get(0);
        assertThat(sb.tradeDate()).isEqualTo(LocalDate.of(2026, 12, 15));
        assertThat(sb.shNetHkd()).isEqualByComparingTo("7313230000");
        assertThat(sb.szNetHkd()).isEqualByComparingTo("2963970000");
        assertThat(sb.totalNetHkd()).isEqualByComparingTo("10277200000");
        assertThat(sb.totalDealHkd()).isEqualByComparingTo("70323260000");
    }

    @Test
    void parsesSseJsonAndSzseMetadataWithXlsx() throws Exception {
        String sseJson = """
                {
                  "result": [
                    {"STAT_DATE":"2026-12-14","SEC_CODE":"510300","SEC_NAME":"300ETF","TOT_VOL":"5981088.77"}
                  ]
                }
                """;
        List<ExchangeEtfShareRow> sse = MarketFlowClient.parseSseEtfShares(sseJson);
        assertThat(sse).hasSize(1);
        assertThat(sse.get(0).etfCode()).isEqualTo("510300");
        assertThat(sse.get(0).exchange()).isEqualTo("SSE");
        assertThat(sse.get(0).tradeDate()).isEqualTo(LocalDate.of(2026, 12, 14));
        assertThat(sse.get(0).totalUnits()).isEqualByComparingTo("59810887700");

        String szseMeta = """
                [{"metadata":{"cols":{"dqgm":"当前规模<br>（万份）<br>（2026-12-14）"}}}]
                """;
        LocalDate asOf = MarketFlowClient.parseSzseDisclosureDate(szseMeta);
        assertThat(asOf).isEqualTo(LocalDate.of(2026, 12, 14));

        byte[] xlsx = buildSampleSzseXlsx();
        List<ExchangeEtfShareRow> szse = MarketFlowClient.parseSzseEtfXlsx(xlsx, asOf);
        assertThat(szse).hasSize(1);
        assertThat(szse.get(0).etfCode()).isEqualTo("159915");
        assertThat(szse.get(0).etfName()).isEqualTo("创业板ETF易方达");
        assertThat(szse.get(0).totalUnits()).isEqualByComparingTo("62747454936");
    }

    @Test
    void evaluatesTurnoverTemperatureSectorCrowdingStreaksAndNoBannedWords() {
        List<BigDecimal> hist = new ArrayList<>();
        for (int i = 1; i <= 40; i++) {
            hist.add(BigDecimal.valueOf(i * 100L));
        }
        assertThat(MarketFlowRules.percentileRank(hist, BigDecimal.valueOf(3800), 30))
                .isEqualByComparingTo("95.0");
        assertThat(MarketFlowRules.evaluateTurnoverTemperature(new BigDecimal("95.0"), new BigDecimal("1.4")).code())
                .isEqualTo("OVERHEATED");
        assertThat(MarketFlowRules.evaluateTurnoverTemperature(new BigDecimal("10.0"), new BigDecimal("0.7")).code())
                .isEqualTo("ICE_COLD");
        assertThat(MarketFlowRules.evaluateSectorCrowding(
                new BigDecimal("92.0"), new BigDecimal("8.5"), new BigDecimal("6.0"), 30).code())
                .isEqualTo("EXTREME_HOT");
        assertThat(MarketFlowRules.evaluateSectorCrowding(
                null, new BigDecimal("8.5"), new BigDecimal("6.0"), 3).code())
                .isEqualTo("BUILDING");

        assertThat(MarketFlowRules.computeFlowStreak(List.of(
                new BigDecimal("-10"), new BigDecimal("5"), new BigDecimal("8"), new BigDecimal("12"))))
                .isEqualTo(3);
        assertThat(MarketFlowRules.computeFlowStreak(List.of(
                new BigDecimal("10"), new BigDecimal("-3"), new BigDecimal("-6"))))
                .isEqualTo(-2);

        // 大规模 ETF 1拆2 份额跳增 100% 应被识别为疑似拆分并跳过估算净申赎
        assertThat(MarketFlowService.isSuspectedSplit(
                new BigDecimal("1000000000"), new BigDecimal("1000000000"))).isTrue();
        assertThat(MarketFlowService.isSuspectedSplit(
                new BigDecimal("1000000000"), new BigDecimal("50000000"))).isFalse();

        String allLabels = MarketFlowRules.DISCLAIMER
                + MarketFlowRules.evaluateTurnoverTemperature(new BigDecimal("10"), null).label()
                + MarketFlowRules.evaluateTurnoverTemperature(new BigDecimal("50"), null).label()
                + MarketFlowRules.evaluateTurnoverTemperature(new BigDecimal("95"), null).label()
                + MarketFlowRules.evaluateSectorCrowding(new BigDecimal("95"), null, null, 30).label()
                + MarketFlowRules.evaluateSectorCrowding(new BigDecimal("10"), null, null, 30).label();
        for (String banned : BANNED_WORDS) {
            assertThat(allLabels).doesNotContain(banned);
        }
    }

    @Test
    void parsesSzseDailyScaleHistoryXlsxBothUnitsAndEastmoneyStockMoneyFlow() throws Exception {
        // 1) 深交所 scsj_fund_jjgm 历史逐日 XLSX（份口径，精确到个位份）
        byte[] exactXlsx = buildSampleSzseHistoryXlsx("基金规模(份)", "63,699,454,936", "63,100,000,000");
        List<ExchangeEtfShareRow> exactRows = MarketFlowClient.parseSzseDailyScaleXlsx(exactXlsx);
        assertThat(exactRows).hasSize(2);
        assertThat(exactRows.get(0).etfCode()).isEqualTo("159915");
        assertThat(exactRows.get(0).exchange()).isEqualTo("SZSE");
        assertThat(exactRows.get(0).tradeDate()).isEqualTo(LocalDate.of(2026, 12, 23));
        assertThat(exactRows.get(0).totalUnits()).isEqualByComparingTo("63699454936");
        assertThat(exactRows.get(1).tradeDate()).isEqualTo(LocalDate.of(2026, 12, 22));
        assertThat(exactRows.get(1).totalUnits()).isEqualByComparingTo("63100000000");

        // 2) 若深交所某版导出列头为「基金规模(万份)」，自动乘 10000 统一回份口径
        byte[] wanXlsx = buildSampleSzseHistoryXlsx("基金规模(万份)", "6,369,945.49", "6,310,000.00");
        List<ExchangeEtfShareRow> wanRows = MarketFlowClient.parseSzseDailyScaleXlsx(wanXlsx);
        assertThat(wanRows).hasSize(2);
        assertThat(wanRows.get(0).totalUnits()).isEqualByComparingTo("63699454900");

        // 3) 东财个股日频主力资金流 JSON（push2his fflow/daykline）
        String emJson = """
                {
                  "rc": 0,
                  "data": {
                    "code": "600519",
                    "name": "贵州茅台",
                    "klines": [
                      "2026-12-22,125000000.0,-85000000.0,-40000000.0,35000000.0,90000000.0,3.12",
                      "2026-12-23,-45600000.0,30000000.0,15600000.0,-15600000.0,-30000000.0,-1.08"
                    ]
                  }
                }
                """;
        List<WarehouseRows.MoneyFlow> flows = MarketFlowClient.parseEastmoneyStockMoneyFlow(
                "600519", emJson, LocalDateTime.of(2026, 12, 24, 15, 30));
        assertThat(flows).hasSize(2);
        assertThat(flows.get(0).stockCode()).isEqualTo("600519");
        assertThat(flows.get(0).tradeDate()).isEqualTo(LocalDate.of(2026, 12, 22));
        assertThat(flows.get(0).mainNet()).isEqualByComparingTo("125000000.0");
        assertThat(flows.get(0).smallNet()).isEqualByComparingTo("-85000000.0");
        assertThat(flows.get(0).mediumNet()).isEqualByComparingTo("-40000000.0");
        assertThat(flows.get(0).largeNet()).isEqualByComparingTo("35000000.0");
        assertThat(flows.get(0).superNet()).isEqualByComparingTo("90000000.0");
        assertThat(flows.get(0).mainRatio()).isEqualByComparingTo("3.12");
        assertThat(flows.get(1).mainNet()).isEqualByComparingTo("-45600000.0");
        assertThat(flows.get(1).source()).isEqualTo(MarketFlowClient.SOURCE_EM_MONEYFLOW);
    }

    private static byte[] buildSampleSzseHistoryXlsx(String unitHeader, String unitsDay1, String unitsDay2)
            throws Exception {
        String shared = """
                <?xml version="1.0" encoding="UTF-8"?>
                <sst xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" count="12" uniqueCount="12">
                  <si><t>交易日期</t></si>
                  <si><t>基金代码</t></si>
                  <si><t>基金简称</t></si>
                  <si><t>%s</t></si>
                  <si><t>2026-12-23</t></si>
                  <si><t>159915</t></si>
                  <si><t>创业板ETF易方达</t></si>
                  <si><t>%s</t></si>
                  <si><t>2026-12-22</t></si>
                  <si><t>159915</t></si>
                  <si><t>创业板ETF易方达</t></si>
                  <si><t>%s</t></si>
                </sst>
                """.formatted(unitHeader, unitsDay1, unitsDay2);
        String sheet = """
                <?xml version="1.0" encoding="UTF-8"?>
                <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
                  <sheetData>
                    <row r="1">
                      <c r="A1" t="s"><v>0</v></c>
                      <c r="B1" t="s"><v>1</v></c>
                      <c r="C1" t="s"><v>2</v></c>
                      <c r="D1" t="s"><v>3</v></c>
                    </row>
                    <row r="2">
                      <c r="A2" t="s"><v>4</v></c>
                      <c r="B2" t="s"><v>5</v></c>
                      <c r="C2" t="s"><v>6</v></c>
                      <c r="D2" t="s"><v>7</v></c>
                    </row>
                    <row r="3">
                      <c r="A3" t="s"><v>8</v></c>
                      <c r="B3" t="s"><v>9</v></c>
                      <c r="C3" t="s"><v>10</v></c>
                      <c r="D3" t="s"><v>11</v></c>
                    </row>
                  </sheetData>
                </worksheet>
                """;
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(bos)) {
            zos.putNextEntry(new ZipEntry("xl/sharedStrings.xml"));
            zos.write(shared.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("xl/worksheets/sheet1.xml"));
            zos.write(sheet.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        return bos.toByteArray();
    }

    private static byte[] buildSampleSzseXlsx() throws Exception {
        String shared = """
                <?xml version="1.0" encoding="UTF-8"?>
                <sst xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" count="8" uniqueCount="8">
                  <si><t>证券代码</t></si>
                  <si><t>证券简称</t></si>
                  <si><t>拟合指数</t></si>
                  <si><t>当前规模(份)</t></si>
                  <si><t>159915</t></si>
                  <si><t>创业板ETF易方达</t></si>
                  <si><t>399006 创业板指</t></si>
                  <si><t>62,747,454,936</t></si>
                </sst>
                """;
        String sheet = """
                <?xml version="1.0" encoding="UTF-8"?>
                <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
                  <sheetData>
                    <row r="1">
                      <c r="A1" t="s"><v>0</v></c>
                      <c r="B1" t="s"><v>1</v></c>
                      <c r="C1" t="s"><v>2</v></c>
                      <c r="D1" t="s"><v>3</v></c>
                    </row>
                    <row r="2">
                      <c r="A2" t="s"><v>4</v></c>
                      <c r="B2" t="s"><v>5</v></c>
                      <c r="C2" t="s"><v>6</v></c>
                      <c r="D2" t="s"><v>7</v></c>
                    </row>
                  </sheetData>
                </worksheet>
                """;
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(bos)) {
            zos.putNextEntry(new ZipEntry("xl/sharedStrings.xml"));
            zos.write(shared.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("xl/worksheets/sheet1.xml"));
            zos.write(sheet.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        return bos.toByteArray();
    }
}

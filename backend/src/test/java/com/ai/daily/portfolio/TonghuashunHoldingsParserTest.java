package com.ai.daily.portfolio;

import com.ai.daily.portfolio.PortfolioDTO.ImportPreviewResponse;
import com.ai.daily.portfolio.PortfolioDTO.ImportPreviewRow;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 同花顺多格式导入解析器单元测试：覆盖 GBK 制表符 .xls、HTML 表格 .xls、标准 .xlsx 与无代码手机截图 OCR 文字。
 */
class TonghuashunHoldingsParserTest {

    private static final TonghuashunHoldingsParser.NameLookup MOCK_LOOKUP = new TonghuashunHoldingsParser.NameLookup() {
        private final Map<String, TonghuashunHoldingsParser.DictEntry> byName = Map.of(
                "沪深300ETF", new TonghuashunHoldingsParser.DictEntry("510300", "沪深300ETF", "ETF", "SH"),
                "红利ETF", new TonghuashunHoldingsParser.DictEntry("510880", "红利ETF", "ETF", "SH"),
                "贵州茅台", new TonghuashunHoldingsParser.DictEntry("600519", "贵州茅台", "STOCK", "SH")
        );

        @Override
        public Optional<TonghuashunHoldingsParser.DictEntry> findByCode(String rawCode) {
            return byName.values().stream().filter(e -> e.rawCode().equals(rawCode)).findFirst();
        }

        @Override
        public Optional<TonghuashunHoldingsParser.DictEntry> findByName(String rawName) {
            if (rawName == null) return Optional.empty();
            return Optional.ofNullable(byName.get(rawName.trim()));
        }
    };

    @Test
    void parsesGbkTonghuashunTabXlsWithExcelQuotedCodesAndZeroShareSkip() {
        String gbkContent = "资金余额: 18,500.50  可用金额: 18,500.50\n"
                + "证券代码\t证券名称\t股票余额\t可用余额\t成本价\t市价\t市值\n"
                + "=\"000001\"\t平安银行\t1000\t1000\t10.850\t11.20\t11200.00\n"
                + "'510300\t沪深300ETF\t10000\t10000\t3.850\t4.120\t41200.00\n"
                + "600036\t招商银行\t0\t0\t35.00\t36.00\t0.00\n";
        byte[] bytes = gbkContent.getBytes(Charset.forName("GB18030"));

        ImportPreviewResponse res = TonghuashunHoldingsParser.parseFile(bytes, "20261212持仓.xls", null, MOCK_LOOKUP);

        assertThat(res.detectedCashBalance()).isEqualByComparingTo("18500.50");
        assertThat(res.skippedZeroCount()).isEqualTo(1);
        assertThat(res.readyCount()).isEqualTo(2);
        assertThat(res.errorCount()).isEqualTo(0);
        assertThat(res.rows()).hasSize(2);

        ImportPreviewRow pingan = res.rows().get(0);
        assertThat(pingan.rawCode()).isEqualTo("000001");
        assertThat(pingan.assetType()).isEqualTo("STOCK");
        assertThat(pingan.shares()).isEqualTo(1000L);
        assertThat(pingan.avgCost()).isEqualByComparingTo("10.8500");

        ImportPreviewRow etf = res.rows().get(1);
        assertThat(etf.rawCode()).isEqualTo("510300");
        assertThat(etf.assetType()).isEqualTo("ETF");
        assertThat(etf.assetGroup()).isEqualTo("csi300");
    }

    @Test
    void parsesHtmlTableDisguisedAsXls() {
        String html = "<html><body><table>"
                + "<tr><th>证券代码</th><th>证券名称</th><th>当前持仓</th><th>参考成本价</th><th>参考市值</th></tr>"
                + "<tr><td>510880</td><td>红利ETF</td><td>8,000</td><td>2.950</td><td>25,600.00</td></tr>"
                + "</table></body></html>";

        ImportPreviewResponse res = TonghuashunHoldingsParser.parseFile(
                html.getBytes(StandardCharsets.UTF_8), "galaxy-holdings.xls", null, MOCK_LOOKUP);

        assertThat(res.detectedFormat()).contains("HTML");
        assertThat(res.rows()).hasSize(1);
        assertThat(res.rows().get(0).rawCode()).isEqualTo("510880");
        assertThat(res.rows().get(0).shares()).isEqualTo(8000L);
        assertThat(res.rows().get(0).assetGroup()).isEqualTo("dividend");
    }

    @Test
    void parsesStandardXlsxWorkbookWithoutExternalPoiDependency() throws Exception {
        byte[] xlsx = buildMinimalXlsx();
        ImportPreviewResponse res = TonghuashunHoldingsParser.parseFile(xlsx, "ths.xlsx", null, MOCK_LOOKUP);

        assertThat(res.detectedFormat()).contains(".xlsx");
        assertThat(res.rows()).hasSize(1);
        assertThat(res.rows().get(0).rawCode()).isEqualTo("600519");
        assertThat(res.rows().get(0).name()).isEqualTo("贵州茅台");
        assertThat(res.rows().get(0).shares()).isEqualTo(100L);
        assertThat(res.rows().get(0).avgCost()).isEqualByComparingTo("1480.0000");
    }

    @Test
    void parsesMobileTonghuashunOcrTextWithoutSixDigitCodesByNameLookup() {
        String mobileOcr = """
                可用资金 12345.67
                沪深300ETF
                45200.00
                +3210.50
                +7.64%
                10000
                10000
                4.199
                4.520
                贵州茅台
                156000.00
                +8000.00
                +5.41%
                100
                100
                1480.00
                1560.00
                """;

        ImportPreviewResponse res = TonghuashunHoldingsParser.parseText(
                mobileOcr, "THS_TEXT", null, null, MOCK_LOOKUP);

        assertThat(res.detectedCashBalance()).isEqualByComparingTo("12345.67");
        assertThat(res.rows()).hasSize(2);

        ImportPreviewRow first = res.rows().get(0);
        assertThat(first.rawCode()).isEqualTo("510300");
        assertThat(first.nameResolvedByDict()).isTrue();
        assertThat(first.shares()).isEqualTo(10000L);
        assertThat(first.avgCost()).isEqualByComparingTo("4.1990");
        assertThat(first.brokerMarketValue()).isEqualByComparingTo("45200.00");

        ImportPreviewRow second = res.rows().get(1);
        assertThat(second.rawCode()).isEqualTo("600519");
        assertThat(second.shares()).isEqualTo(100L);
        assertThat(second.avgCost()).isEqualByComparingTo("1480.0000");
    }

    @Test
    void handlesIntegerThousandsAndDoesNotMistakeRoundLotSharesForCode() {
        String text = """
                沪深300ETF 10,000 10,000 4.199 45,200.00
                红利ETF 100000 3.020 320,000.00
                """;
        ImportPreviewResponse res = TonghuashunHoldingsParser.parseText(
                text, "THS_TEXT", null, null, MOCK_LOOKUP);
        assertThat(res.rows()).hasSize(2);
        assertThat(res.rows().get(0).rawCode()).isEqualTo("510300");
        assertThat(res.rows().get(0).shares()).isEqualTo(10000L);
        assertThat(res.rows().get(1).rawCode()).isEqualTo("510880");
        assertThat(res.rows().get(1).shares()).isEqualTo(100000L);
    }

    private static byte[] buildMinimalXlsx() throws Exception {
        String sharedStrings = """
                <?xml version="1.0" encoding="UTF-8"?>
                <sst xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" count="6" uniqueCount="6">
                  <si><t>证券代码</t></si>
                  <si><t>证券名称</t></si>
                  <si><t>股票余额</t></si>
                  <si><t>成本价</t></si>
                  <si><t>600519</t></si>
                  <si><t>贵州茅台</t></si>
                </sst>
                """;
        String sheet1 = """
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
                      <c r="C2"><v>100</v></c>
                      <c r="D2"><v>1480.00</v></c>
                    </row>
                  </sheetData>
                </worksheet>
                """;
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            zos.putNextEntry(new ZipEntry("xl/sharedStrings.xml"));
            zos.write(sharedStrings.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("xl/worksheets/sheet1.xml"));
            zos.write(sheet1.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        return baos.toByteArray();
    }
}

package com.ai.daily.screener;

import com.ai.daily.screener.GlobalBenchmarkKlineDTO.PeHorizonWindow;
import com.ai.daily.screener.ValuationAnchorRules.Anchor;
import com.ai.daily.screener.ValuationAnchorRules.CrossSignal;
import com.ai.daily.warehouse.InstrumentCode;
import com.ai.daily.warehouse.WarehouseRows;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 行业估值主锚分类、PE×PB×ROE 交叉检验与蛋卷 PB/ROE 解析纯函数单测。
 */
class ValuationAnchorRulesTest {

    @Test
    void classifiesEveryCatalogEtfIntoExpectedValuationAnchor() {
        // 金融重资产与强周期 -> PB_ROE
        assertCatalogAnchor("512880", ValuationAnchorRules.ANCHOR_PB_ROE); // 证券ETF国泰
        assertCatalogAnchor("512000", ValuationAnchorRules.ANCHOR_PB_ROE); // 券商ETF华宝
        assertCatalogAnchor("512800", ValuationAnchorRules.ANCHOR_PB_ROE); // 银行ETF华宝
        assertCatalogAnchor("512070", ValuationAnchorRules.ANCHOR_PB_ROE); // 证券保险ETF
        assertCatalogAnchor("512400", ValuationAnchorRules.ANCHOR_PB_ROE); // 有色金属ETF
        assertCatalogAnchor("517520", ValuationAnchorRules.ANCHOR_PB_ROE); // 黄金股ETF（权益矿企，非黄金现货！）
        assertCatalogAnchor("159870", ValuationAnchorRules.ANCHOR_PB_ROE); // 化工ETF
        assertCatalogAnchor("515220", ValuationAnchorRules.ANCHOR_PB_ROE); // 煤炭ETF
        assertCatalogAnchor("512200", ValuationAnchorRules.ANCHOR_PB_ROE); // 房地产ETF
        assertCatalogAnchor("159865", ValuationAnchorRules.ANCHOR_PB_ROE); // 养殖ETF
        assertCatalogAnchor("515790", ValuationAnchorRules.ANCHOR_PB_ROE); // 光伏ETF
        assertCatalogAnchor("159755", ValuationAnchorRules.ANCHOR_PB_ROE); // 电池ETF

        // 轻资产科技/高研发成长 -> PE_GROWTH（含金融科技不被金融误伤）
        assertCatalogAnchor("159851", ValuationAnchorRules.ANCHOR_PE_GROWTH); // 金融科技ETF
        assertCatalogAnchor("512480", ValuationAnchorRules.ANCHOR_PE_GROWTH); // 半导体ETF
        assertCatalogAnchor("159819", ValuationAnchorRules.ANCHOR_PE_GROWTH); // 人工智能ETF
        assertCatalogAnchor("159852", ValuationAnchorRules.ANCHOR_PE_GROWTH); // 软件ETF
        assertCatalogAnchor("588000", ValuationAnchorRules.ANCHOR_PE_GROWTH); // 科创50ETF
        assertCatalogAnchor("159915", ValuationAnchorRules.ANCHOR_PE_GROWTH); // 创业板ETF
        assertCatalogAnchor("513100", ValuationAnchorRules.ANCHOR_PE_GROWTH); // 纳指ETF
        assertCatalogAnchor("513180", ValuationAnchorRules.ANCHOR_PE_GROWTH); // 恒生科技ETF
        assertCatalogAnchor("513050", ValuationAnchorRules.ANCHOR_PE_GROWTH); // 中概互联网ETF
        assertCatalogAnchor("159992", ValuationAnchorRules.ANCHOR_PE_GROWTH); // 创新药ETF

        // 核心宽基/消费/红利/稳健制造 -> PE_ROE
        assertCatalogAnchor("510300", ValuationAnchorRules.ANCHOR_PE_ROE); // 沪深300ETF
        assertCatalogAnchor("510500", ValuationAnchorRules.ANCHOR_PE_ROE); // 中证500ETF
        assertCatalogAnchor("159928", ValuationAnchorRules.ANCHOR_PE_ROE); // 消费ETF
        assertCatalogAnchor("512690", ValuationAnchorRules.ANCHOR_PE_ROE); // 酒ETF
        assertCatalogAnchor("512890", ValuationAnchorRules.ANCHOR_PE_ROE); // 红利低波ETF
        assertCatalogAnchor("513500", ValuationAnchorRules.ANCHOR_PE_ROE); // 标普500ETF
        assertCatalogAnchor("159883", ValuationAnchorRules.ANCHOR_PE_ROE); // 医疗器械ETF
        assertCatalogAnchor("560080", ValuationAnchorRules.ANCHOR_PE_ROE); // 中药ETF

        // 非权益商品与债券 -> NON_EQUITY
        assertCatalogAnchor("518880", ValuationAnchorRules.ANCHOR_NON_EQUITY); // 黄金ETF
        assertCatalogAnchor("511360", ValuationAnchorRules.ANCHOR_NON_EQUITY); // 短融ETF
        assertCatalogAnchor("511090", ValuationAnchorRules.ANCHOR_NON_EQUITY); // 30年国债ETF
        assertCatalogAnchor("511380", ValuationAnchorRules.ANCHOR_NON_EQUITY); // 可转债ETF
        assertCatalogAnchor("159985", ValuationAnchorRules.ANCHOR_NON_EQUITY); // 豆粕ETF
    }

    @Test
    void classifiesStocksByIndustryAndGlobalSymbolsAccurately() {
        WarehouseRows.Instrument bank = new WarehouseRows.Instrument(
                "STOCK:600036", "STOCK", "SH", "600036", "招商银行", null,
                "银行", null, null, null, "ACTIVE", "eastmoney", LocalDateTime.now());
        assertThat(ValuationAnchorRules.classifyForInstrument(
                InstrumentCode.stock("600036", "SH"), null, bank, "招商银行", null).code())
                .isEqualTo(ValuationAnchorRules.ANCHOR_PB_ROE);

        WarehouseRows.Instrument semi = new WarehouseRows.Instrument(
                "STOCK:688981", "STOCK", "SH", "688981", "中芯国际", null,
                "半导体", null, null, null, "ACTIVE", "eastmoney", LocalDateTime.now());
        assertThat(ValuationAnchorRules.classifyForInstrument(
                InstrumentCode.stock("688981", "SH"), null, semi, "中芯国际", null).code())
                .isEqualTo(ValuationAnchorRules.ANCHOR_PE_GROWTH);

        WarehouseRows.Instrument liquor = new WarehouseRows.Instrument(
                "STOCK:600519", "STOCK", "SH", "600519", "贵州茅台", null,
                "白酒", null, null, null, "ACTIVE", "eastmoney", LocalDateTime.now());
        assertThat(ValuationAnchorRules.classifyForInstrument(
                InstrumentCode.stock("600519", "SH"), null, liquor, "贵州茅台", null).code())
                .isEqualTo(ValuationAnchorRules.ANCHOR_PE_ROE);

        assertThat(ValuationAnchorRules.classifyForGlobalSymbol("hf_GC").code())
                .isEqualTo(ValuationAnchorRules.ANCHOR_NON_EQUITY);
        assertThat(ValuationAnchorRules.classifyForGlobalSymbol("gb_sox").code())
                .isEqualTo(ValuationAnchorRules.ANCHOR_PE_GROWTH);
        assertThat(ValuationAnchorRules.classifyForGlobalSymbol("usINX").code())
                .isEqualTo(ValuationAnchorRules.ANCHOR_PE_ROE);
    }

    @Test
    void detectsObjectivePePbRoeCrossCheckSignalsWithoutInvestmentAdvice() {
        // 1) PE 高 + PB 低（典型周期盈利低谷）
        CrossSignal cycleBottom = ValuationAnchorRules.evaluateCrossSignal(
                ValuationAnchorRules.ANCHOR_PB_ROE, true,
                new BigDecimal("82.0"), new BigDecimal("1.10"), new BigDecimal("18.0"), new BigDecimal("7.5"));
        assertThat(cycleBottom).isNotNull();
        assertThat(cycleBottom.code()).isEqualTo(ValuationAnchorRules.SIGNAL_PE_HIGH_PB_LOW);
        assertThat(cycleBottom.label()).isEqualTo("PE高·PB低");

        // 2) PE 低 + PB 高（周期盈利高点警惕）
        CrossSignal cycleTop = ValuationAnchorRules.evaluateCrossSignal(
                ValuationAnchorRules.ANCHOR_PB_ROE, true,
                new BigDecimal("15.0"), new BigDecimal("3.80"), new BigDecimal("78.0"), new BigDecimal("22.0"));
        assertThat(cycleTop).isNotNull();
        assertThat(cycleTop.code()).isEqualTo(ValuationAnchorRules.SIGNAL_PE_LOW_PB_HIGH);

        // 3) 低 PB + 低 ROE（估值陷阱核查）
        CrossSignal trap = ValuationAnchorRules.evaluateCrossSignal(
                ValuationAnchorRules.ANCHOR_PB_ROE, true,
                new BigDecimal("45.0"), new BigDecimal("0.65"), new BigDecimal("12.0"), new BigDecimal("3.2"));
        assertThat(trap).isNotNull();
        assertThat(trap.code()).isEqualTo(ValuationAnchorRules.SIGNAL_LOW_PB_LOW_ROE);
        assertThat(trap.label()).isEqualTo("低PB·低ROE");

        // 4) 亏损无 PE 但 PB 处于历史低位
        CrossSignal lossPbLow = ValuationAnchorRules.evaluateCrossSignal(
                ValuationAnchorRules.ANCHOR_PB_ROE, false,
                null, new BigDecimal("0.95"), new BigDecimal("15.0"), new BigDecimal("6.8"));
        assertThat(lossPbLow).isNotNull();
        assertThat(lossPbLow.code()).isEqualTo(ValuationAnchorRules.SIGNAL_PB_ONLY_LOW_LOSS);

        // 5) PE/PB 双低且 ROE 稳健
        CrossSignal qualityLow = ValuationAnchorRules.evaluateCrossSignal(
                ValuationAnchorRules.ANCHOR_PE_ROE, true,
                new BigDecimal("22.0"), new BigDecimal("1.30"), new BigDecimal("20.0"), new BigDecimal("12.5"));
        assertThat(qualityLow).isNotNull();
        assertThat(qualityLow.code()).isEqualTo(ValuationAnchorRules.SIGNAL_BOTH_LOW_SOLID_ROE);

        // 6) PE/PB 双高
        CrossSignal bothHigh = ValuationAnchorRules.evaluateCrossSignal(
                ValuationAnchorRules.ANCHOR_PE_GROWTH, true,
                new BigDecimal("85.0"), new BigDecimal("7.50"), new BigDecimal("88.0"), new BigDecimal("18.0"));
        assertThat(bothHigh).isNotNull();
        assertThat(bothHigh.code()).isEqualTo(ValuationAnchorRules.SIGNAL_BOTH_HIGH);

        // 7) 非权益永不触发信号
        assertThat(ValuationAnchorRules.evaluateCrossSignal(
                ValuationAnchorRules.ANCHOR_NON_EQUITY, false,
                null, new BigDecimal("0.8"), new BigDecimal("10.0"), new BigDecimal("2.0"))).isNull();
    }

    @Test
    void parsesDanjuanCatalogPbRoeAndSelectsNonDistortedStockRoe() {
        Map<String, Object> djBody = Map.of(
                "result_code", 0,
                "data", Map.of("items", List.of(
                        Map.of("index_code", "SH000300", "name", "沪深300",
                                "pb", 1.3614, "pb_percentile", 0.278, "roe", 0.1038, "yeild", 0.028,
                                "date", "2026-12-29"),
                        Map.of("index_code", "SZ399393", "name", "国证地产",
                                "pb", 0.7057, "pb_percentile", 0.0728, "roe", 0, "yeild", 0.01,
                                "date", "2026-12-29")
                )));
        List<OffPoolIndexClient.DanjuanCatalogEntry> entries = OffPoolIndexClient.parseDanjuanCatalog(djBody);
        assertThat(entries).hasSize(2);
        assertThat(entries.get(0).pb()).isEqualByComparingTo("1.3614");
        assertThat(entries.get(0).pbPercentile()).isEqualByComparingTo("27.80");
        assertThat(entries.get(0).roe()).isEqualByComparingTo("10.38");
        assertThat(entries.get(0).dividendYield()).isEqualByComparingTo("2.80");
        // 蛋卷 roe=0 是缺失哨兵，必须映射为 null 而不是 0%
        assertThat(entries.get(1).roe()).isNull();

        // 个股 ROE：当最新一期是一季报且前一年年报在 15 个月内，优先取完整年报防 Q1 季节性失真
        List<WarehouseRows.FinancialReport> q1AndAnnual = List.of(
                report("600519", LocalDate.of(2026, 3, 31), new BigDecimal("8.50")),
                report("600519", LocalDate.of(2025, 12, 31), new BigDecimal("31.20"))
        );
        KlinePeValuationResolver.StockRoePick pick = KlinePeValuationResolver.selectStockRoe(q1AndAnnual);
        assertThat(pick).isNotNull();
        assertThat(pick.roe()).isEqualByComparingTo("31.20");
        assertThat(pick.sourceLabel()).isEqualTo("东财财报(年报)");
        assertThat(pick.reportDate()).isEqualTo(LocalDate.of(2025, 12, 31));

        // 三季报年化：12.00 * 4 / 3 = 16.00
        List<WarehouseRows.FinancialReport> q3 = List.of(
                report("600036", LocalDate.of(2026, 9, 30), new BigDecimal("12.00"))
        );
        KlinePeValuationResolver.StockRoePick pickQ3 = KlinePeValuationResolver.selectStockRoe(q3);
        assertThat(pickQ3).isNotNull();
        assertThat(pickQ3.roe()).isEqualByComparingTo("16.00");
        assertThat(pickQ3.sourceLabel()).contains("三季报年化");

        // PB 历史窗口工具
        PeHorizonWindow w10 = new PeHorizonWindow(10, "近10年", new BigDecimal("27.8"),
                new BigDecimal("1.45"), new BigDecimal("1.50"), new BigDecimal("1.10"), new BigDecimal("2.10"),
                517, "2016-12-29", true, new BigDecimal("10.0"));
        assertThat(ValuationAnchorRules.windowPercentileLabel(w10)).isEqualTo("10年分位");
    }

    private static void assertCatalogAnchor(String etfCode, String expectedAnchorCode) {
        MarketQuotesEtfCatalog.Entry entry = MarketQuotesEtfCatalog.byCode(etfCode);
        assertThat(entry).as("catalog entry %s must exist", etfCode).isNotNull();
        Anchor anchor = ValuationAnchorRules.classifyForInstrument(
                InstrumentCode.etf(entry.code(), entry.market()), entry, null, entry.name(), entry.peIndexName());
        assertThat(anchor.code())
                .as("ETF %s (%s) anchor", etfCode, entry.name())
                .isEqualTo(expectedAnchorCode);
    }

    private static WarehouseRows.FinancialReport report(String code, LocalDate reportDate, BigDecimal roe) {
        return new WarehouseRows.FinancialReport(
                code, reportDate, "Q", reportDate.plusDays(20), reportDate.plusDays(20),
                null, null, null, null, roe, null, null, null,
                null, null, null, null, null, null, null, null, null,
                "eastmoney-f10", LocalDateTime.now());
    }
}

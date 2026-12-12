package com.ai.daily.portfolio;

import com.ai.daily.portfolio.PortfolioDTO.AccountSettingsView;
import com.ai.daily.portfolio.PortfolioDTO.PortfolioOverviewView;
import com.ai.daily.portfolio.PortfolioDTO.ScreenshotOcrCapabilityView;
import com.ai.daily.portfolio.PortfolioDTO.SyncLogView;
import com.ai.daily.screener.MarketDataClient;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 公开演示账号（DEMO）只读持仓夹具：零数据库写入、零外部行情请求。
 */
public final class DemoPortfolioFixtures {

    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private DemoPortfolioFixtures() {}

    public static PortfolioOverviewView build(LocalDateTime now, ScreenshotOcrCapabilityView ocrCapability) {
        Map<String, BigDecimal> targets = new LinkedHashMap<>();
        targets.put("csi300", new BigDecimal("30.00"));
        targets.put("dividend", new BigDecimal("25.00"));
        targets.put("overseas", new BigDecimal("15.00"));
        targets.put("gold", new BigDecimal("10.00"));
        targets.put("stock_core", new BigDecimal("10.00"));
        targets.put("cash", new BigDecimal("10.00"));

        AccountSettingsView account = new AccountSettingsView(
                "中国银河证券（同花顺演示账户）",
                new BigDecimal("18500.00"),
                targets,
                new BigDecimal("25.00"),
                new BigDecimal("40.00"),
                new BigDecimal("1.50"),
                new BigDecimal("-12.00"),
                new BigDecimal("25.00"),
                false,
                List.of(),
                "THS_CSV",
                now.minusHours(2).format(TIME_FMT),
                null);

        List<PortfolioRepository.HoldingRow> rows = List.of(
                new PortfolioRepository.HoldingRow(1L, 0L, "ETF:510300", "510300", "ETF", "SH",
                        "沪深300ETF", "csi300", 14000, 14000L, new BigDecimal("3.8200"),
                        new BigDecimal("53480.00"), new BigDecimal("57680.00"), "THS_CSV",
                        "核心宽基底仓", now.minusHours(2)),
                new PortfolioRepository.HoldingRow(2L, 0L, "ETF:510880", "510880", "ETF", "SH",
                        "红利ETF", "dividend", 15000, 15000L, new BigDecimal("2.9600"),
                        new BigDecimal("44400.00"), new BigDecimal("48150.00"), "THS_CSV",
                        "高股息防守仓", now.minusHours(2)),
                new PortfolioRepository.HoldingRow(3L, 0L, "ETF:513100", "513100", "ETF", "SH",
                        "纳指ETF", "overseas", 22000, 22000L, new BigDecimal("1.3100"),
                        new BigDecimal("28820.00"), new BigDecimal("35420.00"), "THS_CSV",
                        "海外分散配置", now.minusHours(2)),
                new PortfolioRepository.HoldingRow(4L, 0L, "ETF:518880", "518880", "ETF", "SH",
                        "黄金ETF", "gold", 3000, 3000L, new BigDecimal("5.4500"),
                        new BigDecimal("16350.00"), new BigDecimal("18600.00"), "THS_CSV",
                        "避险对冲仓", now.minusHours(2)),
                new PortfolioRepository.HoldingRow(5L, 0L, "STOCK:600519", "600519", "STOCK", "SH",
                        "贵州茅台", "stock_core", 10, 10L, new BigDecimal("1620.0000"),
                        new BigDecimal("16200.00"), new BigDecimal("15100.00"), "THS_CSV",
                        "示例个股观察仓", now.minusHours(2))
        );

        Map<String, PortfolioRules.HoldingLocalContext> contexts = new LinkedHashMap<>();
        contexts.put("510300", new PortfolioRules.HoldingLocalContext(
                demoQuote("510300", "沪深300ETF", "4.120", "0.68", "4.115", "0.12"),
                new BigDecimal("12.4"), new BigDecimal("36.5"), new BigDecimal("42.0"),
                new BigDecimal("4.05"), new BigDecimal("3.98"), null, "LOW_ACCUMULATE", "左侧磨底观察"));
        contexts.put("510880", new PortfolioRules.HoldingLocalContext(
                demoQuote("510880", "红利ETF", "3.210", "0.31", "3.208", "0.06"),
                new BigDecimal("7.1"), new BigDecimal("28.0"), new BigDecimal("48.0"),
                new BigDecimal("3.18"), new BigDecimal("3.10"), null, "LOW_BULLISH", "底部共振·重点关注"));
        contexts.put("513100", new PortfolioRules.HoldingLocalContext(
                demoQuote("513100", "纳指ETF", "1.610", "1.15", "1.552", "3.74"),
                new BigDecimal("32.5"), new BigDecimal("86.0"), new BigDecimal("88.0"),
                new BigDecimal("1.56"), new BigDecimal("1.50"), null, "HIGH_HARVEST", "高位利好·防波段兑现"));
        contexts.put("518880", new PortfolioRules.HoldingLocalContext(
                demoQuote("518880", "黄金ETF", "6.200", "0.49", "6.192", "0.13"),
                null, null, new BigDecimal("76.0"),
                new BigDecimal("6.12"), new BigDecimal("5.95"), null, null, null));
        contexts.put("600519", new PortfolioRules.HoldingLocalContext(
                demoQuote("600519", "贵州茅台", "1510.00", "-0.42", null, null),
                new BigDecimal("21.8"), new BigDecimal("19.5"), new BigDecimal("22.0"),
                new BigDecimal("1535.00"), new BigDecimal("1560.00"), "酿酒行业", null, null));

        List<SyncLogView> logs = List.of(new SyncLogView(
                1L, "THS_CSV", "REPLACE", 5, new BigDecimal("159250.00"), new BigDecimal("174950.00"),
                "同花顺 PC 导出示例同步：5 只持仓（演示数据）", now.minusHours(2).format(TIME_FMT)));

        return PortfolioRules.evaluate(
                true, true, account, rows, contexts, logs,
                "公开演示静态行情", now.format(TIME_FMT), ocrCapability);
    }

    private static MarketDataClient.EtfQuote demoQuote(
            String code, String name, String price, String pct, String iopv, String prem) {
        return new MarketDataClient.EtfQuote(
                code, name,
                new BigDecimal(price),
                new BigDecimal(pct),
                null, null, null, null, null,
                iopv == null ? null : new BigDecimal(iopv),
                prem == null ? null : new BigDecimal(prem),
                "demo");
    }
}

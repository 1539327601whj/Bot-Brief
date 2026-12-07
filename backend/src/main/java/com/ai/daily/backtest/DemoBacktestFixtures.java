package com.ai.daily.backtest;

import com.ai.daily.backtest.StrategyBacktestDTO.FeeConfig;
import com.ai.daily.backtest.StrategyBacktestDTO.RunDetail;
import com.ai.daily.backtest.StrategyBacktestDTO.TemplateItem;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 公开 Demo 只读模式的纯内存静态示例回测报告（不触发任何 Python 进程与数据库写操作）。
 */
public final class DemoBacktestFixtures {

    private DemoBacktestFixtures() {}

    public static RunDetail buildSampleRun(TemplateItem firstTemplate) {
        String code = firstTemplate != null ? firstTemplate.code() : "# 示例策略";
        String name = firstTemplate != null ? firstTemplate.name() : "多 ETF 动量强弱轮动 + 均线避险（演示数据）";
        List<String> symbols = List.of("510300", "159915", "513100", "518880");

        List<Map<String, Object>> curve = new ArrayList<>();
        List<Map<String, Object>> csiPts = new ArrayList<>();
        List<Map<String, Object>> ndxPts = new ArrayList<>();
        LocalDate d = LocalDate.of(2024, 1, 2);
        double stratNav = 1.0;
        double benchNav = 1.0;
        double ewNav = 1.0;
        double peak = 1.0;

        for (int i = 0; i < 120; i++) {
            d = d.plusDays(i % 5 == 4 ? 3 : 1);
            double sStep = 0.0022 + 0.006 * Math.sin(i / 9.0);
            double bStep = 0.0008 + 0.008 * Math.sin(i / 8.0 - 0.5);
            double eStep = 0.0015 + 0.005 * Math.sin(i / 8.5);
            stratNav = Math.max(0.75, stratNav * (1.0 + sStep * 0.35));
            benchNav = Math.max(0.70, benchNav * (1.0 + bStep * 0.35));
            ewNav = Math.max(0.72, ewNav * (1.0 + eStep * 0.35));
            peak = Math.max(peak, stratNav);
            double dd = (peak - stratNav) / peak * 100.0;

            Map<String, Object> pt = new LinkedHashMap<>();
            pt.put("date", d.toString());
            pt.put("strategyNav", round4(stratNav));
            pt.put("totalValue", round2(100_000.0 * stratNav));
            pt.put("cash", round2(100_000.0 * stratNav * 0.04));
            pt.put("positionPct", 96.0);
            pt.put("drawdownPct", round2(dd));
            pt.put("benchmarkNav", round4(benchNav));
            pt.put("equalWeightNav", round4(ewNav));
            curve.add(pt);

            csiPts.add(Map.of("date", d.toString(), "close", round4(3.45 * benchNav)));
            ndxPts.add(Map.of("date", d.toString(), "close", round4(1.28 * stratNav)));
        }

        String dBuy1 = String.valueOf(curve.get(3).get("date"));
        String dSell1 = String.valueOf(curve.get(45).get("date"));
        String dBuy2 = String.valueOf(curve.get(46).get("date"));

        List<Map<String, Object>> trades = List.of(
                trade(1, dBuy1, "513100", "纳指ETF", "BUY", 1.302, 75000, 97650.0, 9.77, null, null, 97.6, "动量轮动切换至：513100(涨幅6.8%)"),
                trade(2, dSell1, "513100", "纳指ETF", "SELL", 1.428, 75000, 107100.0, 10.71, 9429.52, 9.66, 0.0, "动量强弱切换，兑现前期仓位"),
                trade(3, dBuy2, "510300", "沪深300ETF", "BUY", 3.612, 29000, 104748.0, 10.47, null, null, 95.8, "动量轮动切换至：510300(涨幅5.4%)")
        );

        double totalRet = round2((stratNav - 1.0) * 100.0);
        double benchRet = round2((benchNav - 1.0) * 100.0);
        double ewRet = round2((ewNav - 1.0) * 100.0);

        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("initialCapital", 100000.0);
        metrics.put("finalValue", round2(100_000.0 * stratNav));
        metrics.put("totalReturnPct", totalRet);
        metrics.put("cagrPct", round2(totalRet * 1.9));
        metrics.put("benchmarkReturnPct", benchRet);
        metrics.put("benchmarkCagrPct", round2(benchRet * 1.9));
        metrics.put("excessReturnPct", round2(totalRet - benchRet));
        metrics.put("equalWeightReturnPct", ewRet);
        metrics.put("equalWeightCagrPct", round2(ewRet * 1.9));
        metrics.put("maxDrawdownPct", 6.42);
        metrics.put("maxDrawdownPeakDate", curve.get(20).get("date"));
        metrics.put("maxDrawdownTroughDate", curve.get(34).get("date"));
        metrics.put("maxDrawdownRecoveryDate", curve.get(52).get("date"));
        metrics.put("maxDrawdownDurationDays", 19);
        metrics.put("volatilityPct", 12.85);
        metrics.put("sharpeRatio", 1.46);
        metrics.put("sortinoRatio", 2.08);
        metrics.put("calmarRatio", 2.35);
        metrics.put("tradeCount", 3);
        metrics.put("buyCount", 2);
        metrics.put("sellCount", 1);
        metrics.put("closedRoundCount", 1);
        metrics.put("winRatePct", 100.0);
        metrics.put("profitLossRatio", null);
        metrics.put("totalFee", 30.95);
        metrics.put("turnoverPct", 142.5);
        metrics.put("avgPositionPct", 94.2);
        metrics.put("tradingDays", curve.size());

        Map<String, Object> symbolSeries = new LinkedHashMap<>();
        symbolSeries.put("510300", Map.of("code", "510300", "name", "沪深300ETF", "points", csiPts));
        symbolSeries.put("513100", Map.of("code", "513100", "name", "纳指ETF", "points", ndxPts));

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("strategyName", name);
        report.put("symbols", symbols);
        report.put("benchmark", "510300");
        report.put("benchmarkName", "沪深300ETF");
        report.put("startDate", curve.get(0).get("date"));
        report.put("endDate", curve.get(curve.size() - 1).get("date"));
        report.put("executionMode", "NEXT_OPEN");
        report.put("params", firstTemplate != null ? firstTemplate.params() : Map.of("lookback", 20));
        report.put("metrics", metrics);
        report.put("equityCurve", curve);
        report.put("symbolSeries", symbolSeries);
        report.put("trades", trades);
        report.put("yearlyReturns", List.of(Map.of(
                "year", 2024,
                "strategyReturnPct", totalRet,
                "benchmarkReturnPct", benchRet,
                "equalWeightReturnPct", ewRet,
                "excessReturnPct", round2(totalRet - benchRet),
                "maxDrawdownPct", 6.42,
                "tradeCount", 3
        )));
        report.put("monthlyReturns", List.of());
        report.put("finalPositions", List.of(Map.of(
                "code", "510300",
                "name", "沪深300ETF",
                "shares", 29000,
                "sellable_shares", 29000,
                "avg_cost", 3.6124,
                "market_value", round2(100_000.0 * stratNav * 0.96),
                "weight", 0.96,
                "unrealized_pnl", 3120.0,
                "unrealized_pnl_pct", 0.0298
        )));
        report.put("pendingSignals", List.of());
        report.put("logs", List.of("[演示模式] 当前展示静态合成演示回测报告；管理员登录后可上传任意 .py 策略代码在真实历史数据上执行沙箱回测。"));
        report.put("warnings", List.of());

        return new RunDetail(
                0L,
                null,
                name,
                code,
                "demo-static-fixture",
                symbols,
                "510300",
                firstTemplate != null ? firstTemplate.params() : Map.of(),
                FeeConfig.defaults(),
                String.valueOf(curve.get(0).get("date")),
                String.valueOf(curve.get(curve.size() - 1).get("date")),
                BigDecimal.valueOf(100_000),
                "NEXT_OPEN",
                "SUCCESS",
                metrics,
                report,
                List.of("当前为公开演示账号只读示例（合成演示序列），不代表真实历史收益，亦不触发服务器代码执行。"),
                null,
                12,
                LocalDate.now().toString()
        );
    }

    private static Map<String, Object> trade(int id, String date, String code, String name,
                                             String side, double price, int shares, double amount,
                                             double fee, Double pnl, Double pnlPct,
                                             double weightAfter, String reason) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("date", date);
        m.put("signalDate", date);
        m.put("code", code);
        m.put("name", name);
        m.put("side", side);
        m.put("price", price);
        m.put("shares", shares);
        m.put("amount", amount);
        m.put("fee", fee);
        m.put("realizedPnl", pnl);
        m.put("realizedPnlPct", pnlPct);
        m.put("positionWeightAfterPct", weightAfter);
        m.put("cashAfter", 4200.0);
        m.put("reason", reason);
        return m;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }
}

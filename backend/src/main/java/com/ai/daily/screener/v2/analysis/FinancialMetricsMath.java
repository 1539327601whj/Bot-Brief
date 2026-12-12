package com.ai.daily.screener.v2.analysis;

import com.ai.daily.warehouse.WarehouseRows;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * 财报年化 / TTM（近四季度滚动）口径计算器（纯函数）。
 *
 * <p>A 股利润表与现金流量表为「年初至今累计流量」，而资产负债表（应收账款、净资产）为「期末时点存量」：
 * <ul>
 *   <li>直接用一季报的应收账款 ÷ 一季报营收会把比值虚高约 4 倍；</li>
 *   <li>直接用一季报单季 ROE 对比年化锚点（3% / 9% / 20%）会把优质公司腰斩扣分；</li>
 *   <li>单季经营现金流受回款季节性扰动极大（如 Q1-Q3 为负、Q4 集中回款）。</li>
 * </ul>
 *
 * <p>因此按以下优先级严格归一到「完整年度口径」：
 * <ol>
 *   <li>最新一期本身是年报（12 月）→ 直接采用年报原值；</li>
 *   <li>最新一期为季报（3/6/9 月）且具备上年年报 + 上年同季报 → 精确计算 TTM（本季累计 + 上年年报 − 上年同季累计）；</li>
 *   <li>缺少上年同季报但存在 15 个月内的最近年报 → 回退采用最近年报作为全年流量/ROE 基准；</li>
 *   <li>仅有单条季报且无任何年报 → 对营收与 ROE 按季度比例做简单年化参考（明确标注），单季 OCF 不按全年现金流硬判严重风险。</li>
 * </ol>
 */
public final class FinancialMetricsMath {

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final BigDecimal TWO = BigDecimal.valueOf(2);

    private FinancialMetricsMath() {
    }

    public record AnnualizedMetrics(
            BigDecimal roe,
            String roeBasis,
            BigDecimal ocfToNetProfit,
            String ocfBasis,
            boolean ocfFullYear,
            BigDecimal receivableToRevenuePct,
            String receivableBasis,
            LocalDate latestReportDate
    ) {
        public static final AnnualizedMetrics EMPTY = new AnnualizedMetrics(
                null, "暂无财报", null, "暂无财报", false, null, "暂无财报", null);
    }

    public static AnnualizedMetrics compute(List<WarehouseRows.FinancialReport> rawReports) {
        List<WarehouseRows.FinancialReport> reports = sortAndDedup(rawReports);
        if (reports.isEmpty()) {
            return AnnualizedMetrics.EMPTY;
        }
        WarehouseRows.FinancialReport latest = reports.get(0);
        LocalDate latestDate = latest.reportDate();
        int month = latestDate.getMonthValue();

        // 1. 最新一期即为年报（12 月）
        if (month == 12) {
            BigDecimal ocfRatio = divide(latest.ocf(), latest.netProfit(), false, 4);
            BigDecimal recRatio = divide(latest.accountsReceivable(), latest.revenue(), true, 4);
            return new AnnualizedMetrics(
                    latest.roe(),
                    "年报口径（" + latestDate + "）",
                    ocfRatio,
                    "年报 OCF ÷ 归母净利（" + latestDate + "）",
                    ocfRatio != null,
                    recRatio,
                    "年报应收账款 ÷ 营业收入（" + latestDate + "）",
                    latestDate
            );
        }

        WarehouseRows.FinancialReport prevAnnual = findReport(reports, latestDate.getYear() - 1, 12);
        WarehouseRows.FinancialReport prevSameQuarter = findReport(reports, latestDate.getYear() - 1, month);
        WarehouseRows.FinancialReport recentAnnual = findRecentAnnual(reports, latestDate);

        // 2. 精确 TTM 流量计算（本季累计 + 上年年报 - 上年同季累计）
        BigDecimal ttmRevenue = computeTtmFlow(latest, prevAnnual, prevSameQuarter, WarehouseRows.FinancialReport::revenue);
        BigDecimal ttmProfit = computeTtmFlow(latest, prevAnnual, prevSameQuarter, WarehouseRows.FinancialReport::netProfit);
        BigDecimal ttmOcf = computeTtmFlow(latest, prevAnnual, prevSameQuarter, WarehouseRows.FinancialReport::ocf);

        // ---- ROE（年化）----
        BigDecimal roe = null;
        String roeBasis;
        if (ttmProfit != null && latest.totalEquity() != null && latest.totalEquity().signum() > 0) {
            BigDecimal equityDenom = latest.totalEquity();
            if (prevSameQuarter != null && prevSameQuarter.totalEquity() != null
                    && prevSameQuarter.totalEquity().signum() > 0) {
                equityDenom = latest.totalEquity().add(prevSameQuarter.totalEquity())
                        .divide(TWO, 6, RoundingMode.HALF_UP);
            }
            roe = ttmProfit.multiply(HUNDRED).divide(equityDenom, 2, RoundingMode.HALF_UP);
            roeBasis = "TTM 滚动净资产收益率（近 4 季净利 ÷ 净资产，截至 " + latestDate + "）";
        } else if (recentAnnual != null && recentAnnual.roe() != null) {
            roe = recentAnnual.roe();
            roeBasis = "最近年报 ROE（" + recentAnnual.reportDate() + "，避免季报单季 ROE 偏低失真）";
        } else if (latest.roe() != null && (month == 3 || month == 6 || month == 9)) {
            roe = latest.roe().multiply(BigDecimal.valueOf(12))
                    .divide(BigDecimal.valueOf(month), 2, RoundingMode.HALF_UP);
            roeBasis = "季报简单年化 ROE（" + latestDate + "，缺上年同季与年报）";
        } else {
            roeBasis = "缺少可年化的 ROE 数据";
        }

        // ---- 经营现金流 / 归母净利 ----
        BigDecimal ocfToNetProfit = null;
        String ocfBasis;
        boolean ocfFullYear = false;
        if (ttmOcf != null && ttmProfit != null && ttmProfit.signum() > 0) {
            ocfToNetProfit = divide(ttmOcf, ttmProfit, false, 4);
            ocfBasis = "TTM 滚动 OCF ÷ TTM 归母净利（近 4 季合计，截至 " + latestDate + "）";
            ocfFullYear = ocfToNetProfit != null;
        } else if (recentAnnual != null && recentAnnual.ocf() != null
                && recentAnnual.netProfit() != null && recentAnnual.netProfit().signum() > 0) {
            ocfToNetProfit = divide(recentAnnual.ocf(), recentAnnual.netProfit(), false, 4);
            ocfBasis = "最近年报 OCF ÷ 归母净利（" + recentAnnual.reportDate() + "，消除季报回款季节性）";
            ocfFullYear = ocfToNetProfit != null;
        } else {
            ocfToNetProfit = divide(latest.ocf(), latest.netProfit(), false, 4);
            ocfBasis = "单期季报 OCF ÷ 归母净利（" + latestDate + "，缺年报/TTM，易受季节性影响）";
            ocfFullYear = false;
        }

        // ---- 应收账款 / 营业收入（存量 ÷ 年化流量）----
        BigDecimal latestReceivable = latest.accountsReceivable();
        BigDecimal receivableToRevenuePct = null;
        String receivableBasis;
        if (latestReceivable != null && ttmRevenue != null && ttmRevenue.signum() > 0) {
            receivableToRevenuePct = divide(latestReceivable, ttmRevenue, true, 4);
            receivableBasis = "期末应收账款 ÷ TTM 滚动营收（截至 " + latestDate + "）";
        } else if (recentAnnual != null && recentAnnual.revenue() != null && recentAnnual.revenue().signum() > 0) {
            BigDecimal numerator = latestReceivable != null ? latestReceivable : recentAnnual.accountsReceivable();
            receivableToRevenuePct = divide(numerator, recentAnnual.revenue(), true, 4);
            receivableBasis = latestReceivable != null
                    ? "最新期末应收账款 ÷ 最近年报营收（" + recentAnnual.reportDate() + "）"
                    : "最近年报应收账款 ÷ 营业收入（" + recentAnnual.reportDate() + "）";
        } else if (latestReceivable != null && latest.revenue() != null && latest.revenue().signum() > 0
                && (month == 3 || month == 6 || month == 9)) {
            BigDecimal annualizedRev = latest.revenue().multiply(BigDecimal.valueOf(12))
                    .divide(BigDecimal.valueOf(month), 6, RoundingMode.HALF_UP);
            receivableToRevenuePct = divide(latestReceivable, annualizedRev, true, 4);
            receivableBasis = "期末应收账款 ÷ 季报年化营收（" + latestDate + "，缺年报/TTM）";
        } else {
            receivableBasis = "缺少应收账款或可年化营收数据";
        }

        return new AnnualizedMetrics(
                roe, roeBasis, ocfToNetProfit, ocfBasis, ocfFullYear,
                receivableToRevenuePct, receivableBasis, latestDate
        );
    }

    private static List<WarehouseRows.FinancialReport> sortAndDedup(List<WarehouseRows.FinancialReport> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<WarehouseRows.FinancialReport> sorted = raw.stream()
                .filter(r -> r != null && r.reportDate() != null)
                .sorted(Comparator.comparing(WarehouseRows.FinancialReport::reportDate).reversed())
                .toList();
        Map<LocalDate, WarehouseRows.FinancialReport> dedup = new LinkedHashMap<>();
        for (WarehouseRows.FinancialReport r : sorted) {
            dedup.putIfAbsent(r.reportDate(), r);
        }
        return List.copyOf(dedup.values());
    }

    private static WarehouseRows.FinancialReport findReport(
            List<WarehouseRows.FinancialReport> reports, int year, int month) {
        for (WarehouseRows.FinancialReport r : reports) {
            if (r.reportDate().getYear() == year && r.reportDate().getMonthValue() == month) {
                return r;
            }
        }
        return null;
    }

    private static WarehouseRows.FinancialReport findRecentAnnual(
            List<WarehouseRows.FinancialReport> reports, LocalDate latestDate) {
        for (WarehouseRows.FinancialReport r : reports) {
            if (r.reportDate().getMonthValue() == 12
                    && !r.reportDate().isAfter(latestDate)
                    && ChronoUnit.MONTHS.between(r.reportDate(), latestDate) <= 15) {
                return r;
            }
        }
        return null;
    }

    private static BigDecimal computeTtmFlow(
            WarehouseRows.FinancialReport latest,
            WarehouseRows.FinancialReport prevAnnual,
            WarehouseRows.FinancialReport prevSameQuarter,
            Function<WarehouseRows.FinancialReport, BigDecimal> getter) {
        if (latest == null || prevAnnual == null || prevSameQuarter == null) {
            return null;
        }
        BigDecimal cur = getter.apply(latest);
        BigDecimal ann = getter.apply(prevAnnual);
        BigDecimal prevQ = getter.apply(prevSameQuarter);
        if (cur == null || ann == null || prevQ == null) {
            return null;
        }
        return cur.add(ann).subtract(prevQ);
    }

    private static BigDecimal divide(BigDecimal numerator, BigDecimal denominator, boolean percent, int scale) {
        if (numerator == null || denominator == null || denominator.signum() <= 0) {
            return null;
        }
        BigDecimal val = numerator.divide(denominator, 6, RoundingMode.HALF_UP);
        return (percent ? val.multiply(HUNDRED) : val).setScale(scale, RoundingMode.HALF_UP);
    }
}

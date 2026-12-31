package com.ai.daily.screener;

import com.ai.daily.warehouse.WarehouseRows;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 个股多期财务报表按需拉取（东财 {@code datacenter-web}，与 Python {@code md_financial_report} 完全同源同口径）。
 *
 * <p>解决的问题：代码查询首次查看某只未入仓个股时，若后台 Python {@code warehouse_worker} 未运行或正忙于盘后批处理，
 * 页面会长期停在「财务数据同步中」，六维评分中的成长、盈利质量、财务健康三维（占 50% 权重）以及 3 年年报复合增速全部缺失。
 *
 * <p>本客户端直接复用抗封禁的 {@code datacenter-web.eastmoney.com}，单次拉取 28 期（约 7 年）：
 * <ul>
 *   <li>{@code RPT_F10_FINANCE_MAINFINADATA}：主要财务指标（营收、营收同比、归母净利、归母净利同比、加权 ROE、毛利率、净利率、经营现金流、总资产、净资产）；</li>
 *   <li>{@code RPT_F10_FINANCE_GBALANCE}：标准资产负债表（补齐流动资产、流动负债、商誉、应收账款、总负债）。</li>
 * </ul>
 *
 * <p><b>严格遵守三条纪律</b>：被限流绝不重试（向上抛 {@link MarketDataException.MarketDataRateLimitedException} 记独立冷却）；
 * 防前视偏差（{@code available_from = max(announce_date, report_date)}）；写入表键与 {@code source = "eastmoney-datacenter"}
 * 与 Python 完全一致，幂等无冲突。
 */
@Slf4j
@Component
public class StockFinancialClient {

    public static final String SOURCE_FINANCIAL = "eastmoney-datacenter";

    static final String HOST = "https://datacenter-web.eastmoney.com";
    static final String PATH = "/api/data/v1/get";
    static final String REFERER = "https://data.eastmoney.com/";

    static final String REPORT_MAIN = "RPT_F10_FINANCE_MAINFINADATA";
    static final String REPORT_BALANCE = "RPT_F10_FINANCE_GBALANCE";
    static final String REPORT_INCOME = "RPT_DMSK_FN_INCOME";
    static final String REPORT_BATCH_ROE = "RPT_LICO_FN_CPD";
    static final String REPORT_HK_BATCH_ROE = "RPT_HKF10_FN_MAININDICATOR";

    static final String BATCH_ROE_COLUMNS = "SECURITY_CODE,REPORTDATE,NOTICE_DATE,WEIGHTAVG_ROE";
    static final String HK_BATCH_ROE_COLUMNS = "SECURITY_CODE,REPORT_DATE,ROE_YEARLY,ROE_AVG";
    static final int BATCH_ROE_PAGE_SIZE = 160;

    static final String MAIN_COLUMNS =
            "REPORT_DATE,NOTICE_DATE,TOTALOPERATEREVE,OPERATE_INCOME_PK,TOTALOPERATEREVETZ,OI_YOYRATIO_PK,"
                    + "PARENTNETPROFIT,PARENTNETPROFITTZ,ROEJQ,XSMLL,XSJLL,NETCASH_OPERATE_PK,"
                    + "TOTAL_ASSETS_PK,TOTAL_EQUITY_PK";

    static final String BALANCE_COLUMNS =
            "REPORT_DATE,NOTICE_DATE,TOTAL_ASSETS,TOTAL_LIABILITIES,TOTAL_EQUITY,TOTAL_PARENT_EQUITY,"
                    + "TOTAL_CURRENT_ASSETS,TOTAL_CURRENT_LIAB,GOODWILL,ACCOUNTS_RECE";

    static final String INCOME_COLUMNS =
            "REPORT_DATE,NOTICE_DATE,TOTAL_OPERATE_INCOME,OPERATE_INCOME,TOI_RATIO,"
                    + "PARENT_NETPROFIT,PARENT_NETPROFIT_RATIO,FINANCE_EXPENSE,TOTAL_PROFIT";

    /** 28 期季报 ≈ 7 年，稳妥覆盖最近一期季报及回推 3–5 年的 12 月年报基准。 */
    static final int PAGE_SIZE = 28;

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final Pattern STOCK_CODE = Pattern.compile("\\d{6}");
    private static final Pattern HK_CODE = Pattern.compile("\\d{5}");

    private final RestTemplate restTemplate;

    public StockFinancialClient(@Qualifier("marketRestTemplate") RestTemplate restTemplate) {
        this.restTemplate = restTemplate;
    }

    public record Outcome(List<WarehouseRows.FinancialReport> reports, String failureReason) {
        public boolean ok() {
            return reports != null && !reports.isEmpty();
        }
    }

    /** 批量官方财报加权 ROE 条目（来自抗封禁 {@code RPT_LICO_FN_CPD}）。 */
    public record StockRoeSnapshot(
            String stockCode,
            LocalDate reportDate,
            LocalDate announceDate,
            BigDecimal roe
    ) {}

    static String batchRoeUrl(List<String> cleanCodes) {
        StringBuilder inExpr = new StringBuilder();
        for (int i = 0; i < cleanCodes.size(); i++) {
            if (i > 0) inExpr.append(',');
            inExpr.append("%22").append(cleanCodes.get(i)).append("%22");
        }
        return HOST + PATH
                + "?reportName=" + REPORT_BATCH_ROE
                + "&columns=" + BATCH_ROE_COLUMNS
                + "&filter=(SECURITY_CODE%20in%20(" + inExpr + "))"
                + "&sortColumns=REPORTDATE&sortTypes=-1"
                + "&pageNumber=1&pageSize=" + BATCH_ROE_PAGE_SIZE
                + "&source=WEB&client=WEB";
    }

    /**
     * 单次 HTTP 批量拉取多只 A 股成分股最近多期官方加权 ROE（{@code RPT_LICO_FN_CPD}）。
     * 触发限流时向上抛 {@link MarketDataException.MarketDataRateLimitedException} 供上层冷却，绝不自动重试。
     */
    public Map<String, List<StockRoeSnapshot>> fetchBatchLatestRoe(Collection<String> stockCodes) {
        if (stockCodes == null || stockCodes.isEmpty()) {
            return Map.of();
        }
        List<String> clean = stockCodes.stream()
                .filter(c -> c != null && STOCK_CODE.matcher(c.trim()).matches())
                .map(String::trim)
                .distinct()
                .limit(20)
                .toList();
        if (clean.isEmpty()) {
            return Map.of();
        }
        LocalDate today = LocalDate.now(SHANGHAI);
        try {
            Map<String, Object> body = MarketDataClient.fetchJson(
                    restTemplate, URI.create(batchRoeUrl(clean)), REFERER);
            return parseBatchLatestRoe(body, today);
        } catch (MarketDataException.MarketDataRateLimitedException e) {
            throw e;
        } catch (RuntimeException e) {
            log.debug("批量拉取成分股官方 ROE 跳过 codes={}: {}", clean, MarketDataClient.shortReason(e));
            return Map.of();
        }
    }

    /** 解析 {@code RPT_LICO_FN_CPD} 批量加权 ROE 响应（按股票分组、报告期倒序，纯函数可单测）。 */
    static Map<String, List<StockRoeSnapshot>> parseBatchLatestRoe(Map<String, Object> body, LocalDate today) {
        if (body == null || Boolean.FALSE.equals(body.get("success"))) {
            return Map.of();
        }
        LocalDate refToday = today == null ? LocalDate.now(SHANGHAI) : today;
        Map<String, Map<LocalDate, StockRoeSnapshot>> byCodeDate = new LinkedHashMap<>();
        for (Map<String, Object> row : StockValuationClient.resultRows(body)) {
            Object rawCode = row.get("SECURITY_CODE");
            String code = rawCode == null ? "" : String.valueOf(rawCode).trim();
            if (!STOCK_CODE.matcher(code).matches()) continue;
            LocalDate reportDate = StockValuationClient.tradeDate(row.get("REPORTDATE"));
            if (reportDate == null || reportDate.isAfter(refToday) || reportTypeOf(reportDate) == null) continue;
            BigDecimal roe = dec(row, "WEIGHTAVG_ROE");
            if (roe == null) continue;
            LocalDate announceDate = StockValuationClient.tradeDate(row.get("NOTICE_DATE"));
            if (announceDate != null && announceDate.isAfter(refToday)) continue;
            byCodeDate.computeIfAbsent(code, k -> new LinkedHashMap<>())
                    .putIfAbsent(reportDate, new StockRoeSnapshot(code, reportDate, announceDate, roe));
        }
        Map<String, List<StockRoeSnapshot>> out = new LinkedHashMap<>(byCodeDate.size());
        for (Map.Entry<String, Map<LocalDate, StockRoeSnapshot>> e : byCodeDate.entrySet()) {
            List<StockRoeSnapshot> sorted = e.getValue().values().stream()
                    .sorted(Comparator.comparing(StockRoeSnapshot::reportDate).reversed())
                    .limit(8)
                    .toList();
            if (!sorted.isEmpty()) {
                out.put(e.getKey(), sorted);
            }
        }
        return out;
    }

    static String hkBatchRoeUrl(List<String> cleanHkCodes) {
        StringBuilder inExpr = new StringBuilder();
        for (int i = 0; i < cleanHkCodes.size(); i++) {
            if (i > 0) inExpr.append(',');
            inExpr.append("%22").append(cleanHkCodes.get(i)).append("%22");
        }
        return HOST + PATH
                + "?reportName=" + REPORT_HK_BATCH_ROE
                + "&columns=" + HK_BATCH_ROE_COLUMNS
                + "&filter=(SECURITY_CODE%20in%20(" + inExpr + "))"
                + "&sortColumns=REPORT_DATE&sortTypes=-1"
                + "&pageNumber=1&pageSize=80"
                + "&source=WEB&client=WEB";
    }

    /**
     * 单次 HTTP 批量拉取多只 5 位港股成分股的最新官方年化 ROE（{@code RPT_HKF10_FN_MAININDICATOR}）。
     * 优先取官方已年化的 {@code ROE_YEARLY}；触发限流向上抛异常记冷却，绝不自动重试。
     */
    public Map<String, StockRoeSnapshot> fetchBatchHkLatestRoe(Collection<String> hkCodes) {
        if (hkCodes == null || hkCodes.isEmpty()) return Map.of();
        List<String> clean = hkCodes.stream()
                .filter(c -> c != null && HK_CODE.matcher(c.trim()).matches())
                .map(String::trim)
                .distinct()
                .limit(20)
                .toList();
        if (clean.isEmpty()) return Map.of();
        LocalDate today = LocalDate.now(SHANGHAI);
        try {
            Map<String, Object> body = MarketDataClient.fetchJson(
                    restTemplate, URI.create(hkBatchRoeUrl(clean)), "https://emweb.securities.eastmoney.com/");
            return parseBatchHkLatestRoe(body, today);
        } catch (MarketDataException.MarketDataRateLimitedException e) {
            throw e;
        } catch (RuntimeException e) {
            log.debug("批量拉取港股成分股官方 ROE 跳过 codes={}: {}", clean, MarketDataClient.shortReason(e));
            return Map.of();
        }
    }

    /** 解析 {@code RPT_HKF10_FN_MAININDICATOR} 港股官方年化 ROE（纯函数可单测）。 */
    static Map<String, StockRoeSnapshot> parseBatchHkLatestRoe(Map<String, Object> body, LocalDate today) {
        if (body == null || Boolean.FALSE.equals(body.get("success"))) return Map.of();
        LocalDate refToday = today == null ? LocalDate.now(SHANGHAI) : today;
        Map<String, StockRoeSnapshot> out = new LinkedHashMap<>();
        for (Map<String, Object> row : StockValuationClient.resultRows(body)) {
            Object rawCode = row.get("SECURITY_CODE");
            String code = rawCode == null ? "" : String.valueOf(rawCode).trim();
            if (!HK_CODE.matcher(code).matches()) continue;
            LocalDate reportDate = StockValuationClient.tradeDate(row.get("REPORT_DATE"));
            if (reportDate == null || reportDate.isAfter(refToday)) continue;
            BigDecimal roe = dec(row, "ROE_YEARLY");
            if (roe == null && reportDate.getMonthValue() == 12) {
                roe = dec(row, "ROE_AVG");
            }
            if (roe == null) continue;
            StockRoeSnapshot existing = out.get(code);
            if (existing == null || reportDate.isAfter(existing.reportDate())) {
                out.put(code, new StockRoeSnapshot(code, reportDate, null, roe.setScale(2, RoundingMode.HALF_UP)));
            }
        }
        return out;
    }

    static String reportUrl(String reportName, String columns, String code) {
        // 不能加 sortColumns=REPORT_DATE（部分报表加了会回 0 行）；引号编码为 %22 与 Python requests 线协议一致且满足 java.net.URI 校验。
        return HOST + PATH
                + "?reportName=" + reportName
                + "&columns=" + columns
                + "&filter=(SECURITY_CODE=%22" + code + "%22)"
                + "&pageNumber=1&pageSize=" + PAGE_SIZE
                + "&source=WEB&client=WEB";
    }

    public Outcome fetchReports(String stockCode) {
        String code = stockCode == null ? "" : stockCode.strip();
        if (!STOCK_CODE.matcher(code).matches()) {
            return new Outcome(List.of(), "股票代码必须是 6 位数字");
        }
        LocalDate today = LocalDate.now(SHANGHAI);
        LocalDateTime fetchedAt = LocalDateTime.now(SHANGHAI);
        Map<LocalDate, MutableReport> merged = new LinkedHashMap<>();
        List<String> errors = new ArrayList<>();

        fetchInto(REPORT_MAIN, MAIN_COLUMNS, code, today, merged, errors);
        fetchInto(REPORT_BALANCE, BALANCE_COLUMNS, code, today, merged, errors);
        fetchInto(REPORT_INCOME, INCOME_COLUMNS, code, today, merged, errors);

        List<WarehouseRows.FinancialReport> out = new ArrayList<>();
        for (MutableReport m : merged.values()) {
            String reportType = reportTypeOf(m.reportDate);
            if (reportType == null) continue;
            if (m.netMargin == null && m.revenue != null && m.revenue.signum() != 0 && m.netProfit != null) {
                m.netMargin = m.netProfit.multiply(BigDecimal.valueOf(100))
                        .divide(m.revenue, 4, RoundingMode.HALF_UP);
            }
            LocalDate announce = m.announceDate != null ? m.announceDate : m.reportDate;
            LocalDate availableFrom = announce.isAfter(m.reportDate) ? announce : m.reportDate;
            out.add(new WarehouseRows.FinancialReport(
                    code, m.reportDate, reportType, m.announceDate, availableFrom,
                    m.revenue, m.revenueYoy, m.netProfit, m.netProfitYoy,
                    m.roe, m.grossMargin, m.netMargin, m.ocf,
                    m.totalAssets, m.totalEquity, m.totalLiabilities,
                    m.currentAssets, m.currentLiabilities, m.interestExpense,
                    m.ebit, m.goodwill, m.accountsReceivable,
                    SOURCE_FINANCIAL, fetchedAt));
        }
        out.sort(Comparator.comparing(WarehouseRows.FinancialReport::reportDate).reversed());
        if (out.isEmpty()) {
            String reason = errors.isEmpty() ? "财务数据源暂无该标的已披露报表" : String.join("；", errors);
            return new Outcome(List.of(), reason);
        }
        return new Outcome(List.copyOf(out), errors.isEmpty() ? null : String.join("；", errors));
    }

    private void fetchInto(String reportName, String columns, String code, LocalDate today,
                           Map<LocalDate, MutableReport> merged, List<String> errors) {
        String url = reportUrl(reportName, columns, code);
        try {
            Map<String, Object> body = MarketDataClient.fetchJson(restTemplate, URI.create(url), REFERER);
            if (Boolean.FALSE.equals(body.get("success"))) {
                errors.add(reportName + "：" + body.get("message"));
                return;
            }
            for (Map<String, Object> row : StockValuationClient.resultRows(body)) {
                LocalDate reportDate = StockValuationClient.tradeDate(row.get("REPORT_DATE"));
                if (reportDate == null || reportDate.isAfter(today) || reportTypeOf(reportDate) == null) {
                    continue;
                }
                MutableReport target = merged.computeIfAbsent(reportDate, MutableReport::new);
                LocalDate announce = StockValuationClient.tradeDate(row.get("NOTICE_DATE"));
                if (announce != null && (target.announceDate == null || announce.isAfter(target.announceDate))) {
                    target.announceDate = announce;
                }
                if (REPORT_MAIN.equals(reportName)) {
                    target.revenue = first(target.revenue, dec(row, "TOTALOPERATEREVE"), dec(row, "OPERATE_INCOME_PK"));
                    target.revenueYoy = first(target.revenueYoy, dec(row, "TOTALOPERATEREVETZ"), dec(row, "OI_YOYRATIO_PK"));
                    target.netProfit = first(target.netProfit, dec(row, "PARENTNETPROFIT"));
                    target.netProfitYoy = first(target.netProfitYoy, dec(row, "PARENTNETPROFITTZ"));
                    target.roe = first(target.roe, dec(row, "ROEJQ"));
                    target.grossMargin = first(target.grossMargin, dec(row, "XSMLL"));
                    target.netMargin = first(target.netMargin, dec(row, "XSJLL"));
                    target.ocf = first(target.ocf, dec(row, "NETCASH_OPERATE_PK"));
                    target.totalAssets = first(target.totalAssets, dec(row, "TOTAL_ASSETS_PK"));
                    target.totalEquity = first(target.totalEquity, dec(row, "TOTAL_EQUITY_PK"));
                } else if (REPORT_BALANCE.equals(reportName)) {
                    target.totalAssets = first(target.totalAssets, dec(row, "TOTAL_ASSETS"));
                    target.totalLiabilities = first(target.totalLiabilities, dec(row, "TOTAL_LIABILITIES"));
                    target.totalEquity = first(target.totalEquity, dec(row, "TOTAL_EQUITY"), dec(row, "TOTAL_PARENT_EQUITY"));
                    target.currentAssets = first(target.currentAssets, dec(row, "TOTAL_CURRENT_ASSETS"));
                    target.currentLiabilities = first(target.currentLiabilities, dec(row, "TOTAL_CURRENT_LIAB"));
                    target.goodwill = first(target.goodwill, dec(row, "GOODWILL"));
                    target.accountsReceivable = first(target.accountsReceivable, dec(row, "ACCOUNTS_RECE"));
                } else if (REPORT_INCOME.equals(reportName)) {
                    target.revenue = first(target.revenue, dec(row, "TOTAL_OPERATE_INCOME"), dec(row, "OPERATE_INCOME"));
                    target.revenueYoy = first(target.revenueYoy, dec(row, "TOI_RATIO"));
                    target.netProfit = first(target.netProfit, dec(row, "PARENT_NETPROFIT"));
                    target.netProfitYoy = first(target.netProfitYoy, dec(row, "PARENT_NETPROFIT_RATIO"));
                    BigDecimal finExp = dec(row, "FINANCE_EXPENSE");
                    BigDecimal totalProfit = dec(row, "TOTAL_PROFIT");
                    if (finExp != null && finExp.signum() > 0 && target.interestExpense == null) {
                        target.interestExpense = finExp;
                    }
                    if (totalProfit != null && target.ebit == null) {
                        BigDecimal addBack = finExp != null && finExp.signum() > 0 ? finExp : BigDecimal.ZERO;
                        target.ebit = totalProfit.add(addBack);
                    }
                }
            }
        } catch (MarketDataException.MarketDataRateLimitedException e) {
            throw e;
        } catch (RuntimeException e) {
            log.warn("按需取个股财务报表失败 code={} report={}：{}", code, reportName, MarketDataClient.shortReason(e));
            errors.add(reportName + "：" + MarketDataClient.shortReason(e));
        }
    }

    private static BigDecimal dec(Map<String, Object> row, String key) {
        return MarketDataClient.dec(row.get(key));
    }

    @SafeVarargs
    private static <T> T first(T... candidates) {
        for (T c : candidates) {
            if (c != null) return c;
        }
        return null;
    }

    static String reportTypeOf(LocalDate date) {
        if (date == null) return null;
        int md = date.getMonthValue() * 100 + date.getDayOfMonth();
        return switch (md) {
            case 331 -> "Q1";
            case 630 -> "H1";
            case 930 -> "Q3";
            case 1231 -> "ANNUAL";
            default -> null;
        };
    }

    private static final class MutableReport {
        final LocalDate reportDate;
        LocalDate announceDate;
        BigDecimal revenue;
        BigDecimal revenueYoy;
        BigDecimal netProfit;
        BigDecimal netProfitYoy;
        BigDecimal roe;
        BigDecimal grossMargin;
        BigDecimal netMargin;
        BigDecimal ocf;
        BigDecimal totalAssets;
        BigDecimal totalEquity;
        BigDecimal totalLiabilities;
        BigDecimal currentAssets;
        BigDecimal currentLiabilities;
        BigDecimal interestExpense;
        BigDecimal ebit;
        BigDecimal goodwill;
        BigDecimal accountsReceivable;

        MutableReport(LocalDate reportDate) {
            this.reportDate = reportDate;
        }
    }
}

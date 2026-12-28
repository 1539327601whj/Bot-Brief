package com.ai.daily.screener;

import com.ai.daily.screener.v2.FredRates;
import com.ai.daily.warehouse.WarehouseRepository;
import com.ai.daily.warehouse.WarehouseRepository.ConstituentEarnings;
import com.ai.daily.warehouse.WarehouseRows;
import com.ai.daily.warehouse.WarehouseRows.FinancialReport;
import com.ai.daily.warehouse.WarehouseRows.PriceBar;
import com.ai.daily.warehouse.WarehouseRows.ValuationPoint;
import com.ai.daily.warehouse.WarehouseSchemaGuard;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.stream.Collectors;

@Slf4j
@Service
public class EtfResearch {
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final long BACKFILL_SKIP_TTL_MS = 6 * 60 * 60_000L;
    /** 低估精选同步按需补齐入选个股财报/PE 历史的最大耗时预算，防串行外呼拖垮整次筛选超时。 */
    private static final long BACKFILL_TIME_BUDGET_MS = 15_000L;
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final BigDecimal SUPPORT_SHARE = BigDecimal.valueOf(60);
    private static final BigDecimal MIN_INDEX_WEIGHT = BigDecimal.TEN;

    private final WarehouseRepository repository;
    private final WarehouseSchemaGuard schemaGuard;
    private final StockFinancialClient stockFinancialClient;
    private final StockValuationClient stockValuationClient;
    private final ScreenerCache cache;
    private final Map<String, Long> backfillSkipUntil = new ConcurrentHashMap<>();

    public EtfResearch(WarehouseRepository repository, WarehouseSchemaGuard schemaGuard) {
        this(repository, schemaGuard, (StockFinancialClient) null, null, null);
    }

    @Autowired
    public EtfResearch(WarehouseRepository repository,
                       WarehouseSchemaGuard schemaGuard,
                       ObjectProvider<StockFinancialClient> stockFinancialClient,
                       ObjectProvider<StockValuationClient> stockValuationClient,
                       ObjectProvider<ScreenerCache> cache) {
        this(repository, schemaGuard,
                stockFinancialClient == null ? null : stockFinancialClient.getIfAvailable(),
                stockValuationClient == null ? null : stockValuationClient.getIfAvailable(),
                cache == null ? null : cache.getIfAvailable());
    }

    public EtfResearch(WarehouseRepository repository,
                       WarehouseSchemaGuard schemaGuard,
                       StockFinancialClient stockFinancialClient,
                       StockValuationClient stockValuationClient,
                       ScreenerCache cache) {
        this.repository = repository;
        this.schemaGuard = schemaGuard;
        this.stockFinancialClient = stockFinancialClient;
        this.stockValuationClient = stockValuationClient;
        this.cache = cache;
    }

    public record Earnings(String state, LocalDate holdingsDate, LocalDate reportDate,
                           int companies, BigDecimal sampleWeight, BigDecimal knownWeight,
                           BigDecimal revenueYoy, BigDecimal profitYoy,
                           BigDecimal resilientWeightShare, String note, Growth growth,
                           BigDecimal weightedRoe, BigDecimal roeSampleWeight) {
        public Earnings(String state, LocalDate holdingsDate, LocalDate reportDate,
                        int companies, BigDecimal sampleWeight, BigDecimal knownWeight,
                        BigDecimal revenueYoy, BigDecimal profitYoy,
                        BigDecimal resilientWeightShare, String note, Growth growth) {
            this(state, holdingsDate, reportDate, companies, sampleWeight, knownWeight,
                    revenueYoy, profitYoy, resilientWeightShare, note, growth, null, null);
        }

        public boolean supported() {
            return "SUPPORTED".equals(state);
        }

        public boolean sustainedContraction() {
            return growth != null && growth.revenueCagr().signum() < 0 && growth.profitCagr().signum() < 0;
        }
    }

    public record Growth(LocalDate from, LocalDate to, int companies, BigDecimal sampleWeight,
                         BigDecimal revenueCagr, BigDecimal profitCagr) {}

    public record Volume(LocalDate date, String source, BigDecimal volumeVsPrevious20,
                         BigDecimal closeChange, BigDecimal amount, BigDecimal turnoverRate) {}

    public record Benchmark(String code, String label, LocalDate from, LocalDate to,
                            BigDecimal etfReturnPct, BigDecimal benchmarkReturnPct,
                            BigDecimal relativePctPoints) {}

    public record Gold(Boolean lowPrice, FredRates.GoldComparison macro) {}

    public record View(Boolean lowPrice, boolean candidate, Earnings earnings, Volume volume,
                       FredRates.Comparison usRates, Benchmark benchmark, Gold gold) {
        public static View of(Boolean lowPrice, Earnings earnings, Volume volume,
                              FredRates.Comparison usRates, Benchmark benchmark) {
            return new View(lowPrice, Boolean.TRUE.equals(lowPrice) && earnings.supported()
                    && !earnings.sustainedContraction(), earnings, volume, usRates, benchmark, null);
        }
    }

    public Map<String, Earnings> earnings(List<String> codes, LocalDate asOf) {
        List<String> indexCodes = codes.stream().filter(code -> code != null && !code.isBlank())
                .distinct().toList();
        if (indexCodes.isEmpty()) return Map.of();
        try {
            if (!schemaGuard.isReady()) return unavailable(indexCodes, "成分股数据仓库暂不可用");
            Map<String, List<ConstituentEarnings>> byIndex = repository.constituentEarnings(indexCodes, asOf)
                    .stream().collect(Collectors.groupingBy(ConstituentEarnings::indexCode));
            Map<String, Earnings> results = new HashMap<>();
            for (String code : indexCodes) {
                results.put(code, summarize(byIndex.getOrDefault(code, List.of()), asOf));
            }
            return results;
        } catch (DataAccessException ex) {
            log.warn("读取 ETF 成分股财报失败，指数数目={}", indexCodes.size(), ex);
            return unavailable(indexCodes, "本次读取成分股财报失败");
        }
    }

    public record StockWarehouseData(List<FinancialReport> financials, List<ValuationPoint> valuations) {
        public static final StockWarehouseData EMPTY = new StockWarehouseData(List.of(), List.of());
    }

    /**
     * 批量读取数据仓库 {@code md_price_daily} 中的 ETF 前复权长日线（按同源选源，绝不混源）。
     *
     * <p>仓库未就绪或读库异常时返回空 Map，不影响低估精选主链路。
     */
    public Map<String, List<PricePositionCalculator.Bar>> warehouseEtfBars(
            List<String> etfCodes, LocalDate from, int limit) {
        return warehouseBarsByPrefix(etfCodes, "ETF:", from, limit);
    }

    /**
     * 批量读取数据仓库 {@code md_price_daily} 中的个股前复权长日线（按同源选源，绝不混源）。
     *
     * <p>用于短名单个股在命中新鲜本地长日线时免去东财实时日线外呼；仓库未就绪或读库异常时返回空 Map。
     */
    public Map<String, List<PricePositionCalculator.Bar>> warehouseStockBars(
            List<String> stockCodes, LocalDate from, int limit) {
        return warehouseBarsByPrefix(stockCodes, "STOCK:", from, limit);
    }

    /**
     * 将低估精选实时拉回的短名单个股前复权日线顺手沉淀进 {@code md_price_daily}，供后续筛选与代码查询复用。
     *
     * <p>严格遵守单源锁：若该标的在 {@code md_price_daily} 已存在其它 source，绝不混写；
     * 写库异常静默降级，绝不中断筛选主链路。
     */
    public int saveWarehouseStockBars(String stockCode, List<PricePositionCalculator.Bar> bars, String provider) {
        if (stockCode == null || stockCode.isBlank() || bars == null || bars.size() < 60) {
            return 0;
        }
        try {
            if (!schemaGuard.isReady()) {
                return 0;
            }
            String code = stockCode.trim();
            String source = AltQuoteSource.PROVIDER_TENCENT.equals(provider)
                    ? "tencent-kline"
                    : "eastmoney-kline";
            String instrumentKey = "STOCK:" + code;
            List<String> existingSources = repository.existingPriceSources(instrumentKey, EtfPriceSeriesSelector.QFQ);
            if (existingSources != null && !existingSources.isEmpty() && !existingSources.contains(source)) {
                return 0;
            }
            LocalDateTime fetchedAt = LocalDateTime.now(SHANGHAI);
            String market = code.startsWith("6") ? "SH"
                    : (code.startsWith("4") || code.startsWith("8") || code.startsWith("92")) ? "BJ" : "SZ";
            repository.upsertInstrument(new WarehouseRows.Instrument(
                    instrumentKey, "STOCK", market, code, null, null, null, null, null,
                    null, "ACTIVE", "eastmoney", fetchedAt));
            List<PriceBar> rows = new ArrayList<>(bars.size());
            for (PricePositionCalculator.Bar bar : bars) {
                if (bar == null || bar.date() == null || bar.close() == null || bar.close().signum() <= 0) {
                    continue;
                }
                rows.add(new PriceBar(
                        instrumentKey, bar.date(), EtfPriceSeriesSelector.QFQ,
                        null, null, null, bar.close(),
                        null, null, null, null, source, fetchedAt));
            }
            if (rows.isEmpty()) {
                return 0;
            }
            repository.upsertPrices(rows);
            return rows.size();
        } catch (RuntimeException ex) {
            log.debug("回写短名单个股日线到仓库跳过 code={}：{}", stockCode, ex.toString());
            return 0;
        }
    }

    private Map<String, List<PricePositionCalculator.Bar>> warehouseBarsByPrefix(
            List<String> rawCodes, String prefix, LocalDate from, int limit) {
        if (rawCodes == null || rawCodes.isEmpty() || from == null) return Map.of();
        try {
            if (!schemaGuard.isReady()) return Map.of();
            List<String> instrumentCodes = rawCodes.stream()
                    .filter(code -> code != null && !code.isBlank())
                    .map(code -> prefix + code.trim())
                    .distinct()
                    .toList();
            if (instrumentCodes.isEmpty()) return Map.of();
            Map<String, List<EtfPriceSeriesSelector.Point>> byCode = new HashMap<>();
            for (PriceBar row : repository.pricesFromBatch(instrumentCodes, EtfPriceSeriesSelector.QFQ, from)) {
                if (row.instrumentCode() == null || !row.instrumentCode().startsWith(prefix)) continue;
                String rawCode = row.instrumentCode().substring(prefix.length());
                byCode.computeIfAbsent(rawCode, k -> new java.util.ArrayList<>())
                        .add(new EtfPriceSeriesSelector.Point(
                                row.tradeDate(), row.closePrice(), row.source(), row.adjType()));
            }
            Map<String, List<PricePositionCalculator.Bar>> out = new HashMap<>();
            byCode.forEach((code, points) -> {
                List<PricePositionCalculator.Bar> selected = EtfPriceSeriesSelector.select(points, limit);
                if (!selected.isEmpty()) out.put(code, selected);
            });
            return out;
        } catch (DataAccessException ex) {
            log.warn("读取数据仓库 {} 长日线失败，退回常规链路：{}", prefix, ex.toString());
            return Map.of();
        }
    }

    /**
     * 批量读取短名单个股的本地仓库多期财报与同源估值历史（零外呼，严格防前视）。
     *
     * <p>估值序列仅读 {@code eastmoney-valueanalysis}，严禁与行情快照 {@code f115} 混用。
     * 仓库未就绪或读库异常时返回空 Map，由上层按「待同步」降级展示。
     */
    public Map<String, StockWarehouseData> warehouseStockData(List<String> stockCodes, LocalDate asOf) {
        if (stockCodes == null || stockCodes.isEmpty() || asOf == null) return Map.of();
        try {
            if (!schemaGuard.isReady()) return Map.of();
            List<String> distinct = stockCodes.stream()
                    .filter(code -> code != null && !code.isBlank())
                    .map(String::trim)
                    .distinct()
                    .toList();
            if (distinct.isEmpty()) return Map.of();

            Map<String, List<FinancialReport>> finByCode = new HashMap<>();
            Map<String, Map<LocalDate, FinancialReport>> dedupFin = new HashMap<>();
            for (FinancialReport r : repository.financialsAvailableAsOfBatch(distinct, asOf, asOf.minusYears(6))) {
                if (r.stockCode() == null || r.reportDate() == null) continue;
                dedupFin.computeIfAbsent(r.stockCode(), k -> new LinkedHashMap<>())
                        .putIfAbsent(r.reportDate(), r);
            }
            dedupFin.forEach((code, byDate) -> finByCode.put(code, List.copyOf(byDate.values())));

            List<String> instrumentCodes = distinct.stream().map(c -> "STOCK:" + c).toList();
            Map<String, List<ValuationPoint>> valByCode = new HashMap<>();
            for (ValuationPoint v : repository.valuationSeriesBatch(
                    instrumentCodes, StockProspectRules.VALUATION_SOURCE, asOf.minusYears(10))) {
                if (v.instrumentCode() == null || !v.instrumentCode().startsWith("STOCK:")) continue;
                String code = v.instrumentCode().substring("STOCK:".length());
                valByCode.computeIfAbsent(code, k -> new java.util.ArrayList<>()).add(v);
            }

            Map<String, StockWarehouseData> out = new HashMap<>();
            for (String code : distinct) {
                List<FinancialReport> fins = finByCode.getOrDefault(code, List.of());
                List<ValuationPoint> vals = valByCode.getOrDefault(code, List.of());
                if (!fins.isEmpty() || !vals.isEmpty()) {
                    out.put(code, new StockWarehouseData(fins, List.copyOf(vals)));
                }
            }
            return out;
        } catch (DataAccessException ex) {
            log.warn("批量读取个股仓库财报与估值历史失败，将按待同步展示：{}", ex.toString());
            return Map.of();
        }
    }

    /**
     * 为低估精选最终入选但尚未入仓的少量个股，按需直连 {@code datacenter-web} 补齐多期财报与同源 PE 历史并落库。
     *
     * <p>严格遵守两条纪律：
     * <ol>
     *   <li>仅在 {@code eastmoney-datacenter} 未处于冷却期、且受 {@code maxLiveFetches} 严格限额时触发；</li>
     *   <li>一旦遇到限流立即记 {@code PROVIDER_EASTMONEY_DATACENTER} 冷却并中止后续补齐，绝不自动重试。</li>
     * </ol>
     */
    public Map<String, StockWarehouseData> backfillMissingStockData(
            List<StockRow> candidates,
            Map<String, StockWarehouseData> existing,
            List<String> allShortCodes,
            LocalDate asOf,
            int maxLiveFetches) {
        Map<String, StockWarehouseData> base = existing == null ? Map.of() : existing;
        if (candidates == null || candidates.isEmpty() || maxLiveFetches <= 0 || asOf == null) {
            return base;
        }
        if (stockFinancialClient == null && stockValuationClient == null) {
            return base;
        }
        try {
            if (!schemaGuard.isReady()) {
                return base;
            }
        } catch (RuntimeException ex) {
            return base;
        }
        if (inDatacenterCooldown()) {
            return base;
        }

        long nowMs = System.currentTimeMillis();
        long deadlineMs = nowMs + BACKFILL_TIME_BUDGET_MS;
        LocalDateTime fetchedAt = LocalDateTime.now(SHANGHAI);
        Set<String> seen = new LinkedHashSet<>();
        int attempted = 0;
        boolean updatedAny = false;

        for (StockRow row : candidates) {
            if (row == null || row.getCode() == null || !seen.add(row.getCode())) {
                continue;
            }
            if (attempted >= maxLiveFetches || inDatacenterCooldown() || System.currentTimeMillis() >= deadlineMs) {
                break;
            }
            String code = row.getCode().trim();
            Long skipUntil = backfillSkipUntil.get(code);
            if (skipUntil != null && skipUntil > nowMs) {
                continue;
            }

            StockWarehouseData current = base.get(code);
            List<FinancialReport> fins = current == null || current.financials() == null
                    ? List.of() : current.financials();
            List<ValuationPoint> vals = current == null || current.valuations() == null
                    ? List.of() : current.valuations();

            boolean needFin = stockFinancialClient != null && needsFinancialBackfill(fins, asOf);
            boolean needVal = stockValuationClient != null && needsValuationBackfill(vals, asOf);
            if (!needFin && !needVal) {
                continue;
            }

            attempted++;
            upsertStockInstrumentQuietly(row, code, fetchedAt);

            boolean finFailed = false;
            boolean valFailed = false;
            if (needFin) {
                try {
                    StockFinancialClient.Outcome outcome = stockFinancialClient.fetchReports(code);
                    if (outcome != null && outcome.ok()) {
                        repository.upsertFinancials(outcome.reports());
                        updatedAny = true;
                        log.info("低估精选按需补齐个股多期财报：code={} periods={}", code, outcome.reports().size());
                    } else {
                        finFailed = true;
                    }
                } catch (MarketDataException.MarketDataRateLimitedException e) {
                    enterDatacenterCooldown();
                    log.warn("低估精选补齐个股财报触发限流，已进冷却 code={}", code);
                    break;
                } catch (RuntimeException e) {
                    finFailed = true;
                    log.warn("低估精选补齐个股财报失败 code={}：{}", code, MarketDataClient.shortReason(e));
                }
            }

            if (needVal && !inDatacenterCooldown()) {
                try {
                    StockValuationClient.History history = stockValuationClient.fetchHistory(code);
                    if (history != null && history.ok() && !history.points().isEmpty()) {
                        List<ValuationPoint> points = new ArrayList<>(history.points().size());
                        String instrumentKey = "STOCK:" + code;
                        for (StockValuationClient.Point p : history.points()) {
                            if (p == null || p.tradeDate() == null) continue;
                            if (p.peTtm() == null && p.pbMrq() == null && p.closePrice() == null) continue;
                            points.add(new ValuationPoint(
                                    instrumentKey, p.tradeDate(), p.peTtm(), p.pbMrq(),
                                    null, null, p.closePrice(), null,
                                    StockProspectRules.VALUATION_SOURCE, fetchedAt));
                        }
                        if (!points.isEmpty()) {
                            repository.upsertValuations(points);
                            updatedAny = true;
                            log.info("低估精选按需补齐个股估值历史：code={} days={}", code, points.size());
                        } else {
                            valFailed = true;
                        }
                    } else {
                        valFailed = true;
                    }
                } catch (MarketDataException.MarketDataRateLimitedException e) {
                    enterDatacenterCooldown();
                    log.warn("低估精选补齐个股估值历史触发限流，已进冷却 code={}", code);
                    break;
                } catch (RuntimeException e) {
                    valFailed = true;
                    log.warn("低估精选补齐个股估值历史失败 code={}：{}", code, MarketDataClient.shortReason(e));
                }
            }

            if ((!needFin || finFailed) && (!needVal || valFailed)) {
                if (backfillSkipUntil.size() >= 500) {
                    backfillSkipUntil.entrySet().removeIf(e -> e.getValue() <= nowMs);
                    if (backfillSkipUntil.size() >= 500) backfillSkipUntil.clear();
                }
                backfillSkipUntil.put(code, nowMs + BACKFILL_SKIP_TTL_MS);
            }
        }

        if (!updatedAny) {
            return base;
        }
        List<String> queryCodes = (allShortCodes == null || allShortCodes.isEmpty())
                ? new ArrayList<>(seen)
                : allShortCodes;
        Map<String, StockWarehouseData> refreshed = warehouseStockData(queryCodes, asOf);
        return refreshed.isEmpty() ? base : refreshed;
    }

    private boolean inDatacenterCooldown() {
        return cache != null && (cache.inCooldown(MarketDataClient.PROVIDER_EASTMONEY)
                || cache.inCooldown(MarketDataClient.PROVIDER_EASTMONEY_DATACENTER));
    }

    private void enterDatacenterCooldown() {
        if (cache != null) {
            cache.enterCooldown(MarketDataClient.PROVIDER_EASTMONEY_DATACENTER);
        }
    }

    private static boolean needsFinancialBackfill(List<FinancialReport> fins, LocalDate asOf) {
        if (fins == null || fins.size() < 4) {
            return true;
        }
        FinancialReport latest = fins.get(0);
        if (latest.reportDate() == null || latest.reportDate().isBefore(asOf.minusMonths(9))) {
            return true;
        }
        return latest.totalAssets() != null
                && latest.currentAssets() == null
                && latest.currentLiabilities() == null;
    }

    private static boolean needsValuationBackfill(List<ValuationPoint> vals, LocalDate asOf) {
        if (vals == null || vals.size() < 60) {
            return true;
        }
        ValuationPoint latest = vals.get(vals.size() - 1);
        return latest.tradeDate() == null || latest.tradeDate().isBefore(asOf.minusDays(14));
    }

    private void upsertStockInstrumentQuietly(StockRow row, String code, LocalDateTime fetchedAt) {
        try {
            String market = code.startsWith("6") ? "SH"
                    : (code.startsWith("4") || code.startsWith("8") || code.startsWith("92")) ? "BJ" : "SZ";
            repository.upsertInstrument(new WarehouseRows.Instrument(
                    "STOCK:" + code, "STOCK", market, code,
                    row.getName(), null, row.getIndustry(), null, null,
                    row.getListDate(), "ACTIVE", "eastmoney", fetchedAt));
        } catch (RuntimeException ex) {
            log.debug("写入个股主表记录跳过 code={}：{}", code, ex.toString());
        }
    }

    private static Map<String, Earnings> unavailable(List<String> indexCodes, String note) {
        return indexCodes.stream().collect(Collectors.toMap(Function.identity(), code -> missing(note)));
    }

    public static Earnings missing(String note) {
        return new Earnings("UNCONFIRMED", null, null, 0, null, null, null, null, null, note, null);
    }

    static Earnings summarize(List<ConstituentEarnings> rows, LocalDate asOf) {
        if (rows.isEmpty()) return missing("暂无带权重的指数成分股数据");
        LocalDate holdingsDate = rows.get(0).holdingsDate();
        if (holdingsDate.isBefore(asOf.minusMonths(6))) {
            return new Earnings("UNCONFIRMED", holdingsDate, null, 0, null, null,
                    null, null, null, "成分权重距评估日超过六个月", null);
        }

        Map<String, BigDecimal> weights = new HashMap<>();
        Map<LocalDate, Map<String, ConstituentEarnings>> byPeriod = new TreeMap<>(Comparator.reverseOrder());
        for (ConstituentEarnings row : rows) {
            weights.putIfAbsent(row.stockCode(), row.weight());
            if (row.reportDate() != null) {
                byPeriod.computeIfAbsent(row.reportDate(), date -> new LinkedHashMap<>())
                        .putIfAbsent(row.stockCode(), row);
            }
        }
        BigDecimal knownWeight = weights.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add);
        if (knownWeight.compareTo(HUNDRED) > 0) {
            return missing("成分权重口径不一致，合计超过 100%");
        }
        Earnings insufficient = new Earnings("UNCONFIRMED", holdingsDate, null, 0, null, knownWeight,
                null, null, null, "缺少同时披露营收和归母净利润同比的成分股财报", null);
        boolean recordedCoverage = false;
        for (var period : byPeriod.entrySet()) {
            LocalDate reportDate = period.getKey();
            if (reportDate.isBefore(asOf.minusMonths(9))) break;
            var sample = period.getValue().values().stream()
                    .filter(row -> row.revenueYoy() != null && row.profitYoy() != null && row.profit() != null)
                    .toList();
            BigDecimal weight = sample.stream().map(ConstituentEarnings::weight)
                    .reduce(BigDecimal.ZERO, BigDecimal::add);
            if (!enoughCoverage(sample.size(), weight, knownWeight)) {
                if (!recordedCoverage) {
                    insufficient = new Earnings("UNCONFIRMED", holdingsDate, period.getKey(),
                            sample.size(), weight, knownWeight, null, null, null,
                            "同一期财报的可用成分股数量或权重不足", null);
                    recordedCoverage = true;
                }
                continue;
            }
            BigDecimal revenue = BigDecimal.ZERO;
            BigDecimal profit = BigDecimal.ZERO;
            BigDecimal resilient = BigDecimal.ZERO;
            BigDecimal roeWeightedSum = BigDecimal.ZERO;
            BigDecimal roeWeight = BigDecimal.ZERO;
            int roeCount = 0;
            BigDecimal roeAnnualFactor = annualizeFactor(reportDate);
            for (ConstituentEarnings row : sample) {
                revenue = revenue.add(row.revenueYoy().multiply(row.weight()));
                profit = profit.add(row.profitYoy().multiply(row.weight()));
                if (row.profit().signum() > 0 && row.profitYoy().signum() >= 0) {
                    resilient = resilient.add(row.weight());
                }
                if (row.roe() != null && roeAnnualFactor != null) {
                    BigDecimal annRoe = row.roe().multiply(roeAnnualFactor);
                    roeWeightedSum = roeWeightedSum.add(annRoe.multiply(row.weight()));
                    roeWeight = roeWeight.add(row.weight());
                    roeCount++;
                }
            }
            BigDecimal weightedRoe = null;
            BigDecimal roeSampleWeight = null;
            if (enoughCoverage(roeCount, roeWeight, knownWeight)) {
                weightedRoe = divide(roeWeightedSum, roeWeight);
                roeSampleWeight = roeWeight.setScale(2, RoundingMode.HALF_UP);
            }
            boolean supported = revenue.signum() >= 0 && profit.signum() >= 0
                    && resilient.multiply(HUNDRED).compareTo(weight.multiply(SUPPORT_SHARE)) >= 0;
            return new Earnings(supported ? "SUPPORTED" : "WEAK_OR_MIXED",
                    holdingsDate, reportDate, sample.size(), weight, knownWeight,
                    divide(revenue, weight), divide(profit, weight),
                    divide(resilient.multiply(HUNDRED), weight),
                    "按当前指数权重计算成分样本同比增速，财报期与指数权重日期各自列出",
                    growth(sample, reportDate, byPeriod.get(reportDate.minusYears(3)), knownWeight),
                    weightedRoe, roeSampleWeight);
        }
        return insufficient;
    }

    private static BigDecimal annualizeFactor(LocalDate reportDate) {
        if (reportDate == null) return null;
        return switch (reportDate.getMonthValue()) {
            case 12 -> BigDecimal.ONE;
            case 9 -> BigDecimal.valueOf(4).divide(BigDecimal.valueOf(3), 6, RoundingMode.HALF_UP);
            case 6 -> BigDecimal.valueOf(2);
            case 3 -> BigDecimal.valueOf(4);
            default -> null;
        };
    }

    private static boolean enoughCoverage(int companies, BigDecimal weight, BigDecimal knownWeight) {
        return companies >= 3 && weight.compareTo(MIN_INDEX_WEIGHT) >= 0
                && weight.multiply(HUNDRED).compareTo(knownWeight.multiply(SUPPORT_SHARE)) >= 0;
    }

    private static Growth growth(List<ConstituentEarnings> current, LocalDate period,
                                 Map<String, ConstituentEarnings> baseline, BigDecimal knownWeight) {
        if (baseline == null) return null;
        BigDecimal weight = BigDecimal.ZERO;
        BigDecimal revenue = BigDecimal.ZERO;
        BigDecimal profit = BigDecimal.ZERO;
        int count = 0;
        for (ConstituentEarnings row : current) {
            ConstituentEarnings earlier = baseline.get(row.stockCode());
            if (earlier == null || !positive(earlier.revenue()) || !positive(row.revenue())
                    || !positive(earlier.profit()) || !positive(row.profit())) continue;
            count++;
            weight = weight.add(row.weight());
            revenue = revenue.add(cagr(row.revenue(), earlier.revenue()).multiply(row.weight()));
            profit = profit.add(cagr(row.profit(), earlier.profit()).multiply(row.weight()));
        }
        return enoughCoverage(count, weight, knownWeight)
                ? new Growth(period.minusYears(3), period, count, weight,
                        divide(revenue, weight), divide(profit, weight)) : null;
    }

    private static BigDecimal cagr(BigDecimal value, BigDecimal baseline) {
        return BigDecimal.valueOf((Math.cbrt(value.doubleValue() / baseline.doubleValue()) - 1) * 100);
    }

    public static Boolean lowPrice(PricePosition position, LocalDate asOf) {
        if (position == null || !position.isAvailable() || position.getBarCount() < 200
                || position.getLastTradeDate().isAfter(asOf)
                || position.getLastTradeDate().isBefore(asOf.minusDays(7))) return null;
        return position.getPricePercentile().compareTo(BigDecimal.valueOf(30)) <= 0
                && position.getDrawdownFromHigh().compareTo(BigDecimal.TEN) >= 0;
    }

    public static LocalDate completedDay(LocalDateTime shanghaiTime) {
        LocalDate day = shanghaiTime.toLocalDate();
        return shanghaiTime.toLocalTime().isBefore(LocalTime.of(15, 0)) ? day.minusDays(1) : day;
    }

    public static Volume volume(List<PriceBar> input, LocalDate asOf) {
        if (input == null) return null;
        List<PriceBar> bars = datedBars(input, asOf);
        if (bars.isEmpty()) return null;
        PriceBar last = bars.get(bars.size() - 1);
        if (last.tradeDate().isBefore(asOf.minusDays(7))) return null;
        BigDecimal ratio = null;
        BigDecimal change = null;
        if (bars.size() >= 2) {
            PriceBar previous = bars.get(bars.size() - 2);
            change = divide(last.closePrice().subtract(previous.closePrice()).multiply(HUNDRED),
                    previous.closePrice());
        }
        if (bars.size() >= 21 && positive(last.volume()) && last.source() != null) {
            List<PriceBar> window = bars.subList(bars.size() - 21, bars.size());
            if (window.stream().allMatch(b -> last.source().equals(b.source()) && positive(b.volume()))) {
                BigDecimal sum = window.subList(0, 20).stream().map(PriceBar::volume)
                        .reduce(BigDecimal.ZERO, BigDecimal::add);
                ratio = divide(last.volume().multiply(BigDecimal.valueOf(20)), sum);
            }
        }
        return new Volume(last.tradeDate(), last.source(), ratio, change, last.amount(), last.turnoverRate());
    }

    public static FredRates.Comparison compareUsRates(FredRates fredRates, List<PriceBar> prices,
                                                     LocalDate asOf) {
        var window = recentWindow(prices, asOf);
        if (window.isEmpty()) return null;
        return fredRates.compare(asOf, window.get(0).tradeDate(), window.get(1).tradeDate(),
                priceReturn(window.get(0), window.get(1)));
    }

    public static View gold(FredRates fredRates, List<PriceBar> prices, List<PriceBar> volumePrices,
                            LocalDate completedDay, LocalDate today) {
        List<PriceBar> bars = datedBars(prices, completedDay);
        Boolean lowPrice = lowPrice(PricePositionCalculator.compute(bars.stream()
                .map(bar -> new PricePositionCalculator.Bar(bar.tradeDate(), bar.closePrice())).toList()), today);
        var window = recentWindow(bars, completedDay);
        var macro = window.isEmpty() ? null : fredRates.compareGold(completedDay,
                window.get(0).tradeDate(), window.get(1).tradeDate(), priceReturn(window.get(0), window.get(1)));
        return new View(lowPrice, false, missing("黄金不适用成分股盈利分析"),
                volume(volumePrices, completedDay), null, null, new Gold(lowPrice, macro));
    }

    public static Benchmark compareBenchmark(String code, String label, List<PriceBar> prices,
                                             List<PriceBar> benchmark, LocalDate asOf) {
        var window = recentWindow(prices, asOf);
        if (window.isEmpty()) return null;
        LocalDate from = window.get(0).tradeDate();
        LocalDate to = window.get(1).tradeDate();
        var endpoints = datedBars(benchmark, asOf).stream()
                .filter(bar -> bar.tradeDate().equals(from) || bar.tradeDate().equals(to)).toList();
        if (endpoints.size() != 2 || endpoints.get(0).source() == null
                || !endpoints.get(0).source().equals(endpoints.get(1).source())) return null;
        BigDecimal etfReturn = priceReturn(window.get(0), window.get(1));
        BigDecimal benchmarkReturn = priceReturn(endpoints.get(0), endpoints.get(1));
        return new Benchmark(code, label, from, to, etfReturn, benchmarkReturn,
                etfReturn.subtract(benchmarkReturn));
    }

    private static List<PriceBar> recentWindow(List<PriceBar> prices, LocalDate asOf) {
        List<PriceBar> bars = datedBars(prices, asOf);
        if (bars.size() < 21) return List.of();
        PriceBar last = bars.get(bars.size() - 1);
        PriceBar first = bars.get(bars.size() - 21);
        if (last.tradeDate().isBefore(asOf.minusDays(7))
                || first.tradeDate().isBefore(last.tradeDate().minusDays(45))
                || first.source() == null || !first.source().equals(last.source())) return List.of();
        return List.of(first, last);
    }

    private static BigDecimal priceReturn(PriceBar first, PriceBar last) {
        return divide(last.closePrice().subtract(first.closePrice()).multiply(HUNDRED), first.closePrice());
    }

    private static List<PriceBar> datedBars(List<PriceBar> input, LocalDate asOf) {
        Map<LocalDate, PriceBar> byDate = new TreeMap<>();
        for (PriceBar bar : input) {
            if (bar.tradeDate() != null && !bar.tradeDate().isAfter(asOf) && positive(bar.closePrice())) {
                byDate.putIfAbsent(bar.tradeDate(), bar);
            }
        }
        return List.copyOf(byDate.values());
    }

    private static boolean positive(BigDecimal value) {
        return value != null && value.signum() > 0;
    }

    private static BigDecimal divide(BigDecimal numerator, BigDecimal denominator) {
        return numerator.divide(denominator, 2, RoundingMode.HALF_UP);
    }
}

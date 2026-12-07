package com.ai.daily.screener;

import com.ai.daily.entity.EtfPriceHistory;
import com.ai.daily.screener.v2.EtfLiveKlineService;
import com.ai.daily.service.EtfPriceHistoryService;
import com.ai.daily.warehouse.InstrumentCode;
import com.ai.daily.warehouse.WarehouseRepository;
import com.ai.daily.warehouse.WarehouseRows;
import com.ai.daily.warehouse.WarehouseSchemaGuard;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestTemplate;

import java.math.BigDecimal;
import java.net.URI;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 指数池数据自愈预热协调器：单后端运行或容器刚拉起（尚未到每日 16:30/17:00 批处理）时，
 * 在后台以低频守限速方式自动补齐池内 ETF 5 年长日线、指数前十大成分权重（中证 {@code top10new} + 天天基金 {@code jjcc}）
 * 以及缺失成分股的多期财报。
 *
 * <p><b>幂等且零抢占</b>：仅对本地库中尚未满 1250 根长日线或尚未达到 60% 财报权重覆盖的指数做差量补齐；
 * 已就绪的库在启动时零外部请求。任何源一旦遇到限流立即记该源冷却并停手，绝不重试。
 */
@Slf4j
@Component
public class PoolDataWarmupRunner implements ApplicationListener<ApplicationReadyEvent> {

    static final String SOURCE_CSINDEX_TOP10 = "csindex-top10";
    static final String SOURCE_CSINDEX_PROFILE = "csindex";
    static final String SOURCE_FUND_JJCC = "eastmoney-fund-jjcc";

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final int MIN_FIVE_YEAR_BARS = 1250;
    private static final int DB_LOOKBACK_DAYS = 2000;
    private static final String CSINDEX_TOP10_URL = "https://www.csindex.com.cn/csindex-home/index/weight/top10new/";
    private static final String CSINDEX_REFERER = "https://www.csindex.com.cn/";
    private static final String FUND_JJCC_URL = "https://fundf10.eastmoney.com/FundArchivesDatas.aspx?type=jjcc&topline=10&code=";
    private static final String FUND_REFERER = "https://fundf10.eastmoney.com/";

    private static final Pattern JJCC_AS_OF = Pattern.compile("截止至[\\s\\S]{0,80}?(\\d{4}-\\d{2}-\\d{2})");
    private static final Pattern FIRST_TABLE = Pattern.compile("(?is)<table[^>]*>(.*?)</table>");
    private static final Pattern TABLE_ROW = Pattern.compile("(?is)<tr[^>]*>(.*?)</tr>");
    private static final Pattern TABLE_CELL = Pattern.compile("(?is)<t[hd][^>]*>(.*?)</t[hd]>");
    private static final Pattern HTML_TAGS = Pattern.compile("<[^>]+>");
    private static final Pattern ASHARE_CODE = Pattern.compile("^(?:00|30|60|68|43|83|87|92)\\d{4}$");

    private final IndexFundPool indexPool;
    private final EtfPriceHistoryService etfPriceHistoryService;
    private final EtfLiveKlineService etfLiveKlineService;
    private final WarehouseRepository repository;
    private final WarehouseSchemaGuard schemaGuard;
    private final StockFinancialClient stockFinancialClient;
    private final ScreenerCache cache;
    private final RestTemplate restTemplate;
    private final ScheduledExecutorService scheduler;
    private final AtomicBoolean running = new AtomicBoolean(false);

    @Value("${warehouse.pool-warmup-enabled:true}")
    private boolean enabled = true;

    @Value("${warehouse.pool-warmup-delay-seconds:8}")
    private int delaySeconds = 8;

    @Value("${warehouse.pool-warmup-earnings-limit:25}")
    private int earningsLimit = 25;

    public PoolDataWarmupRunner(
            IndexFundPool indexPool,
            EtfPriceHistoryService etfPriceHistoryService,
            EtfLiveKlineService etfLiveKlineService,
            WarehouseRepository repository,
            WarehouseSchemaGuard schemaGuard,
            StockFinancialClient stockFinancialClient,
            ScreenerCache cache,
            @Qualifier("marketRestTemplate") RestTemplate restTemplate) {
        this.indexPool = indexPool;
        this.etfPriceHistoryService = etfPriceHistoryService;
        this.etfLiveKlineService = etfLiveKlineService;
        this.repository = repository;
        this.schemaGuard = schemaGuard;
        this.stockFinancialClient = stockFinancialClient;
        this.cache = cache;
        this.restTemplate = restTemplate;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "pool-data-warmup");
            t.setDaemon(true);
            return t;
        });
    }

    @Override
    public void onApplicationEvent(ApplicationReadyEvent event) {
        if (!enabled) {
            return;
        }
        int initialDelay = Math.max(1, delaySeconds);
        scheduler.scheduleWithFixedDelay(this::safeRunWarmup, initialDelay, 6 * 3600L, TimeUnit.SECONDS);
    }

    @PreDestroy
    void shutdown() {
        scheduler.shutdownNow();
    }

    private void safeRunWarmup() {
        if (!enabled || !running.compareAndSet(false, true)) {
            return;
        }
        try {
            runWarmupPass(LocalDate.now(SHANGHAI));
        } catch (Exception e) {
            log.warn("指数池后台数据自愈预热中止：{}", e.toString());
        } finally {
            running.set(false);
        }
    }

    void runWarmupPass(LocalDate today) {
        int backfilledEtf = warmPoolEtfLongKlines(today);
        if (!isWarehouseReady()) {
            if (backfilledEtf > 0) {
                log.info("指数池预热完成：回填 ETF 5年长日线 {} 只（数据仓库表未就绪，跳过成分股预热）", backfilledEtf);
            }
            return;
        }
        int syncedIndices = warmMissingIndexConstituents(today);
        int syncedStocks = warmMissingConstituentEarnings(today);
        if (backfilledEtf > 0 || syncedIndices > 0 || syncedStocks > 0) {
            log.info("指数池预热完成：ETF 长日线 +{} 只，指数成分权重 +{} 个，成分股多期财报 +{} 只",
                    backfilledEtf, syncedIndices, syncedStocks);
        }
    }

    private boolean isWarehouseReady() {
        try {
            return schemaGuard != null && schemaGuard.isReady();
        } catch (RuntimeException e) {
            return false;
        }
    }

    private int warmPoolEtfLongKlines(LocalDate today) {
        List<IndexFundPool.Fund> funds = indexPool.withEtf();
        if (funds.isEmpty() || cache.inCooldown(AltQuoteSource.PROVIDER_TENCENT)) {
            return 0;
        }
        List<String> codes = funds.stream().map(IndexFundPool.Fund::etfCode).toList();
        Map<String, List<EtfPriceHistory>> byCode;
        try {
            byCode = etfPriceHistoryService
                    .latestBatch(codes, today.minusDays(DB_LOOKBACK_DAYS), EtfPriceHistoryService.QFQ)
                    .stream()
                    .collect(Collectors.groupingBy(EtfPriceHistory::getFundCode));
        } catch (RuntimeException e) {
            log.warn("指数池 ETF 日线深度检查失败：{}", e.toString());
            return 0;
        }

        int backfilled = 0;
        LocalDate truncationHorizon = today.minusDays(1450);
        for (IndexFundPool.Fund fund : funds) {
            if (Thread.currentThread().isInterrupted() || cache.inCooldown(AltQuoteSource.PROVIDER_TENCENT)) {
                break;
            }
            List<EtfPriceHistory> rows = byCode.getOrDefault(fund.etfCode(), List.of());
            List<EtfPriceSeriesSelector.Point> points = new ArrayList<>(rows.size());
            for (EtfPriceHistory r : rows) {
                points.add(new EtfPriceSeriesSelector.Point(
                        r.getTradeDate(), r.getClose(), r.getSource(), r.getAdjustmentType()));
            }
            List<PricePositionCalculator.Bar> selected = EtfPriceSeriesSelector.select(points, 2000);
            if (selected.size() >= MIN_FIVE_YEAR_BARS) {
                continue;
            }
            // 若本地虽不足 1250 根，但最早一根不是卡在 ~800 根（约 3.2 年）分页截断处且明显短于 750 根，说明该 ETF 本身成立较晚，无需每轮重翻
            if (!selected.isEmpty() && selected.size() < 750
                    && selected.get(0).date() != null
                    && selected.get(0).date().isAfter(today.minusDays(1150))) {
                continue;
            }
            if (!selected.isEmpty() && selected.get(0).date() != null
                    && selected.get(0).date().isBefore(truncationHorizon)) {
                continue;
            }
            String market = Integer.valueOf(1).equals(fund.market()) ? "SH" : "SZ";
            List<WarehouseRows.PriceBar> fetched = etfLiveKlineService.fetchAndStore(
                    InstrumentCode.etf(fund.etfCode(), market), fund.etfName(), true);
            if (fetched.size() > selected.size()) {
                backfilled++;
            }
        }
        return backfilled;
    }

    private int warmMissingIndexConstituents(LocalDate today) {
        List<IndexFundPool.Fund> domestic = indexPool.funds().stream()
                .filter(f -> !"overseas".equalsIgnoreCase(f.category()))
                .toList();
        if (domestic.isEmpty()) {
            return 0;
        }
        List<String> codes = domestic.stream().map(IndexFundPool.Fund::indexCode).toList();
        Map<String, List<WarehouseRepository.ConstituentEarnings>> existingByIndex =
                repository.constituentEarnings(codes, today).stream()
                        .collect(Collectors.groupingBy(WarehouseRepository.ConstituentEarnings::indexCode));

        LocalDateTime fetchedAt = LocalDateTime.now(SHANGHAI);
        int synced = 0;
        for (IndexFundPool.Fund fund : domestic) {
            if (Thread.currentThread().isInterrupted()) {
                break;
            }
            List<WarehouseRepository.ConstituentEarnings> current =
                    existingByIndex.getOrDefault(fund.indexCode(), List.of());
            if (!current.isEmpty()
                    && current.get(0).holdingsDate() != null
                    && !current.get(0).holdingsDate().isBefore(today.minusMonths(5))) {
                continue;
            }
            upsertIndexInstrumentQuietly(fund, fetchedAt);
            boolean ok = false;
            if (fund.hasCsindexCode()) {
                if (!cache.inCooldown(IndexFundPool.SOURCE_CSINDEX)) {
                    ok = fetchAndSaveCsindexTop10(fund, fetchedAt);
                }
            } else if (fund.hasEtf()) {
                ok = fetchAndSaveFundJjccTop10(fund, fetchedAt);
            }
            if (ok) {
                synced++;
            }
        }
        return synced;
    }

    private boolean fetchAndSaveCsindexTop10(IndexFundPool.Fund fund, LocalDateTime fetchedAt) {
        String url = CSINDEX_TOP10_URL + fund.csindexCode().trim();
        try {
            Map<String, Object> body = MarketDataClient.fetchJson(restTemplate, URI.create(url), CSINDEX_REFERER);
            ParsedTop10 parsed = parseCsindexTop10(fund.indexCode(), fund.indexName(), body, fetchedAt);
            if (parsed.constituents().isEmpty()) {
                return false;
            }
            repository.upsertConstituents(parsed.constituents());
            if (parsed.profile() != null) {
                repository.upsertIndexProfiles(List.of(parsed.profile()));
            }
            return true;
        } catch (MarketDataException.MarketDataRateLimitedException e) {
            cache.enterCooldown(IndexFundPool.SOURCE_CSINDEX);
            log.warn("中证前十大权重接口触发限流，已进入冷却 index={}", fund.indexCode());
            return false;
        } catch (RuntimeException e) {
            log.debug("拉取中证前十大权重跳过 index={}：{}", fund.indexCode(), MarketDataClient.shortReason(e));
            return false;
        }
    }

    private boolean fetchAndSaveFundJjccTop10(IndexFundPool.Fund fund, LocalDateTime fetchedAt) {
        String url = FUND_JJCC_URL + fund.etfCode().trim();
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.set(HttpHeaders.REFERER, FUND_REFERER);
            ResponseEntity<String> resp = restTemplate.exchange(
                    URI.create(url), HttpMethod.GET, new HttpEntity<>(headers), String.class);
            ParsedTop10 parsed = parseFundJjccHtml(fund.indexCode(), fund.indexName(), resp.getBody(), fetchedAt);
            if (parsed.constituents().isEmpty()) {
                return false;
            }
            repository.upsertConstituents(parsed.constituents());
            if (parsed.profile() != null) {
                repository.upsertIndexProfiles(List.of(parsed.profile()));
            }
            return true;
        } catch (HttpStatusCodeException e) {
            log.debug("拉取代表 ETF 季报持仓 HTTP 状态异常 etf={} status={}", fund.etfCode(), e.getStatusCode().value());
            return false;
        } catch (RuntimeException e) {
            log.debug("拉取代表 ETF 季报持仓跳过 etf={}：{}", fund.etfCode(), MarketDataClient.shortReason(e));
            return false;
        }
    }

    private int warmMissingConstituentEarnings(LocalDate today) {
        if (earningsLimit <= 0 || inDatacenterCooldown()) {
            return 0;
        }
        List<String> domesticCodes = indexPool.funds().stream()
                .filter(f -> !"overseas".equalsIgnoreCase(f.category()))
                .map(IndexFundPool.Fund::indexCode)
                .toList();
        if (domesticCodes.isEmpty()) {
            return 0;
        }
        Map<String, List<WarehouseRepository.ConstituentEarnings>> byIndex =
                repository.constituentEarnings(domesticCodes, today).stream()
                        .collect(Collectors.groupingBy(WarehouseRepository.ConstituentEarnings::indexCode));

        Set<String> coveredStocks = new HashSet<>();
        Map<String, BigDecimal> priorityByStock = new HashMap<>();
        LocalDate freshReportFloor = today.minusMonths(9);

        for (Map.Entry<String, List<WarehouseRepository.ConstituentEarnings>> entry : byIndex.entrySet()) {
            List<WarehouseRepository.ConstituentEarnings> rows = entry.getValue();
            EtfResearch.Earnings summary = EtfResearch.summarize(rows, today);
            boolean indexUncovered = "UNCONFIRMED".equals(summary.state());
            BigDecimal boost = indexUncovered ? BigDecimal.valueOf(5) : BigDecimal.ONE;

            Set<String> seenInIndex = new HashSet<>();
            for (WarehouseRepository.ConstituentEarnings row : rows) {
                String code = row.stockCode();
                if (code == null || !ASHARE_CODE.matcher(code).matches()) {
                    continue;
                }
                if (row.reportDate() != null && !row.reportDate().isBefore(freshReportFloor)
                        && row.revenueYoy() != null && row.profitYoy() != null && row.profit() != null) {
                    coveredStocks.add(code);
                    continue;
                }
                if (seenInIndex.add(code) && row.weight() != null && row.weight().signum() > 0) {
                    priorityByStock.merge(code, row.weight().multiply(boost), BigDecimal::add);
                }
            }
        }
        coveredStocks.forEach(priorityByStock::remove);
        if (priorityByStock.isEmpty()) {
            return 0;
        }

        List<String> orderedCodes = priorityByStock.entrySet().stream()
                .sorted(Map.Entry.<String, BigDecimal>comparingByValue(Comparator.reverseOrder())
                        .thenComparing(Map.Entry::getKey))
                .limit(earningsLimit)
                .map(Map.Entry::getKey)
                .toList();

        LocalDateTime fetchedAt = LocalDateTime.now(SHANGHAI);
        int synced = 0;
        for (String stockCode : orderedCodes) {
            if (Thread.currentThread().isInterrupted() || inDatacenterCooldown()) {
                break;
            }
            upsertStockInstrumentQuietly(stockCode, null, fetchedAt);
            try {
                StockFinancialClient.Outcome outcome = stockFinancialClient.fetchReports(stockCode);
                if (outcome != null && outcome.ok()) {
                    repository.upsertFinancials(outcome.reports());
                    synced++;
                }
                Thread.sleep(350L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (MarketDataException.MarketDataRateLimitedException e) {
                cache.enterCooldown(MarketDataClient.PROVIDER_EASTMONEY_DATACENTER);
                log.warn("指数成分股财报预热触发限流，已进入冷却 code={}", stockCode);
                break;
            } catch (RuntimeException e) {
                log.debug("指数成分股财报预热跳过 code={}：{}", stockCode, MarketDataClient.shortReason(e));
            }
        }
        return synced;
    }

    private boolean inDatacenterCooldown() {
        return cache.inCooldown(MarketDataClient.PROVIDER_EASTMONEY)
                || cache.inCooldown(MarketDataClient.PROVIDER_EASTMONEY_DATACENTER);
    }

    private void upsertIndexInstrumentQuietly(IndexFundPool.Fund fund, LocalDateTime fetchedAt) {
        try {
            String code = fund.indexCode();
            String market = code.startsWith("SH") ? "SH"
                    : code.startsWith("SZ") ? "SZ"
                    : code.startsWith("CSI") ? "CSI" : "OFFSHORE";
            repository.upsertInstrument(new WarehouseRows.Instrument(
                    "INDEX:" + code, "INDEX", market, code, fund.indexName(),
                    fund.tracking(), null, null, null, null, "ACTIVE", "index-pool", fetchedAt));
        } catch (RuntimeException ignored) {
        }
    }

    private void upsertStockInstrumentQuietly(String code, String name, LocalDateTime fetchedAt) {
        try {
            String market = code.startsWith("6") ? "SH"
                    : (code.startsWith("4") || code.startsWith("8") || code.startsWith("92")) ? "BJ" : "SZ";
            repository.upsertInstrument(new WarehouseRows.Instrument(
                    "STOCK:" + code, "STOCK", market, code, name,
                    null, null, null, null, null, "ACTIVE", "eastmoney", fetchedAt));
        } catch (RuntimeException ignored) {
        }
    }

    record ParsedTop10(List<WarehouseRows.IndexConstituent> constituents, WarehouseRows.IndexProfile profile) {}

    @SuppressWarnings("unchecked")
    static ParsedTop10 parseCsindexTop10(String indexCode, String indexName,
                                         Map<String, Object> body, LocalDateTime fetchedAt) {
        if (body == null || Boolean.FALSE.equals(body.get("success"))) {
            return new ParsedTop10(List.of(), null);
        }
        Object codeObj = body.get("code");
        if (codeObj != null && !"200".equals(String.valueOf(codeObj))) {
            return new ParsedTop10(List.of(), null);
        }
        Object dataObj = body.get("data");
        if (!(dataObj instanceof Map<?, ?> rawMap)) {
            return new ParsedTop10(List.of(), null);
        }
        Map<String, Object> data = (Map<String, Object>) rawMap;
        LocalDate asOf = StockValuationClient.tradeDate(data.get("updateDate"));
        Object listObj = data.get("weightList");
        if (!(listObj instanceof List<?> list)) {
            return new ParsedTop10(List.of(), null);
        }

        Map<String, WarehouseRows.IndexConstituent> dedup = new LinkedHashMap<>();
        BigDecimal sum = BigDecimal.ZERO;
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> m)) continue;
            String stockCode = MarketDataClient.str(m.get("securityCode"));
            if (stockCode == null) continue;
            stockCode = stockCode.trim().toUpperCase();
            LocalDate rowDate = StockValuationClient.tradeDate(m.get("tradeDate"));
            if (asOf == null) asOf = rowDate;
            BigDecimal weight = MarketDataClient.parseDecimal(
                    m.get("weight") != null ? String.valueOf(m.get("weight"))
                            : m.get("preciseWeight") != null ? String.valueOf(m.get("preciseWeight")) : null);
            if (asOf == null || weight == null || weight.signum() <= 0 || dedup.containsKey(stockCode)) {
                continue;
            }
            String stockName = MarketDataClient.str(m.get("securityName"));
            dedup.put(stockCode, new WarehouseRows.IndexConstituent(
                    indexCode, asOf, stockCode, stockName, weight, SOURCE_CSINDEX_TOP10, fetchedAt));
            sum = sum.add(weight);
        }
        if (dedup.isEmpty() || asOf == null) {
            return new ParsedTop10(List.of(), null);
        }
        BigDecimal top10Weight = data.get("top10Sum") != null
                ? MarketDataClient.parseDecimal(String.valueOf(data.get("top10Sum")))
                : sum;
        WarehouseRows.IndexProfile profile = new WarehouseRows.IndexProfile(
                indexCode, asOf, indexName, null, top10Weight,
                null, null, null, null, SOURCE_CSINDEX_PROFILE, fetchedAt);
        return new ParsedTop10(List.copyOf(dedup.values()), profile);
    }

    static ParsedTop10 parseFundJjccHtml(String indexCode, String indexName,
                                         String html, LocalDateTime fetchedAt) {
        if (html == null || html.isBlank()) {
            return new ParsedTop10(List.of(), null);
        }
        Matcher asOfMatcher = JJCC_AS_OF.matcher(html);
        if (!asOfMatcher.find()) {
            return new ParsedTop10(List.of(), null);
        }
        LocalDate asOf = MarketDataClient.parseDate(asOfMatcher.group(1));
        if (asOf == null) {
            return new ParsedTop10(List.of(), null);
        }
        Matcher tableMatcher = FIRST_TABLE.matcher(html);
        if (!tableMatcher.find()) {
            return new ParsedTop10(List.of(), null);
        }
        List<List<String>> rows = new ArrayList<>();
        Matcher rowMatcher = TABLE_ROW.matcher(tableMatcher.group(1));
        while (rowMatcher.find()) {
            List<String> cells = new ArrayList<>();
            Matcher cellMatcher = TABLE_CELL.matcher(rowMatcher.group(1));
            while (cellMatcher.find()) {
                String clean = HTML_TAGS.matcher(cellMatcher.group(1)).replaceAll("").replace("&nbsp;", " ").trim();
                cells.add(clean);
            }
            if (!cells.isEmpty()) {
                rows.add(cells);
            }
        }
        if (rows.size() < 2) {
            return new ParsedTop10(List.of(), null);
        }
        List<String> headers = rows.get(0);
        int codeIdx = -1;
        int nameIdx = -1;
        int weightIdx = -1;
        for (int i = 0; i < headers.size(); i++) {
            String h = headers.get(i);
            if (codeIdx < 0 && h.contains("股票代码")) codeIdx = i;
            else if (nameIdx < 0 && h.contains("股票名称")) nameIdx = i;
            else if (weightIdx < 0 && h.contains("占净值比例")) weightIdx = i;
        }
        if (codeIdx < 0 || weightIdx < 0) {
            return new ParsedTop10(List.of(), null);
        }

        Map<String, WarehouseRows.IndexConstituent> dedup = new LinkedHashMap<>();
        BigDecimal sum = BigDecimal.ZERO;
        for (int r = 1; r < rows.size(); r++) {
            List<String> cells = rows.get(r);
            if (Math.max(codeIdx, weightIdx) >= cells.size()) continue;
            String stockCode = cells.get(codeIdx).trim();
            if (!ASHARE_CODE.matcher(stockCode).matches() || dedup.containsKey(stockCode)) {
                continue;
            }
            String weightStr = cells.get(weightIdx).replace("%", "").trim();
            BigDecimal weight = MarketDataClient.parseDecimal(weightStr);
            if (weight == null || weight.signum() <= 0 || weight.compareTo(BigDecimal.valueOf(100)) > 0) {
                continue;
            }
            String stockName = (nameIdx >= 0 && nameIdx < cells.size())
                    ? MarketDataClient.str(cells.get(nameIdx)) : null;
            dedup.put(stockCode, new WarehouseRows.IndexConstituent(
                    indexCode, asOf, stockCode, stockName, weight, SOURCE_FUND_JJCC, fetchedAt));
            sum = sum.add(weight);
        }
        if (dedup.isEmpty()) {
            return new ParsedTop10(List.of(), null);
        }
        WarehouseRows.IndexProfile profile = new WarehouseRows.IndexProfile(
                indexCode, asOf, indexName, null, sum,
                null, null, null, null, SOURCE_FUND_JJCC, fetchedAt);
        return new ParsedTop10(List.copyOf(dedup.values()), profile);
    }
}

package com.ai.daily.screener;

import com.ai.daily.entity.EtfPriceHistory;
import com.ai.daily.service.EtfPriceHistoryService;
import com.ai.daily.warehouse.WarehouseRepository;
import com.ai.daily.warehouse.WarehouseRows;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Objects;

/**
 * 低估精选历史快照的「事后复盘回看」只读服务。
 *
 * <p><b>设计纪律</b>：
 * <ol>
 *   <li><b>100% 零外部网络请求</b>：仅读取该次历史快照当时的 {@code resultJson} 入选价，
 *       与本地最新预取快照（{@link ScreenerPrefetchService} / {@link ScreenerCache}）、
 *       本地数仓日线（{@link WarehouseRepository}）及 {@link EtfPriceHistoryService} 的最新收盘价对照；</li>
 *   <li><b>客观回看，不预测未来</b>：显式标注快照日、最新价格截止日与同期沪深300ETF（{@code 510300}）对照基准；
 *       本地尚无最新价的标的明确记为 {@code null} 与「本地最新价待同步」，绝不补 0；</li>
 *   <li><b>严守章程 §1 禁止词表</b>：不输出任何具体交易动作词汇、持仓指令或收益承诺。</li>
 * </ol>
 */
@Slf4j
@Service
public class ScreenerHistoryReviewService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final String BENCHMARK_ETF = "510300";
    private static final String BENCHMARK_LABEL = "沪深300ETF (510300)";
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100L);

    public static final String DISCLAIMER =
            "本表为历史筛选快照自记录日至今的本地价格变化回看（若跨除权分红日可能受未复权现价口径影响），"
                    + "仅用于核对筛选因子历史特征，不代表未来表现，不构成投资建议、证券推荐或买卖依据。";

    private final ScreenerHistoryService historyService;
    private final ScreenerPrefetchService prefetchService;
    private final ScreenerCache screenerCache;
    private final EtfPriceHistoryService etfPriceHistoryService;
    private final WarehouseRepository warehouseRepository;

    @Autowired
    public ScreenerHistoryReviewService(
            ScreenerHistoryService historyService,
            @Nullable ScreenerPrefetchService prefetchService,
            @Nullable ScreenerCache screenerCache,
            @Nullable EtfPriceHistoryService etfPriceHistoryService,
            @Nullable WarehouseRepository warehouseRepository) {
        this.historyService = historyService;
        this.prefetchService = prefetchService;
        this.screenerCache = screenerCache;
        this.etfPriceHistoryService = etfPriceHistoryService;
        this.warehouseRepository = warehouseRepository;
    }

    public record CandidateOutcome(
            String code,
            String name,
            String group,
            String groupLabel,
            BigDecimal snapshotPrice,
            BigDecimal latestPrice,
            String latestAsOf,
            BigDecimal returnPct,
            BigDecimal excessVsBenchmarkPct,
            String statusNote
    ) {
    }

    public record BucketSummary(
            String group,
            String groupLabel,
            int totalCount,
            int pricedCount,
            BigDecimal avgReturnPct,
            BigDecimal medianReturnPct,
            BigDecimal positiveRatioPct,
            BigDecimal beatBenchmarkRatioPct
    ) {
    }

    public record ReviewView(
            long historyId,
            String scannedAt,
            String scanDate,
            String benchmarkLabel,
            BigDecimal benchmarkSnapshotPrice,
            BigDecimal benchmarkLatestPrice,
            String benchmarkLatestAsOf,
            BigDecimal benchmarkReturnPct,
            List<BucketSummary> buckets,
            List<CandidateOutcome> items,
            String disclaimer
    ) {
    }

    private record LatestPrice(BigDecimal price, String asOf) {
    }

    public Optional<ReviewView> review(long historyId) {
        Optional<ScreenerHistoryDTO.Detail> detailOpt = historyService.detail(historyId);
        if (detailOpt.isEmpty()) {
            return Optional.empty();
        }
        ScreenerHistoryDTO.Detail detail = detailOpt.get();
        ScreenerHistoryDTO.Item meta = detail.item();
        JsonNode root = detail.result();
        String scannedAt = meta.scannedAt();
        LocalDate scanDate = parseScanDate(scannedAt);
        LocalDate today = LocalDate.now(SHANGHAI);

        // 1. 构建本地最新个股价格映射（优先预取快照，次选内存缓存，再选 md_price_daily）
        Map<String, LatestPrice> latestStockPrices = loadLatestStockPrices(today);

        // 2. 提取快照当时的入选候选
        List<RawCandidate> rawCandidates = new ArrayList<>();
        extractStocks(root.path("steadyStocks"), "STEADY", "稳健低估档", rawCandidates);
        extractStocks(root.path("growthStocks"), "GROWTH", "低估成长档", rawCandidates);

        BigDecimal benchmarkSnapPrice = extractEtfCandidatesAndBenchmark(root.path("indexFunds"), rawCandidates);

        // 3. 补查快照缺失的个股最新价与 ETF 最新价
        for (RawCandidate rc : rawCandidates) {
            if (!"ETF".equals(rc.group) && !latestStockPrices.containsKey(rc.code) && warehouseRepository != null) {
                try {
                    warehouseRepository.latestPrice("STOCK:" + rc.code, "QFQ").ifPresent(bar -> {
                        if (bar.closePrice() != null && bar.closePrice().signum() > 0) {
                            latestStockPrices.put(rc.code, new LatestPrice(
                                    bar.closePrice(), bar.tradeDate() == null ? null : bar.tradeDate().toString()));
                        }
                    });
                } catch (Exception ignored) {
                }
            }
        }

        List<String> etfCodesToFetch = new ArrayList<>();
        etfCodesToFetch.add(BENCHMARK_ETF);
        for (RawCandidate rc : rawCandidates) {
            if ("ETF".equals(rc.group)) etfCodesToFetch.add(rc.code);
        }
        Map<String, LatestPrice> latestEtfPrices = loadLatestEtfPrices(etfCodesToFetch, today);

        // 若快照内未含 510300 当日价，则尝试从本地历史日线回查 scanDate 当日或之前最近一根收盘价
        if (benchmarkSnapPrice == null && scanDate != null) {
            benchmarkSnapPrice = lookupHistoricalEtfPriceOnOrBefore(BENCHMARK_ETF, scanDate);
        }
        LatestPrice benchLatest = latestEtfPrices.get(BENCHMARK_ETF);
        BigDecimal benchReturn = comparable(scanDate, benchLatest)
                ? computeReturnPct(benchmarkSnapPrice, benchLatest.price()) : null;

        // 4. 计算每只候选表现
        List<CandidateOutcome> outcomes = new ArrayList<>();
        for (RawCandidate rc : rawCandidates) {
            LatestPrice lp = "ETF".equals(rc.group)
                    ? latestEtfPrices.get(rc.code)
                    : latestStockPrices.get(rc.code);
            BigDecimal latestP = lp == null ? null : lp.price();
            String latestAsOf = lp == null ? null : lp.asOf();
            BigDecimal ret = comparable(scanDate, lp) ? computeReturnPct(rc.snapshotPrice, latestP) : null;
            BigDecimal excess = (ret != null && benchReturn != null && latestAsOf.equals(benchLatest.asOf()))
                    ? ret.subtract(benchReturn).setScale(2, RoundingMode.HALF_UP)
                    : null;
            String note = null;
            if (rc.snapshotPrice == null || rc.snapshotPrice.signum() <= 0) {
                note = "快照当时未记录有效现价";
            } else if (latestP == null) {
                note = "本地最新收盘价待同步";
            } else if (ret == null) {
                note = "行情早于筛选日或日期缺失";
            } else if (excess == null) {
                note = "同期基准待同步";
            }
            outcomes.add(new CandidateOutcome(
                    rc.code, rc.name, rc.group, rc.groupLabel,
                    rc.snapshotPrice, latestP, latestAsOf,
                    ret, excess, note
            ));
        }

        List<BucketSummary> buckets = List.of(
                summarizeBucket("STEADY", "稳健低估档", outcomes),
                summarizeBucket("GROWTH", "低估成长档", outcomes),
                summarizeBucket("ETF", "精选指数 ETF", outcomes)
        ).stream().filter(b -> b.totalCount() > 0).toList();

        return Optional.of(new ReviewView(
                historyId,
                scannedAt,
                scanDate == null ? null : scanDate.toString(),
                BENCHMARK_LABEL,
                benchmarkSnapPrice,
                benchLatest == null ? null : benchLatest.price(),
                benchLatest == null ? null : benchLatest.asOf(),
                benchReturn,
                buckets,
                outcomes,
                DISCLAIMER
        ));
    }

    private record RawCandidate(String code, String name, String group, String groupLabel, BigDecimal snapshotPrice) {
    }

    private static void extractStocks(JsonNode arr, String group, String groupLabel, List<RawCandidate> out) {
        if (arr == null || !arr.isArray()) return;
        for (JsonNode item : arr) {
            JsonNode row = item.path("row");
            String code = row.path("code").asText("").trim();
            if (code.isEmpty()) continue;
            String name = row.path("name").asText(code);
            BigDecimal price = decimalOrNull(row.get("price"));
            out.add(new RawCandidate(code, name, group, groupLabel, price));
        }
    }

    private static BigDecimal extractEtfCandidatesAndBenchmark(JsonNode arr, List<RawCandidate> out) {
        BigDecimal benchPrice = null;
        if (arr == null || !arr.isArray()) return null;
        Map<String, RawCandidate> picked = new LinkedHashMap<>();
        for (JsonNode idx : arr) {
            String etfCode = idx.path("etfCode").asText("").trim();
            if (etfCode.isEmpty()) continue;
            BigDecimal price = decimalOrNull(idx.get("price"));
            if (BENCHMARK_ETF.equals(etfCode) && price != null && price.signum() > 0) {
                benchPrice = price;
            }
            String qual = idx.path("qualification").asText("");
            String stage = idx.path("assessment").path("stage").asText("");
            boolean candidate = idx.path("etfResearch").path("candidate").asBoolean(false);
            if ("qualified".equals(qual) || "LOW_PICK".equals(stage) || candidate) {
                if (picked.size() < 8) {
                    String label = idx.path("etfName").asText("");
                    if (label.isBlank()) label = idx.path("indexName").asText(etfCode);
                    picked.putIfAbsent(etfCode, new RawCandidate(etfCode, label, "ETF", "精选指数 ETF", price));
                }
            }
        }
        out.addAll(picked.values());
        return benchPrice;
    }

    private static boolean comparable(LocalDate start, LatestPrice price) {
        return start != null && price != null && price.asOf() != null
                && price.asOf().compareTo(start.toString()) >= 0;
    }

    private static BucketSummary summarizeBucket(
            String group, String label, List<CandidateOutcome> all) {
        List<CandidateOutcome> inGroup = all.stream().filter(i -> group.equals(i.group())).toList();
        List<BigDecimal> rets = inGroup.stream()
                .map(CandidateOutcome::returnPct)
                .filter(r -> r != null)
                .sorted(Comparator.naturalOrder())
                .toList();
        if (rets.isEmpty()) {
            return new BucketSummary(group, label, inGroup.size(), 0, null, null, null, null);
        }
        BigDecimal sum = BigDecimal.ZERO;
        int pos = 0;
        var comparableReturns = inGroup.stream().map(CandidateOutcome::excessVsBenchmarkPct)
                .filter(Objects::nonNull).toList();
        long beat = comparableReturns.stream().filter(r -> r.signum() > 0).count();
        for (BigDecimal r : rets) {
            sum = sum.add(r);
            if (r.signum() > 0) pos++;
        }
        int n = rets.size();
        BigDecimal avg = sum.divide(BigDecimal.valueOf(n), 2, RoundingMode.HALF_UP);
        BigDecimal med = IndustryMomentumRules.median(rets, 2);
        BigDecimal posRatio = BigDecimal.valueOf(pos).multiply(HUNDRED)
                .divide(BigDecimal.valueOf(n), 1, RoundingMode.HALF_UP);
        BigDecimal beatRatio = comparableReturns.isEmpty() ? null
                : BigDecimal.valueOf(beat).multiply(HUNDRED)
                .divide(BigDecimal.valueOf(comparableReturns.size()), 1, RoundingMode.HALF_UP);
        return new BucketSummary(group, label, inGroup.size(), n, avg, med, posRatio, beatRatio);
    }

    private Map<String, LatestPrice> loadLatestStockPrices(LocalDate today) {
        Map<String, LatestPrice> map = new HashMap<>();
        MarketDataClient.UniverseSnapshot snap = null;
        if (prefetchService != null) {
            try {
                snap = prefetchService.latestSnapshotUpTo(today, 45).orElse(null);
            } catch (Exception ignored) {
            }
        }
        if (snap == null && screenerCache != null) {
            snap = screenerCache.universeOrStale().orElse(null);
        }
        if (snap != null && snap.rows() != null) {
            String asOf = snap.tradeDate() == null ? null : snap.tradeDate().toString();
            for (StockRow r : snap.rows()) {
                if (r != null && r.getCode() != null && r.getPrice() != null && r.getPrice().signum() > 0) {
                    map.put(r.getCode(), new LatestPrice(r.getPrice(), asOf));
                }
            }
        }
        return map;
    }

    private Map<String, LatestPrice> loadLatestEtfPrices(List<String> codes, LocalDate today) {
        Map<String, LatestPrice> map = new HashMap<>();
        List<String> distinct = codes.stream().filter(c -> c != null && !c.isBlank()).distinct().toList();
        if (distinct.isEmpty()) return map;

        if (etfPriceHistoryService != null) {
            try {
                for (EtfPriceHistory row : etfPriceHistoryService.latestBatch(
                        distinct, today.minusDays(45), EtfPriceHistoryService.QFQ)) {
                    if (row.getFundCode() == null || row.getClose() == null || row.getClose().signum() <= 0
                            || row.getTradeDate() == null) continue;
                    LatestPrice cur = map.get(row.getFundCode());
                    String d = row.getTradeDate().toString();
                    if (cur == null || (cur.asOf() != null && d.compareTo(cur.asOf()) > 0)) {
                        map.put(row.getFundCode(), new LatestPrice(row.getClose(), d));
                    }
                }
            } catch (Exception ignored) {
            }
        }

        if (warehouseRepository != null) {
            for (String c : distinct) {
                try {
                    Optional<WarehouseRows.PriceBar> barOpt = warehouseRepository.latestPrice("ETF:" + c, "QFQ");
                    if (barOpt.isPresent()) {
                        WarehouseRows.PriceBar bar = barOpt.get();
                        if (bar.closePrice() != null && bar.closePrice().signum() > 0 && bar.tradeDate() != null) {
                            LatestPrice cur = map.get(c);
                            String d = bar.tradeDate().toString();
                            if (cur == null || (cur.asOf() != null && d.compareTo(cur.asOf()) > 0)) {
                                map.put(c, new LatestPrice(bar.closePrice(), d));
                            }
                        }
                    }
                } catch (Exception ignored) {
                }
            }
        }
        return map;
    }

    private BigDecimal lookupHistoricalEtfPriceOnOrBefore(String etfCode, LocalDate date) {
        if (warehouseRepository != null) {
            try {
                List<WarehouseRows.PriceBar> bars = warehouseRepository.pricesBetween(
                        "ETF:" + etfCode, "QFQ", date.minusDays(15), date);
                if (!bars.isEmpty()) {
                    return bars.get(bars.size() - 1).closePrice();
                }
            } catch (Exception ignored) {
            }
        }
        if (etfPriceHistoryService != null) {
            try {
                BigDecimal best = null;
                LocalDate bestDate = null;
                for (EtfPriceHistory row : etfPriceHistoryService.latestBatch(
                        List.of(etfCode), date.minusDays(20), EtfPriceHistoryService.QFQ)) {
                    if (row.getTradeDate() == null || row.getTradeDate().isAfter(date)
                            || row.getClose() == null || row.getClose().signum() <= 0) continue;
                    if (bestDate == null || row.getTradeDate().isAfter(bestDate)) {
                        bestDate = row.getTradeDate();
                        best = row.getClose();
                    }
                }
                return best;
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    private static BigDecimal computeReturnPct(BigDecimal entry, BigDecimal latest) {
        if (entry == null || latest == null || entry.signum() <= 0 || latest.signum() <= 0) {
            return null;
        }
        return latest.subtract(entry)
                .multiply(HUNDRED)
                .divide(entry, 2, RoundingMode.HALF_UP);
    }

    private static BigDecimal decimalOrNull(JsonNode node) {
        if (node == null || node.isNull() || !node.isNumber()) return null;
        BigDecimal v = node.decimalValue();
        return v.signum() > 0 ? v : null;
    }

    private static LocalDate parseScanDate(String scannedAt) {
        if (scannedAt == null || scannedAt.length() < 10) return null;
        try {
            return LocalDate.parse(scannedAt.substring(0, 10));
        } catch (RuntimeException e) {
            return null;
        }
    }
}

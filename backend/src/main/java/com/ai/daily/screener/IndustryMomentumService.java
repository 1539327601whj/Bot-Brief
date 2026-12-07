package com.ai.daily.screener;

import com.ai.daily.entity.EtfPriceHistory;
import com.ai.daily.entity.MarketValuationHistory;
import com.ai.daily.service.EtfPriceHistoryService;
import com.ai.daily.service.MarketValuationHistoryService;
import com.ai.daily.warehouse.WarehouseRepository;
import com.ai.daily.warehouse.WarehouseRows;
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
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 本地行业经营截面与核心池阈值观察只读服务（章程 §9.14）。
 *
 * <p><b>100% 零外部网络请求</b>：仅读取本地预取快照（{@link ScreenerPrefetchService} / {@link ScreenerCache}）、
 * 指数估值历史与本地 ETF 日线库，随时可对管理员与公开 Demo 安全开放，零限流封禁风险。
 */
@Slf4j
@Service
public class IndustryMomentumService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    public static final String KIND_LOW_VALUATION = "LOW_VALUATION";
    public static final String KIND_LOW_STABILIZING = "LOW_STABILIZING";
    public static final String KIND_HIGH_VALUATION = "HIGH_VALUATION";
    public static final String KIND_CONTRACTION_WARN = "CONTRACTION_WARN";

    private final ScreenerPrefetchService prefetchService;
    private final ScreenerCache screenerCache;
    private final IndexFundPool indexFundPool;
    private final MarketValuationHistoryService valuationHistoryService;
    private final EtfPriceHistoryService etfPriceHistoryService;
    private final WarehouseRepository warehouseRepository;

    @Autowired
    public IndustryMomentumService(
            @Nullable ScreenerPrefetchService prefetchService,
            @Nullable ScreenerCache screenerCache,
            @Nullable IndexFundPool indexFundPool,
            @Nullable MarketValuationHistoryService valuationHistoryService,
            @Nullable EtfPriceHistoryService etfPriceHistoryService,
            @Nullable WarehouseRepository warehouseRepository) {
        this.prefetchService = prefetchService;
        this.screenerCache = screenerCache;
        this.indexFundPool = indexFundPool;
        this.valuationHistoryService = valuationHistoryService;
        this.etfPriceHistoryService = etfPriceHistoryService;
        this.warehouseRepository = warehouseRepository;
    }

    public record ThresholdAlertItem(
            String indexCode,
            String indexName,
            String etfCode,
            String etfName,
            String kind,
            String kindLabel,
            BigDecimal peTtm,
            BigDecimal pePercentile,
            String valuationSource,
            BigDecimal pricePercentile1Y,
            BigDecimal vsMa20Pct,
            BigDecimal threeYearCagr,
            String asOf,
            String detailNote
    ) {
    }

    public record ThresholdRadarView(
            String evaluatedDate,
            int checkedFunds,
            List<ThresholdAlertItem> items,
            String disclaimer
    ) {
    }

    /**
     * 读取本地最新全市场快照（并尝试对比约 30 天前的历史快照），汇总各行业经营与趋势截面。
     */
    public IndustryMomentumRules.RadarView industryRadar() {
        LocalDate today = LocalDate.now(SHANGHAI);
        MarketDataClient.UniverseSnapshot latest = null;
        if (prefetchService != null) {
            try {
                latest = prefetchService.latestSnapshotUpTo(today, 45).orElse(null);
            } catch (Exception e) {
                log.debug("读取本地预取快照用于行业截面跳过：{}", e.getMessage());
            }
        }
        if (latest == null && screenerCache != null) {
            latest = screenerCache.universeOrStale().orElse(null);
        }
        if (latest == null || latest.rows() == null || latest.rows().isEmpty()) {
            return IndustryMomentumRules.evaluate(null, List.of(), null, List.of());
        }

        LocalDate snapDate = latest.tradeDate() != null ? latest.tradeDate() : today;
        MarketDataClient.UniverseSnapshot baseline = null;
        if (prefetchService != null) {
            try {
                baseline = prefetchService.latestSnapshotUpTo(snapDate.minusDays(20), 100).orElse(null);
            } catch (Exception ignored) {
            }
        }
        return IndustryMomentumRules.evaluate(
                snapDate,
                latest.rows(),
                baseline == null ? null : baseline.tradeDate(),
                baseline == null ? List.of() : baseline.rows()
        );
    }

    /**
     * 扫描本地指数池 47 只指数与代表 ETF，提取当前触发客观阈值边界的观察清单（零外呼）。
     */
    public ThresholdRadarView thresholdRadar() {
        LocalDate today = LocalDate.now(SHANGHAI);
        if (indexFundPool == null) {
            return new ThresholdRadarView(today.toString(), 0, List.of(), IndustryMomentumRules.DISCLAIMER);
        }
        List<IndexFundPool.Fund> funds = indexFundPool.funds();

        // 1. 批量读最新指数估值分位
        Map<String, MarketValuationHistory> valuations = Map.of();
        if (valuationHistoryService != null) {
            try {
                List<MarketValuationHistoryService.Key> keys = funds.stream()
                        .filter(IndexFundPool.Fund::hasValuation)
                        .map(f -> new MarketValuationHistoryService.Key(f.indexCode(), f.percentileMethod()))
                        .toList();
                valuations = valuationHistoryService.latestForIndices(keys);
            } catch (Exception e) {
                log.debug("读取指数估值用于阈值观察跳过：{}", e.getMessage());
            }
        }

        // 2. 批量读 ETF 本地日线
        List<String> etfCodes = funds.stream()
                .map(IndexFundPool.Fund::etfCode)
                .filter(c -> c != null && !c.isBlank())
                .distinct()
                .toList();
        Map<String, List<PricePositionCalculator.Bar>> barsByEtf = loadBatchEtfBars(etfCodes, today);

        List<ThresholdAlertItem> alerts = new ArrayList<>();
        for (IndexFundPool.Fund f : funds) {
            MarketValuationHistory val = valuations.get(f.indexCode());
            BigDecimal pe = val == null ? null : val.getPeTtm();
            BigDecimal pePct = val == null ? null : val.getPePercentile();
            String valSource = val != null && val.getSource() != null ? val.getSource() : f.valuationSource();

            List<PricePositionCalculator.Bar> bars = f.etfCode() == null ? List.of() : barsByEtf.getOrDefault(f.etfCode(), List.of());
            PricePosition pos = bars.isEmpty() ? null : PricePositionCalculator.compute(bars);
            BigDecimal pricePct = pos != null && pos.isAvailable() ? pos.getPricePercentile() : null;
            BigDecimal vsMa20 = pos != null && pos.isAvailable() ? pos.getVsMa20() : null;
            BigDecimal cagr3 = pos != null && pos.isAvailable() ? pos.getThreeYearCagr() : null;
            BigDecimal cagr5 = pos != null && pos.isAvailable() ? pos.getFiveYearCagr() : null;
            BigDecimal mdd3 = pos != null && pos.isAvailable() ? pos.getMaxDrawdownThreeYear() : null;
            Boolean recovered = pos != null && pos.isAvailable() ? pos.getThreeYearDrawdownRecovered() : null;

            String asOf = pos != null && pos.getLastTradeDate() != null
                    ? pos.getLastTradeDate().toString()
                    : (val != null && val.getTradeDate() != null ? val.getTradeDate().toString() : today.toString());

            boolean sunsetRisk = cagr3 != null && cagr3.doubleValue() < -5.0
                    && (cagr5 == null || cagr5.doubleValue() <= 0.0)
                    && mdd3 != null && mdd3.doubleValue() >= 45.0
                    && Boolean.FALSE.equals(recovered);

            if (sunsetRisk) {
                alerts.add(new ThresholdAlertItem(
                        f.indexCode(), f.indexName(), f.etfCode(), f.etfName(),
                        KIND_CONTRACTION_WARN, "长周期走弱警示",
                        pe, pePct, valSource, pricePct, vsMa20, cagr3, asOf,
                        String.format("近 3 年年化 %+.1f%%、最大回撤 %.1f%% 且尚未回到前高，需核实行业长期发展空间",
                                cagr3.doubleValue(), mdd3.doubleValue())
                ));
                continue;
            }

            if (pricePct != null && pricePct.doubleValue() <= 30.0
                    && vsMa20 != null && vsMa20.doubleValue() >= 0.0
                    && (pePct == null || pePct.doubleValue() <= 45.0)) {
                alerts.add(new ThresholdAlertItem(
                        f.indexCode(), f.indexName(), f.etfCode(), f.etfName(),
                        KIND_LOW_STABILIZING, "低位站上MA20观察",
                        pe, pePct, valSource, pricePct, vsMa20, cagr3, asOf,
                        String.format("一年价格分位 %.1f%%（≤30%%）且收盘高于 MA20 %+.1f%%%s",
                                pricePct.doubleValue(), vsMa20.doubleValue(),
                                pePct != null ? String.format("，PE 分位 %.1f%%", pePct.doubleValue()) : "")
                ));
                continue;
            }

            if (pePct != null && pePct.doubleValue() <= 25.0) {
                alerts.add(new ThresholdAlertItem(
                        f.indexCode(), f.indexName(), f.etfCode(), f.etfName(),
                        KIND_LOW_VALUATION, "估值低位区（PE分位≤25%）",
                        pe, pePct, valSource, pricePct, vsMa20, cagr3, asOf,
                        String.format("当前 PE(TTM) %.2f，处于自身历史 %.1f%% 分位（口径：%s）",
                                pe == null ? 0.0 : pe.doubleValue(), pePct.doubleValue(), valSource)
                ));
                continue;
            }

            if ((pePct != null && pePct.doubleValue() >= 80.0)
                    || (pricePct != null && pricePct.doubleValue() >= 85.0)) {
                alerts.add(new ThresholdAlertItem(
                        f.indexCode(), f.indexName(), f.etfCode(), f.etfName(),
                        KIND_HIGH_VALUATION, "偏高位置风险观察",
                        pe, pePct, valSource, pricePct, vsMa20, cagr3, asOf,
                        String.format("%s%s处于近阶段偏高分位，注意波动风险核查",
                                pePct != null ? String.format("PE 分位 %.1f%% ", pePct.doubleValue()) : "",
                                pricePct != null ? String.format("一年价格分位 %.1f%% ", pricePct.doubleValue()) : "")
                ));
            }
        }

        alerts.sort(Comparator.comparingInt((ThresholdAlertItem a) -> kindOrder(a.kind()))
                .thenComparing(ThresholdAlertItem::pePercentile, Comparator.nullsLast(Comparator.naturalOrder())));

        return new ThresholdRadarView(
                today.toString(),
                funds.size(),
                List.copyOf(alerts),
                IndustryMomentumRules.DISCLAIMER
        );
    }

    private static int kindOrder(String kind) {
        return switch (kind) {
            case KIND_LOW_STABILIZING -> 0;
            case KIND_LOW_VALUATION -> 1;
            case KIND_HIGH_VALUATION -> 2;
            case KIND_CONTRACTION_WARN -> 3;
            default -> 4;
        };
    }

    private Map<String, List<PricePositionCalculator.Bar>> loadBatchEtfBars(List<String> etfCodes, LocalDate today) {
        Map<String, List<PricePositionCalculator.Bar>> result = new HashMap<>();
        if (etfCodes.isEmpty()) return result;
        LocalDate from = today.minusDays(2000);

        if (etfPriceHistoryService != null) {
            try {
                Map<String, List<EtfPriceSeriesSelector.Point>> byCode = new HashMap<>();
                for (EtfPriceHistory row : etfPriceHistoryService.latestBatch(etfCodes, from, EtfPriceHistoryService.QFQ)) {
                    if (row.getFundCode() == null) continue;
                    byCode.computeIfAbsent(row.getFundCode(), k -> new ArrayList<>())
                            .add(new EtfPriceSeriesSelector.Point(
                                    row.getTradeDate(), row.getClose(), row.getSource(), row.getAdjustmentType()));
                }
                byCode.forEach((code, pts) -> {
                    List<PricePositionCalculator.Bar> selected = EtfPriceSeriesSelector.select(pts, 1500);
                    if (!selected.isEmpty()) result.put(code, selected);
                });
            } catch (Exception ignored) {
            }
        }

        if (warehouseRepository != null) {
            try {
                List<String> instKeys = etfCodes.stream().map(c -> "ETF:" + c).toList();
                Map<String, List<EtfPriceSeriesSelector.Point>> whPoints = new HashMap<>();
                for (WarehouseRows.PriceBar bar : warehouseRepository.pricesFromBatch(instKeys, "QFQ", from)) {
                    if (bar.instrumentCode() == null || !bar.instrumentCode().startsWith("ETF:")) continue;
                    if (bar.tradeDate() == null || bar.closePrice() == null || bar.closePrice().signum() <= 0) continue;
                    String code = bar.instrumentCode().substring(4);
                    whPoints.computeIfAbsent(code, k -> new ArrayList<>())
                            .add(new EtfPriceSeriesSelector.Point(
                                    bar.tradeDate(), bar.closePrice(), bar.source(), bar.adjType()));
                }
                whPoints.forEach((code, pts) -> {
                    List<PricePositionCalculator.Bar> candidate = EtfPriceSeriesSelector.select(pts, 1500);
                    if (candidate.isEmpty()) return;
                    List<PricePositionCalculator.Bar> current = result.get(code);
                    if (current == null || current.isEmpty()
                            || EtfPriceSeriesSelector.preferCandidate(
                                    candidate.get(candidate.size() - 1).date(), candidate.size(),
                                    current.get(current.size() - 1).date(), current.size())) {
                        result.put(code, candidate);
                    }
                });
            } catch (Exception ignored) {
            }
        }

        return result;
    }
}

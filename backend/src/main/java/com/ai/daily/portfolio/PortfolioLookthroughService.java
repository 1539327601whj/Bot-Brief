package com.ai.daily.portfolio;

import com.ai.daily.entity.EtfPriceHistory;
import com.ai.daily.newsradar.NewsRadarRuleEngine;
import com.ai.daily.portfolio.PortfolioDTO.HoldingView;
import com.ai.daily.portfolio.PortfolioDTO.PortfolioOverviewView;
import com.ai.daily.screener.EtfPriceSeriesSelector;
import com.ai.daily.screener.GlobalBenchmarkKlineRepository;
import com.ai.daily.screener.IndexFundPool;
import com.ai.daily.screener.MarketQuotesEtfCatalog;
import com.ai.daily.screener.MarketQuotesKlineRepository;
import com.ai.daily.screener.PricePositionCalculator;
import com.ai.daily.service.EtfPriceHistoryService;
import com.ai.daily.warehouse.InstrumentCode;
import com.ai.daily.warehouse.WarehouseRepository;
import com.ai.daily.warehouse.WarehouseRows;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 持仓 ETF 底层重仓股穿透分析服务（100% 零外呼，复用本地 {@code md_index_constituent} 与持久化日线，ADR-034）。
 *
 * <p>把用户持有的多只宽基/行业 ETF 与直持 A 股按权重穿透汇总，识别「表面分散买了多只 ETF、实则底层重仓同一批龙头股」的隐性集中度，
 * 并对暂未入成分库的港股/中概/海外及高相关同源 ETF 补充显式隐性重叠警示。
 */
@Slf4j
@Service
public class PortfolioLookthroughService {

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    private final PortfolioService portfolioService;
    @Nullable
    private final IndexFundPool indexFundPool;
    @Nullable
    private final WarehouseRepository warehouseRepository;
    @Nullable
    private final MarketQuotesKlineRepository marketQuotesKlineRepository;
    @Nullable
    private final EtfPriceHistoryService etfPriceHistoryService;

    @Autowired
    public PortfolioLookthroughService(
            PortfolioService portfolioService,
            @Nullable IndexFundPool indexFundPool,
            @Nullable WarehouseRepository warehouseRepository,
            @Nullable MarketQuotesKlineRepository marketQuotesKlineRepository,
            @Nullable EtfPriceHistoryService etfPriceHistoryService) {
        this.portfolioService = portfolioService;
        this.indexFundPool = indexFundPool;
        this.warehouseRepository = warehouseRepository;
        this.marketQuotesKlineRepository = marketQuotesKlineRepository;
        this.etfPriceHistoryService = etfPriceHistoryService;
    }

    public PortfolioLookthroughService(
            PortfolioService portfolioService,
            @Nullable IndexFundPool indexFundPool,
            @Nullable WarehouseRepository warehouseRepository,
            @Nullable MarketQuotesKlineRepository marketQuotesKlineRepository) {
        this(portfolioService, indexFundPool, warehouseRepository, marketQuotesKlineRepository, null);
    }

    public PortfolioLookthroughService(
            PortfolioService portfolioService,
            @Nullable IndexFundPool indexFundPool,
            @Nullable WarehouseRepository warehouseRepository) {
        this(portfolioService, indexFundPool, warehouseRepository, null, null);
    }

    public record SourceContribution(
            String holdingCode,
            String holdingName,
            BigDecimal weightInHoldingPct,
            BigDecimal effectiveValueYuan,
            BigDecimal effectivePortfolioPct
    ) {}

    public record UnderlyingStockExposure(
            String stockCode,
            String stockName,
            BigDecimal effectiveValueYuan,
            BigDecimal portfolioWeightPct,
            int sourceCount,
            boolean overlapped,
            List<SourceContribution> contributions
    ) {}

    /** 未完全入本地成分库但存在高度同源重叠/共振的隐性重叠警示（不造假成分权重）。 */
    public record HiddenOverlapWarning(
            String groupLabel,
            List<String> holdingCodes,
            List<String> holdingNames,
            BigDecimal combinedWeightPct,
            BigDecimal correlation60d,
            String reason
    ) {}

    public record LookthroughResponse(
            BigDecimal totalAssets,
            int totalHoldingsCount,
            int penetratedHoldingsCount,
            BigDecimal penetratedAssetsPct,
            BigDecimal identifiedAssetsPct,
            int overlapStockCount,
            List<UnderlyingStockExposure> topUnderlyings,
            List<String> unpenetratedHoldings,
            List<HiddenOverlapWarning> hiddenOverlaps,
            String summaryNote
    ) {
        public LookthroughResponse(
                BigDecimal totalAssets,
                int totalHoldingsCount,
                int penetratedHoldingsCount,
                BigDecimal penetratedAssetsPct,
                BigDecimal identifiedAssetsPct,
                int overlapStockCount,
                List<UnderlyingStockExposure> topUnderlyings,
                List<String> unpenetratedHoldings,
                String summaryNote) {
            this(totalAssets, totalHoldingsCount, penetratedHoldingsCount,
                    penetratedAssetsPct, identifiedAssetsPct, overlapStockCount,
                    topUnderlyings, unpenetratedHoldings, List.of(), summaryNote);
        }
    }

    public LookthroughResponse analyze(Long userId, boolean demoMode) {
        PortfolioOverviewView ov = demoMode ? portfolioService.demoOverview() : portfolioService.overview(userId);
        if (ov == null || ov.holdings() == null || ov.holdings().isEmpty()) {
            return new LookthroughResponse(
                    BigDecimal.ZERO, 0, 0, BigDecimal.ZERO, BigDecimal.ZERO, 0,
                    List.of(), List.of(), List.of(), "当前尚无云端持仓记录，导入持仓后即可自动穿透底层重仓股。");
        }

        Map<String, List<WarehouseRows.IndexConstituent>> constituentByHoldingCode = new LinkedHashMap<>();
        if (warehouseRepository != null) {
            for (HoldingView h : ov.holdings()) {
                if (!"ETF".equalsIgnoreCase(h.assetType())) continue;
                for (String indexCode : resolveCandidateIndexCodes(h.rawCode(), h.name())) {
                    try {
                        List<WarehouseRows.IndexConstituent> list = warehouseRepository.latestConstituents(indexCode);
                        if (list != null && !list.isEmpty()) {
                            constituentByHoldingCode.put(h.rawCode(), list);
                            break;
                        }
                    } catch (Exception e) {
                        log.debug("读取 ETF {} 跟踪指数 {} 成分股跳过：{}", h.rawCode(), indexCode, e.getMessage());
                    }
                }
            }
        }
        Map<String, List<PricePositionCalculator.Bar>> localBars = demoMode ? Map.of() : loadLocalBars(ov.holdings());
        return computeLookthrough(ov.totalAssets(), ov.holdings(), constituentByHoldingCode, localBars);
    }

    /** 纯函数穿透聚合算法（100% 确定性可单测）。 */
    public static LookthroughResponse computeLookthrough(
            BigDecimal totalAssets,
            List<HoldingView> holdings,
            Map<String, List<WarehouseRows.IndexConstituent>> constituentsByEtfCode) {
        return computeLookthrough(totalAssets, holdings, constituentsByEtfCode, Map.of());
    }

    public static LookthroughResponse computeLookthrough(
            BigDecimal totalAssets,
            List<HoldingView> holdings,
            Map<String, List<WarehouseRows.IndexConstituent>> constituentsByEtfCode,
            Map<String, List<PricePositionCalculator.Bar>> localBarsByRawCode) {

        BigDecimal safeTotal = (totalAssets != null && totalAssets.signum() > 0) ? totalAssets : BigDecimal.ZERO;
        if (holdings == null || holdings.isEmpty() || safeTotal.signum() <= 0) {
            return new LookthroughResponse(
                    safeTotal, 0, 0, BigDecimal.ZERO, BigDecimal.ZERO, 0,
                    List.of(), List.of(), List.of(), "暂无可穿透的有效持仓市值。");
        }

        record Acc(String code, String name, BigDecimal value, List<SourceContribution> contribs) {}
        Map<String, Acc> byStock = new LinkedHashMap<>();
        int penetratedCount = 0;
        BigDecimal penetratedMv = BigDecimal.ZERO;
        List<String> unpenetrated = new ArrayList<>();

        for (HoldingView h : holdings) {
            BigDecimal mv = h.marketValue();
            if (mv == null || mv.signum() <= 0) continue;

            if ("STOCK".equalsIgnoreCase(h.assetType())) {
                penetratedCount++;
                penetratedMv = penetratedMv.add(mv);
                BigDecimal pfPct = mv.multiply(HUNDRED).divide(safeTotal, 2, RoundingMode.HALF_UP);
                String key = normalizeStockKey(h.rawCode(), h.name());
                Acc prev = byStock.get(key);
                List<SourceContribution> cs = new ArrayList<>(prev == null ? List.of() : prev.contribs());
                cs.add(new SourceContribution(h.rawCode(), h.name() + "（直持）", HUNDRED, mv.setScale(2, RoundingMode.HALF_UP), pfPct));
                BigDecimal nextVal = (prev == null ? BigDecimal.ZERO : prev.value()).add(mv);
                byStock.put(key, new Acc(h.rawCode(), h.name(), nextVal, cs));
                continue;
            }

            List<WarehouseRows.IndexConstituent> cons = constituentsByEtfCode == null
                    ? null : constituentsByEtfCode.get(h.rawCode());
            if (cons == null || cons.isEmpty()) {
                unpenetrated.add(h.name() + "（" + h.rawCode() + "）");
                continue;
            }

            penetratedCount++;
            penetratedMv = penetratedMv.add(mv);
            for (WarehouseRows.IndexConstituent c : cons) {
                if (c.weight() == null || c.weight().signum() <= 0) continue;
                String sCode = c.stockCode() == null ? "" : c.stockCode().trim();
                String sName = (c.stockName() == null || c.stockName().isBlank()) ? sCode : c.stockName().trim();
                if (sName.isEmpty()) continue;

                BigDecimal effVal = mv.multiply(c.weight()).divide(HUNDRED, 2, RoundingMode.HALF_UP);
                if (effVal.signum() <= 0) continue;
                BigDecimal effPfPct = effVal.multiply(HUNDRED).divide(safeTotal, 2, RoundingMode.HALF_UP);

                String key = normalizeStockKey(sCode, sName);
                Acc prev = byStock.get(key);
                List<SourceContribution> cs = new ArrayList<>(prev == null ? List.of() : prev.contribs());
                cs.add(new SourceContribution(
                        h.rawCode(),
                        h.name(),
                        c.weight().setScale(2, RoundingMode.HALF_UP),
                        effVal,
                        effPfPct));
                BigDecimal nextVal = (prev == null ? BigDecimal.ZERO : prev.value()).add(effVal);
                String bestCode = (prev != null && prev.code() != null && !prev.code().isBlank()) ? prev.code() : sCode;
                String bestName = (prev != null && prev.name() != null && !prev.name().isBlank()) ? prev.name() : sName;
                byStock.put(key, new Acc(bestCode, bestName, nextVal, cs));
            }
        }

        List<UnderlyingStockExposure> all = byStock.values().stream()
                .map(a -> {
                    BigDecimal pct = a.value().multiply(HUNDRED).divide(safeTotal, 2, RoundingMode.HALF_UP);
                    List<SourceContribution> sortedContribs = a.contribs().stream()
                            .sorted(Comparator.comparing(SourceContribution::effectiveValueYuan).reversed())
                            .toList();
                    return new UnderlyingStockExposure(
                            a.code(),
                            a.name(),
                            a.value().setScale(2, RoundingMode.HALF_UP),
                            pct,
                            sortedContribs.size(),
                            sortedContribs.size() >= 2,
                            sortedContribs);
                })
                .sorted(Comparator.comparing(UnderlyingStockExposure::effectiveValueYuan).reversed())
                .toList();

        int overlapCount = (int) all.stream().filter(UnderlyingStockExposure::overlapped).count();
        List<UnderlyingStockExposure> top15 = all.stream().limit(15).toList();
        BigDecimal penetratedPct = penetratedMv.multiply(HUNDRED).divide(safeTotal, 1, RoundingMode.HALF_UP);

        Set<String> unpenetratedCodes = new LinkedHashSet<>();
        for (HoldingView h : holdings) {
            if (!"STOCK".equalsIgnoreCase(h.assetType())) {
                List<WarehouseRows.IndexConstituent> cons = constituentsByEtfCode == null
                        ? null : constituentsByEtfCode.get(h.rawCode());
                if (cons == null || cons.isEmpty()) {
                    unpenetratedCodes.add(h.rawCode());
                }
            }
        }

        List<HiddenOverlapWarning> hiddenOverlaps = detectHiddenOverlaps(
                safeTotal, holdings, unpenetratedCodes, localBarsByRawCode);

        BigDecimal identified = all.stream().map(UnderlyingStockExposure::effectiveValueYuan)
                .reduce(BigDecimal.ZERO, BigDecimal::add).multiply(HUNDRED).divide(safeTotal, 2, RoundingMode.HALF_UP);
        StringBuilder note = new StringBuilder();
        note.append(String.format("%d/%d 只持仓有成分数据（持仓市值占总资产 %s%%），已识别 %d 只底层股票",
                penetratedCount, holdings.size(), penetratedPct.toPlainString(), all.size()));
        if (overlapCount > 0) {
            note.append(String.format("，其中 %d 只被 2 只及以上 ETF/直持重叠持有，建议关注隐性集中度。", overlapCount));
        } else if (hiddenOverlaps.isEmpty()) {
            note.append("，已知范围内未发现重叠。");
        } else {
            note.append("。");
        }
        if (!hiddenOverlaps.isEmpty()) {
            note.append(String.format("另检出 %d 组未完全入成分库但高度同源重叠的持仓组合，合并仓位时请留意同涨同跌风险。",
                    hiddenOverlaps.size()));
        }
        if (!unpenetrated.isEmpty()) {
            note.append("（商品/黄金或本地暂未同步成分股的 ETF 未计入个股穿透：")
                    .append(String.join("、", unpenetrated.stream().limit(4).toList()))
                    .append(unpenetrated.size() > 4 ? " 等" : "")
                    .append("）");
        }

        return new LookthroughResponse(
                safeTotal.setScale(2, RoundingMode.HALF_UP),
                holdings.size(),
                penetratedCount,
                penetratedPct, identified,
                overlapCount,
                top15,
                unpenetrated,
                hiddenOverlaps,
                note.toString());
    }

    private static List<HiddenOverlapWarning> detectHiddenOverlaps(
            BigDecimal safeTotal,
            List<HoldingView> holdings,
            Set<String> unpenetratedCodes,
            Map<String, List<PricePositionCalculator.Bar>> localBarsByRawCode) {
        if (holdings == null || holdings.size() < 2) return List.of();
        List<HiddenOverlapWarning> out = new ArrayList<>();
        Set<String> coveredPairs = new LinkedHashSet<>();

        // 计算近 60 日相关性用于佐证与数据驱动兜底
        Map<String, BigDecimal> pairCorr = new LinkedHashMap<>();
        if (localBarsByRawCode != null && !localBarsByRawCode.isEmpty()) {
            PortfolioDeepDiagnosis.CorrelationMatrixResult corrRes =
                    PortfolioDeepDiagnosis.computeCorrelations(holdings, localBarsByRawCode, 60);
            for (PortfolioDTO.CorrelationPairView p : corrRes.pairs()) {
                pairCorr.put(pairKey(p.codeA(), p.codeB()), p.correlation());
            }
        }

        // 1. 已知高度同源的跨境/主题重叠组（当组内至少 1 只未入成分库时主动预警）
        List<OverlapTrackRule> trackRules = List.of(
                new OverlapTrackRule(
                        "港股/中概互联网同源重叠",
                        h -> isHkChinaInternetEtf(h.rawCode(), h.name()),
                        "均重仓腾讯、阿里巴巴、美团、小米、京东、拼多多等港股/中概科技龙头，未纳入 A 股成分库但底层实质高度重叠，建议合并计算风险敞口。"),
                new OverlapTrackRule(
                        "美股科技与大盘同源重叠",
                        h -> isUsBroadTechEtf(h.rawCode(), h.name()),
                        "共同高比例配置苹果、微软、英伟达、谷歌、亚马逊等美股科技巨头，实质同属美股科技风格敞口。"),
                new OverlapTrackRule(
                        "科创与半导体芯片同源重叠",
                        h -> isStarSemiEtf(h.rawCode(), h.name()),
                        "均重仓中芯国际、海光信息、寒武纪、中微公司、北方华创等国产半导体龙头，板块风格高度共振。")
        );

        for (OverlapTrackRule rule : trackRules) {
            List<HoldingView> matched = holdings.stream()
                    .filter(h -> h.marketValue() != null && h.marketValue().signum() > 0 && rule.matcher().test(h))
                    .toList();
            if (matched.size() < 2) continue;
            boolean hasUnpenetrated = matched.stream().anyMatch(h -> unpenetratedCodes.contains(h.rawCode()));
            if (!hasUnpenetrated) continue;

            BigDecimal combinedMv = matched.stream().map(HoldingView::marketValue)
                    .reduce(BigDecimal.ZERO, BigDecimal::add);
            BigDecimal combinedPct = combinedMv.multiply(HUNDRED).divide(safeTotal, 1, RoundingMode.HALF_UP);
            BigDecimal maxCorr = null;
            for (int i = 0; i < matched.size(); i++) {
                for (int j = i + 1; j < matched.size(); j++) {
                    String pk = pairKey(matched.get(i).rawCode(), matched.get(j).rawCode());
                    coveredPairs.add(pk);
                    BigDecimal c = pairCorr.get(pk);
                    if (c != null && (maxCorr == null || c.compareTo(maxCorr) > 0)) {
                        maxCorr = c;
                    }
                }
            }
            out.add(new HiddenOverlapWarning(
                    rule.label(),
                    matched.stream().map(HoldingView::rawCode).toList(),
                    matched.stream().map(HoldingView::name).toList(),
                    combinedPct,
                    maxCorr,
                    rule.reason()));
        }

        // 2. 数据驱动兜底：凡涉及未穿透 ETF 且近 60 日实际相关性 >= 0.75 的持仓对，自动补充实证重叠提示
        if (!pairCorr.isEmpty() && !unpenetratedCodes.isEmpty()) {
            Map<String, HoldingView> byCode = new LinkedHashMap<>();
            for (HoldingView h : holdings) byCode.put(h.rawCode(), h);
            for (Map.Entry<String, BigDecimal> e : pairCorr.entrySet()) {
                if (e.getValue() == null || e.getValue().compareTo(new BigDecimal("0.75")) < 0) continue;
                if (coveredPairs.contains(e.getKey())) continue;
                String[] parts = e.getKey().split("\\|");
                if (parts.length != 2) continue;
                if (!unpenetratedCodes.contains(parts[0]) && !unpenetratedCodes.contains(parts[1])) continue;
                HoldingView a = byCode.get(parts[0]);
                HoldingView b = byCode.get(parts[1]);
                if (a == null || b == null || a.marketValue() == null || b.marketValue() == null) continue;
                BigDecimal combinedPct = a.marketValue().add(b.marketValue())
                        .multiply(HUNDRED).divide(safeTotal, 1, RoundingMode.HALF_UP);
                out.add(new HiddenOverlapWarning(
                        "近 60 日高度共振（未穿透实证）",
                        List.of(a.rawCode(), b.rawCode()),
                        List.of(a.name(), b.name()),
                        combinedPct,
                        e.getValue(),
                        String.format("虽暂未全部入成分股库，但近 60 个交易日走势相关系数高达 %s，回撤时高度同涨同跌，建议合并审视仓位。",
                                e.getValue().toPlainString())));
                if (out.size() >= 6) break;
            }
        }
        return out;
    }

    private record OverlapTrackRule(String label, java.util.function.Predicate<HoldingView> matcher, String reason) {}

    private static boolean isHkChinaInternetEtf(String code, String name) {
        String c = code == null ? "" : code.trim();
        if (Set.of("513050", "159605", "513180", "513130", "159740", "159822", "520560", "513330", "159792", "159920", "510900").contains(c)) {
            return true;
        }
        String n = name == null ? "" : name;
        return n.contains("中概") || n.contains("恒生科技") || n.contains("恒指科技") || n.contains("恒科") || n.contains("港股互联网") || n.contains("港股通互联网");
    }

    private static boolean isUsBroadTechEtf(String code, String name) {
        String c = code == null ? "" : code.trim();
        if (Set.of("513100", "159941", "513300", "159509", "513500", "159655").contains(c)) {
            return true;
        }
        String n = name == null ? "" : name;
        return n.contains("纳指") || n.contains("纳斯达克") || n.contains("标普500");
    }

    private static boolean isStarSemiEtf(String code, String name) {
        String c = code == null ? "" : code.trim();
        if (Set.of("588000", "588080", "588170", "588200", "512480", "159995", "159516", "560780").contains(c)) {
            return true;
        }
        String n = name == null ? "" : name;
        return n.contains("科创50") || n.contains("科创半导体") || n.contains("科创芯片") || n.contains("半导体") || n.contains("芯片");
    }

    private static String pairKey(String a, String b) {
        if (a == null || b == null) return "";
        return a.compareTo(b) <= 0 ? (a + "|" + b) : (b + "|" + a);
    }

    private Map<String, List<PricePositionCalculator.Bar>> loadLocalBars(List<HoldingView> holdings) {
        if (holdings == null || holdings.isEmpty()) return Map.of();
        Map<String, List<PricePositionCalculator.Bar>> out = new LinkedHashMap<>();
        LocalDate fromDate = LocalDate.now().minusDays(140);

        // 1) 优先从全市场持久化日 K 表批量读取
        if (marketQuotesKlineRepository != null) {
            Map<String, String> symToCode = new LinkedHashMap<>();
            for (HoldingView h : holdings) {
                if (h.rawCode() == null || !h.rawCode().matches("\\d{6}")) continue;
                String m = (h.market() == null || h.market().isBlank())
                        ? InstrumentCode.guessMarket(h.rawCode()) : h.market();
                if (m != null) symToCode.put(m.toLowerCase(Locale.ROOT) + h.rawCode(), h.rawCode());
            }
            if (!symToCode.isEmpty()) {
                try {
                    Map<String, List<GlobalBenchmarkKlineRepository.DailyBarRow>> persisted =
                            marketQuotesKlineRepository.findFromBatchAsc(symToCode.keySet(), fromDate);
                    persisted.forEach((sym, rows) -> {
                        String code = symToCode.get(sym);
                        if (code != null && rows != null && rows.size() >= 20) {
                            out.put(code, rows.stream()
                                    .filter(r -> r.tradeDate() != null && r.closePrice() != null && r.closePrice().signum() > 0)
                                    .map(r -> new PricePositionCalculator.Bar(r.tradeDate(), r.closePrice()))
                                    .toList());
                        }
                    });
                } catch (Exception ignored) {
                }
            }
        }

        // 2) 零外呼兜底：对未命中的持仓补读本地数仓 md_price_daily 与 etf_price_history
        List<String> missingEtfCodes = new ArrayList<>();
        for (HoldingView h : holdings) {
            if (h.rawCode() == null || !h.rawCode().matches("\\d{6}") || out.containsKey(h.rawCode())) continue;
            if (warehouseRepository != null) {
                try {
                    String prefix = "ETF".equalsIgnoreCase(h.assetType()) ? "ETF:" : "STOCK:";
                    List<WarehouseRows.PriceBar> wBars = warehouseRepository.latestPrices(
                            prefix + h.rawCode(), EtfPriceSeriesSelector.QFQ, 120);
                    if (wBars != null && wBars.size() >= 20) {
                        out.put(h.rawCode(), wBars.stream()
                                .filter(b -> b.tradeDate() != null && b.closePrice() != null && b.closePrice().signum() > 0)
                                .map(b -> new PricePositionCalculator.Bar(b.tradeDate(), b.closePrice()))
                                .toList());
                        continue;
                    }
                } catch (Exception ignored) {
                }
            }
            if ("ETF".equalsIgnoreCase(h.assetType())) {
                missingEtfCodes.add(h.rawCode());
            }
        }
        if (!missingEtfCodes.isEmpty() && etfPriceHistoryService != null) {
            try {
                Map<String, List<EtfPriceSeriesSelector.Point>> grouped = new LinkedHashMap<>();
                for (EtfPriceHistory row : etfPriceHistoryService.latestBatch(
                        missingEtfCodes, fromDate, EtfPriceHistoryService.QFQ)) {
                    grouped.computeIfAbsent(row.getFundCode(), k -> new ArrayList<>())
                            .add(new EtfPriceSeriesSelector.Point(
                                    row.getTradeDate(), row.getClose(), row.getSource(), row.getAdjustmentType()));
                }
                grouped.forEach((code, pts) -> {
                    List<PricePositionCalculator.Bar> selected = EtfPriceSeriesSelector.select(pts, 120);
                    if (selected.size() >= 20) {
                        out.putIfAbsent(code, selected);
                    }
                });
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    private List<String> resolveCandidateIndexCodes(String rawCode, String name) {
        Set<String> cands = new LinkedHashSet<>();
        if (rawCode == null || rawCode.isBlank()) return List.of();
        String code = rawCode.trim();

        MarketQuotesEtfCatalog.Entry cat = MarketQuotesEtfCatalog.byCode(code);
        if (cat != null && cat.peIndexCode() != null && !cat.peIndexCode().isBlank()) {
            String ic = cat.peIndexCode().trim().toUpperCase(Locale.ROOT);
            if (MarketQuotesEtfCatalog.PE_POOL.equals(cat.peSource())) {
                cands.add(ic);
            } else if (MarketQuotesEtfCatalog.PE_CSINDEX.equals(cat.peSource())) {
                cands.add(ic);
                if (ic.matches("\\d{6}")) {
                    if (ic.startsWith("000")) cands.add("SH" + ic);
                    else if (ic.startsWith("399")) cands.add("SZ" + ic);
                    cands.add("CSI" + ic);
                } else if (ic.startsWith("H")) {
                    cands.add("CSI" + ic);
                }
            }
        }
        if (indexFundPool != null) {
            IndexFundPool.Fund f = indexFundPool.byEtfCode(code);
            if (f != null && f.indexCode() != null) cands.add(f.indexCode());
            String canon = NewsRadarRuleEngine.canonicalTargetCode(code, name);
            if (canon != null && !canon.equals(code)) {
                IndexFundPool.Fund aliasFund = indexFundPool.byEtfCode(canon);
                if (aliasFund != null && aliasFund.indexCode() != null) cands.add(aliasFund.indexCode());
            }
        }
        if (warehouseRepository != null) {
            try {
                var prof = warehouseRepository.latestIndexProfile("ETF:" + code);
                if (prof.isPresent() && prof.get().trackingIndexCode() != null && !prof.get().trackingIndexCode().isBlank()) {
                    cands.add(prof.get().trackingIndexCode());
                }
            } catch (Exception ignored) {}
        }
        return List.copyOf(cands);
    }

    private static String normalizeStockKey(String code, String name) {
        if (code != null && !code.isBlank()) {
            String digits = code.replaceAll("\\D", "");
            if (digits.length() >= 5) return digits;
            return code.trim().toUpperCase();
        }
        return name == null ? "" : name.replaceAll("\\s+", "").trim();
    }
}

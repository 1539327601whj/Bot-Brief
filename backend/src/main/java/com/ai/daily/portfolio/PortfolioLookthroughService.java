package com.ai.daily.portfolio;

import com.ai.daily.newsradar.NewsRadarRuleEngine;
import com.ai.daily.portfolio.PortfolioDTO.HoldingView;
import com.ai.daily.portfolio.PortfolioDTO.PortfolioOverviewView;
import com.ai.daily.screener.IndexFundPool;
import com.ai.daily.warehouse.WarehouseRepository;
import com.ai.daily.warehouse.WarehouseRows;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 持仓 ETF 底层重仓股穿透分析服务（100% 零外呼，复用本地 {@code md_index_constituent}，ADR-034）。
 *
 * <p>把用户持有的多只宽基/行业 ETF 与直持 A 股按权重穿透汇总，识别「表面分散买了多只 ETF、实则底层重仓同一批龙头股」的隐性集中度。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PortfolioLookthroughService {

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    private final PortfolioService portfolioService;
    @Nullable
    private final IndexFundPool indexFundPool;
    @Nullable
    private final WarehouseRepository warehouseRepository;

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

    public record LookthroughResponse(
            BigDecimal totalAssets,
            int totalHoldingsCount,
            int penetratedHoldingsCount,
            BigDecimal penetratedAssetsPct,
            BigDecimal identifiedAssetsPct,
            int overlapStockCount,
            List<UnderlyingStockExposure> topUnderlyings,
            List<String> unpenetratedHoldings,
            String summaryNote
    ) {}

    public LookthroughResponse analyze(Long userId, boolean demoMode) {
        PortfolioOverviewView ov = demoMode ? portfolioService.demoOverview() : portfolioService.overview(userId);
        if (ov == null || ov.holdings() == null || ov.holdings().isEmpty()) {
            return new LookthroughResponse(
                    BigDecimal.ZERO, 0, 0, BigDecimal.ZERO, BigDecimal.ZERO, 0,
                    List.of(), List.of(), "当前尚无云端持仓记录，导入持仓后即可自动穿透底层重仓股。");
        }

        Map<String, List<WarehouseRows.IndexConstituent>> constituentByHoldingCode = new LinkedHashMap<>();
        if (warehouseRepository != null) {
            for (HoldingView h : ov.holdings()) {
                if (!"ETF".equalsIgnoreCase(h.assetType())) continue;
                String indexCode = resolveIndexCodeForEtf(h.rawCode(), h.name());
                if (indexCode == null) continue;
                try {
                    List<WarehouseRows.IndexConstituent> list = warehouseRepository.latestConstituents(indexCode);
                    if (list != null && !list.isEmpty()) {
                        constituentByHoldingCode.put(h.rawCode(), list);
                    }
                } catch (Exception e) {
                    log.debug("读取 ETF {} 跟踪指数 {} 成分股跳过：{}", h.rawCode(), indexCode, e.getMessage());
                }
            }
        }
        return computeLookthrough(ov.totalAssets(), ov.holdings(), constituentByHoldingCode);
    }

    /** 纯函数穿透聚合算法（100% 确定性可单测）。 */
    public static LookthroughResponse computeLookthrough(
            BigDecimal totalAssets,
            List<HoldingView> holdings,
            Map<String, List<WarehouseRows.IndexConstituent>> constituentsByEtfCode) {

        BigDecimal safeTotal = (totalAssets != null && totalAssets.signum() > 0) ? totalAssets : BigDecimal.ZERO;
        if (holdings == null || holdings.isEmpty() || safeTotal.signum() <= 0) {
            return new LookthroughResponse(
                    safeTotal, 0, 0, BigDecimal.ZERO, BigDecimal.ZERO, 0,
                    List.of(), List.of(), "暂无可穿透的有效持仓市值。");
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

        BigDecimal identified = all.stream().map(UnderlyingStockExposure::effectiveValueYuan)
                .reduce(BigDecimal.ZERO, BigDecimal::add).multiply(HUNDRED).divide(safeTotal, 2, RoundingMode.HALF_UP);
        StringBuilder note = new StringBuilder();
        note.append(String.format("%d/%d 只持仓有成分数据（持仓市值占总资产 %s%%），已识别 %d 只底层股票",
                penetratedCount, holdings.size(), penetratedPct.toPlainString(), all.size()));
        if (overlapCount > 0) {
            note.append(String.format("，其中 %d 只被 2 只及以上 ETF/直持重叠持有，建议关注隐性集中度。", overlapCount));
        } else {
            note.append("，已知范围内未发现重叠。");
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
                note.toString());
    }

    private String resolveIndexCodeForEtf(String rawCode, String name) {
        if (indexFundPool == null || rawCode == null) return null;
        IndexFundPool.Fund f = indexFundPool.byEtfCode(rawCode.trim());
        if (f != null && f.indexCode() != null) return f.indexCode();
        String canon = NewsRadarRuleEngine.canonicalTargetCode(rawCode, name);
        if (canon != null && !canon.equals(rawCode.trim())) {
            IndexFundPool.Fund aliasFund = indexFundPool.byEtfCode(canon);
            if (aliasFund != null && aliasFund.indexCode() != null) return aliasFund.indexCode();
        }
        if (warehouseRepository != null) {
            try {
                var prof = warehouseRepository.latestIndexProfile("ETF:" + rawCode.trim());
                if (prof.isPresent() && prof.get().trackingIndexCode() != null && !prof.get().trackingIndexCode().isBlank()) {
                    return prof.get().trackingIndexCode();
                }
            } catch (Exception ignored) {}
        }
        return null;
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

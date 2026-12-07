package com.ai.daily.screener;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 行业经营与趋势截面汇总纯函数规则引擎（{@code stock_screening_rules.md} §9.14）。
 *
 * <p><b>设计边界</b>：
 * <ul>
 *   <li>零外部网络请求：输入为本地已保存的全市场快照 {@link StockRow} 列表（及可选的历史对照快照），
 *       彻底规避东财行业板块 {@code clist} 接口的 IP 封禁风险；</li>
 *   <li>严守章程 §1 禁止词表与 §9.12「只描述已披露的当期截面事实，不推断未来景气」纪律；</li>
 *   <li>单行业样本少于 {@value #MIN_INDUSTRY_SAMPLES} 只时跳过，避免极小样本中位数失真。</li>
 * </ul>
 */
public final class IndustryMomentumRules {

    public static final int MIN_INDUSTRY_SAMPLES = 3;

    public static final String STAGE_EXPANDING = "EXPANDING";
    public static final String STAGE_STEADY = "STEADY";
    public static final String STAGE_RECOVERING = "DIVERGENT_RECOVERING";
    public static final String STAGE_CONTRACTION = "CONTRACTION_RISK";

    public static final String DISCLAIMER =
            "本表为本地快照已披露财务与价格截面的规则化汇总，仅描述过去与当期事实，不代表未来行业预测，不构成投资建议、证券推荐或买卖依据。";

    private static final BigDecimal YI = BigDecimal.valueOf(100_000_000L);
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100L);

    private IndustryMomentumRules() {
    }

    public record IndustryRow(
            String industry,
            int stockCount,
            BigDecimal totalMarketCapYi,
            BigDecimal marketCapSharePct,
            BigDecimal marketCapShareDeltaPct,
            BigDecimal medianRoe,
            BigDecimal medianRevenueGrowth,
            BigDecimal medianProfitGrowth,
            BigDecimal dualExpandingRatioPct,
            BigDecimal medianPeTtm,
            BigDecimal medianChange60d,
            BigDecimal medianYtdChange,
            String stage,
            String stageLabel,
            String factNote
    ) {
    }

    public record RadarView(
            String snapshotTradeDate,
            String baselineTradeDate,
            int totalScannedStocks,
            int industryCount,
            int expandingCount,
            int contractionCount,
            List<IndustryRow> industries,
            List<String> contractionIndustries,
            String disclaimer
    ) {
    }

    public static RadarView evaluate(
            LocalDate snapshotDate,
            List<StockRow> currentRows,
            LocalDate baselineDate,
            List<StockRow> baselineRows) {
        if (currentRows == null || currentRows.isEmpty()) {
            return new RadarView(
                    snapshotDate == null ? null : snapshotDate.toString(),
                    baselineDate == null ? null : baselineDate.toString(),
                    0, 0, 0, 0, List.of(), List.of(), DISCLAIMER);
        }

        Map<String, List<StockRow>> grouped = groupValidStocks(currentRows);
        BigDecimal poolTotalCap = totalPoolCap(grouped);

        Map<String, BigDecimal> baselineShares = computeCapShares(groupValidStocks(baselineRows));
        boolean hasBaseline = baselineDate != null && !baselineShares.isEmpty()
                && (snapshotDate == null || !baselineDate.equals(snapshotDate));

        List<IndustryRow> rows = new ArrayList<>();
        int scannedStocks = 0;

        for (Map.Entry<String, List<StockRow>> entry : grouped.entrySet()) {
            List<StockRow> list = entry.getValue();
            if (list.size() < MIN_INDUSTRY_SAMPLES) {
                continue;
            }
            scannedStocks += list.size();
            String industry = entry.getKey();

            BigDecimal indCap = BigDecimal.ZERO;
            List<BigDecimal> roes = new ArrayList<>();
            List<BigDecimal> revGrowths = new ArrayList<>();
            List<BigDecimal> profGrowths = new ArrayList<>();
            List<BigDecimal> positivePes = new ArrayList<>();
            List<BigDecimal> chg60s = new ArrayList<>();
            List<BigDecimal> ytds = new ArrayList<>();
            int dualExpanding = 0;

            for (StockRow r : list) {
                BigDecimal cap = effectiveCap(r);
                if (cap != null && cap.signum() > 0) {
                    indCap = indCap.add(cap);
                }
                if (r.getRoe() != null) roes.add(r.getRoe());
                if (r.getRevenueGrowth() != null) revGrowths.add(r.getRevenueGrowth());
                if (r.getProfitGrowth() != null) profGrowths.add(r.getProfitGrowth());
                if (r.getPeTtm() != null && r.getPeTtm().signum() > 0 && r.getPeTtm().compareTo(BigDecimal.valueOf(300)) <= 0) {
                    positivePes.add(r.getPeTtm());
                }
                if (r.getChange60d() != null) chg60s.add(r.getChange60d());
                if (r.getYtdChange() != null) ytds.add(r.getYtdChange());

                boolean profitable = r.getPeTtm() != null && r.getPeTtm().signum() > 0;
                boolean revUp = r.getRevenueGrowth() != null && r.getRevenueGrowth().signum() > 0;
                boolean profUp = r.getProfitGrowth() != null && r.getProfitGrowth().signum() > 0;
                if (profitable && revUp && profUp) {
                    dualExpanding++;
                }
            }

            BigDecimal capYi = indCap.divide(YI, 1, RoundingMode.HALF_UP);
            BigDecimal sharePct = poolTotalCap.signum() > 0
                    ? indCap.multiply(HUNDRED).divide(poolTotalCap, 2, RoundingMode.HALF_UP)
                    : null;
            BigDecimal prevShare = hasBaseline ? baselineShares.get(industry) : null;
            BigDecimal shareDelta = (sharePct != null && prevShare != null)
                    ? sharePct.subtract(prevShare).setScale(2, RoundingMode.HALF_UP)
                    : null;

            BigDecimal medRoe = median(roes, 1);
            BigDecimal medRev = median(revGrowths, 1);
            BigDecimal medProf = median(profGrowths, 1);
            BigDecimal dualRatio = BigDecimal.valueOf(dualExpanding)
                    .multiply(HUNDRED)
                    .divide(BigDecimal.valueOf(list.size()), 1, RoundingMode.HALF_UP);
            BigDecimal medPe = median(positivePes, 1);
            BigDecimal med60 = median(chg60s, 1);
            BigDecimal medYtd = median(ytds, 1);

            StageVerdict verdict = classifyStage(medRoe, medRev, medProf, dualRatio, med60, shareDelta);

            rows.add(new IndustryRow(
                    industry,
                    list.size(),
                    capYi,
                    sharePct,
                    shareDelta,
                    medRoe,
                    medRev,
                    medProf,
                    dualRatio,
                    medPe,
                    med60,
                    medYtd,
                    verdict.stage(),
                    verdict.label(),
                    verdict.note()
            ));
        }

        // 排序：当期扩张在前，其次分化修复与经营平稳，收缩风险排末尾；同档按双正扩张占比与中位净利同比降序
        rows.sort(Comparator
                .comparingInt((IndustryRow r) -> stageOrder(r.stage()))
                .thenComparing(IndustryRow::dualExpandingRatioPct, Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(IndustryRow::medianProfitGrowth, Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(IndustryRow::totalMarketCapYi, Comparator.nullsLast(Comparator.reverseOrder())));

        int expandingCount = 0;
        List<String> contractionList = new ArrayList<>();
        for (IndustryRow r : rows) {
            if (STAGE_EXPANDING.equals(r.stage())) expandingCount++;
            if (STAGE_CONTRACTION.equals(r.stage())) contractionList.add(r.industry());
        }

        return new RadarView(
                snapshotDate == null ? null : snapshotDate.toString(),
                hasBaseline ? baselineDate.toString() : null,
                scannedStocks,
                rows.size(),
                expandingCount,
                contractionList.size(),
                List.copyOf(rows),
                List.copyOf(contractionList),
                DISCLAIMER
        );
    }

    private record StageVerdict(String stage, String label, String note) {
    }

    private static StageVerdict classifyStage(
            BigDecimal medRoe,
            BigDecimal medRev,
            BigDecimal medProf,
            BigDecimal dualRatio,
            BigDecimal med60,
            BigDecimal shareDelta) {
        double roe = medRoe == null ? 0.0 : medRoe.doubleValue();
        double rev = medRev == null ? 0.0 : medRev.doubleValue();
        double prof = medProf == null ? 0.0 : medProf.doubleValue();
        double dual = dualRatio == null ? 0.0 : dualRatio.doubleValue();
        double c60 = med60 == null ? 0.0 : med60.doubleValue();

        if (medRev != null && medProf != null
                && rev > 5.0 && prof > 8.0 && dual >= 50.0 && roe >= 8.0) {
            return new StageVerdict(
                    STAGE_EXPANDING,
                    "当期扩张",
                    String.format("样本中位营收同比 %+.1f%%、净利同比 %+.1f%%，%.0f%% 样本盈利且双正增长", rev, prof, dual));
        }

        if (medRev != null && medProf != null
                && rev < -3.0 && prof < -8.0 && dual < 35.0) {
            String shareNote = shareDelta != null && shareDelta.doubleValue() < -0.15
                    ? String.format("，市值权重较基期变化 %+.2f%%", shareDelta.doubleValue())
                    : "";
            return new StageVerdict(
                    STAGE_CONTRACTION,
                    "当期收缩风险",
                    String.format("中位营收同比 %.1f%%、净利同比 %.1f%%，双正样本仅 %.0f%%%s；需人工核实是否处于长期收缩周期",
                            rev, prof, dual, shareNote));
        }

        if (dual >= 35.0 && (c60 > 0.0 || rev > 0.0 || prof > 0.0)) {
            return new StageVerdict(
                    STAGE_RECOVERING,
                    "分化修复",
                    String.format("盈利且双正样本占 %.0f%%，中位 60 日价格变化 %+.1f%%，行业内部表现分化", dual, c60));
        }

        return new StageVerdict(
                STAGE_STEADY,
                "经营平稳",
                String.format("样本中位 ROE %.1f%%，双正样本占 %.0f%%，未触发扩张或收缩阈值", roe, dual));
    }

    private static int stageOrder(String stage) {
        return switch (stage) {
            case STAGE_EXPANDING -> 0;
            case STAGE_RECOVERING -> 1;
            case STAGE_STEADY -> 2;
            case STAGE_CONTRACTION -> 3;
            default -> 4;
        };
    }

    private static Map<String, List<StockRow>> groupValidStocks(List<StockRow> rows) {
        Map<String, List<StockRow>> map = new LinkedHashMap<>();
        if (rows == null) return map;
        for (StockRow r : rows) {
            if (r == null || r.isEtf() || r.isIndustryUnknown()) continue;
            String ind = r.getIndustry() == null ? "" : r.getIndustry().trim();
            if (ind.isEmpty() || "未知".equals(ind) || "-".equals(ind)) continue;
            String name = r.getName() == null ? "" : r.getName().toUpperCase();
            if (name.contains("ST") || name.contains("退")) continue;
            map.computeIfAbsent(ind, k -> new ArrayList<>()).add(r);
        }
        return map;
    }

    private static BigDecimal totalPoolCap(Map<String, List<StockRow>> grouped) {
        BigDecimal total = BigDecimal.ZERO;
        for (List<StockRow> list : grouped.values()) {
            if (list.size() < MIN_INDUSTRY_SAMPLES) continue;
            for (StockRow r : list) {
                BigDecimal cap = effectiveCap(r);
                if (cap != null && cap.signum() > 0) {
                    total = total.add(cap);
                }
            }
        }
        return total;
    }

    private static Map<String, BigDecimal> computeCapShares(Map<String, List<StockRow>> grouped) {
        BigDecimal total = totalPoolCap(grouped);
        if (total.signum() <= 0) return Map.of();
        Map<String, BigDecimal> out = new LinkedHashMap<>();
        for (Map.Entry<String, List<StockRow>> entry : grouped.entrySet()) {
            if (entry.getValue().size() < MIN_INDUSTRY_SAMPLES) continue;
            BigDecimal sum = BigDecimal.ZERO;
            for (StockRow r : entry.getValue()) {
                BigDecimal cap = effectiveCap(r);
                if (cap != null && cap.signum() > 0) sum = sum.add(cap);
            }
            out.put(entry.getKey(), sum.multiply(HUNDRED).divide(total, 2, RoundingMode.HALF_UP));
        }
        return out;
    }

    private static BigDecimal effectiveCap(StockRow r) {
        return r.getTotalMarketCap() != null ? r.getTotalMarketCap() : r.getFloatMarketCap();
    }

    static BigDecimal median(List<BigDecimal> values, int scale) {
        if (values == null || values.isEmpty()) return null;
        List<BigDecimal> sorted = new ArrayList<>(values);
        sorted.sort(Comparator.naturalOrder());
        int n = sorted.size();
        if (n % 2 == 1) {
            return sorted.get(n / 2).setScale(scale, RoundingMode.HALF_UP);
        }
        return sorted.get(n / 2 - 1)
                .add(sorted.get(n / 2))
                .divide(BigDecimal.valueOf(2L), scale, RoundingMode.HALF_UP);
    }
}

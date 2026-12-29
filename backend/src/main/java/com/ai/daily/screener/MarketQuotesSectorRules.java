package com.ai.daily.screener;

import com.ai.daily.screener.MarketQuotesSectorDTO.SectorEtfHighlight;
import com.ai.daily.screener.MarketQuotesSectorDTO.SectorEtfItem;
import com.ai.daily.screener.MarketQuotesSectorDTO.SectorRotationCell;
import com.ai.daily.screener.MarketQuotesSectorDTO.SectorRotationRow;
import com.ai.daily.screener.MarketQuotesSectorDTO.SectorRotationView;
import com.ai.daily.screener.MarketQuotesSectorDTO.SectorRow;
import com.ai.daily.screener.MarketQuotesSectorDTO.SectorSnapshotView;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 11 同质板块分类与板块轮动热力矩阵纯规则引擎（零 I/O，便于精确单测）。
 *
 * <ul>
 *   <li>板块均涨跌与涨/平/跌分布严格按「同指数赛道去重（每条赛道取 1 只有效龙头代表 ETF）」等权计算，消除多只姐妹 ETF 重复加权失真；</li>
 *   <li>板块展开明细保留全部 138 只旗舰 ETF，成交额合计与交易所官方 T+1 净申赎按板块内全部有效 ETF 汇总；</li>
 *   <li>缺失字段一律保持 {@code null}，绝不伪造 0 填坑。</li>
 * </ul>
 */
public final class MarketQuotesSectorRules {

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100L);
    private static final BigDecimal YI = BigDecimal.valueOf(100_000_000L);

    private MarketQuotesSectorRules() {}

    /** 单只 ETF 在某交易日的标准化观察值（由持久化日 K 或实时报价统一归一化）。 */
    public record EtfDailyObservation(
            String code,
            BigDecimal price,
            BigDecimal pctChange,
            BigDecimal amountYi,
            BigDecimal marketCapYi,
            BigDecimal netFlowYi
    ) {}

    /**
     * 估算历史成交额（亿元）：优先采用交易所净申赎账本的精确成交额，缺失时按「收盘价 × 成交量(手) × 100」估算。
     */
    public static BigDecimal estimateAmountYi(
            BigDecimal closePrice, BigDecimal volumeLots, BigDecimal exactTurnoverYuan) {
        if (exactTurnoverYuan != null && exactTurnoverYuan.signum() > 0) {
            return exactTurnoverYuan.divide(YI, 2, RoundingMode.HALF_UP);
        }
        if (closePrice == null || closePrice.signum() <= 0
                || volumeLots == null || volumeLots.signum() <= 0) {
            return null;
        }
        return closePrice.multiply(volumeLots).multiply(HUNDRED).divide(YI, 2, RoundingMode.HALF_UP);
    }

    /** 将元折算为亿元（保留 2 位小数）；输入为 null 返回 null。 */
    public static BigDecimal yuanToYi(BigDecimal yuan) {
        if (yuan == null) return null;
        return yuan.divide(YI, 2, RoundingMode.HALF_UP);
    }

    /** 兜底计算日涨跌幅（当落库行 pct_change 为空且存在上一交易日收盘价时）。 */
    public static BigDecimal resolvePctChange(
            BigDecimal storedPct, BigDecimal closePrice, BigDecimal prevClosePrice) {
        if (storedPct != null) return storedPct;
        if (closePrice != null && closePrice.signum() > 0
                && prevClosePrice != null && prevClosePrice.signum() > 0) {
            return closePrice.subtract(prevClosePrice)
                    .multiply(HUNDRED)
                    .divide(prevClosePrice, 4, RoundingMode.HALF_UP);
        }
        return null;
    }

    /** 构建单日 11 同质板块分类快照（默认按板块均涨跌降序）。 */
    public static SectorSnapshotView buildSnapshot(
            LocalDate tradeDate,
            boolean intradayLive,
            boolean amountEstimated,
            Map<String, EtfDailyObservation> obsByCode,
            List<LocalDate> availableDates,
            String updatedAt) {
        List<MarketQuotesEtfCatalog.Entry> catalog = MarketQuotesEtfCatalog.ALL;
        Map<String, List<MarketQuotesEtfCatalog.Entry>> bySector = groupByRotationSector(catalog);

        List<SectorRow> rows = new ArrayList<>(MarketQuotesEtfCatalog.ROTATION_SECTOR_ORDER.size());
        int totalValidTracks = 0;
        int totalCatalogTracks = 0;
        int totalValidEtfs = 0;
        int totalNetFlowCovered = 0;

        for (String secName : MarketQuotesEtfCatalog.ROTATION_SECTOR_ORDER) {
            List<MarketQuotesEtfCatalog.Entry> entries = bySector.getOrDefault(secName, List.of());
            SectorRow row = buildSectorRow(secName, entries, obsByCode);
            rows.add(row);
            totalValidTracks += row.trackCount();
            totalCatalogTracks += row.catalogTrackCount();
            totalValidEtfs += row.etfCount();
            totalNetFlowCovered += row.netFlowCoveredCount();
        }

        rows.sort(Comparator
                .comparing(SectorRow::avgPctChange, Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparingInt(s -> MarketQuotesEtfCatalog.ROTATION_SECTOR_ORDER.indexOf(s.sectorKey())));

        List<String> dateStrings = availableDates == null
                ? List.of()
                : availableDates.stream().map(LocalDate::toString).toList();
        String earliest = dateStrings.isEmpty() ? (tradeDate == null ? null : tradeDate.toString()) : dateStrings.get(0);
        String latest = dateStrings.isEmpty() ? (tradeDate == null ? null : tradeDate.toString()) : dateStrings.get(dateStrings.size() - 1);

        String prevDate = null;
        String nextDate = null;
        if (tradeDate != null && availableDates != null && !availableDates.isEmpty()) {
            for (LocalDate d : availableDates) {
                if (d.isBefore(tradeDate)) {
                    prevDate = d.toString();
                } else if (d.isAfter(tradeDate)) {
                    nextDate = d.toString();
                    break;
                }
            }
        }

        String netFlowNote;
        if (totalNetFlowCovered > 0) {
            netFlowNote = "交易所官方 T+1 净申赎（已覆盖 " + totalNetFlowCovered + "/" + catalog.size() + " 只 ETF）";
        } else if (intradayLive) {
            netFlowNote = "今日官方净申赎将于次日早间（T+1）披露，历史交易日已自动对齐展示";
        } else {
            netFlowNote = "该历史日期暂无交易所官方份额净申赎记录（净申赎账本覆盖近约 2 年）";
        }

        return new SectorSnapshotView(
                tradeDate == null ? "" : tradeDate.toString(),
                intradayLive,
                amountEstimated,
                rows.size(),
                totalValidTracks,
                totalCatalogTracks,
                totalValidEtfs,
                catalog.size(),
                earliest,
                latest,
                prevDate,
                nextDate,
                dateStrings,
                netFlowNote,
                updatedAt == null ? "" : updatedAt,
                rows);
    }

    /** 构建多交易日板块轮动热力矩阵（默认按区间累计涨跌幅降序）。 */
    public static SectorRotationView buildRotation(
            int requestedDays,
            List<LocalDate> windowDatesAsc,
            LocalDate intradayDate,
            Map<LocalDate, Map<String, EtfDailyObservation>> obsByDate,
            List<LocalDate> availableDates,
            SectorSnapshotView selectedDaySnapshot) {
        Map<String, List<MarketQuotesEtfCatalog.Entry>> bySector = groupByRotationSector(MarketQuotesEtfCatalog.ALL);
        List<String> dateLabels = windowDatesAsc.stream().map(LocalDate::toString).toList();
        boolean intradayIncluded = intradayDate != null
                && !windowDatesAsc.isEmpty()
                && windowDatesAsc.get(windowDatesAsc.size() - 1).equals(intradayDate);

        List<SectorRotationRow> rows = new ArrayList<>(MarketQuotesEtfCatalog.ROTATION_SECTOR_ORDER.size());
        for (String secName : MarketQuotesEtfCatalog.ROTATION_SECTOR_ORDER) {
            List<MarketQuotesEtfCatalog.Entry> entries = bySector.getOrDefault(secName, List.of());
            int catalogTrackCount = countUniqueTracks(entries);
            List<SectorRotationCell> cells = new ArrayList<>(windowDatesAsc.size());

            double compoundFactor = 1.0;
            boolean hasAnyDay = false;
            int winDays = 0;
            int lossDays = 0;
            int flatDays = 0;
            BigDecimal latestPct = null;

            for (LocalDate d : windowDatesAsc) {
                Map<String, EtfDailyObservation> dayObs = obsByDate.getOrDefault(d, Map.of());
                DaySectorAgg agg = aggregateDayTracks(entries, dayObs);
                boolean isLiveCell = intradayDate != null && d.equals(intradayDate);
                cells.add(new SectorRotationCell(
                        d.toString(),
                        agg.avgPct(),
                        agg.up(),
                        agg.flat(),
                        agg.down(),
                        agg.trackCount(),
                        isLiveCell));
                if (agg.avgPct() != null) {
                    hasAnyDay = true;
                    compoundFactor *= (1.0 + agg.avgPct().doubleValue() / 100.0);
                    int sgn = agg.avgPct().setScale(2, RoundingMode.HALF_UP).signum();
                    if (sgn > 0) winDays++;
                    else if (sgn < 0) lossDays++;
                    else flatDays++;
                    latestPct = agg.avgPct();
                }
            }

            BigDecimal cumulativePct = hasAnyDay
                    ? BigDecimal.valueOf((compoundFactor - 1.0) * 100.0).setScale(2, RoundingMode.HALF_UP)
                    : null;

            rows.add(new SectorRotationRow(
                    secName,
                    secName,
                    MarketQuotesEtfCatalog.isGrowthMainlineRotationSector(secName),
                    catalogTrackCount,
                    entries.size(),
                    cells,
                    cumulativePct,
                    winDays,
                    lossDays,
                    flatDays,
                    latestPct));
        }

        rows.sort(Comparator
                .comparing(SectorRotationRow::cumulativePct, Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparingInt(r -> MarketQuotesEtfCatalog.ROTATION_SECTOR_ORDER.indexOf(r.sectorKey())));

        List<String> allDates = availableDates == null
                ? List.of()
                : availableDates.stream().map(LocalDate::toString).toList();
        String earliest = allDates.isEmpty()
                ? (dateLabels.isEmpty() ? null : dateLabels.get(0))
                : allDates.get(0);
        String latest = allDates.isEmpty()
                ? (dateLabels.isEmpty() ? null : dateLabels.get(dateLabels.size() - 1))
                : allDates.get(allDates.size() - 1);
        String endDate = dateLabels.isEmpty()
                ? (selectedDaySnapshot == null ? "" : selectedDaySnapshot.tradeDate())
                : dateLabels.get(dateLabels.size() - 1);

        return new SectorRotationView(
                requestedDays,
                windowDatesAsc.size(),
                endDate,
                earliest,
                latest,
                intradayIncluded,
                allDates,
                dateLabels,
                rows,
                selectedDaySnapshot);
    }

    private record DaySectorAgg(BigDecimal avgPct, int up, int flat, int down, int trackCount, Set<String> repCodes) {}

    /** 按同指数赛道去重（每条赛道取目录顺序首只有效 ETF）计算板块日均涨跌与涨跌分布。 */
    private static DaySectorAgg aggregateDayTracks(
            List<MarketQuotesEtfCatalog.Entry> entries,
            Map<String, EtfDailyObservation> obsByCode) {
        Map<String, BigDecimal> repPctByTrack = new LinkedHashMap<>();
        Set<String> repCodes = new LinkedHashSet<>();

        for (MarketQuotesEtfCatalog.Entry e : entries) {
            String tk = e.trackKey();
            if (repPctByTrack.containsKey(tk)) continue;
            EtfDailyObservation obs = obsByCode == null ? null : obsByCode.get(e.code());
            if (obs != null && obs.pctChange() != null) {
                repPctByTrack.put(tk, obs.pctChange());
                repCodes.add(e.code());
            }
        }

        if (repPctByTrack.isEmpty()) {
            return new DaySectorAgg(null, 0, 0, 0, 0, repCodes);
        }

        BigDecimal sum = BigDecimal.ZERO;
        int up = 0;
        int flat = 0;
        int down = 0;
        for (BigDecimal pct : repPctByTrack.values()) {
            sum = sum.add(pct);
            int sgn = pct.setScale(2, RoundingMode.HALF_UP).signum();
            if (sgn > 0) up++;
            else if (sgn < 0) down++;
            else flat++;
        }
        BigDecimal avg = sum.divide(BigDecimal.valueOf(repPctByTrack.size()), 2, RoundingMode.HALF_UP);
        return new DaySectorAgg(avg, up, flat, down, repPctByTrack.size(), repCodes);
    }

    private static SectorRow buildSectorRow(
            String sectorName,
            List<MarketQuotesEtfCatalog.Entry> entries,
            Map<String, EtfDailyObservation> obsByCode) {
        int catalogTrackCount = countUniqueTracks(entries);
        DaySectorAgg agg = aggregateDayTracks(entries, obsByCode);

        // 若某赛道当日全部无有效涨跌幅，仍把目录首只标为默认主代表，便于前端展示
        Set<String> coveredTracks = new LinkedHashSet<>();
        for (String c : agg.repCodes()) {
            MarketQuotesEtfCatalog.Entry found = MarketQuotesEtfCatalog.byCode(c);
            if (found != null) coveredTracks.add(found.trackKey());
        }
        Set<String> displayRepCodes = new LinkedHashSet<>(agg.repCodes());
        for (MarketQuotesEtfCatalog.Entry e : entries) {
            if (coveredTracks.add(e.trackKey())) {
                displayRepCodes.add(e.code());
            }
        }

        List<SectorEtfItem> items = new ArrayList<>(entries.size());
        int validEtfs = 0;
        BigDecimal amountSum = BigDecimal.ZERO;
        boolean hasAmount = false;
        BigDecimal mcapSum = BigDecimal.ZERO;
        boolean hasMcap = false;
        BigDecimal netFlowSum = BigDecimal.ZERO;
        int netFlowCovered = 0;

        SectorEtfHighlight leader = null;
        BigDecimal leaderRawPct = null;
        SectorEtfHighlight laggard = null;
        BigDecimal laggardRawPct = null;

        for (MarketQuotesEtfCatalog.Entry e : entries) {
            EtfDailyObservation obs = obsByCode == null ? null : obsByCode.get(e.code());
            BigDecimal price = obs == null ? null : obs.price();
            BigDecimal pct = obs == null ? null : obs.pctChange();
            BigDecimal amtYi = obs == null ? null : obs.amountYi();
            BigDecimal mcapYi = obs == null ? null : obs.marketCapYi();
            BigDecimal flowYi = obs == null ? null : obs.netFlowYi();

            if (pct != null || (price != null && price.signum() > 0)) {
                validEtfs++;
            }
            if (amtYi != null && amtYi.signum() > 0) {
                amountSum = amountSum.add(amtYi);
                hasAmount = true;
            }
            if (mcapYi != null && mcapYi.signum() > 0) {
                mcapSum = mcapSum.add(mcapYi);
                hasMcap = true;
            }
            if (flowYi != null) {
                netFlowSum = netFlowSum.add(flowYi);
                netFlowCovered++;
            }
            if (pct != null) {
                BigDecimal pct2 = pct.setScale(2, RoundingMode.HALF_UP);
                if (pct2.signum() > 0 && (leaderRawPct == null || pct.compareTo(leaderRawPct) > 0)) {
                    leader = new SectorEtfHighlight(e.code(), e.name(), pct2);
                    leaderRawPct = pct;
                }
                if (pct2.signum() < 0 && (laggardRawPct == null || pct.compareTo(laggardRawPct) < 0)) {
                    laggard = new SectorEtfHighlight(e.code(), e.name(), pct2);
                    laggardRawPct = pct;
                }
            }

            items.add(new SectorEtfItem(
                    e.code(),
                    e.name(),
                    sectorName,
                    e.trackName(),
                    displayRepCodes.contains(e.code()),
                    e.isGrowthMainline(),
                    price,
                    pct == null ? null : pct.setScale(2, RoundingMode.HALF_UP),
                    amtYi,
                    mcapYi,
                    flowYi,
                    3));
        }

        // 展开明细默认按当日涨跌幅降序、成交额次序
        items.sort(Comparator
                .comparing(SectorEtfItem::pctChange, Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(SectorEtfItem::amountYi, Comparator.nullsLast(Comparator.reverseOrder())));

        return new SectorRow(
                sectorName,
                sectorName,
                MarketQuotesEtfCatalog.isGrowthMainlineRotationSector(sectorName),
                agg.trackCount(),
                catalogTrackCount,
                validEtfs,
                entries.size(),
                agg.avgPct(),
                agg.up(),
                agg.flat(),
                agg.down(),
                leader,
                laggard,
                hasAmount ? amountSum.setScale(2, RoundingMode.HALF_UP) : null,
                hasMcap ? mcapSum.setScale(1, RoundingMode.HALF_UP) : null,
                netFlowCovered > 0 ? netFlowSum.setScale(2, RoundingMode.HALF_UP) : null,
                netFlowCovered,
                items);
    }

    private static Map<String, List<MarketQuotesEtfCatalog.Entry>> groupByRotationSector(
            List<MarketQuotesEtfCatalog.Entry> catalog) {
        Map<String, List<MarketQuotesEtfCatalog.Entry>> map = new LinkedHashMap<>();
        for (String sec : MarketQuotesEtfCatalog.ROTATION_SECTOR_ORDER) {
            map.put(sec, new ArrayList<>());
        }
        for (MarketQuotesEtfCatalog.Entry e : catalog) {
            map.computeIfAbsent(e.rotationSector(), k -> new ArrayList<>()).add(e);
        }
        return map;
    }

    private static int countUniqueTracks(List<MarketQuotesEtfCatalog.Entry> entries) {
        Set<String> tracks = new LinkedHashSet<>();
        for (MarketQuotesEtfCatalog.Entry e : entries) {
            tracks.add(e.trackKey());
        }
        return tracks.size();
    }
}

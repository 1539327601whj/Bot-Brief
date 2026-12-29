package com.ai.daily.newsradar;

import com.ai.daily.entity.EtfPriceHistory;
import com.ai.daily.newsradar.NewsRadarDTO.TrackBackfillResponse;
import com.ai.daily.newsradar.NewsRadarDTO.TrackStatsResponse;
import com.ai.daily.newsradar.NewsRadarDTO.TrackTargetStat;
import com.ai.daily.newsradar.NewsRadarRepository.StoredNewsRow;
import com.ai.daily.newsradar.NewsRadarRuleEngine.TargetSpec;
import com.ai.daily.screener.ChinaTradingCalendar;
import com.ai.daily.screener.EtfPriceSeriesSelector;
import com.ai.daily.service.EtfPriceHistoryService;
import com.ai.daily.warehouse.InstrumentCode;
import com.ai.daily.warehouse.WarehouseRepository;
import com.ai.daily.warehouse.WarehouseRows;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.lang.Nullable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * L1 / L2 重磅新闻「事后 T+1 / T+3 真实兑现度」自动回填服务（ADR-029）。
 *
 * <p>零外呼仅复用本地同源前复权日线（优先 {@code md_price_daily}，回退 {@code etf_price_history}），
 * 严防跨源混算：
 * <ul>
 *   <li>盘前/盘中消息（{@code publishedAt < 15:00} 且发布日为交易日）：以<b>上一交易日收盘价</b>为基准，
 *       T+1 为发布日当日收盘涨跌幅，T+3 为发布日后第 2 个交易日收盘涨跌幅；</li>
 *   <li>盘后/休市消息（{@code publishedAt >= 15:00} 或非交易日）：以<b>发布日当天或之前最近交易日收盘价</b>为基准，
 *       T+1 为发布后第 1 个交易日收盘涨跌幅，T+3 为发布后第 3 个交易日收盘涨跌幅。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class NewsRadarTrackBackfillService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final LocalTime MARKET_CLOSE = LocalTime.of(15, 0);

    private final NewsRadarRepository newsRadarRepository;
    @Nullable
    private final WarehouseRepository warehouseRepository;
    @Nullable
    private final EtfPriceHistoryService etfPriceHistoryService;

    @Value("${news.radar.track-backfill-enabled:true}")
    private boolean schedulerEnabled;

    public record ClosePoint(LocalDate date, BigDecimal close) {}

    public record ReturnPair(BigDecimal t1ReturnPct, BigDecimal t3ReturnPct) {}

    /** 每个交易日 15:30 收盘落库后，自动回填近 14 天内尚未结算的 L1/L2 新闻 T+1 / T+3 真实涨跌幅。 */
    @Scheduled(cron = "0 52 15 * * MON-FRI", zone = "Asia/Shanghai")
    public void scheduledDailyBackfill() {
        if (!schedulerEnabled) return;
        LocalDate today = LocalDate.now(SHANGHAI);
        if (!ChinaTradingCalendar.isTradingDay(today)) {
            return;
        }
        try {
            TrackBackfillResponse res = backfillRecentTracks(14, 150);
            if (res.updatedCount() > 0) {
                log.info("新闻 T+1/T+3 事后兑现度自动回填完成：扫描 {} 条，更新 {} 条",
                        res.scannedCount(), res.updatedCount());
            }
        } catch (Exception e) {
            log.debug("新闻 T+1/T+3 自动回填跳过：{}", e.getMessage());
        }
    }

    public TrackBackfillResponse backfillRecentTracks(int lookbackDays, int maxItems) {
        LocalDate today = LocalDate.now(SHANGHAI);
        LocalDate fromDate = today.minusDays(Math.max(3, Math.min(45, lookbackDays)));
        List<StoredNewsRow> unsettled = newsRadarRepository.findUnsettledForTrackBackfill(
                fromDate, today, Math.max(10, Math.min(200, maxItems)));
        if (unsettled.isEmpty()) {
            return new TrackBackfillResponse(0, 0, "近期 L1/L2 重磅资讯均已完成 T+1/T+3 事后验证，暂无待回填记录。");
        }

        // 按主关联标的分组（优先主 ETF，若为纯个股新闻则回退首位 A 股代码），避免重复查库
        Map<String, List<StoredNewsRow>> byCode = new LinkedHashMap<>();
        for (StoredNewsRow row : unsettled) {
            String code = resolveTrackTargetCode(row);
            if (code == null) continue;
            byCode.computeIfAbsent(code, k -> new ArrayList<>()).add(row);
        }

        int updated = 0;
        LocalDate barFrom = fromDate.minusDays(15);
        for (Map.Entry<String, List<StoredNewsRow>> entry : byCode.entrySet()) {
            String code = entry.getKey();
            List<ClosePoint> bars = loadLocalCloseSeries(code, barFrom, today);
            if (bars.size() < 2) continue;

            for (StoredNewsRow row : entry.getValue()) {
                ReturnPair pair = computeT1T3Returns(row.news().publishedAt(), bars);
                BigDecimal newT1 = row.news().t1ReturnPct() == null ? pair.t1ReturnPct() : null;
                BigDecimal newT3 = row.news().t3ReturnPct() == null ? pair.t3ReturnPct() : null;
                if (newT1 != null || newT3 != null) {
                    newsRadarRepository.updateTrackReturns(row.id(), newT1, newT3);
                    updated++;
                }
            }
        }

        String msg = updated > 0
                ? String.format("已利用本地同源前复权日线完成回填：扫描 %d 条待验证 L1/L2 新闻，更新 %d 条 T+1/T+3 真实涨跌幅。",
                        unsettled.size(), updated)
                : String.format("已扫描 %d 条近期 L1/L2 新闻，等待后续交易日收盘数据补齐后自动结算。", unsettled.size());
        return new TrackBackfillResponse(unsettled.size(), updated, msg);
    }

    /** 汇总近 N 天已完成事后验证的 L1/L2 重磅新闻客观兑现统计（零外呼纯读库）。 */
    public TrackStatsResponse computeTrackStats(int days) {
        int safeDays = Math.max(7, Math.min(90, days));
        LocalDate fromDate = LocalDate.now(SHANGHAI).minusDays(safeDays);
        List<StoredNewsRow> settled = newsRadarRepository.querySettledForStats(fromDate, 600);
        return aggregateTrackStats(safeDays, settled);
    }

    static TrackStatsResponse aggregateTrackStats(int days, List<StoredNewsRow> rows) {
        if (rows == null || rows.isEmpty()) {
            return new TrackStatsResponse(
                    days, 0, 0, null, null, null, null, 0, null, null, List.of(),
                    "近 " + days + " 天暂无已完成 T+1/T+3 结算的重磅新闻样本（收盘后系统将自动回填，或点击「回填 T+N 兑现度」立即结算）。");
        }
        int bullTotal = 0, bullT1Cnt = 0, bullT1Hit = 0, bullT3Cnt = 0, bullT3Hit = 0;
        double bullT1Sum = 0.0, bullT3Sum = 0.0;
        int bearTotal = 0, bearT1Cnt = 0, bearT1Hit = 0;
        double bearT1Sum = 0.0;

        Map<String, List<StoredNewsRow>> byTarget = new LinkedHashMap<>();
        for (StoredNewsRow r : rows) {
            if (r == null || r.news() == null) continue;
            BigDecimal t1 = r.news().t1ReturnPct();
            BigDecimal t3 = r.news().t3ReturnPct();
            String pol = r.news().polarity();
            if (NewsRadarDTO.POLARITY_BULLISH.equals(pol)) {
                bullTotal++;
                if (t1 != null) {
                    bullT1Cnt++;
                    bullT1Sum += t1.doubleValue();
                    if (t1.signum() > 0) bullT1Hit++;
                }
                if (t3 != null) {
                    bullT3Cnt++;
                    bullT3Sum += t3.doubleValue();
                    if (t3.signum() > 0) bullT3Hit++;
                }
            } else if (NewsRadarDTO.POLARITY_BEARISH.equals(pol)) {
                bearTotal++;
                if (t1 != null) {
                    bearT1Cnt++;
                    bearT1Sum += t1.doubleValue();
                    if (t1.signum() < 0) bearT1Hit++;
                }
            }
            String code = resolveTrackTargetCode(r);
            if (code != null) {
                byTarget.computeIfAbsent(code, k -> new ArrayList<>()).add(r);
            }
        }

        List<TrackTargetStat> targetStats = new ArrayList<>();
        for (Map.Entry<String, List<StoredNewsRow>> e : byTarget.entrySet()) {
            String code = e.getKey();
            List<StoredNewsRow> list = e.getValue();
            int t1c = 0, t1Pos = 0, t3c = 0, t3Pos = 0;
            double t1s = 0.0, t3s = 0.0;
            for (StoredNewsRow r : list) {
                if (r.news().t1ReturnPct() != null) {
                    t1c++;
                    double v = r.news().t1ReturnPct().doubleValue();
                    t1s += v;
                    if (v > 0) t1Pos++;
                }
                if (r.news().t3ReturnPct() != null) {
                    t3c++;
                    double v = r.news().t3ReturnPct().doubleValue();
                    t3s += v;
                    if (v > 0) t3Pos++;
                }
            }
            TargetSpec spec = NewsRadarRuleEngine.findTarget(code);
            String name = spec != null ? spec.name() : code;
            targetStats.add(new TrackTargetStat(
                    code, name, list.size(),
                    t1c > 0 ? round1(t1Pos * 100.0 / t1c) : null,
                    t1c > 0 ? round2(t1s / t1c) : null,
                    t3c > 0 ? round1(t3Pos * 100.0 / t3c) : null,
                    t3c > 0 ? round2(t3s / t3c) : null
            ));
        }
        targetStats.sort(Comparator.comparingInt(TrackTargetStat::sampleCount).reversed());
        List<TrackTargetStat> topTargets = targetStats.stream().limit(6).toList();

        String sampleHint = rows.size() < 20
                ? "（当前有效样本仅 " + rows.size() + " 条，低于 20 条统计门槛，仅供参考）"
                : "";
        return new TrackStatsResponse(
                days,
                rows.size(),
                bullTotal,
                bullT1Cnt > 0 ? round1(bullT1Hit * 100.0 / bullT1Cnt) : null,
                bullT1Cnt > 0 ? round2(bullT1Sum / bullT1Cnt) : null,
                bullT3Cnt > 0 ? round1(bullT3Hit * 100.0 / bullT3Cnt) : null,
                bullT3Cnt > 0 ? round2(bullT3Sum / bullT3Cnt) : null,
                bearTotal,
                bearT1Cnt > 0 ? round1(bearT1Hit * 100.0 / bearT1Cnt) : null,
                bearT1Cnt > 0 ? round2(bearT1Sum / bearT1Cnt) : null,
                topTargets,
                "新闻即时反应口径：基于近 " + days + " 天已结算的 " + rows.size()
                        + " 条 L1/L2 重磅消息（盘中新闻以昨收为基准看当日收盘，收盘后以当日收盘为基准；与大盘收盘信号 T+1/T+3/T+5 口径独立分列不混算）"
                        + sampleHint
        );
    }

    private static Double round1(double v) {
        return BigDecimal.valueOf(v).setScale(1, RoundingMode.HALF_UP).doubleValue();
    }

    private static Double round2(double v) {
        return BigDecimal.valueOf(v).setScale(2, RoundingMode.HALF_UP).doubleValue();
    }

    /**
     * 纯函数计算单条新闻发布后对应主关联 ETF 的 T+1 / T+3 真实涨跌幅（%），便于单测精确验证。
     */
    static ReturnPair computeT1T3Returns(LocalDateTime publishedAt, List<ClosePoint> ascendingBars) {
        if (publishedAt == null || ascendingBars == null || ascendingBars.size() < 2) {
            return new ReturnPair(null, null);
        }
        LocalDate pubDate = publishedAt.toLocalDate();
        boolean beforeClose = publishedAt.toLocalTime().isBefore(MARKET_CLOSE);

        int sameDayIdx = -1;
        int lastBeforeIdx = -1;
        for (int i = 0; i < ascendingBars.size(); i++) {
            LocalDate d = ascendingBars.get(i).date();
            if (d.equals(pubDate)) {
                sameDayIdx = i;
                break;
            }
            if (d.isBefore(pubDate)) {
                lastBeforeIdx = i;
            } else {
                break;
            }
        }

        int baseIdx;
        if (sameDayIdx >= 0 && beforeClose) {
            // 交易日盘前或盘中发布：基准取前一交易日收盘价，T+1 为发布日当天收盘反应
            baseIdx = sameDayIdx - 1;
        } else if (sameDayIdx >= 0) {
            // 交易日 15:00 收盘后发布：基准取发布日收盘价，T+1 为次一交易日收盘
            baseIdx = sameDayIdx;
        } else {
            // 休市日/周末发布：基准取发布日之前最近一个交易日收盘价，T+1 为节后首个交易日
            baseIdx = lastBeforeIdx;
        }

        if (baseIdx < 0 || baseIdx >= ascendingBars.size()) {
            return new ReturnPair(null, null);
        }
        BigDecimal baseClose = ascendingBars.get(baseIdx).close();
        if (baseClose == null || baseClose.compareTo(BigDecimal.ZERO) <= 0) {
            return new ReturnPair(null, null);
        }

        BigDecimal t1 = pctAt(baseClose, ascendingBars, baseIdx + 1);
        BigDecimal t3 = pctAt(baseClose, ascendingBars, baseIdx + 3);
        return new ReturnPair(t1, t3);
    }

    private static BigDecimal pctAt(BigDecimal baseClose, List<ClosePoint> bars, int idx) {
        if (idx < 0 || idx >= bars.size()) return null;
        BigDecimal target = bars.get(idx).close();
        if (target == null || target.compareTo(BigDecimal.ZERO) <= 0) return null;
        return target.subtract(baseClose)
                .multiply(BigDecimal.valueOf(100))
                .divide(baseClose, 2, RoundingMode.HALF_UP);
    }

    static String resolveTrackTargetCode(StoredNewsRow row) {
        if (row == null || row.news() == null) return null;
        String lead = row.news().leadEtfCode();
        if (lead != null && lead.trim().matches("\\d{6}")) {
            return lead.trim();
        }
        if (row.news().stockCodes() != null) {
            for (String sc : row.news().stockCodes()) {
                if (sc != null && sc.trim().matches("\\d{6}")) {
                    return sc.trim();
                }
            }
        }
        return null;
    }

    private static boolean isEtfCode(String code) {
        return code != null && (code.startsWith("51") || code.startsWith("56") || code.startsWith("58") || code.startsWith("159"));
    }

    private List<ClosePoint> loadLocalCloseSeries(String code, LocalDate from, LocalDate to) {
        // 1. 优先读取本地数仓 md_price_daily（同源前复权，自动区分 ETF 与 A 股个股）
        if (warehouseRepository != null) {
            try {
                String market = InstrumentCode.guessMarket(code);
                InstrumentCode inst = isEtfCode(code)
                        ? InstrumentCode.etf(code, market)
                        : InstrumentCode.stock(code, market);
                List<WarehouseRows.PriceBar> bars = warehouseRepository.pricesBetween(
                        inst.key(), EtfPriceHistoryService.QFQ, from, to);
                if (bars != null && bars.size() >= 2) {
                    return bars.stream()
                            .filter(b -> b.closePrice() != null && b.closePrice().compareTo(BigDecimal.ZERO) > 0)
                            .sorted(Comparator.comparing(WarehouseRows.PriceBar::tradeDate))
                            .map(b -> new ClosePoint(b.tradeDate(), b.closePrice()))
                            .toList();
                }
            } catch (Exception e) {
                log.debug("数仓读取 {} 日线跳过：{}", code, e.getMessage());
            }
        }

        // 2. ETF 回退读取 etf_price_history（经同源选择器防混源）
        if (isEtfCode(code) && etfPriceHistoryService != null) {
            try {
                List<EtfPriceHistory> rows = etfPriceHistoryService.latest(code, 60, EtfPriceHistoryService.QFQ);
                if (rows != null && !rows.isEmpty()) {
                    List<EtfPriceSeriesSelector.Point> pts = rows.stream()
                            .map(r -> new EtfPriceSeriesSelector.Point(
                                    r.getTradeDate(), r.getClose(), r.getSource(), r.getAdjustmentType()))
                            .toList();
                    List<EtfPriceSeriesSelector.Point> chosen = EtfPriceSeriesSelector.selectPoints(pts, 60);
                    if (chosen != null && chosen.size() >= 2) {
                        return chosen.stream()
                                .filter(p -> p.close() != null && p.close().compareTo(BigDecimal.ZERO) > 0)
                                .sorted(Comparator.comparing(EtfPriceSeriesSelector.Point::date))
                                .map(p -> new ClosePoint(p.date(), p.close()))
                                .toList();
                    }
                }
            } catch (Exception e) {
                log.debug("etf_price_history 读取 {} 日线跳过：{}", code, e.getMessage());
            }
        }
        return List.of();
    }
}

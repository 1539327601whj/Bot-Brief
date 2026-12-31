package com.ai.daily.screener;

import com.ai.daily.screener.MarketPulseDTO.EtfPulseCard;
import com.ai.daily.screener.MarketPulseDTO.EtfTrackBreakdown;
import com.ai.daily.screener.MarketPulseDTO.HorizonPerformanceCell;
import com.ai.daily.screener.MarketPulseDTO.JournalAuditView;
import com.ai.daily.screener.MarketPulseDTO.PulseNewsItem;
import com.ai.daily.screener.MarketPulseDTO.SectorTrackBreakdown;
import com.ai.daily.screener.MarketPulseDTO.SignalBucketStats;
import com.ai.daily.screener.MarketPulseDTO.SignalHorizonRow;
import com.ai.daily.screener.MarketPulseDTO.SignalJournalEntryView;
import com.ai.daily.screener.MarketPulseDTO.SignalTrackRecordView;
import com.ai.daily.screener.MarketPulseDTO.SignalTrackingDashboardView;
import com.ai.daily.screener.MarketPulseDTO.ValuationQuadrantView;
import com.ai.daily.screener.MarketPulseDTO.ValuationZoneBreakdown;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 功能 6：「消息面准不准」多周期历史验证账本服务（ADR-018 / V34）。
 *
 * <p>职责：
 * <ol>
 *   <li>每日收盘定稿归档时，将每只 ETF 的消息面三态倾向（利好 / 利空 / 震荡等待）、当日价、头号新闻、
 *       信号日估值/位置区间与所属行业板块幂等写入 {@code market_pulse_signal_journal}；</li>
 *   <li>结合同源前复权日线序列自动对齐并回填历史未结算信号的短线（T+1/T+3/T+5）、中短波段（T+10/T+20）
 *       与中线趋势（T+60）真实累计涨跌幅，以及相对沪深300ETF（{@code 510300}）的超额收益（Alpha）；</li>
 *   <li>输出纯客观多周期统计、按信号日估值区间对照（低估/适中/高估）与按行业板块/ETF 命中率看板，
 *       严格隔离门禁前旧记录并如实标注小样本状态，不夸大胜率。</li>
 * </ol>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MarketPulseJournalService {

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100L);
    private static final BigDecimal ZERO_SCALED = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);

    /** 相对超额收益（Alpha）统一基准：沪深300ETF（同源前复权收盘价）。 */
    public static final String BENCHMARK_ETF_CODE = "510300";
    public static final String BENCHMARK_ETF_NAME = "沪深300ETF";

    /** 本轮正式归档防污染门禁上线日：仅从此日起产生的定稿记录计入干净回测样本，历史旧行只读保留不删改、不混算胜率。 */
    public static final LocalDate CLEAN_JOURNAL_CUTOFF_DATE = LocalDate.of(2026, 12, 29);
    public static final String CURRENT_RULE_VERSION = "pulse-v2-2026-12-29";
    public static final int MIN_RELIABLE_CLEAN_SAMPLES = 20;
    public static final int TARGET_OBSERVATION_DAYS = 30;
    public static final String METHODOLOGY_BASIS = "SIGNAL_CLOSE_TO_FUTURE_CLOSE";
    public static final String METHODOLOGY_NOTE =
            "收盘信号口径：以信号日收盘价为基准计算次日起 T+1/T+3/T+5（短线）、T+10/T+20（波段）、T+60（中线）真实累计涨跌"
                    + "与相对沪深300ETF（510300）超额收益（与资讯雷达盘中昨收基准即时反应独立分列，不混算）。";
    public static final String DASHBOARD_DISCLAIMER =
            "免责声明：本看板基于每日收盘定稿的客观历史信号与同源前复权日线统计事后走势，仅用于检验分析口径有效性与复盘纠偏，"
                    + "历史表现不代表未来走势，不构成任何证券投资意见。";

    private static final int[] HORIZON_DAYS = {1, 3, 5, 10, 20, 60};
    private static final List<String> VALUATION_ZONE_ORDER = List.of("LOW", "MID", "HIGH", "UNKNOWN");
    private static final int MAX_RECENT_ENTRIES = 300;

    private static final String SELECT_COLUMNS = """
            id, signal_date, etf_code, etf_name, signal_type, sentiment_score, base_price,
            lead_news_title, lead_news_tier,
            valuation_zone, valuation_basis, valuation_percentile, sector_name,
            t1_return_pct, t3_return_pct, t5_return_pct, t10_return_pct, t20_return_pct, t60_return_pct,
            t1_excess_pct, t3_excess_pct, t5_excess_pct, t10_excess_pct, t20_excess_pct, t60_excess_pct
            """;

    private static final Map<String, String> DEFAULT_ETF_CATEGORY_BY_CODE = buildDefaultCategoryMap();

    private static Map<String, String> buildDefaultCategoryMap() {
        Map<String, String> m = new HashMap<>();
        for (MarketPulseRuleEngine.EtfSpec spec : MarketPulseRuleEngine.DEFAULT_ETFS) {
            m.put(spec.code(), spec.categoryLabel());
        }
        return Map.copyOf(m);
    }

    private final JdbcTemplate jdbcTemplate;

    public record JournalRow(
            Long id,
            LocalDate signalDate,
            String etfCode,
            String etfName,
            String signalType,
            int sentimentScore,
            BigDecimal basePrice,
            String leadNewsTitle,
            String leadNewsTier,
            String valuationZone,
            String valuationBasis,
            BigDecimal valuationPercentile,
            String sectorName,
            BigDecimal t1ReturnPct,
            BigDecimal t3ReturnPct,
            BigDecimal t5ReturnPct,
            BigDecimal t10ReturnPct,
            BigDecimal t20ReturnPct,
            BigDecimal t60ReturnPct,
            BigDecimal t1ExcessPct,
            BigDecimal t3ExcessPct,
            BigDecimal t5ExcessPct,
            BigDecimal t10ExcessPct,
            BigDecimal t20ExcessPct,
            BigDecimal t60ExcessPct
    ) {
        /** 兼容既有 8 参构造器（历史单测零修改）。 */
        public JournalRow(
                Long id,
                LocalDate signalDate,
                String etfCode,
                String signalType,
                BigDecimal basePrice,
                BigDecimal t1ReturnPct,
                BigDecimal t3ReturnPct,
                BigDecimal t5ReturnPct) {
            this(id, signalDate, etfCode, etfCode, signalType, 0, basePrice,
                    null, null, null, null, null, null,
                    t1ReturnPct, t3ReturnPct, t5ReturnPct, null, null, null,
                    null, null, null, null, null, null);
        }

        BigDecimal returnForHorizon(int days) {
            return switch (days) {
                case 1 -> t1ReturnPct;
                case 3 -> t3ReturnPct;
                case 5 -> t5ReturnPct;
                case 10 -> t10ReturnPct;
                case 20 -> t20ReturnPct;
                case 60 -> t60ReturnPct;
                default -> null;
            };
        }

        BigDecimal excessForHorizon(int days) {
            return switch (days) {
                case 1 -> t1ExcessPct;
                case 3 -> t3ExcessPct;
                case 5 -> t5ExcessPct;
                case 10 -> t10ExcessPct;
                case 20 -> t20ExcessPct;
                case 60 -> t60ExcessPct;
                default -> null;
            };
        }
    }

    /**
     * 幂等写入交易日 ETF 信号账本（仅写一次，禁止后续刷新或重复触发覆盖已定稿信号）。
     */
    public void recordDailySignals(LocalDate marketDate, List<EtfPulseCard> cards) {
        recordSignalsIfAbsent(marketDate, cards);
    }

    /**
     * 写一次（INSERT IGNORE）记录交易日收盘 ETF 信号，同时快照信号当日估值区间与所属行业板块，
     * 严格校验交易日且绝不覆盖已存在记录。
     *
     * @return 本次实际新写入的信号条数
     */
    public int recordSignalsIfAbsent(LocalDate marketDate, List<EtfPulseCard> cards) {
        if (jdbcTemplate == null || marketDate == null || cards == null || cards.isEmpty()) return 0;
        if (!ChinaTradingCalendar.isTradingDay(marketDate)) {
            log.debug("拦截非交易日 {} 写入 ETF 消息面回测账本", marketDate);
            return 0;
        }
        int inserted = 0;
        try {
            for (EtfPulseCard card : cards) {
                if (card == null || card.code() == null || card.code().isBlank()) continue;
                if (card.price() == null || card.price().signum() <= 0) continue;
                PulseNewsItem lead = card.news() == null || card.news().isEmpty() ? null : card.news().get(0);
                String leadTitle = lead == null ? null : MarketPulseRuleEngine.truncateText(lead.title(), 480);
                String leadTier = lead == null ? null : lead.tier();
                ValuationMeta valMeta = extractValuationMeta(card.quadrant());
                String sectorName = resolveSectorName(card.code(), null, card.categoryLabel());

                int affected = jdbcTemplate.update("""
                                INSERT IGNORE INTO market_pulse_signal_journal
                                    (signal_date, etf_code, etf_name, signal_type, sentiment_score,
                                     base_price, lead_news_title, lead_news_tier,
                                     valuation_zone, valuation_basis, valuation_percentile, sector_name)
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                                """,
                        Date.valueOf(marketDate),
                        card.code(),
                        card.name() == null ? card.code() : card.name(),
                        card.signal(),
                        card.sentimentScore(),
                        card.price(),
                        leadTitle,
                        leadTier,
                        valMeta.zone(),
                        valMeta.basis(),
                        valMeta.percentile(),
                        sectorName
                );
                if (affected > 0) inserted++;
            }
        } catch (Exception e) {
            log.warn("写入 ETF 消息面历史回测账本失败（不影响主流程）：{}", e.getMessage());
        }
        return inserted;
    }

    /** 检查指定交易日是否已有已落库的官方信号记录。 */
    public boolean hasJournalForDate(LocalDate marketDate) {
        if (jdbcTemplate == null || marketDate == null) return false;
        try {
            Integer cnt = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM market_pulse_signal_journal WHERE signal_date = ?",
                    Integer.class,
                    Date.valueOf(marketDate));
            return cnt != null && cnt > 0;
        } catch (Exception e) {
            log.debug("检查历史回测账本日期跳过 {}：{}", marketDate, e.getMessage());
            return false;
        }
    }

    /** 查询账本中已记录的全部不重复 ETF 代码（供复盘看板按需加载同源日线）。 */
    public List<String> listTrackedEtfCodes() {
        if (jdbcTemplate == null) return List.of();
        try {
            return jdbcTemplate.queryForList(
                    "SELECT DISTINCT etf_code FROM market_pulse_signal_journal ORDER BY etf_code ASC",
                    String.class);
        } catch (Exception e) {
            log.debug("查询回测账本 ETF 代码列表跳过：{}", e.getMessage());
            return List.of();
        }
    }

    /**
     * 用每只 ETF 的同源前复权日线序列回填未结算的 T+1/T+3/T+5/T+10/T+20/T+60 涨跌幅与相对沪深300超额收益，
     * 并返回各 ETF 的统计账本。
     */
    public Map<String, SignalTrackRecordView> settleAndSummarize(
            List<String> etfCodes,
            Map<String, List<PricePositionCalculator.Bar>> seriesByEtfCode) {
        return settleAndSummarize(etfCodes, seriesByEtfCode, true);
    }

    public Map<String, SignalTrackRecordView> settleAndSummarize(
            List<String> etfCodes,
            Map<String, List<PricePositionCalculator.Bar>> seriesByEtfCode,
            boolean persistSettlements) {
        if (etfCodes == null || etfCodes.isEmpty()) return Map.of();
        if (jdbcTemplate == null) {
            return emptySummaries(etfCodes, "历史回测账本待数据库连接后自动累积");
        }
        try {
            List<String> distinct = etfCodes.stream()
                    .filter(c -> c != null && !c.isBlank())
                    .distinct()
                    .toList();
            if (distinct.isEmpty()) return Map.of();

            String placeholders = String.join(",", Collections.nCopies(distinct.size(), "?"));
            List<JournalRow> rows = jdbcTemplate.query(
                    "SELECT " + SELECT_COLUMNS
                            + " FROM market_pulse_signal_journal "
                            + "WHERE etf_code IN (" + placeholders + ") "
                            + "ORDER BY signal_date DESC LIMIT 2500",
                    (rs, rowNum) -> mapJournalRow(rs),
                    distinct.toArray()
            );

            List<PricePositionCalculator.Bar> benchmarkBars = seriesByEtfCode == null
                    ? List.of() : seriesByEtfCode.getOrDefault(BENCHMARK_ETF_CODE, List.of());

            Map<String, List<JournalRow>> byCode = new LinkedHashMap<>();
            for (JournalRow r : rows) {
                List<PricePositionCalculator.Bar> bars = seriesByEtfCode == null
                        ? List.of() : seriesByEtfCode.getOrDefault(r.etfCode(), List.of());
                JournalRow settled = trySettleRow(r, bars, benchmarkBars);
                if (persistSettlements && settled != r) {
                    persistSettlement(settled);
                }
                byCode.computeIfAbsent(settled.etfCode(), k -> new ArrayList<>()).add(settled);
            }

            Map<String, SignalTrackRecordView> out = new LinkedHashMap<>();
            for (String code : distinct) {
                out.put(code, summarizeWithCutoff(byCode.getOrDefault(code, List.of()), CLEAN_JOURNAL_CUTOFF_DATE));
            }
            return out;
        } catch (Exception e) {
            log.debug("读取或回填消息面历史账本跳过：{}", e.getMessage());
            return emptySummaries(etfCodes, "历史回测样本累积中（随每日收盘归档自动更新 T+1~T+60 表现）");
        }
    }

    /**
     * 读取全库历史信号账本、补齐最新到期周期（T+1/3/5/10/20/60 绝对与相对沪深300超额）并生成多维度复盘看板。
     */
    public SignalTrackingDashboardView loadTrackingDashboard(
            Map<String, List<PricePositionCalculator.Bar>> closedSeries,
            boolean includeLegacy,
            boolean persistSettlements) {
        if (jdbcTemplate == null) {
            return buildTrackingDashboard(List.of(), CLEAN_JOURNAL_CUTOFF_DATE, includeLegacy);
        }
        try {
            List<JournalRow> rows = jdbcTemplate.query(
                    "SELECT " + SELECT_COLUMNS
                            + " FROM market_pulse_signal_journal "
                            + "ORDER BY signal_date DESC, etf_code ASC LIMIT 3000",
                    (rs, rowNum) -> mapJournalRow(rs)
            );
            List<PricePositionCalculator.Bar> benchmarkBars = closedSeries == null
                    ? List.of() : closedSeries.getOrDefault(BENCHMARK_ETF_CODE, List.of());

            List<JournalRow> settledRows = new ArrayList<>(rows.size());
            for (JournalRow r : rows) {
                List<PricePositionCalculator.Bar> bars = closedSeries == null
                        ? List.of() : closedSeries.getOrDefault(r.etfCode(), List.of());
                JournalRow settled = trySettleRow(r, bars, benchmarkBars);
                if (persistSettlements && settled != r) {
                    persistSettlement(settled);
                }
                settledRows.add(settled);
            }
            return buildTrackingDashboard(settledRows, CLEAN_JOURNAL_CUTOFF_DATE, includeLegacy);
        } catch (Exception e) {
            log.warn("构建多周期信号验证复盘看板失败，返回空视图：{}", e.getMessage());
            return buildTrackingDashboard(List.of(), CLEAN_JOURNAL_CUTOFF_DATE, includeLegacy);
        }
    }

    private static JournalRow mapJournalRow(ResultSet rs) throws SQLException {
        Date sd = rs.getDate("signal_date");
        return new JournalRow(
                rs.getLong("id"),
                sd == null ? null : sd.toLocalDate(),
                rs.getString("etf_code"),
                rs.getString("etf_name"),
                rs.getString("signal_type"),
                rs.getInt("sentiment_score"),
                rs.getBigDecimal("base_price"),
                rs.getString("lead_news_title"),
                rs.getString("lead_news_tier"),
                rs.getString("valuation_zone"),
                rs.getString("valuation_basis"),
                rs.getBigDecimal("valuation_percentile"),
                rs.getString("sector_name"),
                rs.getBigDecimal("t1_return_pct"),
                rs.getBigDecimal("t3_return_pct"),
                rs.getBigDecimal("t5_return_pct"),
                rs.getBigDecimal("t10_return_pct"),
                rs.getBigDecimal("t20_return_pct"),
                rs.getBigDecimal("t60_return_pct"),
                rs.getBigDecimal("t1_excess_pct"),
                rs.getBigDecimal("t3_excess_pct"),
                rs.getBigDecimal("t5_excess_pct"),
                rs.getBigDecimal("t10_excess_pct"),
                rs.getBigDecimal("t20_excess_pct"),
                rs.getBigDecimal("t60_excess_pct")
        );
    }

    private void persistSettlement(JournalRow row) {
        try {
            jdbcTemplate.update("""
                            UPDATE market_pulse_signal_journal
                            SET t1_return_pct = COALESCE(?, t1_return_pct),
                                t3_return_pct = COALESCE(?, t3_return_pct),
                                t5_return_pct = COALESCE(?, t5_return_pct),
                                t10_return_pct = COALESCE(?, t10_return_pct),
                                t20_return_pct = COALESCE(?, t20_return_pct),
                                t60_return_pct = COALESCE(?, t60_return_pct),
                                t1_excess_pct = COALESCE(?, t1_excess_pct),
                                t3_excess_pct = COALESCE(?, t3_excess_pct),
                                t5_excess_pct = COALESCE(?, t5_excess_pct),
                                t10_excess_pct = COALESCE(?, t10_excess_pct),
                                t20_excess_pct = COALESCE(?, t20_excess_pct),
                                t60_excess_pct = COALESCE(?, t60_excess_pct)
                            WHERE id = ?
                            """,
                    row.t1ReturnPct(), row.t3ReturnPct(), row.t5ReturnPct(),
                    row.t10ReturnPct(), row.t20ReturnPct(), row.t60ReturnPct(),
                    row.t1ExcessPct(), row.t3ExcessPct(), row.t5ExcessPct(),
                    row.t10ExcessPct(), row.t20ExcessPct(), row.t60ExcessPct(),
                    row.id());
        } catch (Exception e) {
            log.debug("更新回测账本结算列失败 id={}：{}", row.id(), e.getMessage());
        }
    }

    /**
     * 纯函数（向后兼容 2 参入口）：仅结算绝对涨跌幅（T+1/3/5/10/20/60）。
     */
    static JournalRow trySettleRow(JournalRow row, List<PricePositionCalculator.Bar> bars) {
        return trySettleRow(row, bars, null);
    }

    /**
     * 纯函数：根据同源前复权日线序列与沪深300基准日线，为单条历史信号精确结算
     * T+1 / T+3 / T+5 / T+10 / T+20 / T+60 绝对累计涨跌幅及相对沪深300超额收益（Alpha）。
     *
     * <p>严格要求标的与基准的基准交易日、目标交易日均精确命中，杜绝缺行顺延或跨日错配；
     * 基准缺行时超额列严格留 {@code null}，绝不补 0。
     */
    static JournalRow trySettleRow(
            JournalRow row,
            List<PricePositionCalculator.Bar> bars,
            @Nullable List<PricePositionCalculator.Bar> benchmarkBars) {
        if (row == null || row.signalDate() == null || bars == null || bars.size() < 2) return row;

        boolean isBenchmarkSelf = BENCHMARK_ETF_CODE.equals(row.etfCode());
        boolean hasBenchBars = benchmarkBars != null && benchmarkBars.size() >= 2;
        if (allAbsSettled(row) && (allExcessSettled(row) || (!isBenchmarkSelf && !hasBenchBars))) {
            return row;
        }

        LocalDate expectedBaseDate = ChinaTradingCalendar.isTradingDay(row.signalDate())
                ? row.signalDate()
                : ChinaTradingCalendar.nextOrSameTradingDay(row.signalDate());

        int baseIdx = findExactDateIndex(bars, expectedBaseDate);
        if (baseIdx < 0) return row;
        BigDecimal baseClose = bars.get(baseIdx).close();
        if (baseClose == null || baseClose.signum() <= 0) return row;

        int benchBaseIdx = (!isBenchmarkSelf && hasBenchBars)
                ? findExactDateIndex(benchmarkBars, expectedBaseDate) : -1;
        BigDecimal benchBaseClose = benchBaseIdx >= 0 ? benchmarkBars.get(benchBaseIdx).close() : null;
        if (benchBaseClose != null && benchBaseClose.signum() <= 0) {
            benchBaseIdx = -1;
            benchBaseClose = null;
        }

        BigDecimal[] abs = new BigDecimal[HORIZON_DAYS.length];
        BigDecimal[] exc = new BigDecimal[HORIZON_DAYS.length];
        boolean changed = false;

        for (int i = 0; i < HORIZON_DAYS.length; i++) {
            int offset = HORIZON_DAYS[i];
            BigDecimal prevAbs = row.returnForHorizon(offset);
            BigDecimal nextAbs = prevAbs != null ? prevAbs
                    : forwardReturn(bars, expectedBaseDate, baseIdx, offset, baseClose);
            abs[i] = nextAbs;
            if (!Objects.equals(prevAbs, nextAbs)) changed = true;

            BigDecimal prevExc = row.excessForHorizon(offset);
            BigDecimal nextExc = prevExc;
            if (nextExc == null && nextAbs != null) {
                if (isBenchmarkSelf) {
                    nextExc = ZERO_SCALED;
                } else if (benchBaseIdx >= 0 && benchBaseClose != null) {
                    BigDecimal benchRet = forwardReturn(
                            benchmarkBars, expectedBaseDate, benchBaseIdx, offset, benchBaseClose);
                    if (benchRet != null) {
                        nextExc = nextAbs.subtract(benchRet).setScale(2, RoundingMode.HALF_UP);
                    }
                }
            }
            exc[i] = nextExc;
            if (!Objects.equals(prevExc, nextExc)) changed = true;
        }

        if (!changed) return row;
        return new JournalRow(
                row.id(), row.signalDate(), row.etfCode(), row.etfName(), row.signalType(),
                row.sentimentScore(), row.basePrice(), row.leadNewsTitle(), row.leadNewsTier(),
                row.valuationZone(), row.valuationBasis(), row.valuationPercentile(), row.sectorName(),
                abs[0], abs[1], abs[2], abs[3], abs[4], abs[5],
                exc[0], exc[1], exc[2], exc[3], exc[4], exc[5]
        );
    }

    private static boolean allAbsSettled(JournalRow r) {
        return r.t1ReturnPct() != null && r.t3ReturnPct() != null && r.t5ReturnPct() != null
                && r.t10ReturnPct() != null && r.t20ReturnPct() != null && r.t60ReturnPct() != null;
    }

    private static boolean allExcessSettled(JournalRow r) {
        return r.t1ExcessPct() != null && r.t3ExcessPct() != null && r.t5ExcessPct() != null
                && r.t10ExcessPct() != null && r.t20ExcessPct() != null && r.t60ExcessPct() != null;
    }

    private static int findExactDateIndex(List<PricePositionCalculator.Bar> bars, LocalDate expectedDate) {
        for (int i = 0; i < bars.size(); i++) {
            LocalDate d = bars.get(i).date();
            if (d == null) continue;
            if (d.equals(expectedDate)) {
                return i;
            }
            if (d.isAfter(expectedDate)) {
                // 基准交易日缺失：严禁顺延到下一交易日导致 T+N 错位
                return -1;
            }
        }
        return -1;
    }

    private static BigDecimal forwardReturn(
            List<PricePositionCalculator.Bar> bars,
            LocalDate baseDate,
            int baseIdx,
            int tradingDayOffset,
            BigDecimal baseClose) {
        LocalDate expectedTargetDate = addTradingDays(baseDate, tradingDayOffset);
        for (int i = baseIdx + 1; i < bars.size(); i++) {
            LocalDate d = bars.get(i).date();
            if (d == null) continue;
            if (d.equals(expectedTargetDate)) {
                BigDecimal targetClose = bars.get(i).close();
                if (targetClose == null || targetClose.signum() <= 0) return null;
                return targetClose.subtract(baseClose)
                        .multiply(HUNDRED)
                        .divide(baseClose, 2, RoundingMode.HALF_UP);
            }
            if (d.isAfter(expectedTargetDate)) {
                return null;
            }
        }
        return null;
    }

    static LocalDate addTradingDays(LocalDate baseDate, int offset) {
        LocalDate cur = baseDate;
        int remaining = offset;
        int guard = 0;
        int maxGuard = Math.max(40, offset * 3 + 30);
        while (remaining > 0 && guard < maxGuard) {
            cur = cur.plusDays(1);
            guard++;
            if (ChinaTradingCalendar.isTradingDay(cur)) {
                remaining--;
            }
        }
        return cur;
    }

    /**
     * 纯函数：汇总传入行的利好/利空 T+1~T+60 表现分布（兼容全量统计测试，同时透出干净样本门槛与口径标识）。
     */
    public static SignalTrackRecordView summarizeRows(List<JournalRow> rows) {
        return summarizeInternal(rows, null);
    }

    /**
     * 纯函数（生产默认）：严格按 {@code cleanCutoff} 切分干净定稿样本与历史旧行，
     * 绝不将门禁上线前的历史存量混入胜率统计；样本不足 {@value #MIN_RELIABLE_CLEAN_SAMPLES} 时标记 {@code statsReliable=false}。
     */
    public static SignalTrackRecordView summarizeWithCutoff(List<JournalRow> rows, LocalDate cleanCutoff) {
        return summarizeInternal(rows, cleanCutoff);
    }

    private static SignalTrackRecordView summarizeInternal(List<JournalRow> rows, LocalDate enforceCutoff) {
        List<JournalRow> safeRows = rows == null ? List.of() : rows;
        LocalDate effectiveCutoff = enforceCutoff != null ? enforceCutoff : CLEAN_JOURNAL_CUTOFF_DATE;

        List<JournalRow> cleanRows = new ArrayList<>();
        int legacyCount = 0;
        for (JournalRow r : safeRows) {
            if (r == null) continue;
            if (r.signalDate() != null && !r.signalDate().isBefore(effectiveCutoff)) {
                cleanRows.add(r);
            } else {
                legacyCount++;
            }
        }

        List<JournalRow> statRows = enforceCutoff != null ? cleanRows : safeRows;
        SignalBucketStats bull = bucketStats(MarketPulseDTO.SIGNAL_BULLISH, statRows);
        SignalBucketStats bear = bucketStats(MarketPulseDTO.SIGNAL_BEARISH, statRows);

        int cleanSettledT1 = 0;
        for (JournalRow r : cleanRows) {
            if (r.t1ReturnPct() != null
                    && (MarketPulseDTO.SIGNAL_BULLISH.equals(r.signalType())
                    || MarketPulseDTO.SIGNAL_BEARISH.equals(r.signalType()))) {
                cleanSettledT1++;
            }
        }
        boolean reliable = cleanSettledT1 >= MIN_RELIABLE_CLEAN_SAMPLES;

        int settledAny = bull.settledT1Count() + bear.settledT1Count();
        String note;
        if (enforceCutoff != null) {
            if (cleanRows.isEmpty()) {
                note = "干净样本积累中（0/" + MIN_RELIABLE_CLEAN_SAMPLES + "，自 " + effectiveCutoff
                        + " 收盘定稿门禁起计；暂不输出胜率结论"
                        + (legacyCount > 0 ? "，另有 " + legacyCount + " 条门禁前旧记录已隔离保留不混算" : "") + "）";
            } else if (!reliable) {
                note = "干净样本积累中（已结算 " + cleanSettledT1 + "/" + MIN_RELIABLE_CLEAN_SAMPLES + "，自 "
                        + effectiveCutoff + " 起共 " + cleanRows.size() + " 期；达标后解锁统计结论"
                        + (legacyCount > 0 ? "，已隔离 " + legacyCount + " 条门禁前旧记录" : "") + "）";
            } else {
                note = "基于自 " + effectiveCutoff + " 起已定稿的 " + cleanRows.size()
                        + " 期干净收盘信号（已结算 T+1 共 " + cleanSettledT1 + " 期；历史统计不代表未来表现）";
            }
        } else if (safeRows.isEmpty()) {
            note = "尚未累积历史信号记录，每日收盘归档后自动记账并追踪 T+1~T+60 表现";
        } else if (settledAny == 0) {
            note = "已记录 " + safeRows.size() + " 期信号，待后续交易日收盘后自动回填 T+1~T+60 真实反应";
        } else {
            note = "已跟踪 " + safeRows.size() + " 个交易日信号样本（历史统计仅供核对板块钝化/敏感度，不代表未来表现）";
        }

        return new SignalTrackRecordView(
                enforceCutoff != null ? cleanRows.size() : safeRows.size(),
                bull,
                bear,
                note,
                CURRENT_RULE_VERSION,
                effectiveCutoff.toString(),
                cleanRows.size(),
                cleanSettledT1,
                MIN_RELIABLE_CLEAN_SAMPLES,
                reliable,
                METHODOLOGY_BASIS,
                METHODOLOGY_NOTE,
                legacyCount
        );
    }

    /**
     * 纯函数：构建「多周期信号验证复盘看板」（短线 T+1/3/5 · 波段 T+10/20 · 中线 T+60 + 沪深300超额 + 估值区间拆解 + 行业板块/ETF 排行）。
     */
    public static SignalTrackingDashboardView buildTrackingDashboard(
            List<JournalRow> rows,
            LocalDate cleanCutoff,
            boolean includeLegacy) {
        List<JournalRow> safe = rows == null ? List.of() : rows;
        LocalDate effectiveCutoff = cleanCutoff == null ? CLEAN_JOURNAL_CUTOFF_DATE : cleanCutoff;

        List<JournalRow> cleanRows = new ArrayList<>();
        Set<LocalDate> cleanDays = new HashSet<>();
        int legacyCount = 0;

        for (JournalRow r : safe) {
            if (r == null || r.signalDate() == null) continue;
            if (!r.signalDate().isBefore(effectiveCutoff)) {
                cleanRows.add(r);
                cleanDays.add(r.signalDate());
            } else {
                legacyCount++;
            }
        }

        List<JournalRow> scopeRows = includeLegacy
                ? safe.stream().filter(r -> r != null && r.signalDate() != null).toList()
                : cleanRows;

        Map<String, Integer> settledCountsByHorizon = new LinkedHashMap<>();
        for (int days : HORIZON_DAYS) {
            int cnt = 0;
            for (JournalRow r : scopeRows) {
                if ((MarketPulseDTO.SIGNAL_BULLISH.equals(r.signalType())
                        || MarketPulseDTO.SIGNAL_BEARISH.equals(r.signalType()))
                        && r.returnForHorizon(days) != null) {
                    cnt++;
                }
            }
            settledCountsByHorizon.put("T+" + days, cnt);
        }

        SignalHorizonRow overallBull = buildSignalHorizonRow(MarketPulseDTO.SIGNAL_BULLISH, scopeRows);
        SignalHorizonRow overallBear = buildSignalHorizonRow(MarketPulseDTO.SIGNAL_BEARISH, scopeRows);

        // 按信号发出当日估值/位置区间拆解（低估 vs 适中 vs 高估 vs 未记录）
        Map<String, List<JournalRow>> byZone = new LinkedHashMap<>();
        for (String z : VALUATION_ZONE_ORDER) {
            byZone.put(z, new ArrayList<>());
        }
        for (JournalRow r : scopeRows) {
            String z = normalizeValuationZone(r.valuationZone());
            byZone.computeIfAbsent(z, k -> new ArrayList<>()).add(r);
        }
        List<ValuationZoneBreakdown> valuationBreakdowns = new ArrayList<>();
        for (String z : VALUATION_ZONE_ORDER) {
            List<JournalRow> zRows = byZone.getOrDefault(z, List.of());
            if ("UNKNOWN".equals(z) && zRows.isEmpty()) continue;
            valuationBreakdowns.add(new ValuationZoneBreakdown(
                    z,
                    valuationZoneLabel(z),
                    zRows.size(),
                    buildSignalHorizonRow(MarketPulseDTO.SIGNAL_BULLISH, zRows),
                    buildSignalHorizonRow(MarketPulseDTO.SIGNAL_BEARISH, zRows)
            ));
        }

        // 按行业/板块归组汇总
        Map<String, List<JournalRow>> bySector = new LinkedHashMap<>();
        Map<String, Set<String>> sectorEtfs = new HashMap<>();
        for (JournalRow r : scopeRows) {
            String sector = resolveSectorName(r.etfCode(), r.sectorName(), null);
            bySector.computeIfAbsent(sector, k -> new ArrayList<>()).add(r);
            if (r.etfCode() != null) {
                sectorEtfs.computeIfAbsent(sector, k -> new HashSet<>()).add(r.etfCode());
            }
        }
        List<SectorTrackBreakdown> sectorBreakdowns = new ArrayList<>();
        for (Map.Entry<String, List<JournalRow>> entry : bySector.entrySet()) {
            String sec = entry.getKey();
            List<JournalRow> sRows = entry.getValue();
            int directional = countDirectional(sRows);
            sectorBreakdowns.add(new SectorTrackBreakdown(
                    sec,
                    sectorEtfs.getOrDefault(sec, Set.of()).size(),
                    directional,
                    buildSignalHorizonRow(MarketPulseDTO.SIGNAL_BULLISH, sRows),
                    buildSignalHorizonRow(MarketPulseDTO.SIGNAL_BEARISH, sRows)
            ));
        }
        sectorBreakdowns.sort(Comparator
                .comparingInt(SectorTrackBreakdown::totalSignals).reversed()
                .thenComparing(SectorTrackBreakdown::sectorName));

        // 按单只 ETF 汇总
        Map<String, List<JournalRow>> byEtf = new LinkedHashMap<>();
        for (JournalRow r : scopeRows) {
            if (r.etfCode() == null || r.etfCode().isBlank()) continue;
            byEtf.computeIfAbsent(r.etfCode(), k -> new ArrayList<>()).add(r);
        }
        List<EtfTrackBreakdown> etfBreakdowns = new ArrayList<>();
        for (Map.Entry<String, List<JournalRow>> entry : byEtf.entrySet()) {
            String code = entry.getKey();
            List<JournalRow> eRows = entry.getValue();
            JournalRow sample = eRows.get(0);
            String name = (sample.etfName() != null && !sample.etfName().isBlank()) ? sample.etfName() : code;
            String sector = resolveSectorName(code, sample.sectorName(), null);
            etfBreakdowns.add(new EtfTrackBreakdown(
                    code,
                    name,
                    sector,
                    countDirectional(eRows),
                    buildSignalHorizonRow(MarketPulseDTO.SIGNAL_BULLISH, eRows),
                    buildSignalHorizonRow(MarketPulseDTO.SIGNAL_BEARISH, eRows)
            ));
        }
        etfBreakdowns.sort(Comparator
                .comparingInt(EtfTrackBreakdown::totalSignals).reversed()
                .thenComparing(EtfTrackBreakdown::etfCode));

        // 最近逐笔信号明细（按信号日倒序，最多 300 条）
        List<JournalRow> sortedDesc = new ArrayList<>(scopeRows);
        sortedDesc.sort(Comparator
                .comparing(JournalRow::signalDate, Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(JournalRow::etfCode, Comparator.nullsLast(String::compareTo)));

        List<SignalJournalEntryView> recentEntries = new ArrayList<>(Math.min(MAX_RECENT_ENTRIES, sortedDesc.size()));
        for (int i = 0; i < sortedDesc.size() && i < MAX_RECENT_ENTRIES; i++) {
            JournalRow r = sortedDesc.get(i);
            String sector = resolveSectorName(r.etfCode(), r.sectorName(), null);
            String zone = normalizeValuationZone(r.valuationZone());
            String basis = (r.valuationBasis() == null || r.valuationBasis().isBlank())
                    ? MarketPulseDTO.METRIC_BASIS_NONE : r.valuationBasis();
            boolean isLegacy = r.signalDate().isBefore(effectiveCutoff);
            recentEntries.add(new SignalJournalEntryView(
                    r.id(),
                    r.signalDate().toString(),
                    r.etfCode(),
                    (r.etfName() != null && !r.etfName().isBlank()) ? r.etfName() : r.etfCode(),
                    sector,
                    r.signalType(),
                    signalTypeLabel(r.signalType()),
                    r.sentimentScore(),
                    r.basePrice(),
                    zone,
                    basis,
                    r.valuationPercentile(),
                    r.leadNewsTitle(),
                    r.leadNewsTier(),
                    isLegacy,
                    r.t1ReturnPct(), r.t3ReturnPct(), r.t5ReturnPct(),
                    r.t10ReturnPct(), r.t20ReturnPct(), r.t60ReturnPct(),
                    r.t1ExcessPct(), r.t3ExcessPct(), r.t5ExcessPct(),
                    r.t10ExcessPct(), r.t20ExcessPct(), r.t60ExcessPct()
            ));
        }

        return new SignalTrackingDashboardView(
                CURRENT_RULE_VERSION,
                effectiveCutoff.toString(),
                MIN_RELIABLE_CLEAN_SAMPLES,
                TARGET_OBSERVATION_DAYS,
                BENCHMARK_ETF_CODE,
                BENCHMARK_ETF_NAME,
                METHODOLOGY_NOTE,
                includeLegacy,
                scopeRows.size(),
                cleanRows.size(),
                cleanDays.size(),
                legacyCount,
                Collections.unmodifiableMap(settledCountsByHorizon),
                overallBull,
                overallBear,
                List.copyOf(valuationBreakdowns),
                List.copyOf(sectorBreakdowns),
                List.copyOf(etfBreakdowns),
                List.copyOf(recentEntries),
                DASHBOARD_DISCLAIMER
        );
    }

    private static SignalHorizonRow buildSignalHorizonRow(String signalType, List<JournalRow> rows) {
        int triggers = 0;
        List<JournalRow> matched = new ArrayList<>();
        for (JournalRow r : rows) {
            if (signalType.equals(r.signalType())) {
                triggers++;
                matched.add(r);
            }
        }
        boolean isBearish = MarketPulseDTO.SIGNAL_BEARISH.equals(signalType);
        List<HorizonPerformanceCell> cells = new ArrayList<>(HORIZON_DAYS.length);
        for (int days : HORIZON_DAYS) {
            List<BigDecimal> absList = new ArrayList<>();
            List<BigDecimal> excList = new ArrayList<>();
            int posCnt = 0;
            int hitCnt = 0;
            int beatCnt = 0;
            for (JournalRow r : matched) {
                BigDecimal ret = r.returnForHorizon(days);
                if (ret != null) {
                    absList.add(ret);
                    if (ret.signum() > 0) posCnt++;
                    if (isBearish ? ret.signum() < 0 : ret.signum() > 0) hitCnt++;
                }
                BigDecimal exc = r.excessForHorizon(days);
                if (exc != null) {
                    excList.add(exc);
                    if (isBearish ? exc.signum() < 0 : exc.signum() > 0) beatCnt++;
                }
            }
            BigDecimal dirHitRate = ratePct(hitCnt, absList.size());
            BigDecimal posRate = ratePct(posCnt, absList.size());
            BigDecimal beatRate = ratePct(beatCnt, excList.size());
            cells.add(new HorizonPerformanceCell(
                    days,
                    "T+" + days,
                    horizonGroupOf(days),
                    absList.size(),
                    excList.size(),
                    dirHitRate,
                    posRate,
                    beatRate,
                    medianOf(absList),
                    medianOf(excList),
                    absList.size() >= MIN_RELIABLE_CLEAN_SAMPLES
            ));
        }
        return new SignalHorizonRow(
                signalType,
                signalRowLabel(signalType),
                triggers,
                List.copyOf(cells)
        );
    }

    private static int countDirectional(List<JournalRow> rows) {
        int c = 0;
        for (JournalRow r : rows) {
            if (MarketPulseDTO.SIGNAL_BULLISH.equals(r.signalType())
                    || MarketPulseDTO.SIGNAL_BEARISH.equals(r.signalType())) {
                c++;
            }
        }
        return c;
    }

    private static BigDecimal ratePct(int hits, int total) {
        if (total <= 0) return null;
        return BigDecimal.valueOf(hits).multiply(HUNDRED)
                .divide(BigDecimal.valueOf(total), 1, RoundingMode.HALF_UP);
    }

    private static String horizonGroupOf(int days) {
        if (days <= 5) return "SHORT";
        if (days <= 20) return "SWING";
        return "MID";
    }

    private static String signalRowLabel(String signalType) {
        if (MarketPulseDTO.SIGNAL_BULLISH.equals(signalType)) return "系统判【利好】";
        if (MarketPulseDTO.SIGNAL_BEARISH.equals(signalType)) return "系统判【利空】";
        return "震荡等待";
    }

    private static String signalTypeLabel(String signalType) {
        if (MarketPulseDTO.SIGNAL_BULLISH.equals(signalType)) return "偏利好";
        if (MarketPulseDTO.SIGNAL_BEARISH.equals(signalType)) return "偏利空";
        return "震荡等待";
    }

    record ValuationMeta(String zone, String basis, BigDecimal percentile) {}

    static ValuationMeta extractValuationMeta(@Nullable ValuationQuadrantView q) {
        if (q == null) {
            return new ValuationMeta("UNKNOWN", MarketPulseDTO.METRIC_BASIS_NONE, null);
        }
        String basis = q.metricBasis();
        if (basis == null || basis.isBlank()) {
            basis = q.pePercentile() != null ? MarketPulseDTO.METRIC_BASIS_PE
                    : (q.pricePercentile1Y() != null ? MarketPulseDTO.METRIC_BASIS_PRICE_1Y
                    : MarketPulseDTO.METRIC_BASIS_NONE);
        }
        if (MarketPulseDTO.METRIC_BASIS_PE.equals(basis)) {
            return new ValuationMeta(normalizeValuationZone(q.valuationZone()), basis, q.pePercentile());
        }
        if (MarketPulseDTO.METRIC_BASIS_PRICE_1Y.equals(basis)) {
            String z = normalizeValuationZone(q.priceZone());
            if ("UNKNOWN".equals(z)) {
                z = normalizeValuationZone(q.valuationZone());
            }
            return new ValuationMeta(z, basis, q.pricePercentile1Y());
        }
        return new ValuationMeta("UNKNOWN", MarketPulseDTO.METRIC_BASIS_NONE, null);
    }

    static String normalizeValuationZone(@Nullable String raw) {
        if (raw == null || raw.isBlank()) return "UNKNOWN";
        return switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case "LOW", "UNDERVALUED" -> "LOW";
            case "MID", "NEUTRAL", "FAIR" -> "MID";
            case "HIGH", "OVERVALUED" -> "HIGH";
            default -> "UNKNOWN";
        };
    }

    static String valuationZoneLabel(String zoneKey) {
        return switch (zoneKey) {
            case "LOW" -> "低估 / 低位区";
            case "MID" -> "估值适中区";
            case "HIGH" -> "高估 / 高位区";
            default -> "未记录估值";
        };
    }

    static String resolveSectorName(
            @Nullable String etfCode,
            @Nullable String storedSector,
            @Nullable String fallbackCategory) {
        if (storedSector != null && !storedSector.isBlank()) {
            return storedSector.trim();
        }
        if (etfCode != null && !etfCode.isBlank()) {
            MarketQuotesEtfCatalog.Entry entry = MarketQuotesEtfCatalog.byCode(etfCode.trim());
            if (entry != null) {
                return entry.rotationSector();
            }
            String defCat = DEFAULT_ETF_CATEGORY_BY_CODE.get(etfCode.trim());
            if (defCat != null && !defCat.isBlank()) {
                return defCat;
            }
        }
        if (fallbackCategory != null && !fallbackCategory.isBlank()) {
            return fallbackCategory.trim();
        }
        return "其他方向";
    }

    /** 只读审计行模型（绝不写入或删除任何既有历史记录）。 */
    public record AuditRow(
            LocalDate signalDate,
            String signalType,
            BigDecimal t1ReturnPct,
            LocalDateTime createdAt,
            LocalDateTime updatedAt
    ) {
    }

    /**
     * 只读核查正式回测账本的干净样本积累进度与门禁前存量记录体检（零写库、零删改）。
     */
    public JournalAuditView auditJournalReadOnly() {
        if (jdbcTemplate == null) {
            return summarizeAuditRows(List.of(), CLEAN_JOURNAL_CUTOFF_DATE);
        }
        try {
            List<AuditRow> rows = jdbcTemplate.query(
                    "SELECT signal_date, signal_type, t1_return_pct, created_at, updated_at "
                            + "FROM market_pulse_signal_journal ORDER BY signal_date DESC LIMIT 10000",
                    (rs, i) -> {
                        Date sd = rs.getDate("signal_date");
                        Timestamp cAt = rs.getTimestamp("created_at");
                        Timestamp uAt = rs.getTimestamp("updated_at");
                        return new AuditRow(
                                sd == null ? null : sd.toLocalDate(),
                                rs.getString("signal_type"),
                                rs.getBigDecimal("t1_return_pct"),
                                cAt == null ? null : cAt.toLocalDateTime(),
                                uAt == null ? null : uAt.toLocalDateTime()
                        );
                    }
            );
            return summarizeAuditRows(rows, CLEAN_JOURNAL_CUTOFF_DATE);
        } catch (Exception e) {
            log.debug("只读体检回测账本跳过：{}", e.getMessage());
            return summarizeAuditRows(List.of(), CLEAN_JOURNAL_CUTOFF_DATE);
        }
    }

    /** 纯函数：根据只读账本行汇总干净样本进度与门禁前异常体检计数。 */
    public static JournalAuditView summarizeAuditRows(List<AuditRow> rows, LocalDate cutoff) {
        List<AuditRow> safe = rows == null ? List.of() : rows;
        LocalDate safeCutoff = cutoff == null ? CLEAN_JOURNAL_CUTOFF_DATE : cutoff;

        int cleanRows = 0;
        Set<LocalDate> cleanDays = new HashSet<>();
        int cleanSettledT1 = 0;
        int legacyRows = 0;
        int legacyNonTrading = 0;
        int legacyPreClose = 0;
        int legacyModifiedLate = 0;

        for (AuditRow r : safe) {
            if (r == null || r.signalDate() == null) continue;
            if (!r.signalDate().isBefore(safeCutoff)) {
                cleanRows++;
                cleanDays.add(r.signalDate());
                if (r.t1ReturnPct() != null
                        && (MarketPulseDTO.SIGNAL_BULLISH.equals(r.signalType())
                        || MarketPulseDTO.SIGNAL_BEARISH.equals(r.signalType()))) {
                    cleanSettledT1++;
                }
            } else {
                legacyRows++;
                boolean trading = ChinaTradingCalendar.isTradingDay(r.signalDate());
                if (!trading) {
                    legacyNonTrading++;
                } else if (r.createdAt() != null
                        && r.createdAt().toLocalDate().equals(r.signalDate())
                        && r.createdAt().toLocalTime().isBefore(LocalTime.of(15, 0))) {
                    legacyPreClose++;
                }
                if (r.updatedAt() != null && r.createdAt() != null
                        && r.updatedAt().toLocalDate().isAfter(r.signalDate().plusDays(1))
                        && r.t1ReturnPct() == null) {
                    legacyModifiedLate++;
                }
            }
        }

        boolean ready = cleanSettledT1 >= MIN_RELIABLE_CLEAN_SAMPLES && cleanDays.size() >= TARGET_OBSERVATION_DAYS;
        String summary;
        if (ready) {
            summary = "自 " + safeCutoff + " 起的干净收盘信号已覆盖 " + cleanDays.size() + " 个交易日（已结算有效样本 "
                    + cleanSettledT1 + " 条），满足统计展示门槛。";
        } else {
            summary = "干净样本积累中：自 " + safeCutoff + " 门禁上线起已录 " + cleanDays.size() + "/"
                    + TARGET_OBSERVATION_DAYS + " 个交易日、已结算有效样本 " + cleanSettledT1 + "/"
                    + MIN_RELIABLE_CLEAN_SAMPLES + " 条（门禁前旧记录 " + legacyRows
                    + " 条仅只读保留，其中非交易日 " + legacyNonTrading + " 条、15:00前盘中写入 " + legacyPreClose
                    + " 条，均已与新口径隔离）。";
        }

        return new JournalAuditView(
                CURRENT_RULE_VERSION,
                safeCutoff.toString(),
                MIN_RELIABLE_CLEAN_SAMPLES,
                TARGET_OBSERVATION_DAYS,
                safe.size(),
                cleanRows,
                cleanDays.size(),
                cleanSettledT1,
                ready,
                legacyRows,
                legacyNonTrading,
                legacyPreClose,
                legacyModifiedLate,
                METHODOLOGY_BASIS,
                METHODOLOGY_NOTE,
                summary
        );
    }

    private static SignalBucketStats bucketStats(String targetSignal, List<JournalRow> rows) {
        int triggers = 0;
        List<BigDecimal> t1List = new ArrayList<>();
        List<BigDecimal> t3List = new ArrayList<>();
        List<BigDecimal> t5List = new ArrayList<>();
        List<BigDecimal> t10List = new ArrayList<>();
        List<BigDecimal> t20List = new ArrayList<>();
        List<BigDecimal> t60List = new ArrayList<>();
        List<BigDecimal> t1Ex = new ArrayList<>();
        List<BigDecimal> t3Ex = new ArrayList<>();
        List<BigDecimal> t5Ex = new ArrayList<>();
        List<BigDecimal> t10Ex = new ArrayList<>();
        List<BigDecimal> t20Ex = new ArrayList<>();
        List<BigDecimal> t60Ex = new ArrayList<>();
        int t1Pos = 0;

        for (JournalRow r : rows) {
            if (!targetSignal.equals(r.signalType())) continue;
            triggers++;
            if (r.t1ReturnPct() != null) {
                t1List.add(r.t1ReturnPct());
                if (r.t1ReturnPct().signum() > 0) t1Pos++;
            }
            if (r.t3ReturnPct() != null) t3List.add(r.t3ReturnPct());
            if (r.t5ReturnPct() != null) t5List.add(r.t5ReturnPct());
            if (r.t10ReturnPct() != null) t10List.add(r.t10ReturnPct());
            if (r.t20ReturnPct() != null) t20List.add(r.t20ReturnPct());
            if (r.t60ReturnPct() != null) t60List.add(r.t60ReturnPct());

            if (r.t1ExcessPct() != null) t1Ex.add(r.t1ExcessPct());
            if (r.t3ExcessPct() != null) t3Ex.add(r.t3ExcessPct());
            if (r.t5ExcessPct() != null) t5Ex.add(r.t5ExcessPct());
            if (r.t10ExcessPct() != null) t10Ex.add(r.t10ExcessPct());
            if (r.t20ExcessPct() != null) t20Ex.add(r.t20ExcessPct());
            if (r.t60ExcessPct() != null) t60Ex.add(r.t60ExcessPct());
        }

        BigDecimal t1PosRate = t1List.isEmpty()
                ? null
                : BigDecimal.valueOf(t1Pos).multiply(HUNDRED)
                        .divide(BigDecimal.valueOf(t1List.size()), 0, RoundingMode.HALF_UP);

        return new SignalBucketStats(
                targetSignal,
                triggers,
                t1List.size(),
                t1PosRate,
                medianOf(t1List),
                t3List.size(),
                medianOf(t3List),
                t5List.size(),
                medianOf(t5List),
                t10List.size(),
                medianOf(t10List),
                t20List.size(),
                medianOf(t20List),
                t60List.size(),
                medianOf(t60List),
                medianOf(t1Ex),
                medianOf(t3Ex),
                medianOf(t5Ex),
                medianOf(t10Ex),
                medianOf(t20Ex),
                medianOf(t60Ex)
        );
    }

    static BigDecimal medianOf(List<BigDecimal> values) {
        if (values == null || values.isEmpty()) return null;
        List<BigDecimal> sorted = new ArrayList<>(values);
        sorted.sort(BigDecimal::compareTo);
        int n = sorted.size();
        if (n % 2 == 1) {
            return sorted.get(n / 2).setScale(2, RoundingMode.HALF_UP);
        }
        return sorted.get(n / 2 - 1).add(sorted.get(n / 2))
                .divide(BigDecimal.valueOf(2L), 2, RoundingMode.HALF_UP);
    }

    private static Map<String, SignalTrackRecordView> emptySummaries(List<String> codes, String note) {
        Map<String, SignalTrackRecordView> out = new HashMap<>();
        SignalBucketStats emptyBull = new SignalBucketStats(MarketPulseDTO.SIGNAL_BULLISH, 0, 0, null, null, 0, null, 0, null);
        SignalBucketStats emptyBear = new SignalBucketStats(MarketPulseDTO.SIGNAL_BEARISH, 0, 0, null, null, 0, null, 0, null);
        SignalTrackRecordView empty = new SignalTrackRecordView(0, emptyBull, emptyBear, note);
        for (String c : codes) {
            if (c != null && !c.isBlank()) out.put(c, empty);
        }
        return out;
    }
}

package com.ai.daily.screener;

import com.ai.daily.screener.MarketPulseDTO.EtfPulseCard;
import com.ai.daily.screener.MarketPulseDTO.JournalAuditView;
import com.ai.daily.screener.MarketPulseDTO.PulseNewsItem;
import com.ai.daily.screener.MarketPulseDTO.SignalBucketStats;
import com.ai.daily.screener.MarketPulseDTO.SignalTrackRecordView;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 功能 6：「消息面准不准」历史回测账本服务（ADR-018）。
 *
 * <p>职责：
 * <ol>
 *   <li>每日收盘/归档时将每只 ETF 的消息面三态倾向（利好 / 利空 / 震荡等待）、当日价及头号新闻幂等写入
 *       {@code market_pulse_signal_journal}；</li>
 *   <li>结合同源前复权日线序列自动对齐并回填历史未结算信号的 T+1 / T+3 / T+5 真实累计涨跌幅；</li>
 *   <li>输出纯客观的历史统计（触发次数、T+1 收涨占比、T+1/T+3/T+5 中位涨跌幅），样本不足时如实标注累积中。</li>
 * </ol>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MarketPulseJournalService {

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100L);

    /** 本轮正式归档防污染门禁上线日：仅从此日起产生的定稿记录计入干净回测样本，历史旧行只读保留不删改、不混算胜率。 */
    public static final LocalDate CLEAN_JOURNAL_CUTOFF_DATE = LocalDate.of(2026, 12, 29);
    public static final String CURRENT_RULE_VERSION = "pulse-v2-2026-12-29";
    public static final int MIN_RELIABLE_CLEAN_SAMPLES = 20;
    public static final int TARGET_OBSERVATION_DAYS = 30;
    public static final String METHODOLOGY_BASIS = "SIGNAL_CLOSE_TO_FUTURE_CLOSE";
    public static final String METHODOLOGY_NOTE =
            "收盘信号口径：以信号日收盘价为基准计算次日起 T+1/T+3/T+5 后续表现（与资讯雷达盘中昨收基准当日反应口径独立分列，不混算）。";

    private final JdbcTemplate jdbcTemplate;

    public record JournalRow(
            Long id,
            LocalDate signalDate,
            String etfCode,
            String signalType,
            BigDecimal basePrice,
            BigDecimal t1ReturnPct,
            BigDecimal t3ReturnPct,
            BigDecimal t5ReturnPct
    ) {
    }

    /**
     * 幂等写入交易日 ETF 信号账本（仅写一次，禁止后续刷新或重复触发覆盖已定稿信号）。
     */
    public void recordDailySignals(LocalDate marketDate, List<EtfPulseCard> cards) {
        recordSignalsIfAbsent(marketDate, cards);
    }

    /**
     * 写一次（INSERT IGNORE）记录交易日收盘 ETF 信号，严格校验交易日且绝不覆盖已存在记录。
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
                int affected = jdbcTemplate.update("""
                                INSERT IGNORE INTO market_pulse_signal_journal
                                    (signal_date, etf_code, etf_name, signal_type, sentiment_score,
                                     base_price, lead_news_title, lead_news_tier)
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                                """,
                        Date.valueOf(marketDate),
                        card.code(),
                        card.name() == null ? card.code() : card.name(),
                        card.signal(),
                        card.sentimentScore(),
                        card.price(),
                        leadTitle,
                        leadTier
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

    /**
     * 用每只 ETF 的同源前复权日线序列回填未结算的 T+1 / T+3 / T+5 涨跌幅，并返回各 ETF 的统计账本。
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
                    "SELECT id, signal_date, etf_code, signal_type, base_price, "
                            + "t1_return_pct, t3_return_pct, t5_return_pct "
                            + "FROM market_pulse_signal_journal "
                            + "WHERE etf_code IN (" + placeholders + ") "
                            + "ORDER BY signal_date DESC LIMIT 2000",
                    (rs, rowNum) -> new JournalRow(
                            rs.getLong("id"),
                            rs.getDate("signal_date").toLocalDate(),
                            rs.getString("etf_code"),
                            rs.getString("signal_type"),
                            rs.getBigDecimal("base_price"),
                            rs.getBigDecimal("t1_return_pct"),
                            rs.getBigDecimal("t3_return_pct"),
                            rs.getBigDecimal("t5_return_pct")
                    ),
                    distinct.toArray()
            );

            Map<String, List<JournalRow>> byCode = new LinkedHashMap<>();
            for (JournalRow r : rows) {
                JournalRow settled = trySettleRow(
                        r, seriesByEtfCode == null ? List.of() : seriesByEtfCode.getOrDefault(r.etfCode(), List.of()));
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
            return emptySummaries(etfCodes, "历史回测样本累积中（随每日收盘归档自动更新 T+1/T+3/T+5 表现）");
        }
    }

    private void persistSettlement(JournalRow row) {
        try {
            jdbcTemplate.update("""
                            UPDATE market_pulse_signal_journal
                            SET t1_return_pct = COALESCE(?, t1_return_pct),
                                t3_return_pct = COALESCE(?, t3_return_pct),
                                t5_return_pct = COALESCE(?, t5_return_pct)
                            WHERE id = ?
                            """,
                    row.t1ReturnPct(), row.t3ReturnPct(), row.t5ReturnPct(), row.id());
        } catch (Exception e) {
            log.debug("更新回测账本结算列失败 id={}：{}", row.id(), e.getMessage());
        }
    }

    /**
     * 纯函数：根据同源前复权日线序列为单条历史信号计算 T+1 / T+3 / T+5 涨跌幅。
     * 严格要求基准交易日精确命中，且 T+N 目标日与交易日历严格对齐，杜绝缺行导致的基准顺延或周期错位。
     */
    static JournalRow trySettleRow(JournalRow row, List<PricePositionCalculator.Bar> bars) {
        if (row == null || row.signalDate() == null || bars == null || bars.size() < 2) return row;
        if (row.t1ReturnPct() != null && row.t3ReturnPct() != null && row.t5ReturnPct() != null) {
            return row;
        }
        LocalDate expectedBaseDate = ChinaTradingCalendar.isTradingDay(row.signalDate())
                ? row.signalDate()
                : ChinaTradingCalendar.nextOrSameTradingDay(row.signalDate());

        int baseIdx = -1;
        for (int i = 0; i < bars.size(); i++) {
            LocalDate d = bars.get(i).date();
            if (d == null) continue;
            if (d.equals(expectedBaseDate)) {
                baseIdx = i;
                break;
            }
            if (d.isAfter(expectedBaseDate)) {
                // 基准交易日缺失：严禁顺延到下一交易日导致 T+1 错位
                return row;
            }
        }
        if (baseIdx < 0) return row;
        BigDecimal baseClose = bars.get(baseIdx).close();
        if (baseClose == null || baseClose.signum() <= 0) return row;

        BigDecimal t1 = row.t1ReturnPct() != null ? row.t1ReturnPct()
                : forwardReturn(bars, expectedBaseDate, baseIdx, 1, baseClose);
        BigDecimal t3 = row.t3ReturnPct() != null ? row.t3ReturnPct()
                : forwardReturn(bars, expectedBaseDate, baseIdx, 3, baseClose);
        BigDecimal t5 = row.t5ReturnPct() != null ? row.t5ReturnPct()
                : forwardReturn(bars, expectedBaseDate, baseIdx, 5, baseClose);

        if (t1 == row.t1ReturnPct() && t3 == row.t3ReturnPct() && t5 == row.t5ReturnPct()) {
            return row;
        }
        return new JournalRow(row.id(), row.signalDate(), row.etfCode(), row.signalType(),
                row.basePrice(), t1, t3, t5);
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
        while (remaining > 0 && guard < 40) {
            cur = cur.plusDays(1);
            guard++;
            if (ChinaTradingCalendar.isTradingDay(cur)) {
                remaining--;
            }
        }
        return cur;
    }

    /**
     * 纯函数：汇总传入行的利好/利空 T+1 / T+3 / T+5 表现分布（兼容全量统计测试，同时透出干净样本门槛与口径标识）。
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
            note = "尚未累积历史信号记录，每日收盘归档后自动记账并追踪 T+1/T+3/T+5 表现";
        } else if (settledAny == 0) {
            note = "已记录 " + safeRows.size() + " 期信号，待后续交易日收盘后自动回填 T+1/T+3/T+5 真实反应";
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
                medianOf(t5List)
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

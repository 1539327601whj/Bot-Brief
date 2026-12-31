package com.ai.daily.usovernight;

import com.ai.daily.usovernight.UsOvernightDTO.EtfTimelineCheck;
import com.ai.daily.usovernight.UsOvernightDTO.VerificationOutcomeRow;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 美股隔夜复盘四层解耦持久层（ADR-043）。
 */
@Slf4j
@Repository
@RequiredArgsConstructor
public class UsOvernightRepository {

    private final JdbcTemplate jdbcTemplate;

    public record SessionRow(
            LocalDate usTradeDate,
            boolean earlyClose,
            String benchmarksJson,
            String sectorsJson,
            String thematicsJson,
            String controlsJson,
            String afterHoursJson,
            String sourceStatus,
            LocalDateTime capturedAt
    ) {
    }

    public record BriefingRow(
            Long briefingId,
            LocalDate targetATradeDate,
            int versionNo,
            String stage,
            LocalDate latestUsTradeDate,
            String sourceUsDatesJson,
            boolean usMarketClosed,
            String usClosedReason,
            LocalDateTime infoCutoffAt,
            String ruleVersion,
            String headlineSummary,
            String holidayWindowJson,
            String rankingsJson,
            String afterHoursAlertsJson,
            String evidenceSnapshotJson,
            String observationsJson,
            String summaryMarkdown,
            boolean aiGenerated,
            LocalDateTime pushedAt,
            String pushedExcerptText,
            LocalDateTime generatedAt
    ) {
    }

    public record AttributionRow(
            Long briefingId,
            LocalDate targetATradeDate,
            String etfCode,
            String etfName,
            String themeKey,
            String themeName,
            String tier,
            String direction,
            String couplingStrength,
            String purityNote,
            String reasonSummary,
            String evidenceIdsJson
    ) {
    }

    public record OutcomeRow(
            LocalDate targetATradeDate,
            String etfCode,
            String etfName,
            boolean benchmark,
            Long briefingId,
            String dedupBucket,
            String dedupDirection,
            int themeCount,
            BigDecimal prevClose,
            BigDecimal openPrice,
            String openSource,
            LocalDateTime openCapturedAt,
            BigDecimal openGapPct,
            BigDecimal openPremiumPct,
            BigDecimal price1000,
            String price1000Time,
            String price1000Source,
            BigDecimal ret1000VsOpenPct,
            BigDecimal turnover1000Yuan,
            BigDecimal closePrice,
            String closeStatus,
            LocalDateTime closeSettledAt,
            BigDecimal intradayRetPct,
            BigDecimal fullDayRetPct,
            BigDecimal latestPrice,
            String latestTime,
            boolean latestIsIntraday,
            String validationStatus,
            String validationNote
    ) {
    }

    // =========================================================================
    // 1. us_overnight_session
    // =========================================================================

    public void upsertSession(SessionRow row) {
        jdbcTemplate.update("""
                INSERT INTO us_overnight_session
                    (us_trade_date, early_close, benchmarks_json, sectors_json, thematics_json,
                     controls_json, after_hours_json, source_status, captured_at)
                VALUES (?,?,?,?,?,?,?,?,?)
                ON DUPLICATE KEY UPDATE
                    early_close = VALUES(early_close),
                    benchmarks_json = COALESCE(VALUES(benchmarks_json), benchmarks_json),
                    sectors_json = COALESCE(VALUES(sectors_json), sectors_json),
                    thematics_json = COALESCE(VALUES(thematics_json), thematics_json),
                    controls_json = COALESCE(VALUES(controls_json), controls_json),
                    after_hours_json = COALESCE(VALUES(after_hours_json), after_hours_json),
                    source_status = VALUES(source_status),
                    captured_at = VALUES(captured_at)
                """,
                Date.valueOf(row.usTradeDate()),
                row.earlyClose() ? 1 : 0,
                row.benchmarksJson(),
                row.sectorsJson(),
                row.thematicsJson(),
                row.controlsJson(),
                row.afterHoursJson(),
                row.sourceStatus(),
                Timestamp.valueOf(row.capturedAt()));
    }

    public Optional<SessionRow> findSessionByDate(LocalDate usTradeDate) {
        List<SessionRow> list = jdbcTemplate.query(
                "SELECT us_trade_date, early_close, benchmarks_json, sectors_json, thematics_json, "
                        + "controls_json, after_hours_json, source_status, captured_at "
                        + "FROM us_overnight_session WHERE us_trade_date = ?",
                (rs, i) -> mapSession(rs), Date.valueOf(usTradeDate));
        return list.stream().findFirst();
    }

    public List<SessionRow> findSessionsBetween(LocalDate fromUsDate, LocalDate toUsDate) {
        return jdbcTemplate.query(
                "SELECT us_trade_date, early_close, benchmarks_json, sectors_json, thematics_json, "
                        + "controls_json, after_hours_json, source_status, captured_at "
                        + "FROM us_overnight_session WHERE us_trade_date >= ? AND us_trade_date <= ? "
                        + "ORDER BY us_trade_date ASC",
                (rs, i) -> mapSession(rs), Date.valueOf(fromUsDate), Date.valueOf(toUsDate));
    }

    // =========================================================================
    // 2. us_overnight_briefing（不可变版本追加，绝不覆写已冻结/已推送记录）
    // =========================================================================

    public int nextVersionNo(LocalDate targetATradeDate) {
        Integer maxVer = jdbcTemplate.queryForObject(
                "SELECT COALESCE(MAX(version_no), 0) FROM us_overnight_briefing WHERE target_a_trade_date = ?",
                Integer.class, Date.valueOf(targetATradeDate));
        return (maxVer == null ? 0 : maxVer) + 1;
    }

    public boolean hasAiBriefingOnDate(LocalDate targetATradeDate) {
        Integer cnt = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM us_overnight_briefing WHERE target_a_trade_date = ? AND ai_generated = 1",
                Integer.class, Date.valueOf(targetATradeDate));
        return cnt != null && cnt > 0;
    }

    public long insertBriefing(BriefingRow row) {
        KeyHolder kh = new GeneratedKeyHolder();
        jdbcTemplate.update(con -> {
            PreparedStatement ps = con.prepareStatement("""
                    INSERT INTO us_overnight_briefing
                        (target_a_trade_date, version_no, stage, latest_us_trade_date, source_us_dates_json,
                         us_market_closed, us_closed_reason, info_cutoff_at, rule_version, headline_summary,
                         holiday_window_json, rankings_json, after_hours_alerts_json, evidence_snapshot_json,
                         observations_json, summary_markdown, ai_generated, pushed_at, pushed_excerpt_text, generated_at)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """, Statement.RETURN_GENERATED_KEYS);
            int idx = 1;
            ps.setDate(idx++, Date.valueOf(row.targetATradeDate()));
            ps.setInt(idx++, row.versionNo());
            ps.setString(idx++, row.stage());
            if (row.latestUsTradeDate() != null) ps.setDate(idx++, Date.valueOf(row.latestUsTradeDate()));
            else ps.setNull(idx++, java.sql.Types.DATE);
            ps.setString(idx++, row.sourceUsDatesJson());
            ps.setInt(idx++, row.usMarketClosed() ? 1 : 0);
            ps.setString(idx++, row.usClosedReason());
            ps.setTimestamp(idx++, Timestamp.valueOf(row.infoCutoffAt()));
            ps.setString(idx++, row.ruleVersion());
            ps.setString(idx++, row.headlineSummary());
            ps.setString(idx++, row.holidayWindowJson());
            ps.setString(idx++, row.rankingsJson());
            ps.setString(idx++, row.afterHoursAlertsJson());
            ps.setString(idx++, row.evidenceSnapshotJson());
            ps.setString(idx++, row.observationsJson());
            ps.setString(idx++, row.summaryMarkdown());
            ps.setInt(idx++, row.aiGenerated() ? 1 : 0);
            if (row.pushedAt() != null) ps.setTimestamp(idx++, Timestamp.valueOf(row.pushedAt()));
            else ps.setNull(idx++, java.sql.Types.TIMESTAMP);
            ps.setString(idx++, row.pushedExcerptText());
            ps.setTimestamp(idx, Timestamp.valueOf(row.generatedAt()));
            return ps;
        }, kh);
        Number key = kh.getKey();
        return key == null ? 0L : key.longValue();
    }

    public void recordPushTrace(Long briefingId, LocalDateTime pushedAt, String excerptText) {
        if (briefingId == null || briefingId <= 0) return;
        jdbcTemplate.update("""
                UPDATE us_overnight_briefing
                   SET pushed_at = COALESCE(pushed_at, ?),
                       pushed_excerpt_text = COALESCE(?, pushed_excerpt_text)
                 WHERE briefing_id = ?
                """,
                Timestamp.valueOf(pushedAt), excerptText, briefingId);
    }

    public Optional<BriefingRow> findLatestByTargetDate(LocalDate targetATradeDate) {
        List<BriefingRow> rows = jdbcTemplate.query(
                "SELECT * FROM us_overnight_briefing WHERE target_a_trade_date = ? "
                        + "ORDER BY version_no DESC LIMIT 1",
                (rs, i) -> mapBriefing(rs), Date.valueOf(targetATradeDate));
        return rows.stream().findFirst();
    }

    public Optional<BriefingRow> findLatestByUsDate(LocalDate usTradeDate) {
        List<BriefingRow> rows = jdbcTemplate.query(
                "SELECT * FROM us_overnight_briefing WHERE latest_us_trade_date = ? "
                        + "ORDER BY target_a_trade_date DESC, version_no DESC LIMIT 1",
                (rs, i) -> mapBriefing(rs), Date.valueOf(usTradeDate));
        return rows.stream().findFirst();
    }

    public Optional<BriefingRow> findLatestOverall() {
        List<BriefingRow> rows = jdbcTemplate.query(
                "SELECT * FROM us_overnight_briefing ORDER BY target_a_trade_date DESC, version_no DESC LIMIT 1",
                (rs, i) -> mapBriefing(rs));
        return rows.stream().findFirst();
    }

    /** 按目标 A 股交易日取各自最新版本，供历史回看槽位展示。 */
    public List<BriefingRow> listRecentLatestPerDay(int limit) {
        int safe = Math.max(1, Math.min(limit, 365));
        return jdbcTemplate.query("""
                SELECT b.* FROM us_overnight_briefing b
                INNER JOIN (
                    SELECT target_a_trade_date, MAX(version_no) AS max_ver
                    FROM us_overnight_briefing
                    GROUP BY target_a_trade_date
                ) latest
                  ON b.target_a_trade_date = latest.target_a_trade_date
                 AND b.version_no = latest.max_ver
                ORDER BY b.target_a_trade_date DESC
                LIMIT ?
                """, (rs, i) -> mapBriefing(rs), safe);
    }

    // =========================================================================
    // 3. us_overnight_etf_attribution
    // =========================================================================

    public void insertAttributions(List<AttributionRow> rows) {
        if (rows == null || rows.isEmpty()) return;
        for (AttributionRow r : rows) {
            jdbcTemplate.update("""
                    INSERT INTO us_overnight_etf_attribution
                        (briefing_id, target_a_trade_date, etf_code, etf_name, theme_key, theme_name,
                         tier, direction, coupling_strength, purity_note, reason_summary, evidence_ids_json)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                    ON DUPLICATE KEY UPDATE
                        tier = VALUES(tier),
                        direction = VALUES(direction),
                        reason_summary = VALUES(reason_summary)
                    """,
                    r.briefingId(),
                    Date.valueOf(r.targetATradeDate()),
                    r.etfCode(),
                    r.etfName(),
                    r.themeKey(),
                    r.themeName(),
                    r.tier(),
                    r.direction(),
                    r.couplingStrength(),
                    r.purityNote(),
                    r.reasonSummary(),
                    r.evidenceIdsJson());
        }
    }

    // =========================================================================
    // 4. us_overnight_etf_outcome（物理主键 (target_a_trade_date, etf_code)）
    // =========================================================================

    public void upsertPreOpenOutcomeSeed(
            LocalDate targetATradeDate, String etfCode, String etfName, boolean benchmark,
            Long briefingId, String dedupBucket, String dedupDirection, int themeCount, BigDecimal prevClose) {
        jdbcTemplate.update("""
                INSERT INTO us_overnight_etf_outcome
                    (target_a_trade_date, etf_code, etf_name, is_benchmark, briefing_id,
                     dedup_bucket, dedup_direction, theme_count, prev_close, close_status)
                VALUES (?,?,?,?,?,?,?,?,?, 'PENDING')
                ON DUPLICATE KEY UPDATE
                    etf_name = VALUES(etf_name),
                    briefing_id = COALESCE(VALUES(briefing_id), briefing_id),
                    dedup_bucket = VALUES(dedup_bucket),
                    dedup_direction = VALUES(dedup_direction),
                    theme_count = VALUES(theme_count),
                    prev_close = COALESCE(VALUES(prev_close), prev_close)
                """,
                Date.valueOf(targetATradeDate),
                etfCode,
                etfName,
                benchmark ? 1 : 0,
                briefingId,
                dedupBucket,
                dedupDirection,
                themeCount,
                prevClose);
    }

    public void updateAuctionOpen(
            LocalDate targetATradeDate, String etfCode, BigDecimal prevClose,
            BigDecimal openPrice, String openSource, LocalDateTime capturedAt,
            BigDecimal openGapPct, BigDecimal openPremiumPct) {
        jdbcTemplate.update("""
                UPDATE us_overnight_etf_outcome
                   SET prev_close = COALESCE(?, prev_close),
                       open_price = COALESCE(open_price, ?),
                       open_source = COALESCE(open_source, ?),
                       open_captured_at = COALESCE(open_captured_at, ?),
                       open_gap_pct = COALESCE(open_gap_pct, ?),
                       open_premium_pct = COALESCE(open_premium_pct, ?)
                 WHERE target_a_trade_date = ? AND etf_code = ?
                """,
                prevClose, openPrice, openSource,
                capturedAt == null ? null : Timestamp.valueOf(capturedAt),
                openGapPct, openPremiumPct,
                Date.valueOf(targetATradeDate), etfCode);
    }

    public void updateTenAmPoint(
            LocalDate targetATradeDate, String etfCode,
            BigDecimal price1000, String price1000Time, String price1000Source,
            BigDecimal ret1000VsOpenPct, BigDecimal turnover1000Yuan) {
        jdbcTemplate.update("""
                UPDATE us_overnight_etf_outcome
                   SET price_1000 = COALESCE(price_1000, ?),
                       price_1000_time = COALESCE(price_1000_time, ?),
                       price_1000_source = COALESCE(price_1000_source, ?),
                       ret_1000_vs_open_pct = COALESCE(ret_1000_vs_open_pct, ?),
                       turnover_1000_yuan = COALESCE(turnover_1000_yuan, ?)
                 WHERE target_a_trade_date = ? AND etf_code = ?
                """,
                price1000, price1000Time, price1000Source, ret1000VsOpenPct, turnover1000Yuan,
                Date.valueOf(targetATradeDate), etfCode);
    }

    public void updateLatestIntraday(
            LocalDate targetATradeDate, String etfCode, BigDecimal prevClose, BigDecimal openPrice,
            BigDecimal latestPrice, String latestTime, boolean intraday) {
        jdbcTemplate.update("""
                UPDATE us_overnight_etf_outcome
                   SET prev_close = COALESCE(prev_close, ?),
                       open_price = COALESCE(open_price, ?),
                       open_source = COALESCE(open_source, CASE WHEN ? IS NOT NULL THEN 'FIRST_TRADE_PATCH' ELSE NULL END),
                       open_gap_pct = CASE
                           WHEN open_gap_pct IS NOT NULL THEN open_gap_pct
                           WHEN COALESCE(prev_close, ?) > 0 AND COALESCE(open_price, ?) IS NOT NULL
                           THEN ROUND((COALESCE(open_price, ?) - COALESCE(prev_close, ?)) * 100 / COALESCE(prev_close, ?), 2)
                           ELSE NULL END,
                       latest_price = ?,
                       latest_time = ?,
                       latest_is_intraday = ?
                 WHERE target_a_trade_date = ? AND etf_code = ? AND close_status <> 'SETTLED'
                """,
                prevClose, openPrice, openPrice,
                prevClose, openPrice, openPrice, prevClose, prevClose,
                latestPrice, latestTime, intraday ? 1 : 0,
                Date.valueOf(targetATradeDate), etfCode);
    }

    public void settleOfficialClose(
            LocalDate targetATradeDate, String etfCode,
            BigDecimal prevClose, BigDecimal officialOpen, BigDecimal closePrice,
            BigDecimal openGapPct, BigDecimal intradayRetPct, BigDecimal fullDayRetPct,
            LocalDateTime settledAt, String validationStatus, String validationNote) {
        jdbcTemplate.update("""
                UPDATE us_overnight_etf_outcome
                   SET prev_close = COALESCE(?, prev_close),
                       open_price = COALESCE(open_price, ?),
                       open_source = COALESCE(open_source, 'DAILY_OPEN'),
                       open_gap_pct = COALESCE(open_gap_pct, ?),
                       close_price = ?,
                       close_status = 'SETTLED',
                       close_settled_at = ?,
                       intraday_ret_pct = ?,
                       full_day_ret_pct = ?,
                       latest_price = ?,
                       latest_time = '15:00 收盘',
                       latest_is_intraday = 0,
                       validation_status = COALESCE(?, validation_status),
                       validation_note = COALESCE(?, validation_note)
                 WHERE target_a_trade_date = ? AND etf_code = ?
                """,
                prevClose, officialOpen, openGapPct, closePrice,
                Timestamp.valueOf(settledAt),
                intradayRetPct, fullDayRetPct, closePrice,
                validationStatus, validationNote,
                Date.valueOf(targetATradeDate), etfCode);
    }

    public Map<String, OutcomeRow> findOutcomesByDate(LocalDate targetATradeDate) {
        List<OutcomeRow> rows = jdbcTemplate.query(
                "SELECT * FROM us_overnight_etf_outcome WHERE target_a_trade_date = ? ORDER BY etf_code ASC",
                (rs, i) -> mapOutcome(rs), Date.valueOf(targetATradeDate));
        Map<String, OutcomeRow> map = new LinkedHashMap<>();
        for (OutcomeRow r : rows) map.put(r.etfCode(), r);
        return map;
    }

    public List<OutcomeRow> findPendingOutcomes(LocalDate fromDate, LocalDate toDate) {
        return jdbcTemplate.query("""
                SELECT * FROM us_overnight_etf_outcome
                WHERE target_a_trade_date >= ? AND target_a_trade_date <= ?
                  AND close_status <> 'SETTLED'
                ORDER BY target_a_trade_date DESC, etf_code ASC
                LIMIT 500
                """, (rs, i) -> mapOutcome(rs), Date.valueOf(fromDate), Date.valueOf(toDate));
    }

    public List<VerificationOutcomeRow> findRecentVerificationRows(LocalDate fromDate, int limit) {
        int safe = Math.max(20, Math.min(limit, 800));
        return jdbcTemplate.query("""
                SELECT o.target_a_trade_date, o.etf_code, o.etf_name, o.dedup_bucket, o.theme_count,
                       o.open_gap_pct, o.ret_1000_vs_open_pct, o.intraday_ret_pct, o.full_day_ret_pct,
                       o.close_status, o.validation_status,
                       b.full_day_ret_pct AS csi300_full_day_pct
                FROM us_overnight_etf_outcome o
                LEFT JOIN us_overnight_etf_outcome b
                  ON b.target_a_trade_date = o.target_a_trade_date AND b.etf_code = '510300'
                WHERE o.target_a_trade_date >= ? AND o.is_benchmark = 0
                ORDER BY o.target_a_trade_date DESC,
                         FIELD(o.dedup_bucket, 'OPPORTUNITY', 'AVOID', 'WAIT_CONFIRM', 'CONFLICT_WAIT', 'NO_SIGNAL'),
                         o.etf_code ASC
                LIMIT ?
                """, (rs, i) -> {
            String bucket = rs.getString("dedup_bucket");
            return new VerificationOutcomeRow(
                    rs.getDate("target_a_trade_date").toLocalDate().toString(),
                    rs.getString("etf_code"),
                    rs.getString("etf_name"),
                    bucket,
                    UsOvernightEngine.bucketLabel(bucket),
                    rs.getInt("theme_count"),
                    rs.getBigDecimal("open_gap_pct"),
                    rs.getBigDecimal("ret_1000_vs_open_pct"),
                    rs.getBigDecimal("intraday_ret_pct"),
                    rs.getBigDecimal("full_day_ret_pct"),
                    rs.getBigDecimal("csi300_full_day_pct"),
                    rs.getString("close_status"),
                    rs.getString("validation_status"));
        }, Date.valueOf(fromDate), safe);
    }

    public static EtfTimelineCheck toTimelineCheck(OutcomeRow r, BigDecimal benchmarkFullDayPct) {
        return new EtfTimelineCheck(
                r.etfCode(), r.etfName(), r.prevClose(),
                r.openPrice(), r.openSource(),
                r.openCapturedAt() == null ? null : r.openCapturedAt().toLocalTime().toString(),
                r.openGapPct(), r.openPremiumPct(),
                r.price1000(), r.price1000Time(), r.price1000Source(),
                r.ret1000VsOpenPct(), r.turnover1000Yuan(),
                r.latestPrice(), r.latestTime(), r.latestIsIntraday(),
                r.closePrice(), r.closeStatus(),
                r.intradayRetPct(), r.fullDayRetPct(), benchmarkFullDayPct,
                r.validationStatus(), null, r.validationNote());
    }

    // =========================================================================
    // ResultSet Mappers
    // =========================================================================

    private static SessionRow mapSession(ResultSet rs) throws SQLException {
        Date d = rs.getDate("us_trade_date");
        Timestamp ca = rs.getTimestamp("captured_at");
        return new SessionRow(
                d == null ? LocalDate.now() : d.toLocalDate(),
                rs.getInt("early_close") == 1,
                rs.getString("benchmarks_json"),
                rs.getString("sectors_json"),
                rs.getString("thematics_json"),
                rs.getString("controls_json"),
                rs.getString("after_hours_json"),
                rs.getString("source_status"),
                ca == null ? LocalDateTime.now() : ca.toLocalDateTime());
    }

    private static BriefingRow mapBriefing(ResultSet rs) throws SQLException {
        Date td = rs.getDate("target_a_trade_date");
        Date ud = rs.getDate("latest_us_trade_date");
        Timestamp ic = rs.getTimestamp("info_cutoff_at");
        Timestamp pa = rs.getTimestamp("pushed_at");
        Timestamp ga = rs.getTimestamp("generated_at");
        return new BriefingRow(
                rs.getLong("briefing_id"),
                td == null ? LocalDate.now() : td.toLocalDate(),
                rs.getInt("version_no"),
                rs.getString("stage"),
                ud == null ? null : ud.toLocalDate(),
                rs.getString("source_us_dates_json"),
                rs.getInt("us_market_closed") == 1,
                rs.getString("us_closed_reason"),
                ic == null ? LocalDateTime.now() : ic.toLocalDateTime(),
                rs.getString("rule_version"),
                rs.getString("headline_summary"),
                rs.getString("holiday_window_json"),
                rs.getString("rankings_json"),
                rs.getString("after_hours_alerts_json"),
                rs.getString("evidence_snapshot_json"),
                rs.getString("observations_json"),
                rs.getString("summary_markdown"),
                rs.getInt("ai_generated") == 1,
                pa == null ? null : pa.toLocalDateTime(),
                rs.getString("pushed_excerpt_text"),
                ga == null ? LocalDateTime.now() : ga.toLocalDateTime());
    }

    private static OutcomeRow mapOutcome(ResultSet rs) throws SQLException {
        Date td = rs.getDate("target_a_trade_date");
        long bid = rs.getLong("briefing_id");
        Long briefingId = rs.wasNull() ? null : bid;
        Timestamp oca = rs.getTimestamp("open_captured_at");
        Timestamp csa = rs.getTimestamp("close_settled_at");
        return new OutcomeRow(
                td == null ? LocalDate.now() : td.toLocalDate(),
                rs.getString("etf_code"),
                rs.getString("etf_name"),
                rs.getInt("is_benchmark") == 1,
                briefingId,
                rs.getString("dedup_bucket"),
                rs.getString("dedup_direction"),
                rs.getInt("theme_count"),
                rs.getBigDecimal("prev_close"),
                rs.getBigDecimal("open_price"),
                rs.getString("open_source"),
                oca == null ? null : oca.toLocalDateTime(),
                rs.getBigDecimal("open_gap_pct"),
                rs.getBigDecimal("open_premium_pct"),
                rs.getBigDecimal("price_1000"),
                rs.getString("price_1000_time"),
                rs.getString("price_1000_source"),
                rs.getBigDecimal("ret_1000_vs_open_pct"),
                rs.getBigDecimal("turnover_1000_yuan"),
                rs.getBigDecimal("close_price"),
                rs.getString("close_status"),
                csa == null ? null : csa.toLocalDateTime(),
                rs.getBigDecimal("intraday_ret_pct"),
                rs.getBigDecimal("full_day_ret_pct"),
                rs.getBigDecimal("latest_price"),
                rs.getString("latest_time"),
                rs.getInt("latest_is_intraday") == 1,
                rs.getString("validation_status"),
                rs.getString("validation_note"));
    }
}

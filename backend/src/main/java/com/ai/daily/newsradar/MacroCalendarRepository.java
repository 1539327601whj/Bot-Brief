package com.ai.daily.newsradar;

import com.ai.daily.newsradar.NewsRadarDTO.ImpactTarget;
import com.ai.daily.newsradar.NewsRadarDTO.RelatedEventNews;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * 重磅财经日历事前预警与事后监督归档持久化仓储（{@code macro_calendar_event}，V23 / ADR-032）。
 */
@Slf4j
@Repository
@RequiredArgsConstructor
public class MacroCalendarRepository {

    public static final String STATUS_UPCOMING = "UPCOMING";
    public static final String STATUS_PENDING_RESULT = "PENDING_RESULT";
    public static final String STATUS_SETTLED = "SETTLED";

    private static final ObjectMapper MAPPER =
            new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private static final String SELECT_COLS =
            "id, event_key, wscn_id, calendar_type, event_time, event_date, country, country_code, "
                    + "title, importance, actual, forecast, previous, unit, foresight, "
                    + "monitor_status, result_summary, result_source, result_url, related_news_json, "
                    + "stock_polarity, stock_polarity_label, stock_impact_reason, etf_impacts_json, "
                    + "affected_codes_json, ai_analyzed, monitored_at, settled_at ";

    private final JdbcTemplate jdbcTemplate;

    public record StoredCalendarRow(
            Long id,
            String eventKey,
            String wscnId,
            String calendarType,
            LocalDateTime eventTime,
            LocalDate eventDate,
            String country,
            String countryCode,
            String title,
            int importance,
            String actual,
            String forecast,
            String previous,
            String unit,
            String foresight,
            String monitorStatus,
            String resultSummary,
            String resultSource,
            String resultUrl,
            List<RelatedEventNews> relatedNews,
            String stockPolarity,
            String stockPolarityLabel,
            String stockImpactReason,
            List<ImpactTarget> etfImpacts,
            List<String> affectedCodes,
            boolean aiAnalyzed,
            LocalDateTime monitoredAt,
            LocalDateTime settledAt
    ) {}

    public record SupervisionCounts(
            int occurredCount,
            int settledCount,
            int pendingResultCount,
            LocalDateTime lastMonitoredAt
    ) {}

    /** 幂等写入/刷新源日程基础字段（不覆盖已经完成的事后监督结论，除非实际公布值刚出现）。 */
    public void upsertCalendarEvent(
            String eventKey,
            String wscnId,
            String calendarType,
            LocalDateTime eventTime,
            String country,
            String countryCode,
            String title,
            int importance,
            String actual,
            String forecast,
            String previous,
            String unit,
            String foresight,
            List<String> affectedCodes,
            String initialStatus) {
        jdbcTemplate.update("""
                INSERT INTO macro_calendar_event
                    (event_key, wscn_id, calendar_type, event_time, event_date, country, country_code,
                     title, importance, actual, forecast, previous, unit, foresight,
                     monitor_status, etf_impacts_json, affected_codes_json)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,'[]',?)
                ON DUPLICATE KEY UPDATE
                    wscn_id = COALESCE(NULLIF(VALUES(wscn_id), ''), wscn_id),
                    calendar_type = VALUES(calendar_type),
                    event_time = VALUES(event_time),
                    event_date = VALUES(event_date),
                    country = VALUES(country),
                    country_code = VALUES(country_code),
                    title = VALUES(title),
                    importance = GREATEST(importance, VALUES(importance)),
                    actual = CASE WHEN VALUES(actual) IS NOT NULL AND VALUES(actual) <> '' THEN VALUES(actual) ELSE actual END,
                    forecast = CASE WHEN VALUES(forecast) IS NOT NULL AND VALUES(forecast) <> '' THEN VALUES(forecast) ELSE forecast END,
                    previous = CASE WHEN VALUES(previous) IS NOT NULL AND VALUES(previous) <> '' THEN VALUES(previous) ELSE previous END,
                    unit = CASE WHEN VALUES(unit) IS NOT NULL AND VALUES(unit) <> '' THEN VALUES(unit) ELSE unit END,
                    foresight = CASE
                        WHEN VALUES(foresight) IS NOT NULL AND CHAR_LENGTH(VALUES(foresight)) >= COALESCE(CHAR_LENGTH(foresight), 0)
                        THEN VALUES(foresight)
                        ELSE foresight
                    END,
                    affected_codes_json = CASE
                        WHEN affected_codes_json IS NULL OR affected_codes_json = '' OR affected_codes_json = '[]'
                        THEN VALUES(affected_codes_json)
                        ELSE affected_codes_json
                    END,
                    updated_at = CURRENT_TIMESTAMP
                """,
                eventKey,
                emptyToNull(wscnId),
                calendarType == null || calendarType.isBlank() ? "FE" : calendarType,
                Timestamp.valueOf(eventTime),
                Date.valueOf(eventTime.toLocalDate()),
                country == null || country.isBlank() ? "全球" : country,
                emptyToNull(countryCode),
                truncate(title, 320),
                importance,
                emptyToNull(actual),
                emptyToNull(forecast),
                emptyToNull(previous),
                emptyToNull(unit),
                emptyToNull(truncate(foresight, 600)),
                initialStatus,
                writeJson(affectedCodes));
    }

    /** 回写事后监督核查结果（规则引擎或 DeepSeek 精标）。 */
    public void updateSupervisionResult(
            Long id,
            String monitorStatus,
            String resultSummary,
            String resultSource,
            String resultUrl,
            List<RelatedEventNews> relatedNews,
            String stockPolarity,
            String stockPolarityLabel,
            String stockImpactReason,
            List<ImpactTarget> etfImpacts,
            boolean aiAnalyzed,
            LocalDateTime monitoredAt,
            LocalDateTime settledAt) {
        jdbcTemplate.update("""
                UPDATE macro_calendar_event
                   SET monitor_status = ?,
                       result_summary = ?,
                       result_source = ?,
                       result_url = ?,
                       related_news_json = ?,
                       stock_polarity = ?,
                       stock_polarity_label = ?,
                       stock_impact_reason = ?,
                       etf_impacts_json = ?,
                       ai_analyzed = ?,
                       monitored_at = ?,
                       settled_at = COALESCE(?, settled_at),
                       updated_at = CURRENT_TIMESTAMP
                 WHERE id = ?
                """,
                monitorStatus,
                emptyToNull(resultSummary),
                emptyToNull(truncate(resultSource, 80)),
                emptyToNull(truncate(resultUrl, 600)),
                writeJson(relatedNews),
                stockPolarity == null ? NewsRadarDTO.POLARITY_NEUTRAL : stockPolarity,
                stockPolarityLabel == null ? "中性影响" : stockPolarityLabel,
                emptyToNull(truncate(stockImpactReason, 500)),
                writeJson(etfImpacts),
                aiAnalyzed ? 1 : 0,
                monitoredAt == null ? null : Timestamp.valueOf(monitoredAt),
                settledAt == null ? null : Timestamp.valueOf(settledAt),
                id);
    }

    /** 严格查询未来尚未发生的重大日程（event_time > now 且无实际公布值）。 */
    public List<StoredCalendarRow> findUpcoming(LocalDateTime now, LocalDateTime cutoff, int limit) {
        int lim = Math.max(1, Math.min(60, limit));
        return jdbcTemplate.query(
                "SELECT " + SELECT_COLS + "FROM macro_calendar_event "
                        + "WHERE event_time > ? AND event_time <= ? "
                        + "  AND (actual IS NULL OR actual = '') "
                        + "  AND monitor_status = 'UPCOMING' "
                        + "ORDER BY event_time ASC, importance DESC LIMIT ?",
                (rs, i) -> mapRow(rs),
                Timestamp.valueOf(now),
                Timestamp.valueOf(cutoff),
                lim);
    }

    /** 查询已经到达时间或已公布实际值的历史重大事件（按发生时间倒序）。 */
    public List<StoredCalendarRow> findOccurredSince(LocalDateTime since, LocalDateTime now, int limit) {
        int lim = Math.max(1, Math.min(250, limit));
        return jdbcTemplate.query(
                "SELECT " + SELECT_COLS + "FROM macro_calendar_event "
                        + "WHERE event_time >= ? AND (event_time <= ? OR (actual IS NOT NULL AND actual <> '')) "
                        + "ORDER BY event_time DESC, importance DESC LIMIT ?",
                (rs, i) -> mapRow(rs),
                Timestamp.valueOf(since),
                Timestamp.valueOf(now),
                lim);
    }

    /** 精确按某一天查询已发生的重大事件（按发生时间倒序）。 */
    public List<StoredCalendarRow> findOccurredByDate(LocalDate exactDate, LocalDateTime now, int limit) {
        int lim = Math.max(1, Math.min(120, limit));
        return jdbcTemplate.query(
                "SELECT " + SELECT_COLS + "FROM macro_calendar_event "
                        + "WHERE event_date = ? AND (event_time <= ? OR (actual IS NOT NULL AND actual <> '')) "
                        + "ORDER BY event_time DESC, importance DESC LIMIT ?",
                (rs, i) -> mapRow(rs),
                Date.valueOf(exactDate),
                Timestamp.valueOf(now),
                lim);
    }

    /** 列出库内存在已发生重大事件的日期列表（倒序，供前端快捷日期胶囊选择）。 */
    public List<String> listOccurredDates(LocalDateTime now, int limit) {
        int lim = Math.max(1, Math.min(730, limit));
        return jdbcTemplate.queryForList(
                "SELECT DISTINCT DATE_FORMAT(event_date, '%Y-%m-%d') AS d "
                        + "FROM macro_calendar_event "
                        + "WHERE event_time <= ? OR (actual IS NOT NULL AND actual <> '') "
                        + "ORDER BY event_date DESC LIMIT ?",
                String.class,
                Timestamp.valueOf(now),
                lim);
    }

    /** 查出已到期但尚未完成最终研判、或刚拿到 actual 值需要重算的监督目标。 */
    public List<StoredCalendarRow> findPendingSupervision(LocalDateTime since, LocalDateTime now, int limit) {
        int lim = Math.max(1, Math.min(120, limit));
        return jdbcTemplate.query(
                "SELECT " + SELECT_COLS + "FROM macro_calendar_event "
                        + "WHERE event_time >= ? "
                        + "  AND (event_time <= ? OR (actual IS NOT NULL AND actual <> '')) "
                        + "  AND (monitor_status <> 'SETTLED' OR (actual IS NOT NULL AND actual <> '' AND (result_summary IS NULL OR result_summary = ''))) "
                        + "ORDER BY event_time DESC, importance DESC LIMIT ?",
                (rs, i) -> mapRow(rs),
                Timestamp.valueOf(since),
                Timestamp.valueOf(now),
                lim);
    }

    /** 查出已捕获结果但尚未经 DeepSeek 语义精标的已发生重大事件。 */
    public List<StoredCalendarRow> findSettledUnrefined(LocalDateTime since, int limit) {
        int lim = Math.max(1, Math.min(20, limit));
        return jdbcTemplate.query(
                "SELECT " + SELECT_COLS + "FROM macro_calendar_event "
                        + "WHERE monitor_status = 'SETTLED' AND ai_analyzed = 0 AND event_time >= ? "
                        + "ORDER BY importance DESC, event_time DESC LIMIT ?",
                (rs, i) -> mapRow(rs),
                Timestamp.valueOf(since),
                lim);
    }

    /** 标记已尝试 AI 精标但未采用（ai_analyzed=2），防止每 15 分钟死循环反复送审消耗额度。 */
    public void markAiAttempted(Long id) {
        if (id == null) return;
        jdbcTemplate.update(
                "UPDATE macro_calendar_event SET ai_analyzed = 2, updated_at = CURRENT_TIMESTAMP WHERE id = ? AND ai_analyzed = 0",
                id);
    }

    public Optional<StoredCalendarRow> findByEventKey(String eventKey) {
        List<StoredCalendarRow> rows = jdbcTemplate.query(
                "SELECT " + SELECT_COLS + "FROM macro_calendar_event WHERE event_key = ?",
                (rs, i) -> mapRow(rs),
                eventKey);
        return rows.stream().findFirst();
    }

    /** 汇总近 N 天已发生事件监督状态统计（供「事前预警」红框按钮角标零开销展示）。 */
    public SupervisionCounts countOccurredSummary(LocalDateTime since, LocalDateTime now) {
        return jdbcTemplate.query(
                "SELECT COUNT(*) AS total_cnt, "
                        + "SUM(CASE WHEN monitor_status = 'SETTLED' THEN 1 ELSE 0 END) AS settled_cnt, "
                        + "SUM(CASE WHEN monitor_status <> 'SETTLED' THEN 1 ELSE 0 END) AS pending_cnt, "
                        + "MAX(monitored_at) AS last_mon "
                        + "FROM macro_calendar_event "
                        + "WHERE event_time >= ? AND (event_time <= ? OR (actual IS NOT NULL AND actual <> ''))",
                rs -> {
                    if (!rs.next()) {
                        return new SupervisionCounts(0, 0, 0, null);
                    }
                    Timestamp lm = rs.getTimestamp("last_mon");
                    return new SupervisionCounts(
                            rs.getInt("total_cnt"),
                            rs.getInt("settled_cnt"),
                            rs.getInt("pending_cnt"),
                            lm == null ? null : lm.toLocalDateTime());
                },
                Timestamp.valueOf(since),
                Timestamp.valueOf(now));
    }

    public int deleteOlderThan(LocalDate cutoffDate) {
        return jdbcTemplate.update("DELETE FROM macro_calendar_event WHERE event_date < ?", Date.valueOf(cutoffDate));
    }

    /** 统计当日已完成 DeepSeek 事后精标的事件条数（DB 持久化配额，容器重启不重置；范围谓词走索引）。 */
    public int countAiAnalyzedOnDate(LocalDate date) {
        if (date == null) return 0;
        Integer cnt = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM macro_calendar_event WHERE ai_analyzed IN (1, 2) AND updated_at >= ? AND updated_at < ?",
                Integer.class,
                Timestamp.valueOf(date.atStartOfDay()),
                Timestamp.valueOf(date.plusDays(1).atStartOfDay()));
        return cnt == null ? 0 : cnt;
    }

    private StoredCalendarRow mapRow(ResultSet rs) throws SQLException {
        Timestamp evTs = rs.getTimestamp("event_time");
        Date evDate = rs.getDate("event_date");
        Timestamp monTs = rs.getTimestamp("monitored_at");
        Timestamp setTs = rs.getTimestamp("settled_at");

        LocalDateTime eventTime = evTs != null ? evTs.toLocalDateTime() : LocalDateTime.now();
        LocalDate eventDate = evDate != null ? evDate.toLocalDate() : eventTime.toLocalDate();

        return new StoredCalendarRow(
                rs.getLong("id"),
                rs.getString("event_key"),
                rs.getString("wscn_id"),
                rs.getString("calendar_type"),
                eventTime,
                eventDate,
                rs.getString("country"),
                rs.getString("country_code"),
                rs.getString("title"),
                rs.getInt("importance"),
                nullToEmpty(rs.getString("actual")),
                nullToEmpty(rs.getString("forecast")),
                nullToEmpty(rs.getString("previous")),
                nullToEmpty(rs.getString("unit")),
                nullToEmpty(rs.getString("foresight")),
                rs.getString("monitor_status"),
                nullToEmpty(rs.getString("result_summary")),
                nullToEmpty(rs.getString("result_source")),
                rs.getString("result_url"),
                parseRelatedNews(rs.getString("related_news_json")),
                rs.getString("stock_polarity"),
                rs.getString("stock_polarity_label"),
                nullToEmpty(rs.getString("stock_impact_reason")),
                parseImpacts(rs.getString("etf_impacts_json")),
                parseStringList(rs.getString("affected_codes_json")),
                rs.getInt("ai_analyzed") == 1,
                monTs == null ? null : monTs.toLocalDateTime(),
                setTs == null ? null : setTs.toLocalDateTime());
    }

    private static String writeJson(Object obj) {
        try {
            return MAPPER.writeValueAsString(obj == null ? List.of() : obj);
        } catch (Exception e) {
            return "[]";
        }
    }

    private static List<ImpactTarget> parseImpacts(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            return MAPPER.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private static List<RelatedEventNews> parseRelatedNews(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            return MAPPER.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private static List<String> parseStringList(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            return MAPPER.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }

    private static String emptyToNull(String s) {
        return (s == null || s.isBlank()) ? null : s.trim();
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) return null;
        String trimmed = s.trim();
        return trimmed.length() <= maxLen ? trimmed : trimmed.substring(0, maxLen - 1) + "…";
    }
}

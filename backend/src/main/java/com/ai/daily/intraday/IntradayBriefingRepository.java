package com.ai.daily.intraday;

import lombok.RequiredArgsConstructor;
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
 * {@code intraday_etf_briefing} 盘中实时作战简报持久层（ADR-041）。
 */
@Repository
@RequiredArgsConstructor
public class IntradayBriefingRepository {

    private final JdbcTemplate jdbcTemplate;

    public record IntradayRow(
            LocalDate tradeDate,
            LocalDateTime windowStart,
            LocalDateTime windowEnd,
            String sessionPhase,
            String marketSummary,
            String intradaySnapshotJson,
            String headlineEventsJson,
            String etfSignalsJson,
            String summaryMarkdown,
            boolean aiGenerated,
            String aiCheckpoint,
            int newsCount,
            boolean pushed,
            LocalDateTime lastPushedAt,
            LocalDateTime generatedAt
    ) {}

    public void upsert(IntradayRow row) {
        jdbcTemplate.update("""
                INSERT INTO intraday_etf_briefing
                    (trade_date, window_start, window_end, session_phase, market_summary,
                     intraday_snapshot_json, headline_events_json, etf_signals_json,
                     summary_markdown, ai_generated, ai_checkpoint, news_count,
                     pushed, last_pushed_at, generated_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                ON DUPLICATE KEY UPDATE
                    window_start = VALUES(window_start),
                    window_end = VALUES(window_end),
                    session_phase = VALUES(session_phase),
                    market_summary = VALUES(market_summary),
                    intraday_snapshot_json = VALUES(intraday_snapshot_json),
                    headline_events_json = VALUES(headline_events_json),
                    etf_signals_json = VALUES(etf_signals_json),
                    summary_markdown = VALUES(summary_markdown),
                    ai_generated = VALUES(ai_generated),
                    ai_checkpoint = VALUES(ai_checkpoint),
                    news_count = VALUES(news_count),
                    pushed = GREATEST(pushed, VALUES(pushed)),
                    last_pushed_at = COALESCE(VALUES(last_pushed_at), last_pushed_at),
                    generated_at = VALUES(generated_at)
                """,
                Date.valueOf(row.tradeDate()),
                Timestamp.valueOf(row.windowStart()),
                Timestamp.valueOf(row.windowEnd()),
                row.sessionPhase(),
                row.marketSummary(),
                row.intradaySnapshotJson(),
                row.headlineEventsJson(),
                row.etfSignalsJson(),
                row.summaryMarkdown(),
                row.aiGenerated() ? 1 : 0,
                row.aiCheckpoint(),
                row.newsCount(),
                row.pushed() ? 1 : 0,
                row.lastPushedAt() == null ? null : Timestamp.valueOf(row.lastPushedAt()),
                Timestamp.valueOf(row.generatedAt()));
    }

    public Optional<IntradayRow> findByDate(LocalDate date) {
        List<IntradayRow> list = jdbcTemplate.query(
                "SELECT trade_date, window_start, window_end, session_phase, market_summary, "
                        + "intraday_snapshot_json, headline_events_json, etf_signals_json, "
                        + "summary_markdown, ai_generated, ai_checkpoint, news_count, "
                        + "pushed, last_pushed_at, generated_at "
                        + "FROM intraday_etf_briefing WHERE trade_date = ?",
                (rs, i) -> mapRow(rs), Date.valueOf(date));
        return list.stream().findFirst();
    }

    public Optional<IntradayRow> findLatest() {
        List<IntradayRow> list = jdbcTemplate.query(
                "SELECT trade_date, window_start, window_end, session_phase, market_summary, "
                        + "intraday_snapshot_json, headline_events_json, etf_signals_json, "
                        + "summary_markdown, ai_generated, ai_checkpoint, news_count, "
                        + "pushed, last_pushed_at, generated_at "
                        + "FROM intraday_etf_briefing ORDER BY trade_date DESC LIMIT 1",
                (rs, i) -> mapRow(rs));
        return list.stream().findFirst();
    }

    public List<IntradayRow> findRecent(int limit) {
        int safe = Math.max(1, Math.min(limit, 500));
        return jdbcTemplate.query(
                "SELECT trade_date, window_start, window_end, session_phase, market_summary, "
                        + "NULL AS intraday_snapshot_json, NULL AS headline_events_json, etf_signals_json, "
                        + "NULL AS summary_markdown, ai_generated, ai_checkpoint, news_count, "
                        + "pushed, last_pushed_at, generated_at "
                        + "FROM intraday_etf_briefing ORDER BY trade_date DESC LIMIT ?",
                (rs, i) -> mapRow(rs), safe);
    }

    public void markPushed(LocalDate tradeDate, LocalDateTime pushedAt) {
        jdbcTemplate.update(
                "UPDATE intraday_etf_briefing SET pushed = 1, last_pushed_at = ? WHERE trade_date = ?",
                Timestamp.valueOf(pushedAt), Date.valueOf(tradeDate));
    }

    private static IntradayRow mapRow(ResultSet rs) throws SQLException {
        Date td = rs.getDate("trade_date");
        Timestamp ws = rs.getTimestamp("window_start");
        Timestamp we = rs.getTimestamp("window_end");
        Timestamp lp = rs.getTimestamp("last_pushed_at");
        Timestamp gen = rs.getTimestamp("generated_at");
        return new IntradayRow(
                td.toLocalDate(),
                ws.toLocalDateTime(),
                we.toLocalDateTime(),
                rs.getString("session_phase"),
                rs.getString("market_summary"),
                rs.getString("intraday_snapshot_json"),
                rs.getString("headline_events_json"),
                rs.getString("etf_signals_json"),
                rs.getString("summary_markdown"),
                rs.getInt("ai_generated") == 1,
                rs.getString("ai_checkpoint"),
                rs.getInt("news_count"),
                rs.getInt("pushed") == 1,
                lp == null ? null : lp.toLocalDateTime(),
                gen.toLocalDateTime());
    }
}

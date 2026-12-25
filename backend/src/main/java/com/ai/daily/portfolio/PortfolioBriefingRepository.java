package com.ai.daily.portfolio;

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
 * 个人持仓三时段（盘前 / 午间 / 盘后）研判归档表 {@code user_portfolio_briefing} 持久化仓储。
 */
@Repository
@RequiredArgsConstructor
public class PortfolioBriefingRepository {

    private final JdbcTemplate jdbcTemplate;

    public record BriefingRow(
            Long id,
            Long userId,
            LocalDate tradeDate,
            String sessionType,
            String marketSummary,
            String headlineEventsJson,
            String holdingImpactsJson,
            String etfPicksJson,
            String summaryMarkdown,
            boolean aiGenerated,
            boolean pushed,
            LocalDateTime generatedAt
    ) {}

    public Optional<BriefingRow> findBySlot(Long userId, LocalDate tradeDate, String sessionType) {
        List<BriefingRow> rows = jdbcTemplate.query(
                "SELECT id, user_id, trade_date, session_type, market_summary, headline_events_json, "
                        + "holding_impacts_json, etf_picks_json, summary_markdown, ai_generated, pushed, generated_at "
                        + "FROM user_portfolio_briefing WHERE user_id = ? AND trade_date = ? AND session_type = ?",
                (rs, rowNum) -> mapRow(rs), userId, Date.valueOf(tradeDate), sessionType);
        return rows.stream().findFirst();
    }

    public Optional<BriefingRow> findLatest(Long userId) {
        List<BriefingRow> rows = jdbcTemplate.query(
                "SELECT id, user_id, trade_date, session_type, market_summary, headline_events_json, "
                        + "holding_impacts_json, etf_picks_json, summary_markdown, ai_generated, pushed, generated_at "
                        + "FROM user_portfolio_briefing WHERE user_id = ? "
                        + "ORDER BY trade_date DESC, generated_at DESC, id DESC LIMIT 1",
                (rs, rowNum) -> mapRow(rs), userId);
        return rows.stream().findFirst();
    }

    public List<BriefingRow> listRecentSlots(Long userId, int limit) {
        int safe = Math.max(1, Math.min(limit, 1000));
        return jdbcTemplate.query(
                "SELECT id, user_id, trade_date, session_type, market_summary, NULL AS headline_events_json, "
                        + "NULL AS holding_impacts_json, NULL AS etf_picks_json, NULL AS summary_markdown, "
                        + "ai_generated, pushed, generated_at "
                        + "FROM user_portfolio_briefing WHERE user_id = ? "
                        + "ORDER BY trade_date DESC, FIELD(session_type, 'POST_MARKET', 'MIDDAY', 'PRE_MARKET'), id DESC LIMIT " + safe,
                (rs, rowNum) -> mapRow(rs), userId);
    }

    public void upsert(BriefingRow row) {
        jdbcTemplate.update("""
                INSERT INTO user_portfolio_briefing
                    (user_id, trade_date, session_type, market_summary, headline_events_json,
                     holding_impacts_json, etf_picks_json, summary_markdown, ai_generated, pushed, generated_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?)
                ON DUPLICATE KEY UPDATE
                    market_summary = VALUES(market_summary),
                    headline_events_json = VALUES(headline_events_json),
                    holding_impacts_json = VALUES(holding_impacts_json),
                    etf_picks_json = VALUES(etf_picks_json),
                    summary_markdown = VALUES(summary_markdown),
                    ai_generated = VALUES(ai_generated),
                    pushed = GREATEST(pushed, VALUES(pushed)),
                    generated_at = VALUES(generated_at)
                """,
                row.userId(),
                Date.valueOf(row.tradeDate()),
                row.sessionType(),
                row.marketSummary(),
                row.headlineEventsJson(),
                row.holdingImpactsJson(),
                row.etfPicksJson(),
                row.summaryMarkdown(),
                row.aiGenerated() ? 1 : 0,
                row.pushed() ? 1 : 0,
                Timestamp.valueOf(row.generatedAt()));
    }

    public void markPushed(Long userId, LocalDate tradeDate, String sessionType) {
        jdbcTemplate.update(
                "UPDATE user_portfolio_briefing SET pushed = 1 "
                        + "WHERE user_id = ? AND trade_date = ? AND session_type = ?",
                userId, Date.valueOf(tradeDate), sessionType);
    }

    private static BriefingRow mapRow(ResultSet rs) throws SQLException {
        Date d = rs.getDate("trade_date");
        Timestamp ts = rs.getTimestamp("generated_at");
        return new BriefingRow(
                rs.getLong("id"),
                rs.getLong("user_id"),
                d == null ? LocalDate.now() : d.toLocalDate(),
                rs.getString("session_type"),
                rs.getString("market_summary"),
                rs.getString("headline_events_json"),
                rs.getString("holding_impacts_json"),
                rs.getString("etf_picks_json"),
                rs.getString("summary_markdown"),
                rs.getInt("ai_generated") == 1,
                rs.getInt("pushed") == 1,
                ts == null ? LocalDateTime.now() : ts.toLocalDateTime());
    }
}

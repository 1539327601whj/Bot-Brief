package com.ai.daily.newsradar;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 实时资讯用户自定义关键词雷达仓储（{@code user_news_keyword_watch}，ADR-034）。
 */
@Repository
@RequiredArgsConstructor
public class NewsKeywordWatchRepository {

    private final JdbcTemplate jdbcTemplate;

    public record KeywordWatchRow(
            Long id,
            Long userId,
            String keyword,
            String label,
            LocalDateTime createdAt
    ) {}

    public List<KeywordWatchRow> listByUser(Long userId) {
        if (userId == null) return List.of();
        return jdbcTemplate.query(
                "SELECT id, user_id, keyword, label, created_at FROM user_news_keyword_watch "
                        + "WHERE user_id = ? ORDER BY id DESC",
                (rs, i) -> mapRow(rs),
                userId);
    }

    /** 读取全站去重后的自定义监控词（供实时爬虫入库豁免与重要度提权，不触发额外推送）。 */
    public List<String> listAllDistinctKeywords() {
        return jdbcTemplate.queryForList(
                "SELECT DISTINCT keyword FROM user_news_keyword_watch ORDER BY keyword ASC LIMIT 100",
                String.class);
    }

    public void upsert(Long userId, String keyword, String label) {
        jdbcTemplate.update("""
                INSERT INTO user_news_keyword_watch (user_id, keyword, label)
                VALUES (?,?,?)
                ON DUPLICATE KEY UPDATE label = COALESCE(VALUES(label), label)
                """,
                userId, keyword, label);
    }

    public int delete(Long userId, Long id) {
        return jdbcTemplate.update(
                "DELETE FROM user_news_keyword_watch WHERE id = ? AND user_id = ?",
                id, userId);
    }

    private static KeywordWatchRow mapRow(ResultSet rs) throws SQLException {
        Timestamp ts = rs.getTimestamp("created_at");
        return new KeywordWatchRow(
                rs.getLong("id"),
                rs.getLong("user_id"),
                rs.getString("keyword"),
                rs.getString("label"),
                ts == null ? LocalDateTime.now() : ts.toLocalDateTime());
    }
}

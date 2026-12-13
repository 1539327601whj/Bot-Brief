package com.ai.daily.portfolio;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 个人云端自选观察池持久化仓储（{@code user_watchlist_item}，ADR-034）。
 */
@Repository
@RequiredArgsConstructor
public class WatchlistRepository {

    private final JdbcTemplate jdbcTemplate;

    public record WatchlistRow(
            Long id,
            Long userId,
            String rawCode,
            String assetType,
            String name,
            String note,
            BigDecimal targetBuyPrice,
            LocalDateTime createdAt,
            LocalDateTime updatedAt
    ) {}

    public List<WatchlistRow> listByUser(Long userId) {
        if (userId == null) return List.of();
        return jdbcTemplate.query(
                "SELECT id, user_id, raw_code, asset_type, name, note, target_buy_price, created_at, updated_at "
                        + "FROM user_watchlist_item WHERE user_id = ? ORDER BY updated_at DESC, id DESC",
                (rs, i) -> mapRow(rs),
                userId);
    }

    public List<String> listAllDistinctCodes(int limit) {
        int lim = Math.max(1, Math.min(200, limit));
        return jdbcTemplate.queryForList(
                "SELECT DISTINCT raw_code FROM user_watchlist_item ORDER BY updated_at DESC LIMIT ?",
                String.class,
                lim);
    }

    public void upsert(Long userId, String rawCode, String assetType, String name, String note, BigDecimal targetBuyPrice) {
        jdbcTemplate.update("""
                INSERT INTO user_watchlist_item (user_id, raw_code, asset_type, name, note, target_buy_price)
                VALUES (?,?,?,?,?,?)
                ON DUPLICATE KEY UPDATE
                    asset_type = VALUES(asset_type),
                    name = VALUES(name),
                    note = COALESCE(VALUES(note), note),
                    target_buy_price = COALESCE(VALUES(target_buy_price), target_buy_price),
                    updated_at = CURRENT_TIMESTAMP
                """,
                userId, rawCode, assetType, name, note, targetBuyPrice);
    }

    public int delete(Long userId, String rawCode) {
        return jdbcTemplate.update(
                "DELETE FROM user_watchlist_item WHERE user_id = ? AND raw_code = ?",
                userId, rawCode);
    }

    private static WatchlistRow mapRow(ResultSet rs) throws SQLException {
        Timestamp c = rs.getTimestamp("created_at");
        Timestamp u = rs.getTimestamp("updated_at");
        return new WatchlistRow(
                rs.getLong("id"),
                rs.getLong("user_id"),
                rs.getString("raw_code"),
                rs.getString("asset_type"),
                rs.getString("name"),
                rs.getString("note"),
                rs.getBigDecimal("target_buy_price"),
                c == null ? null : c.toLocalDateTime(),
                u == null ? null : u.toLocalDateTime());
    }
}

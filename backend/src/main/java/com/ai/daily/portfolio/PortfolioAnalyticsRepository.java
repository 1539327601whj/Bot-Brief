package com.ai.daily.portfolio;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 个人持仓净值快照、自动交易流水与单标的条件预警仓储（V22）。
 */
@Repository
@RequiredArgsConstructor
public class PortfolioAnalyticsRepository {

    private final JdbcTemplate jdbcTemplate;

    public record DailySnapshotRow(
            Long id,
            Long userId,
            LocalDate tradeDate,
            BigDecimal totalAssets,
            BigDecimal marketValue,
            BigDecimal cashBalance,
            BigDecimal totalCost,
            BigDecimal totalPnl,
            BigDecimal totalPnlPct,
            BigDecimal dayPnl,
            BigDecimal benchmarkCsi300Close,
            int holdingsCount,
            int healthScore
    ) {}

    public record TradeLogRow(
            Long id,
            Long userId,
            LocalDate tradeDate,
            String instrumentCode,
            String rawCode,
            String assetType,
            String name,
            String actionType,
            long deltaShares,
            long beforeShares,
            long afterShares,
            BigDecimal refPrice,
            BigDecimal estAmount,
            BigDecimal beforeAvgCost,
            BigDecimal afterAvgCost,
            String syncSource,
            String note,
            LocalDateTime createdAt
    ) {}

    public record PriceAlertRow(
            Long id,
            Long userId,
            String rawCode,
            String name,
            String conditionType,
            BigDecimal thresholdValue,
            String note,
            boolean enabled,
            LocalDate lastTriggeredDate,
            int triggeredCount
    ) {}

    // ------------------------------------------------------------------
    // 1. 每日收盘净值快照
    // ------------------------------------------------------------------

    public void upsertDailySnapshot(DailySnapshotRow r) {
        jdbcTemplate.update("""
                INSERT INTO user_portfolio_daily_snapshot
                    (user_id, trade_date, total_assets, market_value, cash_balance, total_cost,
                     total_pnl, total_pnl_pct, day_pnl, benchmark_csi300_close, holdings_count, health_score)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                ON DUPLICATE KEY UPDATE
                    total_assets = VALUES(total_assets),
                    market_value = VALUES(market_value),
                    cash_balance = VALUES(cash_balance),
                    total_cost = VALUES(total_cost),
                    total_pnl = VALUES(total_pnl),
                    total_pnl_pct = VALUES(total_pnl_pct),
                    day_pnl = VALUES(day_pnl),
                    benchmark_csi300_close = COALESCE(VALUES(benchmark_csi300_close), benchmark_csi300_close),
                    holdings_count = VALUES(holdings_count),
                    health_score = VALUES(health_score),
                    updated_at = CURRENT_TIMESTAMP
                """,
                r.userId(), Date.valueOf(r.tradeDate()), r.totalAssets(), r.marketValue(),
                r.cashBalance(), r.totalCost(), r.totalPnl(), r.totalPnlPct(),
                r.dayPnl(), r.benchmarkCsi300Close(), r.holdingsCount(), r.healthScore());
    }

    public List<DailySnapshotRow> listSnapshots(Long userId, int days) {
        int lim = Math.max(7, Math.min(365, days));
        LocalDate from = LocalDate.now().minusDays(lim);
        return jdbcTemplate.query(
                "SELECT id, user_id, trade_date, total_assets, market_value, cash_balance, total_cost, "
                        + "total_pnl, total_pnl_pct, day_pnl, benchmark_csi300_close, holdings_count, health_score "
                        + "FROM user_portfolio_daily_snapshot "
                        + "WHERE user_id = ? AND trade_date >= ? ORDER BY trade_date ASC",
                (rs, i) -> mapSnapshot(rs),
                userId, Date.valueOf(from));
    }

    // ------------------------------------------------------------------
    // 2. 自动 diff 交易流水
    // ------------------------------------------------------------------

    public boolean hasTradesOn(Long userId, LocalDate date) {
        return Boolean.TRUE.equals(jdbcTemplate.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM user_portfolio_trade_log WHERE user_id = ? AND trade_date = ?)",
                Boolean.class, userId, Date.valueOf(date)));
    }

    public void insertTradeLog(TradeLogRow r) {
        jdbcTemplate.update("""
                INSERT INTO user_portfolio_trade_log
                    (user_id, trade_date, instrument_code, raw_code, asset_type, name, action_type,
                     delta_shares, before_shares, after_shares, ref_price, est_amount,
                     before_avg_cost, after_avg_cost, sync_source, note)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,
                r.userId(), Date.valueOf(r.tradeDate()), r.instrumentCode(), r.rawCode(),
                r.assetType(), r.name(), r.actionType(), r.deltaShares(),
                r.beforeShares(), r.afterShares(), r.refPrice(), r.estAmount(),
                r.beforeAvgCost(), r.afterAvgCost(), r.syncSource(), r.note());
    }

    public List<TradeLogRow> listTradeLogs(Long userId, int limit) {
        int lim = Math.max(1, Math.min(100, limit));
        return jdbcTemplate.query(
                "SELECT id, user_id, trade_date, instrument_code, raw_code, asset_type, name, action_type, "
                        + "delta_shares, before_shares, after_shares, ref_price, est_amount, "
                        + "before_avg_cost, after_avg_cost, sync_source, note, created_at "
                        + "FROM user_portfolio_trade_log WHERE user_id = ? ORDER BY id DESC LIMIT ?",
                (rs, i) -> mapTradeLog(rs),
                userId, lim);
    }

    public int deleteTradeLog(Long userId, Long id) {
        return jdbcTemplate.update(
                "DELETE FROM user_portfolio_trade_log WHERE id = ? AND user_id = ?",
                id, userId);
    }

    public int deleteTradeLogsByIds(Long userId, List<Long> ids) {
        if (ids == null || ids.isEmpty()) return 0;
        String placeholders = ids.stream().map(x -> "?").collect(java.util.stream.Collectors.joining(","));
        Object[] args = new Object[ids.size() + 1];
        args[0] = userId;
        for (int i = 0; i < ids.size(); i++) {
            args[i + 1] = ids.get(i);
        }
        return jdbcTemplate.update(
                "DELETE FROM user_portfolio_trade_log WHERE user_id = ? AND id IN (" + placeholders + ")",
                args);
    }

    public int deleteTradeLogsByDate(Long userId, LocalDate tradeDate) {
        return jdbcTemplate.update(
                "DELETE FROM user_portfolio_trade_log WHERE user_id = ? AND trade_date = ?",
                userId, Date.valueOf(tradeDate));
    }

    public int deleteAllTradeLogs(Long userId) {
        return jdbcTemplate.update(
                "DELETE FROM user_portfolio_trade_log WHERE user_id = ?",
                userId);
    }

    // ------------------------------------------------------------------
    // 3. 单标的条件预警闹钟
    // ------------------------------------------------------------------

    public void insertPriceAlert(Long userId, String rawCode, String name,
                                 String conditionType, BigDecimal thresholdValue, String note) {
        jdbcTemplate.update("""
                INSERT INTO user_portfolio_price_alert
                    (user_id, raw_code, name, condition_type, threshold_value, note, enabled)
                VALUES (?,?,?,?,?,?,1)
                """,
                userId, rawCode, name, conditionType, thresholdValue, note);
    }

    public List<PriceAlertRow> listPriceAlerts(Long userId) {
        return jdbcTemplate.query(
                "SELECT id, user_id, raw_code, name, condition_type, threshold_value, note, "
                        + "enabled, last_triggered_date, triggered_count "
                        + "FROM user_portfolio_price_alert WHERE user_id = ? ORDER BY enabled DESC, id DESC",
                (rs, i) -> mapAlert(rs),
                userId);
    }

    public List<PriceAlertRow> listAllEnabledAlerts() {
        return jdbcTemplate.query(
                "SELECT id, user_id, raw_code, name, condition_type, threshold_value, note, "
                        + "enabled, last_triggered_date, triggered_count "
                        + "FROM user_portfolio_price_alert WHERE enabled = 1 ORDER BY user_id ASC, id ASC",
                (rs, i) -> mapAlert(rs));
    }

    public int updateAlertEnabled(Long userId, Long alertId, boolean enabled) {
        return jdbcTemplate.update(
                "UPDATE user_portfolio_price_alert SET enabled = ?, updated_at = CURRENT_TIMESTAMP "
                        + "WHERE id = ? AND user_id = ?",
                enabled ? 1 : 0, alertId, userId);
    }

    public int deletePriceAlert(Long userId, Long alertId) {
        return jdbcTemplate.update(
                "DELETE FROM user_portfolio_price_alert WHERE id = ? AND user_id = ?",
                alertId, userId);
    }

    public void markAlertTriggered(Long alertId, LocalDate today) {
        jdbcTemplate.update(
                "UPDATE user_portfolio_price_alert SET last_triggered_date = ?, "
                        + "triggered_count = triggered_count + 1, updated_at = CURRENT_TIMESTAMP WHERE id = ?",
                Date.valueOf(today), alertId);
    }

    private DailySnapshotRow mapSnapshot(ResultSet rs) throws SQLException {
        Date d = rs.getDate("trade_date");
        return new DailySnapshotRow(
                rs.getLong("id"), rs.getLong("user_id"), d == null ? LocalDate.now() : d.toLocalDate(),
                rs.getBigDecimal("total_assets"), rs.getBigDecimal("market_value"),
                rs.getBigDecimal("cash_balance"), rs.getBigDecimal("total_cost"),
                rs.getBigDecimal("total_pnl"), rs.getBigDecimal("total_pnl_pct"),
                rs.getBigDecimal("day_pnl"), rs.getBigDecimal("benchmark_csi300_close"),
                rs.getInt("holdings_count"), rs.getInt("health_score"));
    }

    private TradeLogRow mapTradeLog(ResultSet rs) throws SQLException {
        Date d = rs.getDate("trade_date");
        Timestamp ts = rs.getTimestamp("created_at");
        return new TradeLogRow(
                rs.getLong("id"), rs.getLong("user_id"), d == null ? LocalDate.now() : d.toLocalDate(),
                rs.getString("instrument_code"), rs.getString("raw_code"), rs.getString("asset_type"),
                rs.getString("name"), rs.getString("action_type"),
                rs.getLong("delta_shares"), rs.getLong("before_shares"), rs.getLong("after_shares"),
                rs.getBigDecimal("ref_price"), rs.getBigDecimal("est_amount"),
                rs.getBigDecimal("before_avg_cost"), rs.getBigDecimal("after_avg_cost"),
                rs.getString("sync_source"), rs.getString("note"),
                ts == null ? null : ts.toLocalDateTime());
    }

    private PriceAlertRow mapAlert(ResultSet rs) throws SQLException {
        Date trig = rs.getDate("last_triggered_date");
        return new PriceAlertRow(
                rs.getLong("id"), rs.getLong("user_id"), rs.getString("raw_code"), rs.getString("name"),
                rs.getString("condition_type"), rs.getBigDecimal("threshold_value"), rs.getString("note"),
                rs.getInt("enabled") == 1, trig == null ? null : trig.toLocalDate(),
                rs.getInt("triggered_count"));
    }
}

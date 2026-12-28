package com.ai.daily.backtest;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;

/**
 * 策略模拟盘样本外每日跟踪净值账本持久化仓储（{@code quant_paper_nav_daily}，ADR-034）。
 */
@Repository
@RequiredArgsConstructor
public class PaperNavRepository {

    private final JdbcTemplate jdbcTemplate;

    public record PaperNavRow(
            Long id,
            Long strategyId,
            Long userId,
            LocalDate tradeDate,
            BigDecimal nav,
            BigDecimal benchmarkNav,
            BigDecimal equity,
            BigDecimal dailyReturnPct,
            String positionSummary
    ) {}

    public void upsertDailyPoint(
            Long strategyId,
            Long userId,
            LocalDate tradeDate,
            BigDecimal nav,
            BigDecimal benchmarkNav,
            BigDecimal equity,
            BigDecimal dailyReturnPct,
            String positionSummary) {
        jdbcTemplate.update("""
                INSERT INTO quant_paper_nav_daily
                    (strategy_id, user_id, trade_date, nav, benchmark_nav, equity, daily_return_pct, position_summary)
                VALUES (?,?,?,?,?,?,?,?)
                ON DUPLICATE KEY UPDATE
                    nav = VALUES(nav),
                    benchmark_nav = COALESCE(VALUES(benchmark_nav), benchmark_nav),
                    equity = VALUES(equity),
                    daily_return_pct = VALUES(daily_return_pct),
                    position_summary = VALUES(position_summary),
                    updated_at = CURRENT_TIMESTAMP
                """,
                strategyId, userId, Date.valueOf(tradeDate),
                nav, benchmarkNav, equity, dailyReturnPct, positionSummary);
    }

    public List<PaperNavRow> listByStrategyAsc(Long strategyId, int limit) {
        int lim = Math.max(10, Math.min(365, limit));
        List<PaperNavRow> desc = jdbcTemplate.query(
                "SELECT id, strategy_id, user_id, trade_date, nav, benchmark_nav, equity, daily_return_pct, position_summary "
                        + "FROM quant_paper_nav_daily WHERE strategy_id = ? "
                        + "ORDER BY trade_date DESC LIMIT ?",
                (rs, i) -> mapRow(rs),
                strategyId, lim);
        java.util.Collections.reverse(desc);
        return desc;
    }

    public java.util.Optional<PaperNavRow> findLatestBefore(Long strategyId, LocalDate tradeDate) {
        if (strategyId == null || tradeDate == null) return java.util.Optional.empty();
        List<PaperNavRow> list = jdbcTemplate.query(
                "SELECT id, strategy_id, user_id, trade_date, nav, benchmark_nav, equity, daily_return_pct, position_summary "
                        + "FROM quant_paper_nav_daily WHERE strategy_id = ? AND trade_date < ? "
                        + "ORDER BY trade_date DESC LIMIT 1",
                (rs, i) -> mapRow(rs),
                strategyId, Date.valueOf(tradeDate));
        return list.isEmpty() ? java.util.Optional.empty() : java.util.Optional.of(list.get(0));
    }

    private static PaperNavRow mapRow(ResultSet rs) throws SQLException {
        Date d = rs.getDate("trade_date");
        return new PaperNavRow(
                rs.getLong("id"),
                rs.getLong("strategy_id"),
                rs.getLong("user_id"),
                d == null ? LocalDate.now() : d.toLocalDate(),
                rs.getBigDecimal("nav"),
                rs.getBigDecimal("benchmark_nav"),
                rs.getBigDecimal("equity"),
                rs.getBigDecimal("daily_return_pct"),
                rs.getString("position_summary"));
    }
}

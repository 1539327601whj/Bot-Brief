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
 * 个人实盘交易纪律计划与银证出入金/分红/已实现盈亏账本持久层（V33）。
 */
@Repository
@RequiredArgsConstructor
public class PortfolioDisciplineRepository {

    public static final String FLOW_DEPOSIT = "DEPOSIT";
    public static final String FLOW_WITHDRAW = "WITHDRAW";
    public static final String FLOW_DIVIDEND = "DIVIDEND";
    public static final String FLOW_REALIZED_PNL = "REALIZED_PNL";

    private final JdbcTemplate jdbcTemplate;

    public record HoldingPlanRow(
            Long id,
            Long userId,
            String rawCode,
            String name,
            String thesis,
            BigDecimal addStepPct,
            int minAddIntervalDays,
            BigDecimal maxWeightPct,
            LocalDateTime updatedAt
    ) {}

    public record CashflowLedgerRow(
            Long id,
            Long userId,
            LocalDate flowDate,
            String flowType,
            String rawCode,
            String name,
            BigDecimal amount,
            String note,
            LocalDateTime createdAt
    ) {}

    public List<HoldingPlanRow> listPlans(Long userId) {
        return jdbcTemplate.query("""
                SELECT id, user_id, raw_code, name, thesis, add_step_pct,
                       min_add_interval_days, max_weight_pct, updated_at
                  FROM user_portfolio_holding_plan
                 WHERE user_id = ?
                 ORDER BY updated_at DESC, id DESC
                """, (rs, i) -> mapPlan(rs), userId);
    }

    public void upsertPlan(
            Long userId,
            String rawCode,
            String name,
            String thesis,
            BigDecimal addStepPct,
            int minAddIntervalDays,
            BigDecimal maxWeightPct) {
        jdbcTemplate.update("""
                INSERT INTO user_portfolio_holding_plan
                    (user_id, raw_code, name, thesis, add_step_pct, min_add_interval_days, max_weight_pct)
                VALUES (?,?,?,?,?,?,?)
                ON DUPLICATE KEY UPDATE
                    name = COALESCE(NULLIF(VALUES(name), ''), name),
                    thesis = VALUES(thesis),
                    add_step_pct = VALUES(add_step_pct),
                    min_add_interval_days = VALUES(min_add_interval_days),
                    max_weight_pct = VALUES(max_weight_pct),
                    updated_at = CURRENT_TIMESTAMP
                """,
                userId, rawCode, name, thesis, addStepPct, minAddIntervalDays, maxWeightPct);
    }

    public List<CashflowLedgerRow> listCashflows(Long userId, int limit) {
        int lim = Math.max(10, Math.min(200, limit));
        return jdbcTemplate.query("""
                SELECT id, user_id, flow_date, flow_type, raw_code, name, amount, note, created_at
                  FROM user_portfolio_cashflow_ledger
                 WHERE user_id = ?
                 ORDER BY flow_date DESC, id DESC
                 LIMIT ?
                """, (rs, i) -> mapCashflow(rs), userId, lim);
    }

    public void insertCashflow(
            Long userId,
            LocalDate flowDate,
            String flowType,
            String rawCode,
            String name,
            BigDecimal amount,
            String note) {
        jdbcTemplate.update("""
                INSERT INTO user_portfolio_cashflow_ledger
                    (user_id, flow_date, flow_type, raw_code, name, amount, note)
                VALUES (?,?,?,?,?,?,?)
                """,
                userId, Date.valueOf(flowDate), flowType, rawCode, name, amount, note);
    }

    public int deleteCashflow(Long userId, Long id) {
        return jdbcTemplate.update(
                "DELETE FROM user_portfolio_cashflow_ledger WHERE id = ? AND user_id = ?",
                id, userId);
    }

    private static HoldingPlanRow mapPlan(ResultSet rs) throws SQLException {
        Timestamp u = rs.getTimestamp("updated_at");
        return new HoldingPlanRow(
                rs.getLong("id"),
                rs.getLong("user_id"),
                rs.getString("raw_code"),
                rs.getString("name"),
                rs.getString("thesis"),
                rs.getBigDecimal("add_step_pct"),
                rs.getInt("min_add_interval_days"),
                rs.getBigDecimal("max_weight_pct"),
                u == null ? null : u.toLocalDateTime());
    }

    private static CashflowLedgerRow mapCashflow(ResultSet rs) throws SQLException {
        Date d = rs.getDate("flow_date");
        Timestamp c = rs.getTimestamp("created_at");
        return new CashflowLedgerRow(
                rs.getLong("id"),
                rs.getLong("user_id"),
                d == null ? null : d.toLocalDate(),
                rs.getString("flow_type"),
                rs.getString("raw_code"),
                rs.getString("name"),
                rs.getBigDecimal("amount"),
                rs.getString("note"),
                c == null ? null : c.toLocalDateTime());
    }
}

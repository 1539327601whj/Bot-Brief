package com.ai.daily.backtest;

import lombok.RequiredArgsConstructor;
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
import java.sql.Types;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * {@code quant_strategy} 与 {@code quant_backtest_run} 的显式 SQL 仓储（按 {@code user_id} 隔离）。
 */
@Repository
@RequiredArgsConstructor
public class BacktestRepository {

    private final JdbcTemplate jdbcTemplate;

    public record StrategyRow(
            Long id,
            Long userId,
            String name,
            String description,
            String strategyType,
            String codeContent,
            String codeSha256,
            String symbolsJson,
            String benchmarkCode,
            String paramsJson,
            String feeConfigJson,
            String status,
            Long latestRunId,
            String latestMetricsJson,
            boolean paperTradingEnabled,
            String pushChannelIdsJson,
            String paperStateJson,
            LocalDate lastSignalDate,
            LocalDateTime createdAt,
            LocalDateTime updatedAt
    ) {}

    public record RunRow(
            Long id,
            Long strategyId,
            Long userId,
            String strategyName,
            String codeSnapshot,
            String codeSha256,
            String symbolsJson,
            String benchmarkCode,
            String paramsSnapshotJson,
            String feeConfigJson,
            LocalDate startDate,
            LocalDate endDate,
            BigDecimal initialCapital,
            String executionMode,
            String status,
            String metricsJson,
            String resultJson,
            String errorMessage,
            int durationMs,
            LocalDateTime createdAt
    ) {}

    public long insertStrategy(Long userId, String name, String description,
                               String codeContent, String codeSha256,
                               String symbolsJson, String benchmarkCode,
                               String paramsJson, String feeConfigJson,
                               boolean paperTradingEnabled) {
        String sql = """
                INSERT INTO quant_strategy
                    (user_id, name, description, strategy_type, code_content, code_sha256,
                     symbols_json, benchmark_code, params_json, fee_config_json, status, paper_trading_enabled)
                VALUES (?, ?, ?, 'PYTHON_CODE', ?, ?, ?, ?, ?, ?, 'DRAFT', ?)
                """;
        KeyHolder kh = new GeneratedKeyHolder();
        jdbcTemplate.update(con -> {
            PreparedStatement ps = con.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, userId);
            ps.setString(2, name);
            ps.setString(3, description);
            ps.setString(4, codeContent);
            ps.setString(5, codeSha256);
            ps.setString(6, symbolsJson);
            ps.setString(7, benchmarkCode);
            ps.setString(8, paramsJson);
            ps.setString(9, feeConfigJson);
            ps.setInt(10, paperTradingEnabled ? 1 : 0);
            return ps;
        }, kh);
        Number key = kh.getKey();
        if (key == null) {
            throw new IllegalStateException("写入策略记录未返回主键");
        }
        return key.longValue();
    }

    public int updateStrategy(Long id, Long userId, String name, String description,
                              String codeContent, String codeSha256,
                              String symbolsJson, String benchmarkCode,
                              String paramsJson, String feeConfigJson,
                              boolean paperTradingEnabled) {
        return jdbcTemplate.update("""
                UPDATE quant_strategy
                SET name = ?,
                    description = ?,
                    code_content = ?,
                    code_sha256 = ?,
                    symbols_json = ?,
                    benchmark_code = ?,
                    params_json = ?,
                    fee_config_json = ?,
                    paper_trading_enabled = ?
                WHERE id = ? AND user_id = ?
                """,
                name, description, codeContent, codeSha256,
                symbolsJson, benchmarkCode, paramsJson, feeConfigJson,
                paperTradingEnabled ? 1 : 0, id, userId);
    }

    public void updateStrategyLatestRun(Long strategyId, Long userId, Long runId, String metricsJson) {
        jdbcTemplate.update("""
                UPDATE quant_strategy
                SET latest_run_id = ?,
                    latest_metrics_json = ?,
                    status = CASE WHEN status = 'DRAFT' THEN 'VERIFIED' ELSE status END
                WHERE id = ? AND user_id = ?
                """, runId, metricsJson, strategyId, userId);
    }

    public List<StrategyRow> findStrategiesByUser(Long userId) {
        return jdbcTemplate.query("""
                SELECT id, user_id, name, description, strategy_type, '' AS code_content, code_sha256,
                       symbols_json, benchmark_code, params_json, fee_config_json, status,
                       latest_run_id, latest_metrics_json, paper_trading_enabled,
                       push_channel_ids_json, paper_state_json, last_signal_date, created_at, updated_at
                FROM quant_strategy
                WHERE user_id = ?
                ORDER BY updated_at DESC, id DESC
                """, (rs, rowNum) -> mapStrategy(rs), userId);
    }

    public Optional<StrategyRow> findStrategyByIdAndUser(Long id, Long userId) {
        List<StrategyRow> rows = jdbcTemplate.query("""
                SELECT id, user_id, name, description, strategy_type, code_content, code_sha256,
                       symbols_json, benchmark_code, params_json, fee_config_json, status,
                       latest_run_id, latest_metrics_json, paper_trading_enabled,
                       push_channel_ids_json, paper_state_json, last_signal_date, created_at, updated_at
                FROM quant_strategy
                WHERE id = ? AND user_id = ?
                """, (rs, rowNum) -> mapStrategy(rs), id, userId);
        return rows.stream().findFirst();
    }

    public List<StrategyRow> findPaperEnabledStrategies() {
        return jdbcTemplate.query("""
                SELECT id, user_id, name, description, strategy_type, code_content, code_sha256,
                       symbols_json, benchmark_code, params_json, fee_config_json, status,
                       latest_run_id, latest_metrics_json, paper_trading_enabled,
                       push_channel_ids_json, paper_state_json, last_signal_date, created_at, updated_at
                FROM quant_strategy
                WHERE paper_trading_enabled = 1
                ORDER BY id ASC
                """, (rs, rowNum) -> mapStrategy(rs));
    }

    public int updatePaperTradingToggle(Long id, Long userId, boolean enabled) {
        return jdbcTemplate.update("""
                UPDATE quant_strategy
                SET paper_trading_enabled = ?,
                    status = CASE WHEN ? = 1 THEN 'PAPER_ACTIVE' ELSE 'VERIFIED' END
                WHERE id = ? AND user_id = ?
                """, enabled ? 1 : 0, enabled ? 1 : 0, id, userId);
    }

    public int updatePaperState(Long id, Long userId, LocalDate lastSignalDate, String paperStateJson) {
        return jdbcTemplate.update("""
                UPDATE quant_strategy
                SET last_signal_date = ?,
                    paper_state_json = ?
                WHERE id = ? AND user_id = ?
                """,
                lastSignalDate == null ? null : Date.valueOf(lastSignalDate),
                paperStateJson,
                id,
                userId);
    }

    public int deleteStrategyByIdAndUser(Long id, Long userId) {
        return jdbcTemplate.update("DELETE FROM quant_strategy WHERE id = ? AND user_id = ?", id, userId);
    }

    public long insertRun(Long strategyId, Long userId, String strategyName,
                          String codeSnapshot, String codeSha256,
                          String symbolsJson, String benchmarkCode,
                          String paramsSnapshotJson, String feeConfigJson,
                          LocalDate startDate, LocalDate endDate,
                          BigDecimal initialCapital, String executionMode,
                          String status, String metricsJson, String resultJson,
                          String errorMessage, int durationMs) {
        String sql = """
                INSERT INTO quant_backtest_run
                    (strategy_id, user_id, strategy_name, code_snapshot, code_sha256,
                     symbols_json, benchmark_code, params_snapshot_json, fee_config_json,
                     start_date, end_date, initial_capital, execution_mode,
                     status, metrics_json, result_json, error_message, duration_ms)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        KeyHolder kh = new GeneratedKeyHolder();
        jdbcTemplate.update(con -> {
            PreparedStatement ps = con.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            if (strategyId == null) {
                ps.setNull(1, Types.BIGINT);
            } else {
                ps.setLong(1, strategyId);
            }
            ps.setLong(2, userId);
            ps.setString(3, strategyName);
            ps.setString(4, codeSnapshot);
            ps.setString(5, codeSha256);
            ps.setString(6, symbolsJson);
            ps.setString(7, benchmarkCode);
            ps.setString(8, paramsSnapshotJson);
            ps.setString(9, feeConfigJson);
            ps.setDate(10, Date.valueOf(startDate));
            ps.setDate(11, Date.valueOf(endDate));
            ps.setBigDecimal(12, initialCapital);
            ps.setString(13, executionMode);
            ps.setString(14, status);
            ps.setString(15, metricsJson);
            ps.setString(16, resultJson);
            ps.setString(17, errorMessage);
            ps.setInt(18, durationMs);
            return ps;
        }, kh);
        Number key = kh.getKey();
        if (key == null) {
            throw new IllegalStateException("写入回测运行记录未返回主键");
        }
        return key.longValue();
    }

    public List<RunRow> findRunsByUser(Long userId, Long strategyId, int limit) {
        int safeLimit = Math.max(1, Math.min(100, limit));
        if (strategyId != null) {
            return jdbcTemplate.query("""
                    SELECT id, strategy_id, user_id, strategy_name, '' AS code_snapshot, code_sha256,
                           symbols_json, benchmark_code, params_snapshot_json, fee_config_json,
                           start_date, end_date, initial_capital, execution_mode,
                           status, metrics_json, NULL AS result_json, error_message, duration_ms, created_at
                    FROM quant_backtest_run
                    WHERE user_id = ? AND strategy_id = ?
                    ORDER BY created_at DESC, id DESC
                    LIMIT """ + " " + safeLimit,
                    (rs, rowNum) -> mapRun(rs), userId, strategyId);
        }
        return jdbcTemplate.query("""
                SELECT id, strategy_id, user_id, strategy_name, '' AS code_snapshot, code_sha256,
                       symbols_json, benchmark_code, params_snapshot_json, fee_config_json,
                       start_date, end_date, initial_capital, execution_mode,
                       status, metrics_json, NULL AS result_json, error_message, duration_ms, created_at
                FROM quant_backtest_run
                WHERE user_id = ?
                ORDER BY created_at DESC, id DESC
                LIMIT """ + " " + safeLimit,
                (rs, rowNum) -> mapRun(rs), userId);
    }

    public Optional<RunRow> findRunByIdAndUser(Long id, Long userId) {
        List<RunRow> rows = jdbcTemplate.query("""
                SELECT id, strategy_id, user_id, strategy_name, code_snapshot, code_sha256,
                       symbols_json, benchmark_code, params_snapshot_json, fee_config_json,
                       start_date, end_date, initial_capital, execution_mode,
                       status, metrics_json, result_json, error_message, duration_ms, created_at
                FROM quant_backtest_run
                WHERE id = ? AND user_id = ?
                """, (rs, rowNum) -> mapRun(rs), id, userId);
        return rows.stream().findFirst();
    }

    private static StrategyRow mapStrategy(ResultSet rs) throws SQLException {
        long latestId = rs.getLong("latest_run_id");
        Long latestRunId = rs.wasNull() ? null : latestId;
        Date lastSigDate = rs.getDate("last_signal_date");
        Timestamp createdTs = rs.getTimestamp("created_at");
        Timestamp updatedTs = rs.getTimestamp("updated_at");
        return new StrategyRow(
                rs.getLong("id"),
                rs.getLong("user_id"),
                rs.getString("name"),
                rs.getString("description"),
                rs.getString("strategy_type"),
                rs.getString("code_content"),
                rs.getString("code_sha256"),
                rs.getString("symbols_json"),
                rs.getString("benchmark_code"),
                rs.getString("params_json"),
                rs.getString("fee_config_json"),
                rs.getString("status"),
                latestRunId,
                rs.getString("latest_metrics_json"),
                rs.getInt("paper_trading_enabled") != 0,
                rs.getString("push_channel_ids_json"),
                rs.getString("paper_state_json"),
                lastSigDate == null ? null : lastSigDate.toLocalDate(),
                createdTs == null ? null : createdTs.toLocalDateTime(),
                updatedTs == null ? null : updatedTs.toLocalDateTime()
        );
    }

    private static RunRow mapRun(ResultSet rs) throws SQLException {
        long sid = rs.getLong("strategy_id");
        Long strategyId = rs.wasNull() ? null : sid;
        Date sd = rs.getDate("start_date");
        Date ed = rs.getDate("end_date");
        Timestamp createdTs = rs.getTimestamp("created_at");
        return new RunRow(
                rs.getLong("id"),
                strategyId,
                rs.getLong("user_id"),
                rs.getString("strategy_name"),
                rs.getString("code_snapshot"),
                rs.getString("code_sha256"),
                rs.getString("symbols_json"),
                rs.getString("benchmark_code"),
                rs.getString("params_snapshot_json"),
                rs.getString("fee_config_json"),
                sd == null ? null : sd.toLocalDate(),
                ed == null ? null : ed.toLocalDate(),
                rs.getBigDecimal("initial_capital"),
                rs.getString("execution_mode"),
                rs.getString("status"),
                rs.getString("metrics_json"),
                rs.getString("result_json"),
                rs.getString("error_message"),
                rs.getInt("duration_ms"),
                createdTs == null ? null : createdTs.toLocalDateTime()
        );
    }
}

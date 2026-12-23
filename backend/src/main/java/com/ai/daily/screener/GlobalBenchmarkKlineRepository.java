package com.ai.daily.screener;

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
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

/**
 * {@code global_benchmark_daily} 全球跨市场日 K 持久层。
 */
@Repository
@RequiredArgsConstructor
public class GlobalBenchmarkKlineRepository {

    private final JdbcTemplate jdbcTemplate;

    public record DailyBarRow(
            String symbol,
            LocalDate tradeDate,
            BigDecimal openPrice,
            BigDecimal highPrice,
            BigDecimal lowPrice,
            BigDecimal closePrice,
            BigDecimal volume,
            BigDecimal pctChange,
            String source,
            LocalDateTime fetchedAt
    ) {}

    private static final String INSERT_PREFIX =
            "INSERT INTO global_benchmark_daily "
                    + "(symbol, trade_date, open_price, high_price, low_price, close_price, "
                    + "volume, pct_change, source, fetched_at) VALUES ";

    private static final String ON_DUPLICATE_SUFFIX =
            " ON DUPLICATE KEY UPDATE "
                    + "open_price = VALUES(open_price), "
                    + "high_price = VALUES(high_price), "
                    + "low_price = VALUES(low_price), "
                    + "close_price = VALUES(close_price), "
                    + "volume = COALESCE(VALUES(volume), volume), "
                    + "pct_change = COALESCE(VALUES(pct_change), pct_change), "
                    + "source = VALUES(source), "
                    + "fetched_at = VALUES(fetched_at)";

    public int batchUpsert(List<DailyBarRow> rows) {
        if (rows == null || rows.isEmpty()) return 0;
        List<DailyBarRow> valid = new ArrayList<>(rows.size());
        for (DailyBarRow r : rows) {
            if (r == null || r.symbol() == null || r.tradeDate() == null) continue;
            if (r.openPrice() == null || r.highPrice() == null || r.lowPrice() == null || r.closePrice() == null) continue;
            if (r.openPrice().signum() <= 0 || r.highPrice().signum() <= 0
                    || r.lowPrice().signum() <= 0 || r.closePrice().signum() <= 0) continue;
            valid.add(r);
        }
        if (valid.isEmpty()) return 0;

        // 多行批量 INSERT（每次 500 行），避免在未开启 rewriteBatchedStatements 时触发数万次单条往返与 fsync
        int chunkSize = 500;
        for (int start = 0; start < valid.size(); start += chunkSize) {
            List<DailyBarRow> chunk = valid.subList(start, Math.min(start + chunkSize, valid.size()));
            StringBuilder sql = new StringBuilder(INSERT_PREFIX.length() + chunk.size() * 24 + ON_DUPLICATE_SUFFIX.length());
            sql.append(INSERT_PREFIX);
            for (int i = 0; i < chunk.size(); i++) {
                if (i > 0) sql.append(',');
                sql.append("(?,?,?,?,?,?,?,?,?,?)");
            }
            sql.append(ON_DUPLICATE_SUFFIX);

            jdbcTemplate.update(sql.toString(), ps -> {
                int idx = 1;
                for (DailyBarRow r : chunk) {
                    ps.setString(idx++, r.symbol());
                    ps.setDate(idx++, Date.valueOf(r.tradeDate()));
                    ps.setBigDecimal(idx++, r.openPrice());
                    ps.setBigDecimal(idx++, r.highPrice());
                    ps.setBigDecimal(idx++, r.lowPrice());
                    ps.setBigDecimal(idx++, r.closePrice());
                    if (r.volume() != null) {
                        ps.setBigDecimal(idx++, r.volume());
                    } else {
                        ps.setNull(idx++, java.sql.Types.DECIMAL);
                    }
                    if (r.pctChange() != null) {
                        ps.setBigDecimal(idx++, r.pctChange());
                    } else {
                        ps.setNull(idx++, java.sql.Types.DECIMAL);
                    }
                    ps.setString(idx++, r.source());
                    ps.setTimestamp(idx++, Timestamp.valueOf(r.fetchedAt() != null ? r.fetchedAt() : LocalDateTime.now()));
                }
            });
        }
        return valid.size();
    }

    /** 按交易日升序返回最近 {@code limit} 根日 K。 */
    public List<DailyBarRow> findRecentAsc(String symbol, int limit) {
        int safe = Math.max(1, Math.min(limit, 15_000));
        List<DailyBarRow> desc = jdbcTemplate.query(
                "SELECT symbol, trade_date, open_price, high_price, low_price, close_price, "
                        + "volume, pct_change, source, fetched_at "
                        + "FROM global_benchmark_daily WHERE symbol = ? "
                        + "ORDER BY trade_date DESC LIMIT ?",
                (rs, i) -> mapRow(rs), symbol, safe);
        List<DailyBarRow> asc = new ArrayList<>(desc);
        Collections.reverse(asc);
        return asc;
    }

    /** 按交易日升序返回该指标已存储的全部历史日 K。 */
    public List<DailyBarRow> findAllAsc(String symbol) {
        return jdbcTemplate.query(
                "SELECT symbol, trade_date, open_price, high_price, low_price, close_price, "
                        + "volume, pct_change, source, fetched_at "
                        + "FROM global_benchmark_daily WHERE symbol = ? "
                        + "ORDER BY trade_date ASC",
                (rs, i) -> mapRow(rs), symbol);
    }

    public int countBySymbol(String symbol) {
        Integer n = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM global_benchmark_daily WHERE symbol = ?",
                Integer.class, symbol);
        return n == null ? 0 : n;
    }

    public long countAll() {
        Long n = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM global_benchmark_daily", Long.class);
        return n == null ? 0L : n;
    }

    public Optional<LocalDate> findLatestTradeDate(String symbol) {
        List<Date> dates = jdbcTemplate.query(
                "SELECT MAX(trade_date) AS d FROM global_benchmark_daily WHERE symbol = ?",
                (rs, i) -> rs.getDate("d"), symbol);
        if (dates.isEmpty() || dates.get(0) == null) return Optional.empty();
        return Optional.of(dates.get(0).toLocalDate());
    }

    private static DailyBarRow mapRow(ResultSet rs) throws SQLException {
        Date td = rs.getDate("trade_date");
        Timestamp fa = rs.getTimestamp("fetched_at");
        return new DailyBarRow(
                rs.getString("symbol"),
                td == null ? LocalDate.now() : td.toLocalDate(),
                rs.getBigDecimal("open_price"),
                rs.getBigDecimal("high_price"),
                rs.getBigDecimal("low_price"),
                rs.getBigDecimal("close_price"),
                rs.getBigDecimal("volume"),
                rs.getBigDecimal("pct_change"),
                rs.getString("source"),
                fa == null ? LocalDateTime.now() : fa.toLocalDateTime());
    }
}

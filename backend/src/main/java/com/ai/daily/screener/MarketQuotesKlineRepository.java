package com.ai.daily.screener;

import com.ai.daily.screener.GlobalBenchmarkKlineRepository.DailyBarRow;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code market_quotes_kline_daily} 市场行情全历史前复权日 K 持久层（ADR-041）。
 *
 * <p>独立于 {@code md_price_daily}（不触碰数仓单源锁），统一以腾讯标准符号（如 {@code sh510300} / {@code sz159915}）
 * 持久化完整前复权 OHLCV 日 K，供「市场行情」看盘秒开、盘中实时叠加与每日收盘后自动增量落库。
 */
@Repository
@RequiredArgsConstructor
public class MarketQuotesKlineRepository {

    private final JdbcTemplate jdbcTemplate;

    public record SymbolStats(String symbol, int barCount, LocalDate earliestDate, LocalDate latestDate) {}

    private static final String INSERT_PREFIX =
            "INSERT INTO market_quotes_kline_daily "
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

    public int batchUpsert(String symbol, List<DailyBarRow> rows) {
        if (symbol == null || symbol.isBlank() || rows == null || rows.isEmpty()) return 0;
        String sym = symbol.trim().toLowerCase();
        List<DailyBarRow> valid = new ArrayList<>(rows.size());
        for (DailyBarRow r : rows) {
            if (r == null || r.tradeDate() == null) continue;
            if (r.openPrice() == null || r.highPrice() == null || r.lowPrice() == null || r.closePrice() == null) {
                continue;
            }
            if (r.openPrice().signum() <= 0 || r.highPrice().signum() <= 0
                    || r.lowPrice().signum() <= 0 || r.closePrice().signum() <= 0) {
                continue;
            }
            valid.add(r);
        }
        if (valid.isEmpty()) return 0;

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
                    ps.setString(idx++, sym);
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
                    ps.setString(idx++, r.source() == null || r.source().isBlank() ? "tencent-qfq-kline" : r.source());
                    ps.setTimestamp(idx++, Timestamp.valueOf(r.fetchedAt() != null ? r.fetchedAt() : LocalDateTime.now()));
                }
            });
        }
        return valid.size();
    }

    /** 检测到分红/拆分导致前复权基准漂移时，事务内整只重写，彻底杜绝除权日断层。 */
    @Transactional
    public int replaceSymbolBars(String symbol, List<DailyBarRow> rows) {
        if (symbol == null || symbol.isBlank() || rows == null || rows.isEmpty()) return 0;
        String sym = symbol.trim().toLowerCase();
        jdbcTemplate.update("DELETE FROM market_quotes_kline_daily WHERE symbol = ?", sym);
        return batchUpsert(sym, rows);
    }

    /** 按交易日升序返回该标的已持久化的全部前复权日 K，并把展示代码写入行对象。 */
    public List<DailyBarRow> findAllAsc(String symbol, String displaySymbol) {
        if (symbol == null || symbol.isBlank()) return List.of();
        String sym = symbol.trim().toLowerCase();
        String outSym = (displaySymbol == null || displaySymbol.isBlank()) ? sym : displaySymbol;
        return jdbcTemplate.query(
                "SELECT trade_date, open_price, high_price, low_price, close_price, "
                        + "volume, pct_change, source, fetched_at "
                        + "FROM market_quotes_kline_daily WHERE symbol = ? "
                        + "ORDER BY trade_date ASC",
                (rs, i) -> mapRow(rs, outSym), sym);
    }

    /** 按交易日升序返回该标的从 {@code fromDate} 起已持久化的前复权日 K。 */
    public List<DailyBarRow> findFromAsc(String symbol, LocalDate fromDate, String displaySymbol) {
        if (symbol == null || symbol.isBlank()) return List.of();
        if (fromDate == null) return findAllAsc(symbol, displaySymbol);
        String sym = symbol.trim().toLowerCase();
        String outSym = (displaySymbol == null || displaySymbol.isBlank()) ? sym : displaySymbol;
        return jdbcTemplate.query(
                "SELECT trade_date, open_price, high_price, low_price, close_price, "
                        + "volume, pct_change, source, fetched_at "
                        + "FROM market_quotes_kline_daily WHERE symbol = ? AND trade_date >= ? "
                        + "ORDER BY trade_date ASC",
                (rs, i) -> mapRow(rs, outSym), sym, Date.valueOf(fromDate));
    }

    /** 批量按交易日升序读取多只标的从 {@code fromDate} 起的前复权日 K（单次 SQL 零 N+1）。 */
    public Map<String, List<DailyBarRow>> findFromBatchAsc(Collection<String> symbols, LocalDate fromDate) {
        if (symbols == null || symbols.isEmpty()) return Map.of();
        List<String> clean = symbols.stream()
                .filter(s -> s != null && !s.isBlank())
                .map(s -> s.trim().toLowerCase())
                .distinct()
                .toList();
        if (clean.isEmpty()) return Map.of();

        Map<String, List<DailyBarRow>> out = new LinkedHashMap<>();
        int chunkSize = 80;
        for (int start = 0; start < clean.size(); start += chunkSize) {
            List<String> chunk = clean.subList(start, Math.min(start + chunkSize, clean.size()));
            String placeholders = String.join(",", Collections.nCopies(chunk.size(), "?"));
            List<Object> args = new ArrayList<>(chunk.size() + 1);
            args.addAll(chunk);
            String sql;
            if (fromDate != null) {
                args.add(Date.valueOf(fromDate));
                sql = "SELECT symbol, trade_date, open_price, high_price, low_price, close_price, "
                        + "volume, pct_change, source, fetched_at "
                        + "FROM market_quotes_kline_daily WHERE symbol IN (" + placeholders + ") "
                        + "AND trade_date >= ? ORDER BY symbol ASC, trade_date ASC";
            } else {
                sql = "SELECT symbol, trade_date, open_price, high_price, low_price, close_price, "
                        + "volume, pct_change, source, fetched_at "
                        + "FROM market_quotes_kline_daily WHERE symbol IN (" + placeholders + ") "
                        + "ORDER BY symbol ASC, trade_date ASC";
            }
            jdbcTemplate.query(sql, rs -> {
                String sym = rs.getString("symbol");
                if (sym == null) return;
                String key = sym.toLowerCase();
                out.computeIfAbsent(key, k -> new ArrayList<>()).add(mapRow(rs, key));
            }, args.toArray());
        }
        return out;
    }

    /** 按交易日升序返回指定标的集合在持久化表中的所有去重交易日（供板块复盘日历与轮动滑窗使用）。 */
    public List<LocalDate> findDistinctTradeDatesAsc(Collection<String> symbols) {
        if (symbols == null || symbols.isEmpty()) return List.of();
        List<String> clean = symbols.stream()
                .filter(s -> s != null && !s.isBlank())
                .map(s -> s.trim().toLowerCase())
                .distinct()
                .toList();
        if (clean.isEmpty()) return List.of();
        String placeholders = String.join(",", Collections.nCopies(clean.size(), "?"));
        String sql = "SELECT DISTINCT trade_date FROM market_quotes_kline_daily "
                + "WHERE symbol IN (" + placeholders + ") ORDER BY trade_date ASC";
        return jdbcTemplate.query(sql, (rs, i) -> {
            Date d = rs.getDate("trade_date");
            return d == null ? null : d.toLocalDate();
        }, clean.toArray()).stream().filter(d -> d != null).toList();
    }

    /** 批量按交易日升序读取多只标的在闭区间 {@code [fromDate, toDate]} 内的前复权日 K（单批零 N+1）。 */
    public Map<String, List<DailyBarRow>> findBetweenBatchAsc(
            Collection<String> symbols, LocalDate fromDate, LocalDate toDate) {
        if (symbols == null || symbols.isEmpty() || fromDate == null || toDate == null || fromDate.isAfter(toDate)) {
            return Map.of();
        }
        List<String> clean = symbols.stream()
                .filter(s -> s != null && !s.isBlank())
                .map(s -> s.trim().toLowerCase())
                .distinct()
                .toList();
        if (clean.isEmpty()) return Map.of();

        Map<String, List<DailyBarRow>> out = new LinkedHashMap<>();
        int chunkSize = 80;
        for (int start = 0; start < clean.size(); start += chunkSize) {
            List<String> chunk = clean.subList(start, Math.min(start + chunkSize, clean.size()));
            String placeholders = String.join(",", Collections.nCopies(chunk.size(), "?"));
            List<Object> args = new ArrayList<>(chunk.size() + 2);
            args.addAll(chunk);
            args.add(Date.valueOf(fromDate));
            args.add(Date.valueOf(toDate));
            String sql = "SELECT symbol, trade_date, open_price, high_price, low_price, close_price, "
                    + "volume, pct_change, source, fetched_at "
                    + "FROM market_quotes_kline_daily WHERE symbol IN (" + placeholders + ") "
                    + "AND trade_date BETWEEN ? AND ? ORDER BY symbol ASC, trade_date ASC";
            jdbcTemplate.query(sql, rs -> {
                String sym = rs.getString("symbol");
                if (sym == null) return;
                String key = sym.toLowerCase();
                out.computeIfAbsent(key, k -> new ArrayList<>()).add(mapRow(rs, key));
            }, args.toArray());
        }
        return out;
    }

    /** 倒序读取最近 N 根已落库日 K，供增量追平时核对除权前复权漂移。 */
    public List<DailyBarRow> findRecentDesc(String symbol, int limit) {
        if (symbol == null || symbol.isBlank()) return List.of();
        String sym = symbol.trim().toLowerCase();
        int safe = Math.max(1, Math.min(limit, 500));
        return jdbcTemplate.query(
                "SELECT trade_date, open_price, high_price, low_price, close_price, "
                        + "volume, pct_change, source, fetched_at "
                        + "FROM market_quotes_kline_daily WHERE symbol = ? "
                        + "ORDER BY trade_date DESC LIMIT ?",
                (rs, i) -> mapRow(rs, sym), sym, safe);
    }

    /** 汇总表中全部已持久化标的的根数与起止日期（单次 GROUP BY 查询）。 */
    public Map<String, SymbolStats> loadAllSymbolStats() {
        List<SymbolStats> list = jdbcTemplate.query(
                "SELECT symbol, COUNT(*) AS cnt, MIN(trade_date) AS min_d, MAX(trade_date) AS max_d "
                        + "FROM market_quotes_kline_daily GROUP BY symbol",
                (rs, i) -> {
                    Date minD = rs.getDate("min_d");
                    Date maxD = rs.getDate("max_d");
                    return new SymbolStats(
                            rs.getString("symbol"),
                            rs.getInt("cnt"),
                            minD == null ? null : minD.toLocalDate(),
                            maxD == null ? null : maxD.toLocalDate());
                });
        Map<String, SymbolStats> out = new LinkedHashMap<>(list.size());
        for (SymbolStats s : list) {
            if (s.symbol() != null) {
                out.put(s.symbol().toLowerCase(), s);
            }
        }
        return out;
    }

    /** 读取用户云端持仓表里所有去重后的标的代码与资产类型，供收盘同步一并覆盖。 */
    public List<String> findPortfolioTencentSymbols() {
        try {
            return jdbcTemplate.query(
                    "SELECT DISTINCT raw_code, market FROM user_portfolio_holding WHERE shares > 0",
                    (rs, i) -> {
                        String raw = rs.getString("raw_code");
                        String mkt = rs.getString("market");
                        if (raw == null || !raw.trim().matches("\\d{6}")) return null;
                        String clean = raw.trim();
                        String m = (mkt == null || mkt.isBlank())
                                ? com.ai.daily.warehouse.InstrumentCode.guessMarket(clean)
                                : mkt.trim().toUpperCase();
                        if ("SH".equals(m) || "SZ".equals(m) || "BJ".equals(m)) {
                            return m.toLowerCase() + clean;
                        }
                        return null;
                    }).stream().filter(s -> s != null && !s.isBlank()).distinct().toList();
        } catch (Exception e) {
            return List.of();
        }
    }

    /** 读取用户云端自选/重点关注池里去重后的 6 位 A 股与 ETF 代码，供收盘日 K 持久化同步一并覆盖。 */
    public List<String> findWatchlistTencentSymbols() {
        try {
            return jdbcTemplate.query(
                    "SELECT DISTINCT raw_code FROM user_watchlist_item",
                    (rs, i) -> {
                        String raw = rs.getString("raw_code");
                        if (raw == null || !raw.trim().matches("\\d{6}")) return null;
                        String clean = raw.trim();
                        String m = com.ai.daily.warehouse.InstrumentCode.guessMarket(clean);
                        if ("SH".equals(m) || "SZ".equals(m) || "BJ".equals(m)) {
                            return m.toLowerCase() + clean;
                        }
                        return null;
                    }).stream().filter(s -> s != null && !s.isBlank()).distinct().toList();
        } catch (Exception e) {
            return List.of();
        }
    }

    public long countAll() {
        Long n = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM market_quotes_kline_daily", Long.class);
        return n == null ? 0L : n;
    }

    private static DailyBarRow mapRow(ResultSet rs, String displaySymbol) throws SQLException {
        Date td = rs.getDate("trade_date");
        Timestamp fa = rs.getTimestamp("fetched_at");
        return new DailyBarRow(
                displaySymbol,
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

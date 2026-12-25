package com.ai.daily.screener;

import com.ai.daily.screener.SectorMoneyFlowRules.DailySectorRow;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * {@code market_sector_moneyflow_daily} 持久化仓库（MySQL 8，幂等 Upsert）。
 */
@Slf4j
@Repository
@RequiredArgsConstructor
public class SectorMoneyFlowRepository {

    private static final String UPSERT_SQL = """
            INSERT INTO market_sector_moneyflow_daily (
                trade_date, sector_code, sector_name,
                inflow_amount, outflow_amount, net_amount,
                net_ratio_pct, pct_change,
                leader_symbol, leader_name, leader_pct_change,
                source, captured_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON DUPLICATE KEY UPDATE
                sector_name = VALUES(sector_name),
                inflow_amount = VALUES(inflow_amount),
                outflow_amount = VALUES(outflow_amount),
                net_amount = VALUES(net_amount),
                net_ratio_pct = VALUES(net_ratio_pct),
                pct_change = VALUES(pct_change),
                leader_symbol = VALUES(leader_symbol),
                leader_name = VALUES(leader_name),
                leader_pct_change = VALUES(leader_pct_change),
                source = VALUES(source),
                captured_at = VALUES(captured_at)
            """;

    private static final RowMapper<DailySectorRow> ROW_MAPPER = (rs, rowNum) -> {
        Date d = rs.getDate("trade_date");
        Timestamp ts = rs.getTimestamp("captured_at");
        return new DailySectorRow(
                d == null ? null : d.toLocalDate(),
                rs.getString("sector_code"),
                rs.getString("sector_name"),
                rs.getBigDecimal("inflow_amount"),
                rs.getBigDecimal("outflow_amount"),
                rs.getBigDecimal("net_amount"),
                rs.getBigDecimal("net_ratio_pct"),
                rs.getBigDecimal("pct_change"),
                rs.getString("leader_symbol"),
                rs.getString("leader_name"),
                rs.getBigDecimal("leader_pct_change"),
                rs.getString("source"),
                ts == null ? null : ts.toLocalDateTime()
        );
    };

    private final JdbcTemplate jdbcTemplate;

    public int batchUpsert(List<DailySectorRow> rows) {
        if (rows == null || rows.isEmpty()) return 0;
        List<Object[]> batchArgs = new ArrayList<>(rows.size());
        for (DailySectorRow r : rows) {
            LocalDateTime captured = r.capturedAt() == null ? LocalDateTime.now() : r.capturedAt();
            batchArgs.add(new Object[]{
                    Date.valueOf(r.tradeDate()),
                    r.sectorCode(),
                    r.sectorName(),
                    r.inflowAmount(),
                    r.outflowAmount(),
                    r.netAmount(),
                    r.netRatioPct(),
                    r.pctChange(),
                    r.leaderSymbol(),
                    r.leaderName(),
                    r.leaderPctChange(),
                    r.source() == null ? SectorMoneyFlowClient.PROVIDER_SINA_MONEYFLOW : r.source(),
                    Timestamp.valueOf(captured)
            });
        }
        jdbcTemplate.batchUpdate(UPSERT_SQL, batchArgs);
        return rows.size();
    }

    public List<LocalDate> findRecentArchivedDates(int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 1000));
        try {
            return jdbcTemplate.query(
                    "SELECT DISTINCT trade_date FROM market_sector_moneyflow_daily ORDER BY trade_date DESC LIMIT ?",
                    (rs, rowNum) -> rs.getDate(1).toLocalDate(),
                    safeLimit
            );
        } catch (DataAccessException e) {
            log.warn("读取板块资金流历史交易日列表失败：{}", e.getMessage());
            return List.of();
        }
    }

    public boolean hasDate(LocalDate tradeDate) {
        if (tradeDate == null) return false;
        try {
            Integer cnt = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM market_sector_moneyflow_daily WHERE trade_date = ?",
                    Integer.class,
                    Date.valueOf(tradeDate)
            );
            return cnt != null && cnt > 0;
        } catch (DataAccessException e) {
            log.warn("检查板块资金流归档日期 {} 失败：{}", tradeDate, e.getMessage());
            return false;
        }
    }

    public List<DailySectorRow> findByTradeDate(LocalDate tradeDate) {
        if (tradeDate == null) return List.of();
        try {
            return jdbcTemplate.query(
                    """
                    SELECT trade_date, sector_code, sector_name,
                           inflow_amount, outflow_amount, net_amount,
                           net_ratio_pct, pct_change,
                           leader_symbol, leader_name, leader_pct_change,
                           source, captured_at
                    FROM market_sector_moneyflow_daily
                    WHERE trade_date = ?
                    ORDER BY net_amount DESC
                    """,
                    ROW_MAPPER,
                    Date.valueOf(tradeDate)
            );
        } catch (DataAccessException e) {
            log.warn("按日期读取板块资金流失败 date={}：{}", tradeDate, e.getMessage());
            return List.of();
        }
    }

    /**
     * 读取 {@code trade_date <= endDate} 最近 {@code distinctDateLimit} 个已归档交易日的全部行业记录（按日期升序）。
     */
    public List<DailySectorRow> findRowsUpToDate(LocalDate endDate, int distinctDateLimit) {
        if (endDate == null) return List.of();
        int safeLimit = Math.max(1, Math.min(distinctDateLimit, 60));
        try {
            List<LocalDate> dates = jdbcTemplate.query(
                    """
                    SELECT DISTINCT trade_date
                    FROM market_sector_moneyflow_daily
                    WHERE trade_date <= ?
                    ORDER BY trade_date DESC
                    LIMIT ?
                    """,
                    (rs, rowNum) -> rs.getDate(1).toLocalDate(),
                    Date.valueOf(endDate),
                    safeLimit
            );
            if (dates.isEmpty()) return List.of();
            LocalDate startDate = dates.get(dates.size() - 1);
            return jdbcTemplate.query(
                    """
                    SELECT trade_date, sector_code, sector_name,
                           inflow_amount, outflow_amount, net_amount,
                           net_ratio_pct, pct_change,
                           leader_symbol, leader_name, leader_pct_change,
                           source, captured_at
                    FROM market_sector_moneyflow_daily
                    WHERE trade_date >= ? AND trade_date <= ?
                    ORDER BY trade_date ASC, net_amount DESC
                    """,
                    ROW_MAPPER,
                    Date.valueOf(startDate),
                    Date.valueOf(endDate)
            );
        } catch (DataAccessException e) {
            log.warn("读取板块资金流多日历史窗口失败 endDate={}：{}", endDate, e.getMessage());
            return List.of();
        }
    }

    /** 读取指定行业板块最近 N 个已归档交易日的历史序列（按日期升序）。 */
    public List<DailySectorRow> findSectorHistory(String sectorCode, int limit) {
        if (sectorCode == null || sectorCode.isBlank()) return List.of();
        int safeLimit = Math.max(1, Math.min(limit, 120));
        try {
            List<DailySectorRow> desc = jdbcTemplate.query(
                    """
                    SELECT trade_date, sector_code, sector_name,
                           inflow_amount, outflow_amount, net_amount,
                           net_ratio_pct, pct_change,
                           leader_symbol, leader_name, leader_pct_change,
                           source, captured_at
                    FROM market_sector_moneyflow_daily
                    WHERE sector_code = ?
                    ORDER BY trade_date DESC
                    LIMIT ?
                    """,
                    ROW_MAPPER,
                    sectorCode.trim(),
                    safeLimit
            );
            List<DailySectorRow> asc = new ArrayList<>(desc);
            Collections.reverse(asc);
            return asc;
        } catch (DataAccessException e) {
            log.warn("读取单板块资金流历史失败 sector={}：{}", sectorCode, e.getMessage());
            return List.of();
        }
    }
}

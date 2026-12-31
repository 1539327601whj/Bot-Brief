package com.ai.daily.marketflow;

import com.ai.daily.marketflow.MarketFlowClient.DailyMarginBar;
import com.ai.daily.marketflow.MarketFlowClient.DailySouthboundBar;
import com.ai.daily.marketflow.MarketFlowClient.DailyTurnoverBar;
import com.ai.daily.marketflow.MarketFlowClient.ExchangeEtfShareRow;
import com.ai.daily.marketflow.MarketFlowDTO.EtfShareFlowRow;
import com.ai.daily.marketflow.MarketFlowDTO.MarketFlowRow;
import com.ai.daily.marketflow.MarketFlowDTO.SectorFlowRecord;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 「每日成交量与真实资金流账本」持久层。
 *
 * <p>写侧严格采用 {@code COALESCE(VALUES(col), col)} 幂等合并：各独立数据源按各自节奏落库，
 * 互不抹除其他口径列；所有缺失值保持 {@code NULL}。
 */
@Slf4j
@Repository
@RequiredArgsConstructor
public class MarketFlowRepository {

    private static final int BATCH_SIZE = 200;

    private final JdbcTemplate jdbc;

    // =========================================================================
    // 1. market_flow_daily 读写
    // =========================================================================

    public int upsertTurnoverBars(List<DailyTurnoverBar> bars, String source) {
        if (bars == null || bars.isEmpty()) return 0;
        String sql = """
                INSERT INTO market_flow_daily (
                    trade_date, sh_amount, sz_amount, bj_amount, total_amount,
                    sh_volume, sz_volume, total_volume,
                    sh_close, sh_pct_change, sz_close, sz_pct_change, turnover_source
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON DUPLICATE KEY UPDATE
                    sh_amount = COALESCE(VALUES(sh_amount), sh_amount),
                    sz_amount = COALESCE(VALUES(sz_amount), sz_amount),
                    bj_amount = COALESCE(VALUES(bj_amount), bj_amount),
                    total_amount = COALESCE(VALUES(total_amount), total_amount),
                    sh_volume = COALESCE(VALUES(sh_volume), sh_volume),
                    sz_volume = COALESCE(VALUES(sz_volume), sz_volume),
                    total_volume = COALESCE(VALUES(total_volume), total_volume),
                    sh_close = COALESCE(VALUES(sh_close), sh_close),
                    sh_pct_change = COALESCE(VALUES(sh_pct_change), sh_pct_change),
                    sz_close = COALESCE(VALUES(sz_close), sz_close),
                    sz_pct_change = COALESCE(VALUES(sz_pct_change), sz_pct_change),
                    turnover_source = COALESCE(VALUES(turnover_source), turnover_source)
                """;
        List<Object[]> args = new ArrayList<>(bars.size());
        for (DailyTurnoverBar b : bars) {
            args.add(new Object[]{
                    Date.valueOf(b.tradeDate()),
                    b.shAmount(), b.szAmount(), b.bjAmount(), b.totalAmount(),
                    b.shVolume(), b.szVolume(), b.totalVolume(),
                    b.shClose(), b.shPctChange(), b.szClose(), b.szPctChange(),
                    source
            });
        }
        batchExecute(sql, args);
        return bars.size();
    }

    public void upsertBreadth(
            LocalDate tradeDate,
            @Nullable Integer upCount,
            @Nullable Integer downCount,
            @Nullable Integer flatCount,
            @Nullable BigDecimal mainNetInflow,
            String source) {
        if (tradeDate == null) return;
        if (upCount == null && downCount == null && flatCount == null && mainNetInflow == null) return;
        jdbc.update("""
                INSERT INTO market_flow_daily (
                    trade_date, up_count, down_count, flat_count, main_net_inflow, breadth_source
                ) VALUES (?, ?, ?, ?, ?, ?)
                ON DUPLICATE KEY UPDATE
                    up_count = COALESCE(VALUES(up_count), up_count),
                    down_count = COALESCE(VALUES(down_count), down_count),
                    flat_count = COALESCE(VALUES(flat_count), flat_count),
                    main_net_inflow = COALESCE(VALUES(main_net_inflow), main_net_inflow),
                    breadth_source = COALESCE(VALUES(breadth_source), breadth_source)
                """, Date.valueOf(tradeDate), upCount, downCount, flatCount, mainNetInflow, source);
    }

    /** 仅在涨跌家数为空时批量回填，绝不覆盖已有的权威全市场三市统计。 */
    public int batchBackfillBreadthIfNull(Map<LocalDate, int[]> prefetchBreadth, String source) {
        if (prefetchBreadth == null || prefetchBreadth.isEmpty()) return 0;
        String sql = """
                INSERT INTO market_flow_daily (
                    trade_date, up_count, down_count, flat_count, main_net_inflow, breadth_source
                ) VALUES (?, ?, ?, ?, NULL, ?)
                ON DUPLICATE KEY UPDATE
                    up_count = COALESCE(up_count, VALUES(up_count)),
                    down_count = COALESCE(down_count, VALUES(down_count)),
                    flat_count = COALESCE(flat_count, VALUES(flat_count)),
                    breadth_source = COALESCE(breadth_source, VALUES(breadth_source))
                """;
        List<Object[]> args = new ArrayList<>();
        for (Map.Entry<LocalDate, int[]> e : prefetchBreadth.entrySet()) {
            int[] cnts = e.getValue();
            if (e.getKey() != null && cnts != null && cnts.length >= 3 && cnts[0] + cnts[1] + cnts[2] > 0) {
                args.add(new Object[]{Date.valueOf(e.getKey()), cnts[0], cnts[1], cnts[2], source});
            }
        }
        if (args.isEmpty()) return 0;
        batchExecute(sql, args);
        return args.size();
    }

    public int upsertMarginBars(List<DailyMarginBar> bars, String source) {
        if (bars == null || bars.isEmpty()) return 0;
        String sql = """
                INSERT INTO market_flow_daily (
                    trade_date, margin_balance, margin_finance_balance, margin_short_balance,
                    margin_buy_amount, margin_repay_amount, margin_net_buy, margin_source
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                ON DUPLICATE KEY UPDATE
                    margin_balance = COALESCE(VALUES(margin_balance), margin_balance),
                    margin_finance_balance = COALESCE(VALUES(margin_finance_balance), margin_finance_balance),
                    margin_short_balance = COALESCE(VALUES(margin_short_balance), margin_short_balance),
                    margin_buy_amount = COALESCE(VALUES(margin_buy_amount), margin_buy_amount),
                    margin_repay_amount = COALESCE(VALUES(margin_repay_amount), margin_repay_amount),
                    margin_net_buy = COALESCE(VALUES(margin_net_buy), margin_net_buy),
                    margin_source = COALESCE(VALUES(margin_source), margin_source)
                """;
        List<Object[]> args = new ArrayList<>(bars.size());
        for (DailyMarginBar b : bars) {
            args.add(new Object[]{
                    Date.valueOf(b.tradeDate()),
                    b.marginBalance(), b.financeBalance(), b.shortBalance(),
                    b.buyAmount(), b.repayAmount(), b.netBuy(),
                    source
            });
        }
        batchExecute(sql, args);
        return bars.size();
    }

    public int upsertSouthboundBars(List<DailySouthboundBar> bars, String source) {
        if (bars == null || bars.isEmpty()) return 0;
        String sql = """
                INSERT INTO market_flow_daily (
                    trade_date, southbound_net_inflow, southbound_sh_net,
                    southbound_sz_net, southbound_deal_amount, southbound_source
                ) VALUES (?, ?, ?, ?, ?, ?)
                ON DUPLICATE KEY UPDATE
                    southbound_net_inflow = COALESCE(VALUES(southbound_net_inflow), southbound_net_inflow),
                    southbound_sh_net = COALESCE(VALUES(southbound_sh_net), southbound_sh_net),
                    southbound_sz_net = COALESCE(VALUES(southbound_sz_net), southbound_sz_net),
                    southbound_deal_amount = COALESCE(VALUES(southbound_deal_amount), southbound_deal_amount),
                    southbound_source = COALESCE(VALUES(southbound_source), southbound_source)
                """;
        List<Object[]> args = new ArrayList<>(bars.size());
        for (DailySouthboundBar b : bars) {
            args.add(new Object[]{
                    Date.valueOf(b.tradeDate()),
                    b.totalNetHkd(), b.shNetHkd(), b.szNetHkd(), b.totalDealHkd(),
                    source
            });
        }
        batchExecute(sql, args);
        return bars.size();
    }

    public List<MarketFlowRow> findRecentMarketDays(int limit) {
        int safe = Math.max(1, Math.min(limit, 5000));
        List<MarketFlowRow> desc = jdbc.query("""
                SELECT trade_date, sh_amount, sz_amount, bj_amount, total_amount,
                       sh_volume, sz_volume, total_volume,
                       sh_close, sh_pct_change, sz_close, sz_pct_change,
                       up_count, down_count, flat_count, main_net_inflow,
                       margin_balance, margin_finance_balance, margin_short_balance,
                       margin_buy_amount, margin_repay_amount, margin_net_buy,
                       southbound_net_inflow, southbound_sh_net, southbound_sz_net, southbound_deal_amount,
                       turnover_source, breadth_source, margin_source, southbound_source
                FROM market_flow_daily
                ORDER BY trade_date DESC
                LIMIT ?
                """, (rs, i) -> new MarketFlowRow(
                rs.getObject("trade_date", LocalDate.class),
                rs.getBigDecimal("sh_amount"),
                rs.getBigDecimal("sz_amount"),
                rs.getBigDecimal("bj_amount"),
                rs.getBigDecimal("total_amount"),
                rs.getBigDecimal("sh_volume"),
                rs.getBigDecimal("sz_volume"),
                rs.getBigDecimal("total_volume"),
                rs.getBigDecimal("sh_close"),
                rs.getBigDecimal("sh_pct_change"),
                rs.getBigDecimal("sz_close"),
                rs.getBigDecimal("sz_pct_change"),
                getNullableInt(rs, "up_count"),
                getNullableInt(rs, "down_count"),
                getNullableInt(rs, "flat_count"),
                rs.getBigDecimal("main_net_inflow"),
                rs.getBigDecimal("margin_balance"),
                rs.getBigDecimal("margin_finance_balance"),
                rs.getBigDecimal("margin_short_balance"),
                rs.getBigDecimal("margin_buy_amount"),
                rs.getBigDecimal("margin_repay_amount"),
                rs.getBigDecimal("margin_net_buy"),
                rs.getBigDecimal("southbound_net_inflow"),
                rs.getBigDecimal("southbound_sh_net"),
                rs.getBigDecimal("southbound_sz_net"),
                rs.getBigDecimal("southbound_deal_amount"),
                rs.getString("turnover_source"),
                rs.getString("breadth_source"),
                rs.getString("margin_source"),
                rs.getString("southbound_source")
        ), safe);
        Collections.reverse(desc);
        return desc;
    }

    public int countMarketDaysWithTurnover() {
        Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM market_flow_daily WHERE total_amount IS NOT NULL", Integer.class);
        return n == null ? 0 : n;
    }

    public int countMarketDaysWithMargin() {
        Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM market_flow_daily WHERE margin_balance IS NOT NULL", Integer.class);
        return n == null ? 0 : n;
    }

    public int countMarketDaysWithSouthbound() {
        Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM market_flow_daily WHERE southbound_net_inflow IS NOT NULL", Integer.class);
        return n == null ? 0 : n;
    }

    @Nullable
    public LocalDate findLatestTurnoverDate() {
        return jdbc.queryForObject(
                "SELECT MAX(trade_date) FROM market_flow_daily WHERE total_amount IS NOT NULL",
                LocalDate.class);
    }

    /** 按交易日汇总指定 ETF 集合的每日估算净申赎总额（元），供全市场量能主图联动分析。 */
    public Map<LocalDate, BigDecimal> findDailyEtfNetFlowSum(Collection<String> etfCodes, LocalDate fromDate) {
        Map<LocalDate, BigDecimal> out = new LinkedHashMap<>();
        if (etfCodes == null || etfCodes.isEmpty()) return out;
        List<String> clean = etfCodes.stream()
                .filter(c -> c != null && c.trim().matches("[0-9]{6}"))
                .map(String::trim)
                .distinct()
                .toList();
        if (clean.isEmpty()) return out;
        LocalDate safeFrom = fromDate == null ? LocalDate.of(2010, 1, 1) : fromDate;
        String ph = String.join(",", Collections.nCopies(clean.size(), "?"));
        List<Object> params = new ArrayList<>(clean.size() + 1);
        params.addAll(clean);
        params.add(Date.valueOf(safeFrom));
        try {
            jdbc.query("SELECT trade_date, SUM(est_net_flow) AS total_flow "
                            + "FROM etf_share_flow_daily "
                            + "WHERE etf_code IN (" + ph + ") AND trade_date >= ? AND est_net_flow IS NOT NULL "
                            + "GROUP BY trade_date ORDER BY trade_date ASC",
                    rs -> {
                        LocalDate d = rs.getObject("trade_date", LocalDate.class);
                        BigDecimal sum = rs.getBigDecimal("total_flow");
                        if (d != null && sum != null) {
                            out.put(d, sum);
                        }
                    }, params.toArray());
        } catch (Exception e) {
            log.debug("汇总宽基 ETF 每日净申赎跳过：{}", e.getMessage());
        }
        return out;
    }

    /**
     * 批量只读查询多只 ETF 自 {@code fromDate} 起的交易所官方每日份额净申赎序列（按 etf_code 分组、trade_date 升序）。
     * 零外呼，供行业资金流持续性、市场观察 ETF 卡片与代码查询三层证据复用。
     */
    public Map<String, List<EtfShareFlowRow>> findRecentEtfShareFlowsBatch(
            Collection<String> etfCodes, LocalDate fromDate) {
        Map<String, List<EtfShareFlowRow>> out = new LinkedHashMap<>();
        if (etfCodes == null || etfCodes.isEmpty()) return out;
        List<String> clean = etfCodes.stream()
                .filter(c -> c != null && c.trim().matches("[0-9]{6}"))
                .map(String::trim)
                .distinct()
                .toList();
        if (clean.isEmpty()) return out;
        LocalDate safeFrom = fromDate == null ? LocalDate.now().minusDays(30) : fromDate;
        for (int i = 0; i < clean.size(); i += 100) {
            List<String> chunk = clean.subList(i, Math.min(i + 100, clean.size()));
            String ph = String.join(",", Collections.nCopies(chunk.size(), "?"));
            List<Object> params = new ArrayList<>(chunk.size() + 1);
            params.addAll(chunk);
            params.add(Date.valueOf(safeFrom));
            try {
                jdbc.query("SELECT etf_code, trade_date, exchange, etf_name, total_units, "
                                + "units_delta, ref_price, est_net_flow, turnover_amount, source "
                                + "FROM etf_share_flow_daily "
                                + "WHERE etf_code IN (" + ph + ") AND trade_date >= ? "
                                + "ORDER BY etf_code ASC, trade_date ASC",
                        rs -> {
                            EtfShareFlowRow row = mapEtfFlowRow(rs);
                            if (row.etfCode() != null && row.tradeDate() != null) {
                                out.computeIfAbsent(row.etfCode(), k -> new ArrayList<>()).add(row);
                            }
                        }, params.toArray());
            } catch (Exception e) {
                log.debug("批量读取 ETF 官方份额净申赎跳过：{}", e.getMessage());
            }
        }
        return out;
    }

    // =========================================================================
    // 2. etf_share_flow_daily 读写与 etf_observation 联动
    // =========================================================================

    public int upsertExchangeEtfShares(List<ExchangeEtfShareRow> rows, LocalDateTime fetchedAt) {
        if (rows == null || rows.isEmpty()) return 0;
        String sql = """
                INSERT INTO etf_share_flow_daily (
                    etf_code, trade_date, exchange, etf_name, total_units, source, fetched_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?)
                ON DUPLICATE KEY UPDATE
                    exchange = VALUES(exchange),
                    etf_name = COALESCE(VALUES(etf_name), etf_name),
                    total_units = VALUES(total_units),
                    source = VALUES(source),
                    fetched_at = VALUES(fetched_at)
                """;
        Timestamp ts = Timestamp.valueOf(fetchedAt);
        List<Object[]> args = new ArrayList<>(rows.size());
        for (ExchangeEtfShareRow r : rows) {
            args.add(new Object[]{
                    r.etfCode(), Date.valueOf(r.tradeDate()), r.exchange(),
                    r.etfName(), r.totalUnits(), r.source(), ts
            });
        }
        batchExecute(sql, args);
        return rows.size();
    }

    /**
     * 将交易所官方每日份额同步写入 {@code etf_observation.fund_units}，使原有同指数 ETF 对比页自动受益。
     */
    public void mirrorUnitsToEtfObservation(List<ExchangeEtfShareRow> rows, Set<String> allowedCodes) {
        if (rows == null || rows.isEmpty() || allowedCodes == null || allowedCodes.isEmpty()) return;
        List<Object[]> args = new ArrayList<>();
        for (ExchangeEtfShareRow r : rows) {
            if (!allowedCodes.contains(r.etfCode())) continue;
            args.add(new Object[]{r.etfCode(), Date.valueOf(r.tradeDate()), r.totalUnits()});
        }
        if (args.isEmpty()) return;
        try {
            batchExecute("""
                    INSERT INTO etf_observation (etf_code, as_of, fund_units) VALUES (?, ?, ?)
                    ON DUPLICATE KEY UPDATE fund_units = VALUES(fund_units)
                    """, args);
        } catch (Exception e) {
            log.debug("同步 ETF 份额至 etf_observation 跳过：{}", e.getMessage());
        }
    }

    public List<EtfShareFlowRow> findEtfShareFlowsSince(LocalDate fromDate) {
        return jdbc.query("""
                SELECT etf_code, trade_date, exchange, etf_name, total_units,
                       units_delta, ref_price, est_net_flow, turnover_amount, source
                FROM etf_share_flow_daily
                WHERE trade_date >= ?
                ORDER BY etf_code ASC, trade_date ASC
                """, (rs, i) -> mapEtfFlowRow(rs), Date.valueOf(fromDate));
    }

    /** 列出已有官方 ETF 份额净申赎数据的全部交易日（倒序），供历史排行榜日历回放使用。 */
    public List<LocalDate> findDistinctEtfFlowDatesDesc(int limit) {
        int safe = Math.max(10, Math.min(limit, 800));
        try {
            return jdbc.query("""
                    SELECT DISTINCT trade_date
                    FROM etf_share_flow_daily
                    WHERE est_net_flow IS NOT NULL
                    ORDER BY trade_date DESC
                    LIMIT ?
                    """, (rs, i) -> rs.getObject("trade_date", LocalDate.class), safe);
        } catch (Exception e) {
            log.debug("查询 ETF 净申赎可用历史日期跳过：{}", e.getMessage());
            return List.of();
        }
    }

    /** 查询截止至 {@code toDate} 的区间 ETF 份额净申赎记录（用于历史任意日回放 1D/5D/20D 排名与连续天数）。 */
    public List<EtfShareFlowRow> findEtfShareFlowsBetween(LocalDate fromDate, LocalDate toDate) {
        if (fromDate == null || toDate == null || fromDate.isAfter(toDate)) return List.of();
        return jdbc.query("""
                SELECT etf_code, trade_date, exchange, etf_name, total_units,
                       units_delta, ref_price, est_net_flow, turnover_amount, source
                FROM etf_share_flow_daily
                WHERE trade_date BETWEEN ? AND ?
                ORDER BY etf_code ASC, trade_date ASC
                """, (rs, i) -> mapEtfFlowRow(rs), Date.valueOf(fromDate), Date.valueOf(toDate));
    }

    /**
     * 轻量聚合区间内每只 ETF 每日估算净申赎（仅查 4 列，供宽基护盘池 / 行业主题 ETF / 避险 ETF 三桶历史演变快速回算）。
     */
    public record EtfDailyNetFlowLite(
            String etfCode,
            LocalDate tradeDate,
            String etfName,
            BigDecimal estNetFlow,
            BigDecimal turnoverAmount
    ) {
    }

    public List<EtfDailyNetFlowLite> findDailyEtfFlowsLiteSince(LocalDate fromDate) {
        LocalDate safeFrom = fromDate == null ? LocalDate.of(2020, 1, 1) : fromDate;
        try {
            return jdbc.query("""
                    SELECT etf_code, trade_date, etf_name, est_net_flow, turnover_amount
                    FROM etf_share_flow_daily
                    WHERE trade_date >= ? AND (est_net_flow IS NOT NULL OR turnover_amount IS NOT NULL)
                    ORDER BY trade_date ASC
                    """, (rs, i) -> new EtfDailyNetFlowLite(
                    rs.getString("etf_code"),
                    rs.getObject("trade_date", LocalDate.class),
                    rs.getString("etf_name"),
                    rs.getBigDecimal("est_net_flow"),
                    rs.getBigDecimal("turnover_amount")
            ), Date.valueOf(safeFrom));
        } catch (Exception e) {
            log.debug("轻量读取每日 ETF 净申赎明细跳过：{}", e.getMessage());
            return List.of();
        }
    }

    /**
     * 按交易日汇总核心宽基观察池的日成交额（优先 {@code md_price_daily}，兜底 {@code etf_share_flow_daily.turnover_amount}
     * 与 {@code market_quotes_kline_daily.close * volume * 100}），100% 零外呼。
     */
    public Map<LocalDate, BigDecimal> findDailyCoreBroadTurnover(Collection<String> etfCodes, LocalDate fromDate) {
        Map<LocalDate, Map<String, BigDecimal>> byDateCode = new HashMap<>();
        if (etfCodes == null || etfCodes.isEmpty()) return Map.of();
        LocalDate safeFrom = fromDate == null ? LocalDate.of(2020, 1, 1) : fromDate;
        List<String> clean = etfCodes.stream()
                .filter(c -> c != null && c.trim().matches("[0-9]{6}"))
                .map(String::trim)
                .distinct()
                .toList();
        if (clean.isEmpty()) return Map.of();

        // 1) md_price_daily 精确成交额
        for (EtfDailyAmountBar bar : loadEtfDailyAmounts(clean, safeFrom)) {
            if (bar.tradeDate() != null && bar.amount() != null && bar.amount().signum() > 0) {
                byDateCode.computeIfAbsent(bar.tradeDate(), k -> new HashMap<>())
                        .put(bar.etfCode(), bar.amount());
            }
        }

        // 2) 兜底：market_quotes_kline_daily 按 close * volume * 100 估算（腾讯 ETF 日 K volume 为手=100份）
        String ph = String.join(",", Collections.nCopies(clean.size(), "?"));
        try {
            List<Object> params = new ArrayList<>(clean.size() + 1);
            for (String c : clean) params.add((c.startsWith("5") ? "sh" : "sz") + c);
            params.add(Date.valueOf(safeFrom));
            jdbc.query("SELECT symbol, trade_date, close_price, volume "
                            + "FROM market_quotes_kline_daily WHERE symbol IN (" + ph + ") "
                            + "AND trade_date >= ? AND close_price > 0 AND volume > 0",
                    rs -> {
                        String sym = rs.getString("symbol");
                        LocalDate d = rs.getObject("trade_date", LocalDate.class);
                        BigDecimal close = rs.getBigDecimal("close_price");
                        BigDecimal vol = rs.getBigDecimal("volume");
                        if (sym != null && sym.length() >= 8 && d != null && close != null && vol != null) {
                            String code = sym.substring(2);
                            BigDecimal estAmt = close.multiply(vol).multiply(BigDecimal.valueOf(100L));
                            byDateCode.computeIfAbsent(d, k -> new HashMap<>()).putIfAbsent(code, estAmt);
                        }
                    }, params.toArray());
        } catch (Exception e) {
            log.debug("读取宽基 ETF 历史成交额兜底跳过：{}", e.getMessage());
        }

        // 3) 兜底：etf_share_flow_daily.turnover_amount
        try {
            List<Object> params = new ArrayList<>(clean.size() + 1);
            params.addAll(clean);
            params.add(Date.valueOf(safeFrom));
            jdbc.query("SELECT etf_code, trade_date, turnover_amount "
                            + "FROM etf_share_flow_daily WHERE etf_code IN (" + ph + ") "
                            + "AND trade_date >= ? AND turnover_amount IS NOT NULL AND turnover_amount > 0",
                    rs -> {
                        String code = rs.getString("etf_code");
                        LocalDate d = rs.getObject("trade_date", LocalDate.class);
                        BigDecimal amt = rs.getBigDecimal("turnover_amount");
                        if (code != null && d != null && amt != null && amt.signum() > 0) {
                            byDateCode.computeIfAbsent(d, k -> new HashMap<>()).putIfAbsent(code, amt);
                        }
                    }, params.toArray());
        } catch (Exception e) {
            log.debug("读取宽基 ETF 份额表成交额兜底跳过：{}", e.getMessage());
        }

        Map<LocalDate, BigDecimal> out = new LinkedHashMap<>();
        byDateCode.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(e -> {
                    // 至少覆盖 5 只核心宽基才记入当日汇总，避免残缺日造成基线失真
                    if (e.getValue().size() >= 5) {
                        BigDecimal sum = e.getValue().values().stream().reduce(BigDecimal.ZERO, BigDecimal::add);
                        out.put(e.getKey(), sum);
                    }
                });
        return out;
    }

    /**
     * 批量加载指定 ETF 在 {@code baseDate} 及之后最多 12 个自然日内的收盘价（按日期升序），
     * 供历史 ETF 净流入榜单零外呼计算次日（T+1）与后 5 交易日（T+5）真实涨跌幅。
     */
    public Map<String, List<Map.Entry<LocalDate, BigDecimal>>> loadEtfClosesFrom(
            Collection<String> etfCodes, LocalDate baseDate) {
        Map<String, java.util.TreeMap<LocalDate, BigDecimal>> byCode = new HashMap<>();
        if (etfCodes == null || etfCodes.isEmpty() || baseDate == null) return Map.of();
        LocalDate endDate = baseDate.plusDays(18);
        Map<String, Map<LocalDate, EtfPriceRef>> refs = loadEtfPriceRefs(etfCodes, baseDate);
        for (Map.Entry<String, Map<LocalDate, EtfPriceRef>> e : refs.entrySet()) {
            java.util.TreeMap<LocalDate, BigDecimal> sorted = new java.util.TreeMap<>();
            for (Map.Entry<LocalDate, EtfPriceRef> de : e.getValue().entrySet()) {
                LocalDate d = de.getKey();
                if (d != null && !d.isBefore(baseDate) && !d.isAfter(endDate)
                        && de.getValue() != null && de.getValue().refPrice() != null
                        && de.getValue().refPrice().signum() > 0) {
                    sorted.put(d, de.getValue().refPrice());
                }
            }
            if (!sorted.isEmpty()) {
                byCode.put(e.getKey(), sorted);
            }
        }
        Map<String, List<Map.Entry<LocalDate, BigDecimal>>> out = new HashMap<>(byCode.size());
        for (Map.Entry<String, java.util.TreeMap<LocalDate, BigDecimal>> e : byCode.entrySet()) {
            out.put(e.getKey(), new ArrayList<>(e.getValue().entrySet()));
        }
        return out;
    }

    public List<EtfShareFlowRow> findEtfShareFlowHistory(String etfCode, int limit) {
        int safe = Math.max(5, Math.min(limit, 800));
        List<EtfShareFlowRow> desc = jdbc.query("""
                SELECT etf_code, trade_date, exchange, etf_name, total_units,
                       units_delta, ref_price, est_net_flow, turnover_amount, source
                FROM etf_share_flow_daily
                WHERE etf_code = ?
                ORDER BY trade_date DESC
                LIMIT ?
                """, (rs, i) -> mapEtfFlowRow(rs), etfCode, safe);
        Collections.reverse(desc);
        return desc;
    }

    /** 按指定交易日批量只读查询多只 ETF 的交易所官方份额净申赎与成交额（命中 trade_date 索引，零 N+1）。 */
    public Map<String, EtfShareFlowRow> findEtfShareFlowsByDate(
            Collection<String> etfCodes, LocalDate tradeDate) {
        Map<String, EtfShareFlowRow> out = new LinkedHashMap<>();
        if (etfCodes == null || etfCodes.isEmpty() || tradeDate == null) return out;
        List<String> clean = etfCodes.stream()
                .filter(c -> c != null && c.trim().matches("[0-9]{6}"))
                .map(String::trim)
                .distinct()
                .toList();
        if (clean.isEmpty()) return out;
        for (int i = 0; i < clean.size(); i += 100) {
            List<String> chunk = clean.subList(i, Math.min(i + 100, clean.size()));
            String ph = String.join(",", Collections.nCopies(chunk.size(), "?"));
            List<Object> params = new ArrayList<>(chunk.size() + 1);
            params.add(Date.valueOf(tradeDate));
            params.addAll(chunk);
            try {
                jdbc.query("SELECT etf_code, trade_date, exchange, etf_name, total_units, "
                                + "units_delta, ref_price, est_net_flow, turnover_amount, source "
                                + "FROM etf_share_flow_daily "
                                + "WHERE trade_date = ? AND etf_code IN (" + ph + ")",
                        rs -> {
                            EtfShareFlowRow row = mapEtfFlowRow(rs);
                            if (row.etfCode() != null) {
                                out.put(row.etfCode(), row);
                            }
                        }, params.toArray());
            } catch (Exception e) {
                log.debug("按日批量读取 ETF 官方净申赎跳过 date={}: {}", tradeDate, e.getMessage());
            }
        }
        return out;
    }

    public List<EtfShareFlowRow> findEtfShareFlowHistoryBetween(String etfCode, LocalDate fromDate, LocalDate toDate) {
        if (etfCode == null || etfCode.isBlank()) return List.of();
        LocalDate safeFrom = fromDate == null ? LocalDate.now().minusYears(3) : fromDate;
        LocalDate safeTo = toDate == null ? LocalDate.now() : toDate;
        return jdbc.query("""
                SELECT etf_code, trade_date, exchange, etf_name, total_units,
                       units_delta, ref_price, est_net_flow, turnover_amount, source
                FROM etf_share_flow_daily
                WHERE etf_code = ? AND trade_date BETWEEN ? AND ?
                ORDER BY trade_date ASC
                """, (rs, i) -> mapEtfFlowRow(rs), etfCode.trim(), Date.valueOf(safeFrom), Date.valueOf(safeTo));
    }

    public int countEtfShareFlowDays(String etfCode, LocalDate fromDate) {
        if (etfCode == null || etfCode.isBlank()) return 0;
        Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM etf_share_flow_daily WHERE etf_code = ? AND trade_date >= ?",
                Integer.class, etfCode.trim(), Date.valueOf(fromDate));
        return n == null ? 0 : n;
    }

    public Set<LocalDate> findExistingEtfDatesByExchange(String exchange, LocalDate fromDate) {
        return findCompleteEtfDatesByExchange(exchange, fromDate, 1);
    }

    /**
     * 查询某交易所自 {@code fromDate} 起已完整落库（当日去重 ETF 数 >= {@code minDistinctEtfs}）的交易日，
     * 防止历史上仅存了旧版 Top 80 或单只按需记录的“半成品日期”被回补任务误跳过。
     */
    public Set<LocalDate> findCompleteEtfDatesByExchange(String exchange, LocalDate fromDate, int minDistinctEtfs) {
        if (exchange == null || exchange.isBlank()) return Set.of();
        int safeMin = Math.max(1, minDistinctEtfs);
        List<LocalDate> dates = jdbc.query(
                "SELECT trade_date FROM etf_share_flow_daily "
                        + "WHERE exchange = ? AND trade_date >= ? "
                        + "GROUP BY trade_date HAVING COUNT(DISTINCT etf_code) >= ?",
                (rs, i) -> rs.getObject("trade_date", LocalDate.class),
                exchange, Date.valueOf(fromDate), safeMin);
        Set<LocalDate> out = new HashSet<>(dates.size() * 2);
        for (LocalDate d : dates) {
            if (d != null) out.add(d);
        }
        return out;
    }

    @Nullable
    public LocalDate findLatestEtfShareDate(String etfCode) {
        if (etfCode == null || etfCode.isBlank()) return null;
        return jdbc.queryForObject(
                "SELECT MAX(trade_date) FROM etf_share_flow_daily WHERE etf_code = ?",
                LocalDate.class, etfCode.trim());
    }

    public int updateComputedEtfFlows(List<Object[]> updates) {
        if (updates == null || updates.isEmpty()) return 0;
        String sql = """
                UPDATE etf_share_flow_daily
                SET units_delta = ?, ref_price = ?, est_net_flow = ?, turnover_amount = COALESCE(?, turnover_amount)
                WHERE etf_code = ? AND trade_date = ?
                """;
        batchExecute(sql, updates);
        return updates.size();
    }

    public int countEtfFlowDatesByExchange(String exchange) {
        Integer n = jdbc.queryForObject(
                "SELECT COUNT(DISTINCT trade_date) FROM etf_share_flow_daily WHERE exchange = ?",
                Integer.class, exchange);
        return n == null ? 0 : n;
    }

    public int countEtfFlowDates() {
        Integer n = jdbc.queryForObject(
                "SELECT COUNT(DISTINCT trade_date) FROM etf_share_flow_daily", Integer.class);
        return n == null ? 0 : n;
    }

    public record EtfPriceRef(BigDecimal refPrice, BigDecimal turnoverAmount) {
    }

    /**
     * 批量读取本地 ETF 参考价格与成交额（优先 {@code etf_observation.iopv/close_price}，兜底 {@code md_price_daily}）。
     */
    public Map<String, Map<LocalDate, EtfPriceRef>> loadEtfPriceRefs(Collection<String> codes, LocalDate fromDate) {
        Map<String, Map<LocalDate, EtfPriceRef>> out = new HashMap<>();
        if (codes == null || codes.isEmpty()) return out;

        List<String> codeList = new ArrayList<>(new HashSet<>(codes));
        for (int i = 0; i < codeList.size(); i += 100) {
            List<String> chunk = codeList.subList(i, Math.min(i + 100, codeList.size()));
            String ph = String.join(",", Collections.nCopies(chunk.size(), "?"));

            // 1. 先加载 md_price_daily（支持收盘价与成交额）
            try {
                List<Object> params = new ArrayList<>(chunk.size() + 1);
                for (String c : chunk) params.add("ETF:" + c);
                params.add(Date.valueOf(fromDate));
                jdbc.query("SELECT instrument_code, trade_date, close_price, amount "
                                + "FROM md_price_daily WHERE instrument_code IN (" + ph + ") "
                                + "AND adj_type = 'QFQ' AND trade_date >= ? ORDER BY trade_date ASC",
                        rs -> {
                            String inst = rs.getString("instrument_code");
                            if (inst == null || inst.length() <= 4) return;
                            String code = inst.substring(4);
                            LocalDate d = rs.getObject("trade_date", LocalDate.class);
                            BigDecimal close = rs.getBigDecimal("close_price");
                            BigDecimal amt = rs.getBigDecimal("amount");
                            if (d != null && close != null && close.signum() > 0) {
                                out.computeIfAbsent(code, k -> new HashMap<>())
                                        .putIfAbsent(d, new EtfPriceRef(close, amt));
                            }
                        }, params.toArray());
            } catch (Exception e) {
                log.debug("读取 md_price_daily ETF 价格参考跳过：{}", e.getMessage());
            }

            // 1b. 加载全量持久化 K 线表 market_quotes_kline_daily（覆盖全部 134 旗舰 ETF 与云端持仓近 10 年收盘价）
            try {
                List<String> syms = new ArrayList<>(chunk.size());
                for (String c : chunk) {
                    syms.add((c.startsWith("5") ? "sh" : "sz") + c);
                }
                List<Object> params = new ArrayList<>(syms.size() + 1);
                params.addAll(syms);
                params.add(Date.valueOf(fromDate));
                jdbc.query("SELECT symbol, trade_date, close_price "
                                + "FROM market_quotes_kline_daily WHERE symbol IN (" + ph + ") "
                                + "AND trade_date >= ? ORDER BY trade_date ASC",
                        rs -> {
                            String sym = rs.getString("symbol");
                            if (sym == null || sym.length() < 8) return;
                            String code = sym.substring(2);
                            LocalDate d = rs.getObject("trade_date", LocalDate.class);
                            BigDecimal close = rs.getBigDecimal("close_price");
                            if (d != null && close != null && close.signum() > 0) {
                                out.computeIfAbsent(code, k -> new HashMap<>())
                                        .putIfAbsent(d, new EtfPriceRef(close, null));
                            }
                        }, params.toArray());
            } catch (Exception e) {
                log.debug("读取 market_quotes_kline_daily ETF 价格参考跳过：{}", e.getMessage());
            }

            // 1c. 兜底读取 etf_price_history（前复权收盘价）
            try {
                List<Object> params = new ArrayList<>(chunk.size() + 1);
                params.addAll(chunk);
                params.add(Date.valueOf(fromDate));
                jdbc.query("SELECT fund_code, trade_date, close_price "
                                + "FROM etf_price_history WHERE fund_code IN (" + ph + ") "
                                + "AND adjustment_type = 'QFQ' AND trade_date >= ? ORDER BY trade_date ASC",
                        rs -> {
                            String code = rs.getString("fund_code");
                            LocalDate d = rs.getObject("trade_date", LocalDate.class);
                            BigDecimal close = rs.getBigDecimal("close_price");
                            if (code != null && d != null && close != null && close.signum() > 0) {
                                out.computeIfAbsent(code, k -> new HashMap<>())
                                        .putIfAbsent(d, new EtfPriceRef(close, null));
                            }
                        }, params.toArray());
            } catch (Exception e) {
                log.debug("读取 etf_price_history ETF 价格参考跳过：{}", e.getMessage());
            }

            // 2. 用 etf_observation 的未复权收盘价/IOPV 覆盖参考价（保留已取到的成交额）
            try {
                List<Object> params = new ArrayList<>(chunk.size() + 1);
                params.addAll(chunk);
                params.add(Date.valueOf(fromDate));
                jdbc.query("SELECT etf_code, as_of, iopv, close_price "
                                + "FROM etf_observation WHERE etf_code IN (" + ph + ") AND as_of >= ?",
                        rs -> {
                            String code = rs.getString("etf_code");
                            LocalDate d = rs.getObject("as_of", LocalDate.class);
                            BigDecimal iopv = rs.getBigDecimal("iopv");
                            BigDecimal close = rs.getBigDecimal("close_price");
                            BigDecimal best = (iopv != null && iopv.signum() > 0) ? iopv : close;
                            if (code != null && d != null && best != null && best.signum() > 0) {
                                Map<LocalDate, EtfPriceRef> byDate = out.computeIfAbsent(code, k -> new HashMap<>());
                                EtfPriceRef existing = byDate.get(d);
                                byDate.put(d, new EtfPriceRef(best, existing == null ? null : existing.turnoverAmount()));
                            }
                        }, params.toArray());
            } catch (Exception e) {
                log.debug("读取 etf_observation 参考净值跳过：{}", e.getMessage());
            }
        }
        return out;
    }

    /**
     * 收集用户持仓、自选、全行业 134 旗舰 ETF 与本地观测表中已关注的 ETF 代码，确保这些标的无论规模大小都被每日纳入份额追踪。
     */
    public Set<String> loadTrackedExtraEtfCodes() {
        Set<String> codes = new HashSet<>();
        for (com.ai.daily.screener.MarketQuotesEtfCatalog.Entry e : com.ai.daily.screener.MarketQuotesEtfCatalog.ALL) {
            if (e.code() != null && e.code().matches("^[15][0-9]{5}$")) {
                codes.add(e.code());
            }
        }
        collectCodesQuietly(codes, "SELECT DISTINCT etf_code FROM etf_observation");
        collectCodesQuietly(codes, "SELECT DISTINCT raw_code FROM md_instrument WHERE asset_type = 'ETF' AND tracking_index_code IS NOT NULL");
        collectCodesQuietly(codes, "SELECT DISTINCT raw_code FROM user_portfolio_holding WHERE shares > 0 AND raw_code REGEXP '^[15][0-9]{5}$'");
        collectCodesQuietly(codes, "SELECT DISTINCT raw_code FROM user_watchlist_item WHERE raw_code REGEXP '^[15][0-9]{5}$'");
        return codes;
    }

    /**
     * 收集需每日收盘更新主力资金流的 A 股个股代码（龙头个股 + 用户持仓/自选个股）。
     */
    public Set<String> loadTrackedStockCodesForFlow() {
        Set<String> codes = new LinkedHashSet<>();
        for (String code : com.ai.daily.screener.MarketQuotesService.bellwetherStockCodes()) {
            if (code != null && code.matches("^[036][0-9]{5}$")) {
                codes.add(code);
            }
        }
        collectCodesQuietly(codes, "SELECT DISTINCT raw_code FROM user_portfolio_holding WHERE shares > 0 AND asset_type = 'STOCK' AND raw_code REGEXP '^[036][0-9]{5}$'");
        collectCodesQuietly(codes, "SELECT DISTINCT raw_code FROM user_watchlist_item WHERE asset_type = 'STOCK' AND raw_code REGEXP '^[036][0-9]{5}$'");
        return codes;
    }

    // =========================================================================
    // 3. market_sector_flow_daily 读写与零外呼聚合查询
    // =========================================================================

    public int upsertSectorFlows(List<SectorFlowRecord> rows) {
        if (rows == null || rows.isEmpty()) return 0;
        String sql = """
                INSERT INTO market_sector_flow_daily (
                    trade_date, scope, sector_name, constituent_count, total_amount, amount_share_pct,
                    avg_turnover_rate, avg_pct_change, up_count, down_count, total_market_cap, source
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON DUPLICATE KEY UPDATE
                    constituent_count = VALUES(constituent_count),
                    total_amount = VALUES(total_amount),
                    amount_share_pct = VALUES(amount_share_pct),
                    avg_turnover_rate = VALUES(avg_turnover_rate),
                    avg_pct_change = VALUES(avg_pct_change),
                    up_count = VALUES(up_count),
                    down_count = VALUES(down_count),
                    total_market_cap = VALUES(total_market_cap),
                    source = VALUES(source)
                """;
        List<Object[]> args = new ArrayList<>(rows.size());
        for (SectorFlowRecord r : rows) {
            args.add(new Object[]{
                    Date.valueOf(r.tradeDate()), r.scope(), r.sectorName(), r.constituentCount(),
                    r.totalAmount(), r.amountSharePct(), r.avgTurnoverRate(), r.avgPctChange(),
                    r.upCount(), r.downCount(), r.totalMarketCap(), r.source()
            });
        }
        batchExecute(sql, args);
        return rows.size();
    }

    public List<SectorFlowRecord> findSectorFlowsSince(String scope, LocalDate fromDate) {
        return jdbc.query("""
                SELECT trade_date, scope, sector_name, constituent_count, total_amount, amount_share_pct,
                       avg_turnover_rate, avg_pct_change, up_count, down_count, total_market_cap, source
                FROM market_sector_flow_daily
                WHERE scope = ? AND trade_date >= ?
                ORDER BY trade_date ASC, amount_share_pct DESC
                """, (rs, i) -> new SectorFlowRecord(
                rs.getObject("trade_date", LocalDate.class),
                rs.getString("scope"),
                rs.getString("sector_name"),
                rs.getInt("constituent_count"),
                rs.getBigDecimal("total_amount"),
                rs.getBigDecimal("amount_share_pct"),
                rs.getBigDecimal("avg_turnover_rate"),
                rs.getBigDecimal("avg_pct_change"),
                getNullableInt(rs, "up_count"),
                getNullableInt(rs, "down_count"),
                rs.getBigDecimal("total_market_cap"),
                rs.getString("source")
        ), scope, Date.valueOf(fromDate));
    }

    public List<SectorFlowRecord> findSectorTrend(String scope, String sectorName, int limit) {
        int safe = Math.max(5, Math.min(limit, 365));
        List<SectorFlowRecord> desc = jdbc.query("""
                SELECT trade_date, scope, sector_name, constituent_count, total_amount, amount_share_pct,
                       avg_turnover_rate, avg_pct_change, up_count, down_count, total_market_cap, source
                FROM market_sector_flow_daily
                WHERE scope = ? AND sector_name = ?
                ORDER BY trade_date DESC
                LIMIT ?
                """, (rs, i) -> new SectorFlowRecord(
                rs.getObject("trade_date", LocalDate.class),
                rs.getString("scope"),
                rs.getString("sector_name"),
                rs.getInt("constituent_count"),
                rs.getBigDecimal("total_amount"),
                rs.getBigDecimal("amount_share_pct"),
                rs.getBigDecimal("avg_turnover_rate"),
                rs.getBigDecimal("avg_pct_change"),
                getNullableInt(rs, "up_count"),
                getNullableInt(rs, "down_count"),
                rs.getBigDecimal("total_market_cap"),
                rs.getString("source")
        ), scope, sectorName, safe);
        Collections.reverse(desc);
        return desc;
    }

    public int countSectorDates(String scope) {
        Integer n = jdbc.queryForObject(
                "SELECT COUNT(DISTINCT trade_date) FROM market_sector_flow_daily WHERE scope = ?",
                Integer.class, scope);
        return n == null ? 0 : n;
    }

    /**
     * 轻量只读查询指定起始日至今各交易日的行业成交占比（仅查两列），供切换长区间时快速计算 TopN 行业集中度。
     */
    public Map<LocalDate, BigDecimal> findTopNIndustryShareByDate(LocalDate fromDate, int topN) {
        Map<LocalDate, BigDecimal> out = new HashMap<>();
        if (topN <= 0) return out;
        LocalDate safeFrom = fromDate == null ? LocalDate.of(2010, 1, 1) : fromDate;
        Map<LocalDate, List<BigDecimal>> byDate = new HashMap<>();
        try {
            jdbc.query("""
                    SELECT trade_date, amount_share_pct
                    FROM market_sector_flow_daily
                    WHERE scope = ? AND trade_date >= ? AND amount_share_pct IS NOT NULL AND amount_share_pct > 0
                    """, rs -> {
                LocalDate d = rs.getObject("trade_date", LocalDate.class);
                BigDecimal share = rs.getBigDecimal("amount_share_pct");
                if (d != null && share != null && share.signum() > 0) {
                    byDate.computeIfAbsent(d, k -> new ArrayList<>()).add(share);
                }
            }, MarketFlowRules.SCOPE_A_INDUSTRY, Date.valueOf(safeFrom));
        } catch (Exception e) {
            log.debug("轻量查询 Top{} 行业成交集中度跳过：{}", topN, e.getMessage());
            return out;
        }
        for (Map.Entry<LocalDate, List<BigDecimal>> e : byDate.entrySet()) {
            List<BigDecimal> shares = e.getValue();
            if (shares.size() < topN) continue;
            shares.sort(java.util.Comparator.reverseOrder());
            BigDecimal sum = BigDecimal.ZERO;
            for (int i = 0; i < topN; i++) {
                sum = sum.add(shares.get(i));
            }
            out.put(e.getKey(), sum.setScale(2, java.math.RoundingMode.HALF_UP));
        }
        return out;
    }

    /**
     * 零外呼从本地 {@code screener_universe_stock} 聚合每日东财行业成交额占比与涨跌统计。
     */
    public List<SectorFlowRecord> aggregateIndustryFlowsFromPrefetch(LocalDate fromDate) {
        try {
            List<SectorFlowRecord> raw = new ArrayList<>();
            Map<LocalDate, BigDecimal> dayTotals = new HashMap<>();
            record RawInd(LocalDate d, String ind, int cnt, BigDecimal amt, BigDecimal turn,
                          BigDecimal pct, int up, int down, BigDecimal mcap) {}
            List<RawInd> rows = jdbc.query("""
                    SELECT snapshot_trade_date AS trade_date,
                           TRIM(industry) AS sector_name,
                           COUNT(*) AS cnt,
                           SUM(amount) AS total_amt,
                           AVG(turnover_rate) AS avg_turn,
                           AVG(pct_change) AS avg_pct,
                           SUM(CASE WHEN pct_change > 0 THEN 1 ELSE 0 END) AS up_cnt,
                           SUM(CASE WHEN pct_change < 0 THEN 1 ELSE 0 END) AS down_cnt,
                           SUM(total_market_cap) AS sum_mcap
                    FROM screener_universe_stock
                    WHERE snapshot_trade_date >= ?
                      AND is_etf = 0
                      AND industry IS NOT NULL AND TRIM(industry) <> ''
                      AND amount IS NOT NULL AND amount > 0
                    GROUP BY snapshot_trade_date, TRIM(industry)
                    ORDER BY snapshot_trade_date ASC
                    """, (rs, i) -> new RawInd(
                    rs.getObject("trade_date", LocalDate.class),
                    rs.getString("sector_name"),
                    rs.getInt("cnt"),
                    rs.getBigDecimal("total_amt"),
                    rs.getBigDecimal("avg_turn"),
                    rs.getBigDecimal("avg_pct"),
                    rs.getInt("up_cnt"),
                    rs.getInt("down_cnt"),
                    rs.getBigDecimal("sum_mcap")
            ), Date.valueOf(fromDate));

            for (RawInd r : rows) {
                if (r.d() == null || r.amt() == null || r.amt().signum() <= 0) continue;
                dayTotals.merge(r.d(), r.amt(), BigDecimal::add);
            }
            for (RawInd r : rows) {
                BigDecimal total = dayTotals.get(r.d());
                if (total == null || total.signum() <= 0) continue;
                BigDecimal share = r.amt().multiply(BigDecimal.valueOf(100))
                        .divide(total, 4, java.math.RoundingMode.HALF_UP);
                raw.add(new SectorFlowRecord(
                        r.d(),
                        MarketFlowRules.SCOPE_A_INDUSTRY,
                        r.ind(),
                        r.cnt(),
                        r.amt(),
                        share,
                        r.turn(),
                        r.pct(),
                        r.up(),
                        r.down(),
                        r.mcap(),
                        "screener-prefetch"
                ));
            }
            return raw;
        } catch (Exception e) {
            log.debug("从 screener_universe_stock 聚合行业成交占比跳过：{}", e.getMessage());
            return List.of();
        }
    }

    /**
     * 零外呼从本地 {@code screener_universe_stock} 提取指定日期的涨跌平家数（作为东财冷却期兜底）。
     */
    public Map<LocalDate, int[]> loadBreadthFromPrefetch(LocalDate fromDate) {
        Map<LocalDate, int[]> out = new LinkedHashMap<>();
        try {
            jdbc.query("""
                    SELECT snapshot_trade_date AS trade_date,
                           SUM(CASE WHEN pct_change > 0 THEN 1 ELSE 0 END) AS up_cnt,
                           SUM(CASE WHEN pct_change < 0 THEN 1 ELSE 0 END) AS down_cnt,
                           SUM(CASE WHEN pct_change = 0 THEN 1 ELSE 0 END) AS flat_cnt
                    FROM screener_universe_stock
                    WHERE snapshot_trade_date >= ? AND is_etf = 0 AND pct_change IS NOT NULL
                    GROUP BY snapshot_trade_date
                    """, rs -> {
                LocalDate d = rs.getObject("trade_date", LocalDate.class);
                if (d != null) {
                    out.put(d, new int[]{rs.getInt("up_cnt"), rs.getInt("down_cnt"), rs.getInt("flat_cnt")});
                }
            }, Date.valueOf(fromDate));
        } catch (Exception e) {
            log.debug("读取本地预取涨跌家数跳过：{}", e.getMessage());
        }
        return out;
    }

    /**
     * 零外呼从本地 {@code md_price_daily} 加载指定 ETF 集合的历史日线成交额与涨跌幅，供 ETF 赛道拥挤度聚合使用。
     */
    public record EtfDailyAmountBar(String etfCode, LocalDate tradeDate, BigDecimal amount, BigDecimal pctChange) {
    }

    public List<EtfDailyAmountBar> loadEtfDailyAmounts(Collection<String> etfCodes, LocalDate fromDate) {
        if (etfCodes == null || etfCodes.isEmpty()) return List.of();
        List<EtfDailyAmountBar> out = new ArrayList<>();
        List<String> codeList = new ArrayList<>(new HashSet<>(etfCodes));
        for (int i = 0; i < codeList.size(); i += 100) {
            List<String> chunk = codeList.subList(i, Math.min(i + 100, codeList.size()));
            String ph = String.join(",", Collections.nCopies(chunk.size(), "?"));
            List<Object> params = new ArrayList<>(chunk.size() + 1);
            for (String c : chunk) params.add("ETF:" + c);
            params.add(Date.valueOf(fromDate));
            try {
                // 同一标的同一天若存在多源，按最大有效成交额去重聚合
                jdbc.query("SELECT instrument_code, trade_date, MAX(amount) AS amt, AVG(pct_change) AS pct "
                                + "FROM md_price_daily "
                                + "WHERE instrument_code IN (" + ph + ") AND adj_type = 'QFQ' "
                                + "AND trade_date >= ? AND amount IS NOT NULL AND amount > 0 "
                                + "GROUP BY instrument_code, trade_date "
                                + "ORDER BY trade_date ASC",
                        rs -> {
                            String inst = rs.getString("instrument_code");
                            LocalDate d = rs.getObject("trade_date", LocalDate.class);
                            BigDecimal amt = rs.getBigDecimal("amt");
                            BigDecimal pct = rs.getBigDecimal("pct");
                            if (inst != null && inst.length() > 4 && d != null && amt != null && amt.signum() > 0) {
                                out.add(new EtfDailyAmountBar(inst.substring(4), d, amt, pct));
                            }
                        }, params.toArray());
            } catch (Exception e) {
                log.debug("读取本地 ETF 日成交额用于赛道拥挤度跳过：{}", e.getMessage());
            }
        }
        return out;
    }

    // =========================================================================
    // 内部工具
    // =========================================================================

    private void batchExecute(String sql, List<Object[]> args) {
        for (int i = 0; i < args.size(); i += BATCH_SIZE) {
            List<Object[]> chunk = args.subList(i, Math.min(i + BATCH_SIZE, args.size()));
            jdbc.batchUpdate(sql, chunk);
        }
    }

    private void collectCodesQuietly(Set<String> target, String sql) {
        try {
            List<String> list = jdbc.queryForList(sql, String.class);
            for (String code : list) {
                if (code != null && code.trim().matches("[0-9]{6}")) {
                    target.add(code.trim());
                }
            }
        } catch (Exception ignored) {
        }
    }

    private static EtfShareFlowRow mapEtfFlowRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new EtfShareFlowRow(
                rs.getString("etf_code"),
                rs.getObject("trade_date", LocalDate.class),
                rs.getString("exchange"),
                rs.getString("etf_name"),
                rs.getBigDecimal("total_units"),
                rs.getBigDecimal("units_delta"),
                rs.getBigDecimal("ref_price"),
                rs.getBigDecimal("est_net_flow"),
                rs.getBigDecimal("turnover_amount"),
                rs.getString("source")
        );
    }

    private static Integer getNullableInt(java.sql.ResultSet rs, String col) throws java.sql.SQLException {
        int val = rs.getInt(col);
        return rs.wasNull() ? null : val;
    }
}

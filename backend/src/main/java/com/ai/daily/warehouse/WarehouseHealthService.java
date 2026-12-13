package com.ai.daily.warehouse;

import com.ai.daily.screener.EtfResearch;
import com.ai.daily.screener.IndexFundPool;
import com.ai.daily.screener.StockProspectRules;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 纯读库的数据仓覆盖率、风控冷却与队列健康度统计服务（100% 零外呼）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WarehouseHealthService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final JdbcTemplate jdbcTemplate;
    private final WarehouseSchemaGuard schemaGuard;
    private final IndexFundPool indexFundPool;
    private final EtfResearch etfResearch;

    public record SourceCooldownItem(
            String provider,
            boolean cooling,
            long remainingSeconds,
            String lastError
    ) {}

    public record HealthSummary(
            String checkedAt,
            boolean warehouseReady,
            int poolTotal,
            int poolEtfFiveYearReady,
            int domesticIndexTotal,
            int domesticIndexWithConstituents,
            int domesticIndexEarningsReady,
            long catalogStockCount,
            long catalogEtfCount,
            long stocksWithLongPrices,
            long stocksWithPeHistory,
            long stocksWithFinancials,
            String latestSnapshotTradeDate,
            String latestEtfPriceDate,
            Map<String, Long> syncJobsByStatus,
            List<SourceCooldownItem> sourceCooldowns,
            long newsStoredCount,
            String newsLastCrawledAt,
            int aiRefineUsedToday,
            int aiRefineDailyLimit,
            int paperStrategiesEnabled,
            String paperLastSignalDate
    ) {
        public HealthSummary(
                String checkedAt, boolean warehouseReady, int poolTotal, int poolEtfFiveYearReady,
                int domesticIndexTotal, int domesticIndexWithConstituents, int domesticIndexEarningsReady,
                long catalogStockCount, long catalogEtfCount, long stocksWithLongPrices,
                long stocksWithPeHistory, long stocksWithFinancials, String latestSnapshotTradeDate,
                String latestEtfPriceDate, Map<String, Long> syncJobsByStatus,
                List<SourceCooldownItem> sourceCooldowns) {
            this(checkedAt, warehouseReady, poolTotal, poolEtfFiveYearReady,
                    domesticIndexTotal, domesticIndexWithConstituents, domesticIndexEarningsReady,
                    catalogStockCount, catalogEtfCount, stocksWithLongPrices,
                    stocksWithPeHistory, stocksWithFinancials, latestSnapshotTradeDate,
                    latestEtfPriceDate, syncJobsByStatus, sourceCooldowns,
                    0L, null, 0, 40, 0, null);
        }
    }

    public HealthSummary summarize() {
        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        LocalDate today = now.toLocalDate();
        boolean ready = safeSchemaReady();

        List<IndexFundPool.Fund> allFunds = indexFundPool.funds();
        List<IndexFundPool.Fund> domesticFunds = allFunds.stream()
                .filter(f -> !"overseas".equalsIgnoreCase(f.category()))
                .toList();

        int poolEtfFiveYearReady = countPoolFiveYearEtfs(allFunds);
        String latestEtfPriceDate = queryString("SELECT MAX(trade_date) FROM etf_price_history WHERE adjustment_type = 'QFQ'");
        String latestSnapshotDate = queryString("SELECT MAX(trade_date) FROM screener_universe_snapshot");

        int domesticWithConstituents = 0;
        int domesticEarningsReady = 0;
        long catalogStocks = 0;
        long catalogEtfs = 0;
        long stocksWithLongPrices = 0;
        long stocksWithPeHistory = 0;
        long stocksWithFinancials = 0;
        Map<String, Long> jobsByStatus = new LinkedHashMap<>();
        List<SourceCooldownItem> cooldowns = List.of();

        if (ready) {
            List<String> domesticCodes = domesticFunds.stream().map(IndexFundPool.Fund::indexCode).toList();
            Map<String, EtfResearch.Earnings> earningsMap = etfResearch.earnings(domesticCodes, today);
            for (String code : domesticCodes) {
                EtfResearch.Earnings e = earningsMap.get(code);
                if (e != null && e.knownWeight() != null && e.knownWeight().signum() > 0) {
                    domesticWithConstituents++;
                }
                if (e != null && ("SUPPORTED".equals(e.state()) || "WEAK_OR_MIXED".equals(e.state()))) {
                    domesticEarningsReady++;
                }
            }
            catalogStocks = queryLong("SELECT COUNT(*) FROM md_instrument WHERE asset_type = 'STOCK'");
            catalogEtfs = queryLong("SELECT COUNT(*) FROM md_instrument WHERE asset_type = 'ETF'");
            stocksWithLongPrices = queryLong(
                    "SELECT COUNT(*) FROM (SELECT instrument_code FROM md_price_daily "
                            + "WHERE instrument_code LIKE 'STOCK:%' AND adj_type = 'QFQ' "
                            + "GROUP BY instrument_code HAVING COUNT(DISTINCT trade_date) >= 250) t");
            stocksWithPeHistory = queryLong(
                    "SELECT COUNT(DISTINCT instrument_code) FROM md_valuation_daily "
                            + "WHERE instrument_code LIKE 'STOCK:%' AND source = ?",
                    StockProspectRules.VALUATION_SOURCE);
            stocksWithFinancials = queryLong("SELECT COUNT(DISTINCT stock_code) FROM md_financial_report");
            jobsByStatus = queryJobsByStatus();
            cooldowns = querySourceCooldowns();
        }

        long newsStoredCount = queryLong("SELECT COUNT(*) FROM market_news_item");
        String newsLastCrawledAt = queryString("SELECT DATE_FORMAT(MAX(crawled_at), '%Y-%m-%d %H:%i:%s') FROM market_news_item");
        int aiRefineUsedToday = (int) queryLong(
                "SELECT COUNT(*) FROM market_news_item WHERE ai_refined IN (1, 2) AND DATE(updated_at) = ?",
                java.sql.Date.valueOf(today));
        int paperStrategiesEnabled = (int) queryLong("SELECT COUNT(*) FROM quant_strategy WHERE paper_trading_enabled = 1");
        String paperLastSignalDate = queryString("SELECT MAX(last_signal_date) FROM quant_strategy WHERE paper_trading_enabled = 1");

        return new HealthSummary(
                now.format(TS),
                ready,
                allFunds.size(),
                poolEtfFiveYearReady,
                domesticFunds.size(),
                domesticWithConstituents,
                domesticEarningsReady,
                catalogStocks,
                catalogEtfs,
                stocksWithLongPrices,
                stocksWithPeHistory,
                stocksWithFinancials,
                latestSnapshotDate,
                latestEtfPriceDate,
                jobsByStatus,
                cooldowns,
                newsStoredCount,
                newsLastCrawledAt,
                aiRefineUsedToday,
                40,
                paperStrategiesEnabled,
                paperLastSignalDate
        );
    }

    private boolean safeSchemaReady() {
        try {
            return schemaGuard != null && schemaGuard.isReady();
        } catch (RuntimeException e) {
            return false;
        }
    }

    private int countPoolFiveYearEtfs(List<IndexFundPool.Fund> allFunds) {
        List<String> codes = allFunds.stream()
                .map(IndexFundPool.Fund::etfCode)
                .filter(c -> c != null && !c.isBlank())
                .distinct()
                .toList();
        if (codes.isEmpty()) return 0;
        String placeholders = String.join(",", java.util.Collections.nCopies(codes.size(), "?"));
        try {
            Long cnt = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM (SELECT fund_code FROM etf_price_history "
                            + "WHERE adjustment_type = 'QFQ' AND fund_code IN (" + placeholders + ") "
                            + "GROUP BY fund_code, source HAVING COUNT(DISTINCT trade_date) >= 1250) t",
                    Long.class,
                    codes.toArray());
            return cnt == null ? 0 : cnt.intValue();
        } catch (RuntimeException e) {
            log.debug("统计 5 年长日线 ETF 数失败：{}", e.toString());
            return 0;
        }
    }

    private Map<String, Long> queryJobsByStatus() {
        Map<String, Long> map = new LinkedHashMap<>();
        map.put("PENDING", 0L);
        map.put("RUNNING", 0L);
        map.put("DONE", 0L);
        map.put("FAILED", 0L);
        try {
            jdbcTemplate.query(
                    "SELECT status, COUNT(*) AS cnt FROM md_sync_job GROUP BY status",
                    rs -> {
                        String st = rs.getString("status");
                        if (st != null) {
                            map.put(st, rs.getLong("cnt"));
                        }
                    });
        } catch (RuntimeException e) {
            log.debug("统计 md_sync_job 状态失败：{}", e.toString());
        }
        return map;
    }

    private List<SourceCooldownItem> querySourceCooldowns() {
        try {
            return jdbcTemplate.query(
                    "SELECT provider, "
                            + "GREATEST(0, COALESCE(TIMESTAMPDIFF(SECOND, NOW(3), cooldown_until), 0)) AS remain_sec, "
                            + "last_error "
                            + "FROM md_source_state ORDER BY remain_sec DESC, provider ASC",
                    (rs, rowNum) -> {
                        long remain = rs.getLong("remain_sec");
                        return new SourceCooldownItem(
                                rs.getString("provider"),
                                remain > 0,
                                remain,
                                rs.getString("last_error"));
                    });
        } catch (RuntimeException e) {
            log.debug("查询 md_source_state 冷却状态失败：{}", e.toString());
            return new ArrayList<>();
        }
    }

    private long queryLong(String sql, Object... args) {
        try {
            Long val = jdbcTemplate.queryForObject(sql, Long.class, args);
            return val == null ? 0L : val;
        } catch (RuntimeException e) {
            log.debug("健康度计数查询跳过：{}", e.toString());
            return 0L;
        }
    }

    private String queryString(String sql) {
        try {
            return jdbcTemplate.queryForObject(sql, String.class);
        } catch (RuntimeException e) {
            return null;
        }
    }
}

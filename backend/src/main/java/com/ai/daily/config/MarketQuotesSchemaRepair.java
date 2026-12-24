package com.ai.daily.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 「市场行情全历史前复权日 K 持久化表」补建定义（与 {@code V30__market_quotes_kline_daily.sql} 及 {@code init.sql} 逐字段一致）。
 */
public final class MarketQuotesSchemaRepair {

    public static final String TABLE_KLINE_DAILY = "market_quotes_kline_daily";

    static final Map<String, String> CREATE_SQL = new LinkedHashMap<>();

    static {
        CREATE_SQL.put(TABLE_KLINE_DAILY, """
                CREATE TABLE IF NOT EXISTS market_quotes_kline_daily (
                    symbol VARCHAR(16) NOT NULL COMMENT '腾讯标准市场符号（如 sh510300 / sz159915 / sh000001 / sh600519）',
                    trade_date DATE NOT NULL COMMENT '交易日期',
                    open_price DECIMAL(18, 6) NOT NULL COMMENT '前复权开盘价',
                    high_price DECIMAL(18, 6) NOT NULL COMMENT '前复权最高价',
                    low_price DECIMAL(18, 6) NOT NULL COMMENT '前复权最低价',
                    close_price DECIMAL(18, 6) NOT NULL COMMENT '前复权收盘价',
                    volume DECIMAL(24, 4) DEFAULT NULL COMMENT '成交量（手）',
                    pct_change DECIMAL(10, 4) DEFAULT NULL COMMENT '日涨跌幅 %',
                    source VARCHAR(64) NOT NULL COMMENT '数据源标识（tencent-qfq-kline）',
                    fetched_at DATETIME NOT NULL COMMENT '最近同步时间',
                    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                    PRIMARY KEY (symbol, trade_date),
                    INDEX idx_mq_kline_sym_date (symbol, trade_date DESC),
                    INDEX idx_mq_kline_date (trade_date DESC)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='市场行情全历史前复权日K持久化表（ETF/指数/个股）'
                """);
    }

    private MarketQuotesSchemaRepair() {
    }

    public static List<String> allTables() {
        return List.copyOf(CREATE_SQL.keySet());
    }

    public static List<String> missingTables(Iterable<String> existingTables) {
        Set<String> present = SubscriptionSchemaRepair.normalizeNames(existingTables);
        List<String> missing = new ArrayList<>();
        for (String table : CREATE_SQL.keySet()) {
            if (!present.contains(table.toLowerCase(Locale.ROOT))) {
                missing.add(table);
            }
        }
        return missing;
    }

    public static String createSql(String table) {
        String sql = CREATE_SQL.get(table);
        if (sql == null) {
            throw new IllegalArgumentException("未知市场行情日K表: " + table);
        }
        return sql;
    }
}

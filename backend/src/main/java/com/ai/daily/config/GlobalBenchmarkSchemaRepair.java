package com.ai.daily.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 「全球与跨市场风向历史日 K 表」补建定义（与 {@code V28__global_benchmark_kline.sql} 及 {@code init.sql} 逐字段一致）。
 */
public final class GlobalBenchmarkSchemaRepair {

    public static final String TABLE_DAILY = "global_benchmark_daily";

    static final Map<String, String> CREATE_SQL = new LinkedHashMap<>();

    static {
        CREATE_SQL.put(TABLE_DAILY, """
                CREATE TABLE IF NOT EXISTS global_benchmark_daily (
                    symbol VARCHAR(32) NOT NULL COMMENT '跨市场指标代码（如 usIXIC / usHXC / gb_sox / hf_OIL / DINIW / fx_susdcnh）',
                    trade_date DATE NOT NULL COMMENT '交易日期',
                    open_price DECIMAL(18, 6) NOT NULL COMMENT '开盘价',
                    high_price DECIMAL(18, 6) NOT NULL COMMENT '最高价',
                    low_price DECIMAL(18, 6) NOT NULL COMMENT '最低价',
                    close_price DECIMAL(18, 6) NOT NULL COMMENT '收盘价',
                    volume DECIMAL(24, 4) DEFAULT NULL COMMENT '成交量（无量纲或外汇品种可为空）',
                    pct_change DECIMAL(10, 4) DEFAULT NULL COMMENT '日涨跌幅 %',
                    source VARCHAR(64) NOT NULL COMMENT '日K数据源标识',
                    fetched_at DATETIME NOT NULL COMMENT '最近同步时间',
                    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                    PRIMARY KEY (symbol, trade_date),
                    INDEX idx_global_bm_daily_sym_date (symbol, trade_date DESC)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='全球与跨市场风向历史日K表'
                """);
    }

    private GlobalBenchmarkSchemaRepair() {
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
            throw new IllegalArgumentException("未知跨市场日K表: " + table);
        }
        return sql;
    }
}

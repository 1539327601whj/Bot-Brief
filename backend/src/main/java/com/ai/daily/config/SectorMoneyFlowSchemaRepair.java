package com.ai.daily.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 「A 股 48 行业板块每日收盘主动资金流向历史账本」表结构自愈定义（与 {@code V31__sector_moneyflow_daily.sql} 及 {@code init.sql} 逐字段一致）。
 */
public final class SectorMoneyFlowSchemaRepair {

    public static final String TABLE_SECTOR_MONEYFLOW = "market_sector_moneyflow_daily";

    static final Map<String, String> CREATE_SQL = new LinkedHashMap<>();

    static {
        CREATE_SQL.put(TABLE_SECTOR_MONEYFLOW, """
                CREATE TABLE IF NOT EXISTS market_sector_moneyflow_daily (
                    trade_date DATE NOT NULL COMMENT '归属交易日（北京时间）',
                    sector_code VARCHAR(32) NOT NULL COMMENT '新浪行业板块代码（如 new_jrhy / new_dzqj）',
                    sector_name VARCHAR(64) NOT NULL COMMENT '行业板块名称（如 金融行业 / 电子器件）',
                    inflow_amount DECIMAL(22, 2) DEFAULT NULL COMMENT '总流入金额（元）',
                    outflow_amount DECIMAL(22, 2) DEFAULT NULL COMMENT '总流出金额（元）',
                    net_amount DECIMAL(22, 2) NOT NULL COMMENT '净流入金额（元，正=净流入，负=净流出）',
                    net_ratio_pct DECIMAL(10, 4) DEFAULT NULL COMMENT '净流入占比 %',
                    pct_change DECIMAL(10, 4) DEFAULT NULL COMMENT '板块平均涨跌幅 %',
                    leader_symbol VARCHAR(16) DEFAULT NULL COMMENT '代表股代码（如 sh600036）',
                    leader_name VARCHAR(64) DEFAULT NULL COMMENT '代表股名称',
                    leader_pct_change DECIMAL(10, 4) DEFAULT NULL COMMENT '代表股涨跌幅 %',
                    source VARCHAR(32) NOT NULL DEFAULT 'sina-moneyflow' COMMENT '数据源标识',
                    captured_at DATETIME NOT NULL COMMENT '抓取归档时间',
                    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                    PRIMARY KEY (trade_date, sector_code),
                    INDEX idx_smf_sector_date (sector_code, trade_date DESC),
                    INDEX idx_smf_date_net (trade_date DESC, net_amount DESC)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='A股48行业板块每日收盘主动资金流向历史账本（新浪口径）'
                """);
    }

    private SectorMoneyFlowSchemaRepair() {}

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
            throw new IllegalArgumentException("未知板块资金流向账本表: " + table);
        }
        return sql;
    }
}

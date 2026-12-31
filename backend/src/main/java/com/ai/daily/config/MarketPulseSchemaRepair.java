package com.ai.daily.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 「市场观察 · ETF 消息面历史回测账本」表结构与增量列补建定义（与 {@code V16} / {@code V34} 逐字段对齐）。
 */
public final class MarketPulseSchemaRepair {

    public static final String TABLE_JOURNAL = "market_pulse_signal_journal";

    static final Map<String, String> CREATE_SQL = new LinkedHashMap<>();
    static final Map<String, String> EXTRA_COLUMN_SQL = new LinkedHashMap<>();

    static {
        CREATE_SQL.put(TABLE_JOURNAL, """
                CREATE TABLE IF NOT EXISTS market_pulse_signal_journal (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    signal_date DATE NOT NULL COMMENT '信号记录交易日',
                    etf_code VARCHAR(16) NOT NULL COMMENT '6位ETF代码',
                    etf_name VARCHAR(100) NOT NULL COMMENT 'ETF简称',
                    signal_type VARCHAR(16) NOT NULL COMMENT 'BULLISH / BEARISH / WAIT',
                    sentiment_score INT NOT NULL DEFAULT 0 COMMENT '合成情绪分 -100..100',
                    base_price DECIMAL(18, 6) DEFAULT NULL COMMENT '信号当日参考价格',
                    lead_news_title VARCHAR(500) DEFAULT NULL COMMENT '当日头号触发新闻标题',
                    lead_news_tier VARCHAR(8) DEFAULT NULL COMMENT 'L1 / L2 / L3',
                    t1_return_pct DECIMAL(12, 4) DEFAULT NULL COMMENT 'T+1交易日真实涨跌幅%',
                    t3_return_pct DECIMAL(12, 4) DEFAULT NULL COMMENT 'T+3交易日真实累计涨跌幅%',
                    t5_return_pct DECIMAL(12, 4) DEFAULT NULL COMMENT 'T+5交易日真实累计涨跌幅%',
                    t10_return_pct DECIMAL(12, 4) DEFAULT NULL COMMENT 'T+10交易日真实累计涨跌幅%',
                    t20_return_pct DECIMAL(12, 4) DEFAULT NULL COMMENT 'T+20交易日真实累计涨跌幅%',
                    t60_return_pct DECIMAL(12, 4) DEFAULT NULL COMMENT 'T+60交易日真实累计涨跌幅%',
                    t1_excess_pct DECIMAL(12, 4) DEFAULT NULL COMMENT 'T+1相对沪深300超额收益%',
                    t3_excess_pct DECIMAL(12, 4) DEFAULT NULL COMMENT 'T+3相对沪深300超额收益%',
                    t5_excess_pct DECIMAL(12, 4) DEFAULT NULL COMMENT 'T+5相对沪深300超额收益%',
                    t10_excess_pct DECIMAL(12, 4) DEFAULT NULL COMMENT 'T+10相对沪深300超额收益%',
                    t20_excess_pct DECIMAL(12, 4) DEFAULT NULL COMMENT 'T+20相对沪深300超额收益%',
                    t60_excess_pct DECIMAL(12, 4) DEFAULT NULL COMMENT 'T+60相对沪深300超额收益%',
                    valuation_zone VARCHAR(16) DEFAULT NULL COMMENT '信号日估值/位置区间：LOW / MID / HIGH / UNKNOWN',
                    valuation_basis VARCHAR(24) DEFAULT NULL COMMENT '信号日估值口径：PE_PERCENTILE / PRICE_1Y / NONE',
                    valuation_percentile DECIMAL(8, 2) DEFAULT NULL COMMENT '信号日PE分位或1年价格分位%',
                    sector_name VARCHAR(48) DEFAULT NULL COMMENT '信号日所属行业/板块名',
                    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                    CONSTRAINT chk_market_pulse_journal_signal CHECK (signal_type IN ('BULLISH','BEARISH','WAIT')),
                    UNIQUE KEY uk_market_pulse_journal_day_etf (signal_date, etf_code),
                    INDEX idx_market_pulse_journal_etf_date (etf_code, signal_date DESC)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='ETF消息面信号历史回测账本'
                """);

        EXTRA_COLUMN_SQL.put("t10_return_pct",
                "ALTER TABLE market_pulse_signal_journal ADD COLUMN t10_return_pct DECIMAL(12, 4) DEFAULT NULL COMMENT 'T+10交易日真实累计涨跌幅%'");
        EXTRA_COLUMN_SQL.put("t20_return_pct",
                "ALTER TABLE market_pulse_signal_journal ADD COLUMN t20_return_pct DECIMAL(12, 4) DEFAULT NULL COMMENT 'T+20交易日真实累计涨跌幅%'");
        EXTRA_COLUMN_SQL.put("t60_return_pct",
                "ALTER TABLE market_pulse_signal_journal ADD COLUMN t60_return_pct DECIMAL(12, 4) DEFAULT NULL COMMENT 'T+60交易日真实累计涨跌幅%'");
        EXTRA_COLUMN_SQL.put("t1_excess_pct",
                "ALTER TABLE market_pulse_signal_journal ADD COLUMN t1_excess_pct DECIMAL(12, 4) DEFAULT NULL COMMENT 'T+1相对沪深300超额收益%'");
        EXTRA_COLUMN_SQL.put("t3_excess_pct",
                "ALTER TABLE market_pulse_signal_journal ADD COLUMN t3_excess_pct DECIMAL(12, 4) DEFAULT NULL COMMENT 'T+3相对沪深300超额收益%'");
        EXTRA_COLUMN_SQL.put("t5_excess_pct",
                "ALTER TABLE market_pulse_signal_journal ADD COLUMN t5_excess_pct DECIMAL(12, 4) DEFAULT NULL COMMENT 'T+5相对沪深300超额收益%'");
        EXTRA_COLUMN_SQL.put("t10_excess_pct",
                "ALTER TABLE market_pulse_signal_journal ADD COLUMN t10_excess_pct DECIMAL(12, 4) DEFAULT NULL COMMENT 'T+10相对沪深300超额收益%'");
        EXTRA_COLUMN_SQL.put("t20_excess_pct",
                "ALTER TABLE market_pulse_signal_journal ADD COLUMN t20_excess_pct DECIMAL(12, 4) DEFAULT NULL COMMENT 'T+20相对沪深300超额收益%'");
        EXTRA_COLUMN_SQL.put("t60_excess_pct",
                "ALTER TABLE market_pulse_signal_journal ADD COLUMN t60_excess_pct DECIMAL(12, 4) DEFAULT NULL COMMENT 'T+60相对沪深300超额收益%'");
        EXTRA_COLUMN_SQL.put("valuation_zone",
                "ALTER TABLE market_pulse_signal_journal ADD COLUMN valuation_zone VARCHAR(16) DEFAULT NULL COMMENT '信号日估值/位置区间：LOW / MID / HIGH / UNKNOWN'");
        EXTRA_COLUMN_SQL.put("valuation_basis",
                "ALTER TABLE market_pulse_signal_journal ADD COLUMN valuation_basis VARCHAR(24) DEFAULT NULL COMMENT '信号日估值口径：PE_PERCENTILE / PRICE_1Y / NONE'");
        EXTRA_COLUMN_SQL.put("valuation_percentile",
                "ALTER TABLE market_pulse_signal_journal ADD COLUMN valuation_percentile DECIMAL(8, 2) DEFAULT NULL COMMENT '信号日PE分位或1年价格分位%'");
        EXTRA_COLUMN_SQL.put("sector_name",
                "ALTER TABLE market_pulse_signal_journal ADD COLUMN sector_name VARCHAR(48) DEFAULT NULL COMMENT '信号日所属行业/板块名'");
    }

    private MarketPulseSchemaRepair() {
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
            throw new IllegalArgumentException("未知消息面回测账本表: " + table);
        }
        return sql;
    }

    public static List<String> missingColumns(Iterable<String> existingColumns) {
        Set<String> present = SubscriptionSchemaRepair.normalizeNames(existingColumns);
        List<String> missing = new ArrayList<>();
        for (String col : EXTRA_COLUMN_SQL.keySet()) {
            if (!present.contains(col.toLowerCase(Locale.ROOT))) {
                missing.add(col);
            }
        }
        return missing;
    }

    public static String addColumnSql(String column) {
        String sql = EXTRA_COLUMN_SQL.get(column);
        if (sql == null) {
            throw new IllegalArgumentException("未知消息面账本增量列: " + column);
        }
        return sql;
    }
}

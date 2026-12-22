package com.ai.daily.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 「交易日盘前 ETF 作战简报与事后验证账本」表结构补建定义（与 {@code V27__pre_market_etf_briefing.sql} 逐字段对齐）。
 */
public final class PreMarketSchemaRepair {

    public static final String TABLE_BRIEFING = "pre_market_etf_briefing";
    public static final String TABLE_PICK_TRACK = "pre_market_etf_pick_track";

    static final Map<String, String> CREATE_SQL = new LinkedHashMap<>();

    static {
        CREATE_SQL.put(TABLE_BRIEFING, """
                CREATE TABLE IF NOT EXISTS pre_market_etf_briefing (
                    trade_date DATE NOT NULL PRIMARY KEY COMMENT '归属交易日（北京时间）',
                    window_start DATETIME NOT NULL COMMENT '隔夜资讯窗口起点（上个交易日 15:00）',
                    window_end DATETIME NOT NULL COMMENT '隔夜资讯窗口终点（生成时刻 / 09:25）',
                    market_summary VARCHAR(600) DEFAULT NULL COMMENT '盘前隔夜外盘、昨日量能与主线一句话总览',
                    overnight_snapshot_json MEDIUMTEXT DEFAULT NULL COMMENT '隔夜外盘、昨日资金流摘要与今日宏观日历 JSON',
                    headline_events_json MEDIUMTEXT DEFAULT NULL COMMENT '昨日收盘至今 Top 最重要消息面 JSON',
                    etf_decisions_json MEDIUMTEXT DEFAULT NULL COMMENT '全市场核心 ETF 盘前逐只决策（利好/利空/短线/长线/进场节奏/竞价核验）JSON',
                    summary_markdown MEDIUMTEXT DEFAULT NULL COMMENT 'DeepSeek 盘前总策略或纯规则降级总结 Markdown',
                    ai_generated TINYINT NOT NULL DEFAULT 0 COMMENT '是否由 DeepSeek 生成盘前总策略',
                    auction_checked TINYINT NOT NULL DEFAULT 0 COMMENT '09:26 集合竞价防追高哨兵是否已完成校验',
                    auction_checked_at DATETIME DEFAULT NULL COMMENT '集合竞价核验完成时间',
                    pushed TINYINT NOT NULL DEFAULT 0 COMMENT '是否已完成盘前推送',
                    generated_at DATETIME NOT NULL COMMENT '最近生成时间',
                    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                    INDEX idx_pre_market_briefing_gen (generated_at DESC)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='交易日盘前全市场 ETF 作战简报归档'
                """);

        CREATE_SQL.put(TABLE_PICK_TRACK, """
                CREATE TABLE IF NOT EXISTS pre_market_etf_pick_track (
                    trade_date DATE NOT NULL COMMENT '盘前推荐归属交易日',
                    etf_code CHAR(6) NOT NULL COMMENT '6位 ETF 代码',
                    etf_name VARCHAR(100) NOT NULL COMMENT 'ETF 简称',
                    horizon VARCHAR(24) NOT NULL COMMENT '分档：RESONANCE / SHORT_TERM / LONG_TERM / AVOID',
                    action_stance VARCHAR(80) NOT NULL COMMENT '盘前进场节奏结论',
                    signal_type VARCHAR(16) NOT NULL COMMENT 'BULLISH / BEARISH / WAIT',
                    prev_close DECIMAL(12, 4) DEFAULT NULL COMMENT '上一交易日收盘价',
                    auction_open_price DECIMAL(12, 4) DEFAULT NULL COMMENT '09:26 集合竞价开盘参考价',
                    auction_gap_pct DECIMAL(10, 4) DEFAULT NULL COMMENT '集合竞价高开/低开幅度 %',
                    auction_premium_pct DECIMAL(10, 4) DEFAULT NULL COMMENT '集合竞价实时 IOPV 溢价率 %',
                    auction_verdict VARCHAR(32) DEFAULT NULL COMMENT '竞价判定：RATIONAL / GAP_WARN / OVERHEATED / GAP_DOWN',
                    t0_close_return_pct DECIMAL(10, 4) DEFAULT NULL COMMENT '当日收盘涨跌幅 %（vs 昨收）',
                    t0_intraday_return_pct DECIMAL(10, 4) DEFAULT NULL COMMENT '当日开盘至收盘收益 %（防追高验证）',
                    t3_return_pct DECIMAL(10, 4) DEFAULT NULL COMMENT 'T+3 累计涨跌幅 %',
                    t5_return_pct DECIMAL(10, 4) DEFAULT NULL COMMENT 'T+5 累计涨跌幅 %',
                    settled_at DATETIME DEFAULT NULL COMMENT '最近一次盘后零外呼结算时间',
                    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                    PRIMARY KEY (trade_date, etf_code),
                    INDEX idx_pre_market_track_horizon (horizon, trade_date DESC),
                    INDEX idx_pre_market_track_unsettled (settled_at, trade_date DESC)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='盘前 ETF 建议事后 T+0/T+3/T+5 真实兑现验证账本'
                """);
    }

    private PreMarketSchemaRepair() {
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
            throw new IllegalArgumentException("未知盘前 ETF 简报表: " + table);
        }
        return sql;
    }
}

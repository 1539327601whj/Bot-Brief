package com.ai.daily.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 「交易日盘中实时 ETF 作战简报（09:00-15:00）」表结构自愈定义（与 {@code V29__intraday_etf_briefing.sql} 及 {@code init.sql} 逐字段一致）。
 */
public final class IntradaySchemaRepair {

    public static final String TABLE_INTRADAY_BRIEFING = "intraday_etf_briefing";

    static final Map<String, String> CREATE_SQL = new LinkedHashMap<>();

    static {
        CREATE_SQL.put(TABLE_INTRADAY_BRIEFING, """
                CREATE TABLE IF NOT EXISTS intraday_etf_briefing (
                    trade_date DATE NOT NULL PRIMARY KEY COMMENT '归属交易日（北京时间）',
                    window_start DATETIME NOT NULL COMMENT '盘中资讯窗口起点（当日 09:00:00）',
                    window_end DATETIME NOT NULL COMMENT '盘中资讯窗口终点（生成时刻，封顶当日 15:00:00）',
                    session_phase VARCHAR(24) NOT NULL COMMENT '盘中阶段：PRE_OPEN / MORNING / MIDDAY / AFTERNOON / CLOSED',
                    market_summary VARCHAR(600) DEFAULT NULL COMMENT '盘中大盘、实时量能、新增要闻与主线一句话总览',
                    intraday_snapshot_json MEDIUMTEXT DEFAULT NULL COMMENT '盘中指数、实时成交额对比、跨市场快照与盘前兑现对照 JSON',
                    headline_events_json MEDIUMTEXT DEFAULT NULL COMMENT '今日 09:00 至今新增高价值五源快讯 Top 列表 JSON',
                    etf_signals_json MEDIUMTEXT DEFAULT NULL COMMENT '全市场核心 ETF 盘中四档态势（催化走强/低位承接/冲高预警/利空防守）JSON',
                    summary_markdown MEDIUMTEXT DEFAULT NULL COMMENT 'DeepSeek 盘中总策略或规则降级总结 Markdown',
                    ai_generated TINYINT NOT NULL DEFAULT 0 COMMENT '是否由 DeepSeek 生成盘中总策略',
                    ai_checkpoint VARCHAR(32) DEFAULT NULL COMMENT 'AI 总结节点：MIDDAY_1135 / LATE_1425 / MANUAL / RULE_LIVE',
                    news_count INT NOT NULL DEFAULT 0 COMMENT '今日 09:00 至今高价值盘中新消息条数',
                    pushed TINYINT NOT NULL DEFAULT 0 COMMENT '是否已完成盘中推送',
                    last_pushed_at DATETIME DEFAULT NULL COMMENT '最近一次盘中推送时间',
                    generated_at DATETIME NOT NULL COMMENT '最近生成或归档时间',
                    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                    INDEX idx_intraday_briefing_gen (generated_at DESC)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='交易日盘中实时 ETF 作战简报归档（09:00-15:00）'
                """);
    }

    private IntradaySchemaRepair() {}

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
            throw new IllegalArgumentException("未知盘中作战简报表: " + table);
        }
        return sql;
    }
}

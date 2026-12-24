package com.ai.daily.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 「市场观察 · 盘前/盘中推送与哨兵手动开关」表结构自愈定义（与 {@code V32__market_watch_push_settings.sql} 及 {@code init.sql} 完全一致）。
 */
public final class MarketWatchPushSettingsSchemaRepair {

    public static final String TABLE_PUSH_SETTINGS = "market_watch_push_settings";

    static final Map<String, String> CREATE_SQL = new LinkedHashMap<>();

    static {
        CREATE_SQL.put(TABLE_PUSH_SETTINGS, """
                CREATE TABLE IF NOT EXISTS market_watch_push_settings (
                    user_id BIGINT NOT NULL COMMENT '用户 ID',
                    pre_market_push_enabled TINYINT(1) NOT NULL DEFAULT 1 COMMENT '是否开启 08:40 盘前 ETF 作战简报自动推送',
                    auction_alert_push_enabled TINYINT(1) NOT NULL DEFAULT 1 COMMENT '是否开启 09:26 集合竞价防追高预警推送',
                    intraday_midday_push_enabled TINYINT(1) NOT NULL DEFAULT 1 COMMENT '是否开启 11:35 盘中午间复盘自动推送',
                    intraday_late_push_enabled TINYINT(1) NOT NULL DEFAULT 1 COMMENT '是否开启 14:25 盘中尾盘决断自动推送',
                    sentinel_push_enabled TINYINT(1) NOT NULL DEFAULT 1 COMMENT '是否开启 09:25-15:05 盘中重磅突发哨兵推送',
                    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                    PRIMARY KEY (user_id)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='市场观察盘前/盘中定时推送与突发哨兵用户级手动开关'
                """);
    }

    private MarketWatchPushSettingsSchemaRepair() {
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
            throw new IllegalArgumentException("未知市场观察推送开关表: " + table);
        }
        return sql;
    }
}

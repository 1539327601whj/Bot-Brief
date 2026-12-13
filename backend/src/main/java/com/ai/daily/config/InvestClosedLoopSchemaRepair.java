package com.ai.daily.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * V24 投研闭环增强表与增量列启动幂等补建定义（与 {@code V24__invest_closed_loop_upgrade.sql} 对齐，ADR-034）。
 */
public final class InvestClosedLoopSchemaRepair {

    public static final String TABLE_WATCHLIST = "user_watchlist_item";
    public static final String TABLE_CNINFO_ANN = "market_cninfo_announcement";
    public static final String TABLE_PAPER_NAV = "quant_paper_nav_daily";
    public static final String TABLE_NEWS_KW_WATCH = "user_news_keyword_watch";

    static final Map<String, String> CREATE_SQL = new LinkedHashMap<>();
    static final Map<String, String> PORTFOLIO_ACCOUNT_EXTRA_COLS = new LinkedHashMap<>();

    static {
        CREATE_SQL.put(TABLE_WATCHLIST, """
                CREATE TABLE IF NOT EXISTS user_watchlist_item (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    user_id BIGINT NOT NULL COMMENT '所属用户ID',
                    raw_code VARCHAR(16) NOT NULL COMMENT '6位证券代码',
                    asset_type VARCHAR(16) NOT NULL DEFAULT 'ETF' COMMENT '资产类型：ETF / STOCK',
                    name VARCHAR(120) NOT NULL COMMENT '证券简称',
                    note VARCHAR(255) DEFAULT NULL COMMENT '个人观察备注',
                    target_buy_price DECIMAL(14, 4) DEFAULT NULL COMMENT '心理击球/观察目标价（元，可选）',
                    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                    UNIQUE KEY uk_user_watchlist_code (user_id, raw_code),
                    INDEX idx_user_watchlist_updated (user_id, updated_at DESC)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='个人云端自选观察池（跨端同步、联动资讯过滤与到价提醒）'
                """);

        CREATE_SQL.put(TABLE_CNINFO_ANN, """
                CREATE TABLE IF NOT EXISTS market_cninfo_announcement (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    announcement_id VARCHAR(64) NOT NULL COMMENT '巨潮官方公告唯一ID',
                    sec_code VARCHAR(16) NOT NULL COMMENT '6位股票代码',
                    sec_name VARCHAR(80) NOT NULL COMMENT '证券简称',
                    title VARCHAR(320) NOT NULL COMMENT '公告标题',
                    category VARCHAR(32) NOT NULL COMMENT '分类：业绩预告 / 增持回购 / 分红派息 / 减持提示 / 并购重组 / 监管风险 / 定期报告 / 重大事项',
                    importance VARCHAR(8) NOT NULL DEFAULT 'L2' COMMENT '重要度：L1 / L2 / L3',
                    polarity VARCHAR(16) NOT NULL DEFAULT 'NEUTRAL' COMMENT '方向：BULLISH / BEARISH / NEUTRAL',
                    publish_time DATETIME NOT NULL COMMENT '公告发布时间（北京时间）',
                    publish_date DATE NOT NULL COMMENT '公告发布日期',
                    pdf_url VARCHAR(600) DEFAULT NULL COMMENT '巨潮官方 PDF 原文链接',
                    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    UNIQUE KEY uk_cninfo_ann_id (announcement_id),
                    INDEX idx_cninfo_code_date (sec_code, publish_date DESC, publish_time DESC),
                    INDEX idx_cninfo_date (publish_date DESC)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='持仓与自选个股巨潮官方一手公告防雷雷达库'
                """);

        CREATE_SQL.put(TABLE_PAPER_NAV, """
                CREATE TABLE IF NOT EXISTS quant_paper_nav_daily (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    strategy_id BIGINT NOT NULL COMMENT '关联策略 ID',
                    user_id BIGINT NOT NULL COMMENT '所属用户 ID',
                    trade_date DATE NOT NULL COMMENT '交易日（北京时间）',
                    nav DECIMAL(14, 6) NOT NULL DEFAULT 1.000000 COMMENT '样本外模拟盘累计单位净值（首日=1.0）',
                    benchmark_nav DECIMAL(14, 6) DEFAULT NULL COMMENT '同期基准 ETF 累计单位净值（首日=1.0）',
                    equity DECIMAL(18, 2) NOT NULL COMMENT '当日估算总权益（元）',
                    daily_return_pct DECIMAL(10, 4) NOT NULL DEFAULT 0.0000 COMMENT '当日模拟收益率（%）',
                    position_summary VARCHAR(400) DEFAULT NULL COMMENT '当日目标持仓简报',
                    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                    UNIQUE KEY uk_paper_nav_strategy_date (strategy_id, trade_date),
                    INDEX idx_paper_nav_user_date (user_id, trade_date DESC)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='策略模拟盘样本外每日跟踪净值账本'
                """);

        CREATE_SQL.put(TABLE_NEWS_KW_WATCH, """
                CREATE TABLE IF NOT EXISTS user_news_keyword_watch (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    user_id BIGINT NOT NULL COMMENT '所属用户ID',
                    keyword VARCHAR(64) NOT NULL COMMENT '自定义监控关键词（如 固态电池 / 人形机器人）',
                    label VARCHAR(80) DEFAULT NULL COMMENT '展示标签备注',
                    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    UNIQUE KEY uk_news_kw_watch_user_kw (user_id, keyword),
                    INDEX idx_news_kw_watch_user (user_id, id DESC)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='实时资讯用户自定义关键词监控雷达'
                """);

        PORTFOLIO_ACCOUNT_EXTRA_COLS.put("quiet_hours_enabled",
                "ALTER TABLE user_portfolio_account ADD COLUMN quiet_hours_enabled TINYINT NOT NULL DEFAULT 1 COMMENT '是否开启夜间免打扰'");
        PORTFOLIO_ACCOUNT_EXTRA_COLS.put("quiet_start_hour",
                "ALTER TABLE user_portfolio_account ADD COLUMN quiet_start_hour INT NOT NULL DEFAULT 22 COMMENT '免打扰开始小时(0..23)'");
        PORTFOLIO_ACCOUNT_EXTRA_COLS.put("quiet_end_hour",
                "ALTER TABLE user_portfolio_account ADD COLUMN quiet_end_hour INT NOT NULL DEFAULT 7 COMMENT '免打扰结束小时(0..23)'");
    }

    private InvestClosedLoopSchemaRepair() {}

    public static List<String> requiredTables() {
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
            throw new IllegalArgumentException("未知 V24 闭环表: " + table);
        }
        return sql;
    }

    public static List<String> missingAccountColumns(Iterable<String> existingCols) {
        Set<String> present = SubscriptionSchemaRepair.normalizeNames(existingCols);
        List<String> missing = new ArrayList<>();
        for (String col : PORTFOLIO_ACCOUNT_EXTRA_COLS.keySet()) {
            if (!present.contains(col.toLowerCase(Locale.ROOT))) {
                missing.add(col);
            }
        }
        return missing;
    }

    public static String addAccountColumnSql(String col) {
        String sql = PORTFOLIO_ACCOUNT_EXTRA_COLS.get(col);
        if (sql == null) {
            throw new IllegalArgumentException("未知账户增量列: " + col);
        }
        return sql;
    }
}

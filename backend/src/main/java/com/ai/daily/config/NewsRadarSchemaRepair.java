package com.ai.daily.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 「实时资讯雷达（/news-radar）」表结构与增量列启动幂等补建定义（与 {@code V20} / {@code V21} 对齐）。
 */
public final class NewsRadarSchemaRepair {

    public static final String TABLE_NEWS_ITEM = "market_news_item";

    static final Map<String, String> CREATE_SQL = new LinkedHashMap<>();
    static final Map<String, String> EXTRA_COLUMN_SQL = new LinkedHashMap<>();

    static {
        CREATE_SQL.put(TABLE_NEWS_ITEM, """
                CREATE TABLE IF NOT EXISTS market_news_item (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    fingerprint VARCHAR(64) NOT NULL COMMENT '跨源去重指纹（规范化标题哈希）',
                    title VARCHAR(320) NOT NULL COMMENT '提炼后的清晰标题',
                    content MEDIUMTEXT NOT NULL COMMENT '清洗后的正文摘要/全文',
                    source VARCHAR(48) NOT NULL COMMENT '主来源（新浪财经7x24/同花顺快讯/华尔街见闻7x24/东财资讯）',
                    corroborated_sources VARCHAR(200) DEFAULT NULL COMMENT '多源印证来源列表（逗号分隔）',
                    url VARCHAR(600) DEFAULT NULL COMMENT '原文链接',
                    published_at DATETIME NOT NULL COMMENT '新闻发布时间（北京时间）',
                    publish_date DATE NOT NULL COMMENT '新闻发布日期（按天筛选索引键）',
                    crawled_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '首次爬取入库时间',
                    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '最近更新时间',
                    tier VARCHAR(8) NOT NULL DEFAULT 'L3' COMMENT '重要度级别：L1 / L2 / L3',
                    tier_label VARCHAR(32) NOT NULL COMMENT '重要度中文标签',
                    importance_score INT NOT NULL DEFAULT 30 COMMENT '综合重要度评分 0..100',
                    source_important TINYINT NOT NULL DEFAULT 0 COMMENT '原媒体是否标红/重磅',
                    polarity VARCHAR(16) NOT NULL DEFAULT 'NEUTRAL' COMMENT '整体方向：BULLISH / BEARISH / MIXED / NEUTRAL',
                    polarity_label VARCHAR(24) NOT NULL COMMENT '方向中文标签：利好 / 利空 / 多空交织 / 中性',
                    polarity_reason VARCHAR(255) DEFAULT NULL COMMENT '极性判定依据摘要',
                    validity_hours INT NOT NULL DEFAULT 24 COMMENT '预估影响有效时长（小时）',
                    valid_until DATETIME NOT NULL COMMENT '预计影响截止时间（用于筛选目前有效要闻）',
                    validity_label VARCHAR(48) DEFAULT NULL COMMENT '时效周期说明',
                    impacts_json MEDIUMTEXT NOT NULL COMMENT 'JSON数组：每条具体利好/利空对象（代码、名称、板块、方向、理由）',
                    target_codes VARCHAR(500) DEFAULT NULL COMMENT '逗号包裹的关联代码串（如 ,510300,512000,）',
                    raw_tags VARCHAR(255) DEFAULT NULL COMMENT '原始媒体标签',
                    ai_refined TINYINT NOT NULL DEFAULT 0 COMMENT '是否已完成 DeepSeek 语义精标',
                    ai_note VARCHAR(500) DEFAULT NULL COMMENT 'DeepSeek 一句话传导逻辑精解',
                    stock_codes VARCHAR(400) DEFAULT NULL COMMENT '逗号包裹的关联 A 股个股 6 位代码串',
                    lead_etf_code VARCHAR(16) DEFAULT NULL COMMENT '头号受影响代表 ETF 代码（用于 T+N 兑现回测）',
                    t1_return_pct DECIMAL(10, 4) DEFAULT NULL COMMENT '头号 ETF 发布后 T+1 交易日涨跌幅%',
                    t3_return_pct DECIMAL(10, 4) DEFAULT NULL COMMENT '头号 ETF 发布后 T+3 交易日累计涨跌幅%',
                    UNIQUE KEY uk_market_news_fingerprint (fingerprint),
                    INDEX idx_market_news_pub_date_time (publish_date, published_at DESC),
                    INDEX idx_market_news_pub_time (published_at DESC),
                    INDEX idx_market_news_valid_score (valid_until, importance_score DESC),
                    INDEX idx_market_news_polarity_date (polarity, publish_date)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='多源实时财经新闻与利好利空标的映射库'
                """);

        EXTRA_COLUMN_SQL.put("ai_refined",
                "ALTER TABLE market_news_item ADD COLUMN ai_refined TINYINT NOT NULL DEFAULT 0 COMMENT '是否已完成 DeepSeek 语义精标'");
        EXTRA_COLUMN_SQL.put("ai_note",
                "ALTER TABLE market_news_item ADD COLUMN ai_note VARCHAR(500) DEFAULT NULL COMMENT 'DeepSeek 一句话传导逻辑精解'");
        EXTRA_COLUMN_SQL.put("stock_codes",
                "ALTER TABLE market_news_item ADD COLUMN stock_codes VARCHAR(400) DEFAULT NULL COMMENT '逗号包裹的关联 A 股个股 6 位代码串'");
        EXTRA_COLUMN_SQL.put("lead_etf_code",
                "ALTER TABLE market_news_item ADD COLUMN lead_etf_code VARCHAR(16) DEFAULT NULL COMMENT '头号受影响代表 ETF 代码'");
        EXTRA_COLUMN_SQL.put("t1_return_pct",
                "ALTER TABLE market_news_item ADD COLUMN t1_return_pct DECIMAL(10, 4) DEFAULT NULL COMMENT 'T+1交易日涨跌幅%'");
        EXTRA_COLUMN_SQL.put("t3_return_pct",
                "ALTER TABLE market_news_item ADD COLUMN t3_return_pct DECIMAL(10, 4) DEFAULT NULL COMMENT 'T+3交易日累计涨跌幅%'");
    }

    private NewsRadarSchemaRepair() {}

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
            throw new IllegalArgumentException("未知实时资讯雷达表: " + table);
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
            throw new IllegalArgumentException("未知增量列: " + column);
        }
        return sql;
    }
}

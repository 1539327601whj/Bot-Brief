package com.ai.daily.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 「实时资讯雷达（/news-radar）」表结构与增量列启动幂等补建定义（与 {@code V20} / {@code V21} / {@code V23} 对齐）。
 */
public final class NewsRadarSchemaRepair {

    public static final String TABLE_NEWS_ITEM = "market_news_item";
    public static final String TABLE_MACRO_CALENDAR = "macro_calendar_event";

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
                    INDEX idx_market_news_polarity_date (polarity, publish_date),
                    INDEX idx_market_news_ai_updated (ai_refined, updated_at),
                    INDEX idx_market_news_crawled_at (crawled_at)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='多源实时财经新闻与利好利空标的映射库'
                """);

        CREATE_SQL.put(TABLE_MACRO_CALENDAR, """
                CREATE TABLE IF NOT EXISTS macro_calendar_event (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    event_key VARCHAR(80) NOT NULL COMMENT '唯一事件键（wscn:<id> 或 日期|标题哈希）',
                    wscn_id VARCHAR(40) DEFAULT NULL COMMENT '华尔街见闻原始日程 ID',
                    calendar_type VARCHAR(8) NOT NULL DEFAULT 'FE' COMMENT '类型：FD 经济数据 / FE 重磅事件会议财报',
                    event_time DATETIME NOT NULL COMMENT '预定发生/公布时间（北京时间）',
                    event_date DATE NOT NULL COMMENT '预定日期（筛选索引键）',
                    country VARCHAR(48) NOT NULL COMMENT '国家/地区',
                    country_code VARCHAR(16) DEFAULT NULL COMMENT '国家/地区编码',
                    title VARCHAR(320) NOT NULL COMMENT '重大事件标题',
                    importance INT NOT NULL DEFAULT 3 COMMENT '重要度星级 1..4',
                    actual VARCHAR(64) DEFAULT NULL COMMENT '实际公布值',
                    forecast VARCHAR(64) DEFAULT NULL COMMENT '市场预期值',
                    previous VARCHAR(64) DEFAULT NULL COMMENT '前值',
                    unit VARCHAR(32) DEFAULT NULL COMMENT '单位',
                    foresight VARCHAR(600) DEFAULT NULL COMMENT '前瞻/背景说明',
                    monitor_status VARCHAR(24) NOT NULL DEFAULT 'UPCOMING' COMMENT '监督状态：UPCOMING / PENDING_RESULT / SETTLED',
                    result_summary TEXT DEFAULT NULL COMMENT '客观事件结果摘要',
                    result_source VARCHAR(80) DEFAULT NULL COMMENT '结果核验来源',
                    result_url VARCHAR(600) DEFAULT NULL COMMENT '结果权威报道原文链接',
                    related_news_json MEDIUMTEXT DEFAULT NULL COMMENT 'JSON数组：关联落地佐证快讯列表',
                    stock_polarity VARCHAR(16) NOT NULL DEFAULT 'NEUTRAL' COMMENT '对股市整体方向：BULLISH / BEARISH / MIXED / NEUTRAL',
                    stock_polarity_label VARCHAR(24) NOT NULL DEFAULT '中性影响' COMMENT '对股市整体方向中文标签',
                    stock_impact_reason VARCHAR(500) DEFAULT NULL COMMENT '对股市利好/利空传导依据',
                    etf_impacts_json MEDIUMTEXT NOT NULL COMMENT 'JSON数组：具体对哪些ETF利好/对哪些ETF利空',
                    affected_codes_json VARCHAR(500) DEFAULT NULL COMMENT 'JSON数组：事前预估受影响 ETF 代码',
                    ai_analyzed TINYINT NOT NULL DEFAULT 0 COMMENT '是否已完成 DeepSeek 事后结果与 ETF 传导精标',
                    monitored_at DATETIME DEFAULT NULL COMMENT '最近一次监督核查时间',
                    settled_at DATETIME DEFAULT NULL COMMENT '首次捕获结果并完成研判时间',
                    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                    UNIQUE KEY uk_macro_cal_event_key (event_key),
                    INDEX idx_macro_cal_status_time (monitor_status, event_time DESC),
                    INDEX idx_macro_cal_time (event_time DESC),
                    INDEX idx_macro_cal_date (event_date DESC),
                    INDEX idx_macro_cal_ai_updated (ai_analyzed, updated_at)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='重磅财经日历事前预警与事后结果监督归档库'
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

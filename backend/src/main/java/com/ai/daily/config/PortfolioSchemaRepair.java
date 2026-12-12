package com.ai.daily.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 「个人实盘持仓监控（/portfolio）」三张表的启动幂等补建定义。
 *
 * <p>SQL 文本与 {@code backend/sql/init.sql} 及 {@code V18__user_portfolio_monitor.sql} 严格对齐。
 */
public final class PortfolioSchemaRepair {

    static final Map<String, String> CREATE_SQL = new LinkedHashMap<>();

    static {
        CREATE_SQL.put("user_portfolio_account", """
                CREATE TABLE IF NOT EXISTS user_portfolio_account (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    user_id BIGINT NOT NULL COMMENT '所属用户ID',
                    broker_name VARCHAR(64) NOT NULL DEFAULT '中国银河证券（同花顺）' COMMENT '开户券商与交易端备注',
                    cash_balance DECIMAL(18, 2) NOT NULL DEFAULT 0.00 COMMENT '可用现金余额（元）',
                    target_allocations_json TEXT DEFAULT NULL COMMENT '各资产类别目标配置比例 JSON',
                    max_single_weight_pct DECIMAL(5, 2) NOT NULL DEFAULT 25.00 COMMENT '单标的超配提醒阈值（%）',
                    max_group_weight_pct DECIMAL(5, 2) NOT NULL DEFAULT 40.00 COMMENT '同赛道/同类别集中度阈值（%）',
                    premium_warn_pct DECIMAL(5, 2) NOT NULL DEFAULT 1.50 COMMENT 'ETF 场内溢价预警阈值（%）',
                    stop_loss_warn_pct DECIMAL(5, 2) NOT NULL DEFAULT -12.00 COMMENT '单标的浮亏复核阈值（%）',
                    take_profit_warn_pct DECIMAL(5, 2) NOT NULL DEFAULT 25.00 COMMENT '单标的浮盈提示阈值（%）',
                    push_enabled TINYINT NOT NULL DEFAULT 0 COMMENT '是否开启工作日盘后自动体检推送',
                    push_channel_ids_json VARCHAR(500) DEFAULT NULL COMMENT '绑定推送渠道 ID 列表 JSON（空表示全部启用渠道）',
                    sync_source VARCHAR(32) NOT NULL DEFAULT 'MANUAL' COMMENT '最近同步来源：MANUAL / THS_CSV / THS_TEXT / SCREENSHOT_OCR / LOCAL_MIGRATE / MINIQMT',
                    last_sync_at DATETIME DEFAULT NULL COMMENT '最近一次持仓同步时间',
                    last_health_push_date DATE DEFAULT NULL COMMENT '最近一次盘后体检推送日期',
                    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                    UNIQUE KEY uk_portfolio_account_user (user_id)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='个人实盘持仓账户与监控规则配置'
                """);

        CREATE_SQL.put("user_portfolio_holding", """
                CREATE TABLE IF NOT EXISTS user_portfolio_holding (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    user_id BIGINT NOT NULL COMMENT '所属用户ID',
                    instrument_code VARCHAR(32) NOT NULL COMMENT '统一标的键：STOCK:600519 / ETF:510300',
                    raw_code VARCHAR(16) NOT NULL COMMENT '6 位证券代码',
                    asset_type VARCHAR(16) NOT NULL COMMENT '资产类型：STOCK / ETF',
                    market VARCHAR(8) DEFAULT NULL COMMENT '交易市场：SH / SZ / BJ',
                    name VARCHAR(120) NOT NULL COMMENT '证券简称',
                    asset_group VARCHAR(32) NOT NULL DEFAULT 'stock_core' COMMENT '资产分类：csi300 / dividend / technology / chinext / overseas / gold / bond / stock_core',
                    shares BIGINT NOT NULL COMMENT '当前持股/持仓份数',
                    available_shares BIGINT DEFAULT NULL COMMENT '可用股数/份额',
                    avg_cost DECIMAL(14, 4) NOT NULL COMMENT '持仓成本价（元）',
                    total_cost DECIMAL(18, 2) NOT NULL COMMENT '总投入成本（元）',
                    broker_market_value DECIMAL(18, 2) DEFAULT NULL COMMENT '导入时券商参考市值（元）',
                    source VARCHAR(32) NOT NULL DEFAULT 'MANUAL' COMMENT '记录来源：MANUAL / THS_CSV / THS_TEXT / SCREENSHOT_OCR / LOCAL_MIGRATE / MINIQMT',
                    note VARCHAR(255) DEFAULT NULL COMMENT '个人备注',
                    synced_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '最近同步时间',
                    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                    UNIQUE KEY uk_portfolio_holding_user_code (user_id, instrument_code),
                    INDEX idx_portfolio_holding_user_updated (user_id, updated_at DESC)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='个人实盘持仓明细（支持股票与ETF）'
                """);

        CREATE_SQL.put("user_portfolio_sync_log", """
                CREATE TABLE IF NOT EXISTS user_portfolio_sync_log (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    user_id BIGINT NOT NULL COMMENT '所属用户ID',
                    sync_source VARCHAR(32) NOT NULL COMMENT '同步来源：THS_CSV / THS_TEXT / SCREENSHOT_OCR / MANUAL / LOCAL_MIGRATE / MINIQMT',
                    sync_mode VARCHAR(16) NOT NULL DEFAULT 'REPLACE' COMMENT '同步模式：REPLACE / MERGE / SINGLE',
                    holdings_count INT NOT NULL DEFAULT 0 COMMENT '同步后持仓标的数',
                    total_cost DECIMAL(18, 2) NOT NULL DEFAULT 0.00 COMMENT '同步后总成本（元）',
                    total_market_value DECIMAL(18, 2) DEFAULT NULL COMMENT '同步时参考总市值（元）',
                    summary VARCHAR(500) DEFAULT NULL COMMENT '同步摘要说明',
                    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    INDEX idx_portfolio_sync_user_created (user_id, created_at DESC)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='个人持仓同步与导入审计日志'
                """);

        CREATE_SQL.put("user_portfolio_briefing", """
                CREATE TABLE IF NOT EXISTS user_portfolio_briefing (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    user_id BIGINT NOT NULL COMMENT '所属用户ID',
                    trade_date DATE NOT NULL COMMENT '交易日（北京时间）',
                    session_type VARCHAR(16) NOT NULL COMMENT '时段：PRE_MARKET(盘前) / MIDDAY(午间盘中) / POST_MARKET(盘后)',
                    market_summary VARCHAR(600) DEFAULT NULL COMMENT '大盘/隔夜外盘与当日核心政策总览',
                    headline_events_json MEDIUMTEXT DEFAULT NULL COMMENT '当日重磅新闻与政策事件列表 JSON',
                    holding_impacts_json MEDIUMTEXT DEFAULT NULL COMMENT '逐只持仓利好/利空与短长线观点 JSON',
                    etf_picks_json MEDIUMTEXT DEFAULT NULL COMMENT '未持有优质 ETF 推荐清单 JSON（短线催化 + 长线低估互补）',
                    summary_markdown MEDIUMTEXT DEFAULT NULL COMMENT 'DeepSeek 或规则引擎生成的综合研判总结 Markdown',
                    ai_generated TINYINT NOT NULL DEFAULT 0 COMMENT '是否由 DeepSeek 生成总结',
                    pushed TINYINT NOT NULL DEFAULT 0 COMMENT '是否已推送到用户渠道',
                    generated_at DATETIME NOT NULL COMMENT '最近生成时间',
                    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                    UNIQUE KEY uk_portfolio_briefing_slot (user_id, trade_date, session_type),
                    INDEX idx_portfolio_briefing_user_date (user_id, trade_date DESC, id DESC)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='个人持仓每日三时段（盘前/午间/盘后）新闻政策研判与ETF推荐归档'
                """);
    }

    private PortfolioSchemaRepair() {}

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
            throw new IllegalArgumentException("未知持仓监控表: " + table);
        }
        return sql;
    }
}

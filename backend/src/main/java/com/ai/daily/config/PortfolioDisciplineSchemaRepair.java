package com.ai.daily.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * V33 个人实盘交易纪律与已实现盈亏/出入金账本两张表的启动幂等补建定义（与 {@code V33__portfolio_discipline_and_ledger.sql} 对齐）。
 */
public final class PortfolioDisciplineSchemaRepair {

    public static final String TABLE_HOLDING_PLAN = "user_portfolio_holding_plan";
    public static final String TABLE_CASHFLOW_LEDGER = "user_portfolio_cashflow_ledger";

    static final Map<String, String> CREATE_SQL = new LinkedHashMap<>();

    static {
        CREATE_SQL.put(TABLE_HOLDING_PLAN, """
                CREATE TABLE IF NOT EXISTS user_portfolio_holding_plan (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    user_id BIGINT NOT NULL COMMENT '所属用户ID',
                    raw_code VARCHAR(16) NOT NULL COMMENT '6位证券代码',
                    name VARCHAR(120) DEFAULT NULL COMMENT '证券简称',
                    thesis VARCHAR(300) DEFAULT NULL COMMENT '买入核心逻辑与退出条件',
                    add_step_pct DECIMAL(6, 2) NOT NULL DEFAULT 8.00 COMMENT '分批补仓最小跌幅台阶（%）',
                    min_add_interval_days INT NOT NULL DEFAULT 5 COMMENT '同一标的两次加仓最短冷静期（自然日）',
                    max_weight_pct DECIMAL(5, 2) DEFAULT NULL COMMENT '单标的个性化上限仓位（%）',
                    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                    UNIQUE KEY uk_pf_plan_user_code (user_id, raw_code),
                    INDEX idx_pf_plan_user_updated (user_id, updated_at DESC)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='单标的实盘交易纪律与补仓冷静期计划'
                """);

        CREATE_SQL.put(TABLE_CASHFLOW_LEDGER, """
                CREATE TABLE IF NOT EXISTS user_portfolio_cashflow_ledger (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    user_id BIGINT NOT NULL COMMENT '所属用户ID',
                    flow_date DATE NOT NULL COMMENT '发生日期（北京时间）',
                    flow_type VARCHAR(20) NOT NULL COMMENT '类型：DEPOSIT / WITHDRAW / DIVIDEND / REALIZED_PNL',
                    raw_code VARCHAR(16) DEFAULT NULL COMMENT '关联6位证券代码',
                    name VARCHAR(120) DEFAULT NULL COMMENT '关联证券简称或摘要',
                    amount DECIMAL(18, 2) NOT NULL COMMENT '金额（元）',
                    note VARCHAR(255) DEFAULT NULL COMMENT '备注说明',
                    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    INDEX idx_pf_cf_user_date (user_id, flow_date DESC, id DESC)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='个人实盘银证出入金、分红与已实现盈亏账本'
                """);
    }

    private PortfolioDisciplineSchemaRepair() {}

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
            throw new IllegalArgumentException("未知实盘纪律/账本表: " + table);
        }
        return sql;
    }
}

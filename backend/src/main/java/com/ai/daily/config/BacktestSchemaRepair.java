package com.ai.daily.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 「策略回测实验室」的两张表（{@code quant_strategy} 与 {@code quant_backtest_run}）启动幂等补建定义。
 *
 * <p>SQL 文本与 {@code backend/sql/init.sql} 及 {@code V17__etf_strategy_backtest.sql} 严格对齐。
 */
public final class BacktestSchemaRepair {

    static final Map<String, String> CREATE_SQL = new LinkedHashMap<>();

    static {
        CREATE_SQL.put("quant_strategy", """
                CREATE TABLE IF NOT EXISTS quant_strategy (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    user_id BIGINT NOT NULL COMMENT '所属用户ID',
                    name VARCHAR(120) NOT NULL COMMENT '策略名称',
                    description VARCHAR(500) DEFAULT NULL COMMENT '策略说明',
                    strategy_type VARCHAR(32) NOT NULL DEFAULT 'PYTHON_CODE' COMMENT '策略形态：PYTHON_CODE',
                    code_content MEDIUMTEXT NOT NULL COMMENT 'Python 策略源码',
                    code_sha256 VARCHAR(64) NOT NULL COMMENT '源码 SHA-256 摘要',
                    symbols_json TEXT NOT NULL COMMENT '默认回测 ETF 代码列表 JSON',
                    benchmark_code VARCHAR(32) NOT NULL DEFAULT '510300' COMMENT '默认对比基准 ETF 代码',
                    params_json TEXT DEFAULT NULL COMMENT '默认参数覆盖 JSON',
                    fee_config_json TEXT DEFAULT NULL COMMENT '交易费率/滑点/T+1 配置 JSON',
                    status VARCHAR(24) NOT NULL DEFAULT 'DRAFT' COMMENT '状态：DRAFT / VERIFIED / PAPER_ACTIVE / ARCHIVED',
                    latest_run_id BIGINT DEFAULT NULL COMMENT '最近一次成功回测记录 ID',
                    latest_metrics_json TEXT DEFAULT NULL COMMENT '最近一次回测核心绩效摘要 JSON',
                    paper_trading_enabled TINYINT NOT NULL DEFAULT 0 COMMENT '二期预留：是否开启每日模拟盘跟踪',
                    push_channel_ids_json VARCHAR(500) DEFAULT NULL COMMENT '二期预留：信号推送绑定渠道 ID 列表 JSON',
                    paper_state_json MEDIUMTEXT DEFAULT NULL COMMENT '二期预留：模拟盘虚拟持仓与跨日状态 JSON',
                    last_signal_date DATE DEFAULT NULL COMMENT '二期预留：最近一次模拟盘信号运算交易日',
                    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                    CONSTRAINT chk_quant_strategy_status CHECK (status IN ('DRAFT','VERIFIED','PAPER_ACTIVE','ARCHIVED')),
                    INDEX idx_quant_strategy_user_updated (user_id, updated_at DESC)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='ETF量化策略库（预留模拟盘跟踪）'
                """);

        CREATE_SQL.put("quant_backtest_run", """
                CREATE TABLE IF NOT EXISTS quant_backtest_run (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    strategy_id BIGINT DEFAULT NULL COMMENT '关联策略 ID（未保存快跑时可空）',
                    user_id BIGINT NOT NULL COMMENT '触发回测用户 ID',
                    strategy_name VARCHAR(120) NOT NULL COMMENT '回测时策略名称快照',
                    code_snapshot MEDIUMTEXT NOT NULL COMMENT '回测时 Python 源码快照',
                    code_sha256 VARCHAR(64) NOT NULL COMMENT '回测时源码 SHA-256',
                    symbols_json TEXT NOT NULL COMMENT '回测 ETF 标的池 JSON',
                    benchmark_code VARCHAR(32) NOT NULL COMMENT '基准 ETF 代码',
                    params_snapshot_json TEXT DEFAULT NULL COMMENT '生效参数快照 JSON',
                    fee_config_json TEXT DEFAULT NULL COMMENT '生效费率与撮合配置 JSON',
                    start_date DATE NOT NULL COMMENT '实际回测起始交易日',
                    end_date DATE NOT NULL COMMENT '实际回测结束交易日',
                    initial_capital DECIMAL(18, 2) NOT NULL COMMENT '初始资金（元）',
                    execution_mode VARCHAR(24) NOT NULL DEFAULT 'NEXT_OPEN' COMMENT '成交模式：NEXT_OPEN / SAME_CLOSE',
                    status VARCHAR(16) NOT NULL COMMENT '执行状态：SUCCESS / FAILED',
                    metrics_json TEXT DEFAULT NULL COMMENT '核心绩效指标 JSON',
                    result_json LONGTEXT DEFAULT NULL COMMENT '完整净值曲线/交割单/年度收益/日志 JSON',
                    error_message VARCHAR(1000) DEFAULT NULL COMMENT '失败或安全拦截原因',
                    duration_ms INT NOT NULL DEFAULT 0 COMMENT '沙箱执行耗时毫秒',
                    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    CONSTRAINT chk_quant_run_status CHECK (status IN ('SUCCESS','FAILED')),
                    CONSTRAINT chk_quant_run_mode CHECK (execution_mode IN ('NEXT_OPEN','SAME_CLOSE')),
                    INDEX idx_quant_run_user_created (user_id, created_at DESC),
                    INDEX idx_quant_run_strategy_created (strategy_id, created_at DESC)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='ETF量化策略回测运行记录'
                """);
    }

    private BacktestSchemaRepair() {}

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
            throw new IllegalArgumentException("未知策略回测表: " + table);
        }
        return sql;
    }
}

-- V33: 个人实盘交易纪律计划表 + 出入金/分红/已实现盈亏账本表（ADR-044）
-- 幂等执行：全新部署已同步至 init.sql，存量库由 PortfolioDisciplineSchemaRepairRunner 启动自动补建。

CREATE TABLE IF NOT EXISTS user_portfolio_holding_plan (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL COMMENT '所属用户ID',
    raw_code VARCHAR(16) NOT NULL COMMENT '6位证券代码',
    name VARCHAR(120) DEFAULT NULL COMMENT '证券简称',
    thesis VARCHAR(300) DEFAULT NULL COMMENT '买入核心逻辑与退出条件',
    add_step_pct DECIMAL(6, 2) NOT NULL DEFAULT 8.00 COMMENT '分批补仓最小跌幅台阶（%，如 8.00 表示较上次买入至少再跌 8%）',
    min_add_interval_days INT NOT NULL DEFAULT 5 COMMENT '同一标的两次加仓最短冷静期（自然日）',
    max_weight_pct DECIMAL(5, 2) DEFAULT NULL COMMENT '单标的个性化上限仓位（%，为空沿用账户默认上限）',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_pf_plan_user_code (user_id, raw_code),
    INDEX idx_pf_plan_user_updated (user_id, updated_at DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='单标的实盘交易纪律与补仓冷静期计划';

CREATE TABLE IF NOT EXISTS user_portfolio_cashflow_ledger (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL COMMENT '所属用户ID',
    flow_date DATE NOT NULL COMMENT '发生日期（北京时间）',
    flow_type VARCHAR(20) NOT NULL COMMENT '类型：DEPOSIT(银证转入) / WITHDRAW(银证转出) / DIVIDEND(现金分红) / REALIZED_PNL(已实现盈亏)',
    raw_code VARCHAR(16) DEFAULT NULL COMMENT '关联6位证券代码（分红或已实现盈亏可选）',
    name VARCHAR(120) DEFAULT NULL COMMENT '关联证券简称或摘要',
    amount DECIMAL(18, 2) NOT NULL COMMENT '金额（元；已实现盈亏支持正负，其余类型存正值）',
    note VARCHAR(255) DEFAULT NULL COMMENT '备注说明',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    INDEX idx_pf_cf_user_date (user_id, flow_date DESC, id DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='个人实盘银证出入金、分红与已实现盈亏账本';

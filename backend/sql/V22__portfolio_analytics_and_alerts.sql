-- ============================================================
-- 个人实盘持仓复盘分析、自动交易流水与单标的条件预警（V22 / ADR-028）
-- ============================================================
CREATE TABLE IF NOT EXISTS user_portfolio_daily_snapshot (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL COMMENT '所属用户ID',
    trade_date DATE NOT NULL COMMENT '快照日期（北京时间）',
    total_assets DECIMAL(18, 2) NOT NULL COMMENT '总资产=持仓市值+可用现金（元）',
    market_value DECIMAL(18, 2) NOT NULL COMMENT '持仓总市值（元）',
    cash_balance DECIMAL(18, 2) NOT NULL DEFAULT 0.00 COMMENT '可用现金（元）',
    total_cost DECIMAL(18, 2) NOT NULL COMMENT '总投入成本（元）',
    total_pnl DECIMAL(18, 2) NOT NULL DEFAULT 0.00 COMMENT '累计浮动盈亏（元）',
    total_pnl_pct DECIMAL(10, 4) NOT NULL DEFAULT 0.0000 COMMENT '累计收益率（%）',
    day_pnl DECIMAL(18, 2) DEFAULT NULL COMMENT '当日盈亏（元）',
    benchmark_csi300_close DECIMAL(14, 4) DEFAULT NULL COMMENT '同期沪深300ETF(510300)参考价',
    holdings_count INT NOT NULL DEFAULT 0 COMMENT '持仓标的数',
    health_score INT NOT NULL DEFAULT 0 COMMENT '当日组合健康分 0..100',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_pf_snap_user_date (user_id, trade_date),
    INDEX idx_pf_snap_user_date_desc (user_id, trade_date DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='个人实盘持仓每日收盘净值快照';

CREATE TABLE IF NOT EXISTS user_portfolio_trade_log (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL COMMENT '所属用户ID',
    trade_date DATE NOT NULL COMMENT '变动识别日期',
    instrument_code VARCHAR(32) NOT NULL COMMENT '统一标的键',
    raw_code VARCHAR(16) NOT NULL COMMENT '6位证券代码',
    asset_type VARCHAR(16) NOT NULL COMMENT 'ETF / STOCK',
    name VARCHAR(120) NOT NULL COMMENT '证券简称',
    action_type VARCHAR(16) NOT NULL COMMENT 'BUY_NEW / ADD / REDUCE / SELL_ALL',
    delta_shares BIGINT NOT NULL COMMENT '变动股数/份数（正为买入，负为卖出）',
    before_shares BIGINT NOT NULL DEFAULT 0 COMMENT '变动前份额',
    after_shares BIGINT NOT NULL DEFAULT 0 COMMENT '变动后份额',
    ref_price DECIMAL(14, 4) DEFAULT NULL COMMENT '参考成交/成本价（元）',
    est_amount DECIMAL(18, 2) DEFAULT NULL COMMENT '估算变动金额（元）',
    before_avg_cost DECIMAL(14, 4) DEFAULT NULL COMMENT '变动前成本价',
    after_avg_cost DECIMAL(14, 4) DEFAULT NULL COMMENT '变动后成本价',
    sync_source VARCHAR(32) NOT NULL DEFAULT 'THS_IMPORT' COMMENT '触发来源',
    note VARCHAR(255) DEFAULT NULL COMMENT '自动变动摘要',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    INDEX idx_pf_trade_user_time (user_id, created_at DESC),
    INDEX idx_pf_trade_user_code (user_id, raw_code, created_at DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='同花顺同步自动识别的实盘交易变动流水';

CREATE TABLE IF NOT EXISTS user_portfolio_price_alert (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL COMMENT '所属用户ID',
    raw_code VARCHAR(16) NOT NULL COMMENT '6位证券代码',
    name VARCHAR(120) NOT NULL COMMENT '证券简称',
    condition_type VARCHAR(24) NOT NULL COMMENT 'PRICE_BELOW / PRICE_ABOVE / PE_PCT_BELOW / PREMIUM_BELOW / PREMIUM_ABOVE / PNL_PCT_BELOW / PNL_PCT_ABOVE',
    threshold_value DECIMAL(14, 4) NOT NULL COMMENT '触发阈值（元或%）',
    note VARCHAR(255) DEFAULT NULL COMMENT '个人纪律备注',
    enabled TINYINT NOT NULL DEFAULT 1 COMMENT '是否启用',
    last_triggered_date DATE DEFAULT NULL COMMENT '最近触发日期（防同日重复推送）',
    triggered_count INT NOT NULL DEFAULT 0 COMMENT '累计触发次数',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    INDEX idx_pf_alert_user_enabled (user_id, enabled, id DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='个人持仓单标的条件预警闹钟';

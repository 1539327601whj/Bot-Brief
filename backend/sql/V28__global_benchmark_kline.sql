-- MySQL 8 manual migration. Back up the database before execution.
-- 全球与跨市场风向 12 项核心指标历史日 K 账本（ADR-039）。
-- 与 backend/sql/init.sql 及 GlobalBenchmarkSchemaRepair 保持逐字段一致，后端启动时也会幂等自动补建。

CREATE TABLE IF NOT EXISTS global_benchmark_daily (
    symbol VARCHAR(32) NOT NULL COMMENT '跨市场指标代码（如 usIXIC / usHXC / gb_sox / hf_OIL / DINIW / fx_susdcnh）',
    trade_date DATE NOT NULL COMMENT '交易日期',
    open_price DECIMAL(18, 6) NOT NULL COMMENT '开盘价',
    high_price DECIMAL(18, 6) NOT NULL COMMENT '最高价',
    low_price DECIMAL(18, 6) NOT NULL COMMENT '最低价',
    close_price DECIMAL(18, 6) NOT NULL COMMENT '收盘价',
    volume DECIMAL(24, 4) DEFAULT NULL COMMENT '成交量（无量纲或外汇品种可为空）',
    pct_change DECIMAL(10, 4) DEFAULT NULL COMMENT '日涨跌幅 %',
    source VARCHAR(64) NOT NULL COMMENT '日K数据源标识',
    fetched_at DATETIME NOT NULL COMMENT '最近同步时间',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (symbol, trade_date),
    INDEX idx_global_bm_daily_sym_date (symbol, trade_date DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='全球与跨市场风向历史日K表';

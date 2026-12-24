-- MySQL 8 manual migration. Back up the database before execution.
-- 市场行情全历史前复权日 K 持久化表（134 只旗舰 ETF / 核心指数 / 龙头股 / 用户持仓与按需查过的标的，ADR-041）。
-- 与 backend/sql/init.sql 及 MarketQuotesSchemaRepair 保持逐字段一致，后端启动时也会幂等自动补建。

CREATE TABLE IF NOT EXISTS market_quotes_kline_daily (
    symbol VARCHAR(16) NOT NULL COMMENT '腾讯标准市场符号（如 sh510300 / sz159915 / sh000001 / sh600519）',
    trade_date DATE NOT NULL COMMENT '交易日期',
    open_price DECIMAL(18, 6) NOT NULL COMMENT '前复权开盘价',
    high_price DECIMAL(18, 6) NOT NULL COMMENT '前复权最高价',
    low_price DECIMAL(18, 6) NOT NULL COMMENT '前复权最低价',
    close_price DECIMAL(18, 6) NOT NULL COMMENT '前复权收盘价',
    volume DECIMAL(24, 4) DEFAULT NULL COMMENT '成交量（手）',
    pct_change DECIMAL(10, 4) DEFAULT NULL COMMENT '日涨跌幅 %',
    source VARCHAR(64) NOT NULL COMMENT '数据源标识（tencent-qfq-kline）',
    fetched_at DATETIME NOT NULL COMMENT '最近同步时间',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (symbol, trade_date),
    INDEX idx_mq_kline_sym_date (symbol, trade_date DESC),
    INDEX idx_mq_kline_date (trade_date DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='市场行情全历史前复权日K持久化表（ETF/指数/个股）';

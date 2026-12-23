-- MySQL 8 manual migration. Back up the database before execution.
-- 交易日「盘中实时作战简报（09:00 → 15:00）」归档表（ADR-041）。
-- 与 backend/sql/init.sql 及 IntradaySchemaRepair 保持逐字段一致，后端启动时也会幂等自动补建。

CREATE TABLE IF NOT EXISTS intraday_etf_briefing (
    trade_date DATE NOT NULL PRIMARY KEY COMMENT '归属交易日（北京时间）',
    window_start DATETIME NOT NULL COMMENT '盘中资讯窗口起点（当日 09:00:00）',
    window_end DATETIME NOT NULL COMMENT '盘中资讯窗口终点（生成时刻，封顶当日 15:00:00）',
    session_phase VARCHAR(24) NOT NULL COMMENT '盘中阶段：PRE_OPEN / MORNING / MIDDAY / AFTERNOON / CLOSED',
    market_summary VARCHAR(600) DEFAULT NULL COMMENT '盘中大盘、实时量能、新增要闻与主线一句话总览',
    intraday_snapshot_json MEDIUMTEXT DEFAULT NULL COMMENT '盘中指数、实时成交额对比、跨市场快照与盘前兑现对照 JSON',
    headline_events_json MEDIUMTEXT DEFAULT NULL COMMENT '今日 09:00 至今新增高价值五源快讯 Top 列表 JSON',
    etf_signals_json MEDIUMTEXT DEFAULT NULL COMMENT '全市场核心 ETF 盘中四档态势（催化走强/低位承接/冲高预警/利空防守）JSON',
    summary_markdown MEDIUMTEXT DEFAULT NULL COMMENT 'DeepSeek 盘中总策略或规则降级总结 Markdown',
    ai_generated TINYINT NOT NULL DEFAULT 0 COMMENT '是否由 DeepSeek 生成盘中总策略',
    ai_checkpoint VARCHAR(32) DEFAULT NULL COMMENT 'AI 总结节点：MIDDAY_1135 / LATE_1425 / MANUAL / RULE_LIVE',
    news_count INT NOT NULL DEFAULT 0 COMMENT '今日 09:00 至今高价值盘中新消息条数',
    pushed TINYINT NOT NULL DEFAULT 0 COMMENT '是否已完成盘中推送',
    last_pushed_at DATETIME DEFAULT NULL COMMENT '最近一次盘中推送时间',
    generated_at DATETIME NOT NULL COMMENT '最近生成或归档时间',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    INDEX idx_intraday_briefing_gen (generated_at DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='交易日盘中实时 ETF 作战简报归档（09:00-15:00）';

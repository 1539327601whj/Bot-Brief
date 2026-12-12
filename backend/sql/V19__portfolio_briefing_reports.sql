-- MySQL 8 manual migration. Back up the database before execution.
-- 与 backend/sql/init.sql 及 PortfolioSchemaRepair 保持完全一致，后端启动时也会幂等自动补建。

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
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='个人持仓每日三时段（盘前/午间/盘后）新闻政策研判与ETF推荐归档';

-- MySQL 8 manual migration. Back up the database before execution.
-- 与 backend/sql/init.sql 及 MarketWatchPushSettingsSchemaRepair 完全一致，启动时也会幂等自动补建。

CREATE TABLE IF NOT EXISTS market_watch_push_settings (
    user_id BIGINT NOT NULL COMMENT '用户 ID',
    pre_market_push_enabled TINYINT(1) NOT NULL DEFAULT 1 COMMENT '是否开启 08:40 盘前 ETF 作战简报自动推送',
    auction_alert_push_enabled TINYINT(1) NOT NULL DEFAULT 1 COMMENT '是否开启 09:26 集合竞价防追高预警推送',
    intraday_midday_push_enabled TINYINT(1) NOT NULL DEFAULT 1 COMMENT '是否开启 11:35 盘中午间复盘自动推送',
    intraday_late_push_enabled TINYINT(1) NOT NULL DEFAULT 1 COMMENT '是否开启 14:25 盘中尾盘决断自动推送',
    sentinel_push_enabled TINYINT(1) NOT NULL DEFAULT 1 COMMENT '是否开启 09:25-15:05 盘中重磅突发哨兵推送',
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='市场观察盘前/盘中定时推送与突发哨兵用户级手动开关';

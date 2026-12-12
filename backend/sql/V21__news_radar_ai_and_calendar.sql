-- ============================================================
-- 实时资讯雷达升级：AI 精标、个股代码索引与 T+1/T+3 兑现度回填（V21 / ADR-027）
-- ============================================================
ALTER TABLE market_news_item
    ADD COLUMN ai_refined TINYINT NOT NULL DEFAULT 0 COMMENT '是否已完成 DeepSeek 语义精标',
    ADD COLUMN ai_note VARCHAR(500) DEFAULT NULL COMMENT 'DeepSeek 一句话传导逻辑精解',
    ADD COLUMN stock_codes VARCHAR(400) DEFAULT NULL COMMENT '逗号包裹的关联 A 股个股 6 位代码串',
    ADD COLUMN lead_etf_code VARCHAR(16) DEFAULT NULL COMMENT '头号受影响代表 ETF 代码（用于 T+N 兑现回测）',
    ADD COLUMN t1_return_pct DECIMAL(10, 4) DEFAULT NULL COMMENT '头号 ETF 发布后 T+1 交易日涨跌幅%',
    ADD COLUMN t3_return_pct DECIMAL(10, 4) DEFAULT NULL COMMENT '头号 ETF 发布后 T+3 交易日累计涨跌幅%';

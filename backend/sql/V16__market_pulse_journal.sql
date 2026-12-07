-- V16: 市场观察 ETF 消息面信号历史回测账本（记录每日利好/利空/震荡等待判定及后续 T+1 / T+3 / T+5 真实收盘反应）
CREATE TABLE IF NOT EXISTS market_pulse_signal_journal (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    signal_date DATE NOT NULL COMMENT '信号记录交易日',
    etf_code VARCHAR(16) NOT NULL COMMENT '6位ETF代码',
    etf_name VARCHAR(100) NOT NULL COMMENT 'ETF简称',
    signal_type VARCHAR(16) NOT NULL COMMENT 'BULLISH / BEARISH / WAIT',
    sentiment_score INT NOT NULL DEFAULT 0 COMMENT '合成情绪分 -100..100',
    base_price DECIMAL(18, 6) DEFAULT NULL COMMENT '信号当日参考价格',
    lead_news_title VARCHAR(500) DEFAULT NULL COMMENT '当日头号触发新闻标题',
    lead_news_tier VARCHAR(8) DEFAULT NULL COMMENT 'L1 / L2 / L3',
    t1_return_pct DECIMAL(12, 4) DEFAULT NULL COMMENT 'T+1交易日真实涨跌幅%',
    t3_return_pct DECIMAL(12, 4) DEFAULT NULL COMMENT 'T+3交易日真实累计涨跌幅%',
    t5_return_pct DECIMAL(12, 4) DEFAULT NULL COMMENT 'T+5交易日真实累计涨跌幅%',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    CONSTRAINT chk_market_pulse_journal_signal CHECK (signal_type IN ('BULLISH','BEARISH','WAIT')),
    UNIQUE KEY uk_market_pulse_journal_day_etf (signal_date, etf_code),
    INDEX idx_market_pulse_journal_etf_date (etf_code, signal_date DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='ETF消息面信号历史回测账本';

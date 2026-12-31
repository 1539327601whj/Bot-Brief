-- V34: 市场观察 ETF 消息面信号账本多周期（T+10/T+20/T+60）、相对沪深300超额收益与信号日估值/板块维度扩展
-- 幂等执行：全新部署已同步至 init.sql，存量库由 MarketPulseSchemaRepairRunner 启动自动逐列补齐。

ALTER TABLE market_pulse_signal_journal
    ADD COLUMN t10_return_pct DECIMAL(12, 4) DEFAULT NULL COMMENT 'T+10交易日真实累计涨跌幅%',
    ADD COLUMN t20_return_pct DECIMAL(12, 4) DEFAULT NULL COMMENT 'T+20交易日真实累计涨跌幅%',
    ADD COLUMN t60_return_pct DECIMAL(12, 4) DEFAULT NULL COMMENT 'T+60交易日真实累计涨跌幅%',
    ADD COLUMN t1_excess_pct DECIMAL(12, 4) DEFAULT NULL COMMENT 'T+1相对沪深300超额收益%',
    ADD COLUMN t3_excess_pct DECIMAL(12, 4) DEFAULT NULL COMMENT 'T+3相对沪深300超额收益%',
    ADD COLUMN t5_excess_pct DECIMAL(12, 4) DEFAULT NULL COMMENT 'T+5相对沪深300超额收益%',
    ADD COLUMN t10_excess_pct DECIMAL(12, 4) DEFAULT NULL COMMENT 'T+10相对沪深300超额收益%',
    ADD COLUMN t20_excess_pct DECIMAL(12, 4) DEFAULT NULL COMMENT 'T+20相对沪深300超额收益%',
    ADD COLUMN t60_excess_pct DECIMAL(12, 4) DEFAULT NULL COMMENT 'T+60相对沪深300超额收益%',
    ADD COLUMN valuation_zone VARCHAR(16) DEFAULT NULL COMMENT '信号日估值/位置区间：LOW / MID / HIGH / UNKNOWN',
    ADD COLUMN valuation_basis VARCHAR(24) DEFAULT NULL COMMENT '信号日估值口径：PE_PERCENTILE / PRICE_1Y / NONE',
    ADD COLUMN valuation_percentile DECIMAL(8, 2) DEFAULT NULL COMMENT '信号日PE分位或1年价格分位%',
    ADD COLUMN sector_name VARCHAR(48) DEFAULT NULL COMMENT '信号日所属行业/板块名';

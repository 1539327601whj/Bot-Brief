-- AI 每日简报 - MySQL 数据库初始化脚本

CREATE DATABASE IF NOT EXISTS ai_daily
  CHARACTER SET utf8mb4
  COLLATE utf8mb4_unicode_ci;

USE ai_daily;

CREATE TABLE IF NOT EXISTS users (
    id BIGINT AUTO_INCREMENT PRIMARY KEY COMMENT '主键',
    email VARCHAR(255) NOT NULL COMMENT '登录邮箱',
    password_hash VARCHAR(255) NOT NULL COMMENT 'BCrypt 密码哈希',
    display_name VARCHAR(100) DEFAULT NULL COMMENT '昵称',
    role VARCHAR(20) NOT NULL DEFAULT 'USER' COMMENT '角色 ADMIN|USER',
    account_type VARCHAR(20) NOT NULL DEFAULT 'NORMAL' COMMENT '账号类型 NORMAL|DEMO',
    enabled TINYINT(1) NOT NULL DEFAULT 1 COMMENT '是否启用',
    invite_code_used VARCHAR(50) DEFAULT NULL COMMENT '使用的邀请码',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_email (email),
    CONSTRAINT chk_users_account_type CHECK (account_type IN ('NORMAL', 'DEMO'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='用户表';

CREATE TABLE IF NOT EXISTS invite_code (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    code VARCHAR(50) NOT NULL COMMENT '邀请码',
    created_by BIGINT NOT NULL COMMENT '创建者 user_id',
    used_by BIGINT DEFAULT NULL COMMENT '使用者 user_id',
    used_at DATETIME DEFAULT NULL COMMENT '使用时间',
    expires_at DATETIME DEFAULT NULL COMMENT '过期时间',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_code (code),
    INDEX idx_created_by (created_by)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='邀请码表';

CREATE TABLE IF NOT EXISTS push_channel (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL,
    channel_type VARCHAR(20) NOT NULL COMMENT 'email|wechat|dingtalk|feishu',
    display_name VARCHAR(100) DEFAULT NULL COMMENT '自定义昵称',
    target VARCHAR(1000) NOT NULL COMMENT '邮箱地址 或 webhook URL',
    secret VARCHAR(255) DEFAULT NULL COMMENT '钉钉/飞书签名密钥',
    enabled TINYINT(1) NOT NULL DEFAULT 1,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    INDEX idx_user_id (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='推送渠道表';

CREATE TABLE IF NOT EXISTS push_log (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL,
    report_id BIGINT DEFAULT NULL,
    channel_id BIGINT NOT NULL,
    channel_type VARCHAR(20) NOT NULL,
    status VARCHAR(20) NOT NULL COMMENT 'pending|success|failed',
    dispatch_key VARCHAR(160) DEFAULT NULL COMMENT '定时推送幂等键',
    error_message VARCHAR(1000) DEFAULT NULL,
    pushed_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    INDEX idx_user_pushed (user_id, pushed_at),
    UNIQUE KEY uk_push_log_dispatch_key (dispatch_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='推送日志';

CREATE TABLE IF NOT EXISTS reports (
    id BIGINT AUTO_INCREMENT PRIMARY KEY COMMENT '主键 ID',
    user_id BIGINT NOT NULL DEFAULT 0 COMMENT '0=公共简报（Demo/行情），其他=用户拼装简报',
    edition VARCHAR(40) NOT NULL COMMENT '版本：morning/evening/etf_morning/etf_evening/market_watch_morning/market_watch_evening/market_watch_pulse',
    report_date DATE DEFAULT NULL COMMENT '报告业务日期（北京时间）',
    display_time TIME DEFAULT NULL COMMENT '用户选定的展示/推送时刻；公共报为固定展示时刻',
    title VARCHAR(255) NOT NULL COMMENT '简报标题',
    content LONGTEXT NOT NULL COMMENT '简报正文（Markdown）',
    summary VARCHAR(500) DEFAULT NULL COMMENT '摘要（列表展示用）',
    run_id VARCHAR(50) DEFAULT NULL COMMENT 'GitHub Actions Run ID',
    ingest_key VARCHAR(100) DEFAULT NULL COMMENT '报告入库幂等键',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    INDEX idx_edition (edition),
    INDEX idx_created_at (created_at),
    INDEX idx_reports_user_created (user_id, created_at),
    UNIQUE KEY uk_reports_ingest_key (ingest_key),
    UNIQUE KEY uk_reports_user_edition_date_time (user_id, edition, report_date, display_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='AI 简报表';

CREATE TABLE IF NOT EXISTS topic_sections (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    edition VARCHAR(32) NOT NULL COMMENT 'w06_12 / w12_18 / w18_24 / w00_06',
    section_date DATE NOT NULL COMMENT '业务日期（北京时间）',
    topic_key VARCHAR(64) NOT NULL COMMENT '兴趣主题，与订阅勾选项一致',
    title VARCHAR(255) DEFAULT NULL,
    content MEDIUMTEXT NOT NULL,
    summary VARCHAR(512) DEFAULT NULL,
    run_id VARCHAR(64) DEFAULT NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_topic_section (section_date, edition, topic_key),
    KEY idx_topic_sections_lookup (edition, section_date)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='按主题生成的简报段落，多人勾选同一主题只存一份';

CREATE TABLE IF NOT EXISTS market_valuation_history (
    id BIGINT AUTO_INCREMENT PRIMARY KEY COMMENT '主键 ID',
    index_code VARCHAR(32) NOT NULL COMMENT '指数代码',
    index_name VARCHAR(100) NOT NULL COMMENT '指数名称',
    pe_ttm DECIMAL(12, 4) DEFAULT NULL COMMENT 'PE TTM',
    pe_percentile DECIMAL(8, 4) DEFAULT NULL COMMENT 'PE 分位',
    pb DECIMAL(12, 4) DEFAULT NULL COMMENT 'PB（代码查询 v2 起补，见 V15）',
    dividend_yield DECIMAL(12, 4) DEFAULT NULL COMMENT '股息率 %（代码查询 v2 起补，见 V15）',
    percentile_method VARCHAR(64) NOT NULL COMMENT 'PE 分位计算口径',
    valuation_level VARCHAR(20) DEFAULT NULL COMMENT '估值状态',
    trade_date DATE NOT NULL COMMENT '交易日期',
    source VARCHAR(100) DEFAULT NULL COMMENT '数据来源',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    UNIQUE KEY uk_index_trade_date_method (index_code, trade_date, percentile_method),
    INDEX idx_index_method_trade_date (index_code, percentile_method, trade_date DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='市场估值历史表';

CREATE TABLE IF NOT EXISTS etf_price_history (
    id BIGINT AUTO_INCREMENT PRIMARY KEY COMMENT '主键 ID',
    fund_code VARCHAR(32) NOT NULL COMMENT '基金代码',
    fund_name VARCHAR(100) NOT NULL COMMENT '基金名称',
    trade_date DATE NOT NULL COMMENT '交易日期',
    open_price DECIMAL(18, 6) NOT NULL COMMENT '开盘价',
    high_price DECIMAL(18, 6) NOT NULL COMMENT '最高价',
    low_price DECIMAL(18, 6) NOT NULL COMMENT '最低价',
    close_price DECIMAL(18, 6) NOT NULL COMMENT '收盘价',
    adjustment_type VARCHAR(16) NOT NULL COMMENT '复权类型，例如 QFQ',
    source VARCHAR(100) NOT NULL COMMENT '数据来源',
    fetched_at DATETIME NOT NULL COMMENT '数据抓取时间',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    CONSTRAINT chk_etf_price_positive CHECK (open_price > 0 AND high_price > 0 AND low_price > 0 AND close_price > 0),
    CONSTRAINT chk_etf_price_ohlc CHECK (high_price >= open_price AND high_price >= close_price AND low_price <= open_price AND low_price <= close_price),
    CONSTRAINT chk_etf_adjustment_type CHECK (adjustment_type IN ('QFQ')),
    CONSTRAINT chk_etf_source_not_blank CHECK (CHAR_LENGTH(TRIM(source)) > 0),
    UNIQUE KEY uk_etf_price_identity (fund_code, trade_date, adjustment_type, source),
    INDEX idx_etf_price_latest (fund_code, adjustment_type, trade_date DESC),
    INDEX idx_etf_price_fetched_at (fetched_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='ETF 历史行情表';

CREATE TABLE IF NOT EXISTS subscription (
    id BIGINT AUTO_INCREMENT PRIMARY KEY COMMENT '主键 ID',
    user_id BIGINT NOT NULL DEFAULT 1 COMMENT '归属用户',
    receive_time VARCHAR(20) NOT NULL DEFAULT 'both' COMMENT '接收时间：morning / evening / both',
    preference_fields JSON DEFAULT NULL COMMENT '偏好领域 JSON 数组',
    topic_schedules JSON DEFAULT NULL COMMENT '早/晚间版按主题配置的推送时间',
    enabled TINYINT(1) NOT NULL DEFAULT 1 COMMENT '是否启用订阅：1 启用 0 暂停',
    morning_enabled TINYINT(1) NOT NULL DEFAULT 1 COMMENT '是否接收早间版',
    morning_time TIME NOT NULL DEFAULT '08:00:00' COMMENT '早间版时间',
    evening_enabled TINYINT(1) NOT NULL DEFAULT 1 COMMENT '是否接收晚间版',
    evening_time TIME NOT NULL DEFAULT '20:00:00' COMMENT '晚间版时间',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    UNIQUE KEY uk_subscription_user_id (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='订阅配置表';

INSERT INTO subscription (id, user_id, receive_time, preference_fields, enabled)
VALUES (1, 1, 'both', '["AI大模型", "Web开发"]', 1)
ON DUPLICATE KEY UPDATE
    receive_time = VALUES(receive_time),
    preference_fields = VALUES(preference_fields),
    enabled = VALUES(enabled),
    updated_at = CURRENT_TIMESTAMP;

CREATE TABLE IF NOT EXISTS content_account (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL,
    platform VARCHAR(40) NOT NULL COMMENT 'douyin|xiaohongshu|kuaishou|bilibili',
    account_name VARCHAR(120) NOT NULL,
    homepage_url VARCHAR(1000) DEFAULT NULL,
    avatar_url VARCHAR(1000) DEFAULT NULL,
    follower_count BIGINT NOT NULL DEFAULT 0,
    account_positioning VARCHAR(500) DEFAULT NULL,
    bind_status VARCHAR(40) NOT NULL DEFAULT 'manual',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    INDEX idx_content_account_user (user_id),
    INDEX idx_content_account_user_platform (user_id, platform)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='内容增长账号表';

CREATE TABLE IF NOT EXISTS content_work (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL,
    account_id BIGINT NOT NULL,
    platform VARCHAR(40) NOT NULL,
    title VARCHAR(500) NOT NULL,
    cover_url VARCHAR(1000) DEFAULT NULL,
    work_url VARCHAR(1000) DEFAULT NULL,
    publish_time DATETIME DEFAULT NULL,
    play_count BIGINT NOT NULL DEFAULT 0,
    like_count BIGINT NOT NULL DEFAULT 0,
    comment_count BIGINT NOT NULL DEFAULT 0,
    collect_count BIGINT NOT NULL DEFAULT 0,
    share_count BIGINT NOT NULL DEFAULT 0,
    follower_gain BIGINT NOT NULL DEFAULT 0,
    content_type VARCHAR(40) NOT NULL DEFAULT 'video',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    INDEX idx_content_work_user (user_id),
    INDEX idx_content_work_account (account_id),
    INDEX idx_content_work_publish (user_id, publish_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='内容增长作品数据表';

CREATE TABLE IF NOT EXISTS content_growth_analysis (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL,
    account_id BIGINT DEFAULT NULL,
    analysis_type VARCHAR(60) NOT NULL COMMENT 'hot_analysis|topic_recommendation|rewrite_advice',
    input_text TEXT DEFAULT NULL,
    result_text MEDIUMTEXT NOT NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    INDEX idx_content_analysis_user (user_id, created_at),
    INDEX idx_content_analysis_account (account_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='内容增长 AI 分析记录表';

CREATE TABLE IF NOT EXISTS competitor_account (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL,
    platform VARCHAR(40) NOT NULL,
    account_name VARCHAR(120) NOT NULL,
    homepage_url VARCHAR(1000) DEFAULT NULL,
    note VARCHAR(500) DEFAULT NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    INDEX idx_competitor_user (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='竞品账号表';

-- 「低估精选」盘后预取的清单 + 基本面快照。头一行每交易日、明细每标的每交易日。
-- 与 V13__screener_prefetch.sql 内容一致，改一处必须同时改另一处。
CREATE TABLE IF NOT EXISTS screener_universe_snapshot (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    trade_date DATE NOT NULL COMMENT '清单所属交易日',
    prefetch_date DATE NOT NULL COMMENT '预取执行的自然日',
    pool_size INT NOT NULL COMMENT '本次请求的池子大小 N',
    listed_count INT NOT NULL COMMENT '清单取到的条数',
    missing_count INT NOT NULL COMMENT '清单有、行情没取到、已剔除的条数',
    cap_floor DECIMAL(24, 4) DEFAULT NULL COMMENT '池内最小总市值（元）',
    source VARCHAR(100) NOT NULL COMMENT '数据来源',
    fetched_at DATETIME NOT NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    CONSTRAINT chk_screener_universe_counts CHECK (pool_size > 0 AND listed_count >= 0 AND missing_count >= 0),
    CONSTRAINT chk_screener_universe_source_not_blank CHECK (CHAR_LENGTH(TRIM(source)) > 0),
    UNIQUE KEY uk_screener_universe_trade_date (trade_date),
    INDEX idx_screener_universe_prefetch_date (prefetch_date),
    INDEX idx_screener_universe_fetched_at (fetched_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='低估精选全市场快照头';

CREATE TABLE IF NOT EXISTS screener_universe_stock (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    snapshot_trade_date DATE NOT NULL,
    stock_code VARCHAR(16) NOT NULL,
    stock_name VARCHAR(100) DEFAULT NULL,
    market TINYINT NOT NULL,
    is_etf TINYINT NOT NULL DEFAULT 0,
    industry VARCHAR(100) DEFAULT NULL,
    price DECIMAL(18, 6) DEFAULT NULL,
    pct_change DECIMAL(12, 4) DEFAULT NULL,
    amount DECIMAL(24, 4) DEFAULT NULL,
    turnover_rate DECIMAL(12, 4) DEFAULT NULL,
    total_market_cap DECIMAL(24, 4) DEFAULT NULL,
    float_market_cap DECIMAL(24, 4) DEFAULT NULL,
    pb DECIMAL(18, 6) DEFAULT NULL,
    pe_ttm DECIMAL(18, 6) DEFAULT NULL,
    roe DECIMAL(12, 4) DEFAULT NULL,
    revenue_growth DECIMAL(12, 4) DEFAULT NULL,
    profit_growth DECIMAL(12, 4) DEFAULT NULL,
    gross_margin DECIMAL(12, 4) DEFAULT NULL,
    debt_ratio DECIMAL(12, 4) DEFAULT NULL,
    dividend_yield DECIMAL(12, 4) DEFAULT NULL,
    bps DECIMAL(18, 6) DEFAULT NULL,
    list_date DATE DEFAULT NULL,
    change_60d DECIMAL(12, 4) DEFAULT NULL,
    ytd_change DECIMAL(12, 4) DEFAULT NULL,
    source VARCHAR(100) NOT NULL,
    fetched_at DATETIME NOT NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    CONSTRAINT chk_screener_stock_market CHECK (market IN (0, 1)),
    CONSTRAINT chk_screener_stock_source_not_blank CHECK (CHAR_LENGTH(TRIM(source)) > 0),
    UNIQUE KEY uk_screener_universe_stock (snapshot_trade_date, stock_code),
    INDEX idx_screener_universe_stock_code (stock_code, snapshot_trade_date DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='低估精选全市场快照明细';

-- 「低估精选」筛选历史：管理员每点一次「开始筛选」，成功就落一行。
-- 与 V14__screener_scan_history.sql 内容一致，改一处必须同时改另一处。
-- 只增不改的审计台账：列表页读摘要列，详情读 result_json 整页回放。
CREATE TABLE IF NOT EXISTS screener_scan_history (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    scanned_at DATETIME NOT NULL COMMENT '本次计算时间（Asia/Shanghai）',
    scanned_by_user_id BIGINT DEFAULT NULL COMMENT '触发筛选的用户 ID',
    scanned_by_email VARCHAR(255) DEFAULT NULL COMMENT '触发人展示用',
    mode VARCHAR(20) NOT NULL COMMENT 'index_first / index_only / stock_only',
    bucket VARCHAR(20) NOT NULL COMMENT 'both / steady / growth',
    per_bucket INT NOT NULL COMMENT '每档输出只数',
    params_json LONGTEXT NOT NULL COMMENT '生效参数快照（解析默认值之后，回填条件面板用）',
    scanned_count INT NOT NULL COMMENT '扫描总数',
    after_vetoes INT NOT NULL COMMENT '通过排雷数',
    steady_pool INT NOT NULL COMMENT '稳健档池子',
    growth_pool INT NOT NULL COMMENT '成长档池子',
    shortlist_fetched INT NOT NULL COMMENT '抓取日线只数',
    index_count INT NOT NULL COMMENT '指数池条目数',
    qualified_index_count INT NOT NULL COMMENT '其中本次入选（合格）的指数数',
    selection_json LONGTEXT NOT NULL COMMENT '入选清单：指数/稳健/成长的代码与名称',
    result_json LONGTEXT NOT NULL COMMENT '完整结果快照，可整页恢复',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT chk_screener_history_mode CHECK (mode IN ('index_first','index_only','stock_only')),
    CONSTRAINT chk_screener_history_bucket CHECK (bucket IN ('both','steady','growth')),
    INDEX idx_screener_history_scanned_at (scanned_at DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='低估精选筛选历史';


-- =====================================================================
-- 代码查询 v2 本地数据底座（与 V15__investment_warehouse.sql 保持一致）
-- =====================================================================

-- =====================================================================
-- 1. 标的母表
-- =====================================================================
CREATE TABLE IF NOT EXISTS md_instrument (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    instrument_code VARCHAR(64) NOT NULL COMMENT '带类型前缀的稳定键：STOCK:300274 / ETF:510300 / INDEX:000300',
    asset_type VARCHAR(16) NOT NULL COMMENT 'STOCK / ETF / INDEX',
    market VARCHAR(16) DEFAULT NULL COMMENT 'SH / SZ / BJ / CSI / OFFSHORE',
    raw_code VARCHAR(32) NOT NULL COMMENT '原始代码（6 位或指数代码）',
    name VARCHAR(100) DEFAULT NULL COMMENT '证券简称',
    aliases VARCHAR(500) DEFAULT NULL COMMENT '别名，逗号分隔，供本地搜索',
    industry VARCHAR(100) DEFAULT NULL COMMENT '东财行业名',
    industry_code VARCHAR(32) DEFAULT NULL COMMENT '行业板块代码',
    tracking_index_code VARCHAR(64) DEFAULT NULL COMMENT 'ETF 跟踪指数（index-pool 匹配结果）',
    list_date DATE DEFAULT NULL COMMENT '上市日期',
    status VARCHAR(32) DEFAULT NULL COMMENT 'ACTIVE / SUSPENDED / DELISTED / UNKNOWN',
    source VARCHAR(100) NOT NULL COMMENT '来源',
    fetched_at DATETIME(3) NOT NULL COMMENT '数据抓取时间',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    CONSTRAINT chk_md_instrument_asset_type CHECK (asset_type IN ('STOCK','ETF','INDEX')),
    CONSTRAINT chk_md_instrument_source_not_blank CHECK (CHAR_LENGTH(TRIM(source)) > 0),
    UNIQUE KEY uk_md_instrument_asset_raw (asset_type, raw_code),
    INDEX idx_md_instrument_name (name),
    INDEX idx_md_instrument_industry (industry_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='标的母表（股票/ETF/指数统一）';

-- =====================================================================
-- 2. 行情日表
-- =====================================================================
CREATE TABLE IF NOT EXISTS md_price_daily (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    instrument_code VARCHAR(64) NOT NULL COMMENT 'md_instrument.instrument_code',
    trade_date DATE NOT NULL,
    adj_type VARCHAR(16) NOT NULL DEFAULT 'QFQ' COMMENT '复权类型：QFQ / NONE',
    open_price DECIMAL(18, 6) DEFAULT NULL,
    high_price DECIMAL(18, 6) DEFAULT NULL,
    low_price DECIMAL(18, 6) DEFAULT NULL,
    close_price DECIMAL(18, 6) NOT NULL,
    volume DECIMAL(24, 4) DEFAULT NULL COMMENT '成交量（手/股，按源原样存）',
    amount DECIMAL(24, 4) DEFAULT NULL COMMENT '成交额（元）',
    turnover_rate DECIMAL(12, 4) DEFAULT NULL COMMENT '换手率 %',
    pct_change DECIMAL(12, 4) DEFAULT NULL COMMENT '涨跌幅 %',
    source VARCHAR(100) NOT NULL,
    fetched_at DATETIME(3) NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    CONSTRAINT chk_md_price_close_positive CHECK (close_price > 0),
    CONSTRAINT chk_md_price_ohlc CHECK (
        (open_price IS NULL OR open_price > 0)
        AND (high_price IS NULL OR high_price > 0)
        AND (low_price IS NULL OR low_price > 0)
        AND (high_price IS NULL OR open_price IS NULL OR high_price >= open_price)
        AND (high_price IS NULL OR high_price >= close_price)
        AND (low_price IS NULL OR open_price IS NULL OR low_price <= open_price)
        AND (low_price IS NULL OR low_price <= close_price)
    ),
    CONSTRAINT chk_md_price_source_not_blank CHECK (CHAR_LENGTH(TRIM(source)) > 0),
    UNIQUE KEY uk_md_price_identity (instrument_code, trade_date, adj_type, source),
    INDEX idx_md_price_latest (instrument_code, adj_type, trade_date DESC),
    INDEX idx_md_price_fetched_at (fetched_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='行情日表（个股/指数/ETF）';

-- =====================================================================
-- 3. 估值日表
-- =====================================================================
CREATE TABLE IF NOT EXISTS md_valuation_daily (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    instrument_code VARCHAR(64) NOT NULL,
    trade_date DATE NOT NULL,
    pe_ttm DECIMAL(18, 6) DEFAULT NULL COMMENT 'PE(TTM)，亏损可为负',
    pb_mrq DECIMAL(18, 6) DEFAULT NULL COMMENT 'PB(MRQ)',
    ps_ttm DECIMAL(18, 6) DEFAULT NULL COMMENT 'PS(TTM)',
    dividend_yield DECIMAL(12, 4) DEFAULT NULL COMMENT '股息率 %',
    close_price DECIMAL(18, 6) DEFAULT NULL COMMENT '同一源的收盘价，供反推买入区间',
    percentile_method VARCHAR(64) DEFAULT NULL COMMENT '分位口径，与 market_valuation_history 同名字段对齐',
    source VARCHAR(100) NOT NULL,
    fetched_at DATETIME(3) NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    CONSTRAINT chk_md_valuation_source_not_blank CHECK (CHAR_LENGTH(TRIM(source)) > 0),
    UNIQUE KEY uk_md_valuation_identity (instrument_code, trade_date, source),
    INDEX idx_md_valuation_latest (instrument_code, trade_date DESC),
    INDEX idx_md_valuation_source_date (instrument_code, source, trade_date DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='估值日表（个股 PE/PB 历史与指数估值）';

-- =====================================================================
-- 4. 财务报告
-- =====================================================================
CREATE TABLE IF NOT EXISTS md_financial_report (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    stock_code VARCHAR(32) NOT NULL COMMENT '原始 6 位代码',
    report_date DATE NOT NULL COMMENT '报告期',
    report_type VARCHAR(16) NOT NULL COMMENT 'Q1 / H1 / Q3 / ANNUAL',
    announce_date DATE DEFAULT NULL COMMENT '公告日',
    available_from DATE DEFAULT NULL COMMENT '数据可用日（防前视偏差；取公告日与报告期较晚者）',
    revenue DECIMAL(24, 4) DEFAULT NULL COMMENT '营业收入（元）',
    revenue_yoy DECIMAL(12, 4) DEFAULT NULL COMMENT '营收同比 %',
    net_profit DECIMAL(24, 4) DEFAULT NULL COMMENT '归母净利润（元）',
    net_profit_yoy DECIMAL(12, 4) DEFAULT NULL COMMENT '归母净利同比 %',
    roe DECIMAL(12, 4) DEFAULT NULL COMMENT 'ROE %',
    gross_margin DECIMAL(12, 4) DEFAULT NULL COMMENT '毛利率 %',
    net_margin DECIMAL(12, 4) DEFAULT NULL COMMENT '净利率 %',
    ocf DECIMAL(24, 4) DEFAULT NULL COMMENT '经营活动现金流净额（元）',
    total_assets DECIMAL(24, 4) DEFAULT NULL,
    total_equity DECIMAL(24, 4) DEFAULT NULL,
    total_liabilities DECIMAL(24, 4) DEFAULT NULL,
    current_assets DECIMAL(24, 4) DEFAULT NULL,
    current_liabilities DECIMAL(24, 4) DEFAULT NULL,
    interest_expense DECIMAL(24, 4) DEFAULT NULL,
    ebit DECIMAL(24, 4) DEFAULT NULL,
    goodwill DECIMAL(24, 4) DEFAULT NULL,
    accounts_receivable DECIMAL(24, 4) DEFAULT NULL,
    source VARCHAR(100) NOT NULL,
    fetched_at DATETIME(3) NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    CONSTRAINT chk_md_financial_report_type CHECK (report_type IN ('Q1','H1','Q3','ANNUAL')),
    CONSTRAINT chk_md_financial_source_not_blank CHECK (CHAR_LENGTH(TRIM(source)) > 0),
    UNIQUE KEY uk_md_financial_identity (stock_code, report_date, report_type, source),
    INDEX idx_md_financial_stock_available (stock_code, available_from DESC, report_date DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='财务报告（东财数据中心）';

-- =====================================================================
-- 5. 资金流
-- =====================================================================
CREATE TABLE IF NOT EXISTS md_moneyflow_daily (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    stock_code VARCHAR(32) NOT NULL,
    trade_date DATE NOT NULL,
    main_net DECIMAL(24, 4) DEFAULT NULL COMMENT '主力净流入（元）',
    super_net DECIMAL(24, 4) DEFAULT NULL,
    large_net DECIMAL(24, 4) DEFAULT NULL,
    medium_net DECIMAL(24, 4) DEFAULT NULL,
    small_net DECIMAL(24, 4) DEFAULT NULL,
    main_ratio DECIMAL(12, 4) DEFAULT NULL COMMENT '主力净占比 %',
    source VARCHAR(100) NOT NULL,
    fetched_at DATETIME(3) NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    CONSTRAINT chk_md_moneyflow_source_not_blank CHECK (CHAR_LENGTH(TRIM(source)) > 0),
    UNIQUE KEY uk_md_moneyflow_identity (stock_code, trade_date, source),
    INDEX idx_md_moneyflow_latest (stock_code, trade_date DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='个股资金流日表';

-- =====================================================================
-- 6. 指数画像 / 权重 / 成分
-- =====================================================================
CREATE TABLE IF NOT EXISTS md_index_profile (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    index_code VARCHAR(64) NOT NULL,
    as_of DATE NOT NULL COMMENT '数据日期（不是抓取日期）',
    name VARCHAR(100) DEFAULT NULL,
    constituent_count INT DEFAULT NULL,
    top10_weight DECIMAL(12, 4) DEFAULT NULL COMMENT '前十大权重合计 %',
    pe_ttm DECIMAL(18, 6) DEFAULT NULL,
    dividend_yield DECIMAL(12, 4) DEFAULT NULL,
    total_market_cap DECIMAL(24, 4) DEFAULT NULL,
    tracking_index_code VARCHAR(64) DEFAULT NULL,
    source VARCHAR(100) NOT NULL,
    fetched_at DATETIME(3) NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    CONSTRAINT chk_md_index_profile_source_not_blank CHECK (CHAR_LENGTH(TRIM(source)) > 0),
    UNIQUE KEY uk_md_index_profile_identity (index_code, as_of, source),
    INDEX idx_md_index_profile_latest (index_code, as_of DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='指数画像（成分数、前十大权重、PE、股息率）';

CREATE TABLE IF NOT EXISTS md_index_industry_weight (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    index_code VARCHAR(64) NOT NULL,
    as_of DATE NOT NULL,
    industry_code VARCHAR(32) NOT NULL,
    industry_name VARCHAR(100) DEFAULT NULL,
    weight DECIMAL(12, 4) NOT NULL COMMENT '行业权重 %',
    source VARCHAR(100) NOT NULL,
    fetched_at DATETIME(3) NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    CONSTRAINT chk_md_index_industry_weight_positive CHECK (weight >= 0),
    CONSTRAINT chk_md_index_industry_source_not_blank CHECK (CHAR_LENGTH(TRIM(source)) > 0),
    UNIQUE KEY uk_md_index_industry_identity (index_code, as_of, industry_code, source),
    INDEX idx_md_index_industry_latest (index_code, as_of DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='指数行业权重（中证官网）';

CREATE TABLE IF NOT EXISTS md_index_constituent (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    index_code VARCHAR(64) NOT NULL,
    as_of DATE NOT NULL,
    stock_code VARCHAR(32) NOT NULL,
    stock_name VARCHAR(100) DEFAULT NULL,
    weight DECIMAL(12, 4) DEFAULT NULL COMMENT '权重 %（只有 top10 时有值）',
    source VARCHAR(100) NOT NULL,
    fetched_at DATETIME(3) NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    CONSTRAINT chk_md_index_constituent_source_not_blank CHECK (CHAR_LENGTH(TRIM(source)) > 0),
    UNIQUE KEY uk_md_index_constituent_identity (index_code, as_of, stock_code, source),
    INDEX idx_md_index_constituent_stock (stock_code, as_of DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='指数成分（当前只确认 top10；全量待探针）';

-- =====================================================================
-- 7. 行业板块
-- =====================================================================
CREATE TABLE IF NOT EXISTS md_industry_board (
    board_code VARCHAR(32) NOT NULL PRIMARY KEY COMMENT '东财行业板块代码，如 BK1036',
    name VARCHAR(100) NOT NULL,
    source VARCHAR(100) NOT NULL,
    fetched_at DATETIME(3) NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    CONSTRAINT chk_md_industry_board_source_not_blank CHECK (CHAR_LENGTH(TRIM(source)) > 0),
    INDEX idx_md_industry_board_name (name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='行业板块';

CREATE TABLE IF NOT EXISTS md_industry_constituent (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    board_code VARCHAR(32) NOT NULL,
    stock_code VARCHAR(32) NOT NULL,
    stock_name VARCHAR(100) DEFAULT NULL,
    as_of DATE NOT NULL,
    source VARCHAR(100) NOT NULL,
    fetched_at DATETIME(3) NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    CONSTRAINT chk_md_industry_constituent_source_not_blank CHECK (CHAR_LENGTH(TRIM(source)) > 0),
    UNIQUE KEY uk_md_industry_constituent_identity (board_code, stock_code, as_of, source),
    INDEX idx_md_industry_constituent_stock (stock_code, as_of DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='行业板块成分（按需拉取，不做每日全市场回填）';

-- =====================================================================
-- 8. 事件（新闻 / 公告 / 政策）
-- =====================================================================
CREATE TABLE IF NOT EXISTS md_event (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    instrument_code VARCHAR(64) DEFAULT NULL COMMENT '个股/指数键；政策与行业事件可为 NULL',
    category VARCHAR(32) NOT NULL COMMENT 'NOTICE / NEWS / POLICY',
    event_type VARCHAR(64) DEFAULT NULL COMMENT '业绩预增/减持/回购/监管处罚等',
    title VARCHAR(500) NOT NULL,
    summary TEXT DEFAULT NULL,
    url VARCHAR(1000) DEFAULT NULL,
    published_at DATETIME DEFAULT NULL,
    source VARCHAR(100) NOT NULL,
    importance VARCHAR(16) DEFAULT 'NORMAL' COMMENT 'HIGH / NORMAL / LOW',
    polarity VARCHAR(16) DEFAULT 'NEUTRAL' COMMENT 'POSITIVE / NEGATIVE / NEUTRAL / PENDING',
    content_hash VARCHAR(64) NOT NULL COMMENT '标题+来源+日期+链接的 SHA-256，去重键',
    fetched_at DATETIME(3) NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    CONSTRAINT chk_md_event_category CHECK (category IN ('NOTICE','NEWS','POLICY')),
    CONSTRAINT chk_md_event_polarity CHECK (polarity IN ('POSITIVE','NEGATIVE','NEUTRAL','PENDING')),
    CONSTRAINT chk_md_event_source_not_blank CHECK (CHAR_LENGTH(TRIM(source)) > 0),
    UNIQUE KEY uk_md_event_content_hash (content_hash),
    INDEX idx_md_event_instrument_time (instrument_code, published_at DESC),
    INDEX idx_md_event_category_time (category, published_at DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='事件缓存（新闻/公告/政策，不参与普通资讯情绪打分）';

-- =====================================================================
-- 9. 分析缓存
-- =====================================================================
CREATE TABLE IF NOT EXISTS md_analysis_cache (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    instrument_code VARCHAR(64) NOT NULL,
    snapshot_hash VARCHAR(64) NOT NULL COMMENT 'facts 快照 ID',
    rules_version VARCHAR(32) NOT NULL,
    prompt_version VARCHAR(32) NOT NULL,
    payload_json MEDIUMTEXT NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    expires_at DATETIME(3) NOT NULL,
    UNIQUE KEY uk_md_analysis_cache_identity (instrument_code, snapshot_hash, rules_version, prompt_version),
    INDEX idx_md_analysis_cache_expires (expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='规则结果与 LLM 解读缓存';

-- =====================================================================
-- 10. 同步任务
-- =====================================================================
CREATE TABLE IF NOT EXISTS md_sync_job (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    job_key VARCHAR(160) NOT NULL COMMENT '去重键：TASK:instrument:businessDate',
    task VARCHAR(40) NOT NULL COMMENT 'STOCK_DETAIL / INDEX_DETAIL / DAILY_MARKET_SNAPSHOT / DAILY_INDEX_PROFILE / DAILY_INDUSTRY / NEWS_REFRESH',
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING / RUNNING / DONE / FAILED / SKIPPED',
    priority INT NOT NULL DEFAULT 50 COMMENT '数字越大越先跑；用户任务 100，批量任务 10',
    instrument_code VARCHAR(64) DEFAULT NULL,
    payload_json TEXT DEFAULT NULL,
    `cursor` VARCHAR(255) DEFAULT NULL COMMENT '续跑游标',
    rows_affected INT DEFAULT NULL,
    error VARCHAR(1000) DEFAULT NULL,
    retry_after DATETIME(3) DEFAULT NULL COMMENT '限流冷却结束前不重排',
    started_at DATETIME(3) DEFAULT NULL,
    finished_at DATETIME(3) DEFAULT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    CONSTRAINT chk_md_sync_job_status CHECK (status IN ('PENDING','RUNNING','DONE','FAILED','SKIPPED')),
    UNIQUE KEY uk_md_sync_job_key (job_key),
    INDEX idx_md_sync_job_pick (status, retry_after, priority),
    INDEX idx_md_sync_job_instrument (instrument_code, task)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='同步任务队列';

-- =====================================================================
-- 11. 跨进程源状态（限流 + 冷却）
-- =====================================================================
CREATE TABLE IF NOT EXISTS md_source_state (
    provider VARCHAR(64) NOT NULL PRIMARY KEY COMMENT 'eastmoney:interactive / eastmoney:batch / tencent / csindex ...',
    next_allowed_at DATETIME(3) DEFAULT NULL COMMENT '下一次允许发车的时刻',
    cooldown_until DATETIME(3) DEFAULT NULL COMMENT '冷却截止；未到期零外呼',
    last_error VARCHAR(500) DEFAULT NULL,
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='跨进程限流与冷却状态';

-- =====================================================================
-- 12. ETF 消息面信号历史回测账本（V16）
-- =====================================================================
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
    t10_return_pct DECIMAL(12, 4) DEFAULT NULL COMMENT 'T+10交易日真实累计涨跌幅%',
    t20_return_pct DECIMAL(12, 4) DEFAULT NULL COMMENT 'T+20交易日真实累计涨跌幅%',
    t60_return_pct DECIMAL(12, 4) DEFAULT NULL COMMENT 'T+60交易日真实累计涨跌幅%',
    t1_excess_pct DECIMAL(12, 4) DEFAULT NULL COMMENT 'T+1相对沪深300超额收益%',
    t3_excess_pct DECIMAL(12, 4) DEFAULT NULL COMMENT 'T+3相对沪深300超额收益%',
    t5_excess_pct DECIMAL(12, 4) DEFAULT NULL COMMENT 'T+5相对沪深300超额收益%',
    t10_excess_pct DECIMAL(12, 4) DEFAULT NULL COMMENT 'T+10相对沪深300超额收益%',
    t20_excess_pct DECIMAL(12, 4) DEFAULT NULL COMMENT 'T+20相对沪深300超额收益%',
    t60_excess_pct DECIMAL(12, 4) DEFAULT NULL COMMENT 'T+60相对沪深300超额收益%',
    valuation_zone VARCHAR(16) DEFAULT NULL COMMENT '信号日估值/位置区间：LOW / MID / HIGH / UNKNOWN',
    valuation_basis VARCHAR(24) DEFAULT NULL COMMENT '信号日估值口径：PE_PERCENTILE / PRICE_1Y / NONE',
    valuation_percentile DECIMAL(8, 2) DEFAULT NULL COMMENT '信号日PE分位或1年价格分位%',
    sector_name VARCHAR(48) DEFAULT NULL COMMENT '信号日所属行业/板块名',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    CONSTRAINT chk_market_pulse_journal_signal CHECK (signal_type IN ('BULLISH','BEARISH','WAIT')),
    UNIQUE KEY uk_market_pulse_journal_day_etf (signal_date, etf_code),
    INDEX idx_market_pulse_journal_etf_date (etf_code, signal_date DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='ETF消息面信号历史回测账本';

-- =====================================================================
-- 13. ETF 量化策略与回测实验室（V17__etf_strategy_backtest.sql）
-- =====================================================================
CREATE TABLE IF NOT EXISTS quant_strategy (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL COMMENT '所属用户ID',
    name VARCHAR(120) NOT NULL COMMENT '策略名称',
    description VARCHAR(500) DEFAULT NULL COMMENT '策略说明',
    strategy_type VARCHAR(32) NOT NULL DEFAULT 'PYTHON_CODE' COMMENT '策略形态：PYTHON_CODE',
    code_content MEDIUMTEXT NOT NULL COMMENT 'Python 策略源码',
    code_sha256 VARCHAR(64) NOT NULL COMMENT '源码 SHA-256 摘要',
    symbols_json TEXT NOT NULL COMMENT '默认回测 ETF 代码列表 JSON',
    benchmark_code VARCHAR(32) NOT NULL DEFAULT '510300' COMMENT '默认对比基准 ETF 代码',
    params_json TEXT DEFAULT NULL COMMENT '默认参数覆盖 JSON',
    fee_config_json TEXT DEFAULT NULL COMMENT '交易费率/滑点/T+1 配置 JSON',
    status VARCHAR(24) NOT NULL DEFAULT 'DRAFT' COMMENT '状态：DRAFT / VERIFIED / PAPER_ACTIVE / ARCHIVED',
    latest_run_id BIGINT DEFAULT NULL COMMENT '最近一次成功回测记录 ID',
    latest_metrics_json TEXT DEFAULT NULL COMMENT '最近一次回测核心绩效摘要 JSON',
    paper_trading_enabled TINYINT NOT NULL DEFAULT 0 COMMENT '二期预留：是否开启每日模拟盘跟踪',
    push_channel_ids_json VARCHAR(500) DEFAULT NULL COMMENT '二期预留：信号推送绑定渠道 ID 列表 JSON',
    paper_state_json MEDIUMTEXT DEFAULT NULL COMMENT '二期预留：模拟盘虚拟持仓与跨日状态 JSON',
    last_signal_date DATE DEFAULT NULL COMMENT '二期预留：最近一次模拟盘信号运算交易日',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    CONSTRAINT chk_quant_strategy_status CHECK (status IN ('DRAFT','VERIFIED','PAPER_ACTIVE','ARCHIVED')),
    INDEX idx_quant_strategy_user_updated (user_id, updated_at DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='ETF量化策略库（预留模拟盘跟踪）';

CREATE TABLE IF NOT EXISTS quant_backtest_run (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    strategy_id BIGINT DEFAULT NULL COMMENT '关联策略 ID（未保存快跑时可空）',
    user_id BIGINT NOT NULL COMMENT '触发回测用户 ID',
    strategy_name VARCHAR(120) NOT NULL COMMENT '回测时策略名称快照',
    code_snapshot MEDIUMTEXT NOT NULL COMMENT '回测时 Python 源码快照',
    code_sha256 VARCHAR(64) NOT NULL COMMENT '回测时源码 SHA-256',
    symbols_json TEXT NOT NULL COMMENT '回测 ETF 标的池 JSON',
    benchmark_code VARCHAR(32) NOT NULL COMMENT '基准 ETF 代码',
    params_snapshot_json TEXT DEFAULT NULL COMMENT '生效参数快照 JSON',
    fee_config_json TEXT DEFAULT NULL COMMENT '生效费率与撮合配置 JSON',
    start_date DATE NOT NULL COMMENT '实际回测起始交易日',
    end_date DATE NOT NULL COMMENT '实际回测结束交易日',
    initial_capital DECIMAL(18, 2) NOT NULL COMMENT '初始资金（元）',
    execution_mode VARCHAR(24) NOT NULL DEFAULT 'NEXT_OPEN' COMMENT '成交模式：NEXT_OPEN / SAME_CLOSE',
    status VARCHAR(16) NOT NULL COMMENT '执行状态：SUCCESS / FAILED',
    metrics_json TEXT DEFAULT NULL COMMENT '核心绩效指标 JSON',
    result_json LONGTEXT DEFAULT NULL COMMENT '完整净值曲线/交割单/年度收益/日志 JSON',
    error_message VARCHAR(1000) DEFAULT NULL COMMENT '失败或安全拦截原因',
    duration_ms INT NOT NULL DEFAULT 0 COMMENT '沙箱执行耗时毫秒',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT chk_quant_run_status CHECK (status IN ('SUCCESS','FAILED')),
    CONSTRAINT chk_quant_run_mode CHECK (execution_mode IN ('NEXT_OPEN','SAME_CLOSE')),
    INDEX idx_quant_run_user_created (user_id, created_at DESC),
    INDEX idx_quant_run_strategy_created (strategy_id, created_at DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='ETF量化策略回测运行记录';

-- ============================================================
-- 个人实盘持仓监控与同花顺导入（V18 / ADR-024）
-- ============================================================
CREATE TABLE IF NOT EXISTS user_portfolio_account (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL COMMENT '所属用户ID',
    broker_name VARCHAR(64) NOT NULL DEFAULT '中国银河证券（同花顺）' COMMENT '开户券商与交易端备注',
    cash_balance DECIMAL(18, 2) NOT NULL DEFAULT 0.00 COMMENT '可用现金余额（元）',
    target_allocations_json TEXT DEFAULT NULL COMMENT '各资产类别目标配置比例 JSON',
    max_single_weight_pct DECIMAL(5, 2) NOT NULL DEFAULT 25.00 COMMENT '单标的超配提醒阈值（%）',
    max_group_weight_pct DECIMAL(5, 2) NOT NULL DEFAULT 40.00 COMMENT '同赛道/同类别集中度阈值（%）',
    premium_warn_pct DECIMAL(5, 2) NOT NULL DEFAULT 1.50 COMMENT 'ETF 场内溢价预警阈值（%）',
    stop_loss_warn_pct DECIMAL(5, 2) NOT NULL DEFAULT -12.00 COMMENT '单标的浮亏复核阈值（%）',
    take_profit_warn_pct DECIMAL(5, 2) NOT NULL DEFAULT 25.00 COMMENT '单标的浮盈提示阈值（%）',
    push_enabled TINYINT NOT NULL DEFAULT 0 COMMENT '是否开启工作日盘后自动体检推送',
    push_channel_ids_json VARCHAR(500) DEFAULT NULL COMMENT '绑定推送渠道 ID 列表 JSON（空表示全部启用渠道）',
    sync_source VARCHAR(32) NOT NULL DEFAULT 'MANUAL' COMMENT '最近同步来源：MANUAL / THS_CSV / THS_TEXT / SCREENSHOT_OCR / LOCAL_MIGRATE / MINIQMT',
    last_sync_at DATETIME DEFAULT NULL COMMENT '最近一次持仓同步时间',
    last_health_push_date DATE DEFAULT NULL COMMENT '最近一次盘后体检推送日期',
    quiet_hours_enabled TINYINT NOT NULL DEFAULT 1 COMMENT '是否开启夜间免打扰（突发推送静音并汇总入次日早报）',
    quiet_start_hour INT NOT NULL DEFAULT 22 COMMENT '免打扰开始小时（0..23，默认22点）',
    quiet_end_hour INT NOT NULL DEFAULT 7 COMMENT '免打扰结束小时（0..23，默认次日7点）',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_portfolio_account_user (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='个人实盘持仓账户与监控规则配置';

CREATE TABLE IF NOT EXISTS user_portfolio_holding (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL COMMENT '所属用户ID',
    instrument_code VARCHAR(32) NOT NULL COMMENT '统一标的键：STOCK:600519 / ETF:510300',
    raw_code VARCHAR(16) NOT NULL COMMENT '6 位证券代码',
    asset_type VARCHAR(16) NOT NULL COMMENT '资产类型：STOCK / ETF',
    market VARCHAR(8) DEFAULT NULL COMMENT '交易市场：SH / SZ / BJ',
    name VARCHAR(120) NOT NULL COMMENT '证券简称',
    asset_group VARCHAR(32) NOT NULL DEFAULT 'stock_core' COMMENT '资产分类：csi300 / dividend / technology / chinext / overseas / gold / bond / stock_core',
    shares BIGINT NOT NULL COMMENT '当前持股/持仓份数',
    available_shares BIGINT DEFAULT NULL COMMENT '可用股数/份额',
    avg_cost DECIMAL(14, 4) NOT NULL COMMENT '持仓成本价（元）',
    total_cost DECIMAL(18, 2) NOT NULL COMMENT '总投入成本（元）',
    broker_market_value DECIMAL(18, 2) DEFAULT NULL COMMENT '导入时券商参考市值（元）',
    source VARCHAR(32) NOT NULL DEFAULT 'MANUAL' COMMENT '记录来源：MANUAL / THS_CSV / THS_TEXT / SCREENSHOT_OCR / LOCAL_MIGRATE / MINIQMT',
    note VARCHAR(255) DEFAULT NULL COMMENT '个人备注',
    synced_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '最近同步时间',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_portfolio_holding_user_code (user_id, instrument_code),
    INDEX idx_portfolio_holding_user_updated (user_id, updated_at DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='个人实盘持仓明细（支持股票与ETF）';

CREATE TABLE IF NOT EXISTS user_portfolio_sync_log (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL COMMENT '所属用户ID',
    sync_source VARCHAR(32) NOT NULL COMMENT '同步来源：THS_CSV / THS_TEXT / SCREENSHOT_OCR / MANUAL / LOCAL_MIGRATE / MINIQMT',
    sync_mode VARCHAR(16) NOT NULL DEFAULT 'REPLACE' COMMENT '同步模式：REPLACE / MERGE / SINGLE',
    holdings_count INT NOT NULL DEFAULT 0 COMMENT '同步后持仓标的数',
    total_cost DECIMAL(18, 2) NOT NULL DEFAULT 0.00 COMMENT '同步后总成本（元）',
    total_market_value DECIMAL(18, 2) DEFAULT NULL COMMENT '同步时参考总市值（元）',
    summary VARCHAR(500) DEFAULT NULL COMMENT '同步摘要说明',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    INDEX idx_portfolio_sync_user_created (user_id, created_at DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='个人持仓同步与导入审计日志';

-- ============================================================
-- 个人持仓每日三时段新闻政策研判与 ETF 推荐归档（V19 / ADR-025）
-- ============================================================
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

-- ============================================================
-- 多源实时财经新闻爬取与利好/利空标的映射库（V20 / ADR-026）
-- ============================================================
CREATE TABLE IF NOT EXISTS market_news_item (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    fingerprint VARCHAR(64) NOT NULL COMMENT '跨源去重指纹（规范化标题哈希）',
    title VARCHAR(320) NOT NULL COMMENT '提炼后的清晰标题',
    content MEDIUMTEXT NOT NULL COMMENT '清洗后的正文摘要/全文',
    source VARCHAR(48) NOT NULL COMMENT '主来源（新浪财经7x24/同花顺快讯/华尔街见闻7x24/东财资讯）',
    corroborated_sources VARCHAR(200) DEFAULT NULL COMMENT '多源印证来源列表（逗号分隔）',
    url VARCHAR(600) DEFAULT NULL COMMENT '原文链接',
    published_at DATETIME NOT NULL COMMENT '新闻发布时间（北京时间）',
    publish_date DATE NOT NULL COMMENT '新闻发布日期（按天筛选索引键）',
    crawled_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '首次爬取入库时间',
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '最近更新时间',
    tier VARCHAR(8) NOT NULL DEFAULT 'L3' COMMENT '重要度级别：L1 / L2 / L3',
    tier_label VARCHAR(32) NOT NULL COMMENT '重要度中文标签',
    importance_score INT NOT NULL DEFAULT 30 COMMENT '综合重要度评分 0..100',
    source_important TINYINT NOT NULL DEFAULT 0 COMMENT '原媒体是否标红/重磅',
    polarity VARCHAR(16) NOT NULL DEFAULT 'NEUTRAL' COMMENT '整体方向：BULLISH / BEARISH / MIXED / NEUTRAL',
    polarity_label VARCHAR(24) NOT NULL COMMENT '方向中文标签：利好 / 利空 / 多空交织 / 中性',
    polarity_reason VARCHAR(255) DEFAULT NULL COMMENT '极性判定依据摘要',
    validity_hours INT NOT NULL DEFAULT 24 COMMENT '预估影响有效时长（小时）',
    valid_until DATETIME NOT NULL COMMENT '预计影响截止时间（用于筛选目前有效要闻）',
    validity_label VARCHAR(48) DEFAULT NULL COMMENT '时效周期说明',
    impacts_json MEDIUMTEXT NOT NULL COMMENT 'JSON数组：每条具体利好/利空对象（代码、名称、板块、方向、理由）',
    target_codes VARCHAR(500) DEFAULT NULL COMMENT '逗号包裹的关联代码串（如 ,510300,512000,）',
    raw_tags VARCHAR(255) DEFAULT NULL COMMENT '原始媒体标签',
    ai_refined TINYINT NOT NULL DEFAULT 0 COMMENT '是否已完成 DeepSeek 语义精标',
    ai_note VARCHAR(500) DEFAULT NULL COMMENT 'DeepSeek 一句话传导逻辑精解',
    stock_codes VARCHAR(400) DEFAULT NULL COMMENT '逗号包裹的关联 A 股个股 6 位代码串',
    lead_etf_code VARCHAR(16) DEFAULT NULL COMMENT '头号受影响代表 ETF 代码（用于 T+N 兑现回测）',
    t1_return_pct DECIMAL(10, 4) DEFAULT NULL COMMENT '头号 ETF 发布后 T+1 交易日涨跌幅%',
    t3_return_pct DECIMAL(10, 4) DEFAULT NULL COMMENT '头号 ETF 发布后 T+3 交易日累计涨跌幅%',
    UNIQUE KEY uk_market_news_fingerprint (fingerprint),
    INDEX idx_market_news_pub_date_time (publish_date, published_at DESC),
    INDEX idx_market_news_pub_time (published_at DESC),
    INDEX idx_market_news_valid_score (valid_until, importance_score DESC),
    INDEX idx_market_news_polarity_date (polarity, publish_date)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='多源实时财经新闻与利好利空标的映射库';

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

-- ============================================================
-- 事前预警重磅财经日历事后监督与已发生事件复盘表（V23 / ADR-032）
-- ============================================================
CREATE TABLE IF NOT EXISTS macro_calendar_event (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    event_key VARCHAR(80) NOT NULL COMMENT '唯一事件键（wscn:<id> 或 日期|标题哈希）',
    wscn_id VARCHAR(40) DEFAULT NULL COMMENT '华尔街见闻原始日程 ID',
    calendar_type VARCHAR(8) NOT NULL DEFAULT 'FE' COMMENT '类型：FD 经济数据 / FE 重磅事件会议财报',
    event_time DATETIME NOT NULL COMMENT '预定发生/公布时间（北京时间）',
    event_date DATE NOT NULL COMMENT '预定日期（筛选索引键）',
    country VARCHAR(48) NOT NULL COMMENT '国家/地区',
    country_code VARCHAR(16) DEFAULT NULL COMMENT '国家/地区编码',
    title VARCHAR(320) NOT NULL COMMENT '重大事件标题',
    importance INT NOT NULL DEFAULT 3 COMMENT '重要度星级 1..4',
    actual VARCHAR(64) DEFAULT NULL COMMENT '实际公布值',
    forecast VARCHAR(64) DEFAULT NULL COMMENT '市场预期值',
    previous VARCHAR(64) DEFAULT NULL COMMENT '前值',
    unit VARCHAR(32) DEFAULT NULL COMMENT '单位',
    foresight VARCHAR(600) DEFAULT NULL COMMENT '前瞻/背景说明',
    monitor_status VARCHAR(24) NOT NULL DEFAULT 'UPCOMING' COMMENT '监督状态：UPCOMING(未发生) / PENDING_RESULT(已过时待出结果) / SETTLED(已获结果并研判)',
    result_summary TEXT DEFAULT NULL COMMENT '客观事件结果摘要',
    result_source VARCHAR(80) DEFAULT NULL COMMENT '结果核验来源',
    result_url VARCHAR(600) DEFAULT NULL COMMENT '结果权威报道原文链接',
    related_news_json MEDIUMTEXT DEFAULT NULL COMMENT 'JSON数组：关联落地佐证快讯列表',
    stock_polarity VARCHAR(16) NOT NULL DEFAULT 'NEUTRAL' COMMENT '对股市整体方向：BULLISH / BEARISH / MIXED / NEUTRAL',
    stock_polarity_label VARCHAR(24) NOT NULL DEFAULT '中性影响' COMMENT '对股市整体方向中文标签',
    stock_impact_reason VARCHAR(500) DEFAULT NULL COMMENT '对股市利好/利空传导依据',
    etf_impacts_json MEDIUMTEXT NOT NULL COMMENT 'JSON数组：具体对哪些ETF利好/对哪些ETF利空（ImpactTarget列表）',
    affected_codes_json VARCHAR(500) DEFAULT NULL COMMENT 'JSON数组：事前预估受影响 ETF 代码',
    ai_analyzed TINYINT NOT NULL DEFAULT 0 COMMENT '是否已完成 DeepSeek 事后结果与 ETF 传导精标',
    monitored_at DATETIME DEFAULT NULL COMMENT '最近一次监督核查时间',
    settled_at DATETIME DEFAULT NULL COMMENT '首次捕获结果并完成研判时间',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_macro_cal_event_key (event_key),
    INDEX idx_macro_cal_status_time (monitor_status, event_time DESC),
    INDEX idx_macro_cal_time (event_time DESC),
    INDEX idx_macro_cal_date (event_date DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='重磅财经日历事前预警与事后结果监督归档库';

-- V24: 投研闭环增强（自选观察池上云、巨潮官方公告雷达、模拟盘样本外净值账本、资讯自定义关键词雷达）
CREATE TABLE IF NOT EXISTS user_watchlist_item (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL COMMENT '所属用户ID',
    raw_code VARCHAR(16) NOT NULL COMMENT '6位证券代码',
    asset_type VARCHAR(16) NOT NULL DEFAULT 'ETF' COMMENT '资产类型：ETF / STOCK',
    name VARCHAR(120) NOT NULL COMMENT '证券简称',
    note VARCHAR(255) DEFAULT NULL COMMENT '个人观察备注',
    target_buy_price DECIMAL(14, 4) DEFAULT NULL COMMENT '心理击球/观察目标价（元，可选）',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_user_watchlist_code (user_id, raw_code),
    INDEX idx_user_watchlist_updated (user_id, updated_at DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='个人云端自选观察池（跨端同步、联动资讯过滤与到价提醒）';

CREATE TABLE IF NOT EXISTS market_cninfo_announcement (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    announcement_id VARCHAR(64) NOT NULL COMMENT '巨潮官方公告唯一ID',
    sec_code VARCHAR(16) NOT NULL COMMENT '6位股票代码',
    sec_name VARCHAR(80) NOT NULL COMMENT '证券简称',
    title VARCHAR(320) NOT NULL COMMENT '公告标题',
    category VARCHAR(32) NOT NULL COMMENT '分类：业绩预告 / 增持回购 / 分红派息 / 减持提示 / 并购重组 / 监管风险 / 定期报告 / 重大事项',
    importance VARCHAR(8) NOT NULL DEFAULT 'L2' COMMENT '重要度：L1 / L2 / L3',
    polarity VARCHAR(16) NOT NULL DEFAULT 'NEUTRAL' COMMENT '方向：BULLISH / BEARISH / NEUTRAL',
    publish_time DATETIME NOT NULL COMMENT '公告发布时间（北京时间）',
    publish_date DATE NOT NULL COMMENT '公告发布日期',
    pdf_url VARCHAR(600) DEFAULT NULL COMMENT '巨潮官方 PDF 原文链接',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_cninfo_ann_id (announcement_id),
    INDEX idx_cninfo_code_date (sec_code, publish_date DESC, publish_time DESC),
    INDEX idx_cninfo_date (publish_date DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='持仓与自选个股巨潮官方一手公告防雷雷达库';

CREATE TABLE IF NOT EXISTS quant_paper_nav_daily (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    strategy_id BIGINT NOT NULL COMMENT '关联策略 ID',
    user_id BIGINT NOT NULL COMMENT '所属用户 ID',
    trade_date DATE NOT NULL COMMENT '交易日（北京时间）',
    nav DECIMAL(14, 6) NOT NULL DEFAULT 1.000000 COMMENT '样本外模拟盘累计单位净值（首日=1.0）',
    benchmark_nav DECIMAL(14, 6) DEFAULT NULL COMMENT '同期基准 ETF 累计单位净值（首日=1.0）',
    equity DECIMAL(18, 2) NOT NULL COMMENT '当日估算总权益（元）',
    daily_return_pct DECIMAL(10, 4) NOT NULL DEFAULT 0.0000 COMMENT '当日模拟收益率（%）',
    position_summary VARCHAR(400) DEFAULT NULL COMMENT '当日目标持仓简报',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_paper_nav_strategy_date (strategy_id, trade_date),
    INDEX idx_paper_nav_user_date (user_id, trade_date DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='策略模拟盘样本外每日跟踪净值账本';

CREATE TABLE IF NOT EXISTS user_news_keyword_watch (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL COMMENT '所属用户ID',
    keyword VARCHAR(64) NOT NULL COMMENT '自定义监控关键词（如 固态电池 / 人形机器人）',
    label VARCHAR(80) DEFAULT NULL COMMENT '展示标签备注',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_news_kw_watch_user_kw (user_id, keyword),
    INDEX idx_news_kw_watch_user (user_id, id DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='实时资讯用户自定义关键词监控雷达';

-- V25
CREATE TABLE IF NOT EXISTS etf_observation (
    etf_code CHAR(6) NOT NULL,
    as_of DATE NOT NULL,
    premium_pct DECIMAL(12,5) NULL,
    quote_time DATETIME NULL,
    iopv DECIMAL(18,6) NULL,
    close_price DECIMAL(18,6) NULL,
    fund_units DECIMAL(26,4) NULL COMMENT '披露份额，单位份',
    PRIMARY KEY (etf_code, as_of)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='ETF 收盘参考溢价与独立披露份额';

CREATE TABLE IF NOT EXISTS etf_product_profile (
    etf_code CHAR(6) PRIMARY KEY,
    name VARCHAR(150),
    target_name VARCHAR(255),
    aum DECIMAL(26,4),
    aum_date DATE,
    management_pct DECIMAL(12,6),
    custody_pct DECIMAL(12,6),
    tracking_error_pct DECIMAL(12,6),
    tracking_date DATE,
    checked_at DATETIME NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='ETF 基金档案最近观测';

-- V26
CREATE TABLE IF NOT EXISTS market_flow_daily (
    trade_date DATE NOT NULL PRIMARY KEY COMMENT '交易日',
    sh_amount DECIMAL(24, 4) DEFAULT NULL COMMENT '上证成交额（元）',
    sz_amount DECIMAL(24, 4) DEFAULT NULL COMMENT '深证成交额（元）',
    bj_amount DECIMAL(24, 4) DEFAULT NULL COMMENT '北证50指数成交额（元，独立列示不并入两市）',
    total_amount DECIMAL(24, 4) DEFAULT NULL COMMENT '沪深两市总成交额（元，sh_amount + sz_amount）',
    sh_volume DECIMAL(24, 4) DEFAULT NULL COMMENT '上证成交量（手）',
    sz_volume DECIMAL(24, 4) DEFAULT NULL COMMENT '深证成交量（手）',
    total_volume DECIMAL(24, 4) DEFAULT NULL COMMENT '沪深两市总成交量（手）',
    sh_close DECIMAL(18, 4) DEFAULT NULL COMMENT '上证指数收盘点位',
    sh_pct_change DECIMAL(10, 4) DEFAULT NULL COMMENT '上证指数涨跌幅 %',
    sz_close DECIMAL(18, 4) DEFAULT NULL COMMENT '深证成指收盘点位',
    sz_pct_change DECIMAL(10, 4) DEFAULT NULL COMMENT '深证成指涨跌幅 %',
    up_count INT DEFAULT NULL COMMENT '全市场上涨家数',
    down_count INT DEFAULT NULL COMMENT '全市场下跌家数',
    flat_count INT DEFAULT NULL COMMENT '全市场平盘家数',
    main_net_inflow DECIMAL(24, 4) DEFAULT NULL COMMENT '大盘主力净流入（元，东财大单估算辅助口径）',
    margin_balance DECIMAL(24, 4) DEFAULT NULL COMMENT '沪深两融余额（元，RZRQYE）',
    margin_finance_balance DECIMAL(24, 4) DEFAULT NULL COMMENT '沪深融资余额（元，RZYE）',
    margin_short_balance DECIMAL(24, 4) DEFAULT NULL COMMENT '沪深融券余额（元，RQYE）',
    margin_buy_amount DECIMAL(24, 4) DEFAULT NULL COMMENT '当日融资发生额（元，RZMRE）',
    margin_repay_amount DECIMAL(24, 4) DEFAULT NULL COMMENT '当日融资偿还额（元，RZCHE）',
    margin_net_buy DECIMAL(24, 4) DEFAULT NULL COMMENT '当日融资净流入额（元，RZJME = RZMRE - RZCHE）',
    southbound_net_inflow DECIMAL(24, 4) DEFAULT NULL COMMENT '港股通南向净流入合计（港元）',
    southbound_sh_net DECIMAL(24, 4) DEFAULT NULL COMMENT '沪市港股通净流入（港元）',
    southbound_sz_net DECIMAL(24, 4) DEFAULT NULL COMMENT '深市港股通净流入（港元）',
    southbound_deal_amount DECIMAL(24, 4) DEFAULT NULL COMMENT '港股通南向总成交额（港元）',
    turnover_source VARCHAR(64) DEFAULT NULL COMMENT '两市成交额数据源',
    breadth_source VARCHAR(64) DEFAULT NULL COMMENT '涨跌家数数据源',
    margin_source VARCHAR(64) DEFAULT NULL COMMENT '两融数据源',
    southbound_source VARCHAR(64) DEFAULT NULL COMMENT '港股通南向数据源',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    INDEX idx_market_flow_daily_updated (updated_at DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='全市场每日成交量与真实资金流总账';

CREATE TABLE IF NOT EXISTS etf_share_flow_daily (
    etf_code CHAR(6) NOT NULL COMMENT '6位ETF代码',
    trade_date DATE NOT NULL COMMENT '交易所披露归属交易日',
    exchange VARCHAR(8) NOT NULL COMMENT 'SSE / SZSE',
    etf_name VARCHAR(120) DEFAULT NULL COMMENT 'ETF 简称',
    total_units DECIMAL(26, 4) NOT NULL COMMENT '交易所官方披露总份额（份）',
    units_delta DECIMAL(26, 4) DEFAULT NULL COMMENT '较上一有效披露日份额变化（份）',
    ref_price DECIMAL(18, 6) DEFAULT NULL COMMENT '估算净申赎参考价（元，优先同日IOPV或收盘价）',
    est_net_flow DECIMAL(24, 4) DEFAULT NULL COMMENT '估算净申赎金额（元，units_delta * ref_price）',
    turnover_amount DECIMAL(24, 4) DEFAULT NULL COMMENT '当日场内成交额（元）',
    source VARCHAR(64) NOT NULL COMMENT '数据源（sse-official / szse-official）',
    fetched_at DATETIME NOT NULL COMMENT '采集时间',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (etf_code, trade_date),
    INDEX idx_etf_share_flow_date (trade_date DESC, est_net_flow),
    INDEX idx_etf_share_flow_exchange_date (exchange, trade_date DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='交易所官方ETF每日份额与净申赎估算账本';

CREATE TABLE IF NOT EXISTS market_sector_flow_daily (
    trade_date DATE NOT NULL COMMENT '交易日',
    scope VARCHAR(16) NOT NULL COMMENT '口径：A_INDUSTRY / ETF_CATEGORY',
    sector_name VARCHAR(64) NOT NULL COMMENT '行业或ETF赛道名称',
    constituent_count INT NOT NULL COMMENT '当日参与统计的有效标的数',
    total_amount DECIMAL(24, 4) NOT NULL COMMENT '该行业/赛道当日总成交额（元）',
    amount_share_pct DECIMAL(10, 4) NOT NULL COMMENT '占当日同口径总成交额占比 %',
    avg_turnover_rate DECIMAL(10, 4) DEFAULT NULL COMMENT '平均换手率 %',
    avg_pct_change DECIMAL(10, 4) DEFAULT NULL COMMENT '等权平均涨跌幅 %',
    up_count INT DEFAULT NULL COMMENT '上涨标的数',
    down_count INT DEFAULT NULL COMMENT '下跌标的数',
    total_market_cap DECIMAL(26, 4) DEFAULT NULL COMMENT '汇总总市值（元）',
    source VARCHAR(64) NOT NULL COMMENT '聚合来源',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (trade_date, scope, sector_name),
    INDEX idx_sector_flow_scope_date (scope, trade_date DESC),
    INDEX idx_sector_flow_sector (scope, sector_name, trade_date DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='行业与赛道每日成交额占比及拥挤度账本';


CREATE TABLE IF NOT EXISTS pre_market_etf_briefing (
    trade_date DATE NOT NULL PRIMARY KEY COMMENT '归属交易日（北京时间）',
    window_start DATETIME NOT NULL COMMENT '隔夜资讯窗口起点（上个交易日 15:00）',
    window_end DATETIME NOT NULL COMMENT '隔夜资讯窗口终点（生成时刻 / 09:25）',
    market_summary VARCHAR(600) DEFAULT NULL COMMENT '盘前隔夜外盘、昨日量能与主线一句话总览',
    overnight_snapshot_json MEDIUMTEXT DEFAULT NULL COMMENT '隔夜外盘、昨日资金流摘要与今日宏观日历 JSON',
    headline_events_json MEDIUMTEXT DEFAULT NULL COMMENT '昨日收盘至今 Top 最重要消息面 JSON',
    etf_decisions_json MEDIUMTEXT DEFAULT NULL COMMENT '全市场核心 ETF 盘前逐只决策（利好/利空/短线/长线/进场节奏/竞价核验）JSON',
    summary_markdown MEDIUMTEXT DEFAULT NULL COMMENT 'DeepSeek 盘前总策略或纯规则降级总结 Markdown',
    ai_generated TINYINT NOT NULL DEFAULT 0 COMMENT '是否由 DeepSeek 生成盘前总策略',
    auction_checked TINYINT NOT NULL DEFAULT 0 COMMENT '09:26 集合竞价防追高哨兵是否已完成校验',
    auction_checked_at DATETIME DEFAULT NULL COMMENT '集合竞价核验完成时间',
    pushed TINYINT NOT NULL DEFAULT 0 COMMENT '是否已完成盘前推送',
    generated_at DATETIME NOT NULL COMMENT '最近生成时间',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    INDEX idx_pre_market_briefing_gen (generated_at DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='交易日盘前全市场 ETF 作战简报归档';

CREATE TABLE IF NOT EXISTS pre_market_etf_pick_track (
    trade_date DATE NOT NULL COMMENT '盘前推荐归属交易日',
    etf_code CHAR(6) NOT NULL COMMENT '6位 ETF 代码',
    etf_name VARCHAR(100) NOT NULL COMMENT 'ETF 简称',
    horizon VARCHAR(24) NOT NULL COMMENT '分档：RESONANCE / SHORT_TERM / LONG_TERM / AVOID',
    action_stance VARCHAR(80) NOT NULL COMMENT '盘前进场节奏结论',
    signal_type VARCHAR(16) NOT NULL COMMENT 'BULLISH / BEARISH / WAIT',
    prev_close DECIMAL(12, 4) DEFAULT NULL COMMENT '上一交易日收盘价',
    auction_open_price DECIMAL(12, 4) DEFAULT NULL COMMENT '09:26 集合竞价开盘参考价',
    auction_gap_pct DECIMAL(10, 4) DEFAULT NULL COMMENT '集合竞价高开/低开幅度 %',
    auction_premium_pct DECIMAL(10, 4) DEFAULT NULL COMMENT '集合竞价实时 IOPV 溢价率 %',
    auction_verdict VARCHAR(32) DEFAULT NULL COMMENT '竞价判定：RATIONAL / GAP_WARN / OVERHEATED / GAP_DOWN',
    t0_close_return_pct DECIMAL(10, 4) DEFAULT NULL COMMENT '当日收盘涨跌幅 %（vs 昨收）',
    t0_intraday_return_pct DECIMAL(10, 4) DEFAULT NULL COMMENT '当日开盘至收盘收益 %（防追高验证）',
    t3_return_pct DECIMAL(10, 4) DEFAULT NULL COMMENT 'T+3 累计涨跌幅 %',
    t5_return_pct DECIMAL(10, 4) DEFAULT NULL COMMENT 'T+5 累计涨跌幅 %',
    settled_at DATETIME DEFAULT NULL COMMENT '最近一次盘后零外呼结算时间',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (trade_date, etf_code),
    INDEX idx_pre_market_track_horizon (horizon, trade_date DESC),
    INDEX idx_pre_market_track_unsettled (settled_at, trade_date DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='盘前 ETF 建议事后 T+0/T+3/T+5 真实兑现验证账本';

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

CREATE TABLE IF NOT EXISTS market_sector_moneyflow_daily (
    trade_date DATE NOT NULL COMMENT '归属交易日（北京时间）',
    sector_code VARCHAR(32) NOT NULL COMMENT '新浪行业板块代码（如 new_jrhy / new_dzqj）',
    sector_name VARCHAR(64) NOT NULL COMMENT '行业板块名称（如 金融行业 / 电子器件）',
    inflow_amount DECIMAL(22, 2) DEFAULT NULL COMMENT '总流入金额（元）',
    outflow_amount DECIMAL(22, 2) DEFAULT NULL COMMENT '总流出金额（元）',
    net_amount DECIMAL(22, 2) NOT NULL COMMENT '净流入金额（元，正=净流入，负=净流出）',
    net_ratio_pct DECIMAL(10, 4) DEFAULT NULL COMMENT '净流入占比 %',
    pct_change DECIMAL(10, 4) DEFAULT NULL COMMENT '板块平均涨跌幅 %',
    leader_symbol VARCHAR(16) DEFAULT NULL COMMENT '代表股代码（如 sh600036）',
    leader_name VARCHAR(64) DEFAULT NULL COMMENT '代表股名称',
    leader_pct_change DECIMAL(10, 4) DEFAULT NULL COMMENT '代表股涨跌幅 %',
    source VARCHAR(32) NOT NULL DEFAULT 'sina-moneyflow' COMMENT '数据源标识',
    captured_at DATETIME NOT NULL COMMENT '抓取归档时间',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (trade_date, sector_code),
    INDEX idx_smf_sector_date (sector_code, trade_date DESC),
    INDEX idx_smf_date_net (trade_date DESC, net_amount DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='A股48行业板块每日收盘主动资金流向历史账本（新浪口径）';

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


-- ============================================================================
-- V33: 个人实盘交易纪律计划 + 银证出入金/分红/已实现盈亏账本（ADR-044）
-- ============================================================================

CREATE TABLE IF NOT EXISTS user_portfolio_holding_plan (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL COMMENT '所属用户ID',
    raw_code VARCHAR(16) NOT NULL COMMENT '6位证券代码',
    name VARCHAR(120) DEFAULT NULL COMMENT '证券简称',
    thesis VARCHAR(300) DEFAULT NULL COMMENT '买入核心逻辑与退出条件',
    add_step_pct DECIMAL(6, 2) NOT NULL DEFAULT 8.00 COMMENT '分批补仓最小跌幅台阶（%）',
    min_add_interval_days INT NOT NULL DEFAULT 5 COMMENT '同一标的两次加仓最短冷静期（自然日）',
    max_weight_pct DECIMAL(5, 2) DEFAULT NULL COMMENT '单标的个性化上限仓位（%）',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_pf_plan_user_code (user_id, raw_code),
    INDEX idx_pf_plan_user_updated (user_id, updated_at DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='单标的实盘交易纪律与补仓冷静期计划';

CREATE TABLE IF NOT EXISTS user_portfolio_cashflow_ledger (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL COMMENT '所属用户ID',
    flow_date DATE NOT NULL COMMENT '发生日期（北京时间）',
    flow_type VARCHAR(20) NOT NULL COMMENT '类型：DEPOSIT / WITHDRAW / DIVIDEND / REALIZED_PNL',
    raw_code VARCHAR(16) DEFAULT NULL COMMENT '关联6位证券代码',
    name VARCHAR(120) DEFAULT NULL COMMENT '关联证券简称或摘要',
    amount DECIMAL(18, 2) NOT NULL COMMENT '金额（元）',
    note VARCHAR(255) DEFAULT NULL COMMENT '备注说明',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    INDEX idx_pf_cf_user_date (user_id, flow_date DESC, id DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='个人实盘银证出入金、分红与已实现盈亏账本';

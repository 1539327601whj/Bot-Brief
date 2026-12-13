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

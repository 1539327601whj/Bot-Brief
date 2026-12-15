package com.ai.daily.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 「每日成交量与真实资金流账本」表结构补建定义（与 {@code V26__market_flow_ledger.sql} 逐字段对齐）。
 */
public final class MarketFlowSchemaRepair {

    public static final String TABLE_MARKET_FLOW_DAILY = "market_flow_daily";
    public static final String TABLE_ETF_SHARE_FLOW_DAILY = "etf_share_flow_daily";
    public static final String TABLE_MARKET_SECTOR_FLOW_DAILY = "market_sector_flow_daily";

    static final Map<String, String> CREATE_SQL = new LinkedHashMap<>();

    static {
        CREATE_SQL.put(TABLE_MARKET_FLOW_DAILY, """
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
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='全市场每日成交量与真实资金流总账'
                """);

        CREATE_SQL.put(TABLE_ETF_SHARE_FLOW_DAILY, """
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
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='交易所官方ETF每日份额与净申赎估算账本'
                """);

        CREATE_SQL.put(TABLE_MARKET_SECTOR_FLOW_DAILY, """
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
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='行业与赛道每日成交额占比及拥挤度账本'
                """);
    }

    private MarketFlowSchemaRepair() {
    }

    public static List<String> allTables() {
        return List.copyOf(CREATE_SQL.keySet());
    }

    public static List<String> missingTables(Iterable<String> existingTables) {
        Set<String> present = SubscriptionSchemaRepair.normalizeNames(existingTables);
        List<String> missing = new ArrayList<>();
        for (String table : CREATE_SQL.keySet()) {
            if (!present.contains(table.toLowerCase(Locale.ROOT))) {
                missing.add(table);
            }
        }
        return missing;
    }

    public static String createSql(String table) {
        String sql = CREATE_SQL.get(table);
        if (sql == null) {
            throw new IllegalArgumentException("未知成交与资金流账本表: " + table);
        }
        return sql;
    }
}

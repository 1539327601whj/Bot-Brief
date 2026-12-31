package com.ai.daily.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 「美股隔夜复盘与 A 股开盘观察」四层逻辑解耦表结构自愈定义（ADR-043）。
 *
 * <ol>
 *   <li>{@code us_overnight_session}：按美东常规盘日期独立落库的美股行情与盘后延展快照（含国内假期）；</li>
 *   <li>{@code us_overnight_briefing}：按目标 A 股交易日冻结的多版本盘前判断、证据快照与 08:40 实际推送留痕；</li>
 *   <li>{@code us_overnight_etf_attribution}：判断 ↔ ETF 多对多主题解释映射；</li>
 *   <li>{@code us_overnight_etf_outcome}：物理唯一主键 {@code (target_a_trade_date, etf_code)} 的开盘/10:00/收盘客观结果事实表，杜绝重复统计。</li>
 * </ol>
 */
public final class UsOvernightSchemaRepair {

    public static final String TABLE_SESSION = "us_overnight_session";
    public static final String TABLE_BRIEFING = "us_overnight_briefing";
    public static final String TABLE_ATTRIBUTION = "us_overnight_etf_attribution";
    public static final String TABLE_OUTCOME = "us_overnight_etf_outcome";

    static final Map<String, String> CREATE_SQL = new LinkedHashMap<>();

    static {
        CREATE_SQL.put(TABLE_SESSION, """
                CREATE TABLE IF NOT EXISTS us_overnight_session (
                    us_trade_date DATE NOT NULL PRIMARY KEY COMMENT '美东常规盘交易日（YYYY-MM-DD）',
                    early_close TINYINT NOT NULL DEFAULT 0 COMMENT '是否美股提前收盘日（13:00 ET）',
                    benchmarks_json MEDIUMTEXT DEFAULT NULL COMMENT '标普500/纳指/道指/金龙/SOX 等大盘基准 JSON',
                    sectors_json MEDIUMTEXT DEFAULT NULL COMMENT '11 个 SPDR GICS 一级行业 ETF 报价与超额 JSON',
                    thematics_json MEDIUMTEXT DEFAULT NULL COMMENT '细分主题 ETF 报价与超额 JSON',
                    controls_json MEDIUMTEXT DEFAULT NULL COMMENT '龙头与同类对照标的（不参与行业排名）JSON',
                    after_hours_json MEDIUMTEXT DEFAULT NULL COMMENT '盘后延展行情独立快照（严格区分时段与时间戳）JSON',
                    source_status VARCHAR(255) DEFAULT NULL COMMENT '数据源采集健康与降级说明',
                    captured_at DATETIME NOT NULL COMMENT '采集时间（北京时间）',
                    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                    INDEX idx_us_session_captured (captured_at DESC)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='美股每晚常规盘与盘后独立行情快照'
                """);

        CREATE_SQL.put(TABLE_BRIEFING, """
                CREATE TABLE IF NOT EXISTS us_overnight_briefing (
                    briefing_id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY COMMENT '不可变冻结判断 ID',
                    target_a_trade_date DATE NOT NULL COMMENT '对应下一次 A 股开盘交易日（北京时间）',
                    version_no INT NOT NULL DEFAULT 1 COMMENT '版本号（08:15=v1，08:35突发追加=v2，保留原判不覆盖）',
                    stage VARCHAR(32) NOT NULL COMMENT 'PRE_OPEN_0815 / PRE_OPEN_AMEND_0835 / MANUAL_REFRESH',
                    latest_us_trade_date DATE DEFAULT NULL COMMENT '最近消费的美东常规盘日期（美股休市日可为空）',
                    source_us_dates_json VARCHAR(1000) DEFAULT NULL COMMENT '本次聚合消费的全部美东常规盘日期数组 JSON',
                    us_market_closed TINYINT NOT NULL DEFAULT 0 COMMENT '是否无新增美股常规盘（美国单边休市）',
                    us_closed_reason VARCHAR(160) DEFAULT NULL COMMENT '美股休市原因说明',
                    info_cutoff_at DATETIME NOT NULL COMMENT '本版信息截止时刻（北京时间，历史回看严守此边界）',
                    rule_version VARCHAR(32) NOT NULL DEFAULT 'v1.0' COMMENT '规则版本号',
                    headline_summary VARCHAR(600) DEFAULT NULL COMMENT '盘前一句话总览',
                    holiday_window_json MEDIUMTEXT DEFAULT NULL COMMENT 'A股长假多晚连乘累计与中途反转分析 JSON',
                    rankings_json MEDIUMTEXT DEFAULT NULL COMMENT '11行业/10主题正负榜与完整榜（含波动率影子试算）JSON',
                    after_hours_alerts_json MEDIUMTEXT DEFAULT NULL COMMENT '盘后显著异动与盘后财报独立警示条 JSON',
                    evidence_snapshot_json MEDIUMTEXT DEFAULT NULL COMMENT '当时可见新闻证据不可变冻结副本 JSON',
                    observations_json MEDIUMTEXT DEFAULT NULL COMMENT 'A股三档观察卡（机会/暂避/等待确认，含确认与失效条件）JSON',
                    summary_markdown MEDIUMTEXT DEFAULT NULL COMMENT 'DeepSeek 或纯规则复盘总结 Markdown',
                    ai_generated TINYINT NOT NULL DEFAULT 0 COMMENT '是否由 DeepSeek 生成归纳（每日最多 1 次）',
                    pushed_at DATETIME DEFAULT NULL COMMENT '08:40 合流外发或手动推送时间',
                    pushed_excerpt_text TEXT DEFAULT NULL COMMENT '实际外发给盘前简报的 3-5 行原样摘要留痕',
                    generated_at DATETIME NOT NULL COMMENT '生成时间（北京时间）',
                    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                    UNIQUE KEY uk_us_briefing_date_ver (target_a_trade_date, version_no),
                    INDEX idx_us_briefing_us_date (latest_us_trade_date DESC),
                    INDEX idx_us_briefing_gen (generated_at DESC)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='按目标A股交易日冻结的美股隔夜判断与推送留痕'
                """);

        CREATE_SQL.put(TABLE_ATTRIBUTION, """
                CREATE TABLE IF NOT EXISTS us_overnight_etf_attribution (
                    briefing_id BIGINT NOT NULL COMMENT '关联冻结判断 briefing_id',
                    target_a_trade_date DATE NOT NULL COMMENT '目标 A 股交易日',
                    etf_code CHAR(6) NOT NULL COMMENT '6位 A 股 ETF 代码',
                    etf_name VARCHAR(100) NOT NULL COMMENT 'ETF 简称',
                    theme_key VARCHAR(48) NOT NULL COMMENT '美股主题/行业键',
                    theme_name VARCHAR(80) NOT NULL COMMENT '美股主题/行业名称',
                    tier VARCHAR(24) NOT NULL COMMENT 'OPPORTUNITY / AVOID / WAIT_CONFIRM',
                    direction VARCHAR(16) NOT NULL COMMENT 'BULLISH / BEARISH / NEUTRAL',
                    coupling_strength VARCHAR(16) NOT NULL COMMENT 'STRONG / MEDIUM / WEAK',
                    purity_note VARCHAR(300) DEFAULT NULL COMMENT '敞口与纯度提醒',
                    reason_summary VARCHAR(500) DEFAULT NULL COMMENT '传导机制与盘前依据',
                    evidence_ids_json VARCHAR(500) DEFAULT NULL COMMENT '引用证据编号数组 JSON',
                    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    PRIMARY KEY (briefing_id, etf_code, theme_key),
                    INDEX idx_us_attr_date_etf (target_a_trade_date, etf_code),
                    INDEX idx_us_attr_theme (theme_key, target_a_trade_date DESC)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='美股隔夜主题与A股ETF多对多解释归因表'
                """);

        CREATE_SQL.put(TABLE_OUTCOME, """
                CREATE TABLE IF NOT EXISTS us_overnight_etf_outcome (
                    target_a_trade_date DATE NOT NULL COMMENT 'A 股交易日',
                    etf_code CHAR(6) NOT NULL COMMENT '6位 A 股 ETF 代码',
                    etf_name VARCHAR(100) NOT NULL COMMENT 'ETF 简称',
                    is_benchmark TINYINT NOT NULL DEFAULT 0 COMMENT '是否对照基准宽基（510300/159915）',
                    briefing_id BIGINT DEFAULT NULL COMMENT '最近关联冻结判断 ID（无信号日可空）',
                    dedup_bucket VARCHAR(24) NOT NULL DEFAULT 'NO_SIGNAL' COMMENT '去重后分档：OPPORTUNITY / AVOID / WAIT_CONFIRM / CONFLICT_WAIT / NO_SIGNAL',
                    dedup_direction VARCHAR(16) NOT NULL DEFAULT 'NEUTRAL' COMMENT '去重后方向：BULLISH / BEARISH / CONFLICT / NEUTRAL',
                    theme_count INT NOT NULL DEFAULT 0 COMMENT '当日命中美股主题数',
                    prev_close DECIMAL(12, 4) DEFAULT NULL COMMENT '上一交易日收盘价',
                    open_price DECIMAL(12, 4) DEFAULT NULL COMMENT '当日真实开盘价（竞价无成交留空）',
                    open_source VARCHAR(32) DEFAULT NULL COMMENT 'AUCTION_0926 / FIRST_TRADE_PATCH / DAILY_OPEN',
                    open_captured_at DATETIME DEFAULT NULL COMMENT '开盘价采集时刻',
                    open_gap_pct DECIMAL(10, 4) DEFAULT NULL COMMENT '开盘相对昨收 %',
                    open_premium_pct DECIMAL(10, 4) DEFAULT NULL COMMENT '开盘时场内相对 IOPV 溢价率 %',
                    price_1000 DECIMAL(12, 4) DEFAULT NULL COMMENT '约 10:00 价格',
                    price_1000_time VARCHAR(32) DEFAULT NULL COMMENT '实际报价时间（精确到秒或 10:00 分时点）',
                    price_1000_source VARCHAR(32) DEFAULT NULL COMMENT 'BATCH_1000 / MINUTE_1000_PATCH',
                    ret_1000_vs_open_pct DECIMAL(10, 4) DEFAULT NULL COMMENT '约 10:00 相对开盘收益 %',
                    turnover_1000_yuan DECIMAL(18, 2) DEFAULT NULL COMMENT '截至约 10:00 累计成交额（元）',
                    close_price DECIMAL(12, 4) DEFAULT NULL COMMENT '当日正式收盘价（严格校验 bar.date==当日）',
                    close_status VARCHAR(24) NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING / SETTLED',
                    close_settled_at DATETIME DEFAULT NULL COMMENT '收盘正式结算时间',
                    intraday_ret_pct DECIMAL(10, 4) DEFAULT NULL COMMENT '开盘至收盘日内收益 %（收/开-1）',
                    full_day_ret_pct DECIMAL(10, 4) DEFAULT NULL COMMENT '当日全天涨跌幅 %（收/昨收-1）',
                    latest_price DECIMAL(12, 4) DEFAULT NULL COMMENT '最近一次核验价格（盘中快照或收盘价）',
                    latest_time VARCHAR(32) DEFAULT NULL COMMENT '最近一次核验时刻',
                    latest_is_intraday TINYINT NOT NULL DEFAULT 0 COMMENT '最新价是否为盘中快照（尚未收盘）',
                    validation_status VARCHAR(32) DEFAULT NULL COMMENT 'PRE_OPEN / CONTINUING / STILL_WEAK / REVERSED_UP / INVALIDATED / PENDING',
                    validation_note VARCHAR(300) DEFAULT NULL COMMENT '验证结论或失效原因说明',
                    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                    PRIMARY KEY (target_a_trade_date, etf_code),
                    INDEX idx_us_outcome_bucket (dedup_bucket, target_a_trade_date DESC),
                    INDEX idx_us_outcome_pending (close_status, target_a_trade_date DESC)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='美股隔夜映射到A股ETF的唯一客观行情验证事实表'
                """);
    }

    private UsOvernightSchemaRepair() {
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
            throw new IllegalArgumentException("未知美股隔夜复盘表: " + table);
        }
        return sql;
    }
}

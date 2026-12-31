package com.ai.daily.config;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 启动时自动幂等检查并补建 {@code market_pulse_signal_journal} 表。
 */
@Slf4j
@Component
@Order(-6)
@RequiredArgsConstructor
public class MarketPulseSchemaRepairRunner implements ApplicationRunner {

    private final JdbcTemplate jdbcTemplate;

    @Override
    public void run(ApplicationArguments args) {
        List<String> existing = jdbcTemplate.queryForList(
                "SELECT TABLE_NAME FROM information_schema.TABLES "
                        + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME IN ('market_pulse_signal_journal')",
                String.class);
        List<String> missing = MarketPulseSchemaRepair.missingTables(existing);
        for (String table : missing) {
            log.warn("补建 ETF 消息面历史回测账本表: {}", table);
            jdbcTemplate.execute(MarketPulseSchemaRepair.createSql(table));
        }

        // 若表已存在，幂等补齐 V34 新增多周期/超额/估值区间/板块列
        List<String> cols = jdbcTemplate.queryForList(
                "SELECT COLUMN_NAME FROM information_schema.COLUMNS "
                        + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'market_pulse_signal_journal'",
                String.class);
        List<String> missingCols = MarketPulseSchemaRepair.missingColumns(cols);
        for (String col : missingCols) {
            log.warn("补建 market_pulse_signal_journal 增量列: {}", col);
            jdbcTemplate.execute(MarketPulseSchemaRepair.addColumnSql(col));
        }
        if (!missing.isEmpty() || !missingCols.isEmpty()) {
            log.info("ETF 消息面历史回测账本表结构已补齐 tables={} cols={}", missing, missingCols);
        }
    }
}

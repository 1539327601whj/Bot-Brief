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
        if (!missing.isEmpty()) {
            log.info("ETF 消息面历史回测账本表已补齐 {}", missing);
        }
    }
}

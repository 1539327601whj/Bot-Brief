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
 * 启动时自动幂等检查并补建「美股隔夜复盘与 A 股开盘观察」四张核心表（ADR-043）。
 */
@Slf4j
@Component
@Order(-3)
@RequiredArgsConstructor
public class UsOvernightSchemaRepairRunner implements ApplicationRunner {

    private final JdbcTemplate jdbcTemplate;

    @Override
    public void run(ApplicationArguments args) {
        try {
            List<String> existing = jdbcTemplate.queryForList(
                    "SELECT TABLE_NAME FROM information_schema.TABLES "
                            + "WHERE TABLE_SCHEMA = DATABASE() "
                            + "AND TABLE_NAME IN ('us_overnight_session','us_overnight_briefing',"
                            + "'us_overnight_etf_attribution','us_overnight_etf_outcome')",
                    String.class);
            List<String> missing = UsOvernightSchemaRepair.missingTables(existing);
            for (String table : missing) {
                log.warn("补建美股隔夜复盘表: {}", table);
                jdbcTemplate.execute(UsOvernightSchemaRepair.createSql(table));
            }
            if (!missing.isEmpty()) {
                log.info("美股隔夜复盘表已补齐 {}", missing);
            }
        } catch (Exception e) {
            log.warn("美股隔夜复盘表自愈检查异常（不阻断启动）: {}", e.getMessage());
        }
    }
}

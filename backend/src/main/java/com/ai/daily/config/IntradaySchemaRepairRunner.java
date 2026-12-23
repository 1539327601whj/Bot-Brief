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
 * 启动时自动幂等检查并补建 {@code intraday_etf_briefing} 表。
 */
@Slf4j
@Component
@Order(-3)
@RequiredArgsConstructor
public class IntradaySchemaRepairRunner implements ApplicationRunner {

    private final JdbcTemplate jdbcTemplate;

    @Override
    public void run(ApplicationArguments args) {
        try {
            List<String> existing = jdbcTemplate.queryForList(
                    "SELECT TABLE_NAME FROM information_schema.TABLES "
                            + "WHERE TABLE_SCHEMA = DATABASE() "
                            + "AND TABLE_NAME IN ('intraday_etf_briefing')",
                    String.class);
            List<String> missing = IntradaySchemaRepair.missingTables(existing);
            for (String table : missing) {
                log.warn("补建盘中实时作战简报表: {}", table);
                jdbcTemplate.execute(IntradaySchemaRepair.createSql(table));
            }
            if (!missing.isEmpty()) {
                log.info("盘中实时作战简报表已补齐 {}", missing);
            }
        } catch (Exception e) {
            log.warn("盘中实时作战简报表自愈检查异常（不阻断启动）: {}", e.getMessage());
        }
    }
}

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
 * 启动时自动幂等检查并补建 {@code global_benchmark_daily} 表。
 */
@Slf4j
@Component
@Order(-4)
@RequiredArgsConstructor
public class GlobalBenchmarkSchemaRepairRunner implements ApplicationRunner {

    private final JdbcTemplate jdbcTemplate;

    @Override
    public void run(ApplicationArguments args) {
        try {
            List<String> existing = jdbcTemplate.queryForList(
                    "SELECT TABLE_NAME FROM information_schema.TABLES "
                            + "WHERE TABLE_SCHEMA = DATABASE() "
                            + "AND TABLE_NAME IN ('global_benchmark_daily')",
                    String.class);
            List<String> missing = GlobalBenchmarkSchemaRepair.missingTables(existing);
            for (String table : missing) {
                log.warn("补建全球跨市场日K表: {}", table);
                jdbcTemplate.execute(GlobalBenchmarkSchemaRepair.createSql(table));
            }
            if (!missing.isEmpty()) {
                log.info("全球跨市场日K表已补齐 {}", missing);
            }
        } catch (Exception e) {
            log.warn("全球跨市场日K表自愈检查异常（不阻断启动）: {}", e.getMessage());
        }
    }
}

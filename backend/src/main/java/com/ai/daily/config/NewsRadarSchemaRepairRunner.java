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
 * 启动时自动幂等检查并补建「实时资讯雷达」数据表 {@code market_news_item}。
 */
@Slf4j
@Component
@Order(-4)
@RequiredArgsConstructor
public class NewsRadarSchemaRepairRunner implements ApplicationRunner {

    private final JdbcTemplate jdbcTemplate;

    @Override
    public void run(ApplicationArguments args) {
        List<String> existing = jdbcTemplate.queryForList(
                "SELECT TABLE_NAME FROM information_schema.TABLES "
                        + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME IN ('market_news_item')",
                String.class);
        List<String> missing = NewsRadarSchemaRepair.missingTables(existing);
        for (String table : missing) {
            log.warn("补建实时资讯雷达表: {}", table);
            jdbcTemplate.execute(NewsRadarSchemaRepair.createSql(table));
        }
        if (!missing.isEmpty()) {
            log.info("实时资讯雷达表已补齐 {}", missing);
        }
    }
}

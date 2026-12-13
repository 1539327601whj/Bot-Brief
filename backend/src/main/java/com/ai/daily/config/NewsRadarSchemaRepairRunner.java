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
 * 启动时自动幂等检查并补建「实时资讯雷达」数据表 {@code market_news_item}、{@code macro_calendar_event} 及增量列。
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
                        + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME IN ('market_news_item', 'macro_calendar_event')",
                String.class);
        List<String> missing = NewsRadarSchemaRepair.missingTables(existing);
        for (String table : missing) {
            log.warn("补建实时资讯雷达表: {}", table);
            jdbcTemplate.execute(NewsRadarSchemaRepair.createSql(table));
        }

        // 若表已存在，幂等补齐 V21 新增列
        List<String> cols = jdbcTemplate.queryForList(
                "SELECT COLUMN_NAME FROM information_schema.COLUMNS "
                        + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'market_news_item'",
                String.class);
        List<String> missingCols = NewsRadarSchemaRepair.missingColumns(cols);
        for (String col : missingCols) {
            log.warn("补建 market_news_item 增量列: {}", col);
            jdbcTemplate.execute(NewsRadarSchemaRepair.addColumnSql(col));
        }
        if (!missing.isEmpty() || !missingCols.isEmpty()) {
            log.info("实时资讯雷达表结构已补齐 tables={} cols={}", missing, missingCols);
        }
    }
}

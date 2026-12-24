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
 * 启动时自动幂等检查并补建 {@code market_watch_push_settings} 表。
 */
@Slf4j
@Component
@Order(-2)
@RequiredArgsConstructor
public class MarketWatchPushSettingsSchemaRepairRunner implements ApplicationRunner {

    private final JdbcTemplate jdbcTemplate;

    @Override
    public void run(ApplicationArguments args) {
        try {
            List<String> existing = jdbcTemplate.queryForList(
                    "SELECT TABLE_NAME FROM information_schema.TABLES "
                            + "WHERE TABLE_SCHEMA = DATABASE() "
                            + "AND TABLE_NAME IN ('market_watch_push_settings')",
                    String.class
            );
            List<String> missing = MarketWatchPushSettingsSchemaRepair.missingTables(existing);
            for (String table : missing) {
                log.warn("检测到缺失表 {}，正在自动补建...", table);
                jdbcTemplate.execute(MarketWatchPushSettingsSchemaRepair.createSql(table));
                log.info("已自动补建表 {}", table);
            }
        } catch (Exception e) {
            log.warn("市场观察推送开关表结构自检失败（不影响主服务启动）：{}", e.getMessage());
        }
    }
}

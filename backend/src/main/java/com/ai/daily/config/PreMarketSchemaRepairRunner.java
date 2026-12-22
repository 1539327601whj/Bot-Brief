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
 * 启动时自动幂等检查并补建「盘前 ETF 作战简报」与「事后验证账本」两张表。
 */
@Slf4j
@Component
@Order(-4)
@RequiredArgsConstructor
public class PreMarketSchemaRepairRunner implements ApplicationRunner {

    private final JdbcTemplate jdbcTemplate;

    @Override
    public void run(ApplicationArguments args) {
        try {
            List<String> existing = jdbcTemplate.queryForList(
                    "SELECT TABLE_NAME FROM information_schema.TABLES "
                            + "WHERE TABLE_SCHEMA = DATABASE() "
                            + "AND TABLE_NAME IN ('pre_market_etf_briefing','pre_market_etf_pick_track')",
                    String.class);
            List<String> missing = PreMarketSchemaRepair.missingTables(existing);
            for (String table : missing) {
                log.warn("补建盘前 ETF 简报表: {}", table);
                jdbcTemplate.execute(PreMarketSchemaRepair.createSql(table));
            }
            if (!missing.isEmpty()) {
                log.info("盘前 ETF 简报表已补齐 {}", missing);
            }
        } catch (Exception e) {
            log.warn("盘前 ETF 简报表自愈检查异常（不阻断启动）: {}", e.getMessage());
        }
    }
}

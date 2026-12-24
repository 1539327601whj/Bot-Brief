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
 * 启动时自动幂等检查并补建 {@code market_sector_moneyflow_daily} 表。
 */
@Slf4j
@Component
@Order(-2)
@RequiredArgsConstructor
public class SectorMoneyFlowSchemaRepairRunner implements ApplicationRunner {

    private final JdbcTemplate jdbcTemplate;

    @Override
    public void run(ApplicationArguments args) {
        try {
            List<String> existing = jdbcTemplate.queryForList(
                    "SELECT TABLE_NAME FROM information_schema.TABLES "
                            + "WHERE TABLE_SCHEMA = DATABASE() "
                            + "AND TABLE_NAME IN ('market_sector_moneyflow_daily')",
                    String.class);
            List<String> missing = SectorMoneyFlowSchemaRepair.missingTables(existing);
            for (String table : missing) {
                log.warn("补建行业板块每日资金流向历史表: {}", table);
                jdbcTemplate.execute(SectorMoneyFlowSchemaRepair.createSql(table));
            }
            if (!missing.isEmpty()) {
                log.info("行业板块每日资金流向历史表已补齐 {}", missing);
            }
        } catch (Exception e) {
            log.warn("行业板块每日资金流向历史表自愈检查异常（不阻断启动）: {}", e.getMessage());
        }
    }
}

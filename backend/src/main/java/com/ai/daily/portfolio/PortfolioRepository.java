package com.ai.daily.portfolio;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * 个人实盘持仓三张表的持久化仓储（{@code user_portfolio_account} / {@code user_portfolio_holding} / {@code user_portfolio_sync_log}）。
 */
@Repository
@RequiredArgsConstructor
public class PortfolioRepository {

    private final JdbcTemplate jdbcTemplate;

    public record AccountRow(
            Long id,
            Long userId,
            String brokerName,
            BigDecimal cashBalance,
            String targetAllocationsJson,
            BigDecimal maxSingleWeightPct,
            BigDecimal maxGroupWeightPct,
            BigDecimal premiumWarnPct,
            BigDecimal stopLossWarnPct,
            BigDecimal takeProfitWarnPct,
            boolean pushEnabled,
            String pushChannelIdsJson,
            String syncSource,
            LocalDateTime lastSyncAt,
            LocalDate lastHealthPushDate,
            boolean quietHoursEnabled,
            int quietStartHour,
            int quietEndHour
    ) {
        public AccountRow(
                Long id, Long userId, String brokerName, BigDecimal cashBalance,
                String targetAllocationsJson, BigDecimal maxSingleWeightPct, BigDecimal maxGroupWeightPct,
                BigDecimal premiumWarnPct, BigDecimal stopLossWarnPct, BigDecimal takeProfitWarnPct,
                boolean pushEnabled, String pushChannelIdsJson, String syncSource,
                LocalDateTime lastSyncAt, LocalDate lastHealthPushDate) {
            this(id, userId, brokerName, cashBalance, targetAllocationsJson, maxSingleWeightPct,
                    maxGroupWeightPct, premiumWarnPct, stopLossWarnPct, takeProfitWarnPct,
                    pushEnabled, pushChannelIdsJson, syncSource, lastSyncAt, lastHealthPushDate,
                    true, 22, 7);
        }
    }

    public record HoldingRow(
            Long id,
            Long userId,
            String instrumentCode,
            String rawCode,
            String assetType,
            String market,
            String name,
            String assetGroup,
            long shares,
            Long availableShares,
            BigDecimal avgCost,
            BigDecimal totalCost,
            BigDecimal brokerMarketValue,
            String source,
            String note,
            LocalDateTime syncedAt
    ) {}

    public record SyncLogRow(
            Long id,
            Long userId,
            String syncSource,
            String syncMode,
            int holdingsCount,
            BigDecimal totalCost,
            BigDecimal totalMarketValue,
            String summary,
            LocalDateTime createdAt
    ) {}

    // ------------------------------------------------------------------
    // 账户配置
    // ------------------------------------------------------------------

    private static final String SELECT_ACCOUNT_COLS =
            "id, user_id, broker_name, cash_balance, target_allocations_json, "
                    + "max_single_weight_pct, max_group_weight_pct, premium_warn_pct, "
                    + "stop_loss_warn_pct, take_profit_warn_pct, push_enabled, push_channel_ids_json, "
                    + "sync_source, last_sync_at, last_health_push_date, "
                    + "quiet_hours_enabled, quiet_start_hour, quiet_end_hour ";

    public Optional<AccountRow> findAccount(Long userId) {
        List<AccountRow> rows = jdbcTemplate.query(
                "SELECT " + SELECT_ACCOUNT_COLS + "FROM user_portfolio_account WHERE user_id = ?",
                (rs, rowNum) -> mapAccount(rs), userId);
        return rows.stream().findFirst();
    }

    public List<AccountRow> findPushEnabledAccounts() {
        return jdbcTemplate.query(
                "SELECT " + SELECT_ACCOUNT_COLS + "FROM user_portfolio_account WHERE push_enabled = 1",
                (rs, rowNum) -> mapAccount(rs));
    }

    public List<Long> findUserIdsWithHoldings() {
        return jdbcTemplate.queryForList(
                "SELECT DISTINCT user_id FROM user_portfolio_holding WHERE shares > 0",
                Long.class);
    }

    /** 查询全站所有活跃实盘持仓的原始代码与名称（供新闻雷达 AI 精标优先级队列提权）。 */
    public java.util.Map<String, String> findAllActiveHoldingCodeToName() {
        try {
            java.util.Map<String, String> out = new java.util.LinkedHashMap<>();
            jdbcTemplate.query(
                    "SELECT raw_code, name FROM user_portfolio_holding WHERE shares > 0 AND raw_code IS NOT NULL AND raw_code <> ''",
                    rs -> {
                        String code = rs.getString("raw_code");
                        String name = rs.getString("name");
                        if (code != null && !code.isBlank()) {
                            out.putIfAbsent(code.trim(), name == null ? code.trim() : name.trim());
                        }
                    });
            return out;
        } catch (RuntimeException ignored) {
            return java.util.Map.of();
        }
    }

    public void upsertAccount(AccountRow row) {
        jdbcTemplate.update("""
                INSERT INTO user_portfolio_account
                    (user_id, broker_name, cash_balance, target_allocations_json,
                     max_single_weight_pct, max_group_weight_pct, premium_warn_pct,
                     stop_loss_warn_pct, take_profit_warn_pct, push_enabled, push_channel_ids_json,
                     sync_source, last_sync_at, last_health_push_date,
                     quiet_hours_enabled, quiet_start_hour, quiet_end_hour)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                ON DUPLICATE KEY UPDATE
                    broker_name = VALUES(broker_name),
                    cash_balance = VALUES(cash_balance),
                    target_allocations_json = VALUES(target_allocations_json),
                    max_single_weight_pct = VALUES(max_single_weight_pct),
                    max_group_weight_pct = VALUES(max_group_weight_pct),
                    premium_warn_pct = VALUES(premium_warn_pct),
                    stop_loss_warn_pct = VALUES(stop_loss_warn_pct),
                    take_profit_warn_pct = VALUES(take_profit_warn_pct),
                    push_enabled = VALUES(push_enabled),
                    push_channel_ids_json = VALUES(push_channel_ids_json),
                    sync_source = VALUES(sync_source),
                    last_sync_at = COALESCE(VALUES(last_sync_at), last_sync_at),
                    last_health_push_date = COALESCE(VALUES(last_health_push_date), last_health_push_date),
                    quiet_hours_enabled = VALUES(quiet_hours_enabled),
                    quiet_start_hour = VALUES(quiet_start_hour),
                    quiet_end_hour = VALUES(quiet_end_hour)
                """,
                row.userId(), row.brokerName(), row.cashBalance(), row.targetAllocationsJson(),
                row.maxSingleWeightPct(), row.maxGroupWeightPct(), row.premiumWarnPct(),
                row.stopLossWarnPct(), row.takeProfitWarnPct(), row.pushEnabled() ? 1 : 0,
                row.pushChannelIdsJson(), row.syncSource(),
                row.lastSyncAt() == null ? null : Timestamp.valueOf(row.lastSyncAt()),
                row.lastHealthPushDate() == null ? null : Date.valueOf(row.lastHealthPushDate()),
                row.quietHoursEnabled() ? 1 : 0,
                Math.max(0, Math.min(23, row.quietStartHour())),
                Math.max(0, Math.min(23, row.quietEndHour())));
    }

    public void markHealthPushed(Long userId, LocalDate date) {
        jdbcTemplate.update(
                "UPDATE user_portfolio_account SET last_health_push_date = ? WHERE user_id = ?",
                Date.valueOf(date), userId);
    }

    // ------------------------------------------------------------------
    // 持仓明细
    // ------------------------------------------------------------------

    public List<HoldingRow> listHoldings(Long userId) {
        return jdbcTemplate.query(
                "SELECT id, user_id, instrument_code, raw_code, asset_type, market, name, asset_group, "
                        + "shares, available_shares, avg_cost, total_cost, broker_market_value, "
                        + "source, note, synced_at "
                        + "FROM user_portfolio_holding WHERE user_id = ? "
                        + "ORDER BY total_cost DESC, raw_code ASC",
                (rs, rowNum) -> mapHolding(rs), userId);
    }

    public void upsertHolding(HoldingRow row) {
        jdbcTemplate.update("""
                INSERT INTO user_portfolio_holding
                    (user_id, instrument_code, raw_code, asset_type, market, name, asset_group,
                     shares, available_shares, avg_cost, total_cost, broker_market_value,
                     source, note, synced_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                ON DUPLICATE KEY UPDATE
                    raw_code = VALUES(raw_code),
                    asset_type = VALUES(asset_type),
                    market = COALESCE(VALUES(market), market),
                    name = VALUES(name),
                    asset_group = VALUES(asset_group),
                    shares = VALUES(shares),
                    available_shares = VALUES(available_shares),
                    avg_cost = VALUES(avg_cost),
                    total_cost = VALUES(total_cost),
                    broker_market_value = VALUES(broker_market_value),
                    source = VALUES(source),
                    note = VALUES(note),
                    synced_at = VALUES(synced_at)
                """,
                row.userId(), row.instrumentCode(), row.rawCode(), row.assetType(), row.market(),
                row.name(), row.assetGroup(), row.shares(), row.availableShares(), row.avgCost(),
                row.totalCost(), row.brokerMarketValue(), row.source(), row.note(),
                Timestamp.valueOf(row.syncedAt()));
    }

    public int deleteHoldingByRawCode(Long userId, String rawCode) {
        return jdbcTemplate.update(
                "DELETE FROM user_portfolio_holding WHERE user_id = ? AND raw_code = ?",
                userId, rawCode);
    }

    public int updateHoldingAssetGroup(Long userId, String instrumentCode, String assetGroup) {
        return jdbcTemplate.update(
                "UPDATE user_portfolio_holding SET asset_group = ? WHERE user_id = ? AND instrument_code = ?",
                assetGroup, userId, instrumentCode);
    }

    public void deleteAllHoldings(Long userId) {
        jdbcTemplate.update("DELETE FROM user_portfolio_holding WHERE user_id = ?", userId);
    }

    // ------------------------------------------------------------------
    // 同步日志
    // ------------------------------------------------------------------

    public Long insertSyncLog(SyncLogRow row) {
        jdbcTemplate.update(
                "INSERT INTO user_portfolio_sync_log "
                        + "(user_id, sync_source, sync_mode, holdings_count, total_cost, total_market_value, summary, created_at) "
                        + "VALUES (?,?,?,?,?,?,?,?)",
                row.userId(), row.syncSource(), row.syncMode(), row.holdingsCount(),
                row.totalCost(), row.totalMarketValue(), row.summary(),
                Timestamp.valueOf(row.createdAt()));
        return jdbcTemplate.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
    }

    public List<SyncLogRow> listRecentSyncLogs(Long userId, int limit) {
        int safe = Math.max(1, Math.min(limit, 50));
        return jdbcTemplate.query(
                "SELECT id, user_id, sync_source, sync_mode, holdings_count, total_cost, "
                        + "total_market_value, summary, created_at "
                        + "FROM user_portfolio_sync_log WHERE user_id = ? "
                        + "ORDER BY created_at DESC, id DESC LIMIT " + safe,
                (rs, rowNum) -> mapSyncLog(rs), userId);
    }

    // ------------------------------------------------------------------
    // 本地名称字典（供手机同花顺截图文字按简称反查 6 位代码）
    // ------------------------------------------------------------------

    public List<TonghuashunHoldingsParser.DictEntry> loadWarehouseInstrumentsForLookup() {
        try {
            return jdbcTemplate.query(
                    "SELECT raw_code, name, asset_type, market FROM md_instrument "
                            + "WHERE asset_type IN ('STOCK','ETF') AND name IS NOT NULL AND name <> ''",
                    (rs, rowNum) -> new TonghuashunHoldingsParser.DictEntry(
                            rs.getString("raw_code"),
                            rs.getString("name"),
                            rs.getString("asset_type"),
                            rs.getString("market")));
        } catch (RuntimeException ignored) {
            return List.of();
        }
    }

    // ------------------------------------------------------------------
    // 行映射
    // ------------------------------------------------------------------

    private static AccountRow mapAccount(ResultSet rs) throws SQLException {
        Timestamp lastSync = rs.getTimestamp("last_sync_at");
        Date lastPush = rs.getDate("last_health_push_date");
        return new AccountRow(
                rs.getLong("id"),
                rs.getLong("user_id"),
                rs.getString("broker_name"),
                rs.getBigDecimal("cash_balance"),
                rs.getString("target_allocations_json"),
                rs.getBigDecimal("max_single_weight_pct"),
                rs.getBigDecimal("max_group_weight_pct"),
                rs.getBigDecimal("premium_warn_pct"),
                rs.getBigDecimal("stop_loss_warn_pct"),
                rs.getBigDecimal("take_profit_warn_pct"),
                rs.getInt("push_enabled") == 1,
                rs.getString("push_channel_ids_json"),
                rs.getString("sync_source"),
                lastSync == null ? null : lastSync.toLocalDateTime(),
                lastPush == null ? null : lastPush.toLocalDate(),
                rs.getInt("quiet_hours_enabled") == 1,
                rs.getInt("quiet_start_hour"),
                rs.getInt("quiet_end_hour"));
    }

    private static HoldingRow mapHolding(ResultSet rs) throws SQLException {
        long avail = rs.getLong("available_shares");
        Long availObj = rs.wasNull() ? null : avail;
        Timestamp synced = rs.getTimestamp("synced_at");
        return new HoldingRow(
                rs.getLong("id"),
                rs.getLong("user_id"),
                rs.getString("instrument_code"),
                rs.getString("raw_code"),
                rs.getString("asset_type"),
                rs.getString("market"),
                rs.getString("name"),
                rs.getString("asset_group"),
                rs.getLong("shares"),
                availObj,
                rs.getBigDecimal("avg_cost"),
                rs.getBigDecimal("total_cost"),
                rs.getBigDecimal("broker_market_value"),
                rs.getString("source"),
                rs.getString("note"),
                synced == null ? LocalDateTime.now() : synced.toLocalDateTime());
    }

    private static SyncLogRow mapSyncLog(ResultSet rs) throws SQLException {
        Timestamp created = rs.getTimestamp("created_at");
        return new SyncLogRow(
                rs.getLong("id"),
                rs.getLong("user_id"),
                rs.getString("sync_source"),
                rs.getString("sync_mode"),
                rs.getInt("holdings_count"),
                rs.getBigDecimal("total_cost"),
                rs.getBigDecimal("total_market_value"),
                rs.getString("summary"),
                created == null ? LocalDateTime.now() : created.toLocalDateTime());
    }
}

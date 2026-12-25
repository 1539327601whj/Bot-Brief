package com.ai.daily.premarket;

import com.ai.daily.premarket.PreMarketEtfDTO.PickTrackItem;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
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
 * 盘前 ETF 作战简报与事后 T+0/T+3/T+5 验证账本持久层。
 */
@Slf4j
@Repository
@RequiredArgsConstructor
public class PreMarketEtfRepository {

    private final JdbcTemplate jdbcTemplate;

    public record BriefingRow(
            LocalDate tradeDate,
            LocalDateTime windowStart,
            LocalDateTime windowEnd,
            String marketSummary,
            String overnightSnapshotJson,
            String headlineEventsJson,
            String etfDecisionsJson,
            String summaryMarkdown,
            boolean aiGenerated,
            boolean auctionChecked,
            LocalDateTime auctionCheckedAt,
            boolean pushed,
            LocalDateTime generatedAt
    ) {
    }

    public record TrackRow(
            LocalDate tradeDate,
            String etfCode,
            String etfName,
            String horizon,
            String actionStance,
            String signal,
            BigDecimal prevClose,
            BigDecimal auctionOpenPrice,
            BigDecimal auctionGapPct,
            BigDecimal auctionPremiumPct,
            String auctionVerdict,
            BigDecimal t0CloseReturnPct,
            BigDecimal t0IntradayReturnPct,
            BigDecimal t3ReturnPct,
            BigDecimal t5ReturnPct,
            LocalDateTime settledAt
    ) {
    }

    // =========================================================================
    // 1. pre_market_etf_briefing
    // =========================================================================

    public Optional<BriefingRow> findByDate(LocalDate tradeDate) {
        List<BriefingRow> rows = jdbcTemplate.query(
                "SELECT trade_date, window_start, window_end, market_summary, overnight_snapshot_json, "
                        + "headline_events_json, etf_decisions_json, summary_markdown, ai_generated, "
                        + "auction_checked, auction_checked_at, pushed, generated_at "
                        + "FROM pre_market_etf_briefing WHERE trade_date = ?",
                (rs, i) -> mapBriefing(rs), Date.valueOf(tradeDate));
        return rows.stream().findFirst();
    }

    public Optional<BriefingRow> findLatest() {
        List<BriefingRow> rows = jdbcTemplate.query(
                "SELECT trade_date, window_start, window_end, market_summary, overnight_snapshot_json, "
                        + "headline_events_json, etf_decisions_json, summary_markdown, ai_generated, "
                        + "auction_checked, auction_checked_at, pushed, generated_at "
                        + "FROM pre_market_etf_briefing ORDER BY trade_date DESC LIMIT 1",
                (rs, i) -> mapBriefing(rs));
        return rows.stream().findFirst();
    }

    public List<BriefingRow> listRecent(int limit) {
        int safe = Math.max(1, Math.min(limit, 500));
        return jdbcTemplate.query(
                "SELECT trade_date, window_start, window_end, market_summary, NULL AS overnight_snapshot_json, "
                        + "NULL AS headline_events_json, etf_decisions_json, NULL AS summary_markdown, "
                        + "ai_generated, auction_checked, auction_checked_at, pushed, generated_at "
                        + "FROM pre_market_etf_briefing ORDER BY trade_date DESC LIMIT ?",
                (rs, i) -> mapBriefing(rs), safe);
    }

    public void upsertBriefing(BriefingRow row) {
        jdbcTemplate.update("""
                INSERT INTO pre_market_etf_briefing
                    (trade_date, window_start, window_end, market_summary, overnight_snapshot_json,
                     headline_events_json, etf_decisions_json, summary_markdown, ai_generated,
                     auction_checked, auction_checked_at, pushed, generated_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)
                ON DUPLICATE KEY UPDATE
                    window_start = VALUES(window_start),
                    window_end = VALUES(window_end),
                    market_summary = VALUES(market_summary),
                    overnight_snapshot_json = VALUES(overnight_snapshot_json),
                    headline_events_json = VALUES(headline_events_json),
                    etf_decisions_json = VALUES(etf_decisions_json),
                    summary_markdown = VALUES(summary_markdown),
                    ai_generated = VALUES(ai_generated),
                    auction_checked = GREATEST(auction_checked, VALUES(auction_checked)),
                    auction_checked_at = COALESCE(VALUES(auction_checked_at), auction_checked_at),
                    pushed = GREATEST(pushed, VALUES(pushed)),
                    generated_at = VALUES(generated_at)
                """,
                Date.valueOf(row.tradeDate()),
                Timestamp.valueOf(row.windowStart()),
                Timestamp.valueOf(row.windowEnd()),
                row.marketSummary(),
                row.overnightSnapshotJson(),
                row.headlineEventsJson(),
                row.etfDecisionsJson(),
                row.summaryMarkdown(),
                row.aiGenerated() ? 1 : 0,
                row.auctionChecked() ? 1 : 0,
                row.auctionCheckedAt() == null ? null : Timestamp.valueOf(row.auctionCheckedAt()),
                row.pushed() ? 1 : 0,
                Timestamp.valueOf(row.generatedAt()));
    }

    public void updateAuctionDecisions(LocalDate tradeDate, String etfDecisionsJson, LocalDateTime checkedAt) {
        jdbcTemplate.update("""
                UPDATE pre_market_etf_briefing
                   SET etf_decisions_json = ?,
                       auction_checked = 1,
                       auction_checked_at = ?
                 WHERE trade_date = ?
                """,
                etfDecisionsJson,
                Timestamp.valueOf(checkedAt),
                Date.valueOf(tradeDate));
    }

    public void markPushed(LocalDate tradeDate) {
        jdbcTemplate.update(
                "UPDATE pre_market_etf_briefing SET pushed = 1 WHERE trade_date = ?",
                Date.valueOf(tradeDate));
    }

    // =========================================================================
    // 2. pre_market_etf_pick_track（事后验证账本）
    // =========================================================================

    public void upsertTrack(TrackRow row) {
        jdbcTemplate.update("""
                INSERT INTO pre_market_etf_pick_track
                    (trade_date, etf_code, etf_name, horizon, action_stance, signal_type, prev_close,
                     auction_open_price, auction_gap_pct, auction_premium_pct, auction_verdict)
                VALUES (?,?,?,?,?,?,?,?,?,?,?)
                ON DUPLICATE KEY UPDATE
                    etf_name = VALUES(etf_name),
                    horizon = VALUES(horizon),
                    action_stance = VALUES(action_stance),
                    signal_type = VALUES(signal_type),
                    prev_close = COALESCE(VALUES(prev_close), prev_close),
                    auction_open_price = COALESCE(VALUES(auction_open_price), auction_open_price),
                    auction_gap_pct = COALESCE(VALUES(auction_gap_pct), auction_gap_pct),
                    auction_premium_pct = COALESCE(VALUES(auction_premium_pct), auction_premium_pct),
                    auction_verdict = COALESCE(VALUES(auction_verdict), auction_verdict)
                """,
                Date.valueOf(row.tradeDate()),
                row.etfCode(),
                row.etfName(),
                row.horizon(),
                row.actionStance(),
                row.signal(),
                row.prevClose(),
                row.auctionOpenPrice(),
                row.auctionGapPct(),
                row.auctionPremiumPct(),
                row.auctionVerdict());
    }

    public void updateTrackAuction(
            LocalDate tradeDate, String etfCode,
            BigDecimal openPrice, BigDecimal gapPct, BigDecimal premPct, String verdict) {
        jdbcTemplate.update("""
                UPDATE pre_market_etf_pick_track
                   SET auction_open_price = COALESCE(?, auction_open_price),
                       auction_gap_pct = COALESCE(?, auction_gap_pct),
                       auction_premium_pct = COALESCE(?, auction_premium_pct),
                       auction_verdict = COALESCE(?, auction_verdict)
                 WHERE trade_date = ? AND etf_code = ?
                """,
                openPrice, gapPct, premPct, verdict,
                Date.valueOf(tradeDate), etfCode);
    }

    public void updateTrackSettlement(
            LocalDate tradeDate, String etfCode,
            BigDecimal t0ClosePct, BigDecimal t0IntradayPct,
            BigDecimal t3Pct, BigDecimal t5Pct, LocalDateTime settledAt) {
        jdbcTemplate.update("""
                UPDATE pre_market_etf_pick_track
                   SET t0_close_return_pct = COALESCE(?, t0_close_return_pct),
                       t0_intraday_return_pct = COALESCE(?, t0_intraday_return_pct),
                       t3_return_pct = COALESCE(?, t3_return_pct),
                       t5_return_pct = COALESCE(?, t5_return_pct),
                       settled_at = ?
                 WHERE trade_date = ? AND etf_code = ?
                """,
                t0ClosePct, t0IntradayPct, t3Pct, t5Pct,
                Timestamp.valueOf(settledAt),
                Date.valueOf(tradeDate), etfCode);
    }

    public List<TrackRow> findUnsettledTracks(LocalDate fromDate, LocalDate toDate) {
        return jdbcTemplate.query("""
                SELECT trade_date, etf_code, etf_name, horizon, action_stance, signal_type, prev_close,
                       auction_open_price, auction_gap_pct, auction_premium_pct, auction_verdict,
                       t0_close_return_pct, t0_intraday_return_pct, t3_return_pct, t5_return_pct, settled_at
                FROM pre_market_etf_pick_track
                WHERE trade_date >= ? AND trade_date <= ?
                  AND (t0_close_return_pct IS NULL OR t3_return_pct IS NULL OR t5_return_pct IS NULL)
                ORDER BY trade_date DESC
                LIMIT 300
                """, (rs, i) -> mapTrack(rs), Date.valueOf(fromDate), Date.valueOf(toDate));
    }

    public List<PickTrackItem> findRecentTrackItems(LocalDate fromDate, int limit) {
        int safe = Math.max(10, Math.min(limit, 500));
        return jdbcTemplate.query("""
                SELECT trade_date, etf_code, etf_name, horizon, action_stance, signal_type, prev_close,
                       auction_open_price, auction_gap_pct, auction_premium_pct, auction_verdict,
                       t0_close_return_pct, t0_intraday_return_pct, t3_return_pct, t5_return_pct, settled_at
                FROM pre_market_etf_pick_track
                WHERE trade_date >= ?
                ORDER BY trade_date DESC, FIELD(horizon, 'RESONANCE', 'SHORT_TERM', 'LONG_TERM', 'AVOID'), etf_code ASC
                LIMIT ?
                """, (rs, i) -> {
            TrackRow r = mapTrack(rs);
            return new PickTrackItem(
                    r.tradeDate().toString(),
                    r.etfCode(),
                    r.etfName(),
                    r.horizon(),
                    PreMarketEtfEngine.horizonShortLabel(r.horizon()),
                    r.actionStance(),
                    r.auctionGapPct(),
                    r.auctionVerdict(),
                    r.t0CloseReturnPct(),
                    r.t0IntradayReturnPct(),
                    r.t3ReturnPct(),
                    r.t5ReturnPct());
        }, Date.valueOf(fromDate), safe);
    }

    private static BriefingRow mapBriefing(ResultSet rs) throws SQLException {
        Date td = rs.getDate("trade_date");
        Timestamp ws = rs.getTimestamp("window_start");
        Timestamp we = rs.getTimestamp("window_end");
        Timestamp ac = rs.getTimestamp("auction_checked_at");
        Timestamp gen = rs.getTimestamp("generated_at");
        return new BriefingRow(
                td == null ? LocalDate.now() : td.toLocalDate(),
                ws == null ? LocalDateTime.now() : ws.toLocalDateTime(),
                we == null ? LocalDateTime.now() : we.toLocalDateTime(),
                rs.getString("market_summary"),
                rs.getString("overnight_snapshot_json"),
                rs.getString("headline_events_json"),
                rs.getString("etf_decisions_json"),
                rs.getString("summary_markdown"),
                rs.getInt("ai_generated") == 1,
                rs.getInt("auction_checked") == 1,
                ac == null ? null : ac.toLocalDateTime(),
                rs.getInt("pushed") == 1,
                gen == null ? LocalDateTime.now() : gen.toLocalDateTime());
    }

    private static TrackRow mapTrack(ResultSet rs) throws SQLException {
        Date td = rs.getDate("trade_date");
        Timestamp st = rs.getTimestamp("settled_at");
        return new TrackRow(
                td == null ? LocalDate.now() : td.toLocalDate(),
                rs.getString("etf_code"),
                rs.getString("etf_name"),
                rs.getString("horizon"),
                rs.getString("action_stance"),
                rs.getString("signal_type"),
                rs.getBigDecimal("prev_close"),
                rs.getBigDecimal("auction_open_price"),
                rs.getBigDecimal("auction_gap_pct"),
                rs.getBigDecimal("auction_premium_pct"),
                rs.getString("auction_verdict"),
                rs.getBigDecimal("t0_close_return_pct"),
                rs.getBigDecimal("t0_intraday_return_pct"),
                rs.getBigDecimal("t3_return_pct"),
                rs.getBigDecimal("t5_return_pct"),
                st == null ? null : st.toLocalDateTime());
    }
}

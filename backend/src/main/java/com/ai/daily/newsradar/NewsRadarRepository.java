package com.ai.daily.newsradar;

import com.ai.daily.newsradar.NewsRadarDTO.ImpactTarget;
import com.ai.daily.newsradar.NewsRadarRuleEngine.AnalyzedNews;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 实时财经新闻与利好/利空标的映射库持久化仓储（{@code market_news_item}，V20/V21）。
 */
@Slf4j
@Repository
@RequiredArgsConstructor
public class NewsRadarRepository {

    private static final ObjectMapper MAPPER =
            new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private static final String SELECT_COLS =
            "id, fingerprint, title, content, source, corroborated_sources, url, "
                    + "published_at, publish_date, crawled_at, tier, tier_label, importance_score, "
                    + "source_important, polarity, polarity_label, polarity_reason, "
                    + "validity_hours, valid_until, validity_label, impacts_json, target_codes, raw_tags, "
                    + "ai_refined, ai_note, stock_codes, lead_etf_code, t1_return_pct, t3_return_pct ";

    private final JdbcTemplate jdbcTemplate;

    public record StoredNewsRow(
            Long id,
            AnalyzedNews news,
            LocalDateTime crawledAt
    ) {}

    public record UpsertSummary(int inserted, int updated, List<String> newlyInsertedFingerprints) {}

    public UpsertSummary upsertAll(List<AnalyzedNews> items) {
        if (items == null || items.isEmpty()) return new UpsertSummary(0, 0, List.of());
        int inserted = 0;
        int updated = 0;
        List<String> newFps = new java.util.ArrayList<>();
        for (AnalyzedNews item : items) {
            try {
                Optional<StoredNewsRow> existingOpt = findByFingerprint(item.fingerprint());
                if (existingOpt.isEmpty()) {
                    insertOne(item);
                    inserted++;
                    newFps.add(item.fingerprint());
                } else {
                    StoredNewsRow existing = existingOpt.get();
                    if (mergeAndUpdateIfImproved(existing, item)) {
                        updated++;
                    }
                }
            } catch (Exception e) {
                log.debug("写入实时新闻跳过 fp={}: {}", item.fingerprint(), e.getMessage());
            }
        }
        return new UpsertSummary(inserted, updated, newFps);
    }

    public Optional<StoredNewsRow> findByFingerprint(String fingerprint) {
        List<StoredNewsRow> rows = jdbcTemplate.query(
                "SELECT " + SELECT_COLS + "FROM market_news_item WHERE fingerprint = ?",
                (rs, i) -> mapRow(rs),
                fingerprint);
        return rows.stream().findFirst();
    }

    private void insertOne(AnalyzedNews n) {
        String stockCsv = formatCodeCsv(n.stockCodes());
        jdbcTemplate.update("""
                INSERT INTO market_news_item
                    (fingerprint, title, content, source, corroborated_sources, url,
                     published_at, publish_date, tier, tier_label, importance_score,
                     source_important, polarity, polarity_label, polarity_reason,
                     validity_hours, valid_until, validity_label, impacts_json, target_codes, raw_tags,
                     ai_refined, ai_note, stock_codes, lead_etf_code, t1_return_pct, t3_return_pct)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                ON DUPLICATE KEY UPDATE updated_at = CURRENT_TIMESTAMP
                """,
                n.fingerprint(),
                n.title(),
                n.content(),
                n.source(),
                String.join(",", n.corroboratedSources()),
                n.url(),
                Timestamp.valueOf(n.publishedAt()),
                Date.valueOf(n.publishDate()),
                n.tier(),
                n.tierLabel(),
                n.importanceScore(),
                n.sourceImportant() ? 1 : 0,
                n.polarity(),
                n.polarityLabel(),
                n.polarityReason(),
                n.validityHours(),
                Timestamp.valueOf(n.validUntil()),
                n.validityLabel(),
                writeJson(n.impacts()),
                n.targetCodesCsv(),
                String.join(",", n.rawTags()),
                n.aiRefined() ? 1 : 0,
                n.aiNote(),
                stockCsv,
                n.leadEtfCode(),
                n.t1ReturnPct(),
                n.t3ReturnPct());
    }

    private boolean mergeAndUpdateIfImproved(StoredNewsRow existingRow, AnalyzedNews incoming) {
        AnalyzedNews ex = existingRow.news();
        Set<String> mergedSources = new LinkedHashSet<>(ex.corroboratedSources());
        mergedSources.addAll(incoming.corroboratedSources());

        Set<String> mergedStocks = new LinkedHashSet<>(ex.stockCodes() == null ? List.of() : ex.stockCodes());
        if (incoming.stockCodes() != null) mergedStocks.addAll(incoming.stockCodes());

        boolean sourceAdded = mergedSources.size() > ex.corroboratedSources().size();
        boolean stockAdded = mergedStocks.size() > (ex.stockCodes() == null ? 0 : ex.stockCodes().size());
        boolean betterContent = incoming.content() != null && incoming.content().length() > ex.content().length() + 15;
        boolean betterUrl = (ex.url() == null || ex.url().isBlank()) && incoming.url() != null && !incoming.url().isBlank();
        boolean upgradedImportant = !ex.sourceImportant() && incoming.sourceImportant();

        if (!sourceAdded && !stockAdded && !betterContent && !betterUrl && !upgradedImportant) {
            return false;
        }
        int newScore = Math.min(100, Math.max(ex.importanceScore(), incoming.importanceScore()) + (sourceAdded ? 8 : 0));
        String newContent = betterContent ? incoming.content() : ex.content();
        String newUrl = betterUrl ? incoming.url() : ex.url();
        boolean newImp = ex.sourceImportant() || incoming.sourceImportant();

        jdbcTemplate.update("""
                UPDATE market_news_item
                   SET corroborated_sources = ?,
                       content = ?,
                       url = ?,
                       importance_score = ?,
                       source_important = ?,
                       stock_codes = ?,
                       updated_at = CURRENT_TIMESTAMP
                 WHERE id = ?
                """,
                String.join(",", mergedSources),
                newContent,
                newUrl,
                newScore,
                newImp ? 1 : 0,
                formatCodeCsv(List.copyOf(mergedStocks)),
                existingRow.id());
        return true;
    }

    public List<StoredNewsRow> queryByDateWindow(LocalDate exactDate, LocalDate fromDate, int maxRows) {
        int lim = Math.max(20, Math.min(1500, maxRows));
        if (exactDate != null) {
            return jdbcTemplate.query(
                    "SELECT " + SELECT_COLS + "FROM market_news_item WHERE publish_date = ? "
                            + "ORDER BY published_at DESC, id DESC LIMIT ?",
                    (rs, i) -> mapRow(rs),
                    Date.valueOf(exactDate),
                    lim);
        }
        if (fromDate != null) {
            return jdbcTemplate.query(
                    "SELECT " + SELECT_COLS + "FROM market_news_item WHERE publish_date >= ? "
                            + "ORDER BY published_at DESC, id DESC LIMIT ?",
                    (rs, i) -> mapRow(rs),
                    Date.valueOf(fromDate),
                    lim);
        }
        return jdbcTemplate.query(
                "SELECT " + SELECT_COLS + "FROM market_news_item "
                        + "ORDER BY published_at DESC, id DESC LIMIT ?",
                (rs, i) -> mapRow(rs),
                lim);
    }

    /** 按精确起始时间拉取（供盘前/午间/盘后持仓研判读取完整隔夜/半日多源新闻流）。 */
    public List<StoredNewsRow> queryPublishedSince(LocalDateTime since, int maxRows) {
        int lim = Math.max(10, Math.min(500, maxRows));
        return jdbcTemplate.query(
                "SELECT " + SELECT_COLS + "FROM market_news_item WHERE published_at >= ? "
                        + "ORDER BY importance_score DESC, published_at DESC LIMIT ?",
                (rs, i) -> mapRow(rs),
                Timestamp.valueOf(since),
                lim);
    }

    /** 按精确时间区间 [from, to] 拉取高权重多源资讯（专供盘前隔夜窗口 [上个交易日15:00, 今日09:25] 精准回看）。 */
    public List<StoredNewsRow> queryPublishedBetween(LocalDateTime from, LocalDateTime to, int maxRows) {
        int lim = Math.max(10, Math.min(500, maxRows));
        if (to == null) {
            return queryPublishedSince(from, lim);
        }
        return jdbcTemplate.query(
                "SELECT " + SELECT_COLS + "FROM market_news_item WHERE published_at >= ? AND published_at <= ? "
                        + "ORDER BY importance_score DESC, published_at DESC LIMIT ?",
                (rs, i) -> mapRow(rs),
                Timestamp.valueOf(from),
                Timestamp.valueOf(to),
                lim);
    }

    /** 零外呼按标的/个股代码拉取近 N 天关联新闻（供代码查询、AI 对话与低估精选横向排雷调用）。 */
    public List<StoredNewsRow> queryRecentForCode(String canonicalCode, String rawCode, LocalDate fromDate, int limit) {
        int lim = Math.max(1, Math.min(40, limit));
        String cLike = canonicalCode != null && !canonicalCode.isBlank() ? ("%," + canonicalCode.trim() + ",%") : null;
        String rLike = rawCode != null && !rawCode.isBlank() ? ("%," + rawCode.trim() + ",%") : null;
        if (cLike == null && rLike == null) return List.of();
        if (cLike != null && rLike != null && !cLike.equals(rLike)) {
            return jdbcTemplate.query(
                    "SELECT " + SELECT_COLS + "FROM market_news_item "
                            + "WHERE publish_date >= ? AND (target_codes LIKE ? OR target_codes LIKE ? OR stock_codes LIKE ?) "
                            + "ORDER BY importance_score DESC, published_at DESC LIMIT ?",
                    (rs, i) -> mapRow(rs),
                    Date.valueOf(fromDate), cLike, rLike, rLike, lim);
        }
        String pat = cLike != null ? cLike : rLike;
        return jdbcTemplate.query(
                "SELECT " + SELECT_COLS + "FROM market_news_item "
                        + "WHERE publish_date >= ? AND (target_codes LIKE ? OR stock_codes LIKE ?) "
                        + "ORDER BY importance_score DESC, published_at DESC LIMIT ?",
                (rs, i) -> mapRow(rs),
                Date.valueOf(fromDate), pat, pat, lim);
    }

    /** 查出尚未做过 DeepSeek 精标的高权重 L1 / 标红 / 产业商业化 / 自定义监控词重磅新闻。 */
    public List<StoredNewsRow> findUnrefinedHighPriority(LocalDateTime since, int limit) {
        int lim = Math.max(1, Math.min(20, limit));
        return jdbcTemplate.query(
                "SELECT " + SELECT_COLS + "FROM market_news_item "
                        + "WHERE ai_refined = 0 AND published_at >= ? "
                        + "  AND (tier = 'L1' OR source_important = 1 OR importance_score >= 62 OR raw_tags LIKE '%监控词:%') "
                        + "ORDER BY CASE WHEN raw_tags LIKE '%监控词:%' THEN 0 ELSE 1 END, "
                        + "         importance_score DESC, published_at DESC LIMIT ?",
                (rs, i) -> mapRow(rs),
                Timestamp.valueOf(since),
                lim);
    }

    /** 回写 DeepSeek 语义精标结果（更新方向、传导逻辑、有效时长与受影响 ETF 列表）。 */
    public void applyAiRefinement(
            Long id,
            String polarity,
            String polarityLabel,
            String aiNote,
            int validityHours,
            LocalDateTime validUntil,
            String validityLabel,
            List<ImpactTarget> impacts,
            int boostedScore) {
        StringBuilder codesCsv = new StringBuilder();
        if (impacts != null && !impacts.isEmpty()) {
            codesCsv.append(",");
            for (ImpactTarget it : impacts) codesCsv.append(it.code()).append(",");
        }
        String leadEtf = (impacts != null && !impacts.isEmpty()) ? impacts.get(0).code() : null;
        jdbcTemplate.update("""
                UPDATE market_news_item
                   SET ai_refined = 1,
                       ai_note = ?,
                       polarity = ?,
                       polarity_label = ?,
                       validity_hours = ?,
                       valid_until = ?,
                       validity_label = ?,
                       impacts_json = ?,
                       target_codes = ?,
                       lead_etf_code = COALESCE(?, lead_etf_code),
                       importance_score = ?,
                       updated_at = CURRENT_TIMESTAMP
                 WHERE id = ?
                """,
                aiNote,
                polarity,
                polarityLabel,
                validityHours,
                Timestamp.valueOf(validUntil),
                validityLabel,
                writeJson(impacts),
                codesCsv.toString(),
                leadEtf,
                Math.min(100, boostedScore),
                id);
    }

    /** 标记该条重磅新闻已尝试过 DeepSeek 精标（未采纳/跳过，ai_refined=2），防止下轮定时爬虫死循环重复扣额。 */
    public void markAiRefineAttempted(Long id) {
        jdbcTemplate.update(
                "UPDATE market_news_item SET ai_refined = 2, updated_at = CURRENT_TIMESTAMP WHERE id = ? AND ai_refined = 0",
                id);
    }

    /** 统计今日已消耗的 DeepSeek 精标条数（持久化口径，容器重启不重置；使用范围谓词走索引）。 */
    public int countAiRefinedOnDate(LocalDate date) {
        if (date == null) return 0;
        Integer cnt = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM market_news_item WHERE ai_refined IN (1, 2) AND updated_at >= ? AND updated_at < ?",
                Integer.class,
                Timestamp.valueOf(date.atStartOfDay()),
                Timestamp.valueOf(date.plusDays(1).atStartOfDay()));
        return cnt == null ? 0 : cnt;
    }

    /** 查出需要回填 T+1 / T+3 事后真实涨跌幅的历史 L1/L2 新闻（兼容主 ETF 与任意 A 股个股）。 */
    public List<StoredNewsRow> findUnsettledForTrackBackfill(LocalDate fromDate, LocalDate maxPublishDate, int limit) {
        int lim = Math.max(1, Math.min(200, limit));
        return jdbcTemplate.query(
                "SELECT " + SELECT_COLS + "FROM market_news_item "
                        + "WHERE ((lead_etf_code IS NOT NULL AND lead_etf_code <> '') "
                        + "   OR (stock_codes IS NOT NULL AND stock_codes <> '')) "
                        + "  AND tier IN ('L1','L2') "
                        + "  AND publish_date >= ? AND publish_date <= ? "
                        + "  AND (t1_return_pct IS NULL OR t3_return_pct IS NULL) "
                        + "ORDER BY publish_date DESC LIMIT ?",
                (rs, i) -> mapRow(rs),
                Date.valueOf(fromDate),
                Date.valueOf(maxPublishDate),
                lim);
    }

    /** 查出近 N 天已完成 T+1 或 T+3 事后涨跌幅回填的 L1/L2 新闻（供兑现胜率统计看板聚合）。 */
    public List<StoredNewsRow> querySettledForStats(LocalDate fromDate, int limit) {
        int lim = Math.max(20, Math.min(1000, limit));
        return jdbcTemplate.query(
                "SELECT " + SELECT_COLS + "FROM market_news_item "
                        + "WHERE publish_date >= ? AND tier IN ('L1','L2') "
                        + "  AND (t1_return_pct IS NOT NULL OR t3_return_pct IS NOT NULL) "
                        + "ORDER BY published_at DESC LIMIT ?",
                (rs, i) -> mapRow(rs),
                Date.valueOf(fromDate),
                lim);
    }

    public void updateTrackReturns(Long id, BigDecimal t1ReturnPct, BigDecimal t3ReturnPct) {
        jdbcTemplate.update(
                "UPDATE market_news_item SET t1_return_pct = COALESCE(?, t1_return_pct), "
                        + "t3_return_pct = COALESCE(?, t3_return_pct) WHERE id = ?",
                t1ReturnPct, t3ReturnPct, id);
    }

    public List<String> listAvailableDates(int limit) {
        return jdbcTemplate.queryForList(
                "SELECT DISTINCT DATE_FORMAT(publish_date, '%Y-%m-%d') AS d "
                        + "FROM market_news_item ORDER BY publish_date DESC LIMIT ?",
                String.class,
                Math.max(1, Math.min(730, limit)));
    }

    public long countTotal() {
        Long cnt = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM market_news_item", Long.class);
        return cnt == null ? 0L : cnt;
    }

    public LocalDateTime latestCrawledAt() {
        Timestamp ts = jdbcTemplate.queryForObject("SELECT MAX(crawled_at) FROM market_news_item", Timestamp.class);
        return ts == null ? null : ts.toLocalDateTime();
    }

    public int deleteOlderThan(LocalDate cutoffDate) {
        return jdbcTemplate.update("DELETE FROM market_news_item WHERE publish_date < ?", Date.valueOf(cutoffDate));
    }

    /** 批量清理经新规则判定为纯噪音的历史存量记录（跳过已 AI 精标或已有 T+N 复盘数据的条目）。 */
    public int deleteNoiseByIds(List<Long> ids) {
        if (ids == null || ids.isEmpty()) return 0;
        int deleted = 0;
        for (int i = 0; i < ids.size(); i += 100) {
            List<Long> chunk = ids.subList(i, Math.min(i + 100, ids.size()));
            String placeholders = String.join(",", java.util.Collections.nCopies(chunk.size(), "?"));
            String sql = "DELETE FROM market_news_item WHERE id IN (" + placeholders + ") "
                    + "AND ai_refined = 0 AND t1_return_pct IS NULL AND t3_return_pct IS NULL";
            deleted += jdbcTemplate.update(sql, chunk.toArray());
        }
        return deleted;
    }

    private StoredNewsRow mapRow(ResultSet rs) throws SQLException {
        Timestamp pubTs = rs.getTimestamp("published_at");
        Timestamp validTs = rs.getTimestamp("valid_until");
        Timestamp crawledTs = rs.getTimestamp("crawled_at");
        Date pubDate = rs.getDate("publish_date");

        LocalDateTime publishedAt = pubTs != null ? pubTs.toLocalDateTime() : LocalDateTime.now();
        LocalDate publishDate = pubDate != null ? pubDate.toLocalDate() : publishedAt.toLocalDate();
        LocalDateTime validUntil = validTs != null ? validTs.toLocalDateTime() : publishedAt.plusHours(24);

        List<String> corr = splitCsv(rs.getString("corroborated_sources"));
        String mainSource = rs.getString("source");
        if (corr.isEmpty() && mainSource != null) {
            corr = List.of(mainSource);
        }
        List<ImpactTarget> impacts = parseImpacts(rs.getString("impacts_json"));
        List<String> rawTags = splitCsv(rs.getString("raw_tags"));
        List<String> stockCodes = splitCsv(rs.getString("stock_codes"));

        AnalyzedNews news = new AnalyzedNews(
                rs.getString("fingerprint"),
                rs.getString("title"),
                rs.getString("content"),
                mainSource,
                corr,
                rs.getString("url"),
                publishedAt,
                publishDate,
                rs.getString("tier"),
                rs.getString("tier_label"),
                rs.getInt("importance_score"),
                rs.getInt("source_important") == 1,
                rs.getString("polarity"),
                rs.getString("polarity_label"),
                rs.getString("polarity_reason"),
                rs.getInt("validity_hours"),
                validUntil,
                rs.getString("validity_label"),
                impacts,
                rs.getString("target_codes"),
                rawTags,
                rs.getInt("ai_refined") == 1,
                rs.getString("ai_note"),
                stockCodes,
                rs.getString("lead_etf_code"),
                rs.getBigDecimal("t1_return_pct"),
                rs.getBigDecimal("t3_return_pct"));

        return new StoredNewsRow(
                rs.getLong("id"),
                news,
                crawledTs == null ? publishedAt : crawledTs.toLocalDateTime());
    }

    private static String formatCodeCsv(List<String> codes) {
        if (codes == null || codes.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(",");
        for (String c : codes) {
            if (c != null && !c.isBlank()) sb.append(c.trim()).append(",");
        }
        return sb.length() <= 1 ? "" : sb.toString();
    }

    private static List<String> splitCsv(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        return Arrays.stream(raw.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .distinct()
                .toList();
    }

    private static String writeJson(Object obj) {
        try {
            return MAPPER.writeValueAsString(obj == null ? List.of() : obj);
        } catch (Exception e) {
            return "[]";
        }
    }

    private static List<ImpactTarget> parseImpacts(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            return MAPPER.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }
}

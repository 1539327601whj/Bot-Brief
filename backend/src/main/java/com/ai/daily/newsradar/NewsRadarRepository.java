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

import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 实时财经新闻与利好/利空标的映射库持久化仓储（{@code market_news_item}）。
 */
@Slf4j
@Repository
@RequiredArgsConstructor
public class NewsRadarRepository {

    private static final ObjectMapper MAPPER =
            new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private final JdbcTemplate jdbcTemplate;

    public record StoredNewsRow(
            Long id,
            AnalyzedNews news,
            LocalDateTime crawledAt
    ) {}

    public record UpsertSummary(int inserted, int updated) {}

    /**
     * 批量幂等写入或合并多源印证（同一 fingerprint 已存在时合并 corroborated_sources 与更高重要度）。
     */
    public UpsertSummary upsertAll(List<AnalyzedNews> items) {
        if (items == null || items.isEmpty()) return new UpsertSummary(0, 0);
        int inserted = 0;
        int updated = 0;
        for (AnalyzedNews item : items) {
            try {
                Optional<StoredNewsRow> existingOpt = findByFingerprint(item.fingerprint());
                if (existingOpt.isEmpty()) {
                    insertOne(item);
                    inserted++;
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
        return new UpsertSummary(inserted, updated);
    }

    private Optional<StoredNewsRow> findByFingerprint(String fingerprint) {
        List<StoredNewsRow> rows = jdbcTemplate.query(
                "SELECT id, fingerprint, title, content, source, corroborated_sources, url, "
                        + "published_at, publish_date, crawled_at, tier, tier_label, importance_score, "
                        + "source_important, polarity, polarity_label, polarity_reason, "
                        + "validity_hours, valid_until, validity_label, impacts_json, target_codes, raw_tags "
                        + "FROM market_news_item WHERE fingerprint = ?",
                (rs, i) -> mapRow(rs),
                fingerprint);
        return rows.stream().findFirst();
    }

    private void insertOne(AnalyzedNews n) {
        jdbcTemplate.update("""
                INSERT INTO market_news_item
                    (fingerprint, title, content, source, corroborated_sources, url,
                     published_at, publish_date, tier, tier_label, importance_score,
                     source_important, polarity, polarity_label, polarity_reason,
                     validity_hours, valid_until, validity_label, impacts_json, target_codes, raw_tags)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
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
                String.join(",", n.rawTags()));
    }

    private boolean mergeAndUpdateIfImproved(StoredNewsRow existingRow, AnalyzedNews incoming) {
        AnalyzedNews ex = existingRow.news();
        Set<String> mergedSources = new LinkedHashSet<>(ex.corroboratedSources());
        mergedSources.addAll(incoming.corroboratedSources());

        boolean sourceAdded = mergedSources.size() > ex.corroboratedSources().size();
        boolean betterContent = incoming.content() != null && incoming.content().length() > ex.content().length() + 15;
        boolean betterUrl = (ex.url() == null || ex.url().isBlank()) && incoming.url() != null && !incoming.url().isBlank();
        boolean upgradedImportant = !ex.sourceImportant() && incoming.sourceImportant();

        if (!sourceAdded && !betterContent && !betterUrl && !upgradedImportant) {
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
                       updated_at = CURRENT_TIMESTAMP
                 WHERE id = ?
                """,
                String.join(",", mergedSources),
                newContent,
                newUrl,
                newScore,
                newImp ? 1 : 0,
                existingRow.id());
        return true;
    }

    /** 按日期或起止日期查询新闻（严格按 published_at DESC 由近及远）。 */
    public List<StoredNewsRow> queryByDateWindow(LocalDate exactDate, LocalDate fromDate, int maxRows) {
        int lim = Math.max(20, Math.min(1500, maxRows));
        if (exactDate != null) {
            return jdbcTemplate.query(
                    "SELECT id, fingerprint, title, content, source, corroborated_sources, url, "
                            + "published_at, publish_date, crawled_at, tier, tier_label, importance_score, "
                            + "source_important, polarity, polarity_label, polarity_reason, "
                            + "validity_hours, valid_until, validity_label, impacts_json, target_codes, raw_tags "
                            + "FROM market_news_item WHERE publish_date = ? "
                            + "ORDER BY published_at DESC, id DESC LIMIT ?",
                    (rs, i) -> mapRow(rs),
                    Date.valueOf(exactDate),
                    lim);
        }
        if (fromDate != null) {
            return jdbcTemplate.query(
                    "SELECT id, fingerprint, title, content, source, corroborated_sources, url, "
                            + "published_at, publish_date, crawled_at, tier, tier_label, importance_score, "
                            + "source_important, polarity, polarity_label, polarity_reason, "
                            + "validity_hours, valid_until, validity_label, impacts_json, target_codes, raw_tags "
                            + "FROM market_news_item WHERE publish_date >= ? "
                            + "ORDER BY published_at DESC, id DESC LIMIT ?",
                    (rs, i) -> mapRow(rs),
                    Date.valueOf(fromDate),
                    lim);
        }
        return jdbcTemplate.query(
                "SELECT id, fingerprint, title, content, source, corroborated_sources, url, "
                        + "published_at, publish_date, crawled_at, tier, tier_label, importance_score, "
                        + "source_important, polarity, polarity_label, polarity_reason, "
                        + "validity_hours, valid_until, validity_label, impacts_json, target_codes, raw_tags "
                        + "FROM market_news_item "
                        + "ORDER BY published_at DESC, id DESC LIMIT ?",
                (rs, i) -> mapRow(rs),
                lim);
    }

    /** 查询最近已入库的可用日期列表（用于日期快选）。 */
    public List<String> listAvailableDates(int limit) {
        return jdbcTemplate.queryForList(
                "SELECT DISTINCT DATE_FORMAT(publish_date, '%Y-%m-%d') AS d "
                        + "FROM market_news_item ORDER BY publish_date DESC LIMIT ?",
                String.class,
                Math.max(1, Math.min(60, limit)));
    }

    public long countTotal() {
        Long cnt = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM market_news_item", Long.class);
        return cnt == null ? 0L : cnt;
    }

    public LocalDateTime latestCrawledAt() {
        Timestamp ts = jdbcTemplate.queryForObject("SELECT MAX(crawled_at) FROM market_news_item", Timestamp.class);
        return ts == null ? null : ts.toLocalDateTime();
    }

    /** 清理超过保留天数的历史快讯，保持数据表轻量高速。 */
    public int deleteOlderThan(LocalDate cutoffDate) {
        return jdbcTemplate.update("DELETE FROM market_news_item WHERE publish_date < ?", Date.valueOf(cutoffDate));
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
                rawTags);

        return new StoredNewsRow(
                rs.getLong("id"),
                news,
                crawledTs == null ? publishedAt : crawledTs.toLocalDateTime());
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

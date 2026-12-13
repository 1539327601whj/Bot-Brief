package com.ai.daily.portfolio;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;

/**
 * 巨潮官方公告防雷雷达库持久化仓储（{@code market_cninfo_announcement}，ADR-034）。
 */
@Repository
@RequiredArgsConstructor
public class CninfoAnnouncementRepository {

    private final JdbcTemplate jdbcTemplate;

    public record AnnouncementRow(
            Long id,
            String announcementId,
            String secCode,
            String secName,
            String title,
            String category,
            String importance,
            String polarity,
            LocalDateTime publishTime,
            LocalDate publishDate,
            String pdfUrl
    ) {}

    public int upsertAll(List<AnnouncementRow> rows) {
        if (rows == null || rows.isEmpty()) return 0;
        int inserted = 0;
        for (AnnouncementRow r : rows) {
            int n = jdbcTemplate.update("""
                    INSERT IGNORE INTO market_cninfo_announcement
                        (announcement_id, sec_code, sec_name, title, category, importance, polarity,
                         publish_time, publish_date, pdf_url)
                    VALUES (?,?,?,?,?,?,?,?,?,?)
                    """,
                    r.announcementId(),
                    r.secCode(),
                    r.secName(),
                    r.title(),
                    r.category(),
                    r.importance(),
                    r.polarity(),
                    Timestamp.valueOf(r.publishTime()),
                    Date.valueOf(r.publishDate()),
                    r.pdfUrl());
            if (n > 0) inserted++;
        }
        return inserted;
    }

    public List<AnnouncementRow> queryByCodes(List<String> secCodes, LocalDate fromDate, int limit) {
        if (secCodes == null || secCodes.isEmpty()) return List.of();
        int lim = Math.max(5, Math.min(120, limit));
        String placeholders = String.join(",", Collections.nCopies(secCodes.size(), "?"));
        Object[] args = new Object[secCodes.size() + 2];
        for (int i = 0; i < secCodes.size(); i++) args[i] = secCodes.get(i);
        args[secCodes.size()] = Date.valueOf(fromDate);
        args[secCodes.size() + 1] = lim;

        return jdbcTemplate.query(
                "SELECT id, announcement_id, sec_code, sec_name, title, category, importance, polarity, "
                        + "publish_time, publish_date, pdf_url "
                        + "FROM market_cninfo_announcement "
                        + "WHERE sec_code IN (" + placeholders + ") AND publish_date >= ? "
                        + "ORDER BY publish_time DESC, id DESC LIMIT ?",
                (rs, i) -> mapRow(rs),
                args);
    }

    public int deleteOlderThan(LocalDate cutoff) {
        return jdbcTemplate.update("DELETE FROM market_cninfo_announcement WHERE publish_date < ?", Date.valueOf(cutoff));
    }

    private static AnnouncementRow mapRow(ResultSet rs) throws SQLException {
        Timestamp pt = rs.getTimestamp("publish_time");
        Date pd = rs.getDate("publish_date");
        return new AnnouncementRow(
                rs.getLong("id"),
                rs.getString("announcement_id"),
                rs.getString("sec_code"),
                rs.getString("sec_name"),
                rs.getString("title"),
                rs.getString("category"),
                rs.getString("importance"),
                rs.getString("polarity"),
                pt == null ? LocalDateTime.now() : pt.toLocalDateTime(),
                pd == null ? LocalDate.now() : pd.toLocalDate(),
                rs.getString("pdf_url"));
    }
}

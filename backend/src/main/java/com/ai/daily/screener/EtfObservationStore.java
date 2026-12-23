package com.ai.daily.screener;

import com.ai.daily.screener.MarketPulseRuleEngine.RawQuote;
import com.ai.daily.screener.v2.FundProfileClient;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

@Repository
@RequiredArgsConstructor
public class EtfObservationStore implements ApplicationRunner {
    private final JdbcTemplate jdbc;

    @Override
    public void run(ApplicationArguments args) {
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE()
                AND table_name IN ('etf_observation','etf_product_profile')
                """, Integer.class);
        if (!Integer.valueOf(2).equals(count))
            new ResourceDatabasePopulator(new ClassPathResource("etf-observation.sql"))
                    .execute(Objects.requireNonNull(jdbc.getDataSource()));
    }

    public record Profile(String code, String name, String target, BigDecimal aum, LocalDate aumDate,
            BigDecimal management, BigDecimal custody, BigDecimal tracking, LocalDate trackingDate,
            LocalDateTime checkedAt) {}
    public record Observation(LocalDate date, BigDecimal premium, BigDecimal units, BigDecimal iopv,
                              BigDecimal close, LocalDateTime quoteTime) {}
    record Listing(String code, String name, String indexCode) {}

    List<Listing> listings() {
        return jdbc.query("""
                SELECT raw_code,name,tracking_index_code FROM md_instrument
                WHERE asset_type='ETF' AND COALESCE(status,'') <> 'DELISTED' ORDER BY raw_code
                """, (rs,i) -> new Listing(rs.getString(1), rs.getString(2), rs.getString(3)));
    }

    Optional<String> findTargetName(String etfCode) {
        if (etfCode == null || etfCode.isBlank()) return Optional.empty();
        List<String> rows = jdbc.query(
                "SELECT target_name FROM etf_product_profile WHERE etf_code = ? AND target_name IS NOT NULL AND TRIM(target_name) <> '' LIMIT 1",
                (rs, i) -> rs.getString(1),
                etfCode.trim());
        return rows.isEmpty() ? Optional.empty() : Optional.ofNullable(rows.get(0));
    }

    Map<String,Profile> profiles() {
        Map<String, Profile> out = new LinkedHashMap<>();
        jdbc.query("SELECT * FROM etf_product_profile ORDER BY etf_code", rs -> {
            String code = rs.getString("etf_code");
            out.put(code,new Profile(code, rs.getString("name"), rs.getString("target_name"),
                    rs.getBigDecimal("aum"), rs.getObject("aum_date",LocalDate.class),
                    rs.getBigDecimal("management_pct"),rs.getBigDecimal("custody_pct"),
                    rs.getBigDecimal("tracking_error_pct"),rs.getObject("tracking_date", LocalDate.class),
                    rs.getObject("checked_at", LocalDateTime.class)));
        });
        return out;
    }

    Map<String,List<Observation>> observations(Collection<String> codes, LocalDate end) {
        Map<String,List<Observation>> out = new HashMap<>();
        if (codes.isEmpty()) return out;
        List<Object> args = new ArrayList<>(codes);
        args.add(end.minusYears(2));
        args.add(end);
        String placeholders = String.join(",", Collections.nCopies(codes.size(), "?"));
        jdbc.query("SELECT * FROM etf_observation WHERE etf_code IN (" + placeholders + ") "
                + "AND as_of BETWEEN ? AND ? ORDER BY as_of", rs -> {
            out.computeIfAbsent(rs.getString("etf_code"), k -> new ArrayList<>()).add(new Observation(
                    rs.getObject("as_of", LocalDate.class),rs.getBigDecimal("premium_pct"),
                    rs.getBigDecimal("fund_units"),rs.getBigDecimal("iopv"),rs.getBigDecimal("close_price"),
                    rs.getObject("quote_time", LocalDateTime.class)));
        }, args.toArray());
        return out;
    }

    void saveProfile(String code, FundProfileClient.Result result, LocalDateTime now) {
        var p = result.profile();
        if (p == null) {
            // 空结果也要参与轮转，不能让相同的缺失档案占用每一批的配额。
            jdbc.update("INSERT INTO etf_product_profile (etf_code,checked_at) VALUES (?,?) "
                    + "ON DUPLICATE KEY UPDATE checked_at=VALUES(checked_at)", code,now);
            return;
        }
        jdbc.update("""
                INSERT INTO etf_product_profile (etf_code,name,target_name,aum,aum_date,management_pct,custody_pct,
                    tracking_error_pct,tracking_date,checked_at) VALUES (?,?,?,?,?,?,?,?,?,?)
                ON DUPLICATE KEY UPDATE name=COALESCE(VALUES(name),name),
                    target_name=COALESCE(VALUES(target_name),target_name),aum=COALESCE(VALUES(aum),aum),
                    aum_date=IF(VALUES(aum) IS NULL,aum_date,VALUES(aum_date)),
                    management_pct=COALESCE(VALUES(management_pct),management_pct),
                    custody_pct=COALESCE(VALUES(custody_pct),custody_pct),
                    tracking_error_pct=COALESCE(VALUES(tracking_error_pct),tracking_error_pct),
                    tracking_date=IF(VALUES(tracking_error_pct) IS NULL,tracking_date,VALUES(tracking_date)),
                    checked_at=VALUES(checked_at)
                """,code,p.name(),p.trackingTarget(),p.aum(),p.aumAsOf(),p.managementFeePct(),p.custodyFeePct(),
                p.trackingErrorPct(),p.trackingErrorAsOf(),now);
        if (result.units()!=null && result.unitsAsOf()!=null && !result.unitsAsOf().isAfter(now.toLocalDate()))
            jdbc.update("""
                    INSERT INTO etf_observation (etf_code,as_of,fund_units) VALUES (?,?,?)
                    ON DUPLICATE KEY UPDATE fund_units=VALUES(fund_units)
                    """,code,result.unitsAsOf(),result.units());
    }

    static BigDecimal premium(RawQuote q) {
        if (q == null || q.price()==null || q.price().signum()<=0 || q.iopv()==null || q.iopv().signum()<=0)
            return null;
        return q.price().subtract(q.iopv()).movePointRight(2).divide(q.iopv(),5,RoundingMode.HALF_UP);
    }

    void saveClosingQuotes(Collection<RawQuote> rows, LocalDate date) {
        if (!ChinaTradingCalendar.isTradingDay(date)) return;
        List<Object[]> batch = new ArrayList<>();
        for (RawQuote q : rows) {
            BigDecimal premium = premium(q);
            if (premium == null || q.quoteTime()==null || !date.equals(q.quoteTime().toLocalDate())
                    || q.quoteTime().getHour()<15) continue;
            batch.add(new Object[]{q.code(),date,premium,q.iopv(),q.price(),q.quoteTime()});
        }
        if (!batch.isEmpty()) jdbc.batchUpdate("""
                INSERT INTO etf_observation(etf_code,as_of,premium_pct,iopv,close_price,quote_time) VALUES(?,?,?,?,?,?)
                ON DUPLICATE KEY UPDATE premium_pct=VALUES(premium_pct),iopv=VALUES(iopv),
                    close_price=VALUES(close_price),quote_time=VALUES(quote_time)
                """, batch);
    }
}

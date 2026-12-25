package com.ai.daily.screener;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

import java.math.BigDecimal;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 日经指数官网（{@code indexes.nikkei.co.jp}）官方日频 PER 客户端。
 *
 * <p>按年月拉取日经 225 官方披露的每日 PER（{@code /en/nkave/statistics/dataload?list=per&year=YYYY&month=MM}），
 * 历史可追溯至 2004 年。表格同时披露 {@code Market Cap Basis}（总市值加权）与 {@code Index Weight Basis}（指数权重口径）；
 * 日经 225 为价格/指数加权指数，本系统固定采用官方 {@code Index Weight Basis} 落库（{@code source = "nikkei-official"}），
 * 绝不与其它口径混拼。
 */
@Slf4j
@Component
public class NikkeiValuationClient {

    public static final String SOURCE_NIKKEI = "nikkei";
    public static final String WAREHOUSE_SOURCE_NIKKEI = "nikkei-official";
    public static final String INDEX_CODE_N225 = "N225";
    public static final String WAREHOUSE_KEY_N225 = "INDEX:N225";

    static final String PER_MONTH_URL_FMT =
            "https://indexes.nikkei.co.jp/en/nkave/statistics/dataload?list=per&year=%d&month=%d";
    static final String REFERER = "https://indexes.nikkei.co.jp/en/nkave/archives/data?list=per";

    private static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36";

    private static final Pattern TR_PATTERN = Pattern.compile("<tr[^>]*>(.*?)</tr>", Pattern.DOTALL | Pattern.CASE_INSENSITIVE);
    private static final Pattern TD_PATTERN = Pattern.compile("<t[hd][^>]*>(.*?)</t[hd]>", Pattern.DOTALL | Pattern.CASE_INSENSITIVE);
    private static final Pattern TAG_PATTERN = Pattern.compile("<[^>]+>");
    private static final DateTimeFormatter NIKKEI_DATE_FMT =
            DateTimeFormatter.ofPattern("MMM/d/yyyy", Locale.ENGLISH);

    private final RestTemplate restTemplate;

    public NikkeiValuationClient(@Qualifier("marketRestTemplate") RestTemplate restTemplate) {
        this.restTemplate = restTemplate;
    }

    public record DailyPer(
            LocalDate tradeDate,
            BigDecimal marketCapPer,
            BigDecimal indexWeightPer
    ) {}

    /**
     * 拉取指定年月的日经 225 官方日频 PER（按交易日升序）。
     *
     * @throws MarketDataException.MarketDataRateLimitedException 触发限流时原样抛出供上层冷却
     */
    public List<DailyPer> fetchMonth(int year, int month) {
        if (year < 2004 || month < 1 || month > 12) {
            return List.of();
        }
        URI uri = URI.create(String.format(Locale.ROOT, PER_MONTH_URL_FMT, year, month));
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.set("Referer", REFERER);
            headers.set("User-Agent", UA);
            ResponseEntity<byte[]> resp = restTemplate.exchange(
                    uri, HttpMethod.GET, new HttpEntity<>(headers), byte[].class);
            byte[] raw = resp.getBody();
            if (raw == null || raw.length == 0) {
                return List.of();
            }
            return parseMonthlyPerHtml(new String(raw, StandardCharsets.UTF_8));
        } catch (RuntimeException e) {
            if (MarketDataClient.isThrottled(e)) {
                throw new MarketDataException.MarketDataRateLimitedException(
                        "日经指数官网触发限流（" + MarketDataClient.shortReason(e) + "）", e);
            }
            log.debug("拉取日经 225 官方 PER 失败 {}-{}: {}", year, month, MarketDataClient.shortReason(e));
            return List.of();
        }
    }

    /** 解析日经官网月度 HTML 表格为按日期升序排列的官方日频 PER 列表。 */
    static List<DailyPer> parseMonthlyPerHtml(String html) {
        if (html == null || html.isBlank()) {
            return List.of();
        }
        Map<LocalDate, DailyPer> byDate = new LinkedHashMap<>();
        Matcher trMatcher = TR_PATTERN.matcher(html);
        while (trMatcher.find()) {
            String rowHtml = trMatcher.group(1);
            List<String> cells = new ArrayList<>(4);
            Matcher tdMatcher = TD_PATTERN.matcher(rowHtml);
            while (tdMatcher.find()) {
                String clean = TAG_PATTERN.matcher(tdMatcher.group(1)).replaceAll("")
                        .replace("&nbsp;", " ")
                        .trim();
                cells.add(clean);
            }
            if (cells.size() < 3) continue;
            LocalDate date = parseNikkeiDate(cells.get(0));
            if (date == null) continue;
            BigDecimal mcapPer = positiveOrNull(MarketDataClient.parseDecimal(cells.get(1)));
            BigDecimal weightPer = positiveOrNull(MarketDataClient.parseDecimal(cells.get(2)));
            if (weightPer == null && mcapPer == null) continue;
            byDate.put(date, new DailyPer(date, mcapPer, weightPer));
        }
        List<DailyPer> sorted = new ArrayList<>(byDate.values());
        sorted.sort(Comparator.comparing(DailyPer::tradeDate));
        return List.copyOf(sorted);
    }

    static LocalDate parseNikkeiDate(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String trimmed = raw.trim();
        if ("Date".equalsIgnoreCase(trimmed)) return null;
        try {
            return LocalDate.parse(trimmed, NIKKEI_DATE_FMT);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static BigDecimal positiveOrNull(BigDecimal v) {
        return v != null && v.signum() > 0 ? v : null;
    }
}

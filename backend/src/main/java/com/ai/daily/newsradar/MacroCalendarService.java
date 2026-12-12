package com.ai.daily.newsradar;

import com.ai.daily.newsradar.NewsRadarDTO.MacroCalendarEvent;
import com.ai.daily.newsradar.NewsRadarDTO.MacroCalendarResponse;
import com.ai.daily.newsradar.NewsRadarRuleEngine.TargetSpec;
import com.ai.daily.screener.MarketDataClient;
import com.ai.daily.screener.ScreenerCache;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 未来 7 天重磅宏观财经日历服务（ADR-027）。
 *
 * <p>接入华尔街见闻公开宏观日历 JSON（复用独立 {@code wscn-7x24} 冷却桶 + 30 分钟内存缓存），
 * 自动过滤低星级噪音事件，并将剩余高影响宏观日程（美联储议息、中美 CPI/PMI/社融/非农、LPR、重磅峰会）
 * 映射到受影响 ETF 与当前用户的实盘持仓，实现「从被动看新闻升级到事前有准备」。
 */
@Slf4j
@Service
public class MacroCalendarService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final DateTimeFormatter HM_FMT = DateTimeFormatter.ofPattern("HH:mm");
    private static final DateTimeFormatter DT_SEC_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final String WSCN_CAL_URL = "https://api-one-wscn.awtmt.com/apiv1/finance/macrodatas";
    private static final String WSCN_CAL_REFERER = "https://wallstreetcn.com/calendar";
    private static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36";

    private static final Set<String> CORE_COUNTRIES = Set.of("CN", "US", "EU", "EA", "JP", "HK", "GB");
    private static final List<String> HIGH_IMPACT_KEYWORDS = List.of(
            "利率决议", "美联储", "CPI", "PCE", "非农", "PMI", "GDP", "社融", "M2", "LPR",
            "MLF", "社零", "社会消费品零售", "工业增加值", "进出口", "贸易帐", "央行",
            "国务院", "国常会", "政治局", "峰会", "关税", "OPEC", "欧佩克", "原油库存", "初请失业金"
    );

    private static final ObjectMapper MAPPER =
            new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private final RestTemplate restTemplate;
    private final ScreenerCache screenerCache;
    private final Clock clock;

    private volatile CachedCalendar cached;

    record RawCalEvent(
            String id,
            LocalDateTime eventTime,
            String country,
            String countryCode,
            String title,
            int importance,
            String actual,
            String forecast,
            String previous,
            String unit,
            String foresight,
            List<String> affectedCodes,
            List<String> affectedNames
    ) {}

    private record CachedCalendar(LocalDateTime fetchedAt, List<RawCalEvent> events, String note) {}

    public MacroCalendarService(
            @Qualifier("marketRestTemplate") RestTemplate restTemplate,
            ScreenerCache screenerCache) {
        this.restTemplate = restTemplate;
        this.screenerCache = screenerCache;
        this.clock = Clock.system(SHANGHAI);
    }

    /** 获取未来 N 天（默认 7 天）重磅宏观日历并标注命中的用户实盘持仓。 */
    public MacroCalendarResponse upcomingEvents(int days, Map<String, String> userHoldings) {
        int safeDays = Math.max(1, Math.min(14, days));
        LocalDateTime now = LocalDateTime.now(clock);
        CachedCalendar snap = getOrRefresh(now);

        LocalDateTime cutoff = now.plusDays(safeDays);
        List<MacroCalendarEvent> out = new ArrayList<>();
        int holdingHits = 0;

        Set<String> heldCanonical = new LinkedHashSet<>();
        Map<String, String> canonToHoldingName = new java.util.LinkedHashMap<>();
        if (userHoldings != null) {
            for (Map.Entry<String, String> e : userHoldings.entrySet()) {
                heldCanonical.add(e.getKey());
                canonToHoldingName.putIfAbsent(e.getKey(), e.getValue());
                String canon = NewsRadarRuleEngine.canonicalTargetCode(e.getKey(), e.getValue());
                if (canon != null) {
                    heldCanonical.add(canon);
                    canonToHoldingName.putIfAbsent(canon, e.getValue());
                }
            }
        }

        for (RawCalEvent raw : snap.events()) {
            if (raw.eventTime().isBefore(now.minusHours(2)) || raw.eventTime().isAfter(cutoff)) {
                continue;
            }
            List<String> matchedNames = new ArrayList<>();
            for (String code : raw.affectedCodes()) {
                if (heldCanonical.contains(code)) {
                    String hn = canonToHoldingName.get(code);
                    if (hn != null && !matchedNames.contains(hn)) matchedNames.add(hn);
                }
            }
            boolean hit = !matchedNames.isEmpty();
            if (hit) holdingHits++;

            out.add(new MacroCalendarEvent(
                    raw.id(),
                    raw.eventTime().format(DT_FMT),
                    raw.eventTime().toLocalDate().toString(),
                    formatCountdown(raw.eventTime(), now),
                    raw.country(),
                    raw.countryCode(),
                    raw.title(),
                    raw.importance(),
                    raw.actual(),
                    raw.forecast(),
                    raw.previous(),
                    raw.unit(),
                    raw.foresight(),
                    raw.affectedCodes(),
                    raw.affectedNames(),
                    hit,
                    matchedNames));
            if (out.size() >= 24) break;
        }

        return new MacroCalendarResponse(
                now.format(DT_SEC_FMT),
                safeDays,
                out,
                holdingHits,
                snap.note());
    }

    private CachedCalendar getOrRefresh(LocalDateTime now) {
        CachedCalendar cur = cached;
        if (cur != null && cur.fetchedAt().plusMinutes(30).isAfter(now)) {
            return cur;
        }
        synchronized (this) {
            cur = cached;
            if (cur != null && cur.fetchedAt().plusMinutes(30).isAfter(now)) {
                return cur;
            }
            if (screenerCache.inCooldown(NewsRadarCrawlerClient.PROVIDER_WSCN_7X24)) {
                return cur != null ? cur : new CachedCalendar(now, List.of(), "日历源冷却保护中");
            }
            try {
                long startSec = now.minusHours(2).atZone(SHANGHAI).toEpochSecond();
                long endSec = now.plusDays(10).atZone(SHANGHAI).toEpochSecond();
                URI uri = URI.create(WSCN_CAL_URL + "?start=" + startSec + "&end=" + endSec);
                HttpHeaders headers = new HttpHeaders();
                headers.set("Referer", WSCN_CAL_REFERER);
                headers.set("User-Agent", UA);
                ResponseEntity<byte[]> resp = restTemplate.exchange(
                        uri, HttpMethod.GET, new HttpEntity<>(headers), byte[].class);
                String body = resp.getBody() == null ? "" : new String(resp.getBody(), StandardCharsets.UTF_8);
                List<RawCalEvent> parsed = parseWscnCalendarJson(body);
                CachedCalendar fresh = new CachedCalendar(now, parsed, "数据源自华尔街见闻宏观日历（每 30 分钟更新）");
                cached = fresh;
                return fresh;
            } catch (RuntimeException e) {
                log.debug("获取未来 7 天财经日历失败：{}", MarketDataClient.shortReason(e));
                return cur != null ? cur : new CachedCalendar(now, List.of(), "财经日历暂不可达：" + MarketDataClient.shortReason(e));
            }
        }
    }

    static List<RawCalEvent> parseWscnCalendarJson(String jsonText) {
        if (jsonText == null || jsonText.isBlank()) return List.of();
        try {
            JsonNode items = MAPPER.readTree(jsonText).path("data").path("items");
            if (!items.isArray()) return List.of();
            List<RawCalEvent> out = new ArrayList<>();
            Set<String> seen = new LinkedHashSet<>();

            for (JsonNode node : items) {
                String title = node.path("title").asText("").trim();
                if (title.isEmpty()) continue;
                int imp = node.path("importance").asInt(1);
                String country = node.path("country").asText("").trim();
                String countryId = node.path("country_id").asText("").trim().toUpperCase(Locale.ROOT);
                long epoch = node.path("public_date").asLong(0L);
                if (epoch <= 0) continue;
                LocalDateTime dt = LocalDateTime.ofInstant(Instant.ofEpochSecond(epoch), SHANGHAI);

                boolean isCoreCountry = CORE_COUNTRIES.contains(countryId)
                        || country.contains("中国") || country.contains("美国") || country.contains("欧元区");
                boolean keyEvent = containsKeyword(title);
                // 仅保留：3星以上核心事件，或核心经济体2星以上的重磅指标/政策事件
                if (imp < 3 && !(imp >= 2 && isCoreCountry && keyEvent)) {
                    continue;
                }
                String dedupKey = dt.toLocalDate() + "|" + title;
                if (!seen.add(dedupKey)) continue;

                List<String> codes = inferAffectedEtfs(countryId, country, title);
                List<String> names = new ArrayList<>();
                for (String c : codes) {
                    TargetSpec s = NewsRadarRuleEngine.findTarget(c);
                    if (s != null) names.add(s.name());
                }

                String foresight = cleanForesight(node.path("foresight").asText(""));
                out.add(new RawCalEvent(
                        node.path("id").asText(String.valueOf(dedupKey.hashCode())),
                        dt,
                        country.isEmpty() ? "全球" : country,
                        countryId,
                        title,
                        imp,
                        node.path("actual").asText("").trim(),
                        node.path("forecast").asText("").trim(),
                        node.path("previous").asText("").trim(),
                        node.path("unit").asText("").trim(),
                        foresight,
                        codes,
                        names));
            }
            out.sort(Comparator.comparing(RawCalEvent::eventTime)
                    .thenComparing(Comparator.comparingInt(RawCalEvent::importance).reversed()));
            return out;
        } catch (Exception e) {
            log.warn("解析财经日历 JSON 失败：{}", e.getMessage());
            return List.of();
        }
    }

    static List<String> inferAffectedEtfs(String countryId, String country, String title) {
        Set<String> codes = new LinkedHashSet<>();
        String combined = (country + " " + title).toUpperCase(Locale.ROOT);
        boolean isCn = "CN".equals(countryId) || country.contains("中国");
        boolean isUs = "US".equals(countryId) || country.contains("美国") || combined.contains("美联储");

        if (isUs && (combined.contains("CPI") || combined.contains("PCE") || combined.contains("非农")
                || combined.contains("利率") || combined.contains("美联储") || combined.contains("失业"))) {
            codes.addAll(List.of("518880", "513100", "513500", "513180", "513050"));
        } else if (isUs) {
            codes.addAll(List.of("513100", "513500", "518880"));
        }

        if (isCn) {
            codes.add("510300");
            if (combined.contains("LPR") || combined.contains("降准") || combined.contains("降息") || combined.contains("社融") || combined.contains("M2")) {
                codes.addAll(List.of("512000", "159253", "512200", "159915"));
            }
            if (combined.contains("消费") || combined.contains("零售") || combined.contains("CPI")) {
                codes.add("159672");
            }
            if (combined.contains("PMI") || combined.contains("工业")) {
                codes.add("510500");
            }
            if (combined.contains("地产") || combined.contains("房价") || combined.contains("楼市")) {
                codes.add("512200");
            }
        }

        if (combined.contains("峰会") || combined.contains("关税") || combined.contains("贸易")) {
            codes.addAll(List.of("510300", "513050", "513180", "518880"));
        }
        if (combined.contains("原油") || combined.contains("OPEC") || combined.contains("欧佩克")) {
            codes.add("159981");
        }
        if (codes.isEmpty()) {
            codes.add("510300");
            codes.add("518880");
        }
        return codes.stream().limit(5).toList();
    }

    private static boolean containsKeyword(String title) {
        for (String k : HIGH_IMPACT_KEYWORDS) {
            if (title.contains(k)) return true;
        }
        return false;
    }

    private static String cleanForesight(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String s = raw.replaceAll("<[^>]*>", "").replaceAll("\\s+", " ").trim();
        return s.length() <= 180 ? s : s.substring(0, 179) + "…";
    }

    private static String formatCountdown(LocalDateTime eventTime, LocalDateTime now) {
        if (eventTime.isBefore(now)) return "刚刚公布";
        LocalDate today = now.toLocalDate();
        LocalDate evDay = eventTime.toLocalDate();
        long dayDiff = ChronoUnit.DAYS.between(today, evDay);
        String hm = eventTime.format(HM_FMT);
        if (dayDiff == 0) {
            return (eventTime.getHour() >= 18 ? "今晚 " : "今日 ") + hm;
        }
        if (dayDiff == 1) return "明天 " + hm;
        if (dayDiff == 2) return "后天 " + hm;
        return dayDiff + " 天后 (" + evDay.toString().substring(5) + " " + hm + ")";
    }
}

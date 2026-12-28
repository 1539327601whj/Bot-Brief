package com.ai.daily.newsradar;

import com.ai.daily.newsradar.MacroCalendarRepository.StoredCalendarRow;
import com.ai.daily.newsradar.MacroCalendarRepository.SupervisionCounts;
import com.ai.daily.newsradar.MacroCalendarRuleEngine.EvidenceNews;
import com.ai.daily.newsradar.NewsRadarDTO.MacroCalendarEvent;
import com.ai.daily.newsradar.NewsRadarDTO.MacroCalendarResponse;
import com.ai.daily.newsradar.NewsRadarRuleEngine.TargetSpec;
import com.ai.daily.screener.MarketDataClient;
import com.ai.daily.screener.ScreenerCache;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import java.net.URI;
import java.net.URLEncoder;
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
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 未来 7 天重磅宏观财经日历服务（ADR-027 / ADR-032）。
 *
 * <p>接入华尔街见闻公开宏观日历 JSON（复用独立 {@code wscn-7x24} 冷却桶 + 30 分钟内存缓存），
 * 自动过滤低星级噪音事件，将未来与历史高影响宏观日程落库至 {@code macro_calendar_event}：
 * <ul>
 *   <li>「事前预警」严格仅展示<b>未来尚未发生且未公布</b>的大事件，并标注命中的用户实盘持仓；</li>
 *   <li>透出近 14 天已发生重大事件的监督统计，供前端红框入口一键回看事件结果与 ETF 利好/利空拆解。</li>
 * </ul>
 */
@Slf4j
@Service
public class MacroCalendarService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final DateTimeFormatter HM_FMT = DateTimeFormatter.ofPattern("HH:mm");
    private static final DateTimeFormatter DT_SEC_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final String WSCN_CAL_URL = "https://api-one-wscn.awtmt.com/apiv1/finance/macrodatas";
    private static final String WSCN_ARTICLE_SEARCH_URL = "https://api-one-wscn.awtmt.com/apiv1/search/article";
    private static final String WSCN_CAL_REFERER = "https://wallstreetcn.com/calendar";
    private static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36";

    private static final Set<String> CORE_COUNTRIES = Set.of("CN", "CH", "US", "EU", "EA", "JP", "HK", "GB");
    private static final List<String> HIGH_IMPACT_KEYWORDS = List.of(
            "利率决议", "利率决策", "美联储", "CPI", "PCE", "非农", "PMI", "GDP", "社融", "社会融资", "M2", "LPR",
            "MLF", "社零", "社会消费品零售", "工业增加值", "进出口", "出口", "进口", "贸易帐", "央行",
            "国务院", "国常会", "政治局", "经济工作会议", "峰会", "关税", "OPEC", "欧佩克", "原油库存", "初请失业金"
    );

    private static final ObjectMapper MAPPER =
            new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private final RestTemplate restTemplate;
    private final ScreenerCache screenerCache;
    @Nullable
    private final MacroCalendarRepository calendarRepository;
    private final Clock clock;

    private volatile CachedCalendar cached;

    record RawCalEvent(
            String id,
            String eventKey,
            String calendarType,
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

    record CachedCalendar(LocalDateTime fetchedAt, List<RawCalEvent> events, String note) {}

    @Autowired
    public MacroCalendarService(
            @Qualifier("marketRestTemplate") RestTemplate restTemplate,
            ScreenerCache screenerCache,
            @Nullable MacroCalendarRepository calendarRepository) {
        this(restTemplate, screenerCache, calendarRepository, Clock.system(SHANGHAI));
    }

    public MacroCalendarService(
            RestTemplate restTemplate,
            ScreenerCache screenerCache) {
        this(restTemplate, screenerCache, null, Clock.system(SHANGHAI));
    }

    MacroCalendarService(
            RestTemplate restTemplate,
            ScreenerCache screenerCache,
            @Nullable MacroCalendarRepository calendarRepository,
            Clock clock) {
        this.restTemplate = restTemplate;
        this.screenerCache = screenerCache;
        this.calendarRepository = calendarRepository;
        this.clock = clock;
    }

    /** 获取未来 N 天（默认 7 天）重磅宏观日历：严格仅展示未来尚未发生的重大事件，并附带已发生监督计数。 */
    public MacroCalendarResponse upcomingEvents(int days, Map<String, String> userHoldings) {
        int safeDays = Math.max(1, Math.min(14, days));
        LocalDateTime now = LocalDateTime.now(clock);
        CachedCalendar snap = getOrRefresh(now, 14, false);

        LocalDateTime cutoff = now.plusDays(safeDays);
        List<MacroCalendarEvent> out = new ArrayList<>();
        int holdingHits = 0;

        Set<String> heldCanonical = new LinkedHashSet<>();
        Map<String, String> canonToHoldingName = new LinkedHashMap<>();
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

        List<RawCalEvent> sourceEvents = snap.events();
        // 若外源暂不可达，降级读取本地库中已落库的未来日程
        if (sourceEvents.isEmpty() && calendarRepository != null) {
            try {
                sourceEvents = calendarRepository.findUpcoming(now, cutoff, 30).stream()
                        .map(MacroCalendarService::fromStoredRow)
                        .toList();
            } catch (Exception e) {
                log.debug("从本地日历库回退未来日程跳过：{}", e.getMessage());
            }
        }

        int fallbackOccurred = 0;
        for (RawCalEvent raw : sourceEvents) {
            boolean alreadyOccurred = !raw.eventTime().isAfter(now)
                    || (raw.actual() != null && !raw.actual().isBlank());
            if (alreadyOccurred) {
                if (!raw.eventTime().isBefore(now.minusDays(14))) {
                    fallbackOccurred++;
                }
                continue;
            }
            if (raw.eventTime().isAfter(cutoff)) {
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

        int occurredCount = fallbackOccurred;
        int settledCount = 0;
        int pendingCount = fallbackOccurred;
        String lastMonitoredAt = null;
        if (calendarRepository != null) {
            try {
                SupervisionCounts counts = calendarRepository.countOccurredSummary(now.minusDays(14), now);
                if (counts != null) {
                    occurredCount = Math.max(counts.occurredCount(), fallbackOccurred);
                    settledCount = counts.settledCount();
                    pendingCount = counts.pendingResultCount();
                    lastMonitoredAt = counts.lastMonitoredAt() == null ? null : counts.lastMonitoredAt().format(DT_FMT);
                }
            } catch (Exception e) {
                log.debug("统计已发生财经日程数跳过：{}", e.getMessage());
            }
        }

        return new MacroCalendarResponse(
                now.format(DT_SEC_FMT),
                safeDays,
                out,
                holdingHits,
                snap.note(),
                occurredCount,
                settledCount,
                pendingCount,
                lastMonitoredAt);
    }

    /** 拉取并缓存 [now - lookbackDays, now + 10d] 的重磅宏观日历原始条目（供事后监督引擎共用）。 */
    CachedCalendar getOrRefresh(LocalDateTime now, int lookbackDays, boolean forceRefresh) {
        int safeLookback = Math.max(7, Math.min(30, lookbackDays));
        CachedCalendar cur = cached;
        if (!forceRefresh && cur != null && cur.fetchedAt().plusMinutes(30).isAfter(now)) {
            return cur;
        }
        synchronized (this) {
            cur = cached;
            if (!forceRefresh && cur != null && cur.fetchedAt().plusMinutes(30).isAfter(now)) {
                return cur;
            }
            if (screenerCache.inCooldown(NewsRadarCrawlerClient.PROVIDER_WSCN_7X24)) {
                return cur != null ? cur : new CachedCalendar(now, List.of(), "日历源冷却保护中");
            }
            try {
                long startSec = now.minusDays(safeLookback).atZone(SHANGHAI).toEpochSecond();
                long endSec = now.plusDays(10).atZone(SHANGHAI).toEpochSecond();
                URI uri = URI.create(WSCN_CAL_URL + "?start=" + startSec + "&end=" + endSec);
                HttpHeaders headers = new HttpHeaders();
                headers.set("Referer", WSCN_CAL_REFERER);
                headers.set("User-Agent", UA);
                ResponseEntity<byte[]> resp = restTemplate.exchange(
                        uri, HttpMethod.GET, new HttpEntity<>(headers), byte[].class);
                String body = resp.getBody() == null ? "" : new String(resp.getBody(), StandardCharsets.UTF_8);
                List<RawCalEvent> parsed = parseWscnCalendarJson(body);
                CachedCalendar fresh = new CachedCalendar(now, parsed, "数据源自华尔街见闻宏观日历（每 30 分钟同步，事后自动监督追踪）");
                cached = fresh;
                // 仅在缓存过期真正拉到新日历时写库，避免每次 GET /calendar 重复执行批量 UPSERT
                syncRawEventsToRepo(parsed, now);
                return fresh;
            } catch (RuntimeException e) {
                log.debug("获取财经日历失败：{}", MarketDataClient.shortReason(e));
                return cur != null ? cur : new CachedCalendar(now, List.of(), "财经日历暂不可达：" + MarketDataClient.shortReason(e));
            }
        }
    }

    /** 将拉取到的日程幂等写入持久化库，建立「事前预警 → 事后监督」连续档案。 */
    int syncRawEventsToRepo(List<RawCalEvent> rawEvents, LocalDateTime now) {
        if (calendarRepository == null || rawEvents == null || rawEvents.isEmpty()) return 0;
        int upserted = 0;
        for (RawCalEvent raw : rawEvents) {
            try {
                boolean occurred = !raw.eventTime().isAfter(now)
                        || (raw.actual() != null && !raw.actual().isBlank());
                String initStatus = occurred
                        ? MacroCalendarRepository.STATUS_PENDING_RESULT
                        : MacroCalendarRepository.STATUS_UPCOMING;
                calendarRepository.upsertCalendarEvent(
                        raw.eventKey(),
                        raw.id(),
                        raw.calendarType(),
                        raw.eventTime(),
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
                        initStatus);
                upserted++;
            } catch (Exception e) {
                log.debug("同步日程入库跳过 key={}: {}", raw.eventKey(), e.getMessage());
            }
        }
        return upserted;
    }

    /**
     * 针对已发生且本地快讯库暂无命中的重磅事件（如海外财报、高层会议、峰会），
     * 温和检索华尔街见闻公开文章接口以获取权威落地结果（严格校验发布时间在 [T-6h, T+72h] 窗口内，失败不重试）。
     */
    List<EvidenceNews> searchWscnArticleEvidence(StoredCalendarRow event) {
        if (event == null || screenerCache.inCooldown(NewsRadarCrawlerClient.PROVIDER_WSCN_7X24)) {
            return List.of();
        }
        String query = MacroCalendarRuleEngine.buildSearchQuery(event.country(), event.title());
        if (query == null || query.isBlank()) return List.of();

        try {
            String encoded = URLEncoder.encode(query, StandardCharsets.UTF_8);
            URI uri = URI.create(WSCN_ARTICLE_SEARCH_URL + "?query=" + encoded + "&limit=4");
            HttpHeaders headers = new HttpHeaders();
            headers.set("Referer", "https://wallstreetcn.com/");
            headers.set("User-Agent", UA);
            ResponseEntity<byte[]> resp = restTemplate.exchange(
                    uri, HttpMethod.GET, new HttpEntity<>(headers), byte[].class);
            String body = resp.getBody() == null ? "" : new String(resp.getBody(), StandardCharsets.UTF_8);
            return parseWscnArticleSearchJson(body, event);
        } catch (RuntimeException e) {
            log.debug("检索华尔街见闻事件报道跳过 title={} reason={}", event.title(), MarketDataClient.shortReason(e));
            return List.of();
        }
    }

    static List<EvidenceNews> parseWscnArticleSearchJson(String jsonText, StoredCalendarRow event) {
        if (jsonText == null || jsonText.isBlank() || event == null) return List.of();
        try {
            JsonNode items = MAPPER.readTree(jsonText).path("data").path("items");
            if (!items.isArray()) return List.of();

            LocalDateTime winStart = event.eventTime().minusHours(6);
            LocalDateTime winEnd = event.eventTime().plusHours(72);
            List<String> terms = MacroCalendarRuleEngine.extractMatchTerms(event.country(), event.title());
            List<EvidenceNews> out = new ArrayList<>();

            for (JsonNode n : items) {
                long epoch = n.path("display_time").asLong(0L);
                if (epoch <= 0) continue;
                LocalDateTime pubAt = LocalDateTime.ofInstant(Instant.ofEpochSecond(epoch), SHANGHAI);
                if (pubAt.isBefore(winStart) || pubAt.isAfter(winEnd)) continue;

                String title = stripHtml(n.path("title").asText(""));
                if (title.isBlank()) continue;
                String content = stripHtml(n.path("content").asText(""));
                if (content.isBlank()) content = stripHtml(n.path("content_short").asText(""));
                String url = n.path("uri").asText("").trim();

                // 至少命中一个核心关键词，避免无关热门文章混入
                String hay = (title + " " + content).toUpperCase(Locale.ROOT);
                boolean hit = terms.isEmpty() || terms.stream()
                        .filter(t -> !List.of("中国", "美国", "欧元区", "日本", "香港").contains(t))
                        .anyMatch(t -> hay.contains(t.toUpperCase(Locale.ROOT)));
                if (!hit) continue;

                out.add(new EvidenceNews(
                        title,
                        content.isBlank() ? title : content,
                        "华尔街见闻报道",
                        pubAt,
                        url.isBlank() ? null : url,
                        "报道核验"));
                if (out.size() >= 2) break;
            }
            return out;
        } catch (Exception e) {
            return List.of();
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

                String wscnId = node.path("id").asText("").trim();
                String calType = node.path("calendar_type").asText("").trim().toUpperCase(Locale.ROOT);
                String actual = node.path("actual").asText("").trim();
                String forecast = node.path("forecast").asText("").trim();
                String previous = node.path("previous").asText("").trim();
                if (calType.isEmpty()) {
                    calType = (!actual.isEmpty() || !forecast.isEmpty() || !previous.isEmpty()) ? "FD" : "FE";
                }
                String eventKey = MacroCalendarRuleEngine.buildEventKey(wscnId, dt, title);
                String foresight = cleanForesight(node.path("foresight").asText(""));
                out.add(new RawCalEvent(
                        wscnId.isEmpty() ? String.valueOf(dedupKey.hashCode()) : wscnId,
                        eventKey,
                        calType,
                        dt,
                        country.isEmpty() ? "全球" : country,
                        countryId,
                        title,
                        imp,
                        actual,
                        forecast,
                        previous,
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
        return MacroCalendarRuleEngine.inferAffectedEtfs(countryId, country, title);
    }

    private static RawCalEvent fromStoredRow(StoredCalendarRow r) {
        List<String> codes = (r.affectedCodes() != null && !r.affectedCodes().isEmpty())
                ? r.affectedCodes()
                : inferAffectedEtfs(r.countryCode(), r.country(), r.title());
        List<String> names = new ArrayList<>();
        for (String c : codes) {
            TargetSpec s = NewsRadarRuleEngine.findTarget(c);
            if (s != null) names.add(s.name());
        }
        return new RawCalEvent(
                r.wscnId() != null && !r.wscnId().isBlank() ? r.wscnId() : r.eventKey(),
                r.eventKey(),
                r.calendarType(),
                r.eventTime(),
                r.country(),
                r.countryCode(),
                r.title(),
                r.importance(),
                r.actual(),
                r.forecast(),
                r.previous(),
                r.unit(),
                r.foresight(),
                codes,
                names);
    }

    private static boolean containsKeyword(String title) {
        for (String k : HIGH_IMPACT_KEYWORDS) {
            if (title.contains(k)) return true;
        }
        return false;
    }

    private static String cleanForesight(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String s = stripHtml(raw);
        return s.length() <= 320 ? s : s.substring(0, 319) + "…";
    }

    private static String stripHtml(String raw) {
        if (raw == null || raw.isBlank()) return "";
        return raw.replaceAll("<[^>]*>", "").replaceAll("\\s+", " ").trim();
    }

    private static String formatCountdown(LocalDateTime eventTime, LocalDateTime now) {
        if (!eventTime.isAfter(now)) return "即将公布";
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

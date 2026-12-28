package com.ai.daily.portfolio;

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
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 巨潮资讯网（CNINFO）官方一手上市公司公告客户端（独立冷却桶 {@code cninfo-ann}，ADR-034）。
 *
 * <p>严格遵循低频定向原则：绝不扫描全市场 5,000 只个股，仅针对用户持仓个股、云端自选股及持仓 ETF 核心前排成分股拉取最近 30 天一手公告，
 * 遇到限流立即进入冷却保护，绝不重试，绝不连累行情主链。
 */
@Slf4j
@Component
public class CninfoAnnouncementClient {

    public static final String PROVIDER_CNINFO = "cninfo-ann";
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36";
    private static final String ORG_QUERY_URL = "https://www.cninfo.com.cn/new/information/topSearch/query";
    private static final String ANN_QUERY_URL = "https://www.cninfo.com.cn/new/hisAnnouncement/query";
    private static final String PDF_HOST = "https://static.cninfo.com.cn/";

    private static final ObjectMapper MAPPER =
            new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private final RestTemplate restTemplate;
    private final ScreenerCache screenerCache;
    private final Map<String, OrgInfo> orgCache = new ConcurrentHashMap<>();

    public record OrgInfo(String code, String orgId, String column, String name) {}

    public record RawAnnouncement(
            String announcementId,
            String secCode,
            String secName,
            String title,
            LocalDateTime publishTime,
            String pdfUrl
    ) {}

    public CninfoAnnouncementClient(
            @Qualifier("marketRestTemplate") RestTemplate restTemplate,
            ScreenerCache screenerCache) {
        this.restTemplate = restTemplate;
        this.screenerCache = screenerCache;
    }

    /** 拉取单只 6 位 A 股最近 {@code days} 天的巨潮官方公告（最多 {@code limit} 条）。 */
    public List<RawAnnouncement> fetchStockAnnouncements(String stockCode, int days, int limit) {
        if (stockCode == null || !stockCode.trim().matches("^(00|30|60|68|83|87|92)\\d{4}$")) {
            return List.of();
        }
        if (screenerCache.inCooldown(PROVIDER_CNINFO)) {
            return List.of();
        }
        String code = stockCode.trim();
        try {
            OrgInfo org = resolveOrgInfo(code);
            if (org == null) return List.of();

            LocalDate today = LocalDate.now(SHANGHAI);
            LocalDate from = today.minusDays(Math.max(7, Math.min(90, days)));
            int size = Math.max(5, Math.min(20, limit));
            String stockParam = URLEncoder.encode(org.code() + "," + org.orgId(), StandardCharsets.UTF_8);
            String seDate = URLEncoder.encode(from + "~" + today, StandardCharsets.UTF_8);

            String form = "pageNum=1&pageSize=" + size
                    + "&column=" + org.column()
                    + "&tabName=fulltext&plate=&stock=" + stockParam
                    + "&searchkey=&secid=&category=&trade=&seDate=" + seDate
                    + "&sortName=&sortType=&isHLtitle=false";

            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);
            headers.set("User-Agent", UA);
            headers.set("Referer", "https://www.cninfo.com.cn/");

            ResponseEntity<byte[]> resp = restTemplate.exchange(
                    URI.create(ANN_QUERY_URL), HttpMethod.POST, new HttpEntity<>(form, headers), byte[].class);
            byte[] raw = resp.getBody();
            if (raw == null || raw.length == 0) return List.of();
            return parseAnnouncementsJson(new String(raw, StandardCharsets.UTF_8), code, org.name());
        } catch (RuntimeException e) {
            if (isThrottled(e)) {
                screenerCache.enterCooldown(PROVIDER_CNINFO);
            }
            log.debug("巨潮公告拉取跳过 code={}: {}", code, MarketDataClient.shortReason(e));
            return List.of();
        }
    }

    private OrgInfo resolveOrgInfo(String code) {
        OrgInfo cached = orgCache.get(code);
        if (cached != null) return cached;

        HttpHeaders headers = new HttpHeaders();
        headers.set("User-Agent", UA);
        headers.set("Referer", "https://www.cninfo.com.cn/");
        URI uri = URI.create(ORG_QUERY_URL + "?keyWord=" + code + "&maxNum=5");
        ResponseEntity<byte[]> resp = restTemplate.exchange(
                uri, HttpMethod.POST, new HttpEntity<>(headers), byte[].class);
        byte[] raw = resp.getBody();
        if (raw == null || raw.length == 0) return null;
        OrgInfo parsed = parseOrgSearchJson(new String(raw, StandardCharsets.UTF_8), code);
        if (parsed != null) {
            if (orgCache.size() >= 500) orgCache.clear();
            orgCache.put(code, parsed);
        }
        return parsed;
    }

    static OrgInfo parseOrgSearchJson(String jsonText, String targetCode) {
        if (jsonText == null || jsonText.isBlank()) return null;
        try {
            JsonNode arr = MAPPER.readTree(jsonText);
            if (!arr.isArray()) return null;
            for (JsonNode n : arr) {
                String code = n.path("code").asText("").trim();
                String orgId = n.path("orgId").asText("").trim();
                if (!targetCode.equals(code) || orgId.isEmpty()) continue;
                String zwjc = n.path("zwjc").asText(code).trim();
                String col = code.startsWith("6") ? "sse" : (code.startsWith("8") || code.startsWith("9") ? "bj" : "szse");
                return new OrgInfo(code, orgId, col, zwjc);
            }
        } catch (Exception e) {
            log.debug("解析巨潮 orgId 响应失败：{}", e.getMessage());
        }
        return null;
    }

    static List<RawAnnouncement> parseAnnouncementsJson(String jsonText, String fallbackCode, String fallbackName) {
        if (jsonText == null || jsonText.isBlank()) return List.of();
        try {
            JsonNode list = MAPPER.readTree(jsonText).path("announcements");
            if (!list.isArray()) return List.of();
            List<RawAnnouncement> out = new ArrayList<>();
            for (JsonNode n : list) {
                String annId = n.path("announcementId").asText("").trim();
                String title = n.path("announcementTitle").asText("").replaceAll("<[^>]*>", "").trim();
                if (annId.isEmpty() || title.isEmpty()) continue;
                String secCode = n.path("secCode").asText(fallbackCode).trim();
                String secName = n.path("secName").asText(fallbackName == null ? secCode : fallbackName).trim();
                long tsMs = n.path("announcementTime").asLong(0L);
                LocalDateTime pub = tsMs > 0
                        ? LocalDateTime.ofInstant(Instant.ofEpochMilli(tsMs), SHANGHAI)
                        : LocalDateTime.now(SHANGHAI);
                String adjunct = n.path("adjunctUrl").asText("").trim();
                String pdf = adjunct.isEmpty() ? null : (adjunct.startsWith("http") ? adjunct : PDF_HOST + adjunct);
                out.add(new RawAnnouncement(annId, secCode, secName, title, pub, pdf));
            }
            return out;
        } catch (Exception e) {
            log.warn("解析巨潮公告列表 JSON 失败：{}", e.getMessage());
            return List.of();
        }
    }

    private static boolean isThrottled(Throwable err) {
        Throwable cur = err;
        for (int depth = 0; cur != null && depth < 6; depth++, cur = cur.getCause()) {
            if (cur instanceof org.springframework.web.client.HttpStatusCodeException hse) {
                int code = hse.getStatusCode().value();
                if (code == 429 || code == 403 || code == 418) return true;
            }
        }
        return false;
    }
}

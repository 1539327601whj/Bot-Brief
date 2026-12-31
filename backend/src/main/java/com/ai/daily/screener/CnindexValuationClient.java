package com.ai.daily.screener;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 国证指数官网（{@code www.cnindex.com.cn}）免费官方全量指数估值客户端。
 *
 * <p>一次请求拉取全部 1,400+ 只国证/深证/创业板系列指数的最新收盘滚动市盈率（{@code peDynamic}，官网列名「PE(滚动)」）、
 * 静态市盈率（{@code peStatic}）与市净率（{@code pb}），并向 {@code /index/queryDay} 核对官方数据交易日。
 *
 * <p>国证官网当前仅公开当日全量估值快照，不提供历史 PE 下载；调用方把每日官方快照按同源口径落入
 * {@code md_valuation_daily}（{@code source = "cnindex-official"}），绝不与中证/蛋卷跨源拼接。
 */
@Slf4j
@Component
public class CnindexValuationClient {

    public static final String SOURCE_CNINDEX = "cnindex";
    public static final String WAREHOUSE_SOURCE_CNINDEX = "cnindex-official";

    static final String INDEX_LIST_URL =
            "https://www.cnindex.com.cn/index/indexList?channelCode=-1&rows=2000&pageNum=1";
    static final String QUERY_DAY_URL =
            "https://www.cnindex.com.cn/index/queryDay";
    static final String SAMPLE_DETAIL_URL =
            "https://www.cnindex.com.cn/sample-detail/detail?indexcode=";
    static final String REFERER = "https://www.cnindex.com.cn/module/index-series.html?act_menu=1";

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36";

    private static final ObjectMapper MAPPER =
            new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private final RestTemplate restTemplate;

    public CnindexValuationClient(@Qualifier("marketRestTemplate") RestTemplate restTemplate) {
        this.restTemplate = restTemplate;
    }

    public record IndexValuation(
            String indexCode,
            String indexName,
            String fullName,
            BigDecimal peDynamic,
            BigDecimal peStatic,
            BigDecimal pb,
            BigDecimal closePoint,
            LocalDate tradeDate
    ) {}

    /**
     * 拉取国证官网全量指数当日估值目录（按大写指数代码索引）。
     *
     * @throws MarketDataException.MarketDataRateLimitedException 触发官网限流时原样抛出供上层冷却
     */
    public Map<String, IndexValuation> fetchCatalog() {
        LocalDate tradeDate = fetchQueryDayQuietly();
        Map<String, Object> body = getJson(URI.create(INDEX_LIST_URL));
        return parseCatalog(body, tradeDate);
    }

    /**
     * 拉取国证指数官网最新前 N 大 A 股成分股权重（{@code /sample-detail/detail?indexcode={code}}）。
     * 触发限流时向上抛 {@link MarketDataException.MarketDataRateLimitedException}，其余异常温和返回空列表。
     */
    public List<OffPoolIndexClient.ConstituentWeight> fetchTopConstituents(String indexCode, int limit) {
        String code = indexCode == null ? "" : indexCode.trim().toUpperCase(Locale.ROOT);
        if (!code.matches("[0-9A-Z]{6}")) {
            return List.of();
        }
        try {
            Map<String, Object> body = getJson(URI.create(SAMPLE_DETAIL_URL + code));
            return parseTopConstituents(body, limit);
        } catch (MarketDataException.MarketDataRateLimitedException e) {
            throw e;
        } catch (RuntimeException e) {
            log.debug("拉取国证指数成分权重跳过 code={}: {}", code, MarketDataClient.shortReason(e));
            return List.of();
        }
    }

    /** 解析国证 {@code /sample-detail/detail} 中的 A 股成分股权重（按权重降序取前 {@code limit} 只，纯函数可单测）。 */
    @SuppressWarnings("unchecked")
    static List<OffPoolIndexClient.ConstituentWeight> parseTopConstituents(Map<String, Object> body, int limit) {
        if (body == null) return List.of();
        Object dataObj = body.get("data");
        if (!(dataObj instanceof Map<?, ?> dataMap)) return List.of();
        Object rowsObj = dataMap.get("rows");
        if (!(rowsObj instanceof List<?> rows) || rows.isEmpty()) return List.of();
        int safeLimit = Math.max(1, Math.min(limit, 20));
        Map<String, OffPoolIndexClient.ConstituentWeight> byCode = new LinkedHashMap<>();
        for (Object item : rows) {
            if (!(item instanceof Map<?, ?> rawMap)) continue;
            Map<String, Object> row = (Map<String, Object>) rawMap;
            String secCode = text(row.get("seccode"));
            if (secCode == null || !secCode.matches("\\d{6}")) continue;
            BigDecimal weight = positiveOrNull(MarketDataClient.dec(row.get("weight")));
            if (weight == null) continue;
            LocalDate tradeDate = null;
            String dateStr = text(row.get("dateStr"));
            if (dateStr != null && dateStr.length() >= 10 && dateStr.substring(0, 10).matches("\\d{4}-\\d{2}-\\d{2}")) {
                try {
                    tradeDate = LocalDate.parse(dateStr.substring(0, 10));
                } catch (RuntimeException ignored) {
                    tradeDate = null;
                }
            }
            byCode.putIfAbsent(secCode, new OffPoolIndexClient.ConstituentWeight(
                    secCode, text(row.get("secname")), weight, tradeDate));
        }
        return byCode.values().stream()
                .sorted(java.util.Comparator.comparing(OffPoolIndexClient.ConstituentWeight::weightPct).reversed())
                .limit(safeLimit)
                .toList();
    }

    private LocalDate fetchQueryDayQuietly() {
        try {
            Map<String, Object> body = getJson(URI.create(QUERY_DAY_URL));
            LocalDate parsed = parseQueryDay(body);
            if (parsed != null) {
                return parsed;
            }
        } catch (MarketDataException.MarketDataRateLimitedException e) {
            throw e;
        } catch (RuntimeException e) {
            log.debug("读取国证官网交易日失败，将回退至最近自然日: {}", MarketDataClient.shortReason(e));
        }
        return LocalDate.now(SHANGHAI);
    }

    private Map<String, Object> getJson(URI uri) {
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.set("Referer", REFERER);
            headers.set("User-Agent", UA);
            ResponseEntity<byte[]> resp = restTemplate.exchange(
                    uri, HttpMethod.GET, new HttpEntity<>(headers), byte[].class);
            byte[] raw = resp.getBody();
            if (raw == null || raw.length == 0) {
                return Map.of();
            }
            String text = new String(raw, StandardCharsets.UTF_8);
            return MAPPER.readValue(text, new TypeReference<Map<String, Object>>() {});
        } catch (RuntimeException e) {
            if (MarketDataClient.isThrottled(e)) {
                throw new MarketDataException.MarketDataRateLimitedException(
                        "国证指数官网触发限流（" + MarketDataClient.shortReason(e) + "）", e);
            }
            throw e;
        } catch (Exception e) {
            throw new MarketDataException("解析国证指数官网 JSON 失败", e);
        }
    }

    /**
     * 解析 {@code /index/queryDay} 返回的 UTC ISO 时间戳（如 {@code 2026-12-23T16:00:00.000+00:00}）
     * 为上海时区交易日（{@code 2026-12-24}）。
     */
    static LocalDate parseQueryDay(Map<String, Object> body) {
        if (body == null) return null;
        Object raw = body.get("data");
        if (raw == null) return null;
        String s = String.valueOf(raw).trim();
        if (s.isEmpty()) return null;
        try {
            return OffsetDateTime.parse(s).atZoneSameInstant(SHANGHAI).toLocalDate();
        } catch (Exception ignored) {
            try {
                return Instant.parse(s).atZone(SHANGHAI).toLocalDate();
            } catch (Exception ignored2) {
                if (s.length() >= 10 && s.substring(0, 10).matches("\\d{4}-\\d{2}-\\d{2}")) {
                    return LocalDate.parse(s.substring(0, 10));
                }
                return null;
            }
        }
    }

    @SuppressWarnings("unchecked")
    static Map<String, IndexValuation> parseCatalog(Map<String, Object> body, LocalDate tradeDate) {
        if (body == null) return Map.of();
        Object dataObj = body.get("data");
        if (!(dataObj instanceof Map<?, ?> dataMap)) return Map.of();
        Object rowsObj = dataMap.get("rows");
        if (!(rowsObj instanceof List<?> rows) || rows.isEmpty()) return Map.of();

        LocalDate refDate = tradeDate == null ? LocalDate.now(SHANGHAI) : tradeDate;
        Map<String, IndexValuation> out = new LinkedHashMap<>(rows.size());
        for (Object item : rows) {
            if (!(item instanceof Map<?, ?> rawMap)) continue;
            Map<String, Object> row = (Map<String, Object>) rawMap;
            String code = text(row.get("indexcode"));
            if (code == null) continue;
            String normCode = code.toUpperCase(Locale.ROOT);
            String name = text(row.get("indexname"));
            String fullName = text(row.get("indexfullcname"));
            BigDecimal peDynamic = positiveOrNull(MarketDataClient.dec(row.get("peDynamic")));
            BigDecimal peStatic = positiveOrNull(MarketDataClient.dec(row.get("peStatic")));
            BigDecimal pb = positiveOrNull(MarketDataClient.dec(row.get("pb")));
            BigDecimal closePoint = positiveOrNull(MarketDataClient.dec(row.get("closeingPoint")));
            out.put(normCode, new IndexValuation(
                    normCode,
                    name == null ? normCode : name,
                    fullName == null ? (name == null ? normCode : name) : fullName,
                    peDynamic,
                    peStatic,
                    pb,
                    closePoint,
                    refDate));
        }
        return Map.copyOf(out);
    }

    /**
     * 按基金档案中的「跟踪标的」名称精确匹配国证/深证/创业板指数（仅匹配存在有效正值滚动 PE 的指数，绝不模糊误配）。
     */
    static IndexValuation matchByName(Collection<IndexValuation> catalog, String trackingTarget) {
        if (catalog == null || catalog.isEmpty() || trackingTarget == null || trackingTarget.isBlank()) {
            return null;
        }
        String raw = trackingTarget.trim();
        // 只对国证 / 深证 / 创业板 / 巨潮系列指数走国证目录，避免截胡中证或海外指数
        boolean eligible = raw.startsWith("国证") || raw.startsWith("深证") || raw.startsWith("创业板")
                || raw.contains("国证") || raw.contains("创业板50") || raw.contains("创业板");
        if (!eligible) {
            return null;
        }
        String cleanTarget = cleanGuozhengName(raw);
        if (cleanTarget.isEmpty()) return null;

        // 1) 优先精确命中全称（去尾缀「指数/主题/产业」）
        IndexValuation exact = null;
        int exactCount = 0;
        for (IndexValuation v : catalog) {
            if (v.peDynamic() == null || v.peDynamic().signum() <= 0) continue;
            // 跳过全收益变体（R 后缀）避免与价格指数重复计数
            if (v.indexName().endsWith("R") || v.fullName().contains("全收益")) continue;
            if (cleanGuozhengName(v.fullName()).equals(cleanTarget)
                    || cleanGuozhengName(v.indexName()).equals(cleanTarget)) {
                exact = v;
                exactCount++;
            }
        }
        return exactCount == 1 ? exact : null;
    }

    static String cleanGuozhengName(String raw) {
        if (raw == null) return "";
        String s = raw.trim()
                .replace("（人民币）", "")
                .replace("(人民币)", "")
                .replace("人民币", "")
                .replace("价格指数", "")
                .replace("指数", "")
                .replace("主题", "")
                .replace("产业", "")
                .replaceAll("\\s+", "");
        return s.toUpperCase(Locale.ROOT);
    }

    private static BigDecimal positiveOrNull(BigDecimal v) {
        return v != null && v.signum() > 0 ? v : null;
    }

    private static String text(Object v) {
        if (v == null) return null;
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? null : s;
    }
}

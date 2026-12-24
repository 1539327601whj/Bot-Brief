package com.ai.daily.screener;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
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
import java.math.RoundingMode;
import java.net.URI;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 新浪财经 A 股 48 行业板块资金流向公开接口客户端。
 *
 * <p>独立域名 {@code vip.stock.finance.sina.com.cn} 与东财 {@code push2} 封禁面 100% 物理隔离，
 * 无需 Cookie 或登录态，单次 GET 返回全部 48 个行业板块的实时总流入、总流出、净流入（元）、
 * 净流入占比、板块涨跌幅及代表领涨股。
 */
@Slf4j
@Component
public class SectorMoneyFlowClient {

    public static final String PROVIDER_SINA_MONEYFLOW = "sina-moneyflow";

    static final String SINA_SECTOR_FLOW_URL =
            "https://vip.stock.finance.sina.com.cn/quotes_service/api/json_v2.php/MoneyFlow.ssl_bkzj_bk"
                    + "?page=1&num=60&sort=netamount&asc=0&fenlei=0";
    static final String SINA_REFERER = "https://vip.stock.finance.sina.com.cn/moneyflow/";

    private static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36";
    private static final Charset GB18030 = Charset.forName("GB18030");
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100L);
    private static final ObjectMapper MAPPER =
            new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private final RestTemplate restTemplate;
    private final ScreenerCache screenerCache;

    public SectorMoneyFlowClient(
            @Qualifier("marketRestTemplate") RestTemplate restTemplate,
            ScreenerCache screenerCache) {
        this.restTemplate = restTemplate;
        this.screenerCache = screenerCache;
    }

    /** 新浪单条行业资金流向原始记录（金额单位：元；百分比字段已折算为 %）。 */
    public record RawSectorFlow(
            String sectorCode,
            String sectorName,
            BigDecimal inflowAmount,
            BigDecimal outflowAmount,
            BigDecimal netAmount,
            BigDecimal netRatioPct,
            BigDecimal pctChange,
            String leaderSymbol,
            String leaderName,
            BigDecimal leaderPctChange
    ) {
    }

    /**
     * 抓取实时 48 行业板块资金流向。
     *
     * <p>命中限流或冷却期时直接抛出 {@link MarketDataException.MarketDataRateLimitedException}，
     * 严禁盲目重试；由上层服务平滑降级到历史归档库。
     */
    public List<RawSectorFlow> fetchLiveSectors() {
        if (screenerCache.inCooldown(PROVIDER_SINA_MONEYFLOW)) {
            long rem = screenerCache.cooldownRemainingMinutes(PROVIDER_SINA_MONEYFLOW);
            throw new MarketDataException.MarketDataRateLimitedException(
                    "新浪板块资金流数据源处于限流冷却期（约剩 " + rem + " 分钟）", null);
        }
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.set("Referer", SINA_REFERER);
            headers.set("User-Agent", UA);
            ResponseEntity<byte[]> resp = restTemplate.exchange(
                    URI.create(SINA_SECTOR_FLOW_URL),
                    HttpMethod.GET,
                    new HttpEntity<>(headers),
                    byte[].class
            );
            byte[] raw = resp.getBody();
            if (raw == null || raw.length == 0) {
                throw new IllegalStateException("新浪板块资金流接口返回空响应");
            }
            String text = new String(raw, GB18030).trim();
            List<RawSectorFlow> parsed = parseSinaSectorFlows(text);
            if (parsed.isEmpty()) {
                throw new IllegalStateException("新浪板块资金流返回数据为空或格式异常");
            }
            return parsed;
        } catch (MarketDataException.MarketDataRateLimitedException e) {
            throw e;
        } catch (RuntimeException e) {
            if (MarketDataClient.isThrottled(e)) {
                screenerCache.enterCooldown(PROVIDER_SINA_MONEYFLOW);
                throw new MarketDataException.MarketDataRateLimitedException(
                        "新浪板块资金流数据源触发限流保护（" + MarketDataClient.shortReason(e) + "）", e);
            }
            throw e;
        }
    }

    static List<RawSectorFlow> parseSinaSectorFlows(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        String trimmed = json.trim();
        if (!trimmed.startsWith("[")) {
            return List.of();
        }
        try {
            JsonNode arr = MAPPER.readTree(trimmed);
            if (!arr.isArray()) {
                return List.of();
            }
            List<RawSectorFlow> out = new ArrayList<>(arr.size());
            Set<String> seen = new LinkedHashSet<>();
            for (JsonNode node : arr) {
                if (node == null || !node.isObject()) continue;
                String code = textOrNull(node, "category");
                String name = textOrNull(node, "name");
                BigDecimal netAmount = decimalOrNull(node, "netamount");
                if (code == null || name == null || netAmount == null) continue;
                if (!seen.add(code)) continue;

                BigDecimal inflow = decimalOrNull(node, "inamount");
                BigDecimal outflow = decimalOrNull(node, "outamount");
                BigDecimal netRatioPct = ratioToPct(decimalOrNull(node, "ratioamount"));
                BigDecimal pctChange = ratioToPct(decimalOrNull(node, "avg_changeratio"));
                String leaderSymbol = textOrNull(node, "ts_symbol");
                String leaderName = textOrNull(node, "ts_name");
                BigDecimal leaderPct = ratioToPct(decimalOrNull(node, "ts_changeratio"));

                out.add(new RawSectorFlow(
                        code,
                        name,
                        inflow,
                        outflow,
                        netAmount.setScale(2, RoundingMode.HALF_UP),
                        netRatioPct,
                        pctChange,
                        leaderSymbol,
                        leaderName,
                        leaderPct
                ));
            }
            return out;
        } catch (Exception e) {
            log.warn("解析新浪板块资金流 JSON 失败：{}", e.getMessage());
            return List.of();
        }
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode child = node.get(field);
        if (child == null || child.isNull()) return null;
        String s = child.asText("").trim();
        return s.isEmpty() || "null".equalsIgnoreCase(s) ? null : s;
    }

    private static BigDecimal decimalOrNull(JsonNode node, String field) {
        JsonNode child = node.get(field);
        if (child == null || child.isNull()) return null;
        String s = child.asText("").trim();
        if (s.isEmpty() || "-".equals(s) || "null".equalsIgnoreCase(s) || "NaN".equalsIgnoreCase(s)) {
            return null;
        }
        try {
            return new BigDecimal(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static BigDecimal ratioToPct(BigDecimal ratio) {
        if (ratio == null) return null;
        return ratio.multiply(HUNDRED).setScale(4, RoundingMode.HALF_UP);
    }
}

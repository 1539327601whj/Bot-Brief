package com.ai.daily.screener;

import com.ai.daily.screener.GlobalBenchmarkKlineRepository.DailyBarRow;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 全球与跨市场 12 项风向指标全量历史日 K 抓取器（零付费、显式关闭系统代理、遇限流绝不盲重试）。
 *
 * <ul>
 *   <li>美股与行业/中概指数（{@code usIXIC / usINX / gb_sox / usHXC}）：新浪美股日 K 接口（单次返回 7～23 年全量），腾讯备选；</li>
 *   <li>港股指数（{@code hkHSI / hkHSTECH}）：腾讯日 K 接口向后翻页拉满（单页 800 根，最多 6 页 ≈ 18 年）；</li>
 *   <li>国际期货（{@code hf_CHA50CFD / hf_OIL / hf_GC}）：新浪国际期货日 K 接口（单次返回 ~10 年全量）；</li>
 *   <li>外汇与美元指数（{@code DINIW / fx_susdcnh}）：新浪外汇日 K 接口（单次返回 12～40 年全量）；</li>
 *   <li>日经 225（{@code znb_NKY}）：优先东财单标的现货日 K（非 clist），冷却或失败自动回退新浪日经期指日 K {@code NK}（9 年全量）。</li>
 * </ul>
 */
@Slf4j
@Component
public class GlobalBenchmarkKlineClient {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36";
    private static final String SINA_REFERER = "https://finance.sina.com.cn/";
    private static final String TENCENT_REFERER = "https://gu.qq.com/";
    private static final String EM_REFERER = "https://quote.eastmoney.com/";

    private static final String SINA_US_DAILY_URL =
            "https://stock.finance.sina.com.cn/usstock/api/jsonp_v2.php/var%20x=/US_MinKService.getDailyK?symbol=";
    private static final String SINA_FUTURES_DAILY_URL =
            "https://stock2.finance.sina.com.cn/futures/api/jsonp.php/var%20x=/GlobalFuturesService.getGlobalFuturesDailyKLine?symbol=";
    private static final String SINA_FOREX_DAILY_URL =
            "https://vip.stock.finance.sina.com.cn/forex/api/jsonp.php/var%20x=/NewForexService.getDayKLine?symbol=";
    private static final String TENCENT_KLINE_URL =
            "https://web.ifzq.gtimg.cn/appstock/app/fqkline/get?param=";
    private static final String EM_KLINE_URL =
            "https://push2his.eastmoney.com/api/qt/stock/kline/get?fields1=f1,f2,f3,f4,f5,f6&fields2=f51,f52,f53,f54,f55,f56&klt=101&fqt=0&end=20500101&lmt=3000&secid=";

    private static final int TENCENT_PAGE_SIZE = 800;
    private static final int TENCENT_MAX_PAGES = 15;

    private static final ObjectMapper MAPPER =
            new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private final ScreenerCache screenerCache;
    private final HttpClient httpClient;

    public GlobalBenchmarkKlineClient(ScreenerCache screenerCache) {
        this.screenerCache = screenerCache;
        // 国内行情源固定直连，绝不读本机系统代理 7890
        this.httpClient = HttpClient.newBuilder()
                .proxy(ProxySelector.of(null))
                .connectTimeout(Duration.ofSeconds(8))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    public record FetchResult(List<DailyBarRow> bars, String source) {}

    /**
     * 拉取指定指标的日 K 数据。
     *
     * @param fullHistory true 时港股按多页拉取全量历史；false 时仅拉最新一页做轻量增量更新
     */
    public FetchResult fetchDailyBars(String symbol, boolean fullHistory) {
        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        return switch (symbol) {
            case "usIXIC" -> fetchSinaUsWithTencentFallback(symbol, ".ixic", "us.IXIC", now);
            case "usINX" -> fetchSinaUsWithTencentFallback(symbol, ".inx", "us.INX", now);
            case "gb_sox" -> fetchSinaUsOnly(symbol, ".sox", now);
            case "usHXC" -> fetchSinaUsWithTencentFallback(symbol, ".hxc", "us.HXC", now);
            case "hkHSI", "hkHSTECH" -> fetchTencentPaginated(symbol, symbol, fullHistory ? TENCENT_MAX_PAGES : 1, now);
            case "hf_CHA50CFD" -> fetchSinaGlobalFutures(symbol, "CHA50CFD", now);
            case "hf_OIL" -> fetchSinaGlobalFutures(symbol, "OIL", now);
            case "hf_GC" -> fetchSinaGlobalFutures(symbol, "GC", now);
            case "DINIW" -> fetchSinaForex(symbol, "DINIW", now);
            case "fx_susdcnh" -> fetchSinaForex(symbol, "fx_susdcnh", now);
            case "znb_NKY" -> fetchNikkei(symbol, now);
            default -> throw new IllegalArgumentException("不支持的跨市场指标代码: " + symbol);
        };
    }

    private FetchResult fetchSinaUsWithTencentFallback(String symbol, String sinaSym, String tcSym, LocalDateTime now) {
        try {
            FetchResult primary = fetchSinaUsOnly(symbol, sinaSym, now);
            if (!primary.bars().isEmpty()) return primary;
        } catch (RuntimeException e) {
            log.warn("新浪美股日 K 拉取失败 symbol={}, 尝试腾讯兜底: {}", symbol, MarketDataClient.shortReason(e));
        }
        return fetchTencentPaginated(symbol, tcSym, 2, now);
    }

    private FetchResult fetchSinaUsOnly(String symbol, String sinaSym, LocalDateTime now) {
        String body = getText(SINA_US_DAILY_URL + sinaSym, SINA_REFERER);
        List<DailyBarRow> rows = parseSinaUsDailyJson(symbol, body, "sina-us-kline", now);
        return new FetchResult(rows, "sina-us-kline");
    }

    private FetchResult fetchSinaGlobalFutures(String symbol, String futSym, LocalDateTime now) {
        String body = getText(SINA_FUTURES_DAILY_URL + futSym, SINA_REFERER);
        List<DailyBarRow> rows = parseSinaFuturesDailyJson(symbol, body, "sina-futures-kline", now);
        return new FetchResult(rows, "sina-futures-kline");
    }

    private FetchResult fetchSinaForex(String symbol, String fxSym, LocalDateTime now) {
        String body = getText(SINA_FOREX_DAILY_URL + fxSym, SINA_REFERER);
        List<DailyBarRow> rows = parseSinaForexDaily(symbol, body, "sina-forex-kline", now);
        return new FetchResult(rows, "sina-forex-kline");
    }

    private FetchResult fetchNikkei(String symbol, LocalDateTime now) {
        // 优先新浪日经期指全量日 K（9 年历史、免限流且绝不消耗东财共享 IP 配额）；仅当新浪不可用时温和回退东财单标的现货日 K
        try {
            String body = getText(SINA_FUTURES_DAILY_URL + "NK", SINA_REFERER);
            List<DailyBarRow> rows = parseSinaFuturesDailyJson(symbol, body, "sina-nk-futures-kline", now);
            if (!rows.isEmpty()) {
                return new FetchResult(rows, "sina-nk-futures-kline");
            }
        } catch (RuntimeException e) {
            log.warn("新浪日经期指日 K 拉取失败，尝试东财单标的现货日 K 兜底: {}", MarketDataClient.shortReason(e));
        }
        if (!screenerCache.inCooldown(MarketDataClient.PROVIDER_EASTMONEY)) {
            try {
                String body = getText(EM_KLINE_URL + "100.N225", EM_REFERER);
                List<DailyBarRow> rows = parseEastmoneyDailyJson(symbol, body, "eastmoney-global-kline", now);
                if (!rows.isEmpty()) {
                    return new FetchResult(rows, "eastmoney-global-kline");
                }
            } catch (RuntimeException e) {
                log.warn("东财日经225现货日 K 兜底失败: {}", MarketDataClient.shortReason(e));
                screenerCache.enterCooldown(MarketDataClient.PROVIDER_EASTMONEY);
            }
        }
        return new FetchResult(List.of(), "sina-nk-futures-kline");
    }

    private FetchResult fetchTencentPaginated(String symbol, String tcSym, int maxPages, LocalDateTime now) {
        TreeMap<LocalDate, RawBar> byDate = new TreeMap<>();
        String endDate = "";
        int pages = Math.max(1, Math.min(maxPages, TENCENT_MAX_PAGES));
        for (int p = 0; p < pages; p++) {
            if (p > 0) {
                sleepQuietly(180L);
            }
            String param = tcSym + ",day,," + endDate + "," + TENCENT_PAGE_SIZE + ",qfq";
            String body = getText(TENCENT_KLINE_URL + param, TENCENT_REFERER);
            List<RawBar> pageBars = parseTencentDailyJson(body, tcSym);
            if (pageBars.isEmpty()) break;

            int beforeSize = byDate.size();
            LocalDate earliest = null;
            for (RawBar b : pageBars) {
                byDate.put(b.tradeDate(), b);
                if (earliest == null || b.tradeDate().isBefore(earliest)) {
                    earliest = b.tradeDate();
                }
            }
            if (byDate.size() == beforeSize || pageBars.size() < 200 || earliest == null) {
                break;
            }
            endDate = earliest.minusDays(1).toString();
        }
        List<DailyBarRow> rows = finalizeBars(symbol, new ArrayList<>(byDate.values()), "tencent-hk-kline", now);
        return new FetchResult(rows, "tencent-hk-kline");
    }

    // ------------------------------------------------------------------
    // 纯函数解析器（全量覆盖单元测试）
    // ------------------------------------------------------------------

    record RawBar(
            LocalDate tradeDate,
            BigDecimal open,
            BigDecimal high,
            BigDecimal low,
            BigDecimal close,
            BigDecimal volume
    ) {}

    static List<DailyBarRow> parseSinaUsDailyJson(
            String symbol, String body, String source, LocalDateTime fetchedAt) {
        String json = extractJsonArray(body);
        if (json == null) return List.of();
        try {
            JsonNode arr = MAPPER.readTree(json);
            if (!arr.isArray()) return List.of();
            TreeMap<LocalDate, RawBar> map = new TreeMap<>();
            for (JsonNode n : arr) {
                LocalDate d = parseDateSafe(n.path("d").asText(""));
                RawBar b = sanitizeBar(
                        d,
                        MarketDataClient.parseDecimal(n.path("o").asText("")),
                        MarketDataClient.parseDecimal(n.path("h").asText("")),
                        MarketDataClient.parseDecimal(n.path("l").asText("")),
                        MarketDataClient.parseDecimal(n.path("c").asText("")),
                        positiveOrNull(MarketDataClient.parseDecimal(n.path("v").asText(""))));
                if (b != null) map.put(b.tradeDate(), b);
            }
            return finalizeBars(symbol, new ArrayList<>(map.values()), source, fetchedAt);
        } catch (Exception e) {
            log.warn("解析新浪美股日 K 失败 symbol={}: {}", symbol, e.getMessage());
            return List.of();
        }
    }

    static List<DailyBarRow> parseSinaFuturesDailyJson(
            String symbol, String body, String source, LocalDateTime fetchedAt) {
        String json = extractJsonArray(body);
        if (json == null) return List.of();
        try {
            JsonNode arr = MAPPER.readTree(json);
            if (!arr.isArray()) return List.of();
            TreeMap<LocalDate, RawBar> map = new TreeMap<>();
            for (JsonNode n : arr) {
                LocalDate d = parseDateSafe(n.path("date").asText(""));
                RawBar b = sanitizeBar(
                        d,
                        MarketDataClient.parseDecimal(n.path("open").asText("")),
                        MarketDataClient.parseDecimal(n.path("high").asText("")),
                        MarketDataClient.parseDecimal(n.path("low").asText("")),
                        MarketDataClient.parseDecimal(n.path("close").asText("")),
                        positiveOrNull(MarketDataClient.parseDecimal(n.path("volume").asText(""))));
                if (b != null) map.put(b.tradeDate(), b);
            }
            return finalizeBars(symbol, new ArrayList<>(map.values()), source, fetchedAt);
        } catch (Exception e) {
            log.warn("解析新浪国际期货日 K 失败 symbol={}: {}", symbol, e.getMessage());
            return List.of();
        }
    }

    /**
     * 新浪外汇/美元指数日 K 报文格式：
     * {@code var x=("2026-12-22,6.70900,6.70710,6.71590,6.70940|...");}
     * 实测字段顺序：[0]日期, [1]开盘, [2]最低, [3]最高, [4]收盘。
     */
    static List<DailyBarRow> parseSinaForexDaily(
            String symbol, String body, String source, LocalDateTime fetchedAt) {
        if (body == null || body.isBlank()) return List.of();
        int firstQuote = body.indexOf('"');
        int lastQuote = body.lastIndexOf('"');
        if (firstQuote < 0 || lastQuote <= firstQuote) return List.of();
        String payload = body.substring(firstQuote + 1, lastQuote);
        TreeMap<LocalDate, RawBar> map = new TreeMap<>();
        for (String item : payload.split("\\|")) {
            String trimmed = item.trim();
            if (trimmed.isEmpty()) continue;
            String[] p = trimmed.split(",");
            if (p.length < 5) continue;
            LocalDate d = parseDateSafe(p[0]);
            // 字段顺序 [1]open, [2]low, [3]high, [4]close（sanitizeBar 也会兜底包络，避免高低错位）
            RawBar b = sanitizeBar(
                    d,
                    MarketDataClient.parseDecimal(p[1]),
                    MarketDataClient.parseDecimal(p[3]),
                    MarketDataClient.parseDecimal(p[2]),
                    MarketDataClient.parseDecimal(p[4]),
                    null);
            if (b != null) map.put(b.tradeDate(), b);
        }
        return finalizeBars(symbol, new ArrayList<>(map.values()), source, fetchedAt);
    }

    static List<RawBar> parseTencentDailyJson(String body, String tcSym) {
        if (body == null || body.isBlank()) return List.of();
        try {
            JsonNode data = MAPPER.readTree(body).path("data");
            JsonNode node = data.path(tcSym);
            if (node.isMissingNode() || node.isNull()) {
                var fields = data.fields();
                if (fields.hasNext()) node = fields.next().getValue();
            }
            JsonNode arr = node.path("qfqday");
            if (!arr.isArray() || arr.isEmpty()) arr = node.path("day");
            if (!arr.isArray()) return List.of();
            List<RawBar> out = new ArrayList<>(arr.size());
            for (JsonNode row : arr) {
                if (!row.isArray() || row.size() < 5) continue;
                LocalDate d = parseDateSafe(row.get(0).asText(""));
                // 腾讯格式：[0]日期, [1]开, [2]收, [3]高, [4]低, [5]量
                BigDecimal vol = row.size() >= 6 ? positiveOrNull(MarketDataClient.parseDecimal(row.get(5).asText(""))) : null;
                RawBar b = sanitizeBar(
                        d,
                        MarketDataClient.parseDecimal(row.get(1).asText("")),
                        MarketDataClient.parseDecimal(row.get(3).asText("")),
                        MarketDataClient.parseDecimal(row.get(4).asText("")),
                        MarketDataClient.parseDecimal(row.get(2).asText("")),
                        vol);
                if (b != null) out.add(b);
            }
            return out;
        } catch (Exception e) {
            log.warn("解析腾讯海外/港股日 K 失败 sym={}: {}", tcSym, e.getMessage());
            return List.of();
        }
    }

    static List<DailyBarRow> parseEastmoneyDailyJson(
            String symbol, String body, String source, LocalDateTime fetchedAt) {
        if (body == null || body.isBlank()) return List.of();
        try {
            JsonNode arr = MAPPER.readTree(body).path("data").path("klines");
            if (!arr.isArray()) return List.of();
            TreeMap<LocalDate, RawBar> map = new TreeMap<>();
            for (JsonNode item : arr) {
                String[] p = item.asText("").split(",");
                if (p.length < 5) continue;
                LocalDate d = parseDateSafe(p[0]);
                // 东财格式：[0]日期, [1]开, [2]收, [3]高, [4]低, [5]量
                BigDecimal vol = p.length >= 6 ? positiveOrNull(MarketDataClient.parseDecimal(p[5])) : null;
                RawBar b = sanitizeBar(
                        d,
                        MarketDataClient.parseDecimal(p[1]),
                        MarketDataClient.parseDecimal(p[3]),
                        MarketDataClient.parseDecimal(p[4]),
                        MarketDataClient.parseDecimal(p[2]),
                        vol);
                if (b != null) map.put(b.tradeDate(), b);
            }
            return finalizeBars(symbol, new ArrayList<>(map.values()), source, fetchedAt);
        } catch (Exception e) {
            log.warn("解析东财海外指数日 K 失败 symbol={}: {}", symbol, e.getMessage());
            return List.of();
        }
    }

    /** 清洗 OHLC 异常（强制 high >= max(open, close) 且 low <= min(open, close)）并按前收计算日涨跌幅。 */
    private static RawBar sanitizeBar(
            LocalDate date, BigDecimal open, BigDecimal high, BigDecimal low, BigDecimal close, BigDecimal vol) {
        if (date == null || open == null || high == null || low == null || close == null) return null;
        if (open.signum() <= 0 || high.signum() <= 0 || low.signum() <= 0 || close.signum() <= 0) return null;
        BigDecimal trueHigh = high.max(open).max(close).max(low);
        BigDecimal trueLow = low.min(open).min(close).min(high);
        return new RawBar(date, open, trueHigh, trueLow, close, vol);
    }

    private static List<DailyBarRow> finalizeBars(
            String symbol, List<RawBar> sortedAsc, String source, LocalDateTime fetchedAt) {
        if (sortedAsc.isEmpty()) return List.of();
        List<DailyBarRow> out = new ArrayList<>(sortedAsc.size());
        BigDecimal prevClose = null;
        for (RawBar b : sortedAsc) {
            BigDecimal pct = null;
            if (prevClose != null && prevClose.signum() > 0) {
                pct = b.close().subtract(prevClose)
                        .multiply(BigDecimal.valueOf(100))
                        .divide(prevClose, 4, RoundingMode.HALF_UP);
            }
            out.add(new DailyBarRow(
                    symbol,
                    b.tradeDate(),
                    b.open().setScale(6, RoundingMode.HALF_UP),
                    b.high().setScale(6, RoundingMode.HALF_UP),
                    b.low().setScale(6, RoundingMode.HALF_UP),
                    b.close().setScale(6, RoundingMode.HALF_UP),
                    b.volume(),
                    pct,
                    source,
                    fetchedAt));
            prevClose = b.close();
        }
        return out;
    }

    private String getText(String url, String referer) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(15))
                    .header("User-Agent", UA)
                    .header("Referer", referer)
                    .GET()
                    .build();
            HttpResponse<byte[]> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() == 429 || resp.statusCode() == 403) {
                throw new MarketDataException.MarketDataRateLimitedException("数据源返回 HTTP " + resp.statusCode());
            }
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IllegalStateException("HTTP " + resp.statusCode());
            }
            return new String(resp.body(), StandardCharsets.UTF_8);
        } catch (MarketDataException.MarketDataRateLimitedException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("拉取日 K 失败(" + url + "): " + e.getMessage(), e);
        }
    }

    private static String extractJsonArray(String body) {
        if (body == null || body.isBlank()) return null;
        int start = body.indexOf('[');
        int end = body.lastIndexOf(']');
        if (start < 0 || end <= start) return null;
        return body.substring(start, end + 1);
    }

    private static LocalDate parseDateSafe(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String s = raw.trim();
        if (s.length() >= 10) s = s.substring(0, 10);
        try {
            return LocalDate.parse(s);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static BigDecimal positiveOrNull(BigDecimal v) {
        return v != null && v.signum() > 0 ? v : null;
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }
}

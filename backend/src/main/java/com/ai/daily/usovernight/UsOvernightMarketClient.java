package com.ai.daily.usovernight;

import com.ai.daily.screener.AltQuoteSource;
import com.ai.daily.screener.MarketDataClient;
import com.ai.daily.screener.MarketPulseClient;
import com.ai.daily.screener.MarketPulseRuleEngine.RawQuote;
import com.ai.daily.screener.ScreenerCache;
import com.ai.daily.usovernight.UsOvernightDTO.UsQuoteItem;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.Month;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 美股隔夜复盘免费数据采集客户端（零东财 clist、显式关闭系统代理 7890、源故障独立降级，ADR-043）。
 *
 * <ul>
 *   <li>美股收盘行情：主源腾讯 {@code qt.gtimg.cn}（校验美东常规盘日期字段 {@code [30]}），
 *       辅源新浪 {@code hq.sinajs.cn}（校验常规盘字段 {@code [25]+[29]} 与盘后延展字段 {@code [21]/[22]/[24]}，
 *       显式排除 {@code gb_hxc}，{@code gb_sox} 独立保留）；</li>
 *   <li>美股历史日 K（供 60 日波动率影子试算与国内长假缺日检查）：新浪 {@code US_MinKService.getDailyK}（按日内存缓存）；</li>
 *   <li>美股隔夜专用新闻候选：华尔街见闻美股快讯/文章流 + 新浪美股滚动新闻 + 可选隔离 CNBC RSS（默认关闭，需生产网络验证）；</li>
 *   <li>A 股 ETF 独立采样：09:26 / 10:00 单次腾讯批量报价 + 限频单标的腾讯分时 {@code minute/query}（严格校验日期与 1000 点）。</li>
 * </ul>
 */
@Slf4j
@Component
public class UsOvernightMarketClient {

    public static final String PROVIDER_US_NEWS_WSCN = "us-overnight-wscn";
    public static final String PROVIDER_US_NEWS_SINA = "us-overnight-sina";
    public static final String PROVIDER_US_NEWS_CNBC = "us-overnight-cnbc";

    private static final Charset GBK = Charset.forName("GBK");
    private static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36";

    private static final String TENCENT_QUOTE_URL = "https://qt.gtimg.cn/q=";
    private static final String TENCENT_REFERER = "https://gu.qq.com/";
    private static final String TENCENT_MINUTE_URL = "https://web.ifzq.gtimg.cn/appstock/app/minute/query?code=";
    private static final String SINA_QUOTE_URL = "https://hq.sinajs.cn/list=";
    private static final String SINA_REFERER = "https://finance.sina.com.cn/";
    private static final String SINA_US_DAILY_URL =
            "https://stock.finance.sina.com.cn/usstock/api/jsonp_v2.php/var%20x=/US_MinKService.getDailyK?symbol=";

    private static final String WSCN_LIVES_URL =
            "https://api-one-wscn.awtmt.com/apiv1/content/lives?channel=us-stock-channel&limit=80";
    private static final String WSCN_ARTICLES_URL =
            "https://api-one-wscn.awtmt.com/apiv1/content/information-flow?channel=us-stock&accept=article&limit=25";
    private static final String SINA_US_ROLL_URL =
            "https://feed.mix.sina.com.cn/api/roll/get?pageid=153&lid=2516&k=&num=35&page=1";
    private static final String CNBC_TECH_RSS =
            "https://search.cnbc.com/rs/search/combinedcms/view.xml?partnerId=wrss01&id=19854910";
    private static final String CNBC_MARKETS_RSS =
            "https://search.cnbc.com/rs/search/combinedcms/view.xml?partnerId=wrss01&id=20910258";

    private static final Pattern SINA_ET_DATE =
            Pattern.compile("^(Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)\\s+(\\d{1,2})\\s+(\\d{1,2}:\\d{2}(?:AM|PM))\\s+(EST|EDT)$",
                    Pattern.CASE_INSENSITIVE);
    private static final Pattern SINA_DAILY_BAR =
            Pattern.compile("\\{\"d\":\"(\\d{4}-\\d{2}-\\d{2})\"[^}]*\"c\":\"([0-9.]+)\"");
    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final DateTimeFormatter DT_SEC_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final ObjectMapper MAPPER =
            new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private final ScreenerCache screenerCache;
    private final MarketPulseClient marketPulseClient;
    private final HttpClient httpClient;

    @Value("${us-overnight.overseas-rss.enabled:false}")
    private boolean overseasRssEnabled;

    /** 当日美股日 K 轻缓存：symbol -> (cachedDate, Map<LocalDate, close>)，避免单日重复打新浪日 K。 */
    private final Map<String, CachedDailySeries> dailyCache = new ConcurrentHashMap<>();

    private record CachedDailySeries(LocalDate cachedOn, Map<LocalDate, BigDecimal> closesByDate) {
    }

    /** 原始美股单标的行情（包含常规盘与盘后延展独立字段）。 */
    public record RawUsQuote(
            String ticker,
            String symbol,
            BigDecimal closePrice,
            BigDecimal prevClose,
            BigDecimal pctChange,
            LocalDate regularSessionDate,
            String regularSessionTimeEt,
            String source,
            BigDecimal afterHoursPrice,
            BigDecimal afterHoursPct,
            LocalDate afterHoursDate,
            String afterHoursTimeEt,
            String afterHoursCapturedAt
    ) {
    }

    /** 隔夜专用新闻候选（独立于全局 isHardNoise 门禁）。 */
    public record RawOvernightNews(
            String title,
            String summary,
            String source,
            String evidenceClass,
            String url,
            LocalDateTime eventTime,
            LocalDateTime disclosedAt,
            LocalDateTime publishedAt,
            LocalDateTime ingestedAt
    ) {
    }

    /** 腾讯当日分时 1000 点解析结果。 */
    public record MinutePoint(
            LocalDate tradeDate,
            String hhmm,
            BigDecimal price,
            BigDecimal cumulativeTurnoverYuan
    ) {
    }

    public UsOvernightMarketClient(ScreenerCache screenerCache, MarketPulseClient marketPulseClient) {
        this.screenerCache = screenerCache;
        this.marketPulseClient = marketPulseClient;
        this.httpClient = HttpClient.newBuilder()
                .proxy(ProxySelector.of(null))
                .connectTimeout(Duration.ofSeconds(8))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    // =========================================================================
    // 1. 美股全观察池批量报价（腾讯主源 + 新浪常规盘兜底与盘后延展）
    // =========================================================================

    public Map<String, RawUsQuote> fetchUsUniverseQuotes(LocalDateTime beijingNow, List<String> notes) {
        List<UsOvernightEngine.UsWatchSpec> catalog = UsOvernightEngine.US_WATCH_CATALOG;
        Map<String, RawUsQuote> merged = new LinkedHashMap<>();

        // 1) 腾讯主源批量拉取（除仅新浪有的 gb_sox 外全部覆盖，单次 ~400ms）
        List<String> tcSymbols = catalog.stream()
                .map(UsOvernightEngine.UsWatchSpec::tencentSymbol)
                .filter(s -> s != null && !s.isBlank())
                .distinct()
                .toList();
        if (!tcSymbols.isEmpty() && !screenerCache.inCooldown(AltQuoteSource.PROVIDER_TENCENT)) {
            try {
                for (int i = 0; i < tcSymbols.size(); i += 50) {
                    List<String> batch = tcSymbols.subList(i, Math.min(i + 50, tcSymbols.size()));
                    String body = getText(TENCENT_QUOTE_URL + String.join(",", batch), TENCENT_REFERER, GBK, 9);
                    parseTencentUsQuotes(body, merged);
                }
            } catch (RuntimeException e) {
                String msg = "腾讯美股批量行情异常，已切新浪兜底：" + MarketDataClient.shortReason(e);
                notes.add(msg);
                log.warn(msg);
            }
        }

        // 2) 新浪辅源（用于 gb_sox、缺失常规盘兜底，以及全池盘后延展价采集；显式排除 gb_hxc）
        List<String> sinaSymbols = catalog.stream()
                .map(UsOvernightEngine.UsWatchSpec::sinaSymbol)
                .filter(s -> s != null && !s.isBlank() && !"gb_hxc".equalsIgnoreCase(s))
                .distinct()
                .toList();
        if (!sinaSymbols.isEmpty() && !screenerCache.inCooldown(AltQuoteSource.PROVIDER_SINA)) {
            try {
                Map<String, RawUsQuote> sinaMap = new LinkedHashMap<>();
                for (int i = 0; i < sinaSymbols.size(); i += 40) {
                    List<String> batch = sinaSymbols.subList(i, Math.min(i + 40, sinaSymbols.size()));
                    String body = getText(SINA_QUOTE_URL + String.join(",", batch), SINA_REFERER, GBK, 9);
                    parseSinaUsQuotes(body, beijingNow, sinaMap);
                }
                for (Map.Entry<String, RawUsQuote> e : sinaMap.entrySet()) {
                    String ticker = e.getKey();
                    RawUsQuote sq = e.getValue();
                    RawUsQuote existing = merged.get(ticker);
                    if (existing == null || existing.closePrice() == null || existing.regularSessionDate() == null) {
                        merged.put(ticker, sq);
                    } else if (sq.afterHoursPrice() != null && sq.afterHoursDate() != null
                            && sq.afterHoursTimeEt() != null && !sq.afterHoursTimeEt().isBlank()) {
                        // 仅当新浪延展时间字段 [24] 合法非空，且盘后日期不早于常规盘日期时挂载盘后延展价
                        if (!sq.afterHoursDate().isBefore(existing.regularSessionDate())) {
                            merged.put(ticker, new RawUsQuote(
                                    existing.ticker(), existing.symbol(),
                                    existing.closePrice(), existing.prevClose(), existing.pctChange(),
                                    existing.regularSessionDate(), existing.regularSessionTimeEt(), existing.source(),
                                    sq.afterHoursPrice(), sq.afterHoursPct(),
                                    sq.afterHoursDate(), sq.afterHoursTimeEt(), sq.afterHoursCapturedAt()));
                        }
                    }
                }
            } catch (RuntimeException e) {
                notes.add("新浪美股辅源/盘后行情暂不可达：" + MarketDataClient.shortReason(e));
                log.debug("新浪美股行情跳过：{}", MarketDataClient.shortReason(e));
            }
        }
        return merged;
    }

    /** 解析腾讯美股批量行情：字段 [3]=现价/收盘, [4]=昨收, [30]=美东时间 yyyy-MM-dd HH:mm:ss, [32]=涨跌幅%。 */
    static void parseTencentUsQuotes(String body, Map<String, RawUsQuote> out) {
        if (body == null || body.isBlank()) return;
        for (String stmt : body.split(";")) {
            String t = stmt.trim();
            if (!t.startsWith("v_") || !t.contains("=")) continue;
            int eq = t.indexOf('=');
            String rawSym = t.substring(2, eq).trim();
            String payload = unquote(t.substring(eq + 1));
            if (payload.isEmpty()) continue;
            String[] f = payload.split("~", -1);
            if (f.length < 34) continue;

            UsOvernightEngine.UsWatchSpec spec = UsOvernightEngine.byTencentSymbol(rawSym);
            if (spec == null) continue;
            BigDecimal price = positiveOrNull(parseDecimal(f[3]));
            BigDecimal prevClose = positiveOrNull(parseDecimal(f[4]));
            BigDecimal pct = parseDecimal(f[32]);
            if (price == null) continue;
            if (pct == null && prevClose != null && prevClose.signum() > 0) {
                pct = price.subtract(prevClose).multiply(BigDecimal.valueOf(100))
                        .divide(prevClose, 2, RoundingMode.HALF_UP);
            }
            String timeStr = f[30] == null ? "" : f[30].trim();
            LocalDate sessionDate = parseIsoDatePrefix(timeStr);
            out.put(spec.ticker(), new RawUsQuote(
                    spec.ticker(),
                    spec.tencentSymbol(),
                    price.setScale(2, RoundingMode.HALF_UP),
                    prevClose == null ? null : prevClose.setScale(2, RoundingMode.HALF_UP),
                    pct == null ? null : pct.setScale(2, RoundingMode.HALF_UP),
                    sessionDate,
                    timeStr.isEmpty() ? null : timeStr,
                    "tencent",
                    null, null, null, null, null));
        }
    }

    /**
     * 解析新浪美股 {@code gb_*} 行情：
     * <ul>
     *   <li>常规盘：[1]=收盘价, [2]=涨跌幅%, [25]=美东常规盘时间（如 {@code Dec 30 04:00PM EST}）, [26]=昨收, [29]=年份；</li>
     *   <li>盘后延展：[21]=延展价, [22]=延展涨跌%, [24]=延展美东时间（空字符串视为无有效延展报价）；</li>
     *   <li>显式拒绝 {@code gb_hxc}，绝不用其替代中国金龙指数。</li>
     * </ul>
     */
    static void parseSinaUsQuotes(String body, LocalDateTime beijingNow, Map<String, RawUsQuote> out) {
        if (body == null || body.isBlank()) return;
        String captured = beijingNow == null ? null : beijingNow.format(DT_FMT);
        for (String stmt : body.split(";")) {
            String t = stmt.trim();
            int idx = t.indexOf("hq_str_");
            int eq = t.indexOf('=');
            if (idx < 0 || eq <= idx) continue;
            String rawSym = t.substring(idx + "hq_str_".length(), eq).trim().toLowerCase(Locale.ROOT);
            if ("gb_hxc".equals(rawSym)) continue;
            UsOvernightEngine.UsWatchSpec spec = UsOvernightEngine.bySinaSymbol(rawSym);
            if (spec == null) continue;
            String payload = unquote(t.substring(eq + 1));
            if (payload.isEmpty()) continue;
            String[] f = payload.split(",", -1);
            if (f.length < 30) continue;

            BigDecimal close = positiveOrNull(parseDecimal(f[1]));
            BigDecimal pct = parseDecimal(f[2]);
            BigDecimal prevClose = positiveOrNull(parseDecimal(f[26]));
            if (close == null) continue;

            int year = parseIntSafe(f[29], beijingNow == null ? LocalDate.now().getYear() : beijingNow.getYear());
            String regEtText = f[25] == null ? "" : f[25].trim();
            LocalDate regDate = parseSinaEtDate(regEtText, year);

            BigDecimal ahPrice = null;
            BigDecimal ahPct = null;
            LocalDate ahDate = null;
            String ahTimeEt = null;
            String rawAhEt = f[24] == null ? "" : f[24].trim();
            BigDecimal parsedAhPx = positiveOrNull(parseDecimal(f[21]));
            BigDecimal parsedAhPct = parseDecimal(f[22]);
            if (!rawAhEt.isEmpty() && parsedAhPx != null && parsedAhPct != null) {
                LocalDate parsedAhDate = parseSinaEtDate(rawAhEt, year);
                // 跨年处理（例如 Dec 31 常规盘后 Jan 01 00:15AM EST，或常规盘在 12-30 而盘后时间已是 12-31 凌晨）
                if (parsedAhDate != null && regDate != null && parsedAhDate.isBefore(regDate.minusDays(5))) {
                    parsedAhDate = parsedAhDate.plusYears(1);
                }
                if (parsedAhDate != null) {
                    ahPrice = parsedAhPx.setScale(2, RoundingMode.HALF_UP);
                    ahPct = parsedAhPct.setScale(2, RoundingMode.HALF_UP);
                    ahDate = parsedAhDate;
                    ahTimeEt = rawAhEt;
                }
            }

            out.put(spec.ticker(), new RawUsQuote(
                    spec.ticker(),
                    rawSym,
                    close.setScale(2, RoundingMode.HALF_UP),
                    prevClose == null ? null : prevClose.setScale(2, RoundingMode.HALF_UP),
                    pct == null ? null : pct.setScale(2, RoundingMode.HALF_UP),
                    regDate,
                    regEtText.isEmpty() ? null : (year + " " + regEtText),
                    "sina",
                    ahPrice, ahPct, ahDate, ahTimeEt, captured));
        }
    }

    // =========================================================================
    // 2. 新浪美股历史日 K（供 60 日波动率影子试算与长假区间验证；按日缓存）
    // =========================================================================

    public Map<LocalDate, BigDecimal> fetchSinaUsDailyCloses(String sinaDailySymbol, LocalDate todayBeijing) {
        if (sinaDailySymbol == null || sinaDailySymbol.isBlank()) return Map.of();
        String key = sinaDailySymbol.trim().toLowerCase(Locale.ROOT);
        CachedDailySeries hit = dailyCache.get(key);
        if (hit != null && todayBeijing != null && todayBeijing.equals(hit.cachedOn())) {
            return hit.closesByDate();
        }
        try {
            String body = getText(SINA_US_DAILY_URL + key, SINA_REFERER, StandardCharsets.UTF_8, 9);
            Map<LocalDate, BigDecimal> map = parseSinaUsDailyCloses(body);
            if (!map.isEmpty() && todayBeijing != null) {
                dailyCache.put(key, new CachedDailySeries(todayBeijing, map));
            }
            return map;
        } catch (RuntimeException e) {
            log.debug("拉取新浪美股日 K 跳过 symbol={}: {}", key, MarketDataClient.shortReason(e));
            return hit != null ? hit.closesByDate() : Map.of();
        }
    }

    static Map<LocalDate, BigDecimal> parseSinaUsDailyCloses(String jsonp) {
        if (jsonp == null || jsonp.isBlank()) return Map.of();
        TreeMap<LocalDate, BigDecimal> out = new TreeMap<>();
        Matcher m = SINA_DAILY_BAR.matcher(jsonp);
        while (m.find()) {
            try {
                LocalDate d = LocalDate.parse(m.group(1));
                BigDecimal c = new BigDecimal(m.group(2));
                if (c.signum() > 0) {
                    out.put(d, c);
                }
            } catch (RuntimeException ignored) {
                // skip malformed entry
            }
        }
        return out;
    }

    // =========================================================================
    // 3. 隔夜专用美股新闻候选采集（不放宽全局 isHardNoise 门禁）
    // =========================================================================

    public List<RawOvernightNews> fetchDedicatedOvernightNews(LocalDateTime beijingNow, List<String> notes) {
        List<RawOvernightNews> all = new ArrayList<>();
        LocalDateTime ingested = beijingNow == null ? LocalDateTime.now(UsTradingCalendar.SHANGHAI) : beijingNow;

        // 1) 华尔街见闻美股频道快讯与文章流（国内直连稳定）
        if (!screenerCache.inCooldown(PROVIDER_US_NEWS_WSCN)) {
            try {
                String livesJson = getText(WSCN_LIVES_URL, "https://wallstreetcn.com/live/us-stock", StandardCharsets.UTF_8, 8);
                all.addAll(parseWscnLives(livesJson, ingested));
            } catch (RuntimeException e) {
                notes.add("华尔街见闻美股快讯暂不可达：" + MarketDataClient.shortReason(e));
            }
            try {
                String artJson = getText(WSCN_ARTICLES_URL, "https://wallstreetcn.com/", StandardCharsets.UTF_8, 8);
                all.addAll(parseWscnArticles(artJson, ingested));
            } catch (RuntimeException e) {
                log.debug("华尔街见闻美股文章流跳过：{}", MarketDataClient.shortReason(e));
            }
        }

        // 2) 新浪美股滚动新闻（lid=2516，国内直连稳定）
        if (!screenerCache.inCooldown(PROVIDER_US_NEWS_SINA)) {
            try {
                String sinaJson = getText(SINA_US_ROLL_URL, "https://finance.sina.com.cn/stock/usstock/", StandardCharsets.UTF_8, 8);
                all.addAll(parseSinaUsRoll(sinaJson, ingested));
            } catch (RuntimeException e) {
                notes.add("新浪美股滚动新闻暂不可达：" + MarketDataClient.shortReason(e));
            }
        }

        // 3) 可选境外英文一手 RSS（CNBC Tech + Markets，独立超时 + 熔断，默认关闭需生产机验证）
        if (overseasRssEnabled && !screenerCache.inCooldown(PROVIDER_US_NEWS_CNBC)) {
            try {
                String xmlTech = getText(CNBC_TECH_RSS, "https://www.cnbc.com/", StandardCharsets.UTF_8, 6);
                all.addAll(parseCnbcRss(xmlTech, "CNBC Tech", ingested));
                String xmlMkt = getText(CNBC_MARKETS_RSS, "https://www.cnbc.com/", StandardCharsets.UTF_8, 6);
                all.addAll(parseCnbcRss(xmlMkt, "CNBC Markets", ingested));
            } catch (RuntimeException e) {
                screenerCache.enterCooldown(PROVIDER_US_NEWS_CNBC);
                log.debug("境外 CNBC RSS 不可达，已进入隔离冷却：{}", MarketDataClient.shortReason(e));
            }
        }

        return all;
    }

    static List<RawOvernightNews> parseWscnLives(String json, LocalDateTime ingestedAt) {
        if (json == null || json.isBlank()) return List.of();
        try {
            JsonNode items = MAPPER.readTree(json).path("data").path("items");
            if (!items.isArray()) return List.of();
            List<RawOvernightNews> out = new ArrayList<>();
            for (JsonNode it : items) {
                String title = it.path("title").asText("").trim();
                String content = it.path("content_text").asText("").trim();
                if (title.isEmpty() && content.isEmpty()) continue;
                if (title.isEmpty()) {
                    title = content.length() > 72 ? content.substring(0, 71) + "…" : content;
                }
                long ep = it.path("display_time").asLong(0L);
                LocalDateTime pub = ep > 0
                        ? LocalDateTime.ofInstant(Instant.ofEpochSecond(ep), UsTradingCalendar.SHANGHAI)
                        : null;
                long id = it.path("id").asLong(0L);
                String url = id > 0 ? ("https://wallstreetcn.com/livenews/" + id) : null;
                String cls = classifyEvidenceClass(title, content, "华尔街见闻");
                out.add(new RawOvernightNews(title, content, "华尔街见闻·美股", cls, url, null, null, pub, ingestedAt));
            }
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }

    static List<RawOvernightNews> parseWscnArticles(String json, LocalDateTime ingestedAt) {
        if (json == null || json.isBlank()) return List.of();
        try {
            JsonNode items = MAPPER.readTree(json).path("data").path("items");
            if (!items.isArray()) return List.of();
            List<RawOvernightNews> out = new ArrayList<>();
            for (JsonNode wrap : items) {
                JsonNode res = wrap.path("resource");
                String title = res.path("title").asText("").trim();
                String summary = res.path("content_short").asText("").trim();
                if (title.isEmpty()) continue;
                long ep = res.path("display_time").asLong(0L);
                LocalDateTime pub = ep > 0
                        ? LocalDateTime.ofInstant(Instant.ofEpochSecond(ep), UsTradingCalendar.SHANGHAI)
                        : null;
                String uri = res.path("uri").asText("").trim();
                String cls = classifyEvidenceClass(title, summary, "华尔街见闻");
                out.add(new RawOvernightNews(
                        title, summary.isEmpty() ? title : summary,
                        "华尔街见闻", cls, uri.isEmpty() ? null : uri, null, null, pub, ingestedAt));
            }
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }

    static List<RawOvernightNews> parseSinaUsRoll(String json, LocalDateTime ingestedAt) {
        if (json == null || json.isBlank()) return List.of();
        try {
            JsonNode items = MAPPER.readTree(json).path("result").path("data");
            if (!items.isArray()) return List.of();
            List<RawOvernightNews> out = new ArrayList<>();
            for (JsonNode it : items) {
                String title = it.path("title").asText("").trim();
                String intro = it.path("intro").asText("").trim();
                if (title.isEmpty()) continue;
                long ep = parseLongSafe(it.path("ctime").asText("0"));
                LocalDateTime pub = ep > 0
                        ? LocalDateTime.ofInstant(Instant.ofEpochSecond(ep), UsTradingCalendar.SHANGHAI)
                        : null;
                String url = it.path("url").asText("").trim();
                String media = it.path("media_name").asText("新浪财经").trim();
                String cls = classifyEvidenceClass(title, intro, media);
                out.add(new RawOvernightNews(
                        title, intro.isEmpty() ? title : intro,
                        media.isEmpty() ? "新浪美股" : media,
                        cls, url.isEmpty() ? null : url, null, null, pub, ingestedAt));
            }
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }

    static List<RawOvernightNews> parseCnbcRss(String xml, String sourceLabel, LocalDateTime ingestedAt) {
        if (xml == null || xml.isBlank()) return List.of();
        try {
            String clean = xml.replaceFirst("^\\uFEFF", "").trim();
            javax.xml.parsers.DocumentBuilderFactory dbf = javax.xml.parsers.DocumentBuilderFactory.newInstance();
            dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            dbf.setFeature("http://xml.org/sax/features/external-general-entities", false);
            dbf.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            dbf.setXIncludeAware(false);
            dbf.setExpandEntityReferences(false);
            org.w3c.dom.Document doc = dbf.newDocumentBuilder()
                    .parse(new java.io.ByteArrayInputStream(clean.getBytes(StandardCharsets.UTF_8)));
            org.w3c.dom.NodeList nodes = doc.getElementsByTagName("item");
            List<RawOvernightNews> out = new ArrayList<>();
            for (int i = 0; i < Math.min(nodes.getLength(), 25); i++) {
                if (!(nodes.item(i) instanceof org.w3c.dom.Element el)) continue;
                String title = childText(el, "title");
                String desc = childText(el, "description").replaceAll("<[^>]*>", " ").replaceAll("\\s+", " ").trim();
                String link = childText(el, "link");
                String pubStr = childText(el, "pubDate");
                if (title.isEmpty()) continue;
                LocalDateTime pub = null;
                try {
                    pub = ZonedDateTime.parse(pubStr, DateTimeFormatter.RFC_1123_DATE_TIME)
                            .withZoneSameInstant(UsTradingCalendar.SHANGHAI)
                            .toLocalDateTime();
                } catch (RuntimeException ignored) {
                    // leave null when unparseable
                }
                out.add(new RawOvernightNews(
                        title, desc.isEmpty() ? title : desc,
                        sourceLabel, UsOvernightDTO.EVIDENCE_MEDIA,
                        link.isEmpty() ? null : link, null, null, pub, ingestedAt));
            }
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }

    static String classifyEvidenceClass(String title, String body, String source) {
        String text = (title == null ? "" : title) + " " + (body == null ? "" : body);
        if (text.contains("公告") || text.contains("SEC") || text.contains("财报") || text.contains("指引")
                || text.contains("披露") || text.contains("美联储纪要") || text.contains("官方声明")
                || text.contains("行政令") || text.contains("国务院") || text.contains("工信部")) {
            return UsOvernightDTO.EVIDENCE_OFFICIAL;
        }
        if (text.contains("汇总") || text.contains("早报") || text.contains("早餐") || text.contains("盘点")
                || text.contains("综述") || (source != null && source.contains("汇总"))) {
            return UsOvernightDTO.EVIDENCE_AGGREGATOR;
        }
        return UsOvernightDTO.EVIDENCE_MEDIA;
    }

    // =========================================================================
    // 4. A 股 ETF 独立批量采样（09:26 竞价 / 10:00 快照）+ 限频分时 1000 点补缺
    // =========================================================================

    public Map<String, RawQuote> fetchAShareBatchQuotes(List<String> tencentSymbols) {
        if (tencentSymbols == null || tencentSymbols.isEmpty()) return Map.of();
        return marketPulseClient.fetchQuotes(tencentSymbols, new ArrayList<>());
    }

    /**
     * 按单只标的查询腾讯当日分时（仅在 10:00 批量快照缺失时限频调用，严格校验日期与 1000 分钟点）。
     */
    public MinutePoint fetchTencentMinutePoint(String tencentSymbol, LocalDate expectedTradeDate, String hhmm) {
        if (tencentSymbol == null || tencentSymbol.isBlank() || expectedTradeDate == null) return null;
        String sym = tencentSymbol.trim().toLowerCase(Locale.ROOT);
        String targetMin = (hhmm == null || hhmm.isBlank()) ? "1000" : hhmm.trim();
        try {
            String body = getText(TENCENT_MINUTE_URL + sym, TENCENT_REFERER, StandardCharsets.UTF_8, 6);
            return parseTencentMinutePoint(body, sym, expectedTradeDate, targetMin);
        } catch (RuntimeException e) {
            log.debug("腾讯分时补缺跳过 symbol={}: {}", sym, MarketDataClient.shortReason(e));
            return null;
        }
    }

    static MinutePoint parseTencentMinutePoint(
            String json, String sym, LocalDate expectedTradeDate, String targetHhmm) {
        if (json == null || json.isBlank()) return null;
        try {
            JsonNode symNode = MAPPER.readTree(json).path("data").path(sym).path("data");
            String dateStr = symNode.path("date").asText("").trim();
            if (!dateStr.matches("\\d{8}")) return null;
            LocalDate actualDate = LocalDate.parse(dateStr, DateTimeFormatter.BASIC_ISO_DATE);
            if (!actualDate.equals(expectedTradeDate)) {
                return null;
            }
            JsonNode arr = symNode.path("data");
            if (!arr.isArray()) return null;
            for (JsonNode row : arr) {
                String line = row.asText("").trim();
                String[] parts = line.split("\\s+");
                if (parts.length >= 2 && targetHhmm.equals(parts[0])) {
                    BigDecimal px = positiveOrNull(parseDecimal(parts[1]));
                    BigDecimal turnover = parts.length >= 4 ? parseDecimal(parts[3]) : null;
                    if (px != null) {
                        return new MinutePoint(actualDate, targetHhmm, px, turnover);
                    }
                }
            }
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    // =========================================================================
    // 内部工具函数
    // =========================================================================

    private String getText(String url, String referer, Charset charset, int timeoutSec) {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(timeoutSec))
                    .header("User-Agent", UA)
                    .header("Referer", referer)
                    .GET()
                    .build();
            HttpResponse<byte[]> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IllegalStateException("HTTP " + resp.statusCode());
            }
            return new String(resp.body(), charset);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("请求被中断", e);
        } catch (Exception e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    static LocalDate parseSinaEtDate(String text, int year) {
        if (text == null || text.isBlank()) return null;
        Matcher m = SINA_ET_DATE.matcher(text.trim());
        if (!m.matches()) return null;
        Month month = switch (m.group(1).toLowerCase(Locale.ROOT)) {
            case "jan" -> Month.JANUARY;
            case "feb" -> Month.FEBRUARY;
            case "mar" -> Month.MARCH;
            case "apr" -> Month.APRIL;
            case "may" -> Month.MAY;
            case "jun" -> Month.JUNE;
            case "jul" -> Month.JULY;
            case "aug" -> Month.AUGUST;
            case "sep" -> Month.SEPTEMBER;
            case "oct" -> Month.OCTOBER;
            case "nov" -> Month.NOVEMBER;
            case "dec" -> Month.DECEMBER;
            default -> null;
        };
        if (month == null) return null;
        int day = parseIntSafe(m.group(2), -1);
        if (day < 1 || day > 31) return null;
        try {
            return LocalDate.of(year, month, day);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static LocalDate parseIsoDatePrefix(String ts) {
        if (ts == null || ts.length() < 10) return null;
        try {
            return LocalDate.parse(ts.substring(0, 10));
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String unquote(String s) {
        if (s == null) return "";
        String t = s.trim();
        if (t.endsWith(";")) t = t.substring(0, t.length() - 1).trim();
        if (t.startsWith("\"") && t.endsWith("\"") && t.length() >= 2) {
            return t.substring(1, t.length() - 1);
        }
        return t;
    }

    private static BigDecimal parseDecimal(String raw) {
        if (raw == null) return null;
        String s = raw.trim().replace(",", "").replace("%", "");
        if (s.isEmpty() || "--".equals(s) || "-".equals(s)) return null;
        try {
            return new BigDecimal(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static BigDecimal positiveOrNull(BigDecimal v) {
        return (v != null && v.signum() > 0) ? v : null;
    }

    private static int parseIntSafe(String s, int fallback) {
        try {
            return Integer.parseInt(s == null ? "" : s.trim());
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    private static long parseLongSafe(String s) {
        try {
            return Long.parseLong(s == null ? "" : s.trim());
        } catch (RuntimeException e) {
            return 0L;
        }
    }

    private static String childText(org.w3c.dom.Element el, String tag) {
        org.w3c.dom.NodeList nl = el.getElementsByTagName(tag);
        if (nl == null || nl.getLength() == 0) return "";
        String v = nl.item(0).getTextContent();
        return v == null ? "" : v.trim();
    }
}

package com.ai.daily.screener;

import com.ai.daily.screener.MarketPulseDTO.GlobalBenchmarkCard;
import com.ai.daily.screener.MarketPulseRuleEngine.GlobalSpec;
import com.ai.daily.screener.MarketPulseRuleEngine.RawBreadthFlow;
import com.ai.daily.screener.MarketPulseRuleEngine.RawNews;
import com.ai.daily.screener.MarketPulseRuleEngine.RawQuote;
import com.ai.daily.screener.MarketPulseRuleEngine.RawTurnoverHistory;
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
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 「大盘 + ETF 消息面看板」多源抓取客户端（ADR-017 / ADR-018）。
 *
 * <p>实测字段位置：
 * <ul>
 *   <li>腾讯行情（88 字段）：[3]现价、[4]昨收、[5]今开、[31]涨跌额、[32]涨跌幅%、[33]最高、[34]最低、
 *       [37]成交额(万)、[45]总市值/规模(亿)、[49]量比、[77]ETF实时折溢价率%、[78]ETF实时IOPV参考净值。</li>
 *   <li>全球隔夜风向：腾讯 {@code usIXIC,usINX,usHXC,hkHSI,hkHSTECH} + 新浪 {@code gb_sox,znb_NKY,hf_CHA50CFD,hf_OIL,hf_GC,DINIW,fx_susdcnh}。</li>
 * </ul>
 */
@Slf4j
@Component
public class MarketPulseClient {

    public static final String PROVIDER_SINA_7X24 = "sina-7x24";
    public static final String PROVIDER_SOHU_INDEX = "sohu-index";
    public static final String PROVIDER_CLS_BREADTH = "cls-breadth";

    private static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36";

    private static final Charset GBK = Charset.forName("GBK");
    private static final BigDecimal WAN = BigDecimal.valueOf(10_000L);
    private static final BigDecimal YI = BigDecimal.valueOf(100_000_000L);
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100L);
    private static final DateTimeFormatter COMPACT_DT = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
    private static final DateTimeFormatter STANDARD_DT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter SHORT_DT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final DateTimeFormatter COMPACT_DAY = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final ZoneId SHANGHAI_ZONE = ZoneId.of("Asia/Shanghai");
    private static final ZoneId NEW_YORK_ZONE = ZoneId.of("America/New_York");

    static final String TENCENT_QUOTE_URL = "https://qt.gtimg.cn/q=";
    static final String TENCENT_REFERER = "https://gu.qq.com/";
    static final String SINA_QUOTE_URL = "https://hq.sinajs.cn/list=";
    static final String SINA_REFERER = "https://finance.sina.com.cn/";

    static final String TENCENT_GLOBAL_QUERY = "usIXIC,usINX,usHXC,hkHSI,hkHSTECH";
    static final String SINA_GLOBAL_QUERY = "gb_sox,znb_NKY,hf_CHA50CFD,hf_OIL,hf_GC,DINIW,fx_susdcnh";

    static final String SOHU_HIS_HQ_URL = "https://q.stock.sohu.com/hisHq";
    static final String SOHU_REFERER = "https://q.stock.sohu.com/";

    static final String CLS_BREADTH_URL =
            "https://x-quote.cls.cn/quote/index/home?app=CailianpressWeb&os=web&sv=7.7.5";
    static final String CLS_REFERER = "https://www.cls.cn/";

    static final String EASTMONEY_BREADTH_URL =
            "https://push2.eastmoney.com/api/qt/ulist.np/get"
                    + "?fltt=2&invt=2&secids=1.000001,0.399001,0.899050"
                    + "&fields=f12,f14,f2,f3,f4,f6,f18,f62,f104,f105,f106";
    static final String EASTMONEY_QUOTE_REFERER = "https://quote.eastmoney.com/";

    static final String SINA_7X24_HOST = "https://zhibo.sina.com.cn/api/zhibo/feed";
    static final String SINA_7X24_REFERER = "https://finance.sina.com.cn/7x24/";
    static final List<Integer> SINA_7X24_TAGS = List.of(10, 9, 2, 102);
    static final int SINA_7X24_PAGE_SIZE = 22;

    private static final ObjectMapper MAPPER =
            new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private final RestTemplate restTemplate;
    private final ScreenerCache screenerCache;

    public MarketPulseClient(@Qualifier("marketRestTemplate") RestTemplate restTemplate,
                             ScreenerCache screenerCache) {
        this.restTemplate = restTemplate;
        this.screenerCache = screenerCache;
    }

    // ==================================================================
    // 1. 大盘指数 + ETF 批量实时报价（含高低开、量比、IOPV 与实时折溢价率）
    // ==================================================================

    public Map<String, RawQuote> fetchQuotes(List<String> symbols, List<String> degradations) {
        List<String> valid = sanitizeSymbols(symbols);
        if (valid.isEmpty()) return Map.of();

        Map<String, RawQuote> out = new LinkedHashMap<>();
        if (!screenerCache.inCooldown(AltQuoteSource.PROVIDER_TENCENT)) {
            try {
                for (int i = 0; i < valid.size(); i += 45) {
                    List<String> batch = valid.subList(i, Math.min(i + 45, valid.size()));
                    String body = fetchText(URI.create(TENCENT_QUOTE_URL + String.join(",", batch)),
                            TENCENT_REFERER, GBK);
                    parseTencentQuotes(body, out);
                }
                if (!out.isEmpty()) {
                    return out;
                }
            } catch (MarketDataException.MarketDataRateLimitedException e) {
                screenerCache.enterCooldown(AltQuoteSource.PROVIDER_TENCENT);
                degradations.add("腾讯实时行情触发限流保护，已自动切换新浪行情源兜底");
            } catch (RuntimeException e) {
                log.warn("腾讯批量行情读取异常，尝试新浪兜底：{}", MarketDataClient.shortReason(e));
                degradations.add("腾讯实时行情暂不可达，已切换新浪行情源兜底");
            }
        }

        if (!screenerCache.inCooldown(AltQuoteSource.PROVIDER_SINA)) {
            List<String> sinaSymbols = valid.stream()
                    .filter(s -> s.startsWith("sh") || s.startsWith("sz"))
                    .toList();
            try {
                for (int i = 0; i < sinaSymbols.size(); i += 45) {
                    List<String> batch = sinaSymbols.subList(i, Math.min(i + 45, sinaSymbols.size()));
                    String body = fetchText(URI.create(SINA_QUOTE_URL + String.join(",", batch)),
                            SINA_REFERER, GBK);
                    parseSinaQuotes(body, out);
                }
            } catch (MarketDataException.MarketDataRateLimitedException e) {
                screenerCache.enterCooldown(AltQuoteSource.PROVIDER_SINA);
                degradations.add("新浪实时行情源触发限流保护");
            } catch (RuntimeException e) {
                log.warn("新浪兜底行情读取异常：{}", MarketDataClient.shortReason(e));
                degradations.add("实时行情源暂不可达（" + MarketDataClient.shortReason(e) + "）");
            }
        }
        return out;
    }

    static void parseTencentQuotes(String body, Map<String, RawQuote> out) {
        if (body == null || body.isBlank()) return;
        for (String statement : body.split(";")) {
            String trimmed = statement.trim();
            if (!trimmed.startsWith("v_") || !trimmed.contains("=")) continue;
            int eq = trimmed.indexOf('=');
            String symbol = trimmed.substring(2, eq).trim().toLowerCase();
            String payload = unquote(trimmed.substring(eq + 1));
            if (payload.isEmpty()) continue;
            String[] f = payload.split("~", -1);
            if (f.length < 46) continue;

            String name = f[1] == null ? "" : f[1].trim();
            String code = symbol.length() >= 8 ? symbol.substring(2) : f[2].trim();
            BigDecimal price = MarketDataClient.parseDecimal(f[3]);
            BigDecimal prevClose = MarketDataClient.parseDecimal(f[4]);
            BigDecimal openPrice = positiveOrNull(MarketDataClient.parseDecimal(f[5]));
            BigDecimal change = MarketDataClient.parseDecimal(f[31]);
            BigDecimal pct = MarketDataClient.parseDecimal(f[32]);
            BigDecimal highPrice = positiveOrNull(MarketDataClient.parseDecimal(f[33]));
            BigDecimal lowPrice = positiveOrNull(MarketDataClient.parseDecimal(f[34]));
            BigDecimal amountWan = MarketDataClient.parseDecimal(f[37]);
            BigDecimal capYi = MarketDataClient.parseDecimal(f[45]);
            BigDecimal volumeRatio = f.length > 49 ? positiveOrNull(MarketDataClient.parseDecimal(f[49])) : null;
            BigDecimal iopv = f.length > 78 ? positiveOrNull(MarketDataClient.parseDecimal(f[78])) : null;
            BigDecimal premiumRate = (f.length > 77 && iopv != null)
                    ? MarketDataClient.parseDecimal(f[77])
                    : null;
            if (premiumRate == null && price != null && iopv != null && iopv.signum() > 0) {
                premiumRate = price.subtract(iopv).multiply(HUNDRED).divide(iopv, 2, RoundingMode.HALF_UP);
            }
            LocalDateTime qt = parseCompactTime(f[30]);

            if (change == null && price != null && prevClose != null) {
                change = price.subtract(prevClose);
            }
            if (pct == null && price != null && prevClose != null && prevClose.signum() > 0) {
                pct = price.subtract(prevClose)
                        .multiply(HUNDRED)
                        .divide(prevClose, 2, RoundingMode.HALF_UP);
            }

            out.put(symbol, new RawQuote(
                    symbol,
                    code,
                    name,
                    price,
                    prevClose,
                    openPrice,
                    highPrice,
                    lowPrice,
                    change,
                    pct,
                    amountWan == null ? null : amountWan.multiply(WAN),
                    capYi == null ? null : capYi.multiply(YI),
                    volumeRatio,
                    iopv,
                    premiumRate,
                    qt,
                    AltQuoteSource.PROVIDER_TENCENT
            ));
        }
    }

    static void parseSinaQuotes(String body, Map<String, RawQuote> out) {
        if (body == null || body.isBlank()) return;
        for (String statement : body.split(";")) {
            String trimmed = statement.trim();
            int marker = trimmed.indexOf("hq_str_");
            int eq = trimmed.indexOf('=');
            if (marker < 0 || eq < 0 || eq <= marker) continue;
            String symbol = trimmed.substring(marker + "hq_str_".length(), eq).trim().toLowerCase();
            String payload = unquote(trimmed.substring(eq + 1));
            if (payload.isEmpty()) continue;
            String[] f = payload.split(",", -1);
            if (f.length < 32) continue;

            String name = f[0].trim();
            String code = symbol.length() >= 8 ? symbol.substring(2) : symbol;
            BigDecimal openPrice = positiveOrNull(MarketDataClient.parseDecimal(f[1]));
            BigDecimal prevClose = MarketDataClient.parseDecimal(f[2]);
            BigDecimal price = MarketDataClient.parseDecimal(f[3]);
            BigDecimal highPrice = positiveOrNull(MarketDataClient.parseDecimal(f[4]));
            BigDecimal lowPrice = positiveOrNull(MarketDataClient.parseDecimal(f[5]));
            BigDecimal amountYuan = MarketDataClient.parseDecimal(f[9]);
            BigDecimal change = (price != null && prevClose != null) ? price.subtract(prevClose) : null;
            BigDecimal pct = AltQuoteSource.derivedPctChange(price, prevClose);
            LocalDateTime qt = parseSinaTime(f[30], f[31]);

            out.put(symbol, new RawQuote(
                    symbol, code, name, price, prevClose, openPrice, highPrice, lowPrice,
                    change, pct, amountYuan, null, null, null, null, qt, AltQuoteSource.PROVIDER_SINA
            ));
        }
    }

    // ==================================================================
    // 1.5 全球隔夜与跨市场风向条（美股/港股/A50期指/纽约黄金/离岸人民币）
    // ==================================================================

    public Map<String, GlobalBenchmarkCard> fetchGlobalBenchmarks() {
        Map<String, GlobalBenchmarkCard> out = new LinkedHashMap<>();
        Map<String, GlobalSpec> specBySym = new LinkedHashMap<>();
        for (GlobalSpec gs : MarketPulseRuleEngine.GLOBAL_BENCHMARKS) {
            specBySym.put(gs.symbol(), gs);
        }

        if (!screenerCache.inCooldown(AltQuoteSource.PROVIDER_TENCENT)) {
            try {
                String body = fetchText(URI.create(TENCENT_QUOTE_URL + TENCENT_GLOBAL_QUERY), TENCENT_REFERER, GBK);
                parseTencentGlobalQuotes(body, specBySym, out);
            } catch (RuntimeException e) {
                log.debug("全球指数腾讯源暂不可达：{}", MarketDataClient.shortReason(e));
            }
        }

        if (!screenerCache.inCooldown(AltQuoteSource.PROVIDER_SINA)) {
            try {
                String body = fetchText(URI.create(SINA_QUOTE_URL + SINA_GLOBAL_QUERY), SINA_REFERER, GBK);
                parseSinaGlobalQuotes(body, specBySym, out);
            } catch (RuntimeException e) {
                log.debug("全球期货/汇率新浪源暂不可达：{}", MarketDataClient.shortReason(e));
            }
        }
        return out;
    }

    static void parseTencentGlobalQuotes(
            String body, Map<String, GlobalSpec> specBySym, Map<String, GlobalBenchmarkCard> out) {
        if (body == null || body.isBlank()) return;
        for (String statement : body.split(";")) {
            String trimmed = statement.trim();
            if (!trimmed.startsWith("v_") || !trimmed.contains("=")) continue;
            int eq = trimmed.indexOf('=');
            String rawSym = trimmed.substring(2, eq).trim();
            GlobalSpec spec = specBySym.get(rawSym);
            if (spec == null) continue;
            String payload = unquote(trimmed.substring(eq + 1));
            String[] f = payload.split("~", -1);
            if (f.length < 33) continue;
            BigDecimal price = positiveOrNull(MarketDataClient.parseDecimal(f[3]));
            BigDecimal pct = MarketDataClient.parseDecimal(f[32]);
            if (price == null) continue;
            String timeText = f[30] == null ? null : f[30].trim();
            out.put(spec.symbol(), buildGlobalBenchmarkCard(
                    spec,
                    price.setScale(2, RoundingMode.HALF_UP),
                    pct == null ? null : pct.setScale(2, RoundingMode.HALF_UP),
                    timeText,
                    spec.symbol().startsWith("us")
            ));
        }
    }

    static void parseSinaGlobalQuotes(
            String body, Map<String, GlobalSpec> specBySym, Map<String, GlobalBenchmarkCard> out) {
        if (body == null || body.isBlank()) return;
        for (String statement : body.split(";")) {
            String trimmed = statement.trim();
            int marker = trimmed.indexOf("hq_str_");
            int eq = trimmed.indexOf('=');
            if (marker < 0 || eq < 0 || eq <= marker) continue;
            String rawSym = trimmed.substring(marker + "hq_str_".length(), eq).trim();
            GlobalSpec spec = specBySym.get(rawSym);
            if (spec == null) continue;
            String payload = unquote(trimmed.substring(eq + 1));
            if (payload.isEmpty()) continue;
            String[] f = payload.split(",", -1);

            if (rawSym.startsWith("hf_") && f.length >= 13) {
                // 新浪国际期货（A50/原油/黄金）：[0]最新价, [6]时间, [7]昨结算, [12]日期
                BigDecimal price = positiveOrNull(MarketDataClient.parseDecimal(f[0]));
                BigDecimal prevSettle = positiveOrNull(MarketDataClient.parseDecimal(f[7]));
                if (price == null) continue;
                BigDecimal pct = AltQuoteSource.derivedPctChange(price, prevSettle);
                String qt = (f[12].trim() + " " + f[6].trim()).trim();
                out.put(spec.symbol(), buildGlobalBenchmarkCard(
                        spec, price.setScale(2, RoundingMode.HALF_UP), pct, qt, false));
            } else if (rawSym.startsWith("gb_") && f.length >= 4) {
                // 新浪美股/行业指数（如费城半导体 gb_sox）：[0]名称, [1]最新价, [2]涨跌幅%, [3]北京时间
                BigDecimal price = positiveOrNull(MarketDataClient.parseDecimal(f[1]));
                BigDecimal pct = MarketDataClient.parseDecimal(f[2]);
                if (price == null) continue;
                out.put(spec.symbol(), buildGlobalBenchmarkCard(
                        spec,
                        price.setScale(2, RoundingMode.HALF_UP),
                        pct == null ? null : pct.setScale(2, RoundingMode.HALF_UP),
                        f[3].trim(),
                        false
                ));
            } else if ((rawSym.startsWith("znb_") || rawSym.startsWith("b_")) && f.length >= 4) {
                // 新浪亚太/全球指数（如日经225 znb_NKY）：[0]名称, [1]最新价, [2]涨跌额, [3]涨跌幅%, [6]日期, [7]时间
                BigDecimal price = positiveOrNull(MarketDataClient.parseDecimal(f[1]));
                BigDecimal pct = MarketDataClient.parseDecimal(f[3]);
                if (price == null) continue;
                String qt = f.length >= 8 ? (f[6].trim() + " " + f[7].trim()).trim() : null;
                out.put(spec.symbol(), buildGlobalBenchmarkCard(
                        spec,
                        price.setScale(2, RoundingMode.HALF_UP),
                        pct == null ? null : pct.setScale(2, RoundingMode.HALF_UP),
                        qt,
                        false
                ));
            } else if (("fx_susdcnh".equals(rawSym) || "DINIW".equals(rawSym)) && f.length >= 10) {
                // 新浪外汇/美元指数：[0]北京时间, [1]现价, [3]昨收, [8]现价, 尾部字段含 YYYY-MM-DD（DINIW 在 [10]，fx_susdcnh 在 [17]）
                BigDecimal price = positiveOrNull(MarketDataClient.parseDecimal(f[8]));
                if (price == null) price = positiveOrNull(MarketDataClient.parseDecimal(f[1]));
                BigDecimal prev = positiveOrNull(MarketDataClient.parseDecimal(f[3]));
                if (price == null) continue;
                BigDecimal pct = AltQuoteSource.derivedPctChange(price, prev);
                int scale = "fx_susdcnh".equals(rawSym) ? 4 : 2;
                String datePart = extractTrailingIsoDate(f, 10);
                String qt = datePart != null ? (datePart + " " + f[0].trim()).trim() : f[0].trim();
                out.put(spec.symbol(), buildGlobalBenchmarkCard(
                        spec, price.setScale(scale, RoundingMode.HALF_UP), pct, qt, false));
            }
        }
    }

    /** 从新浪外汇/指数数组末尾向前定位 YYYY-MM-DD 日期字段（兼容 DINIW[10] 与 fx_susdcnh[17]）。 */
    private static String extractTrailingIsoDate(String[] fields, int minIdx) {
        if (fields == null) return null;
        for (int i = fields.length - 1; i >= minIdx; i--) {
            String cell = fields[i] == null ? "" : fields[i].trim();
            if (cell.matches("\\d{4}-\\d{2}-\\d{2}")) {
                return cell;
            }
        }
        return null;
    }

    /**
     * 统一规范全球跨市场时间戳：
     * <ul>
     *   <li>腾讯美股（{@code us*}）原始为美东时间（EST/EDT），自动换算北京时间 {@code quoteTimeBeijing} 并保留美东交易日 {@code marketTradeDate}；</li>
     *   <li>新浪美股指数（{@code gb_sox}）原始为北京时间，自动反推对应美东交易日 {@code marketTradeDate}，与纳指/标普口径完全一致；</li>
     *   <li>港股（斜杠转连字符）、日经、期货、外汇统一输出标准 {@code yyyy-MM-dd HH:mm:ss} 北京时间。</li>
     * </ul>
     */
    static GlobalBenchmarkCard buildGlobalBenchmarkCard(
            GlobalSpec spec,
            BigDecimal price,
            BigDecimal pct,
            String rawQuoteTime,
            boolean rawIsUsEastern) {
        String normalizedRaw = rawQuoteTime == null ? null : rawQuoteTime.trim().replace('/', '-');
        if (normalizedRaw != null && normalizedRaw.isEmpty()) {
            normalizedRaw = null;
        }
        LocalDateTime parsed = parseFlexibleDateTime(normalizedRaw);
        String quoteTimeOut = parsed != null ? parsed.format(STANDARD_DT) : normalizedRaw;
        String quoteTimeBeijing = null;
        String marketTradeDate = null;
        String note = null;

        if (parsed != null) {
            if (rawIsUsEastern) {
                ZonedDateTime ny = ZonedDateTime.of(parsed, NEW_YORK_ZONE);
                ZonedDateTime bj = ny.withZoneSameInstant(SHANGHAI_ZONE);
                quoteTimeBeijing = bj.format(STANDARD_DT);
                marketTradeDate = ny.toLocalDate().toString();
                note = "美东 " + ny.format(SHORT_DT) + "（北京时间 " + bj.format(SHORT_DT) + "）";
            } else if (spec.symbol().startsWith("gb_")) {
                ZonedDateTime bj = ZonedDateTime.of(parsed, SHANGHAI_ZONE);
                ZonedDateTime ny = bj.withZoneSameInstant(NEW_YORK_ZONE);
                quoteTimeBeijing = bj.format(STANDARD_DT);
                marketTradeDate = ny.toLocalDate().toString();
                note = "美东 " + ny.format(SHORT_DT) + "（北京时间 " + bj.format(SHORT_DT) + "）";
            } else {
                quoteTimeBeijing = parsed.format(STANDARD_DT);
                marketTradeDate = parsed.toLocalDate().toString();
                note = "北京时间 " + parsed.format(SHORT_DT);
            }
        } else if (normalizedRaw != null && normalizedRaw.length() >= 10
                && normalizedRaw.substring(0, 10).matches("\\d{4}-\\d{2}-\\d{2}")) {
            marketTradeDate = normalizedRaw.substring(0, 10);
            if (!rawIsUsEastern) {
                quoteTimeBeijing = normalizedRaw;
                note = "北京时间 " + normalizedRaw;
            } else {
                note = "美东 " + normalizedRaw;
            }
        }

        return new GlobalBenchmarkCard(
                spec.symbol(),
                spec.name(),
                spec.regionTag(),
                price,
                pct,
                quoteTimeOut,
                quoteTimeBeijing,
                marketTradeDate,
                note
        );
    }

    private static LocalDateTime parseFlexibleDateTime(String s) {
        if (s == null || s.isBlank()) return null;
        String clean = s.trim().replace('/', '-');
        LocalDateTime std = parseStandardTime(clean);
        if (std != null) return std;
        if (clean.matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}")) {
            return parseStandardTime(clean + ":00");
        }
        return null;
    }

    // ==================================================================
    // 2. 两市历史日线成交额（搜狐证券指数日线）
    // ==================================================================

    public RawTurnoverHistory fetchTurnoverHistory(LocalDate today, List<String> degradations) {
        if (screenerCache.inCooldown(PROVIDER_SOHU_INDEX)) {
            return null;
        }
        String start = today.minusDays(14).format(COMPACT_DAY);
        String end = today.format(COMPACT_DAY);
        String url = SOHU_HIS_HQ_URL + "?code=zs_000001,zs_399001&start=" + start
                + "&end=" + end + "&stat=1&order=D&period=d&rt=json";
        try {
            String body = fetchText(URI.create(url), SOHU_REFERER, StandardCharsets.UTF_8);
            return parseSohuTurnoverHistory(body);
        } catch (MarketDataException.MarketDataRateLimitedException e) {
            screenerCache.enterCooldown(PROVIDER_SOHU_INDEX);
            degradations.add("指数历史成交额对比源限流冷却中");
            return null;
        } catch (RuntimeException e) {
            log.warn("读取搜狐指数历史成交额失败：{}", MarketDataClient.shortReason(e));
            return null;
        }
    }

    static RawTurnoverHistory parseSohuTurnoverHistory(String jsonText) {
        if (jsonText == null || jsonText.isBlank()) return null;
        try {
            JsonNode root = MAPPER.readTree(jsonText);
            if (!root.isArray()) return null;
            TreeMap<LocalDate, BigDecimal> shByDate = new TreeMap<>();
            TreeMap<LocalDate, BigDecimal> szByDate = new TreeMap<>();

            for (JsonNode node : root) {
                String code = node.path("code").asText("");
                JsonNode hq = node.path("hq");
                if (!hq.isArray()) continue;
                TreeMap<LocalDate, BigDecimal> target =
                        "zs_000001".equals(code) ? shByDate : ("zs_399001".equals(code) ? szByDate : null);
                if (target == null) continue;
                for (JsonNode bar : hq) {
                    if (!bar.isArray() || bar.size() < 9) continue;
                    LocalDate d = parseDateQuietly(bar.get(0).asText(""));
                    BigDecimal amtWan = MarketDataClient.parseDecimal(bar.get(8).asText(""));
                    if (d != null && amtWan != null && amtWan.signum() > 0) {
                        target.put(d, amtWan.multiply(WAN));
                    }
                }
            }

            List<LocalDate> commonDates = new ArrayList<>();
            for (LocalDate d : shByDate.keySet()) {
                if (szByDate.containsKey(d)) {
                    commonDates.add(d);
                }
            }
            if (commonDates.size() < 2) return null;
            LocalDate latest = commonDates.get(commonDates.size() - 1);
            LocalDate prev = commonDates.get(commonDates.size() - 2);
            return new RawTurnoverHistory(
                    latest,
                    shByDate.get(latest).add(szByDate.get(latest)),
                    prev,
                    shByDate.get(prev).add(szByDate.get(prev))
            );
        } catch (Exception e) {
            log.warn("解析指数历史成交额 JSON 失败：{}", e.getMessage());
            return null;
        }
    }

    // ==================================================================
    // 3. 全 A 股涨跌家数（主源：财联社轻量接口，零东财风控；降级兜底：东财 ulist.np）
    // ==================================================================

    public RawBreadthFlow fetchMarketBreadthAndFlow(List<String> degradations) {
        // 1) 主源：财联社 x-quote.cls.cn（单次 ~1.5KB JSON，直出全市场涨/跌/平与涨跌停家数，不触发东财云机房风控）
        if (!screenerCache.inCooldown(PROVIDER_CLS_BREADTH)) {
            try {
                String body = fetchText(URI.create(CLS_BREADTH_URL), CLS_REFERER, StandardCharsets.UTF_8);
                RawBreadthFlow cls = parseClsBreadth(body);
                if (cls != null && (cls.upCount() > 0 || cls.downCount() > 0)) {
                    return cls;
                }
            } catch (MarketDataException.MarketDataRateLimitedException e) {
                screenerCache.enterCooldown(PROVIDER_CLS_BREADTH);
                log.warn("财联社涨跌家数源触发限流，降级至备用源");
            } catch (RuntimeException e) {
                log.debug("读取财联社涨跌家数失败，降级至备用源：{}", MarketDataClient.shortReason(e));
            }
        }

        // 2) 备用降级：东财 ulist.np（仅当财联社不可用且东财不在冷却期时才调用）
        if (screenerCache.inCooldown(MarketDataClient.PROVIDER_EASTMONEY)) {
            long mins = screenerCache.cooldownRemainingMinutes(MarketDataClient.PROVIDER_EASTMONEY);
            String msg = "涨跌家数源处于限流保护冷却期（约剩 " + mins + " 分钟），大盘点位与消息面不受影响";
            degradations.add(msg);
            return new RawBreadthFlow(0, 0, 0, null, msg);
        }
        try {
            String body = MarketDataClient.fetchBody(
                    restTemplate, URI.create(EASTMONEY_BREADTH_URL), EASTMONEY_QUOTE_REFERER);
            return parseEastMoneyBreadth(body);
        } catch (MarketDataException.MarketDataRateLimitedException e) {
            screenerCache.enterCooldown(MarketDataClient.PROVIDER_EASTMONEY);
            String msg = "涨跌家数源触发限流保护，已暂停请求（不自动重试）";
            degradations.add(msg);
            return new RawBreadthFlow(0, 0, 0, null, msg);
        } catch (RuntimeException e) {
            log.warn("读取大盘涨跌家数失败：{}", MarketDataClient.shortReason(e));
            String msg = "涨跌家数暂不可达（" + MarketDataClient.shortReason(e) + "）";
            degradations.add(msg);
            return new RawBreadthFlow(0, 0, 0, null, msg);
        }
    }

    static RawBreadthFlow parseClsBreadth(String jsonText) {
        if (jsonText == null || jsonText.isBlank()) return null;
        try {
            JsonNode root = MAPPER.readTree(jsonText);
            JsonNode ud = root.path("data").path("up_down_dis");
            if (ud.isMissingNode() || !ud.isObject()) return null;
            int up = Math.max(0, ud.path("rise_num").asInt(0));
            int down = Math.max(0, ud.path("fall_num").asInt(0));
            int flat = Math.max(0, ud.path("flat_num").asInt(0));
            if (up <= 0 && down <= 0) return null;

            int limitUp = Math.max(0, ud.path("up_num").asInt(0));
            int limitDown = Math.max(0, ud.path("down_num").asInt(0));
            StringBuilder note = new StringBuilder();
            note.append("涨停 ").append(limitUp).append(" / 跌停 ").append(limitDown);
            JsonNode avgRise = ud.get("average_rise");
            if (avgRise != null && avgRise.isNumber()) {
                BigDecimal avgPct = avgRise.decimalValue().multiply(HUNDRED).setScale(2, RoundingMode.HALF_UP);
                note.append(" · 均涨 ").append(avgPct.signum() > 0 ? "+" : "").append(avgPct).append("%");
            }
            note.append("（财联社）");
            return new RawBreadthFlow(up, down, flat, null, note.toString(), PROVIDER_CLS_BREADTH);
        } catch (Exception e) {
            log.debug("解析财联社涨跌家数失败：{}", e.getMessage());
            return null;
        }
    }

    static RawBreadthFlow parseEastMoneyBreadth(String jsonText) {
        if (jsonText == null || jsonText.isBlank()) {
            return new RawBreadthFlow(0, 0, 0, null, "涨跌家数返回为空");
        }
        try {
            JsonNode root = MAPPER.readTree(jsonText);
            JsonNode diff = root.path("data").path("diff");
            if (!diff.isArray() || diff.isEmpty()) {
                return new RawBreadthFlow(0, 0, 0, null, "涨跌家数数据结构为空");
            }
            int up = 0;
            int down = 0;
            int flat = 0;
            BigDecimal netInflow = BigDecimal.ZERO;
            boolean hasFlow = false;

            for (JsonNode row : diff) {
                up += Math.max(0, row.path("f104").asInt(0));
                down += Math.max(0, row.path("f105").asInt(0));
                flat += Math.max(0, row.path("f106").asInt(0));
                JsonNode f62 = row.get("f62");
                if (f62 != null && f62.isNumber()) {
                    netInflow = netInflow.add(f62.decimalValue());
                    hasFlow = true;
                }
            }
            return new RawBreadthFlow(up, down, flat, hasFlow ? netInflow : null, null, MarketDataClient.PROVIDER_EASTMONEY);
        } catch (Exception e) {
            return new RawBreadthFlow(0, 0, 0, null, "涨跌家数解析异常");
        }
    }

    // ==================================================================
    // 4. 新浪 7x24 实时全球财经快讯
    // ==================================================================

    public List<RawNews> fetchSina7x24Feed(List<String> degradations) {
        if (screenerCache.inCooldown(PROVIDER_SINA_7X24)) {
            degradations.add("新浪 7x24 快讯源冷却中，暂用补充资讯源与本地事件库");
            return List.of();
        }
        Map<String, RawNews> byId = new LinkedHashMap<>();
        int okTags = 0;
        for (int tagId : SINA_7X24_TAGS) {
            String url = SINA_7X24_HOST + "?page=1&page_size=" + SINA_7X24_PAGE_SIZE
                    + "&zhibo_id=152&tag_id=" + tagId + "&dire=f&dpc=1";
            try {
                String body = fetchText(URI.create(url), SINA_7X24_REFERER, StandardCharsets.UTF_8);
                List<RawNews> parsed = parseSina7x24Json(body);
                okTags++;
                for (RawNews item : parsed) {
                    String key = (item.url() != null && !item.url().isBlank())
                            ? item.url()
                            : (item.publishedAt() + "|" + item.rawContent());
                    byId.putIfAbsent(key, item);
                }
            } catch (MarketDataException.MarketDataRateLimitedException e) {
                screenerCache.enterCooldown(PROVIDER_SINA_7X24);
                degradations.add("新浪 7x24 快讯源触发限流保护");
                break;
            } catch (RuntimeException e) {
                log.warn("读取新浪 7x24 快讯失败 tagId={}：{}", tagId, MarketDataClient.shortReason(e));
            }
        }
        if (okTags == 0) {
            degradations.add("新浪 7x24 实时快讯源暂不可达，已回退补充资讯源");
        }
        return List.copyOf(byId.values());
    }

    static List<RawNews> parseSina7x24Json(String jsonText) {
        if (jsonText == null || jsonText.isBlank()) return List.of();
        try {
            JsonNode root = MAPPER.readTree(jsonText);
            JsonNode list = root.path("result").path("data").path("feed").path("list");
            if (!list.isArray()) return List.of();
            List<RawNews> out = new ArrayList<>();
            for (JsonNode item : list) {
                String richText = item.path("rich_text").asText("").trim();
                if (richText.isEmpty()) continue;
                LocalDateTime pub = parseStandardTime(item.path("create_time").asText(""));
                String docUrl = item.path("docurl").asText("").trim();
                if (docUrl.isEmpty()) {
                    docUrl = item.path("wapurl").asText("").trim();
                }
                List<String> tags = new ArrayList<>();
                JsonNode tagArr = item.path("tag");
                if (tagArr.isArray()) {
                    for (JsonNode t : tagArr) {
                        String name = t.path("name").asText("").trim();
                        if (!name.isEmpty()) tags.add(name);
                    }
                }
                out.add(new RawNews(
                        "",
                        richText,
                        pub,
                        "新浪财经 7x24",
                        docUrl.isEmpty() ? null : docUrl,
                        tags
                ));
            }
            return out;
        } catch (Exception e) {
            log.warn("解析新浪 7x24 快讯 JSON 失败：{}", e.getMessage());
            return List.of();
        }
    }

    // ==================================================================
    // 5. 东财资讯关键词补充搜索
    // ==================================================================

    public List<RawNews> fetchEastMoneyNewsWithContent(String keyword, int limit) {
        if (keyword == null || keyword.isBlank()
                || screenerCache.inCooldown(EastMoneyNewsClient.ORIGIN)) {
            return List.of();
        }
        try {
            String body = MarketDataClient.fetchBody(
                    restTemplate,
                    URI.create(EastMoneyNewsClient.searchUrl(keyword.strip())),
                    EastMoneyNewsClient.REFERER);
            JsonNode root = NewsWire.jsonp(body, EastMoneyNewsClient.CALLBACK);
            return parseEastMoneyArticles(root, keyword.strip(), Math.max(1, limit));
        } catch (MarketDataException.MarketDataRateLimitedException e) {
            screenerCache.enterCooldown(EastMoneyNewsClient.ORIGIN);
            return List.of();
        } catch (RuntimeException e) {
            log.warn("补充检索东财资讯失败 keyword={}：{}", keyword, MarketDataClient.shortReason(e));
            return List.of();
        }
    }

    static List<RawNews> parseEastMoneyArticles(JsonNode root, String tagLabel, int limit) {
        JsonNode rows = root.path("result").path(EastMoneyNewsClient.TYPE);
        if (!rows.isArray()) return List.of();
        List<RawNews> out = new ArrayList<>();
        for (JsonNode row : rows) {
            if (out.size() >= limit) break;
            String title = NewsWire.text(row.get("title"));
            String content = NewsWire.text(row.get("content"));
            String url = NewsWire.text(row.get("url"));
            String dateStr = NewsWire.text(row.get("date"));
            String media = NewsWire.text(row.get("mediaName"));
            if (title == null || url == null) continue;
            LocalDateTime pub = parseStandardTime(dateStr);
            if (pub == null) {
                LocalDate day = NewsWire.dayOf(row.get("date"));
                if (day != null) pub = day.atTime(9, 0);
            }
            out.add(new RawNews(
                    title,
                    content == null || content.isBlank() ? title : content,
                    pub,
                    media == null || media.isBlank() ? "东财资讯" : media,
                    url,
                    tagLabel == null || tagLabel.isBlank() ? List.of("行业资讯") : List.of(tagLabel)
            ));
        }
        return out;
    }

    // ==================================================================
    // 底层工具
    // ==================================================================

    private String fetchText(URI uri, String referer, Charset charset) {
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.set("Referer", referer);
            headers.set("User-Agent", UA);
            ResponseEntity<byte[]> resp = restTemplate.exchange(
                    uri, HttpMethod.GET, new HttpEntity<>(headers), byte[].class);
            byte[] raw = resp.getBody();
            return raw == null ? "" : new String(raw, charset);
        } catch (RuntimeException e) {
            if (MarketDataClient.isThrottled(e)) {
                throw new MarketDataException.MarketDataRateLimitedException(
                        "数据源拒绝了本次请求（" + MarketDataClient.shortReason(e) + "）", e);
            }
            throw e;
        }
    }

    private static BigDecimal positiveOrNull(BigDecimal v) {
        return v != null && v.signum() > 0 ? v : null;
    }

    private static List<String> sanitizeSymbols(List<String> symbols) {
        if (symbols == null || symbols.isEmpty()) return List.of();
        Set<String> set = new LinkedHashSet<>();
        for (String s : symbols) {
            if (s == null) continue;
            String lower = s.trim().toLowerCase();
            if (lower.matches("(sh|sz|bj)\\d{6}")) {
                set.add(lower);
            }
        }
        return List.copyOf(set);
    }

    private static String unquote(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.startsWith("\"")) s = s.substring(1);
        if (s.endsWith("\"")) s = s.substring(0, s.length() - 1);
        return s;
    }

    static LocalDateTime parseCompactTime(String s) {
        if (s == null) return null;
        String t = s.trim();
        if (t.length() != 14 || !t.chars().allMatch(Character::isDigit)) return null;
        try {
            return LocalDateTime.parse(t, COMPACT_DT);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static LocalDateTime parseStandardTime(String s) {
        if (s == null || s.isBlank()) return null;
        String t = s.trim();
        try {
            if (t.length() == 19) {
                return LocalDateTime.parse(t, STANDARD_DT);
            }
            if (t.length() == 16) {
                return LocalDateTime.parse(t + ":00", STANDARD_DT);
            }
            return null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static LocalDateTime parseSinaTime(String datePart, String timePart) {
        if (datePart == null || timePart == null) return null;
        return parseStandardTime(datePart.trim() + " " + timePart.trim());
    }

    private static LocalDate parseDateQuietly(String s) {
        if (s == null || s.isBlank()) return null;
        try {
            return LocalDate.parse(s.trim());
        } catch (RuntimeException e) {
            return null;
        }
    }
}

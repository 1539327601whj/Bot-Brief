package com.ai.daily.marketflow;

import com.ai.daily.screener.MarketDataClient;
import com.ai.daily.screener.MarketPulseClient;
import com.ai.daily.screener.ScreenerCache;
import com.ai.daily.warehouse.WarehouseRows;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 「每日成交量与真实资金流账本」外部数据源客户端。
 *
 * <p>全部经由带限速与指标拦截器的 {@code marketRestTemplate} 发起调用（不走系统代理，不自动重试），
 * 仅接入经 {@code automation/scripts/verify_market_flow_sources.py} 实测核验过的免费官方/数据中心源：
 * <ul>
 *   <li>搜狐指数日线（{@code zs_000001,zs_399001,zs_899050}）：两市与北证50成交量（手）及成交额（元）。</li>
 *   <li>东财数据中心 {@code RPTA_RZRQ_LSHJ}：沪深两融余额与融资净额（元，非 {@code clist}）。</li>
 *   <li>东财数据中心 {@code RPT_MUTUAL_DEAL_HISTORY}：港股通南向（002/004）净流入与成交额（港元）。</li>
 *   <li>上交所官方 {@code COMMON_SSE_ZQPZ_ETFZL_XXPL_ETFGM_SEARCH_L}：全量沪市 ETF 每日披露份额（支持按日回溯）。</li>
 *   <li>深交所官方 {@code CATALOGID=1945}：元数据提取权威披露日 + 单次 XLSX 批量获取全量深市 ETF 精确份额。</li>
 * </ul>
 */
@Slf4j
@Component
public class MarketFlowClient {

    public static final String PROVIDER_SSE = "sse-official";
    public static final String PROVIDER_SZSE = "szse-official";
    public static final String SOURCE_SOHU = "sohu-index";
    public static final String SOURCE_EM_MARGIN = "eastmoney-rzrq";
    public static final String SOURCE_EM_SOUTHBOUND = "eastmoney-southbound";
    public static final String SOURCE_EM_MONEYFLOW = "eastmoney-moneyflow";

    private static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36";

    private static final BigDecimal WAN = BigDecimal.valueOf(10_000L);
    private static final BigDecimal MILLION = BigDecimal.valueOf(1_000_000L);
    private static final DateTimeFormatter COMPACT_DAY = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final Pattern ISO_DATE_PATTERN = Pattern.compile("(\\d{4}-\\d{2}-\\d{2})");
    private static final String SPREADSHEET_NS = "http://schemas.openxmlformats.org/spreadsheetml/2006/main";

    static final String SOHU_HIS_HQ_URL = "https://q.stock.sohu.com/hisHq";
    static final String EM_MARGIN_BASE_URL =
            "https://datacenter-web.eastmoney.com/api/data/v1/get"
                    + "?reportName=RPTA_RZRQ_LSHJ"
                    + "&columns=DIM_DATE,RZYE,RZMRE,RZCHE,RZJME,RQYE,RZRQYE"
                    + "&sortColumns=DIM_DATE&sortTypes=-1";
    static final String EM_MARGIN_URL = EM_MARGIN_BASE_URL + "&pageNumber=1&pageSize=";
    static final String EM_SOUTHBOUND_BASE_URL =
            "https://datacenter-web.eastmoney.com/api/data/v1/get"
                    + "?reportName=RPT_MUTUAL_DEAL_HISTORY"
                    + "&columns=MUTUAL_TYPE,TRADE_DATE,NET_DEAL_AMT,BUY_AMT,SELL_AMT,DEAL_AMT"
                    + "&sortColumns=TRADE_DATE&sortTypes=-1"
                    + "&filter=(MUTUAL_TYPE%20in%20(%22002%22,%22004%22))";
    static final String EM_SOUTHBOUND_URL = EM_SOUTHBOUND_BASE_URL + "&pageNumber=1&pageSize=";
    static final String SSE_ETF_URL =
            "https://query.sse.com.cn/commonQuery.do"
                    + "?sqlId=COMMON_SSE_ZQPZ_ETFZL_XXPL_ETFGM_SEARCH_L&isPagination=false";
    static final String SZSE_ETF_META_URL =
            "https://www.szse.cn/api/report/ShowReport/data"
                    + "?SHOWTYPE=JSON&CATALOGID=1945&TABKEY=tab1&PAGENO=1&PAGESIZE=1";
    static final String SZSE_ETF_XLSX_URL =
            "https://www.szse.cn/api/report/ShowReport"
                    + "?SHOWTYPE=xlsx&CATALOGID=1945&TABKEY=tab1";
    static final String SZSE_ETF_DAILY_XLSX_URL =
            "https://www.szse.cn/api/report/ShowReport"
                    + "?SHOWTYPE=xlsx&CATALOGID=scsj_fund_jjgm&TABKEY=tab1&jjlb=ETF";
    static final String EM_STOCK_MONEYFLOW_URL =
            "https://push2his.eastmoney.com/api/qt/stock/fflow/daykline/get";

    private static final ObjectMapper MAPPER =
            new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private final RestTemplate restTemplate;
    private final ScreenerCache screenerCache;

    public MarketFlowClient(
            @Qualifier("marketRestTemplate") RestTemplate restTemplate,
            ScreenerCache screenerCache) {
        this.restTemplate = restTemplate;
        this.screenerCache = screenerCache;
    }

    public record DailyTurnoverBar(
            LocalDate tradeDate,
            BigDecimal shAmount,
            BigDecimal szAmount,
            BigDecimal bjAmount,
            BigDecimal totalAmount,
            BigDecimal shVolume,
            BigDecimal szVolume,
            BigDecimal totalVolume,
            BigDecimal shClose,
            BigDecimal shPctChange,
            BigDecimal szClose,
            BigDecimal szPctChange
    ) {
    }

    public record DailyMarginBar(
            LocalDate tradeDate,
            BigDecimal marginBalance,
            BigDecimal financeBalance,
            BigDecimal shortBalance,
            BigDecimal buyAmount,
            BigDecimal repayAmount,
            BigDecimal netBuy
    ) {
    }

    public record DailySouthboundBar(
            LocalDate tradeDate,
            BigDecimal totalNetHkd,
            BigDecimal shNetHkd,
            BigDecimal szNetHkd,
            BigDecimal totalDealHkd
    ) {
    }

    public record ExchangeEtfShareRow(
            String etfCode,
            String etfName,
            String exchange,
            LocalDate tradeDate,
            BigDecimal totalUnits,
            String source
    ) {
    }

    // =========================================================================
    // 1. 两市 + 北证50 日线成交额与成交量（搜狐证券）
    // =========================================================================

    public List<DailyTurnoverBar> fetchTurnoverHistory(LocalDate from, LocalDate to, List<String> notes) {
        if (screenerCache.inCooldown(MarketPulseClient.PROVIDER_SOHU_INDEX)) {
            notes.add("搜狐指数历史成交源处于冷却期，本次跳过");
            return List.of();
        }
        String url = SOHU_HIS_HQ_URL + "?code=zs_000001,zs_399001,zs_899050"
                + "&start=" + from.format(COMPACT_DAY)
                + "&end=" + to.format(COMPACT_DAY)
                + "&stat=1&order=D&period=d&rt=json";
        try {
            String body = getString(URI.create(url), "https://q.stock.sohu.com/", false);
            return parseSohuTurnoverHistory(body);
        } catch (RuntimeException e) {
            handleException(MarketPulseClient.PROVIDER_SOHU_INDEX, "搜狐指数成交额", e, notes);
            return List.of();
        }
    }

    static List<DailyTurnoverBar> parseSohuTurnoverHistory(String jsonText) {
        if (jsonText == null || jsonText.isBlank()) return List.of();
        try {
            JsonNode root = MAPPER.readTree(jsonText);
            if (!root.isArray()) return List.of();

            record IndexDay(BigDecimal close, BigDecimal pct, BigDecimal vol, BigDecimal amt) {}
            Map<LocalDate, IndexDay> sh = new TreeMap<>();
            Map<LocalDate, IndexDay> sz = new TreeMap<>();
            Map<LocalDate, IndexDay> bj = new TreeMap<>();

            for (JsonNode node : root) {
                String code = node.path("code").asText("");
                JsonNode hq = node.path("hq");
                if (!hq.isArray()) continue;
                Map<LocalDate, IndexDay> target = switch (code) {
                    case "zs_000001" -> sh;
                    case "zs_399001" -> sz;
                    case "zs_899050" -> bj;
                    default -> null;
                };
                if (target == null) continue;
                for (JsonNode bar : hq) {
                    if (!bar.isArray() || bar.size() < 9) continue;
                    LocalDate d = parseDateQuietly(bar.get(0).asText(""));
                    if (d == null) continue;
                    BigDecimal close = parseDecimal(bar.get(2).asText(""));
                    BigDecimal pct = parsePercent(bar.get(4).asText(""));
                    BigDecimal vol = parseDecimal(bar.get(7).asText(""));
                    BigDecimal amtWan = parseDecimal(bar.get(8).asText(""));
                    BigDecimal amtYuan = amtWan != null && amtWan.signum() > 0 ? amtWan.multiply(WAN) : null;
                    if (amtYuan != null) {
                        target.put(d, new IndexDay(close, pct, vol, amtYuan));
                    }
                }
            }

            List<DailyTurnoverBar> out = new ArrayList<>();
            for (Map.Entry<LocalDate, IndexDay> entry : sh.entrySet()) {
                LocalDate d = entry.getKey();
                IndexDay shDay = entry.getValue();
                IndexDay szDay = sz.get(d);
                if (szDay == null) continue;
                IndexDay bjDay = bj.get(d);
                BigDecimal totalAmt = shDay.amt().add(szDay.amt());
                BigDecimal totalVol = (shDay.vol() != null && szDay.vol() != null)
                        ? shDay.vol().add(szDay.vol())
                        : null;
                out.add(new DailyTurnoverBar(
                        d,
                        shDay.amt(),
                        szDay.amt(),
                        bjDay == null ? null : bjDay.amt(),
                        totalAmt,
                        shDay.vol(),
                        szDay.vol(),
                        totalVol,
                        shDay.close(),
                        shDay.pct(),
                        szDay.close(),
                        szDay.pct()
                ));
            }
            return out;
        } catch (Exception e) {
            log.warn("解析搜狐指数成交历史失败：{}", e.getMessage());
            return List.of();
        }
    }

    // =========================================================================
    // 2. 沪深两融汇总历史（东财 datacenter-web RPTA_RZRQ_LSHJ，元；支持温和分页回补全历史）
    // =========================================================================

    public List<DailyMarginBar> fetchMarginHistory(int targetDays, List<String> notes) {
        if (screenerCache.inCooldown(MarketDataClient.PROVIDER_EASTMONEY_DATACENTER)) {
            notes.add("两融数据中心源处于冷却期，本次跳过");
            return List.of();
        }
        int safeTarget = Math.max(5, Math.min(targetDays, 5500));
        int pageSize = Math.min(safeTarget, 500);
        int maxPages = Math.min(12, (safeTarget + pageSize - 1) / pageSize);
        Map<LocalDate, DailyMarginBar> byDate = new TreeMap<>();

        for (int page = 1; page <= maxPages; page++) {
            String url = EM_MARGIN_BASE_URL + "&pageNumber=" + page + "&pageSize=" + pageSize;
            try {
                String body = getString(
                        URI.create(url),
                        "https://data.eastmoney.com/rzrq/total.html",
                        false);
                List<DailyMarginBar> batch = parseMarginHistory(body);
                if (batch.isEmpty()) break;
                for (DailyMarginBar bar : batch) {
                    byDate.put(bar.tradeDate(), bar);
                }
                int totalPages = extractTotalPages(body);
                if (batch.size() < pageSize || (totalPages > 0 && page >= totalPages)) {
                    break;
                }
                if (page < maxPages) {
                    sleepQuietly(320L);
                }
            } catch (RuntimeException e) {
                handleException(MarketDataClient.PROVIDER_EASTMONEY_DATACENTER, "沪深两融汇总", e, notes);
                break;
            }
        }
        return new ArrayList<>(byDate.values());
    }

    static List<DailyMarginBar> parseMarginHistory(String jsonText) {
        if (jsonText == null || jsonText.isBlank()) return List.of();
        try {
            JsonNode root = MAPPER.readTree(jsonText);
            JsonNode data = root.path("result").path("data");
            if (!data.isArray()) return List.of();
            List<DailyMarginBar> out = new ArrayList<>(data.size());
            for (JsonNode row : data) {
                LocalDate d = parseDateQuietly(row.path("DIM_DATE").asText(""));
                if (d == null) continue;
                BigDecimal rzrqye = jsonDecimal(row.get("RZRQYE"));
                BigDecimal rzye = jsonDecimal(row.get("RZYE"));
                BigDecimal rqye = jsonDecimal(row.get("RQYE"));
                BigDecimal rzmre = jsonDecimal(row.get("RZMRE"));
                BigDecimal rzche = jsonDecimal(row.get("RZCHE"));
                BigDecimal rzjme = jsonDecimal(row.get("RZJME"));
                if (rzjme == null && rzmre != null && rzche != null) {
                    rzjme = rzmre.subtract(rzche);
                }
                if (rzrqye == null && rzye == null && rzjme == null) continue;
                out.add(new DailyMarginBar(d, rzrqye, rzye, rqye, rzmre, rzche, rzjme));
            }
            return out;
        } catch (Exception e) {
            log.warn("解析沪深两融历史失败：{}", e.getMessage());
            return List.of();
        }
    }

    // =========================================================================
    // 3. 港股通南向资金历史（东财 datacenter-web RPT_MUTUAL_DEAL_HISTORY，百万港元 -> 港元；支持分页全历史）
    // =========================================================================

    public List<DailySouthboundBar> fetchSouthboundHistory(int tradingDays, List<String> notes) {
        if (screenerCache.inCooldown(MarketDataClient.PROVIDER_EASTMONEY_DATACENTER)) {
            notes.add("港股通南向数据中心源处于冷却期，本次跳过");
            return List.of();
        }
        // 每个交易日含沪市(002)与深市(004)两条记录，跨页先聚合再合日避免页边界拆单
        int targetRows = Math.max(10, Math.min(tradingDays * 2 + 10, 7000));
        int pageSize = Math.min(targetRows, 500);
        int maxPages = Math.min(15, (targetRows + pageSize - 1) / pageSize);

        Map<LocalDate, BigDecimal> shMap = new TreeMap<>();
        Map<LocalDate, BigDecimal> szMap = new TreeMap<>();
        Map<LocalDate, BigDecimal> shDealMap = new TreeMap<>();
        Map<LocalDate, BigDecimal> szDealMap = new TreeMap<>();

        for (int page = 1; page <= maxPages; page++) {
            String url = EM_SOUTHBOUND_BASE_URL + "&pageNumber=" + page + "&pageSize=" + pageSize;
            try {
                String body = getString(
                        URI.create(url),
                        "https://data.eastmoney.com/hsgt/index.html",
                        false);
                int parsedRows = accumulateSouthboundRows(body, shMap, szMap, shDealMap, szDealMap);
                if (parsedRows == 0) break;
                int totalPages = extractTotalPages(body);
                if (parsedRows < pageSize || (totalPages > 0 && page >= totalPages)) {
                    break;
                }
                if (page < maxPages) {
                    sleepQuietly(320L);
                }
            } catch (RuntimeException e) {
                handleException(MarketDataClient.PROVIDER_EASTMONEY_DATACENTER, "港股通南向资金", e, notes);
                break;
            }
        }
        return assembleSouthboundBars(shMap, szMap, shDealMap, szDealMap);
    }

    static List<DailySouthboundBar> parseSouthboundHistory(String jsonText) {
        if (jsonText == null || jsonText.isBlank()) return List.of();
        Map<LocalDate, BigDecimal> shMap = new TreeMap<>();
        Map<LocalDate, BigDecimal> szMap = new TreeMap<>();
        Map<LocalDate, BigDecimal> shDealMap = new TreeMap<>();
        Map<LocalDate, BigDecimal> szDealMap = new TreeMap<>();
        accumulateSouthboundRows(jsonText, shMap, szMap, shDealMap, szDealMap);
        return assembleSouthboundBars(shMap, szMap, shDealMap, szDealMap);
    }

    private static int accumulateSouthboundRows(
            String jsonText,
            Map<LocalDate, BigDecimal> shMap,
            Map<LocalDate, BigDecimal> szMap,
            Map<LocalDate, BigDecimal> shDealMap,
            Map<LocalDate, BigDecimal> szDealMap) {
        if (jsonText == null || jsonText.isBlank()) return 0;
        try {
            JsonNode root = MAPPER.readTree(jsonText);
            JsonNode data = root.path("result").path("data");
            if (!data.isArray()) return 0;
            int rawCount = 0;
            for (JsonNode row : data) {
                rawCount++;
                LocalDate d = parseDateQuietly(row.path("TRADE_DATE").asText(""));
                if (d == null) continue;
                String mutualType = row.path("MUTUAL_TYPE").asText("");
                BigDecimal netMil = jsonDecimal(row.get("NET_DEAL_AMT"));
                if (netMil == null) {
                    BigDecimal buyMil = jsonDecimal(row.get("BUY_AMT"));
                    BigDecimal sellMil = jsonDecimal(row.get("SELL_AMT"));
                    if (buyMil != null && sellMil != null) {
                        netMil = buyMil.subtract(sellMil);
                    }
                }
                BigDecimal dealMil = jsonDecimal(row.get("DEAL_AMT"));
                if ("002".equals(mutualType)) {
                    if (netMil != null) shMap.put(d, netMil.multiply(MILLION));
                    if (dealMil != null) shDealMap.put(d, dealMil.multiply(MILLION));
                } else if ("004".equals(mutualType)) {
                    if (netMil != null) szMap.put(d, netMil.multiply(MILLION));
                    if (dealMil != null) szDealMap.put(d, dealMil.multiply(MILLION));
                }
            }
            return rawCount;
        } catch (Exception e) {
            log.warn("解析港股通南向资金历史失败：{}", e.getMessage());
            return 0;
        }
    }

    private static List<DailySouthboundBar> assembleSouthboundBars(
            Map<LocalDate, BigDecimal> shMap,
            Map<LocalDate, BigDecimal> szMap,
            Map<LocalDate, BigDecimal> shDealMap,
            Map<LocalDate, BigDecimal> szDealMap) {
        Map<LocalDate, Boolean> allDates = new TreeMap<>();
        shMap.keySet().forEach(d -> allDates.put(d, Boolean.TRUE));
        szMap.keySet().forEach(d -> allDates.put(d, Boolean.TRUE));

        List<DailySouthboundBar> out = new ArrayList<>(allDates.size());
        for (LocalDate d : allDates.keySet()) {
            BigDecimal sh = shMap.get(d);
            BigDecimal sz = szMap.get(d);
            BigDecimal total = null;
            if (sh != null && sz != null) {
                total = sh.add(sz);
            } else if (sh != null) {
                total = sh;
            } else if (sz != null) {
                total = sz;
            }
            if (total == null) continue;
            BigDecimal shDeal = shDealMap.get(d);
            BigDecimal szDeal = szDealMap.get(d);
            BigDecimal totalDeal = (shDeal != null && szDeal != null)
                    ? shDeal.add(szDeal)
                    : (shDeal != null ? shDeal : szDeal);
            out.add(new DailySouthboundBar(d, total, sh, sz, totalDeal));
        }
        return out;
    }

    private static int extractTotalPages(String jsonText) {
        if (jsonText == null || jsonText.isBlank()) return 0;
        try {
            return MAPPER.readTree(jsonText).path("result").path("pages").asInt(0);
        } catch (Exception ignored) {
            return 0;
        }
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    // =========================================================================
    // 4. 上交所官方 ETF 每日披露份额（支持指定历史 STAT_DATE）
    // =========================================================================

    public List<ExchangeEtfShareRow> fetchSseEtfShares(@Nullable LocalDate statDate, List<String> notes) {
        if (screenerCache.inCooldown(PROVIDER_SSE)) {
            notes.add("上交所官方 ETF 份额源处于冷却期，本次跳过");
            return List.of();
        }
        String url = statDate == null ? SSE_ETF_URL : SSE_ETF_URL + "&STAT_DATE=" + statDate;
        try {
            String body = getString(URI.create(url), "https://www.sse.com.cn/", false);
            return parseSseEtfShares(body);
        } catch (RuntimeException e) {
            handleException(PROVIDER_SSE, "上交所官方 ETF 份额", e, notes);
            return List.of();
        }
    }

    static List<ExchangeEtfShareRow> parseSseEtfShares(String jsonText) {
        if (jsonText == null || jsonText.isBlank()) return List.of();
        try {
            JsonNode root = MAPPER.readTree(jsonText);
            JsonNode list = root.path("result");
            if (!list.isArray() || list.isEmpty()) {
                list = root.path("pageHelp").path("data");
            }
            if (!list.isArray()) return List.of();

            List<ExchangeEtfShareRow> out = new ArrayList<>(list.size());
            for (JsonNode row : list) {
                String code = row.path("SEC_CODE").asText("").trim();
                if (!code.matches("[0-9]{6}")) continue;
                LocalDate statDate = parseDateQuietly(row.path("STAT_DATE").asText(""));
                BigDecimal totVolWan = parseDecimal(row.path("TOT_VOL").asText(""));
                if (statDate == null || totVolWan == null || totVolWan.signum() <= 0) continue;
                String name = row.path("SEC_NAME").asText("").trim();
                out.add(new ExchangeEtfShareRow(
                        code,
                        name.isEmpty() ? null : name,
                        "SSE",
                        statDate,
                        totVolWan.multiply(WAN),
                        PROVIDER_SSE
                ));
            }
            return out;
        } catch (Exception e) {
            log.warn("解析上交所官方 ETF 份额失败：{}", e.getMessage());
            return List.of();
        }
    }

    // =========================================================================
    // 5. 深交所官方 ETF 每日披露份额（JSON 取精确披露日 + XLSX 批量取精确份数）
    // =========================================================================

    public List<ExchangeEtfShareRow> fetchSzseEtfShares(List<String> notes) {
        if (screenerCache.inCooldown(PROVIDER_SZSE)) {
            notes.add("深交所官方 ETF 份额源处于冷却期，本次跳过");
            return List.of();
        }
        try {
            String metaJson = getString(
                    URI.create(SZSE_ETF_META_URL),
                    "https://www.szse.cn/market/fund/scale/index.html",
                    true);
            LocalDate asOf = parseSzseDisclosureDate(metaJson);
            if (asOf == null) {
                notes.add("深交所 ETF 元数据未解析到明确披露日期，为防日期错位跳过写入");
                return List.of();
            }
            byte[] xlsxBytes = getBytes(
                    URI.create(SZSE_ETF_XLSX_URL),
                    "https://www.szse.cn/market/fund/scale/index.html");
            return parseSzseEtfXlsx(xlsxBytes, asOf);
        } catch (RuntimeException e) {
            handleException(PROVIDER_SZSE, "深交所官方 ETF 份额", e, notes);
            return List.of();
        }
    }

    static LocalDate parseSzseDisclosureDate(String metaJson) {
        if (metaJson == null || metaJson.isBlank()) return null;
        try {
            JsonNode root = MAPPER.readTree(metaJson);
            JsonNode first = root.isArray() && !root.isEmpty() ? root.get(0) : root;
            String dqgmHeader = first.path("metadata").path("cols").path("dqgm").asText("");
            Matcher m = ISO_DATE_PATTERN.matcher(dqgmHeader);
            if (m.find()) {
                return LocalDate.parse(m.group(1));
            }
            return null;
        } catch (Exception e) {
            log.warn("解析深交所 ETF 元数据披露日期失败：{}", e.getMessage());
            return null;
        }
    }

    static List<ExchangeEtfShareRow> parseSzseEtfXlsx(byte[] xlsxBytes, LocalDate asOf) {
        if (xlsxBytes == null || xlsxBytes.length < 4 || asOf == null) return List.of();
        if (xlsxBytes[0] != 'P' || xlsxBytes[1] != 'K') return List.of();
        try {
            byte[] sharedStringsXml = null;
            byte[] sheetXml = null;
            try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(xlsxBytes))) {
                ZipEntry entry;
                while ((entry = zis.getNextEntry()) != null) {
                    String name = entry.getName();
                    if ("xl/sharedStrings.xml".equals(name)) {
                        sharedStringsXml = readBoundedBytes(zis, 4 * 1024 * 1024);
                    } else if ("xl/worksheets/sheet1.xml".equals(name)) {
                        sheetXml = readBoundedBytes(zis, 8 * 1024 * 1024);
                    }
                    zis.closeEntry();
                }
            }
            if (sheetXml == null) return List.of();

            DocumentBuilderFactory dbf = secureDocumentBuilderFactory();
            List<String> sharedStrings = parseSharedStrings(dbf, sharedStringsXml);
            Document sheetDoc = dbf.newDocumentBuilder().parse(new ByteArrayInputStream(sheetXml));
            NodeList rows = sheetDoc.getElementsByTagNameNS(SPREADSHEET_NS, "row");
            if (rows.getLength() == 0) {
                rows = sheetDoc.getElementsByTagName("row");
            }

            List<ExchangeEtfShareRow> out = new ArrayList<>();
            int codeCol = 0;
            int nameCol = 1;
            int unitsCol = 3;
            boolean headerSeen = false;

            for (int r = 0; r < rows.getLength(); r++) {
                Element rowEl = (Element) rows.item(r);
                List<String> cells = extractRowCells(rowEl, sharedStrings);
                if (cells.isEmpty()) continue;
                if (!headerSeen) {
                    headerSeen = true;
                    for (int i = 0; i < cells.size(); i++) {
                        String h = cells.get(i).replace(" ", "");
                        if (h.contains("代码")) codeCol = i;
                        else if (h.contains("简称")) nameCol = i;
                        else if (h.contains("规模") || h.contains("份额")) unitsCol = i;
                    }
                    continue;
                }
                if (cells.size() <= Math.max(codeCol, unitsCol)) continue;
                String code = cells.get(codeCol).trim();
                if (!code.matches("[0-9]{6}")) continue;
                BigDecimal units = parseDecimal(cells.get(unitsCol));
                if (units == null || units.signum() <= 0) continue;
                String name = nameCol < cells.size() ? cells.get(nameCol).trim() : "";
                out.add(new ExchangeEtfShareRow(
                        code,
                        name.isEmpty() ? null : name,
                        "SZSE",
                        asOf,
                        units,
                        PROVIDER_SZSE
                ));
            }
            return out;
        } catch (Exception e) {
            log.warn("解析深交所官方 ETF XLSX 失败：{}", e.getMessage());
            return List.of();
        }
    }

    // =========================================================================
    // 5b. 深交所官方 ETF 历史每日份额（CATALOGID=scsj_fund_jjgm，单次最长跨度 6 个月，精确到个位份）
    // =========================================================================

    /**
     * 拉取深交所官方历史每日 ETF 份额：
     * <ul>
     *   <li>{@code etfCode == null} 且 {@code start.equals(end)}：单次 27KB 获取全深市当日全部 ETF 份额（供每日温和逐日回补）；</li>
     *   <li>{@code etfCode != null}：按单只深市 ETF 一次拉取最长 6 个月全部历史份额（供按需秒补单只）。</li>
     * </ul>
     */
    public List<ExchangeEtfShareRow> fetchSzseEtfSharesByRange(
            LocalDate start,
            LocalDate end,
            @Nullable String etfCode,
            List<String> notes) {
        if (start == null || end == null || start.isAfter(end)) return List.of();
        if (screenerCache.inCooldown(PROVIDER_SZSE)) {
            notes.add("深交所官方 ETF 历史份额源处于冷却期，本次跳过");
            return List.of();
        }
        StringBuilder url = new StringBuilder(SZSE_ETF_DAILY_XLSX_URL)
                .append("&txtStart=").append(start)
                .append("&txtEnd=").append(end);
        if (etfCode != null && etfCode.trim().matches("[0-9]{6}")) {
            url.append("&txtDm=").append(etfCode.trim());
        }
        try {
            byte[] xlsxBytes = getBytes(
                    URI.create(url.toString()),
                    "https://www.szse.cn/market/fund/scale/index.html");
            return parseSzseDailyScaleXlsx(xlsxBytes);
        } catch (RuntimeException e) {
            handleException(PROVIDER_SZSE, "深交所官方 ETF 历史份额", e, notes);
            return List.of();
        }
    }

    static List<ExchangeEtfShareRow> parseSzseDailyScaleXlsx(byte[] xlsxBytes) {
        if (xlsxBytes == null || xlsxBytes.length < 4) return List.of();
        if (xlsxBytes[0] != 'P' || xlsxBytes[1] != 'K') return List.of();
        try {
            byte[] sharedStringsXml = null;
            byte[] sheetXml = null;
            try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(xlsxBytes))) {
                ZipEntry entry;
                while ((entry = zis.getNextEntry()) != null) {
                    String name = entry.getName();
                    if ("xl/sharedStrings.xml".equals(name)) {
                        sharedStringsXml = readBoundedBytes(zis, 4 * 1024 * 1024);
                    } else if ("xl/worksheets/sheet1.xml".equals(name)) {
                        sheetXml = readBoundedBytes(zis, 12 * 1024 * 1024);
                    }
                    zis.closeEntry();
                }
            }
            if (sheetXml == null) return List.of();

            DocumentBuilderFactory dbf = secureDocumentBuilderFactory();
            List<String> sharedStrings = parseSharedStrings(dbf, sharedStringsXml);
            Document sheetDoc = dbf.newDocumentBuilder().parse(new ByteArrayInputStream(sheetXml));
            NodeList rows = sheetDoc.getElementsByTagNameNS(SPREADSHEET_NS, "row");
            if (rows.getLength() == 0) {
                rows = sheetDoc.getElementsByTagName("row");
            }

            List<ExchangeEtfShareRow> out = new ArrayList<>();
            int dateCol = 0;
            int codeCol = 1;
            int nameCol = 2;
            int unitsCol = 3;
            boolean unitsInWan = false;
            boolean headerSeen = false;

            for (int r = 0; r < rows.getLength(); r++) {
                Element rowEl = (Element) rows.item(r);
                List<String> cells = extractRowCells(rowEl, sharedStrings);
                if (cells.isEmpty()) continue;
                if (!headerSeen) {
                    headerSeen = true;
                    for (int i = 0; i < cells.size(); i++) {
                        String h = cells.get(i).replace(" ", "");
                        if (h.contains("日期")) dateCol = i;
                        else if (h.contains("代码")) codeCol = i;
                        else if (h.contains("简称")) nameCol = i;
                        else if (h.contains("规模") || h.contains("份额")) {
                            unitsCol = i;
                            unitsInWan = h.contains("万份");
                        }
                    }
                    continue;
                }
                int maxIdx = Math.max(Math.max(dateCol, codeCol), unitsCol);
                if (cells.size() <= maxIdx) continue;
                LocalDate d = parseDateQuietly(cells.get(dateCol));
                String code = cells.get(codeCol).trim();
                if (d == null || !code.matches("[0-9]{6}")) continue;
                BigDecimal rawUnits = parseDecimal(cells.get(unitsCol));
                if (rawUnits == null || rawUnits.signum() <= 0) continue;
                BigDecimal units = unitsInWan ? rawUnits.multiply(WAN) : rawUnits;
                String name = nameCol < cells.size() ? cells.get(nameCol).trim() : "";
                out.add(new ExchangeEtfShareRow(
                        code,
                        name.isEmpty() ? null : name,
                        "SZSE",
                        d,
                        units,
                        PROVIDER_SZSE
                ));
            }
            return out;
        } catch (Exception e) {
            log.warn("解析深交所官方历史 ETF 份额 XLSX 失败：{}", e.getMessage());
            return List.of();
        }
    }

    // =========================================================================
    // 6. A 股个股日频主力资金流（东财 push2his fflow/daykline，近 ~120 个交易日，带冷却保护）
    // =========================================================================

    public List<WarehouseRows.MoneyFlow> fetchStockMoneyFlow(
            String stockCode, int limit, List<String> notes) {
        if (stockCode == null || !stockCode.trim().matches("[0-9]{6}")) return List.of();
        if (screenerCache.inCooldown(MarketDataClient.PROVIDER_EASTMONEY_KLINE)) {
            notes.add("东财个股主力资金流源（push2his）处于冷却期，本次跳过");
            return List.of();
        }
        String code = stockCode.trim();
        String secid = (code.startsWith("6") ? "1." : "0.") + code;
        int safeLmt = limit <= 0 ? 0 : Math.min(limit, 240);
        String url = EM_STOCK_MONEYFLOW_URL
                + "?lmt=" + safeLmt
                + "&klt=101&secid=" + secid
                + "&fields1=f1,f2,f3,f7"
                + "&fields2=f51,f52,f53,f54,f55,f56,f57";
        try {
            String body = getString(URI.create(url), "https://quote.eastmoney.com/", false);
            return parseEastmoneyStockMoneyFlow(code, body, java.time.LocalDateTime.now(java.time.ZoneId.of("Asia/Shanghai")));
        } catch (RuntimeException e) {
            handleException(MarketDataClient.PROVIDER_EASTMONEY_KLINE, "东财个股资金流(" + code + ")", e, notes);
            return List.of();
        }
    }

    static List<WarehouseRows.MoneyFlow> parseEastmoneyStockMoneyFlow(
            String stockCode, String jsonText, java.time.LocalDateTime fetchedAt) {
        if (stockCode == null || jsonText == null || jsonText.isBlank()) return List.of();
        try {
            JsonNode root = MAPPER.readTree(jsonText);
            JsonNode klines = root.path("data").path("klines");
            if (!klines.isArray() || klines.isEmpty()) return List.of();

            List<WarehouseRows.MoneyFlow> out = new ArrayList<>(klines.size());
            for (JsonNode item : klines) {
                String line = item.asText("");
                if (line.isBlank()) continue;
                String[] parts = line.split(",");
                if (parts.length < 7) continue;
                LocalDate d = parseDateQuietly(parts[0]);
                if (d == null) continue;
                BigDecimal mainNet = parseDecimal(parts[1]);
                BigDecimal smallNet = parseDecimal(parts[2]);
                BigDecimal mediumNet = parseDecimal(parts[3]);
                BigDecimal largeNet = parseDecimal(parts[4]);
                BigDecimal superNet = parseDecimal(parts[5]);
                BigDecimal mainRatio = parseDecimal(parts[6]);
                if (mainNet == null) continue;
                out.add(new WarehouseRows.MoneyFlow(
                        stockCode, d, mainNet, superNet, largeNet, mediumNet, smallNet,
                        mainRatio, SOURCE_EM_MONEYFLOW, fetchedAt));
            }
            out.sort(java.util.Comparator.comparing(WarehouseRows.MoneyFlow::tradeDate));
            return out;
        } catch (Exception e) {
            log.warn("解析东财个股资金流失败 code={}：{}", stockCode, e.getMessage());
            return List.of();
        }
    }

    // =========================================================================
    // 内部 HTTP 与解析工具
    // =========================================================================

    private String getString(URI uri, String referer, boolean xhr) {
        byte[] bytes = getBytes(uri, referer, xhr);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private byte[] getBytes(URI uri, String referer) {
        return getBytes(uri, referer, false);
    }

    private byte[] getBytes(URI uri, String referer, boolean xhr) {
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.USER_AGENT, UA);
        headers.set(HttpHeaders.REFERER, referer);
        headers.set(HttpHeaders.ACCEPT, "*/*");
        if (xhr) {
            headers.set("X-Request-Type", "ajax");
            headers.set("X-Requested-With", "XMLHttpRequest");
        }
        ResponseEntity<byte[]> resp = restTemplate.exchange(
                uri, HttpMethod.GET, new HttpEntity<>(headers), byte[].class);
        return resp.getBody() == null ? new byte[0] : resp.getBody();
    }

    private void handleException(String provider, String label, RuntimeException e, List<String> notes) {
        if (isRateLimitLike(e)) {
            screenerCache.enterCooldown(provider);
            notes.add(label + "触发限流/连接保护，已进入冷却（不自动重试）");
            log.warn("{} 触发限流/保护，进入冷却 provider={}：{}", label, provider, e.getMessage());
        } else {
            notes.add(label + "暂不可达，已保留本地历史数据");
            log.warn("{} 读取异常 provider={}：{}", label, provider, e.getMessage());
        }
    }

    private static boolean isRateLimitLike(RuntimeException e) {
        if (e instanceof HttpStatusCodeException http) {
            int code = http.getStatusCode().value();
            return code == 429 || code == 403 || code == 503;
        }
        if (e instanceof ResourceAccessException) {
            String msg = String.valueOf(e.getMessage()).toLowerCase();
            return msg.contains("reset") || msg.contains("failed to respond") || msg.contains("eof");
        }
        return false;
    }

    private static DocumentBuilderFactory secureDocumentBuilderFactory() throws Exception {
        DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
        dbf.setNamespaceAware(true);
        dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        dbf.setFeature("http://xml.org/sax/features/external-general-entities", false);
        dbf.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        dbf.setExpandEntityReferences(false);
        return dbf;
    }

    private static List<String> parseSharedStrings(DocumentBuilderFactory dbf, @Nullable byte[] xml) throws Exception {
        if (xml == null || xml.length == 0) return List.of();
        Document doc = dbf.newDocumentBuilder().parse(new ByteArrayInputStream(xml));
        NodeList sis = doc.getElementsByTagNameNS(SPREADSHEET_NS, "si");
        if (sis.getLength() == 0) {
            sis = doc.getElementsByTagName("si");
        }
        List<String> out = new ArrayList<>(sis.getLength());
        for (int i = 0; i < sis.getLength(); i++) {
            Element si = (Element) sis.item(i);
            NodeList ts = si.getElementsByTagNameNS(SPREADSHEET_NS, "t");
            if (ts.getLength() == 0) {
                ts = si.getElementsByTagName("t");
            }
            StringBuilder sb = new StringBuilder();
            for (int j = 0; j < ts.getLength(); j++) {
                String txt = ts.item(j).getTextContent();
                if (txt != null) sb.append(txt);
            }
            out.add(sb.toString());
        }
        return out;
    }

    private static List<String> extractRowCells(Element rowEl, List<String> sharedStrings) {
        NodeList cs = rowEl.getElementsByTagNameNS(SPREADSHEET_NS, "c");
        if (cs.getLength() == 0) {
            cs = rowEl.getElementsByTagName("c");
        }
        List<String> values = new ArrayList<>(cs.getLength());
        for (int i = 0; i < cs.getLength(); i++) {
            Element c = (Element) cs.item(i);
            String type = c.getAttribute("t");
            String text = "";
            if ("s".equals(type)) {
                String idxStr = firstChildText(c, "v");
                try {
                    int idx = Integer.parseInt(idxStr.trim());
                    if (idx >= 0 && idx < sharedStrings.size()) {
                        text = sharedStrings.get(idx);
                    }
                } catch (NumberFormatException ignored) {
                }
            } else if ("inlineStr".equals(type)) {
                text = firstChildText(c, "t");
            } else {
                text = firstChildText(c, "v");
            }
            values.add(text);
        }
        return values;
    }

    private static String firstChildText(Element parent, String localName) {
        NodeList list = parent.getElementsByTagNameNS(SPREADSHEET_NS, localName);
        if (list.getLength() == 0) {
            list = parent.getElementsByTagName(localName);
        }
        if (list.getLength() == 0) return "";
        String txt = list.item(0).getTextContent();
        return txt == null ? "" : txt;
    }

    private static byte[] readBoundedBytes(ZipInputStream zis, int maxBytes) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int total = 0;
        int n;
        while ((n = zis.read(buf)) > 0) {
            total += n;
            if (total > maxBytes) {
                throw new IllegalStateException("XLSX 内部 XML 超过大小上限");
            }
            bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    static LocalDate parseDateQuietly(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String s = raw.trim();
        if (s.length() >= 10) {
            try {
                return LocalDate.parse(s.substring(0, 10));
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    static BigDecimal parseDecimal(String raw) {
        if (raw == null) return null;
        String s = raw.trim().replace(",", "");
        if (s.isEmpty() || "-".equals(s) || "--".equals(s) || "null".equalsIgnoreCase(s)) return null;
        try {
            return new BigDecimal(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static BigDecimal parsePercent(String raw) {
        if (raw == null) return null;
        return parseDecimal(raw.replace("%", ""));
    }

    static BigDecimal jsonDecimal(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) return null;
        if (node.isNumber()) return node.decimalValue();
        return parseDecimal(node.asText(""));
    }
}

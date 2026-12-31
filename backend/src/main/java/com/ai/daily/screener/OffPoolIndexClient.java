package com.ai.daily.screener;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestTemplate;

import java.math.BigDecimal;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 池外指数的估值：中证官网与蛋卷。
 *
 * <p><b>两个源的口径完全不同，绝不可互相顶替</b>（章程 §5.3）。所以本类**只按
 * {@link OffPoolIndexResolver} 给出的路由去对应的那一个源**，
 * 一个源没有数据时**不会**去问另一个：
 * <ul>
 *   <li><b>中证官网</b>（{@code indexCsiDsPe}）回的是**完整日频 PE 历史**（一只约 15 年、
 *       320KB、0.5–1.2 秒），所以 5 年/10 年基线都算得出来，分位由
 *       {@link RollingPercentile} 按滚动窗口现算，与 Python 的
 *       {@code fetch_csindex_pe_history} 同一口径；</li>
 *   <li><b>蛋卷</b>（{@code index_eva/dj}）一次回**全部指数**，但每只**只有当前值**——
 *       真正带历史的是另一支 {@code index_eva/pe_history}，见
 *       {@link #fetchDanjuanHistory(String)}（**周频**快照，约 52 点/年）。
 *       走 {@link #fetch} 这条路仍只有当日值，所以 5 年/10 年两档会标「该口径源不提供」，
 *       而不是留个空或拿中证的数去补；要历史得显式调那一支。</li>
 * </ul>
 *
 * <p>两者都失败不跨源重试。被限流时抛
 * {@link MarketDataException.MarketDataRateLimitedException}；其余失败塞在返回值里。
 */
@Slf4j
@Component
public class OffPoolIndexClient {

    // ------------------------------------------------------------------
    // 中证官网
    // ------------------------------------------------------------------

    static final String CSINDEX_URL =
            "https://www.csindex.com.cn/csindex-home/perf/indexCsiDsPe";
    static final String CSINDEX_SEARCH_URL =
            "https://www.csindex.com.cn/csindex-home/index-list/query-index-item";
    static final String CSINDEX_BASIC_INFO_URL =
            "https://www.csindex.com.cn/csindex-home/indexInfo/index-basic-info/";
    static final String CSINDEX_TOP10_URL =
            "https://www.csindex.com.cn/csindex-home/index/weight/top10new/";
    static final String CSINDEX_REFERER = "https://www.csindex.com.cn/";
    private static final Pattern CSINDEX_CODE = Pattern.compile("[0-9A-Za-z]{6}");
    private static final Pattern ASHARE_STOCK_CODE = Pattern.compile("\\d{6}");
    private static final Pattern HK_STOCK_CODE = Pattern.compile("\\d{5}");
    static final String FUND_HOLDINGS_URL =
            "https://fundf10.eastmoney.com/FundArchivesDatas.aspx?type=jjcc&topline=10&code=";
    static final String FUND_HOLDINGS_REFERER_PREFIX = "https://fundf10.eastmoney.com/ccmx_";
    private static final Pattern FUND_HOLDINGS_TABLE =
            Pattern.compile("<table[^>]*class=['\"]w782 comm tzxq['\"][^>]*>(.*?)</table>", Pattern.DOTALL);
    private static final Pattern FUND_HOLDINGS_DATE =
            Pattern.compile("截止至[：:]\\s*<font[^>]*>(\\d{4}-\\d{2}-\\d{2})</font>");
    private static final Pattern HTML_TR = Pattern.compile("<tr[^>]*>(.*?)</tr>", Pattern.DOTALL);
    private static final Pattern HTML_TH = Pattern.compile("<th[^>]*>(.*?)</th>", Pattern.DOTALL);
    private static final Pattern HTML_TD = Pattern.compile("<td[^>]*>(.*?)</td>", Pattern.DOTALL);
    private static final Pattern HTML_TAG = Pattern.compile("<[^>]+>");
    private static final ObjectMapper JSON = new ObjectMapper();

    /** 中证官网的 {@code tradeDate} 是**紧凑的 YYYYMMDD**（{@code 20110628}），不是 ISO。 */
    static final Pattern CSINDEX_DAY = Pattern.compile("\\d{8}");

    /** PE 的合理上限，与后端入库校验同值。超出范围按坏数据丢掉，不参与分位。 */
    static final BigDecimal PE_MAX = new BigDecimal("300");

    /** PB 的合理上限。超出范围按坏数据丢掉，不参与分位。 */
    static final BigDecimal PB_MAX = new BigDecimal("500");

    // ------------------------------------------------------------------
    // 蛋卷
    // ------------------------------------------------------------------

    static final String DANJUAN_URL = "https://danjuanfunds.com/djapi/index_eva/dj";
    static final String DANJUAN_REFERER = "https://danjuanfunds.com/";

    /**
     * 蛋卷的 PE 历史（**周频**快照）。与 {@link #DANJUAN_URL} 是两支不同的接口，
     * 信封也不一样（这支是 {@code data.index_eva_pe_growths}），别把解析混用。
     */
    static final String DANJUAN_HISTORY_URL =
            "https://danjuanfunds.com/djapi/index_eva/pe_history/";

    /** 蛋卷的 PB 历史（**周频**快照，信封为 {@code data.index_eva_pb_growths}）。 */
    static final String DANJUAN_PB_HISTORY_URL =
            "https://danjuanfunds.com/djapi/index_eva/pb_history/";

    private static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter ISO_DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    private final RestTemplate restTemplate;

    public OffPoolIndexClient(@Qualifier("marketRestTemplate") RestTemplate restTemplate) {
        this.restTemplate = restTemplate;
    }

    /**
     * 一个池外指数的估值结果。
     *
     * <p>{@code points} 是**带 PE 的历史序列**。中证系走 {@link #fetch} 就有；
     * 蛋卷走 {@link #fetch} 时是空列表（那一支只回当日值），要历史得另调
     * {@link #fetchDanjuanHistory(String)}。{@code currentPe} 是当下这一天的 PE，两个源都有。
     *
     * <p>{@code percentileMethod} 必须随结果一起给出去：页面要写出用的是哪个口径，
     * 否则「同一只指数两个 PE」无从分辨（章程 §5.3、§8）。
     */
    public record Result(String source, String label, String percentileMethod, String name,
                         BigDecimal currentPe, BigDecimal currentPercentile, LocalDate currentDate,
                         List<RollingPercentile.Point> points, String failureReason, boolean missing) {
        public boolean ok() {
            return failureReason == null;
        }

        /** 这个源有没有历史序列。{@link #fetch} 这条路只有中证系有；蛋卷的历史在
         * {@link #fetchDanjuanHistory(String)} 那条路上。 */
        public boolean hasHistory() {
            return points != null && points.size() > 1;
        }

        /**
         * 源**明确回答**了「我这里没有这个代码」。
         *
         * <p>它和普通失败必须分开，因为下一步完全相反：这条该回 <b>404 —— 换一个代码</b>，
         * 而「不可达」「业务错误」该回 <b>503 —— 等一会儿再试同一个代码</b>。
         * 把两者都说成 404，用户会以为代码写错了；都说成 503，他会一直重试一个不存在的代码。
         */
        public boolean notFound() {
            return missing;
        }

        static Result ok(String source, String label, String method, String name,
                         BigDecimal currentPe, BigDecimal currentPercentile, LocalDate currentDate,
                         List<RollingPercentile.Point> points) {
            return new Result(source, label, method, name, currentPe, currentPercentile,
                    currentDate, List.copyOf(points), null, false);
        }

        static Result failed(String source, String label, String reason) {
            return new Result(source, label, null, null, null, null, null, List.of(), reason, false);
        }

        /** 源说了「没有这个代码」。见 {@link #notFound()}。 */
        static Result notFound(String source, String label, String reason) {
            return new Result(source, label, null, null, null, null, null, List.of(), reason, true);
        }
    }

    /** 按路由取一个池外指数的估值。**只打路由指定的那一个域名。** */
    public Result fetch(OffPoolIndexResolver.Route route) {
        return switch (route.source()) {
            case CSINDEX -> fetchCsindex(route);
            case DANJUAN -> fetchDanjuan(route);
        };
    }

    // ------------------------------------------------------------------
    // 中证官网
    // ------------------------------------------------------------------

    private Result fetchCsindex(OffPoolIndexResolver.Route route) {
        String url = CSINDEX_URL + "?indexCode=" + route.sourceCode();
        try {
            Map<String, Object> body =
                    MarketDataClient.fetchJson(restTemplate, URI.create(url), CSINDEX_REFERER);
            // 业务信封：code=200 且 success=true。不看它的话，业务错误会被当成「0 个数据点」，
            // 于是页面说「该指数没有历史」——而真实原因可能是参数错了。
            if (!"200".equals(String.valueOf(body.get("code"))) || !Boolean.TRUE.equals(body.get("success"))) {
                return Result.failed(IndexFundPool.SOURCE_CSINDEX, route.label(),
                        "中证官网业务错误（code=" + body.get("code") + "），该指数估值未确认");
            }
            List<RollingPercentile.Point> points = csindexPoints(body.get("data"));
            if (points.isEmpty()) {
                // **notFound 而不是 failed**：请求成功、信封正常、data 是空的——源明确回答了
                // 「我这里没有这个代码」。这正是「把代码写错了」的样子，该回 404。
                return Result.notFound(IndexFundPool.SOURCE_CSINDEX, route.label(),
                        "中证官网没有 " + route.sourceCode() + " 的 PE 历史"
                                + "（该源不覆盖深证系代码，如 399xxx）");
            }
            RollingPercentile.Point last = points.get(points.size() - 1);
            // 分位现算，用的是与 Python 逐点对齐的那一个实现（RollingPercentileTest 守着）
            BigDecimal percentile = RollingPercentile.latest(points).orElse(null);
            return Result.ok(IndexFundPool.SOURCE_CSINDEX, route.label(),
                    IndexFundPool.METHOD_CSINDEX_ROLLING_10Y, null,
                    last.value(), percentile, last.date(), points);
        } catch (MarketDataException.MarketDataRateLimitedException e) {
            throw e;   // 上层进冷却 → 429；绝不换源重试
        } catch (RuntimeException e) {
            log.warn("中证官网不可达 code={}：{}", route.sourceCode(), MarketDataClient.shortReason(e));
            return Result.failed(IndexFundPool.SOURCE_CSINDEX, route.label(),
                    "中证官网不可达（" + MarketDataClient.shortReason(e) + "），该指数估值未确认");
        }
    }

    /**
     * 解析中证官网的 {@code data} 数组。
     *
     * <p>字段名是 {@code peg}——不是 {@code pe}，也不是 {@code peTtm}。这是实测钉死的，
     * 改名不会有任何报错，只会一夜之间所有中证系指数都「没有历史」。
     */
    static List<RollingPercentile.Point> csindexPoints(Object data) {
        if (!(data instanceof List<?> list)) {
            return List.of();
        }
        LocalDate today = LocalDate.now(BEIJING);
        Map<LocalDate, BigDecimal> byDate = new LinkedHashMap<>();
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> m)) {
                continue;
            }
            LocalDate day = csindexDay(m.get("tradeDate"));
            BigDecimal pe = MarketDataClient.dec(m.get("peg"));
            // 与 Python 侧逐条对齐：日期形态不对、PE 缺失/非正/超上限、未来日期，一律丢掉。
            // 未来日期确实会出现（中证官网提前挂出当日行），留着会让「今天」变成一个未来日。
            if (day == null || pe == null || pe.signum() <= 0 || pe.compareTo(PE_MAX) > 0
                    || day.isAfter(today)) {
                continue;
            }
            byDate.put(day, pe);
        }
        List<RollingPercentile.Point> points = new ArrayList<>();
        byDate.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(e -> points.add(new RollingPercentile.Point(e.getKey(), e.getValue())));
        return points;
    }

    /** {@code "20110628"} → {@code 2011-06-28}。形态不认识返回 null，**不猜**。 */
    static LocalDate csindexDay(Object raw) {
        String text = raw == null ? "" : String.valueOf(raw).trim();
        if (!CSINDEX_DAY.matcher(text).matches()) {
            return null;
        }
        try {
            return LocalDate.parse(text, DateTimeFormatter.BASIC_ISO_DATE);
        } catch (RuntimeException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------
    // 蛋卷
    // ------------------------------------------------------------------

    private Result fetchDanjuan(OffPoolIndexResolver.Route route) {
        try {
            Map<String, Object> body =
                    MarketDataClient.fetchJson(restTemplate, URI.create(DANJUAN_URL), DANJUAN_REFERER);
            Map<String, Map<String, Object>> items = danjuanItems(body);
            Map<String, Object> item = items.get(route.sourceCode().toUpperCase(java.util.Locale.ROOT));
            if (item == null) {
                // 与中证那边同理：蛋卷一次回了**全部**指数，清单里没有就是没有这个代码。
                return Result.notFound(IndexFundPool.SOURCE_DANJUAN, route.label(),
                        "蛋卷的 " + items.size() + " 个指数里没有 " + route.sourceCode());
            }
            BigDecimal pe = MarketDataClient.dec(item.get("pe"));
            LocalDate day = danjuanDay(item);
            String name = text(item.get("name"));
            if (pe == null || pe.signum() <= 0 || day == null) {
                // pe=0 在蛋卷意味着「没有数据」（实测确实有这种条目），不是「PE 是 0」
                return Result.failed(IndexFundPool.SOURCE_DANJUAN, route.label(),
                        "蛋卷的 " + route.sourceCode() + " 没有可用的 PE 或日期");
            }
            // **刻意只给一个点**：这支只回当日值。塞一个假的单点序列进 points
            // 会让调用方以为「有历史但很短」，而真相是「这条路没带历史」——
            // 两者在页面上是不同的话。所以 points 留空，由 hasHistory() 为 false 表达。
            // 蛋卷的**周频 PE 历史**在另一支 index_eva/pe_history，见 fetchDanjuanHistory。
            return Result.ok(IndexFundPool.SOURCE_DANJUAN, route.label(),
                    IndexFundPool.METHOD_DANJUAN, name, pe, danjuanPercentile(item), day, List.of());
        } catch (MarketDataException.MarketDataRateLimitedException e) {
            throw e;
        } catch (RuntimeException e) {
            log.warn("蛋卷不可达 code={}：{}", route.sourceCode(), MarketDataClient.shortReason(e));
            return Result.failed(IndexFundPool.SOURCE_DANJUAN, route.label(),
                    "蛋卷不可达（" + MarketDataClient.shortReason(e) + "），该指数估值未确认");
        }
    }

    /**
     * 蛋卷某个指数的 **PE 历史**（周频快照，约 52 点/年；实测 516 点覆盖 2016-09 ~ 2026-09）。
     *
     * <h2>它和 {@link #fetchDanjuan} 是**两支不同的接口**</h2>
     *
     * <p>{@code djapi/index_eva/dj} 一次回全部 63 个指数、但只有**当日**值；
     * 这一支按指数要历史，信封也不同（{@code data.index_eva_pe_growths}，
     * 不是 {@code result_code} + {@code data.items}），所以 {@code danjuanItems} 不能复用。
     *
     * <p><b>每条只有 {@code pe} 和 {@code ts}，没有分位</b>——分位由调用方用项目自己的
     * {@link RollingPercentile} 现算。实测这与蛋卷自家的 {@code pe_percentile} 是同一个口径
     * （对 {@code SZ399006} 的 516 个周频点现算得 28.29%，蛋卷报 27.48%，差 0.8pp，
     * 方向也一致：越高越贵）。所以拿它算出来的分位可以继续叫
     * {@link IndexFundPool#METHOD_DANJUAN}，不需要另立一个口径。
     *
     * <p>失败语义：不是每个指数都有历史（实测 {@code SZ399005} 回的是**空数组**），
     * 而且**乱填的代码也回空数组**——两者分不开，所以这条永远不返回 {@link Result#notFound()}：
     * 那会让调用方回 404，用户以为代码写错了。
     *
     * @throws MarketDataException.MarketDataRateLimitedException 被蛋卷拒绝。与
     *         {@link #fetchCsindex}、{@link #fetchDanjuan} 一致：上层 429、不换源重试。
     */
    public Result fetchDanjuanHistory(String indexCode) {
        String code = indexCode == null ? "" : indexCode.trim();
        String url = DANJUAN_HISTORY_URL + code + "?day=all";
        try {
            Map<String, Object> body =
                    MarketDataClient.fetchJson(restTemplate, URI.create(url), DANJUAN_REFERER);
            // **先看业务码**：day 给错时回 {"result_code":999001,"message":"参数错误"} 且**没有 data**。
            // 不看它就会把「参数错误」读成「这个指数没有历史」——两句在页面上是完全不同的话。
            String resultCode = body == null ? null : String.valueOf(body.getOrDefault("result_code", "0"));
            if (body == null || (!"0".equals(resultCode) && !"200".equals(resultCode))) {
                return Result.failed(IndexFundPool.SOURCE_DANJUAN, OffPoolIndexResolver.LABEL_DANJUAN,
                        "蛋卷 PE 历史业务错误（result_code=" + resultCode + " "
                                + (body == null ? "" : body.getOrDefault("message", "")) + "）");
            }
            List<RollingPercentile.Point> points = danjuanHistoryPoints(body.get("data"));
            if (points.size() <= 1) {
                return Result.failed(IndexFundPool.SOURCE_DANJUAN, OffPoolIndexResolver.LABEL_DANJUAN,
                        "蛋卷没有 " + code + " 的 PE 历史（该源不是每个指数都有）");
            }
            RollingPercentile.Point last = points.get(points.size() - 1);
            return Result.ok(IndexFundPool.SOURCE_DANJUAN, OffPoolIndexResolver.LABEL_DANJUAN,
                    IndexFundPool.METHOD_DANJUAN, null,
                    last.value(), RollingPercentile.latest(points).orElse(null), last.date(), points);
        } catch (MarketDataException.MarketDataRateLimitedException e) {
            throw e;
        } catch (RuntimeException e) {
            log.warn("蛋卷 PE 历史不可达 code={}：{}", code, MarketDataClient.shortReason(e));
            return Result.failed(IndexFundPool.SOURCE_DANJUAN, OffPoolIndexResolver.LABEL_DANJUAN,
                    "蛋卷 PE 历史不可达（" + MarketDataClient.shortReason(e) + "）");
        }
    }

    /**
     * {@code data.index_eva_pe_growths} → 升序的 PE 序列。
     *
     * <p>逐条与 {@link #csindexPoints} 同一个写法、同一个尺度，免得两个源的清洗习惯分叉：
     * 日期形态不认识、PE 缺失/非正/超上限、未来日期一律丢掉。蛋卷的 {@code pe=0}
     * 是「那天没有数据」而不是「PE 是 0」，留着会把整条曲线拉低。同一天出现两条时后者覆盖
     * （蛋卷偶尔会给当天补一条）。单点或空表由调用方统一当「没有历史」。
     */
    @SuppressWarnings("unchecked")
    static List<RollingPercentile.Point> danjuanHistoryPoints(Object data) {
        if (!(data instanceof Map<?, ?> dm)) {
            return List.of();
        }
        Object raw = ((Map<String, Object>) dm).get("index_eva_pe_growths");
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        LocalDate today = LocalDate.now(BEIJING);
        Map<LocalDate, BigDecimal> byDate = new LinkedHashMap<>();
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> m)) {
                continue;
            }
            Map<String, Object> row = (Map<String, Object>) m;
            LocalDate day = danjuanDay(row);
            BigDecimal pe = MarketDataClient.dec(row.get("pe"));
            if (day == null || pe == null || pe.signum() <= 0 || pe.compareTo(PE_MAX) > 0
                    || day.isAfter(today)) {
                continue;
            }
            byDate.put(day, pe);
        }
        List<RollingPercentile.Point> points = new ArrayList<>();
        byDate.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(e -> points.add(new RollingPercentile.Point(e.getKey(), e.getValue())));
        return points;
    }

    /**
     * 蛋卷某个指数的 **PB 历史**（周频快照，实测 300~517 点覆盖约 6~10 年）。
     */
    public Result fetchDanjuanPbHistory(String indexCode) {
        String code = indexCode == null ? "" : indexCode.trim();
        String url = DANJUAN_PB_HISTORY_URL + code + "?day=all";
        try {
            Map<String, Object> body =
                    MarketDataClient.fetchJson(restTemplate, URI.create(url), DANJUAN_REFERER);
            String resultCode = body == null ? null : String.valueOf(body.getOrDefault("result_code", "0"));
            if (body == null || (!"0".equals(resultCode) && !"200".equals(resultCode))) {
                return Result.failed(IndexFundPool.SOURCE_DANJUAN, OffPoolIndexResolver.LABEL_DANJUAN,
                        "蛋卷 PB 历史业务错误（result_code=" + resultCode + "）");
            }
            List<RollingPercentile.Point> points = danjuanPbHistoryPoints(body.get("data"));
            if (points.size() <= 1) {
                return Result.failed(IndexFundPool.SOURCE_DANJUAN, OffPoolIndexResolver.LABEL_DANJUAN,
                        "蛋卷没有 " + code + " 的 PB 历史");
            }
            RollingPercentile.Point last = points.get(points.size() - 1);
            return Result.ok(IndexFundPool.SOURCE_DANJUAN, OffPoolIndexResolver.LABEL_DANJUAN,
                    IndexFundPool.METHOD_DANJUAN, null,
                    last.value(), RollingPercentile.latest(points).orElse(null), last.date(), points);
        } catch (MarketDataException.MarketDataRateLimitedException e) {
            throw e;
        } catch (RuntimeException e) {
            log.warn("蛋卷 PB 历史不可达 code={}：{}", code, MarketDataClient.shortReason(e));
            return Result.failed(IndexFundPool.SOURCE_DANJUAN, OffPoolIndexResolver.LABEL_DANJUAN,
                    "蛋卷 PB 历史不可达（" + MarketDataClient.shortReason(e) + "）");
        }
    }

    /** {@code data.index_eva_pb_growths} → 升序正值 PB 序列。 */
    @SuppressWarnings("unchecked")
    static List<RollingPercentile.Point> danjuanPbHistoryPoints(Object data) {
        if (!(data instanceof Map<?, ?> dm)) {
            return List.of();
        }
        Object raw = ((Map<String, Object>) dm).get("index_eva_pb_growths");
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        LocalDate today = LocalDate.now(BEIJING);
        Map<LocalDate, BigDecimal> byDate = new LinkedHashMap<>();
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> m)) {
                continue;
            }
            Map<String, Object> row = (Map<String, Object>) m;
            LocalDate day = danjuanDay(row);
            BigDecimal pb = MarketDataClient.dec(row.get("pb"));
            if (day == null || pb == null || pb.signum() <= 0 || pb.compareTo(PB_MAX) > 0
                    || day.isAfter(today)) {
                continue;
            }
            byDate.put(day, pb);
        }
        List<RollingPercentile.Point> points = new ArrayList<>();
        byDate.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(e -> points.add(new RollingPercentile.Point(e.getKey(), e.getValue())));
        return points;
    }

    /**
     * {@code data.items} 按 {@code index_code} 大写归集。一次请求回**全部指数**，
     * 所以池外指数扩容几乎不额外花钱——但也正因为一次回全部，**不要**按指数逐个调它。
     */
    @SuppressWarnings("unchecked")
    static Map<String, Map<String, Object>> danjuanItems(Map<String, Object> body) {
        // 业务码：result_code 是字符串或数字，两种都见过
        String code = body == null ? null : String.valueOf(body.getOrDefault("result_code", "0"));
        if (body == null || (!"0".equals(code) && !"200".equals(code))) {
            throw new MarketDataException("蛋卷估值业务错误：result_code=" + code
                    + " " + (body == null ? "" : body.getOrDefault("result_msg", "")));
        }
        Object data = body.get("data");
        if (!(data instanceof Map<?, ?> dm)) {
            return Map.of();
        }
        Object items = dm.get("items");
        if (!(items instanceof List<?> list)) {
            return Map.of();
        }
        Map<String, Map<String, Object>> byCode = new LinkedHashMap<>();
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> m)) {
                continue;
            }
            Object indexCode = m.get("index_code");
            if (indexCode == null || String.valueOf(indexCode).isBlank()) {
                continue;
            }
            byCode.put(String.valueOf(indexCode).trim().toUpperCase(java.util.Locale.ROOT),
                    (Map<String, Object>) m);
        }
        return byCode;
    }

    /**
     * 蛋卷的日期：先试 {@code ts}（epoch **毫秒**，北京时间），退回 {@code date} 字段。
     *
     * <p>两处都不能省：{@code ts} 是主要来源，但实测有条目只有 {@code date}；
     * 而 {@code date} 的形态不认识时必须返回 null —— 猜日期等于把一个未知日说成已知。
     */
    static LocalDate danjuanDay(Map<String, Object> item) {
        Object ts = item.get("ts");
        if (ts instanceof Number n) {
            try {
                return Instant.ofEpochMilli(n.longValue()).atZone(BEIJING).toLocalDate();
            } catch (RuntimeException ignored) {
                // 落到下面的 date 字段
            }
        }
        String raw = text(item.get("date"));
        if (raw == null) {
            return null;
        }
        try {
            return LocalDate.parse(raw, ISO_DAY);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** 蛋卷的 {@code pe_percentile} 是 0–1 的比值，要用得乘 100。超出这个范围视为缺失。 */
    static BigDecimal danjuanPercentile(Map<String, Object> item) {
        return danjuanRatioPercent(item.get("pe_percentile"), false);
    }

    /** 蛋卷 0–1 比例字段转百分比（0~100）；{@code allowNegative} 为 true 时支持负值 ROE，且 0 视为缺失哨兵。 */
    static BigDecimal danjuanRatioPercent(Object rawObj, boolean allowNegative) {
        BigDecimal raw = MarketDataClient.dec(rawObj);
        if (raw == null) return null;
        if (allowNegative) {
            if (raw.compareTo(BigDecimal.ZERO) == 0) return null;
            if (raw.abs().compareTo(new BigDecimal("3")) > 0) return null;
            return raw.multiply(BigDecimal.valueOf(100));
        }
        if (raw.signum() < 0 || raw.compareTo(BigDecimal.ONE) > 0) {
            return null;
        }
        return raw.multiply(BigDecimal.valueOf(100));
    }

    // ------------------------------------------------------------------
    // 池外 ETF 跟踪指数名称解析（中证追踪股票指数检索 + 蛋卷全量目录）
    // ------------------------------------------------------------------

    public record CsindexMatch(String indexCode, String indexName) {}

    /** 官方指数成分股权重条目（仅保留有效 6 位 A 股代码，供前十大成分加权 PB/ROE 核算）。 */
    public record ConstituentWeight(
            String stockCode,
            String stockName,
            BigDecimal weightPct,
            LocalDate tradeDate
    ) {}

    /**
     * 拉取中证官网指定指数的最新前十大成分股权重（{@code index/weight/top10new/{code}}，纯 JSON）。
     * 触发限流时向上抛 {@link MarketDataException.MarketDataRateLimitedException}，其余异常返回空列表。
     */
    public List<ConstituentWeight> fetchCsindexTop10(String csindexCode) {
        String code = csindexCode == null ? "" : csindexCode.trim().toUpperCase(Locale.ROOT);
        if (!CSINDEX_CODE.matcher(code).matches()) {
            return List.of();
        }
        try {
            Map<String, Object> body = MarketDataClient.fetchJson(
                    restTemplate, URI.create(CSINDEX_TOP10_URL + code), CSINDEX_REFERER);
            return parseCsindexTop10(body);
        } catch (MarketDataException.MarketDataRateLimitedException e) {
            throw e;
        } catch (Exception e) {
            log.debug("拉取中证前十大成分权重跳过 code={}: {}", code, MarketDataClient.shortReason(e));
            return List.of();
        }
    }

    /** 解析中证 {@code index/weight/top10new} 响应中的 A 股成分股权重列表（纯函数可单测）。 */
    @SuppressWarnings("unchecked")
    static List<ConstituentWeight> parseCsindexTop10(Map<String, Object> body) {
        if (body == null || !"200".equals(String.valueOf(body.get("code")))
                || Boolean.FALSE.equals(body.get("success"))) {
            return List.of();
        }
        Object dataObj = body.get("data");
        if (!(dataObj instanceof Map<?, ?> dataMap)) {
            return List.of();
        }
        Map<String, Object> dm = (Map<String, Object>) dataMap;
        LocalDate updateDate = parseIsoOrCompactDate(dm.get("updateDate"));
        Object listObj = dm.get("weightList");
        if (!(listObj instanceof List<?> list) || list.isEmpty()) {
            return List.of();
        }
        Map<String, ConstituentWeight> byCode = new LinkedHashMap<>();
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> rawMap)) continue;
            Map<String, Object> row = (Map<String, Object>) rawMap;
            String stockCode = text(row.get("securityCode"));
            if (stockCode == null || !ASHARE_STOCK_CODE.matcher(stockCode).matches()) {
                continue;
            }
            BigDecimal weight = MarketDataClient.dec(row.get("preciseWeight"));
            if (weight == null || weight.signum() <= 0) {
                weight = MarketDataClient.dec(row.get("weight"));
            }
            if (weight == null || weight.signum() <= 0) continue;
            LocalDate rowDate = parseIsoOrCompactDate(row.get("tradeDate"));
            byCode.putIfAbsent(stockCode, new ConstituentWeight(
                    stockCode,
                    text(row.get("securityName")),
                    weight,
                    rowDate != null ? rowDate : updateDate));
        }
        return List.copyOf(byCode.values());
    }

    /**
     * 拉取天天基金 F10 公开季报前十大股票持仓明细（{@code fundf10.eastmoney.com}，隔离档案域，非 {@code clist}），
     * 供港股通/恒生系（5 位港股代码）及未入中证/国证成分目录的场内 ETF（如 513920）核算前十大持仓加权 PB 与 ROE。
     */
    public List<ConstituentWeight> fetchFundTop10Holdings(String etfCode) {
        String code = etfCode == null ? "" : etfCode.trim();
        if (!ASHARE_STOCK_CODE.matcher(code).matches()) {
            return List.of();
        }
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.set("Referer", FUND_HOLDINGS_REFERER_PREFIX + code + ".html");
            headers.set("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36");
            headers.set("Accept", "text/html,application/xhtml+xml,*/*;q=0.8");
            ResponseEntity<byte[]> resp = restTemplate.exchange(
                    URI.create(FUND_HOLDINGS_URL + code),
                    HttpMethod.GET,
                    new HttpEntity<>(headers),
                    byte[].class);
            byte[] raw = resp.getBody();
            if (raw == null || raw.length == 0) {
                return List.of();
            }
            return parseFundTop10Holdings(new String(raw, StandardCharsets.UTF_8));
        } catch (HttpStatusCodeException e) {
            if (e.getStatusCode().value() == 429 || e.getStatusCode().value() == 403) {
                throw new MarketDataException.MarketDataRateLimitedException(
                        "拉取基金前十大持仓触发限流（HTTP " + e.getStatusCode().value() + "）");
            }
            log.debug("拉取基金前十大持仓失败 etf={}: {}", code, e.getMessage());
            return List.of();
        } catch (MarketDataException.MarketDataRateLimitedException e) {
            throw e;
        } catch (Exception e) {
            log.debug("拉取基金前十大持仓跳过 etf={}: {}", code, MarketDataClient.shortReason(e));
            return List.of();
        }
    }

    /**
     * 解析天天基金 F10 {@code type=jjcc&topline=10} 响应中的最新一期前十大股票持仓（纯函数可单测）。
     * 同时支持 6 位 A 股代码与 5 位港股代码，并通过表头精确定位「占净值比例」列，绝不误读「涨跌幅」。
     */
    static List<ConstituentWeight> parseFundTop10Holdings(String html) {
        if (html == null || html.isBlank()) {
            return List.of();
        }
        LocalDate reportDate = null;
        Matcher dateMatcher = FUND_HOLDINGS_DATE.matcher(html);
        if (dateMatcher.find()) {
            reportDate = parseIsoOrCompactDate(dateMatcher.group(1));
        }
        Matcher tableMatcher = FUND_HOLDINGS_TABLE.matcher(html);
        if (!tableMatcher.find()) {
            return List.of();
        }
        String tableBody = tableMatcher.group(1);
        Matcher trMatcher = HTML_TR.matcher(tableBody);
        int codeCol = 1;
        int nameCol = 2;
        int weightCol = 6;
        boolean headerParsed = false;
        Map<String, ConstituentWeight> byCode = new LinkedHashMap<>();

        while (trMatcher.find()) {
            String rowHtml = trMatcher.group(1);
            if (!headerParsed && rowHtml.contains("<th")) {
                List<String> headers = extractHtmlCells(HTML_TH, rowHtml);
                for (int i = 0; i < headers.size(); i++) {
                    String h = headers.get(i);
                    if (h.contains("代码")) codeCol = i;
                    else if (h.contains("名称")) nameCol = i;
                    else if (h.contains("占净值")) weightCol = i;
                }
                headerParsed = true;
                continue;
            }
            List<String> tds = extractHtmlCells(HTML_TD, rowHtml);
            if (tds.size() <= Math.max(codeCol, nameCol)) {
                continue;
            }
            String stockCode = tds.get(codeCol).trim();
            if (!ASHARE_STOCK_CODE.matcher(stockCode).matches()
                    && !HK_STOCK_CODE.matcher(stockCode).matches()) {
                continue;
            }
            String stockName = tds.get(nameCol).trim();
            String weightCell = weightCol < tds.size() ? tds.get(weightCol) : null;
            if (weightCell == null || !weightCell.endsWith("%")) {
                weightCell = null;
                for (int i = Math.max(5, nameCol + 1); i < tds.size(); i++) {
                    if (tds.get(i).endsWith("%")) {
                        weightCell = tds.get(i);
                        break;
                    }
                }
            }
            if (weightCell == null) {
                continue;
            }
            BigDecimal weight = MarketDataClient.dec(weightCell.substring(0, weightCell.length() - 1).trim());
            if (weight == null || weight.signum() <= 0 || weight.compareTo(new BigDecimal("100")) > 0) {
                continue;
            }
            byCode.putIfAbsent(stockCode, new ConstituentWeight(
                    stockCode,
                    stockName.isEmpty() ? null : stockName,
                    weight,
                    reportDate));
        }
        return List.copyOf(byCode.values());
    }

    private static List<String> extractHtmlCells(Pattern cellPattern, String rowHtml) {
        List<String> out = new ArrayList<>();
        Matcher m = cellPattern.matcher(rowHtml);
        while (m.find()) {
            String plain = HTML_TAG.matcher(m.group(1)).replaceAll("")
                    .replace("&nbsp;", " ")
                    .trim();
            out.add(plain);
        }
        return out;
    }

    private static LocalDate parseIsoOrCompactDate(Object raw) {
        String s = text(raw);
        if (s == null) return null;
        if (CSINDEX_DAY.matcher(s).matches()) {
            return csindexDay(s);
        }
        if (s.length() >= 10 && s.substring(0, 10).matches("\\d{4}-\\d{2}-\\d{2}")) {
            try {
                return LocalDate.parse(s.substring(0, 10), ISO_DAY);
            } catch (RuntimeException ignored) {
                return null;
            }
        }
        return null;
    }

    public record DanjuanCatalogEntry(
            String indexCode,
            String name,
            BigDecimal pb,
            BigDecimal pbPercentile,
            BigDecimal roe,
            BigDecimal dividendYield,
            LocalDate asOfDate
    ) {
        /** 兼容既有 2 参构造器。 */
        public DanjuanCatalogEntry(String indexCode, String name) {
            this(indexCode, name, null, null, null, null, null);
        }
    }

    /**
     * 按官方跟踪指数名称在中证官网检索已发产品的股票指数代码（如「中证畜牧养殖指数」→ {@code 930707}）。
     * 仅返回严格名称匹配的股票类指数，杜绝跨类或模糊误配。
     */
    @SuppressWarnings("unchecked")
    public Optional<CsindexMatch> searchCsindexByName(String trackingTarget) {
        String cleanQuery = cleanIndexName(trackingTarget);
        if (cleanQuery.isBlank()) return Optional.empty();
        try {
            Map<String, Object> filter = new LinkedHashMap<>();
            filter.put("ifCustomized", null);
            filter.put("ifTracked", "是");
            filter.put("ifWeightCapped", null);
            filter.put("indexCompliance", null);
            filter.put("hotSpot", null);
            filter.put("indexClassify", null);
            filter.put("currency", null);
            filter.put("region", null);
            filter.put("assetClass", null);
            filter.put("indexSeries", null);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("sorter", Map.of("sortField", "null"));
            payload.put("pager", Map.of("pageNum", 1, "pageSize", 10));
            payload.put("indexFilter", filter);
            payload.put("searchInput", cleanQuery);

            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            headers.set("Referer", CSINDEX_REFERER);
            headers.set("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36");
            headers.set("Accept", "application/json, text/plain, */*");

            byte[] reqBytes = JSON.writeValueAsBytes(payload);
            ResponseEntity<byte[]> resp = restTemplate.exchange(
                    URI.create(CSINDEX_SEARCH_URL),
                    HttpMethod.POST,
                    new HttpEntity<>(reqBytes, headers),
                    byte[].class);
            byte[] raw = resp.getBody();
            if (raw == null || raw.length == 0) return Optional.empty();

            Map<String, Object> body = JSON.readValue(
                    new String(raw, StandardCharsets.UTF_8),
                    new TypeReference<Map<String, Object>>() {});
            if (!"200".equals(String.valueOf(body.get("code"))) || !Boolean.TRUE.equals(body.get("success"))) {
                return Optional.empty();
            }
            Object data = body.get("data");
            if (!(data instanceof List<?> list) || list.isEmpty()) {
                return Optional.empty();
            }
            List<Map<String, Object>> rows = new ArrayList<>(list.size());
            for (Object item : list) {
                if (item instanceof Map<?, ?> m) {
                    rows.add((Map<String, Object>) m);
                }
            }
            return resolveCsindexCandidate(trackingTarget, rows);
        } catch (HttpStatusCodeException e) {
            if (e.getStatusCode().value() == 429 || e.getStatusCode().value() == 403) {
                throw new MarketDataException.MarketDataRateLimitedException(
                        "中证指数检索被限流（HTTP " + e.getStatusCode().value() + "）");
            }
            log.debug("中证指数名检索失败 target={}: {}", trackingTarget, e.getMessage());
            return Optional.empty();
        } catch (MarketDataException.MarketDataRateLimitedException e) {
            throw e;
        } catch (Exception e) {
            log.debug("中证指数名检索跳过 target={}: {}", trackingTarget, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 先按简称精确匹配；若存在多个候选股票指数且简称均未精确命中（如「中证畜牧养殖指数」同时返回
     * 930707 中证畜牧 与 931946 畜牧养殖），调用官方 basic-info 核对 {@code indexFullNameCn} 全称消歧，
     * 杜绝把「中证畜牧养殖产业指数」当成「中证畜牧养殖指数」。
     */
    private Optional<CsindexMatch> resolveCsindexCandidate(
            String trackingTarget, List<Map<String, Object>> rows) {
        String cleanQuery = cleanIndexName(trackingTarget);
        List<CsindexMatch> equityRows = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            if (!"股票".equals(text(r.get("assetsClassify")))) continue;
            String code = text(r.get("indexCode"));
            String name = text(r.get("indexName"));
            if (code == null || !CSINDEX_CODE.matcher(code).matches() || name == null) continue;
            CsindexMatch m = new CsindexMatch(code.toUpperCase(Locale.ROOT), name);
            if (cleanIndexName(name).equalsIgnoreCase(cleanQuery)) {
                return Optional.of(m);
            }
            equityRows.add(m);
        }
        if (equityRows.size() >= 2) {
            int probeLimit = Math.min(3, equityRows.size());
            for (int i = 0; i < probeLimit; i++) {
                CsindexMatch candidate = equityRows.get(i);
                String fullName = fetchCsindexFullName(candidate.indexCode());
                if (fullName != null && cleanIndexName(fullName).equalsIgnoreCase(cleanQuery)) {
                    return Optional.of(new CsindexMatch(candidate.indexCode(), fullName));
                }
            }
        }
        return pickBestCsindexMatch(trackingTarget, rows);
    }

    @SuppressWarnings("unchecked")
    private String fetchCsindexFullName(String indexCode) {
        try {
            Map<String, Object> body = MarketDataClient.fetchJson(
                    restTemplate, URI.create(CSINDEX_BASIC_INFO_URL + indexCode), CSINDEX_REFERER);
            if (!"200".equals(String.valueOf(body.get("code")))) return null;
            Object data = body.get("data");
            if (data instanceof Map<?, ?> m) {
                return text(((Map<String, Object>) m).get("indexFullNameCn"));
            }
        } catch (MarketDataException.MarketDataRateLimitedException e) {
            throw e;
        } catch (Exception e) {
            log.debug("查询中证指数全称跳过 code={}: {}", indexCode, e.getMessage());
        }
        return null;
    }

    /**
     * 从中证检索结果中挑选唯一精确匹配的股票指数（纯函数可单测）。
     * 严格过滤非股票指数，且要求精确/规范/子串命中，拦截「中证国防」误命中「中证国安」类错配。
     */
    static Optional<CsindexMatch> pickBestCsindexMatch(
            String trackingTarget, List<Map<String, Object>> rows) {
        if (trackingTarget == null || trackingTarget.isBlank() || rows == null || rows.isEmpty()) {
            return Optional.empty();
        }
        String cleanQuery = cleanIndexName(trackingTarget);
        String canonQuery = canonicalIndexKey(trackingTarget);
        boolean wantsForeignCurrency = trackingTarget.contains("港元") || trackingTarget.contains("美元")
                || trackingTarget.toUpperCase(Locale.ROOT).contains("HKD")
                || trackingTarget.toUpperCase(Locale.ROOT).contains("USD");

        CsindexMatch best = null;
        int bestScore = 0;

        for (int i = 0; i < rows.size(); i++) {
            Map<String, Object> r = rows.get(i);
            String classify = text(r.get("assetsClassify"));
            if (!"股票".equals(classify)) continue;
            String code = text(r.get("indexCode"));
            String name = text(r.get("indexName"));
            if (code == null || !CSINDEX_CODE.matcher(code).matches() || name == null) continue;

            String cleanName = cleanIndexName(name);
            String canonName = canonicalIndexKey(name);
            int base = 0;
            if (cleanName.equalsIgnoreCase(cleanQuery)) {
                base = 1000;
            } else if (!canonName.isEmpty() && canonName.equals(canonQuery)) {
                base = 800;
            } else if (canonName.length() >= 2
                    && (cleanQuery.toUpperCase(Locale.ROOT).contains(canonName)
                    || canonQuery.contains(canonName))) {
                base = 500 + Math.min(180, canonName.length() * 20);
                if (cleanName.startsWith("中证") && cleanQuery.startsWith("中证")) {
                    base += 30;
                }
            }
            if (base < 500) continue;

            String curr = text(r.get("currency"));
            if (!wantsForeignCurrency && "人民币".equals(curr)) {
                base += 15;
            }
            // 同分时尊重中证官网自身相关度排序
            int score = base - i;
            if (score > bestScore) {
                bestScore = score;
                best = new CsindexMatch(code.toUpperCase(Locale.ROOT), name);
            }
        }
        return Optional.ofNullable(best);
    }

    /** 拉取蛋卷全量指数目录（单次请求覆盖全部 63 个指数及其 PB / PB分位 / ROE / 股息率，供池外匹配与 PB/ROE 缓存复用）。 */
    public List<DanjuanCatalogEntry> fetchDanjuanCatalog() {
        Map<String, Object> body =
                MarketDataClient.fetchJson(restTemplate, URI.create(DANJUAN_URL), DANJUAN_REFERER);
        return parseDanjuanCatalog(body);
    }

    /** 解析蛋卷 {@code index_eva/dj} 响应为全量目录条目（纯函数可单测）。 */
    static List<DanjuanCatalogEntry> parseDanjuanCatalog(Map<String, Object> body) {
        Map<String, Map<String, Object>> items = danjuanItems(body);
        List<DanjuanCatalogEntry> out = new ArrayList<>(items.size());
        for (Map.Entry<String, Map<String, Object>> e : items.entrySet()) {
            Map<String, Object> item = e.getValue();
            String name = text(item.get("name"));
            if (name == null) continue;
            BigDecimal pbRaw = MarketDataClient.dec(item.get("pb"));
            BigDecimal pb = (pbRaw != null && pbRaw.signum() > 0 && pbRaw.compareTo(PB_MAX) <= 0) ? pbRaw : null;
            BigDecimal pbPct = danjuanRatioPercent(item.get("pb_percentile"), false);
            BigDecimal roe = danjuanRatioPercent(item.get("roe"), true);
            BigDecimal yield = danjuanRatioPercent(item.get("yeild"), false);
            LocalDate day = danjuanDay(item);
            out.add(new DanjuanCatalogEntry(e.getKey(), name, pb, pbPct, roe, yield, day));
        }
        return List.copyOf(out);
    }

    static String cleanIndexName(String value) {
        if (value == null) return "";
        return value.replaceAll("\\s+", "")
                .replaceAll("[（(](?:价格|净收益|全收益|港元|港币|人民币|美元|HKD|CNY|USD)[)）]$", "")
                .replaceFirst("指数$", "")
                .replaceAll("[（(](?:价格|净收益|全收益|港元|港币|人民币|美元|HKD|CNY|USD)[)）]$", "")
                .replaceAll("(?:港元|港币|人民币|美元|全收益|净收益|价格)$", "");
    }

    static String canonicalIndexKey(String value) {
        if (value == null) return "";
        String s = cleanIndexName(value)
                .replaceAll("[（(][^）)]*[）)]", "")
                .replace("上证科创板", "科创")
                .replace("科创板", "科创")
                .toUpperCase(Locale.ROOT);
        s = s.replaceFirst("^(?:中证全指|中证|上证|深证|沪深|CS)", "");
        s = s.replaceAll("(?:成份|成分|主题|产业|行业|指数|指)$", "");
        s = s.replaceAll("(?:成份|成分|主题|产业)$", "");
        return s;
    }

    private static String text(Object raw) {
        String s = raw == null ? null : String.valueOf(raw).trim();
        return s == null || s.isEmpty() ? null : s;
    }
}
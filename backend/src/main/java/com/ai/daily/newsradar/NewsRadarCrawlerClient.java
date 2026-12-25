package com.ai.daily.newsradar;

import com.ai.daily.screener.MarketDataClient;
import com.ai.daily.screener.MarketDataException;
import com.ai.daily.screener.MarketPulseClient;
import com.ai.daily.screener.MarketPulseRuleEngine.RawNews;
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
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 多源 7×24 实时财经新闻抓取客户端（ADR-026 / ADR-033）。
 *
 * <p>隔离抓取五大公开无签名、低风控权威财经快讯源（各源独立冷却桶，绝不连累行情主链）：
 * <ol>
 *   <li><b>证券时报·人民财讯 7×24</b>（人民日报主管权威证券快讯，自带 {@code isRed}/{@code isTop} 官方标红）；</li>
 *   <li><b>东方财富 7×24 要闻</b>（{@code np-weblist.eastmoney.com} 独立资讯 CDN，仅抓 101 焦点要闻 + 103 A股股市，自带 {@code titleColor} 标红与个股代码，与 {@code push2} 行情域名完全隔离）；</li>
 *   <li><b>同花顺 7×24 快讯</b>（自带官方 {@code import} 标红与个股/板块标签）；</li>
 *   <li><b>华尔街见闻 7×24</b>（A股频道 + 全球宏观频道，自带 {@code score} 重要度分级）；</li>
 *   <li><b>新浪财经 7×24</b>（已剔除高杂讯综合流 {@code tag_id=0}，仅留 A股 + 宏观 + 行业 + 国际）。</li>
 * </ol>
 * 当用户主动针对某只 ETF / 个股点击「定向深挖」时，按需温和复用 {@link MarketPulseClient#fetchEastMoneyNewsWithContent} 补充专项深度资讯。
 */
@Slf4j
@Component
public class NewsRadarCrawlerClient {

    public static final String PROVIDER_THS_7X24 = "ths-7x24";
    public static final String PROVIDER_WSCN_7X24 = "wscn-7x24";
    public static final String PROVIDER_EM_7X24 = "em-7x24";
    public static final String PROVIDER_STCN_7X24 = "stcn-7x24";
    public static final String PROVIDER_TECH_RSS = "tech-rss";

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter STANDARD_DT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36";

    private static final String SINA_HOST = "https://zhibo.sina.com.cn/api/zhibo/feed";
    private static final String SINA_REFERER = "https://finance.sina.com.cn/7x24/";
    // 移除杂讯最重的综合频道 tag_id=0，保留 A股(10)、宏观(9)、行业(2)、公司(3)、数据(4)、国际(102)
    private static final List<Integer> SINA_TAGS = List.of(10, 9, 2, 3, 4, 102);

    private static final String THS_HOST = "https://news.10jqka.com.cn/tapp/news/push/stock/";
    private static final String THS_REFERER = "https://news.10jqka.com.cn/realtimenews.html";

    private static final String WSCN_HOST = "https://api-one-wscn.awtmt.com/apiv1/content/lives";
    private static final String WSCN_REFERER = "https://wallstreetcn.com/live/global";
    // 补齐美股(us-stock)、港股(hk-stock)与前沿科技(tech)频道，及时捕获海外科技龙头与未上市产业落地
    private static final List<String> WSCN_CHANNELS = List.of(
            "a-stock-channel", "global-channel", "us-stock-channel", "hk-stock-channel", "tech-channel");

    private static final String EM_7X24_HOST = "https://np-weblist.eastmoney.com/comm/web/getFastNewsList";
    private static final String EM_7X24_REFERER = "https://kuaixun.eastmoney.com/";
    // 101=焦点要闻，103=A股/上市公司要闻，102=全球宏观/海外市场要闻（实测含海外科技/美股重要动向，社会噪音由后续门禁严控）
    private static final List<Integer> EM_7X24_COLUMNS = List.of(101, 103, 102);

    private static final String STCN_HOST = "https://www.stcn.com/article/list/kx.html?type=kx";
    private static final String STCN_REFERER = "https://www.stcn.com/article/list/kx.html";

    private static final String QBITAI_RSS = "https://www.qbitai.com/feed";
    private static final String ITHOME_RSS = "https://www.ithome.com/rss/";

    /** 科技产业泛流（如 IT之家）硬科技/产业投资白名单，屏蔽手机评测与消费电子促销杂讯。 */
    private static final List<String> TECH_INDUSTRY_WHITELIST = List.of(
            "机器人", "人形机器人", "具身智能", "宇树", "Unitree", "Figure", "Optimus", "智元", "优必选",
            "灵巧手", "减速器", "丝杠", "波士顿动力",
            "半导体", "芯片", "光刻机", "晶圆", "存储芯片", "HBM", "GPU", "算力", "国产算力", "昇腾",
            "中芯国际", "寒武纪", "英伟达", "NVIDIA", "台积电", "ASML", "摩尔线程",
            "大模型", "人工智能", "OpenAI", "Anthropic", "DeepSeek", "智能体", "Agent", "多模态", "智算",
            "固态电池", "动力电池", "自动驾驶", "智能驾驶", "Robotaxi", "特斯拉", "比亚迪", "宁德时代", "小鹏",
            "商业航天", "低轨卫星", "星链", "火箭", "低空经济", "eVTOL", "无人机",
            "创新药", "脑机接口", "量子计算", "核聚变", "光伏", "储能", "工信部", "发改委", "科技部"
    );

    /** 消费电子零售/数码促销排除词（即使顺带出现芯片或 AI 也屏蔽）。 */
    private static final List<String> CONSUMER_GADGET_NOISE = List.of(
            "国补价", "首销价", "到手价", "优惠券", "限时特惠", "直降", "手机壳", "保护壳",
            "充电宝", "数据线", "真无线耳机", "蓝牙耳机", "智能手表表带", "机械键盘", "游戏鼠标",
            "壁纸", "外观渲染图", "开箱评测", "拆机评测", "跑分曝光", "内存涨价促销", "机箱风扇"
    );

    private static final ObjectMapper MAPPER =
            new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private final RestTemplate restTemplate;
    private final ScreenerCache screenerCache;
    private final MarketPulseClient marketPulseClient;

    public NewsRadarCrawlerClient(
            @Qualifier("marketRestTemplate") RestTemplate restTemplate,
            ScreenerCache screenerCache,
            MarketPulseClient marketPulseClient) {
        this.restTemplate = restTemplate;
        this.screenerCache = screenerCache;
        this.marketPulseClient = marketPulseClient;
    }

    /** 原始爬取新闻条目（保留原媒体重要度标红与关联代码线索）。 */
    public record RawCrawledNews(
            String rawTitle,
            String rawContent,
            LocalDateTime publishedAt,
            String source,
            String url,
            List<String> tags,
            boolean sourceImportant,
            List<String> stockCodeHints
    ) {}

    public record SourceFetchBatch(
            String sourceName,
            boolean healthy,
            String note,
            List<RawCrawledNews> items
    ) {}

    /**
     * 执行一轮全源实时抓取（权威高信噪比源优先排序，便于跨源去重时优先保留规范标题与标红）。
     *
     * @param deepPages true=启动/手动抓取多翻 1~2 页铺满当日与昨日底库；false=定时轻量抓取最新 1 页。
     */
    public List<SourceFetchBatch> fetchAllSources(boolean deepPages) {
        List<SourceFetchBatch> batches = new ArrayList<>(6);
        batches.add(fetchStcn(deepPages ? 55 : 35));
        batches.add(fetchEastMoney7x24(deepPages ? 35 : 25));
        batches.add(fetchThs(deepPages ? 3 : 2));
        batches.add(fetchWscn(deepPages ? 45 : 25));
        batches.add(fetchSina(deepPages ? 2 : 1));
        batches.add(fetchTechIndustryRss(deepPages ? 40 : 25));
        return batches;
    }

    /** 按需定向补充检索某具体 ETF / A 股 / 主题的东财专项深度资讯（遵守独立限流冷却）。 */
    public SourceFetchBatch fetchTargetedEastMoney(String keyword, int limit) {
        return fetchTargetedEastMoney(keyword, null, limit);
    }

    /** 按需定向深挖并把 6 位目标代码显式注入 {@code stockCodeHints}，确保任意 A 股定向深挖结果 100% 可按代码召回。 */
    public SourceFetchBatch fetchTargetedEastMoney(String keyword, String focusCodeHint, int limit) {
        if (keyword == null || keyword.isBlank() || marketPulseClient == null) {
            return new SourceFetchBatch(NewsRadarDTO.SOURCE_EASTMONEY, true, "未指定定向关键词", List.of());
        }
        List<String> hints = (focusCodeHint != null && focusCodeHint.trim().matches("\\d{6}"))
                ? List.of(focusCodeHint.trim())
                : List.of();
        try {
            List<RawNews> raw = marketPulseClient.fetchEastMoneyNewsWithContent(keyword.trim(), Math.min(20, Math.max(4, limit)));
            List<RawCrawledNews> out = new ArrayList<>(raw.size());
            for (RawNews n : raw) {
                out.add(new RawCrawledNews(
                        n.rawTitle(),
                        n.rawContent(),
                        n.publishedAt(),
                        n.source() == null || n.source().isBlank() ? NewsRadarDTO.SOURCE_EASTMONEY : n.source(),
                        n.url(),
                        n.tags() == null ? List.of(keyword.trim()) : n.tags(),
                        false,
                        hints));
            }
            return new SourceFetchBatch(
                    NewsRadarDTO.SOURCE_EASTMONEY,
                    true,
                    out.isEmpty() ? "暂未检索到更多东财专项资讯（或冷却保护中）" : "定向补充 " + out.size() + " 条",
                    out);
        } catch (RuntimeException e) {
            return new SourceFetchBatch(
                    NewsRadarDTO.SOURCE_EASTMONEY,
                    false,
                    "东财定向检索异常：" + MarketDataClient.shortReason(e),
                    List.of());
        }
    }

    // ------------------------------------------------------------------
    // 1. 新浪财经 7×24
    // ------------------------------------------------------------------

    public SourceFetchBatch fetchSina(int pages) {
        if (screenerCache.inCooldown(MarketPulseClient.PROVIDER_SINA_7X24)) {
            return new SourceFetchBatch(NewsRadarDTO.SOURCE_SINA, false, "源冷却保护中", List.of());
        }
        Map<String, RawCrawledNews> dedup = new LinkedHashMap<>();
        int pageCount = Math.max(1, Math.min(3, pages));
        int ok = 0;
        String lastErr = null;
        for (int tagId : SINA_TAGS) {
            int maxP = tagId == 10 ? pageCount : 1;
            for (int page = 1; page <= maxP; page++) {
                String url = SINA_HOST + "?page=" + page + "&page_size=28&zhibo_id=152&tag_id=" + tagId + "&dire=f&dpc=1";
                try {
                    String body = fetchUtf8(URI.create(url), SINA_REFERER);
                    List<RawCrawledNews> parsed = parseSinaJson(body);
                    ok++;
                    for (RawCrawledNews item : parsed) {
                        String key = item.url() != null ? item.url() : (item.publishedAt() + "|" + item.rawContent());
                        dedup.putIfAbsent(key, item);
                    }
                } catch (MarketDataException.MarketDataRateLimitedException e) {
                    screenerCache.enterCooldown(MarketPulseClient.PROVIDER_SINA_7X24);
                    return new SourceFetchBatch(NewsRadarDTO.SOURCE_SINA, false, "触发限流冷却保护", List.copyOf(dedup.values()));
                } catch (RuntimeException e) {
                    lastErr = MarketDataClient.shortReason(e);
                    log.debug("新浪 7x24 抓取跳过 tagId={} page={}: {}", tagId, page, lastErr);
                }
            }
        }
        boolean healthy = ok > 0;
        String note = healthy ? ("正常（本次抓回 " + dedup.size() + " 条）") : ("暂不可达：" + (lastErr == null ? "网络异常" : lastErr));
        return new SourceFetchBatch(NewsRadarDTO.SOURCE_SINA, healthy, note, List.copyOf(dedup.values()));
    }

    static List<RawCrawledNews> parseSinaJson(String jsonText) {
        if (jsonText == null || jsonText.isBlank()) return List.of();
        try {
            JsonNode list = MAPPER.readTree(jsonText).path("result").path("data").path("feed").path("list");
            if (!list.isArray()) return List.of();
            List<RawCrawledNews> out = new ArrayList<>();
            for (JsonNode item : list) {
                String richText = item.path("rich_text").asText("").trim();
                if (richText.isEmpty()) continue;
                LocalDateTime pub = parseStandardTime(item.path("create_time").asText(""));
                String docUrl = item.path("docurl").asText("").trim();
                if (docUrl.isEmpty()) docUrl = item.path("wapurl").asText("").trim();
                List<String> tags = new ArrayList<>();
                boolean important = false;
                JsonNode tagArr = item.path("tag");
                if (tagArr.isArray()) {
                    for (JsonNode t : tagArr) {
                        String name = t.path("name").asText("").trim();
                        if (!name.isEmpty()) {
                            tags.add(name);
                            if ("焦点".equals(name) || "宏观".equals(name)) {
                                important = true;
                            }
                        }
                    }
                }
                if (item.path("top_value").asInt(0) > 0) {
                    important = true;
                }
                out.add(new RawCrawledNews(
                        "",
                        richText,
                        pub,
                        NewsRadarDTO.SOURCE_SINA,
                        docUrl.isEmpty() ? null : docUrl,
                        tags,
                        important,
                        List.of()));
            }
            return out;
        } catch (Exception e) {
            log.warn("解析新浪 7x24 JSON 失败：{}", e.getMessage());
            return List.of();
        }
    }

    // ------------------------------------------------------------------
    // 2. 同花顺 7×24 实时快讯
    // ------------------------------------------------------------------

    public SourceFetchBatch fetchThs(int pages) {
        if (screenerCache.inCooldown(PROVIDER_THS_7X24)) {
            return new SourceFetchBatch(NewsRadarDTO.SOURCE_THS, false, "源冷却保护中", List.of());
        }
        Map<String, RawCrawledNews> dedup = new LinkedHashMap<>();
        int pageCount = Math.max(1, Math.min(4, pages));
        int ok = 0;
        String lastErr = null;
        for (int page = 1; page <= pageCount; page++) {
            String url = THS_HOST + "?page=" + page + "&tag=&track=website&pagesize=40";
            try {
                String body = fetchUtf8(URI.create(url), THS_REFERER);
                List<RawCrawledNews> parsed = parseThsJson(body);
                ok++;
                for (RawCrawledNews item : parsed) {
                    String key = item.url() != null ? item.url() : (item.publishedAt() + "|" + item.rawTitle());
                    dedup.putIfAbsent(key, item);
                }
            } catch (MarketDataException.MarketDataRateLimitedException e) {
                screenerCache.enterCooldown(PROVIDER_THS_7X24);
                return new SourceFetchBatch(NewsRadarDTO.SOURCE_THS, false, "触发限流冷却保护", List.copyOf(dedup.values()));
            } catch (RuntimeException e) {
                lastErr = MarketDataClient.shortReason(e);
                log.debug("同花顺 7x24 抓取跳过 page={}: {}", page, lastErr);
            }
        }
        boolean healthy = ok > 0;
        String note = healthy ? ("正常（本次抓回 " + dedup.size() + " 条）") : ("暂不可达：" + (lastErr == null ? "网络异常" : lastErr));
        return new SourceFetchBatch(NewsRadarDTO.SOURCE_THS, healthy, note, List.copyOf(dedup.values()));
    }

    static List<RawCrawledNews> parseThsJson(String jsonText) {
        if (jsonText == null || jsonText.isBlank()) return List.of();
        try {
            JsonNode list = MAPPER.readTree(jsonText).path("data").path("list");
            if (!list.isArray()) return List.of();
            List<RawCrawledNews> out = new ArrayList<>();
            for (JsonNode item : list) {
                String title = item.path("title").asText("").trim();
                String digest = item.path("digest").asText("").trim();
                if (digest.isEmpty()) digest = item.path("short").asText("").trim();
                if (title.isEmpty() && digest.isEmpty()) continue;

                LocalDateTime pub = parseEpochSeconds(item.path("ctime").asText(""));
                if (pub == null) pub = parseEpochSeconds(item.path("rtime").asText(""));
                String url = item.path("url").asText("").trim();

                boolean important = false;
                String impStr = item.path("import").asText("0").trim();
                String colorStr = item.path("color").asText("1").trim();
                if (!"0".equals(impStr) && !impStr.isEmpty()) important = true;
                if ("2".equals(colorStr) || "3".equals(colorStr)) important = true;

                List<String> tags = new ArrayList<>();
                JsonNode tagsArr = item.path("tags");
                if (tagsArr.isArray()) {
                    for (JsonNode t : tagsArr) {
                        String name = t.path("name").asText("").trim();
                        if (!name.isEmpty()) tags.add(name);
                    }
                }
                List<String> stockHints = new ArrayList<>();
                JsonNode stockArr = item.path("stock");
                if (stockArr.isArray()) {
                    for (JsonNode s : stockArr) {
                        String code = s.path("stockCode").asText("").trim();
                        if (code.matches("\\d{6}")) stockHints.add(code);
                    }
                }

                out.add(new RawCrawledNews(
                        title,
                        digest.isEmpty() ? title : digest,
                        pub,
                        NewsRadarDTO.SOURCE_THS,
                        url.isEmpty() ? null : url,
                        tags,
                        important,
                        stockHints));
            }
            return out;
        } catch (Exception e) {
            log.warn("解析同花顺 7x24 JSON 失败：{}", e.getMessage());
            return List.of();
        }
    }

    // ------------------------------------------------------------------
    // 3. 华尔街见闻 7×24
    // ------------------------------------------------------------------

    public SourceFetchBatch fetchWscn(int limitPerChannel) {
        if (screenerCache.inCooldown(PROVIDER_WSCN_7X24)) {
            return new SourceFetchBatch(NewsRadarDTO.SOURCE_WSCN, false, "源冷却保护中", List.of());
        }
        Map<String, RawCrawledNews> dedup = new LinkedHashMap<>();
        int lim = Math.max(10, Math.min(60, limitPerChannel));
        int ok = 0;
        String lastErr = null;
        for (String channel : WSCN_CHANNELS) {
            String url = WSCN_HOST + "?channel=" + channel + "&limit=" + lim;
            try {
                String body = fetchUtf8(URI.create(url), WSCN_REFERER);
                List<RawCrawledNews> parsed = parseWscnJson(body, channel);
                ok++;
                for (RawCrawledNews item : parsed) {
                    String key = item.url() != null ? item.url() : (item.publishedAt() + "|" + item.rawContent());
                    dedup.putIfAbsent(key, item);
                }
            } catch (MarketDataException.MarketDataRateLimitedException e) {
                screenerCache.enterCooldown(PROVIDER_WSCN_7X24);
                return new SourceFetchBatch(NewsRadarDTO.SOURCE_WSCN, false, "触发限流冷却保护", List.copyOf(dedup.values()));
            } catch (RuntimeException e) {
                lastErr = MarketDataClient.shortReason(e);
                log.debug("华尔街见闻 7x24 抓取跳过 channel={}: {}", channel, lastErr);
            }
        }
        boolean healthy = ok > 0;
        String note = healthy ? ("正常（本次抓回 " + dedup.size() + " 条）") : ("暂不可达：" + (lastErr == null ? "网络异常" : lastErr));
        return new SourceFetchBatch(NewsRadarDTO.SOURCE_WSCN, healthy, note, List.copyOf(dedup.values()));
    }

    static List<RawCrawledNews> parseWscnJson(String jsonText, String channel) {
        if (jsonText == null || jsonText.isBlank()) return List.of();
        try {
            JsonNode items = MAPPER.readTree(jsonText).path("data").path("items");
            if (!items.isArray()) return List.of();
            List<RawCrawledNews> out = new ArrayList<>();
            for (JsonNode item : items) {
                String title = item.path("title").asText("").trim();
                String content = item.path("content_text").asText("").trim();
                if (content.isEmpty()) content = item.path("content").asText("").trim();
                if (title.isEmpty() && content.isEmpty()) continue;

                long epoch = item.path("display_time").asLong(0L);
                LocalDateTime pub = epoch > 0 ? LocalDateTime.ofInstant(Instant.ofEpochSecond(epoch), SHANGHAI) : null;
                int score = item.path("score").asInt(1);
                boolean important = score >= 2;
                long id = item.path("id").asLong(0L);
                String url = id > 0 ? ("https://wallstreetcn.com/livenews/" + id) : null;

                List<String> tags = new ArrayList<>();
                if ("a-stock-channel".equals(channel)) tags.add("A股");
                else if ("global-channel".equals(channel)) tags.add("全球宏观");
                else if ("us-stock-channel".equals(channel)) tags.add("美股");
                else if ("hk-stock-channel".equals(channel)) tags.add("港股");
                else if ("tech-channel".equals(channel)) tags.add("前沿科技");
                JsonNode tagArr = item.path("tags");
                if (tagArr.isArray()) {
                    for (JsonNode t : tagArr) {
                        String name = t.path("name").asText("").trim();
                        if (!name.isEmpty()) tags.add(name);
                    }
                }
                List<String> stockHints = new ArrayList<>();
                JsonNode symbolsArr = item.path("symbols");
                if (symbolsArr.isArray()) {
                    for (JsonNode s : symbolsArr) {
                        String k = s.path("key").asText("").trim();
                        String digits = k.replaceAll("\\D", "");
                        if (digits.length() == 6) stockHints.add(digits);
                    }
                }

                out.add(new RawCrawledNews(
                        title,
                        content.isEmpty() ? title : content,
                        pub,
                        NewsRadarDTO.SOURCE_WSCN,
                        url,
                        tags,
                        important,
                        stockHints));
            }
            return out;
        } catch (Exception e) {
            log.warn("解析华尔街见闻 7x24 JSON 失败：{}", e.getMessage());
            return List.of();
        }
    }

    // ------------------------------------------------------------------
    // 4. 东方财富 7×24 焦点与股市要闻（独立资讯 CDN 域名，与行情主链隔离）
    // ------------------------------------------------------------------

    public SourceFetchBatch fetchEastMoney7x24(int pageSize) {
        if (screenerCache.inCooldown(PROVIDER_EM_7X24)) {
            return new SourceFetchBatch(NewsRadarDTO.SOURCE_EM_7X24, false, "源冷却保护中", List.of());
        }
        Map<String, RawCrawledNews> dedup = new LinkedHashMap<>();
        int size = Math.max(10, Math.min(40, pageSize));
        int ok = 0;
        String lastErr = null;
        for (int col : EM_7X24_COLUMNS) {
            String url = EM_7X24_HOST
                    + "?client=web&biz=web_724&fastColumn=" + col
                    + "&sortEnd=&pageSize=" + size + "&req_trace=" + System.currentTimeMillis();
            try {
                String body = fetchUtf8(URI.create(url), EM_7X24_REFERER);
                List<RawCrawledNews> parsed = parseEastMoney7x24Json(body, col);
                ok++;
                for (RawCrawledNews item : parsed) {
                    String key = item.url() != null ? item.url() : (item.publishedAt() + "|" + item.rawTitle());
                    dedup.putIfAbsent(key, item);
                }
            } catch (MarketDataException.MarketDataRateLimitedException e) {
                screenerCache.enterCooldown(PROVIDER_EM_7X24);
                return new SourceFetchBatch(NewsRadarDTO.SOURCE_EM_7X24, false, "触发限流冷却保护", List.copyOf(dedup.values()));
            } catch (RuntimeException e) {
                lastErr = MarketDataClient.shortReason(e);
                log.debug("东财 7x24 抓取跳过 fastColumn={}: {}", col, lastErr);
            }
        }
        boolean healthy = ok > 0;
        String note = healthy ? ("正常（本次抓回 " + dedup.size() + " 条）") : ("暂不可达：" + (lastErr == null ? "网络异常" : lastErr));
        return new SourceFetchBatch(NewsRadarDTO.SOURCE_EM_7X24, healthy, note, List.copyOf(dedup.values()));
    }

    static List<RawCrawledNews> parseEastMoney7x24Json(String jsonText, int fastColumn) {
        if (jsonText == null || jsonText.isBlank()) return List.of();
        try {
            JsonNode list = MAPPER.readTree(jsonText).path("data").path("fastNewsList");
            if (!list.isArray()) return List.of();
            List<RawCrawledNews> out = new ArrayList<>();
            for (JsonNode item : list) {
                String title = item.path("title").asText("").trim();
                String summary = item.path("summary").asText("").trim();
                if (title.isEmpty() && summary.isEmpty()) continue;

                LocalDateTime pub = parseStandardTime(item.path("showTime").asText(""));
                String code = item.path("code").asText("").trim();
                String url = code.isEmpty() ? null : ("https://finance.eastmoney.com/a/" + code + ".html");
                int titleColor = item.path("titleColor").asInt(0);
                // 东财 titleColor=3 为官方标红重点；fastColumn=101 且 titleColor>=2 为核心焦点
                boolean important = titleColor >= 2;

                List<String> tags = new ArrayList<>();
                if (fastColumn == 101) {
                    tags.add("焦点");
                } else if (fastColumn == 103) {
                    tags.add("A股");
                } else if (fastColumn == 102) {
                    tags.add("全球");
                }

                List<String> stockHints = new ArrayList<>();
                JsonNode stockArr = item.path("stockList");
                if (stockArr.isArray()) {
                    for (JsonNode s : stockArr) {
                        String raw = s.asText("").trim();
                        // 格式如 "1.600519" / "0.000858"，跳过 "90.BKxxxx" 板块号与 "106.AZN" 美股代码
                        int dot = raw.indexOf('.');
                        if (dot > 0) {
                            String marketPrefix = raw.substring(0, dot);
                            String secCode = raw.substring(dot + 1);
                            if (("0".equals(marketPrefix) || "1".equals(marketPrefix)) && secCode.matches("\\d{6}")) {
                                stockHints.add(secCode);
                            }
                        }
                    }
                }

                out.add(new RawCrawledNews(
                        title,
                        summary.isEmpty() ? title : summary,
                        pub,
                        NewsRadarDTO.SOURCE_EM_7X24,
                        url,
                        tags,
                        important,
                        stockHints));
            }
            return out;
        } catch (Exception e) {
            log.warn("解析东财 7x24 JSON 失败：{}", e.getMessage());
            return List.of();
        }
    }

    // ------------------------------------------------------------------
    // 5. 证券时报·人民财讯 7×24 快讯（人民日报主管官方证券媒体）
    // ------------------------------------------------------------------

    public SourceFetchBatch fetchStcn(int limit) {
        if (screenerCache.inCooldown(PROVIDER_STCN_7X24)) {
            return new SourceFetchBatch(NewsRadarDTO.SOURCE_STCN, false, "源冷却保护中", List.of());
        }
        int lim = Math.max(10, Math.min(60, limit));
        try {
            String body = fetchUtf8(URI.create(STCN_HOST), STCN_REFERER, true);
            List<RawCrawledNews> parsed = parseStcnJson(body, lim);
            boolean healthy = !parsed.isEmpty();
            String note = healthy ? ("正常（本次抓回 " + parsed.size() + " 条）") : "接口返回为空";
            return new SourceFetchBatch(NewsRadarDTO.SOURCE_STCN, healthy, note, parsed);
        } catch (MarketDataException.MarketDataRateLimitedException e) {
            screenerCache.enterCooldown(PROVIDER_STCN_7X24);
            return new SourceFetchBatch(NewsRadarDTO.SOURCE_STCN, false, "触发限流冷却保护", List.of());
        } catch (RuntimeException e) {
            String err = MarketDataClient.shortReason(e);
            log.debug("人民财讯 7x24 抓取跳过：{}", err);
            return new SourceFetchBatch(NewsRadarDTO.SOURCE_STCN, false, "暂不可达：" + err, List.of());
        }
    }

    static List<RawCrawledNews> parseStcnJson(String jsonText, int limit) {
        if (jsonText == null || jsonText.isBlank()) return List.of();
        try {
            JsonNode root = MAPPER.readTree(jsonText);
            if (root.path("state").asInt(0) != 1) return List.of();
            JsonNode data = root.path("data");
            if (!data.isArray()) return List.of();
            List<RawCrawledNews> out = new ArrayList<>();
            int cap = Math.max(1, limit);
            for (JsonNode item : data) {
                if (out.size() >= cap) break;
                String title = item.path("title").asText("").trim();
                String content = item.path("content").asText("").trim();
                if (title.isEmpty() && content.isEmpty()) continue;

                LocalDateTime pub = parseEpochSeconds(item.path("show_time").asText(""));
                if (pub == null) pub = parseEpochSeconds(item.path("time").asText(""));

                String webUrl = item.path("web_url").asText("").trim();
                if (webUrl.isEmpty()) webUrl = item.path("url").asText("").trim();
                String fullUrl = null;
                if (!webUrl.isEmpty()) {
                    fullUrl = webUrl.startsWith("http") ? webUrl : ("https://www.stcn.com" + (webUrl.startsWith("/") ? webUrl : "/" + webUrl));
                }

                boolean important = item.path("isRed").asInt(0) > 0
                        || item.path("red").asInt(0) > 0
                        || item.path("isTop").asInt(0) > 0;

                List<String> tags = new ArrayList<>();
                tags.add("人民财讯");
                if (important) tags.add("焦点");

                out.add(new RawCrawledNews(
                        title,
                        content.isEmpty() ? title : content,
                        pub,
                        NewsRadarDTO.SOURCE_STCN,
                        fullUrl,
                        tags,
                        important,
                        List.of()));
            }
            return out;
        } catch (Exception e) {
            log.warn("解析人民财讯 7x24 JSON 失败：{}", e.getMessage());
            return List.of();
        }
    }

    // ------------------------------------------------------------------
    // 6. 科技产业一手 RSS（量子位 + IT之家硬科技白名单，补齐未上市科技龙头商业化盲区）
    // ------------------------------------------------------------------

    public SourceFetchBatch fetchTechIndustryRss(int limit) {
        if (screenerCache.inCooldown(PROVIDER_TECH_RSS)) {
            return new SourceFetchBatch(NewsRadarDTO.SOURCE_TECH_RSS, false, "源冷却保护中", List.of());
        }
        Map<String, RawCrawledNews> dedup = new LinkedHashMap<>();
        int cap = Math.max(10, Math.min(60, limit));
        int ok = 0;
        String lastErr = null;

        // 1) 量子位（垂直 AI/具身智能/机器人/芯片一线科技媒体）
        try {
            String xml = fetchUtf8(URI.create(QBITAI_RSS), "https://www.qbitai.com/");
            List<RawCrawledNews> parsed = parseTechRssXml(xml, "量子位", false, 15);
            ok++;
            for (RawCrawledNews item : parsed) {
                String key = item.url() != null ? item.url() : item.rawTitle();
                dedup.putIfAbsent(key, item);
            }
        } catch (MarketDataException.MarketDataRateLimitedException e) {
            screenerCache.enterCooldown(PROVIDER_TECH_RSS);
            return new SourceFetchBatch(NewsRadarDTO.SOURCE_TECH_RSS, false, "触发限流冷却保护", List.copyOf(dedup.values()));
        } catch (RuntimeException e) {
            lastErr = MarketDataClient.shortReason(e);
            log.debug("量子位 RSS 抓取跳过：{}", lastErr);
        }

        // 2) IT之家（极速实时科技流，必须经过硬科技/产业投资白名单过滤屏蔽消费电子促销杂讯）
        try {
            String xml = fetchUtf8(URI.create(ITHOME_RSS), "https://www.ithome.com/");
            List<RawCrawledNews> parsed = parseTechRssXml(xml, "IT之家", true, cap);
            ok++;
            for (RawCrawledNews item : parsed) {
                if (dedup.size() >= cap) break;
                String key = item.url() != null ? item.url() : item.rawTitle();
                dedup.putIfAbsent(key, item);
            }
        } catch (MarketDataException.MarketDataRateLimitedException e) {
            screenerCache.enterCooldown(PROVIDER_TECH_RSS);
            return new SourceFetchBatch(NewsRadarDTO.SOURCE_TECH_RSS, false, "触发限流冷却保护", List.copyOf(dedup.values()));
        } catch (RuntimeException e) {
            lastErr = MarketDataClient.shortReason(e);
            log.debug("IT之家 RSS 抓取跳过：{}", lastErr);
        }

        boolean healthy = ok > 0;
        String note = healthy ? ("正常（本次抓回 " + dedup.size() + " 条）") : ("暂不可达：" + (lastErr == null ? "网络异常" : lastErr));
        return new SourceFetchBatch(NewsRadarDTO.SOURCE_TECH_RSS, healthy, note, List.copyOf(dedup.values()));
    }

    static List<RawCrawledNews> parseTechRssXml(
            String xmlText, String mediaLabel, boolean requireHardTechWhitelist, int limit) {
        if (xmlText == null || xmlText.isBlank()) return List.of();
        try {
            String cleanXml = xmlText.replaceFirst("^\\uFEFF", "").trim();
            javax.xml.parsers.DocumentBuilderFactory dbf = javax.xml.parsers.DocumentBuilderFactory.newInstance();
            dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            dbf.setFeature("http://xml.org/sax/features/external-general-entities", false);
            dbf.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            dbf.setXIncludeAware(false);
            dbf.setExpandEntityReferences(false);
            org.w3c.dom.Document doc = dbf.newDocumentBuilder()
                    .parse(new java.io.ByteArrayInputStream(cleanXml.getBytes(StandardCharsets.UTF_8)));
            org.w3c.dom.NodeList items = doc.getElementsByTagName("item");
            List<RawCrawledNews> out = new ArrayList<>();
            int cap = Math.max(1, limit);
            for (int i = 0; i < items.getLength() && out.size() < cap; i++) {
                org.w3c.dom.Node node = items.item(i);
                if (!(node instanceof org.w3c.dom.Element el)) continue;
                String title = childText(el, "title");
                String desc = childText(el, "description");
                String link = childText(el, "link");
                String pubStr = childText(el, "pubDate");
                if (title.isEmpty()) continue;

                String plainDesc = desc.replaceAll("<[^>]*>", " ").replaceAll("\\s+", " ").trim();
                if (plainDesc.length() > 360) plainDesc = plainDesc.substring(0, 359) + "…";
                String combined = title + "\n" + plainDesc;

                if (containsAnyText(combined, CONSUMER_GADGET_NOISE)) continue;
                if (requireHardTechWhitelist && !matchesHardTechWhitelist(title, plainDesc)) continue;

                LocalDateTime pub = parseRfcDateTime(pubStr);
                List<String> tags = List.of("前沿科技", mediaLabel);
                out.add(new RawCrawledNews(
                        title,
                        plainDesc.isEmpty() ? title : plainDesc,
                        pub,
                        NewsRadarDTO.SOURCE_TECH_RSS,
                        link.isEmpty() ? null : link,
                        tags,
                        false,
                        List.of()));
            }
            return out;
        } catch (Exception e) {
            log.warn("解析科技产业 RSS（{}）失败：{}", mediaLabel, e.getMessage());
            return List.of();
        }
    }

    private static boolean matchesHardTechWhitelist(String title, String body) {
        if (title == null) return false;
        // 标题直接命中硬科技关键词，避免正文顺带提一嘴“AI手机”误放行
        for (String kw : TECH_INDUSTRY_WHITELIST) {
            if (NewsRadarRuleEngine.countKeywordMatches(title, kw) > 0) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsAnyText(String text, List<String> words) {
        if (text == null || text.isEmpty()) return false;
        for (String w : words) {
            if (text.contains(w)) return true;
        }
        return false;
    }

    private static String childText(org.w3c.dom.Element parent, String tagName) {
        org.w3c.dom.NodeList nl = parent.getElementsByTagName(tagName);
        if (nl == null || nl.getLength() == 0) return "";
        String v = nl.item(0).getTextContent();
        return v == null ? "" : v.trim();
    }

    private static LocalDateTime parseRfcDateTime(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return java.time.ZonedDateTime.parse(raw.trim(), DateTimeFormatter.RFC_1123_DATE_TIME)
                    .withZoneSameInstant(SHANGHAI)
                    .toLocalDateTime();
        } catch (RuntimeException ignored) {
            return parseStandardTime(raw);
        }
    }

    // ------------------------------------------------------------------
    // 底层 HTTP 与时间解析工具
    // ------------------------------------------------------------------

    private String fetchUtf8(URI uri, String referer) {
        return fetchUtf8(uri, referer, false);
    }

    private String fetchUtf8(URI uri, String referer, boolean xhr) {
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.set("Referer", referer);
            headers.set("User-Agent", UA);
            if (xhr) {
                headers.set("X-Requested-With", "XMLHttpRequest");
                headers.set("Accept", "application/json, text/javascript, */*; q=0.01");
            }
            ResponseEntity<byte[]> resp = restTemplate.exchange(
                    uri, HttpMethod.GET, new HttpEntity<>(headers), byte[].class);
            byte[] raw = resp.getBody();
            return raw == null ? "" : new String(raw, StandardCharsets.UTF_8);
        } catch (RuntimeException e) {
            if (isThrottled(e)) {
                throw new MarketDataException.MarketDataRateLimitedException(
                        "资讯源触发限流（" + MarketDataClient.shortReason(e) + "）", e);
            }
            throw e;
        }
    }

    private static boolean isThrottled(Throwable err) {
        Throwable cur = err;
        for (int depth = 0; cur != null && depth < 6; depth++, cur = cur.getCause()) {
            if (cur instanceof org.springframework.web.client.HttpStatusCodeException hse) {
                int code = hse.getStatusCode().value();
                if (code == 429 || code == 403 || code == 418) return true;
            }
            String msg = cur.getMessage();
            if (msg != null && (msg.contains("429") || msg.contains("Too Many Requests") || msg.contains("rate limit"))) {
                return true;
            }
        }
        return false;
    }

    private static LocalDateTime parseStandardTime(String s) {
        if (s == null || s.isBlank()) return null;
        String t = s.trim();
        try {
            if (t.length() == 19) return LocalDateTime.parse(t, STANDARD_DT);
            if (t.length() == 16) return LocalDateTime.parse(t + ":00", STANDARD_DT);
        } catch (RuntimeException ignored) {}
        return null;
    }

    private static LocalDateTime parseEpochSeconds(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            long sec = Long.parseLong(raw.trim());
            if (sec > 1_000_000_000_000L) sec = sec / 1000L;
            if (sec <= 0) return null;
            return LocalDateTime.ofInstant(Instant.ofEpochSecond(sec), SHANGHAI);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}

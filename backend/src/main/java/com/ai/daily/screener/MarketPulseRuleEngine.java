package com.ai.daily.screener;

import com.ai.daily.newsradar.NewsRadarRuleEngine;
import com.ai.daily.screener.MarketPulseDTO.BreadthView;
import com.ai.daily.screener.MarketPulseDTO.EtfPulseCard;
import com.ai.daily.screener.MarketPulseDTO.GlobalBenchmarkCard;
import com.ai.daily.screener.MarketPulseDTO.IndexCard;
import com.ai.daily.screener.MarketPulseDTO.MarketOverview;
import com.ai.daily.screener.MarketPulseDTO.PremiumRiskView;
import com.ai.daily.screener.MarketPulseDTO.PriceVolumeVerifyView;
import com.ai.daily.screener.MarketPulseDTO.PulseNewsItem;
import com.ai.daily.screener.MarketPulseDTO.PulseSnapshot;
import com.ai.daily.screener.MarketPulseDTO.SignalSummary;
import com.ai.daily.screener.MarketPulseDTO.StyleCompareView;
import com.ai.daily.screener.MarketPulseDTO.TurnoverView;
import com.ai.daily.screener.MarketPulseDTO.ValuationQuadrantView;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 「大盘 + ETF 消息面看板」纯函数评估引擎（ADR-017 / ADR-018）。
 *
 * <p>不读取系统时钟、不发起网络请求。包含：
 * <ul>
 *   <li>大盘全景与全球隔夜跨市场风向合成；</li>
 *   <li>快讯清洗、3-gram 去重与消息硬核度三级分类（L1 真金白银 / L2 部委行业规划 / L3 观点快讯）；</li>
 *   <li>量价真伪成色校验（放量收强资金真认 vs 冲高回落一日游利好兑现警示）；</li>
 *   <li>实时 IOPV 折溢价率三级风控熔断灯（尤其拦截跨境 QDII 高溢价场内追高）；</li>
 *   <li>「消息面 × 估值分位」四象限共振定性。</li>
 * </ul>
 */
public final class MarketPulseRuleEngine {

    private MarketPulseRuleEngine() {
    }

    public static final String CAT_BROAD = "BROAD";
    public static final String CAT_TECH = "TECH";
    public static final String CAT_SECTOR = "SECTOR";
    public static final String CAT_DIVIDEND = "DIVIDEND";
    public static final String CAT_OVERSEAS_GOLD = "OVERSEAS_GOLD";
    public static final String CAT_CUSTOM = "CUSTOM";

    private static final BigDecimal YI = BigDecimal.valueOf(100_000_000L);
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100L);
    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final Pattern BRACKET_TITLE = Pattern.compile("^\\s*【([^】]{4,80})】\\s*(.*)$", Pattern.DOTALL);
    private static final Pattern HTML_TAG = Pattern.compile("<[^>]*>");
    private static final Pattern MULTI_SPACE = Pattern.compile("[ \\t\\x0B\\f\\r]+");
    private static final Pattern MULTI_NEWLINE = Pattern.compile("\\n{3,}");

    /** 严禁出现在 AI 增强研判理由中的违规承诺/荐股词。命中任一即回退规则文案。 */
    static final List<String> BANNED_ADVICE_WORDS = List.of(
            "目标价", "必涨", "稳赚", "保本", "满仓", "梭哈", "加杠杆", "翻倍", "无脑买", "抄底满上"
    );

    /** 顶部展示的 6 张核心大盘指数卡。 */
    public static final List<IndexSpec> CORE_INDICES = List.of(
            new IndexSpec("sh000001", "000001", "上证指数"),
            new IndexSpec("sz399001", "399001", "深证成指"),
            new IndexSpec("sz399006", "399006", "创业板指"),
            new IndexSpec("sh000688", "000688", "科创50"),
            new IndexSpec("sh000300", "000300", "沪深300"),
            new IndexSpec("bj899050", "899050", "北证50")
    );

    /** 顶部全球隔夜与跨市场风向指标定义（12 项：美股/芯片/中概/港股/亚太/A50/油金/美元与人民币）。 */
    public static final List<GlobalSpec> GLOBAL_BENCHMARKS = List.of(
            new GlobalSpec("usIXIC", "纳斯达克", "美股隔夜"),
            new GlobalSpec("usINX", "标普500", "美股隔夜"),
            new GlobalSpec("gb_sox", "费城半导体", "全球芯片"),
            new GlobalSpec("usHXC", "中国金龙", "中概隔夜"),
            new GlobalSpec("hkHSI", "恒生指数", "港股联动"),
            new GlobalSpec("hkHSTECH", "恒生科技", "港股联动"),
            new GlobalSpec("znb_NKY", "日经225", "亚太风向"),
            new GlobalSpec("hf_CHA50CFD", "富时A50期指", "期指风向"),
            new GlobalSpec("hf_OIL", "布伦特原油", "能源地缘"),
            new GlobalSpec("hf_GC", "纽约黄金", "商品避险"),
            new GlobalSpec("DINIW", "美元指数", "美元强弱"),
            new GlobalSpec("fx_susdcnh", "离岸人民币", "汇率风向")
    );

    public static final String SMALL_CAP_SYMBOL = "sh000852";
    public static final String LARGE_CAP_SYMBOL = "sh000300";

    /** 默认覆盖的 15 只核心主流 ETF（含与代码查询 PortfolioPanel 对齐的 assetGroup）。 */
    public static final List<EtfSpec> DEFAULT_ETFS = List.of(
            new EtfSpec("510300", "sh510300", "沪深300ETF", CAT_BROAD, "核心宽基", "csi300", false, false,
                    List.of("沪深300", "大盘", "A股", "三大指数", "蓝筹", "核心资产", "汇金", "险资", "社融", "PMI", "降准", "政治局会议")),
            new EtfSpec("510500", "sh510500", "中证500ETF", CAT_BROAD, "核心宽基", "csi300", false, false,
                    List.of("中证500", "中盘", "专精特新", "制造业", "PMI", "工业企业利润", "A股", "两市成交")),
            new EtfSpec("159915", "sz159915", "创业板ETF", CAT_BROAD, "核心宽基", "chinext", false, false,
                    List.of("创业板", "双创", "宁德时代", "成长股", "新能源", "光伏", "锂电", "医药", "算力")),
            new EtfSpec("588000", "sh588000", "科创50ETF", CAT_BROAD, "核心宽基", "technology", false, false,
                    List.of("科创50", "科创板", "双创", "硬科技", "自主可控", "芯片", "半导体", "中芯国际", "国产替代")),
            new EtfSpec("512480", "sh512480", "半导体ETF", CAT_TECH, "科技成长", "technology", false, false,
                    List.of("半导体", "芯片", "晶圆", "光刻机", "算力芯片", "国产算力", "存储芯片", "封测", "GPU", "HBM", "大基金", "昇腾", "摩尔线程", "英伟达")),
            new EtfSpec("515070", "sh515070", "人工智能ETF", CAT_TECH, "科技成长", "technology", false, false,
                    List.of("人工智能", "AI", "大模型", "算力", "国产算力", "智算", "数据中心", "光模块", "CPO", "智能体", "DeepSeek", "OpenAI", "具身智能")),
            new EtfSpec("515030", "sh515030", "新能源车ETF", CAT_SECTOR, "行业主题", "chinext", false, false,
                    List.of("新能源车", "新能源汽车", "锂电", "固态电池", "充电桩", "智能驾驶", "自动驾驶", "车企", "乘联会", "比亚迪", "以旧换新")),
            new EtfSpec("159847", "sz159847", "医疗ETF", CAT_SECTOR, "行业主题", null, false, false,
                    List.of("医疗", "医药", "创新药", "集采", "医保", "医疗器械", "CXO", "临床", "药监局", "生物医药")),
            new EtfSpec("159672", "sz159672", "主要消费ETF", CAT_SECTOR, "行业主题", null, false, false,
                    List.of("促消费", "扩内需", "内需", "社零", "社会消费品零售", "消费品零售", "消费板块", "大消费", "居民消费", "消费复苏", "白酒", "茅台", "五粮液", "食品饮料", "乳品", "零售额", "免税", "家电", "以旧换新")),
            new EtfSpec("512000", "sh512000", "券商ETF", CAT_SECTOR, "行业主题", null, false, false,
                    List.of("券商", "证券公司", "证券板块", "资本市场", "证监会", "并购重组", "印花税", "互换便利", "投行", "两融")),
            new EtfSpec("512890", "sh512890", "红利低波ETF", CAT_DIVIDEND, "红利防御", "dividend", false, false,
                    List.of("红利", "高股息", "分红", "央企", "国企改革", "市值管理", "险资举牌", "银行", "煤炭", "公用事业", "长线资金")),
            new EtfSpec("518880", "sh518880", "黄金ETF", CAT_OVERSEAS_GOLD, "海外与黄金", "gold", false, true,
                    List.of("黄金", "金价", "央行购金", "美联储", "美债", "美元指数", "避险", "地缘", "通胀", "COMEX")),
            new EtfSpec("513180", "sh513180", "恒生科技ETF", CAT_OVERSEAS_GOLD, "海外与黄金", "overseas", true, false,
                    List.of("恒生科技", "港股", "恒指", "恒生指数", "腾讯", "阿里", "美团", "小米", "中概股", "南向资金", "平台经济")),
            new EtfSpec("513100", "sh513100", "纳指ETF", CAT_OVERSEAS_GOLD, "海外与黄金", "overseas", true, false,
                    List.of("纳指", "纳斯达克", "美股", "英伟达", "苹果", "微软", "谷歌", "特斯拉", "美联储", "非农", "美国CPI")),
            new EtfSpec("513500", "sh513500", "标普500ETF", CAT_OVERSEAS_GOLD, "海外与黄金", "overseas", true, false,
                    List.of("标普500", "标普", "道指", "美股", "美联储", "美债收益率", "非农", "美国经济", "华尔街")),
            new EtfSpec("562500", "sh562500", "机器人ETF", CAT_TECH, "科技成长", "technology", false, false,
                    List.of("机器人", "人形机器人", "具身智能", "宇树", "Figure", "Optimus", "智元机器人", "优必选", "灵巧手", "减速器", "丝杠", "空心杯电机", "工业机器人"))
    );

    private static final Map<String, List<String>> INDUSTRY_KEYWORD_CLUSTERS = Map.ofEntries(
            Map.entry("军工", List.of("军工", "国防", "航天", "商业航天", "低空经济", "航空", "无人机", "卫星", "船舶")),
            Map.entry("国防", List.of("军工", "国防", "航天", "航空", "导弹", "船舶")),
            Map.entry("游戏", List.of("游戏", "版号", "动漫", "电竞", "网游", "手游", "传媒")),
            Map.entry("传媒", List.of("传媒", "影视", "票房", "短剧", "广告", "游戏", "文化")),
            Map.entry("银行", List.of("银行", "息差", "降准", "LPR", "信贷", "社融", "红利", "高股息")),
            Map.entry("地产", List.of("房地产", "地产", "楼市", "房价", "保交楼", "房贷", "土拍", "住建部")),
            Map.entry("房地产", List.of("房地产", "地产", "楼市", "房价", "保交楼", "房贷", "住建部")),
            Map.entry("煤炭", List.of("煤炭", "动力煤", "焦煤", "煤价", "能源", "电力", "高股息")),
            Map.entry("有色", List.of("有色", "铜", "铝", "稀土", "锂", "金属", "大宗商品")),
            Map.entry("通信", List.of("通信", "5G", "6G", "光模块", "算力网络", "运营商", "卫星互联网")),
            Map.entry("5G", List.of("5G", "通信", "光模块", "基站", "算力", "射频")),
            Map.entry("光伏", List.of("光伏", "硅料", "组件", "储能", "逆变器", "新能源", "装机")),
            Map.entry("储能", List.of("储能", "锂电", "光伏", "电网", "电力设备", "特高压")),
            Map.entry("医药", List.of("医药", "创新药", "中药", "医保", "集采", "药监局", "医疗")),
            Map.entry("酒", List.of("白酒", "茅台", "五粮液", "酒企", "消费", "批价")),
            Map.entry("环保", List.of("环保", "碳中和", "节能", "双碳", "绿电", "水务")),
            Map.entry("中概", List.of("中概", "互联网", "港股", "腾讯", "阿里", "拼多多", "平台经济")),
            Map.entry("软件", List.of("软件", "信创", "国产软件", "操作系统", "云计算", "鸿蒙", "网络安全")),
            Map.entry("机器人", List.of("机器人", "人形机器人", "具身智能", "宇树", "Figure", "Optimus", "优必选", "灵巧手", "减速器", "丝杠", "自动化", "特斯拉"))
    );

    /** L1 硬核级（真金白银 / 法定决策 / 实质落地动作）。 */
    static final List<String> TIER_L1_WORDS = List.of(
            "政治局", "国务院", "央行", "降准", "降息", "美联储利率决议", "联邦基金利率",
            "汇金", "增持", "回购", "大基金", "印花税", "互换便利", "专项债", "特别国债",
            "补贴", "获批", "中标", "大单", "签署合同", "业绩预告", "业绩快报", "分红",
            "加征关税", "出口管制", "制裁", "立案", "处罚", "退市", "风险警示", "央行购金",
            "标准体系", "建设指南", "九部门", "多部门"
    );

    /** L2 规划级（部委指导意见 / 行业官方统计 / 政策方案）。 */
    static final List<String> TIER_L2_WORDS = List.of(
            "证监会", "发改委", "财政部", "工信部", "住建部", "药监局", "商务部", "能源局",
            "指导意见", "行动方案", "管理办法", "印发", "规划", "试点", "标准", "条例",
            "PMI", "社融", "CPI", "PPI", "非农", "乘联会", "新闻联播"
    );

    private static final List<String> POSITIVE_WORDS = List.of(
            "利好", "大涨", "走强", "突破", "新高", "回暖", "提振", "复苏", "超预期", "大增",
            "增长", "净流入", "增持", "回购", "获批", "支持", "扶持", "补贴", "降准", "降息",
            "宽松", "放量上涨", "中标", "大单", "落地", "印发", "推进", "加快", "积极", "扩内需",
            "促消费", "稳增长", "上调", "领涨", "反弹", "企稳", "红盘",
            "部署", "进厂", "量产", "投产", "交付", "商用", "商业化", "集中训练", "定点", "装车"
    );

    private static final List<String> NEGATIVE_WORDS = List.of(
            "利空", "大跌", "走低", "走弱", "跳水", "下挫", "重挫", "暴跌", "承压", "下滑",
            "亏损", "不及预期", "减持", "净流出", "缩量走低", "集体下跌", "处罚", "立案", "风险警示",
            "制裁", "管制", "加征关税", "限制", "违约", "下调", "鹰派", "推迟降息", "加息",
            "破位", "杀跌", "回调", "降温", "调查"
    );

    private static final List<String> GOLD_BULLISH_WORDS = List.of(
            "避险", "央行购金", "增持黄金", "金价上涨", "黄金走高", "降息", "地缘冲突", "地缘紧张", "通胀升温"
    );

    private static final List<String> GOLD_BEARISH_WORDS = List.of(
            "美元走强", "美债收益率飙升", "推迟降息", "暂停购金", "金价下跌", "金价跳水", "鹰派"
    );

    private static final List<String> NEGATION_PREFIXES = List.of(
            "未", "不", "无", "否认", "并非", "难以", "暂不", "没有"
    );

    private static final List<String> IMPORTANT_WORDS = List.of(
            "政治局", "国务院", "央行", "证监会", "发改委", "财政部", "工信部", "美联储",
            "收评", "午评", "重磅", "突发", "新闻联播", "降准", "降息", "关税", "印花税",
            "创天量", "历史新高", "集体"
    );

    private static final List<String> MACRO_ANCHOR_WORDS = List.of(
            "A股", "三大指数", "上证", "深证", "创业板", "收评", "午评", "两市", "政治局",
            "央行", "证监会", "财政部", "发改委", "社融", "PMI", "降准", "降息"
    );

    public record IndexSpec(String symbol, String code, String name) {
    }

    public record GlobalSpec(String symbol, String name, String regionTag) {
    }

    public record EtfSpec(
            String code,
            String symbol,
            String name,
            String category,
            String categoryLabel,
            String assetGroup,
            boolean qdii,
            boolean gold,
            List<String> keywords
    ) {
    }

    /** 原始实时报价（含 IOPV、折溢价率、量比、日内开高低价）。 */
    public record RawQuote(
            String symbol,
            String code,
            String name,
            BigDecimal price,
            BigDecimal prevClose,
            BigDecimal openPrice,
            BigDecimal highPrice,
            BigDecimal lowPrice,
            BigDecimal changeAmount,
            BigDecimal pctChange,
            BigDecimal amountYuan,
            BigDecimal marketCapYuan,
            BigDecimal volumeRatio,
            BigDecimal iopv,
            BigDecimal premiumRatePct,
            LocalDateTime quoteTime,
            String provider
    ) {
        /** 兼容简写构造器（测试夹具友好）。 */
        public RawQuote(
                String symbol, String code, String name,
                BigDecimal price, BigDecimal prevClose,
                BigDecimal changeAmount, BigDecimal pctChange,
                BigDecimal amountYuan, BigDecimal marketCapYuan,
                LocalDateTime quoteTime, String provider) {
            this(symbol, code, name, price, prevClose, null, null, null,
                    changeAmount, pctChange, amountYuan, marketCapYuan,
                    null, null, null, quoteTime, provider);
        }
    }

    /** 本地估值与价格位置上下文（用于计算四象限共振）。 */
    public record EtfValuationContext(
            BigDecimal peTtm,
            BigDecimal pePercentile,
            String valuationSource,
            BigDecimal pricePercentile1Y
    ) {
    }

    public record RawBreadthFlow(
            int upCount,
            int downCount,
            int flatCount,
            BigDecimal netInflowYuan,
            String note,
            String source,
            String netInflowDate,
            String netInflowCapturedAt,
            String netInflowStatus,
            String netInflowNote,
            BigDecimal netInflowReferenceYuan
    ) {
        public RawBreadthFlow(int upCount, int downCount, int flatCount, BigDecimal netInflowYuan, String note, String source) {
            this(upCount, downCount, flatCount, netInflowYuan, note, source,
                    null, null, netInflowYuan != null ? "LIVE" : "UNAVAILABLE", null, null);
        }

        public RawBreadthFlow(int upCount, int downCount, int flatCount, BigDecimal netInflowYuan, String note) {
            this(upCount, downCount, flatCount, netInflowYuan, note, null);
        }
    }

    public record RawTurnoverHistory(
            LocalDate latestDate,
            BigDecimal latestShSzAmountYuan,
            LocalDate prevDate,
            BigDecimal prevShSzAmountYuan
    ) {
    }

    public record RawNews(
            String rawTitle,
            String rawContent,
            LocalDateTime publishedAt,
            String source,
            String url,
            List<String> tags
    ) {
    }

    public record AiEnhancement(
            String marketHeadline,
            Map<String, AiEtfOpinion> etfOpinions
    ) {
    }

    public record AiEtfOpinion(
            String signal,
            String headline,
            String rationale,
            List<String> catalysts
    ) {
    }

    public static String etfSymbolOf(String rawCode) {
        if (rawCode == null) return null;
        String c = rawCode.trim();
        if (!c.matches("\\d{6}")) return null;
        if (c.startsWith("5")) return "sh" + c;
        if (c.startsWith("1")) return "sz" + c;
        return null;
    }

    public static String inferAssetGroup(String code, String name) {
        String text = ((code == null ? "" : code) + " " + (name == null ? "" : name)).toLowerCase(Locale.ROOT);
        if (text.contains("黄金") || text.contains("上海金") || "518880".equals(code) || "159934".equals(code)) {
            return "gold";
        }
        if (text.contains("纳指") || text.contains("纳斯达克") || text.contains("标普") || text.contains("恒生")
                || text.contains("中概") || text.contains("港股") || text.contains("德国") || text.contains("日经")) {
            return "overseas";
        }
        if (text.contains("红利") || text.contains("高股息") || text.contains("银行") || text.contains("煤炭")) {
            return "dividend";
        }
        if (text.contains("创业板") || text.contains("科创创业")) {
            return "chinext";
        }
        if (text.contains("沪深300") || text.contains("上证50") || text.contains("中证500") || text.contains("中证800")) {
            return "csi300";
        }
        if (text.contains("科技") || text.contains("半导体") || text.contains("芯片") || text.contains("人工智能")
                || text.contains("科创") || text.contains("软件") || text.contains("通信") || text.contains("5g")) {
            return "technology";
        }
        return null;
    }

    public static EtfSpec buildCustomEtfSpec(String code, String displayName, String trackingHint) {
        String symbol = etfSymbolOf(code);
        String safeName = (displayName == null || displayName.isBlank()) ? ("ETF " + code) : displayName.trim();
        boolean qdii = safeName.contains("纳指") || safeName.contains("标普") || safeName.contains("恒生")
                || safeName.contains("港股") || safeName.contains("中概") || safeName.contains("日经")
                || safeName.contains("德国") || safeName.contains("美国");
        boolean gold = safeName.contains("黄金") || safeName.contains("上海金");
        String group = inferAssetGroup(code, safeName + " " + (trackingHint == null ? "" : trackingHint));

        Set<String> kw = new LinkedHashSet<>();
        String coreStem = safeName
                .replaceAll("(?i)ETF", "")
                .replaceAll("(华泰柏瑞|华夏|易方达|南方|嘉实|广发|博时|国泰|华宝|华安|银华|富国|鹏华|工银|招商|天弘|汇添富|国联安|建信|景顺长城)", "")
                .trim();
        if (coreStem.length() >= 2) {
            kw.add(coreStem);
        }
        if (trackingHint != null && trackingHint.trim().length() >= 2) {
            kw.add(trackingHint.trim());
        }
        String combined = safeName + " " + (trackingHint == null ? "" : trackingHint);
        for (Map.Entry<String, List<String>> entry : INDUSTRY_KEYWORD_CLUSTERS.entrySet()) {
            if (combined.contains(entry.getKey())) {
                kw.addAll(entry.getValue());
            }
        }
        if (kw.isEmpty()) {
            kw.add(safeName);
        }
        return new EtfSpec(code, symbol, safeName, CAT_CUSTOM, "我的自选", group, qdii, gold, List.copyOf(kw));
    }

    /** 兼容无估值/无全球风向的旧调用入口。 */
    public static PulseSnapshot evaluate(
            LocalDateTime now,
            Map<String, RawQuote> quotesBySymbol,
            RawBreadthFlow breadthFlow,
            RawTurnoverHistory turnoverHistory,
            List<RawNews> rawNewsList,
            Map<String, List<RawNews>> extraNewsByEtfCode,
            List<EtfSpec> etfSpecs,
            List<String> degradations,
            AiEnhancement aiEnhancement
    ) {
        return evaluate(now, quotesBySymbol, Map.of(), Map.of(), breadthFlow, turnoverHistory,
                rawNewsList, extraNewsByEtfCode, etfSpecs, degradations, aiEnhancement);
    }

    /**
     * 全量纯函数评估入口（兼容未传预映射资讯的旧调用）。
     */
    public static PulseSnapshot evaluate(
            LocalDateTime now,
            Map<String, RawQuote> quotesBySymbol,
            Map<String, GlobalBenchmarkCard> globalBySymbol,
            Map<String, EtfValuationContext> valuationByEtfCode,
            RawBreadthFlow breadthFlow,
            RawTurnoverHistory turnoverHistory,
            List<RawNews> rawNewsList,
            Map<String, List<RawNews>> extraNewsByEtfCode,
            List<EtfSpec> etfSpecs,
            List<String> degradations,
            AiEnhancement aiEnhancement
    ) {
        return evaluate(now, quotesBySymbol, globalBySymbol, valuationByEtfCode, breadthFlow,
                turnoverHistory, rawNewsList, extraNewsByEtfCode, Map.of(), etfSpecs, degradations, aiEnhancement);
    }

    /**
     * 全量纯函数评估入口（支持直接消费五源持久化资讯库预映射与 AI 精标结果）。
     */
    public static PulseSnapshot evaluate(
            LocalDateTime now,
            Map<String, RawQuote> quotesBySymbol,
            Map<String, GlobalBenchmarkCard> globalBySymbol,
            Map<String, EtfValuationContext> valuationByEtfCode,
            RawBreadthFlow breadthFlow,
            RawTurnoverHistory turnoverHistory,
            List<RawNews> rawNewsList,
            Map<String, List<RawNews>> extraNewsByEtfCode,
            Map<String, List<PulseNewsItem>> preMappedNewsByEtfCode,
            List<EtfSpec> etfSpecs,
            List<String> degradations,
            AiEnhancement aiEnhancement
    ) {
        Map<String, RawQuote> quotes = quotesBySymbol == null ? Map.of() : quotesBySymbol;
        Map<String, GlobalBenchmarkCard> globals = globalBySymbol == null ? Map.of() : globalBySymbol;
        Map<String, EtfValuationContext> valuations = valuationByEtfCode == null ? Map.of() : valuationByEtfCode;
        Map<String, List<PulseNewsItem>> preMapped = preMappedNewsByEtfCode == null ? Map.of() : preMappedNewsByEtfCode;
        List<String> notes = new ArrayList<>(degradations == null ? List.of() : degradations);

        LocalDate marketDate = resolveMarketDate(now, quotes);
        MarketStatusInfo statusInfo = resolveMarketStatus(now, marketDate);
        boolean preOpenSession = isPreOpenSession(now, marketDate, statusInfo.status());

        // 大盘核心指数点位
        List<IndexCard> indexCards = new ArrayList<>();
        for (IndexSpec spec : CORE_INDICES) {
            RawQuote q = quotes.get(spec.symbol());
            indexCards.add(new IndexCard(
                    spec.symbol(),
                    spec.code(),
                    q != null && q.name() != null && !q.name().isBlank() ? q.name() : spec.name(),
                    q == null ? null : scale2(q.price()),
                    q == null ? null : scale2(q.changeAmount()),
                    q == null ? null : scale2(q.pctChange()),
                    q == null ? null : toYi(q.amountYuan(), 1),
                    q != null && q.quoteTime() != null ? q.quoteTime().format(DT_FMT) : null
            ));
        }

        // 全球隔夜与跨市场风向条
        List<GlobalBenchmarkCard> globalCards = new ArrayList<>();
        for (GlobalSpec gSpec : GLOBAL_BENCHMARKS) {
            GlobalBenchmarkCard g = globals.get(gSpec.symbol());
            if (g != null && g.price() != null) {
                globalCards.add(g);
            }
        }

        BreadthView breadth = buildBreadth(breadthFlow);
        String netInflowStatus = breadthFlow == null ? "UNAVAILABLE" : breadthFlow.netInflowStatus();
        boolean netInflowLive = "LIVE".equals(netInflowStatus) || (netInflowStatus == null && breadthFlow != null && breadthFlow.netInflowYuan() != null);
        BigDecimal netInflowYi = (breadthFlow != null && netInflowLive && breadthFlow.netInflowYuan() != null)
                ? toYi(breadthFlow.netInflowYuan(), 2)
                : null;
        BigDecimal netInflowReferenceYi = (breadthFlow != null && breadthFlow.netInflowReferenceYuan() != null)
                ? toYi(breadthFlow.netInflowReferenceYuan(), 2)
                : null;
        String netInflowDate = breadthFlow == null ? null : breadthFlow.netInflowDate();
        String netInflowCapturedAt = breadthFlow == null ? null : breadthFlow.netInflowCapturedAt();
        String netInflowNote = breadthFlow == null ? null : breadthFlow.netInflowNote();
        if (netInflowStatus == null) {
            netInflowStatus = netInflowYi != null ? "LIVE" : "UNAVAILABLE";
        }
        TurnoverView turnover = buildTurnover(now, marketDate, statusInfo.status(), quotes, turnoverHistory);
        StyleCompareView styleCompare = buildStyleCompare(quotes.get(LARGE_CAP_SYMBOL), quotes.get(SMALL_CAP_SYMBOL));

        List<PulseNewsItem> cleanedFeed = cleanAndDeduplicateNews(rawNewsList, false);
        LocalDate effectiveToday = now != null ? now.toLocalDate() : marketDate;
        List<PulseNewsItem> spotlight = pickSpotlightNews(cleanedFeed, 5, effectiveToday);

        RawQuote shIndex = quotes.get("sh000001");
        BigDecimal marketPct = shIndex != null ? shIndex.pctChange() : null;

        Set<String> defaultCodes = new LinkedHashSet<>();
        for (EtfSpec d : DEFAULT_ETFS) defaultCodes.add(d.code());

        List<EtfSpec> specs = (etfSpecs == null || etfSpecs.isEmpty()) ? DEFAULT_ETFS : etfSpecs;
        List<EtfPulseCard> cards = new ArrayList<>();
        boolean anyAiApplied = false;

        for (EtfSpec spec : specs) {
            RawQuote q = spec.symbol() == null ? null : quotes.get(spec.symbol());
            List<RawNews> extraRaw = extraNewsByEtfCode == null
                    ? List.of()
                    : extraNewsByEtfCode.getOrDefault(spec.code(), List.of());
            List<PulseNewsItem> extraCleaned = cleanAndDeduplicateNews(extraRaw, spec.gold());
            List<PulseNewsItem> preMappedForEtf = preMapped.getOrDefault(spec.code(), List.of());
            EtfValuationContext valCtx = valuations.get(spec.code());

            EtfPulseCard ruleCard = evaluateOneEtf(
                    now, preOpenSession, spec, !defaultCodes.contains(spec.code()), q, valCtx,
                    marketPct, cleanedFeed, extraCleaned, preMappedForEtf);

            AiEtfOpinion aiOp = (aiEnhancement != null && aiEnhancement.etfOpinions() != null)
                    ? aiEnhancement.etfOpinions().get(spec.code())
                    : null;
            EtfPulseCard finalCard = mergeAiOpinion(ruleCard, aiOp, valCtx);
            if (finalCard != ruleCard) {
                anyAiApplied = true;
            }
            cards.add(finalCard);
        }

        int bullish = 0;
        int bearish = 0;
        int wait = 0;
        for (EtfPulseCard c : cards) {
            switch (c.signal()) {
                case MarketPulseDTO.SIGNAL_BULLISH -> bullish++;
                case MarketPulseDTO.SIGNAL_BEARISH -> bearish++;
                default -> wait++;
            }
        }
        SignalSummary summary = new SignalSummary(cards.size(), bullish, bearish, wait);

        String ruleMarketHeadline = buildRuleMarketHeadline(indexCards, breadth, turnover, spotlight, effectiveToday);
        String finalMarketHeadline = ruleMarketHeadline;
        if (aiEnhancement != null && isValidAiText(aiEnhancement.marketHeadline(), 140)) {
            finalMarketHeadline = aiEnhancement.marketHeadline().trim();
            anyAiApplied = true;
        }

        MarketOverview overview = new MarketOverview(
                indexCards,
                List.copyOf(globalCards),
                breadth,
                turnover,
                netInflowYi,
                styleCompare,
                finalMarketHeadline,
                spotlight,
                netInflowDate,
                netInflowCapturedAt,
                netInflowStatus,
                netInflowNote,
                netInflowReferenceYi
        );

        List<PulseNewsItem> topLiveFeed = cleanedFeed.size() <= 30
                ? cleanedFeed
                : List.copyOf(cleanedFeed.subList(0, 30));

        return new PulseSnapshot(
                now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")),
                marketDate.toString(),
                weekdayCn(marketDate.getDayOfWeek()),
                statusInfo.status(),
                statusInfo.label(),
                anyAiApplied ? MarketPulseDTO.MODE_AI_ENHANCED : MarketPulseDTO.MODE_RULE_BASED,
                false,
                overview,
                summary,
                List.copyOf(cards),
                topLiveFeed,
                null,
                List.copyOf(notes),
                MarketPulseDTO.DISCLAIMER
        );
    }

    // ==================================================================
    // 新闻清洗、标题提炼、硬核度分级（L1/L2/L3）、极性识别与跨源 3-gram 去重
    // ==================================================================

    public static List<PulseNewsItem> cleanAndDeduplicateNews(List<RawNews> rawList, boolean goldContext) {
        if (rawList == null || rawList.isEmpty()) return List.of();
        List<RawNews> ordered = new ArrayList<>();
        for (RawNews r : rawList) {
            if (r != null) ordered.add(r);
        }
        ordered.sort(Comparator.comparing(
                (RawNews r) -> r.publishedAt() == null ? LocalDateTime.MIN : r.publishedAt()).reversed());

        List<PulseNewsItem> accepted = new ArrayList<>();
        List<String> acceptedKeys = new ArrayList<>();
        Set<String> seenUrls = new LinkedHashSet<>();

        for (RawNews raw : ordered) {
            TitleAndBody tb = extractTitleAndContent(raw.rawTitle(), raw.rawContent());
            if (tb.title().length() < 5) continue;
            if (NewsRadarRuleEngine.isHardNoise(tb.title(), tb.content())) {
                continue;
            }

            String urlKey = NewsDigestService.normalizeUrl(raw.url());
            if (!urlKey.isEmpty() && seenUrls.contains(urlKey)) {
                continue;
            }
            String titleKey = NewsDigestService.normalizeTitle(tb.title());
            if (titleKey.isEmpty() || isNearDuplicate(acceptedKeys, titleKey)) {
                continue;
            }
            if (!urlKey.isEmpty()) seenUrls.add(urlKey);
            acceptedKeys.add(titleKey);

            String combinedText = tb.title() + " " + tb.content();
            List<String> tags = sanitizeTags(raw.tags());
            TierInfo tierInfo = detectNewsTier(tb.title(), tb.content(), tags);
            boolean important = MarketPulseDTO.TIER_L1.equals(tierInfo.tier())
                    || (!NewsRadarRuleEngine.isForeignCentralBank(tb.title(), tb.content())
                        && isImportantNews(combinedText, tags));
            PolarityResult pol = detectPolarity(combinedText, goldContext);

            String pubText = raw.publishedAt() == null ? "" : raw.publishedAt().format(DT_FMT);
            String source = (raw.source() == null || raw.source().isBlank()) ? "财经快讯" : raw.source().trim();
            String id = shortHash(source + "|" + pubText + "|" + tb.title());

            accepted.add(new PulseNewsItem(
                    id,
                    tb.title(),
                    tb.content(),
                    pubText,
                    source,
                    raw.url() == null || raw.url().isBlank() ? null : raw.url().trim(),
                    tags,
                    pol.polarity(),
                    pol.label(),
                    tierInfo.tier(),
                    tierInfo.label(),
                    important,
                    pol.impactHint()
            ));
        }
        return List.copyOf(accepted);
    }

    private record TierInfo(String tier, String label, double scoreMultiplier) {
    }

    /**
     * 消息含金量硬核度分级：
     * L1 真金白银/法定决策 > L2 部委规划/官方行业统计 > L3 常规盘面观点/外围快讯。
     */
    static TierInfo detectNewsTier(String text, List<String> tags) {
        return detectNewsTier(text, "", tags);
    }

    static TierInfo detectNewsTier(String title, String content, List<String> tags) {
        String safeTitle = title == null ? "" : title;
        String safeContent = content == null ? "" : content;
        String text = safeContent.isBlank() ? safeTitle : (safeTitle + " " + safeContent);
        if (!text.isBlank()) {
            boolean foreignCb = NewsRadarRuleEngine.isForeignCentralBank(safeTitle, safeContent);
            boolean foreignDomestic = NewsRadarRuleEngine.isForeignDomesticContext(safeTitle, safeContent);
            boolean hasGlobalMajorTrigger = text.contains("美联储") || text.contains("对华")
                    || text.contains("出口管制") || text.contains("制裁");
            if ((foreignCb || foreignDomestic) && !hasGlobalMajorTrigger) {
                if (NewsRadarRuleEngine.isMajorForeignCentralBank(text)) {
                    return new TierInfo(MarketPulseDTO.TIER_L2, "L2 海外主要央行", 1.10);
                }
                if (foreignCb) {
                    return new TierInfo(MarketPulseDTO.TIER_L3, "L3 海外央行快讯", 0.85);
                }
            }

            for (String w : TIER_L1_WORDS) {
                if (text.contains(w)) {
                    if (foreignDomestic && !hasGlobalMajorTrigger && !text.contains("关税")) {
                        return new TierInfo(MarketPulseDTO.TIER_L3, "L3 海外宏观快讯", 0.85);
                    }
                    return new TierInfo(MarketPulseDTO.TIER_L1, "L1 硬核·真金白银", 1.55);
                }
            }
            // 带明确金额规模（亿元 / 万亿元）的财政、订单、回购、增持也归入 L1 硬核级
            if ((text.contains("亿元") || text.contains("万亿"))
                    && (text.contains("投资") || text.contains("订单") || text.contains("签约")
                    || text.contains("融资") || text.contains("规模") || text.contains("资金"))) {
                // 排除单纯播报两市总成交额的日常盘面快讯
                if (!text.contains("收评") && !text.contains("午评") && !text.contains("两市成交")) {
                    return new TierInfo(MarketPulseDTO.TIER_L1, "L1 硬核·真金白银", 1.55);
                }
            }
            for (String w : TIER_L2_WORDS) {
                if (text.contains(w)) {
                    return new TierInfo(MarketPulseDTO.TIER_L2, "L2 规划·政策数据", 1.15);
                }
            }
        }
        if (tags != null && tags.contains("宏观")) {
            return new TierInfo(MarketPulseDTO.TIER_L2, "L2 规划·宏观动态", 1.15);
        }
        return new TierInfo(MarketPulseDTO.TIER_L3, "L3 快讯·市场观点", 0.85);
    }

    private record TitleAndBody(String title, String content) {
    }

    static TitleAndBody extractTitleAndContent(String rawTitle, String rawContent) {
        String cleanTitle = cleanHtmlText(rawTitle);
        String cleanBody = cleanHtmlText(rawContent);
        if (cleanBody.isEmpty()) {
            cleanBody = cleanTitle;
        }
        String sourceForBracket = !cleanTitle.isEmpty() && cleanTitle.startsWith("【") ? cleanTitle : cleanBody;
        Matcher m = BRACKET_TITLE.matcher(sourceForBracket);
        if (m.matches()) {
            String bracketHead = m.group(1).trim();
            String rest = m.group(2).trim();
            String fullContent = rest.isEmpty() ? bracketHead : ("【" + bracketHead + "】\n" + rest);
            if (!cleanBody.isEmpty() && cleanBody.length() > fullContent.length()) {
                fullContent = cleanBody;
            }
            return new TitleAndBody(bracketHead, fullContent);
        }
        if (!cleanTitle.isEmpty() && !cleanTitle.equals(cleanBody)) {
            return new TitleAndBody(truncateText(cleanTitle, 72), cleanBody);
        }
        String text = !cleanBody.isEmpty() ? cleanBody : cleanTitle;
        int cut = firstSentenceEnd(text);
        String derivedTitle = cut > 6 && cut <= 68 ? text.substring(0, cut).trim() : truncateText(text, 56);
        return new TitleAndBody(derivedTitle, text);
    }

    private static int firstSentenceEnd(String text) {
        for (int i = 0; i < Math.min(text.length(), 72); i++) {
            char c = text.charAt(i);
            if (c == '。' || c == '！' || c == '？' || c == '；' || c == '\n') {
                return i;
            }
        }
        return -1;
    }

    static String cleanHtmlText(String html) {
        if (html == null || html.isBlank()) return "";
        String s = html
                .replaceAll("(?i)<br\\s*/?>", "\n")
                .replaceAll("(?i)</p>", "\n");
        s = HTML_TAG.matcher(s).replaceAll("");
        s = s.replace("&nbsp;", " ")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&amp;", "&");
        s = HTML_TAG.matcher(s).replaceAll("");
        s = MULTI_SPACE.matcher(s).replaceAll(" ");
        s = MULTI_NEWLINE.matcher(s).replaceAll("\n\n");
        return s.strip();
    }

    private static boolean isNearDuplicate(List<String> acceptedKeys, String candidateKey) {
        for (String existing : acceptedKeys) {
            if (existing.equals(candidateKey)
                    || NewsDigestService.similarity(existing, candidateKey) >= NewsDigestService.NEAR_DUPLICATE) {
                return true;
            }
        }
        return false;
    }

    private record PolarityResult(String polarity, String label, int rawScore, String impactHint) {
    }

    static PolarityResult detectPolarity(String text, boolean goldContext) {
        if (text == null || text.isBlank()) {
            return new PolarityResult("NEUTRAL", "中性", 0, "客观资讯播报，待观察后续发酵");
        }
        int pos = 0;
        int neg = 0;
        List<String> posHits = new ArrayList<>();
        List<String> negHits = new ArrayList<>();

        if (goldContext) {
            for (String w : GOLD_BULLISH_WORDS) {
                if (containsUnnegated(text, w)) {
                    pos += 2;
                    posHits.add(w);
                }
            }
            for (String w : GOLD_BEARISH_WORDS) {
                if (containsUnnegated(text, w)) {
                    neg += 2;
                    negHits.add(w);
                }
            }
        }

        for (String w : POSITIVE_WORDS) {
            if (containsUnnegated(text, w)) {
                pos++;
                if (posHits.size() < 3) posHits.add(w);
            }
        }
        for (String w : NEGATIVE_WORDS) {
            if (containsUnnegated(text, w)) {
                neg++;
                if (negHits.size() < 3) negHits.add(w);
            }
        }

        int net = pos - neg;
        if (net >= 1 && pos > neg) {
            String hint = "偏暖催化（涉及：" + String.join("、", posHits) + "）";
            return new PolarityResult(MarketPulseDTO.SIGNAL_BULLISH, "偏利好", net, hint);
        }
        if (net <= -1 && neg > pos) {
            String hint = "偏空扰动（涉及：" + String.join("、", negHits) + "）";
            return new PolarityResult(MarketPulseDTO.SIGNAL_BEARISH, "偏利空", net, hint);
        }
        return new PolarityResult("NEUTRAL", "中性", 0, "多空信息均衡或属常态数据披露");
    }

    private static boolean containsUnnegated(String text, String keyword) {
        int idx = text.indexOf(keyword);
        if (idx < 0) return false;
        String prefix = text.substring(Math.max(0, idx - 3), idx);
        for (String neg : NEGATION_PREFIXES) {
            if (prefix.endsWith(neg)) return false;
        }
        return true;
    }

    private static boolean isImportantNews(String text, List<String> tags) {
        for (String tag : tags) {
            if ("焦点".equals(tag) || "宏观".equals(tag)) return true;
        }
        for (String w : IMPORTANT_WORDS) {
            if (text.contains(w)) return true;
        }
        return false;
    }

    // ==================================================================
    // 单只 ETF 综合评估：消息面倾向 + 量价真伪校验 + IOPV 溢价灯 + 估值四象限
    // ==================================================================

    private static EtfPulseCard evaluateOneEtf(
            LocalDateTime now,
            boolean preOpenSession,
            EtfSpec spec,
            boolean isCustom,
            RawQuote quote,
            EtfValuationContext valCtx,
            BigDecimal marketPct,
            List<PulseNewsItem> globalFeed,
            List<PulseNewsItem> extraSpecificNews,
            List<PulseNewsItem> preMappedNews
    ) {
        List<PulseNewsItem> matched = new ArrayList<>();
        Set<String> seenKeys = new LinkedHashSet<>();

        // 1. 优先采纳五源资讯雷达 + DeepSeek 语义精标已精确映射的逐标的新闻（零误贴）
        if (preMappedNews != null) {
            for (PulseNewsItem item : preMappedNews) {
                if (item == null || NewsRadarRuleEngine.isHardNoise(item.title(), item.content())) continue;
                if (!isEligibleForEtf(spec, item)) continue;
                String k = NewsDigestService.normalizeTitle(item.title());
                if (seenKeys.add(k)) {
                    matched.add(item);
                }
            }
        }

        // 2. 补充全局快讯流中的高置信匹配（强制国别主体隔离、场景排除、标题优先与非宽基屏蔽泛收评）
        for (PulseNewsItem item : globalFeed) {
            if (!isEligibleForEtf(spec, item)) continue;
            if (matchesKeywordsPrecisely(item, spec.keywords())) {
                PulseNewsItem contextual = spec.gold() ? reevaluateForGold(item) : item;
                String k = NewsDigestService.normalizeTitle(contextual.title());
                if (seenKeys.add(k)) {
                    matched.add(contextual);
                }
            }
        }
        for (PulseNewsItem item : extraSpecificNews) {
            if (!isEligibleForEtf(spec, item)) continue;
            if (matchesKeywordsPrecisely(item, spec.keywords()) || matchesNameLoosely(item, spec.name())) {
                String k = NewsDigestService.normalizeTitle(item.title());
                if (seenKeys.add(k)) {
                    matched.add(item);
                }
            }
        }

        // 仅宽基 ETF 允许用国家级 L1 宏观政策（排除日常收评/午评/科普）兜底；行业/红利/海外无专属新闻时留空，杜绝凑数误导
        boolean usedMacroFallback = false;
        if (matched.isEmpty() && CAT_BROAD.equals(spec.category())) {
            for (PulseNewsItem item : globalFeed) {
                if (MarketPulseDTO.TIER_L1.equals(item.tier())
                        && !isBroadMarketRecapNoise(item.title())
                        && !NewsRadarRuleEngine.isForeignDomesticContext(item.title(), item.content())
                        && matchesKeywordsPrecisely(item, MACRO_ANCHOR_WORDS)) {
                    matched.add(item);
                    usedMacroFallback = true;
                    if (matched.size() >= 2) break;
                }
            }
        }

        // L1 硬核消息优先，再按重要度与时间倒序
        matched.sort(Comparator.comparingInt((PulseNewsItem n) -> tierOrder(n.tier()))
                .thenComparing(Comparator.comparing(PulseNewsItem::important).reversed())
                .thenComparing(PulseNewsItem::publishedAt, Comparator.reverseOrder()));
        List<PulseNewsItem> topNews = matched.size() <= 4 ? List.copyOf(matched) : List.copyOf(matched.subList(0, 4));

        // 按消息硬核等级加权计算消息面得分
        double newsScore = 0.0;
        int bullishNews = 0;
        int bearishNews = 0;
        int l1BullishCount = 0;

        for (PulseNewsItem n : topNews) {
            double tierMul = switch (n.tier()) {
                case MarketPulseDTO.TIER_L1 -> 1.5;
                case MarketPulseDTO.TIER_L2 -> 1.15;
                default -> 0.85;
            };
            double weight = (n.important() ? 16.0 : 11.0) * tierMul;
            if (usedMacroFallback) weight *= 0.5;
            if (isFreshWithinHours(now, n.publishedAt(), 18)) {
                weight *= 1.12;
            }
            if (MarketPulseDTO.SIGNAL_BULLISH.equals(n.polarity())) {
                newsScore += weight;
                bullishNews++;
                if (MarketPulseDTO.TIER_L1.equals(n.tier())) l1BullishCount++;
            } else if (MarketPulseDTO.SIGNAL_BEARISH.equals(n.polarity())) {
                newsScore -= weight;
                bearishNews++;
            }
        }

        // 量价真伪成色校验（盘前时段行情为上一交易日收盘，不误标为当日盘面量价）
        PriceVolumeVerifyView tapeVerify = preOpenSession
                ? new PriceVolumeVerifyView("UNAVAILABLE", "盘前·待开盘确认", null, null,
                        "当前处于开盘前窗口，行情展示上一交易日收盘价，量价成色待 09:30 开盘后验证")
                : evaluateTapeVerify(quote, newsScore);

        // 实时 IOPV 溢价率风控熔断灯
        PremiumRiskView premiumRisk = evaluatePremiumRisk(quote, spec.qdii());

        BigDecimal pct = quote == null ? null : quote.pctChange();
        double priceScore = 0.0;
        if (!preOpenSession && pct != null) {
            double p = pct.doubleValue();
            priceScore = Math.max(-28.0, Math.min(28.0, p * 14.0));
        }
        if (!preOpenSession) {
            if ("CONFIRMED_STRONG".equals(tapeVerify.verifyCode())) {
                priceScore += 8.0;
            } else if ("FADE_WARNING".equals(tapeVerify.verifyCode())) {
                priceScore -= 12.0;
            }
        }

        int totalScore = (int) Math.round(Math.max(-100.0, Math.min(100.0, newsScore + priceScore)));

        String signal;
        String headline;
        String rationale;

        double pctVal = pct == null ? 0.0 : pct.doubleValue();
        // 盘前不拿上一交易日涨跌或昨日冲高回落去否决昨夜今晨新出的利好/利空消息
        boolean conflictPositiveNewsDropPrice = !preOpenSession && newsScore >= 12.0 && pct != null && pctVal <= -1.6;
        boolean conflictNegativeNewsStrongPrice = !preOpenSession && newsScore <= -12.0 && pct != null && pctVal >= 1.6;
        boolean intradayFadeTrap = !preOpenSession && "FADE_WARNING".equals(tapeVerify.verifyCode()) && l1BullishCount == 0;

        if (usedMacroFallback && (preOpenSession || Math.abs(pctVal) < 1.5)) {
            signal = MarketPulseDTO.SIGNAL_WAIT;
            headline = "行业专属催化平淡，随大盘缩量/震荡整理";
            rationale = buildFallbackRationale(spec, pct, marketPct, topNews);
        } else if (conflictPositiveNewsDropPrice) {
            signal = MarketPulseDTO.SIGNAL_WAIT;
            headline = "消息面偏暖但盘面走弱，等待企稳确认";
            rationale = String.format("近期虽有 %d 条偏暖消息催化，但 %s 当日盘面下跌 %s%%，市场承接偏弱或存在兑现分歧，宜震荡等待企稳。",
                    bullishNews, spec.name(), scale2(pct));
        } else if (intradayFadeTrap) {
            signal = MarketPulseDTO.SIGNAL_WAIT;
            headline = "冲高回落留上影，警惕题材一日游兑现";
            rationale = String.format("消息面虽有短线吹风，但 %s 日内冲高后明显回吐（%s），缺乏硬核资金封盘确认，暂按震荡等待防追高。",
                    spec.name(), tapeVerify.detail());
        } else if (conflictNegativeNewsStrongPrice) {
            signal = MarketPulseDTO.SIGNAL_WAIT;
            headline = "消息面存在扰动但盘面抗跌，多空分歧观察";
            rationale = String.format("资讯端有 %d 条偏空扰动，但 %s 当日逆势上涨 %s%%，显示资金存在承接分歧，暂按震荡等待观察持续性。",
                    bearishNews, spec.name(), scale2(pct));
        } else if (totalScore >= 20 && (bullishNews > 0 || (!preOpenSession && pctVal >= 1.3))) {
            signal = MarketPulseDTO.SIGNAL_BULLISH;
            headline = l1BullishCount > 0
                    ? "L1 硬核利好催化，情绪与预期偏积极"
                    : (bullishNews > 0 ? "政策/产业正向消息催化，短线情绪偏暖" : "盘面资金表现活跃，情绪偏暖支撑");
            rationale = buildSignalRationale(spec, signal, bullishNews, bearishNews, preOpenSession ? null : pct, topNews);
        } else if (totalScore <= -20 && (bearishNews > 0 || (!preOpenSession && pctVal <= -1.3))) {
            signal = MarketPulseDTO.SIGNAL_BEARISH;
            headline = bearishNews > 0
                    ? "负面消息或压制因素发酵，短线情绪承压"
                    : "消息面缺乏新催化且盘面走弱承压";
            rationale = buildSignalRationale(spec, signal, bullishNews, bearishNews, preOpenSession ? null : pct, topNews);
        } else {
            signal = MarketPulseDTO.SIGNAL_WAIT;
            headline = (bullishNews > 0 && bearishNews > 0)
                    ? "多空消息交织博弈，方向待进一步明朗"
                    : "暂无单边强催化，维持区间震荡等待";
            rationale = buildSignalRationale(spec, signal, bullishNews, bearishNews, preOpenSession ? null : pct, topNews);
        }

        // 高溢价风控提示自动前置写入理由
        if (premiumRisk != null && "DANGER".equals(premiumRisk.level())) {
            rationale = "【高溢价风控：" + premiumRisk.label() + "，切勿场内高溢价追买】" + rationale;
            if (MarketPulseDTO.SIGNAL_BULLISH.equals(signal)) {
                headline = headline + "（注意场内高溢价风险）";
            }
        } else if (spec.qdii() && (premiumRisk == null || premiumRisk.premiumRatePct() == null)) {
            rationale = rationale + "（跨境 QDII 需额外留意场内溢价率与海外隔夜休市时差）";
        }

        // 「消息面 × 估值分位」四象限共振评估
        ValuationQuadrantView quadrant = evaluateQuadrant(signal, valCtx, spec.gold());

        // 结构化因子标签（替代旧版截断新闻标题的伪 hashtag，彻底消除与下方新闻列表重复）
        List<String> catalysts = buildFactorCatalysts(signal, bullishNews, bearishNews, l1BullishCount,
                topNews, quadrant, premiumRisk, tapeVerify, preOpenSession);

        return new EtfPulseCard(
                spec.code(),
                spec.symbol(),
                spec.name(),
                quote != null && quote.name() != null && !quote.name().isBlank() ? quote.name() : spec.name(),
                spec.category(),
                spec.categoryLabel(),
                spec.assetGroup(),
                isCustom,
                spec.qdii(),
                quote == null ? null : scale3IfEtf(quote.price()),
                quote == null ? null : scale3IfEtf(quote.changeAmount()),
                quote == null ? null : scale2(quote.pctChange()),
                quote == null ? null : toYi(quote.amountYuan(), 2),
                quote == null ? null : toYi(quote.marketCapYuan(), 2),
                signal,
                signalLabelOf(signal),
                totalScore,
                headline,
                rationale,
                List.copyOf(catalysts),
                quadrant,
                premiumRisk,
                tapeVerify,
                null,
                topNews
        );
    }

    /**
     * 功能 1：「消息面 × 估值/价格位置」四象限共振矩阵。
     * 严格区分 PE 历史分位（真估值口径）与近 1 年价格分位（无 PE 时的价格位置参考），不擅自修改既有阈值。
     */
    public static ValuationQuadrantView evaluateQuadrant(
            String signal, EtfValuationContext ctx, boolean isGold) {
        BigDecimal pe = ctx == null ? null : scale2(ctx.peTtm());
        BigDecimal pePct = ctx == null ? null : scale2(ctx.pePercentile());
        BigDecimal pricePct = ctx == null ? null : scale2(ctx.pricePercentile1Y());
        String source = ctx == null ? null : ctx.valuationSource();

        // 主判据：有 PE 分位用 PE 分位；无 PE（如黄金或估值待补 ETF）仅作近 1 年价格位置参考，绝不冒充 PE 低估区
        BigDecimal anchorPct = pePct != null ? pePct : pricePct;
        boolean usingPriceFallback = pePct == null && pricePct != null;

        if (anchorPct == null) {
            return new ValuationQuadrantView(
                    "UNAVAILABLE", "估值待同步", "UNKNOWN",
                    pe, null, source, null,
                    "本地估值/长日线同步后自动解锁四象限共振定位",
                    MarketPulseDTO.METRIC_BASIS_NONE, "UNKNOWN"
            );
        }

        double p = anchorPct.doubleValue();
        double lowCut = usingPriceFallback || isGold ? 30.0 : 35.0;
        double highCut = usingPriceFallback || isGold ? 80.0 : 75.0;
        String metricBasis = usingPriceFallback ? MarketPulseDTO.METRIC_BASIS_PRICE_1Y : MarketPulseDTO.METRIC_BASIS_PE;
        String metricDesc = usingPriceFallback
                ? ("近1年价格分位 " + anchorPct.toPlainString() + "%")
                : ("PE历史分位 " + anchorPct.toPlainString() + "%");

        // 同步计算价格位置区间（用于辅助展示；无 PE 时 valuationZone 明确为 UNKNOWN）
        String priceZone = pricePct == null ? "UNKNOWN"
                : (pricePct.doubleValue() <= 30.0 ? "LOW"
                : (pricePct.doubleValue() >= 80.0 ? "HIGH" : "MID"));

        if (p <= lowCut) {
            if (usingPriceFallback) {
                if (MarketPulseDTO.SIGNAL_BULLISH.equals(signal)) {
                    return new ValuationQuadrantView(
                            "LOW_BULLISH", "价格低位·消息共振", "UNKNOWN",
                            pe, null, source, pricePct,
                            metricDesc + " 处于近1年价格低位（暂无PE估值），叠加正向消息催化；价格下跌不等同于估值便宜，请结合基本面核验",
                            metricBasis, "LOW"
                    );
                }
                return new ValuationQuadrantView(
                        "LOW_ACCUMULATE", "价格低位·缺PE估值", "UNKNOWN",
                        pe, null, source, pricePct,
                        metricDesc + " 处于近1年价格低位（暂无PE估值），请区分价格回撤与真实低估，避免误判估值便宜",
                        metricBasis, "LOW"
                );
            }
            if (MarketPulseDTO.SIGNAL_BULLISH.equals(signal)) {
                return new ValuationQuadrantView(
                        "LOW_BULLISH", "底部共振·重点关注", "LOW",
                        pe, pePct, source, pricePct,
                        metricDesc + " 处于低估区，叠加正向消息催化，性价比与时机共振较好",
                        metricBasis, priceZone
                );
            }
            return new ValuationQuadrantView(
                    "LOW_ACCUMULATE", "左侧磨底·底仓钝化观察", "LOW",
                    pe, pePct, source, pricePct,
                    metricDesc + " 已处历史低位区，短期消息平淡或偏空无需恐慌，长期底仓型品种可按纪律观察积累",
                    metricBasis, priceZone
            );
        }

        if (p >= highCut) {
            if (usingPriceFallback) {
                if (MarketPulseDTO.SIGNAL_BULLISH.equals(signal)) {
                    return new ValuationQuadrantView(
                            "HIGH_HARVEST", "价格高位·谨防兑现", "UNKNOWN",
                            pe, null, source, pricePct,
                            metricDesc + " 已处近1年价格偏高区间（暂无PE估值），利好刷屏期切忌盲目追高",
                            metricBasis, "HIGH"
                    );
                }
                return new ValuationQuadrantView(
                        "HIGH_DEFEND", "价格高位·严格防守", "UNKNOWN",
                        pe, null, source, pricePct,
                        metricDesc + " 处于近1年价格高位（暂无PE估值）且消息面转弱/平淡，回撤风险大于赔率，建议严控追高",
                        metricBasis, "HIGH"
                );
            }
            if (MarketPulseDTO.SIGNAL_BULLISH.equals(signal)) {
                return new ValuationQuadrantView(
                        "HIGH_HARVEST", "高位利好·谨防波段兑现", "HIGH",
                        pe, pePct, source, pricePct,
                        metricDesc + " 已处偏高区间，利好刷屏期切忌盲目追高，波段仓位宜留意冲高分批兑现节奏",
                        metricBasis, priceZone
                );
            }
            return new ValuationQuadrantView(
                    "HIGH_DEFEND", "高位承压·严格防守", "HIGH",
                    pe, pePct, source, pricePct,
                    metricDesc + " 估值偏高且消息面转弱/平淡，回撤风险大于赔率，建议严控追高",
                    metricBasis, priceZone
            );
        }

        if (usingPriceFallback) {
            String midHint = switch (signal == null ? "" : signal) {
                case MarketPulseDTO.SIGNAL_BULLISH -> metricDesc + " 位于近1年价格中枢（暂无PE估值），有正向消息催化支撑，可顺势观察";
                case MarketPulseDTO.SIGNAL_BEARISH -> metricDesc + " 位于近1年价格中枢（暂无PE估值）但短线受偏空消息压制，宜耐心观察";
                default -> metricDesc + " 位于近1年价格中位（暂无PE估值）且消息面均衡，多看少动";
            };
            return new ValuationQuadrantView(
                    "MID_OBSERVE", "价格中位·缺PE估值", "UNKNOWN",
                    pe, null, source, pricePct, midHint,
                    metricBasis, "MID"
            );
        }

        String midHint = switch (signal == null ? "" : signal) {
            case MarketPulseDTO.SIGNAL_BULLISH -> metricDesc + " 位于合理中枢，有正向消息催化支撑，可顺势持有观察";
            case MarketPulseDTO.SIGNAL_BEARISH -> metricDesc + " 位于中枢区间但短线受偏空消息压制，宜耐心等待回调到位";
            default -> metricDesc + " 位于历史中位且消息面均衡，多看少动等待赔率拉开";
        };
        return new ValuationQuadrantView(
                "MID_OBSERVE", "估值中位·顺势观察", "MID",
                pe, pePct, source, pricePct, midHint,
                metricBasis, priceZone
        );
    }

    /**
     * 功能 2：ETF 实时 IOPV 折溢价率三级风控灯（实测腾讯 [78]=IOPV, [77]=折溢价率%）。
     */
    public static PremiumRiskView evaluatePremiumRisk(RawQuote quote, boolean qdii) {
        if (quote == null) return null;
        BigDecimal iopv = quote.iopv();
        BigDecimal rate = quote.premiumRatePct();
        if (rate == null && quote.price() != null && iopv != null && iopv.signum() > 0) {
            rate = quote.price().subtract(iopv)
                    .multiply(HUNDRED)
                    .divide(iopv, 2, RoundingMode.HALF_UP);
        }
        if (rate == null) {
            if (!qdii) return null;
            return new PremiumRiskView(
                    iopv, null, "UNKNOWN", "溢价率待核对",
                    "跨境 QDII 下单前请核对实时 IOPV，避免高溢价损耗"
            );
        }
        BigDecimal roundedRate = scale2(rate);
        BigDecimal roundedIopv = iopv == null ? null : iopv.setScale(4, RoundingMode.HALF_UP);
        double r = roundedRate.doubleValue();
        String rateStr = (r > 0 ? "+" : "") + roundedRate.toPlainString() + "%";

        if (r >= 5.0) {
            return new PremiumRiskView(
                    roundedIopv, roundedRate, "DANGER",
                    "场内溢价 " + rateStr + " · 高溢价红灯",
                    "当前成交价大幅高于参考净值，场内追买面临极高溢价回吐风险，优先考虑场外联接或暂停场内追高"
            );
        }
        if (r >= 2.5) {
            return new PremiumRiskView(
                    roundedIopv, roundedRate, "WARN",
                    "场内溢价 " + rateStr + " · 溢价偏高",
                    "场内存在一定壳溢价成本，不宜激进追价，可对比场外申购或等溢价回落"
            );
        }
        if (r <= -1.2) {
            return new PremiumRiskView(
                    roundedIopv, roundedRate, "DISCOUNT",
                    "场内折价 " + rateStr,
                    "当前场内价格略低于参考净值，无溢价损耗"
            );
        }
        // 境内普通 ETF 折溢价极小（±0.5% 内）时仅对跨境/商品或显著偏离做精简展示
        return new PremiumRiskView(
                roundedIopv, roundedRate, "NORMAL",
                "折溢价 " + rateStr + " · 正常",
                "场内成交价贴近参考净值，无显著溢价损耗"
        );
    }

    /**
     * 功能 3：当日量价成色校验（量比 + 日内高低点涨幅留存度，识别放量真认 vs 一日游冲高回落）。
     */
    public static PriceVolumeVerifyView evaluateTapeVerify(RawQuote q, double newsScore) {
        if (q == null || q.price() == null) {
            return new PriceVolumeVerifyView("UNAVAILABLE", "量价待开盘确认", null, null, "暂无当日实时分时高低点数据");
        }
        BigDecimal vr = q.volumeRatio() == null ? null : scale2(q.volumeRatio());
        double vrVal = vr == null ? 1.0 : vr.doubleValue();
        double pct = q.pctChange() == null ? 0.0 : q.pctChange().doubleValue();

        // 计算日内振幅留存度：(price - low) / (high - low) * 100，以及相对昨收的最大冲高幅度
        BigDecimal retainPct = null;
        double maxSurgePct = pct;
        if (q.highPrice() != null && q.lowPrice() != null && q.highPrice().compareTo(q.lowPrice()) > 0) {
            BigDecimal range = q.highPrice().subtract(q.lowPrice());
            retainPct = q.price().subtract(q.lowPrice())
                    .multiply(HUNDRED)
                    .divide(range, 0, RoundingMode.HALF_UP);
            if (q.prevClose() != null && q.prevClose().signum() > 0) {
                maxSurgePct = q.highPrice().subtract(q.prevClose())
                        .multiply(HUNDRED)
                        .divide(q.prevClose(), 2, RoundingMode.HALF_UP)
                        .doubleValue();
            }
        }

        // 1. 冲高回落一日游警示：日内曾冲高 >= 1.2%，但收盘回吐至振幅下半区（留存度 <= 35%）且较最高点回落 >= 1.0%
        if (retainPct != null && maxSurgePct >= 1.2 && (maxSurgePct - pct) >= 1.0 && retainPct.doubleValue() <= 35.0) {
            String vrNote = vr != null ? ("量比 " + vr.toPlainString() + "，") : "";
            return new PriceVolumeVerifyView(
                    "FADE_WARNING",
                    "冲高回落·防一日游兑现",
                    vr, retainPct,
                    String.format("%s日内最高曾冲至 +%s%% 后回落至 %s%%，上影线抛压较重",
                            vrNote, scale2(BigDecimal.valueOf(maxSurgePct)), scale2(BigDecimal.valueOf(pct)))
            );
        }

        // 2. 放量收强·资金真认：上涨 >= 0.8%，量比 >= 1.25（或无量比时涨幅 >= 1.5% 且留存度 >= 75%）
        boolean highRetain = retainPct == null || retainPct.doubleValue() >= 68.0;
        if (pct >= 0.8 && highRetain && (vrVal >= 1.22 || (vr == null && pct >= 1.6))) {
            String vrText = vr != null ? ("量比 " + vr.toPlainString() + " 温和放量，") : "";
            return new PriceVolumeVerifyView(
                    "CONFIRMED_STRONG",
                    "放量收强·资金真认",
                    vr, retainPct,
                    vrText + "日内涨幅留存良好，买盘承接扎实"
            );
        }

        // 3. 放量宣泄下跌
        if (pct <= -1.2 && vrVal >= 1.25) {
            return new PriceVolumeVerifyView(
                    "PANIC_SELLING",
                    "放量走弱·抛压宣泄",
                    vr, retainPct,
                    "量比 " + (vr == null ? "--" : vr.toPlainString()) + " 放量回调，短线资金分歧较大"
            );
        }

        // 4. 缩量抗跌 / 缩量磨底
        if (vr != null && vrVal <= 0.82 && Math.abs(pct) <= 1.0) {
            return new PriceVolumeVerifyView(
                    "LOW_VOLUME_HOLD",
                    "缩量窄幅·抛压趋缓",
                    vr, retainPct,
                    "量比 " + vr.toPlainString() + " 处于缩量状态，多空观望等待新催化"
            );
        }

        String vrText = vr == null ? "量能平稳" : ("量比 " + vr.toPlainString());
        return new PriceVolumeVerifyView(
                "NORMAL_TAPE",
                "量价常态",
                vr, retainPct,
                vrText + (newsScore > 10 ? "，盘面温和反应消息面" : "，走势与市场常态一致")
        );
    }

    private static int tierOrder(String tier) {
        if (MarketPulseDTO.TIER_L1.equals(tier)) return 0;
        if (MarketPulseDTO.TIER_L2.equals(tier)) return 1;
        return 2;
    }

    private static PulseNewsItem reevaluateForGold(PulseNewsItem item) {
        PolarityResult pol = detectPolarity(item.title() + " " + item.content(), true);
        return new PulseNewsItem(
                item.id(), item.title(), item.content(), item.publishedAt(), item.source(),
                item.url(), item.tags(), pol.polarity(), pol.label(),
                item.tier(), item.tierLabel(), item.important(), pol.impactHint()
        );
    }

    private static String buildFallbackRationale(
            EtfSpec spec, BigDecimal pct, BigDecimal marketPct, List<PulseNewsItem> topNews) {
        StringBuilder sb = new StringBuilder();
        sb.append("今日暂未抓取到针对「").append(spec.name()).append("」的突发独立重磅消息");
        if (pct != null) {
            sb.append("，盘面涨跌幅 ").append(signedPctText(pct));
        }
        if (marketPct != null) {
            sb.append("（同期上证 ").append(signedPctText(marketPct)).append("）");
        }
        if (!topNews.isEmpty()) {
            sb.append("；当前主要受大盘宏观主线（如「").append(truncateText(topNews.get(0).title(), 26)).append("」）牵引，建议震荡等待行业新催化。");
        } else {
            sb.append("；缺乏明确消息面驱动前以震荡等待看待。");
        }
        return sb.toString();
    }

    private static String buildSignalRationale(
            EtfSpec spec, String signal, int bullishNews, int bearishNews,
            BigDecimal pct, List<PulseNewsItem> topNews) {
        StringBuilder sb = new StringBuilder();
        if (!topNews.isEmpty()) {
            PulseNewsItem lead = topNews.get(0);
            sb.append("关联消息 ").append(topNews.size()).append(" 条（偏多 ")
                    .append(bullishNews).append(" / 偏空 ").append(bearishNews)
                    .append("，最高等级 ").append(lead.tierLabel()).append("），代表事件：「")
                    .append(truncateText(lead.title(), 34)).append("」。");
        } else {
            sb.append("近期细分板块公开快讯较少。");
        }
        if (pct != null) {
            sb.append("盘面现价涨跌 ").append(signedPctText(pct)).append("，");
        }
        switch (signal) {
            case MarketPulseDTO.SIGNAL_BULLISH -> sb.append("消息面催化与市场反馈形成正向共振，短线消息面倾向偏利好。");
            case MarketPulseDTO.SIGNAL_BEARISH -> sb.append("负面扰动或资金避险情绪占优，短线消息面倾向偏利空，注意波动风险。");
            default -> sb.append("多空催化力量相对均衡或尚待量能确认，当前倾向震荡等待。");
        }
        return sb.toString();
    }

    private static EtfPulseCard mergeAiOpinion(
            EtfPulseCard ruleCard, AiEtfOpinion aiOp, EtfValuationContext valCtx) {
        if (aiOp == null) return ruleCard;
        String normSignal = normalizeSignal(aiOp.signal());
        if (normSignal == null) return ruleCard;
        if (!isValidAiText(aiOp.headline(), 60) || !isValidAiText(aiOp.rationale(), 260)) {
            return ruleCard;
        }
        List<String> catalysts = ruleCard.catalysts();
        if (aiOp.catalysts() != null && !aiOp.catalysts().isEmpty()) {
            List<String> cleaned = aiOp.catalysts().stream()
                    .filter(c -> isValidAiText(c, 24))
                    .map(String::trim)
                    .limit(3)
                    .toList();
            if (!cleaned.isEmpty()) catalysts = cleaned;
        }
        String headline = aiOp.headline().trim();
        String rationale = aiOp.rationale().trim();
        PremiumRiskView pr = ruleCard.premiumRisk();
        if (pr != null && "DANGER".equals(pr.level())) {
            if (!rationale.contains("高溢价")) {
                rationale = "【高溢价风控：" + pr.label() + "，切勿场内高溢价追买】" + rationale;
            }
            if (MarketPulseDTO.SIGNAL_BULLISH.equals(normSignal) && !headline.contains("溢价")) {
                headline = headline + "（注意场内高溢价风险）";
            }
        } else if (ruleCard.qdii() && !rationale.contains("溢价")) {
            rationale = rationale + "（跨境 QDII 需留意场内溢价与海外时差）";
        }
        boolean isGold = "gold".equals(ruleCard.assetGroup());
        ValuationQuadrantView updatedQuadrant = evaluateQuadrant(normSignal, valCtx, isGold);

        return new EtfPulseCard(
                ruleCard.code(), ruleCard.symbol(), ruleCard.name(), ruleCard.fullName(),
                ruleCard.category(), ruleCard.categoryLabel(), ruleCard.assetGroup(),
                ruleCard.custom(), ruleCard.qdii(),
                ruleCard.price(), ruleCard.changeAmount(), ruleCard.pctChange(),
                ruleCard.amountYi(), ruleCard.scaleYi(),
                normSignal, signalLabelOf(normSignal), ruleCard.sentimentScore(),
                headline, rationale, catalysts,
                updatedQuadrant, ruleCard.premiumRisk(), ruleCard.tapeVerify(), ruleCard.trackRecord(),
                ruleCard.news()
        );
    }

    static String normalizeSignal(String raw) {
        if (raw == null) return null;
        return switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case "BULLISH", "利好" -> MarketPulseDTO.SIGNAL_BULLISH;
            case "BEARISH", "利空" -> MarketPulseDTO.SIGNAL_BEARISH;
            case "WAIT", "NEUTRAL", "震荡等待", "震荡" -> MarketPulseDTO.SIGNAL_WAIT;
            default -> null;
        };
    }

    static boolean isValidAiText(String text, int maxLen) {
        if (text == null || text.isBlank()) return false;
        String trimmed = text.trim();
        if (trimmed.length() < 4 || trimmed.length() > maxLen) return false;
        for (String banned : BANNED_ADVICE_WORDS) {
            if (trimmed.contains(banned)) return false;
        }
        return true;
    }

    public static String signalLabelOf(String signal) {
        return switch (signal == null ? "" : signal) {
            case MarketPulseDTO.SIGNAL_BULLISH -> "利好";
            case MarketPulseDTO.SIGNAL_BEARISH -> "利空";
            default -> "震荡等待";
        };
    }

    // ==================================================================
    // 大盘辅助组装
    // ==================================================================

    private record MarketStatusInfo(String status, String label) {
    }

    private static LocalDate resolveMarketDate(LocalDateTime now, Map<String, RawQuote> quotes) {
        RawQuote sh = quotes.get("sh000001");
        if (sh != null && sh.quoteTime() != null) {
            return sh.quoteTime().toLocalDate();
        }
        RawQuote sz = quotes.get("sz399001");
        if (sz != null && sz.quoteTime() != null) {
            return sz.quoteTime().toLocalDate();
        }
        return now.toLocalDate();
    }

    private static MarketStatusInfo resolveMarketStatus(LocalDateTime now, LocalDate marketDate) {
        if (!ChinaTradingCalendar.isTradingDay(now.toLocalDate())) {
            return new MarketStatusInfo("CLOSED", "已收盘");
        }
        LocalTime t = now.toLocalTime();
        if (t.isBefore(LocalTime.of(9, 15))) {
            return new MarketStatusInfo("PRE_OPEN", "盘前待开盘");
        }
        if (t.isBefore(LocalTime.of(9, 30))) {
            return new MarketStatusInfo("CALL_AUCTION", "集合竞价");
        }
        if (!marketDate.equals(now.toLocalDate())) {
            return new MarketStatusInfo("CLOSED", "已收盘");
        }
        if (!t.isAfter(LocalTime.of(11, 30))) {
            return new MarketStatusInfo("TRADING", "交易中");
        }
        if (t.isBefore(LocalTime.of(13, 0))) {
            return new MarketStatusInfo("LUNCH_BREAK", "午间休市");
        }
        if (t.isBefore(LocalTime.of(15, 0))) {
            return new MarketStatusInfo("TRADING", "交易中");
        }
        return new MarketStatusInfo("CLOSED", "已收盘");
    }

    private static BreadthView buildBreadth(RawBreadthFlow bf) {
        if (bf == null || (bf.upCount() <= 0 && bf.downCount() <= 0)) {
            return new BreadthView(null, null, null, null, null,
                    bf == null || bf.note() == null ? "涨跌家数暂不可用" : bf.note());
        }
        int total = bf.upCount() + bf.downCount() + Math.max(0, bf.flatCount());
        if (total <= 0) {
            return new BreadthView(null, null, null, null, null, "涨跌家数为空");
        }
        BigDecimal upRatio = BigDecimal.valueOf(bf.upCount())
                .multiply(HUNDRED)
                .divide(BigDecimal.valueOf(total), 1, RoundingMode.HALF_UP);
        BigDecimal downRatio = BigDecimal.valueOf(bf.downCount())
                .multiply(HUNDRED)
                .divide(BigDecimal.valueOf(total), 1, RoundingMode.HALF_UP);
        return new BreadthView(bf.upCount(), bf.downCount(), bf.flatCount(), upRatio, downRatio, bf.note());
    }

    /**
     * A 股日内累计成交额经验 U 型分布节点（按每 30 分钟交易时长分桶：早盘首小时约占 39%、上半场约占 61%、尾盘放量）。
     * 用于替代线性均摊，消除早盘系统性误报“大幅放量”。
     */
    private static final int[] INTRADAY_VOL_MINUTES = {0, 30, 60, 90, 120, 150, 180, 210, 240};
    private static final double[] INTRADAY_VOL_CUM_RATIO = {0.00, 0.23, 0.39, 0.51, 0.61, 0.71, 0.79, 0.87, 1.00};

    private static TurnoverView buildTurnover(
            LocalDateTime now,
            LocalDate marketDate,
            String marketStatus,
            Map<String, RawQuote> quotes,
            RawTurnoverHistory history
    ) {
        RawQuote shQuote = quotes.get("sh000001");
        RawQuote szQuote = quotes.get("sz399001");
        RawQuote bjQuote = quotes.get("bj899050");

        BigDecimal shAmt = positiveOrNull(quoteAmount(shQuote));
        BigDecimal szAmt = positiveOrNull(quoteAmount(szQuote));
        BigDecimal bjAmt = positiveOrNull(quoteAmount(bjQuote));
        BigDecimal bjYi = toYi(bjAmt, 0);

        LocalDate shDate = shQuote != null && shQuote.quoteTime() != null ? shQuote.quoteTime().toLocalDate() : null;
        LocalDate szDate = szQuote != null && szQuote.quoteTime() != null ? szQuote.quoteTime().toLocalDate() : null;

        boolean tradingSession = ("TRADING".equals(marketStatus) || "LUNCH_BREAK".equals(marketStatus))
                && now != null
                && ChinaTradingCalendar.isTradingDay(now.toLocalDate());

        // 严格校验实时成交额完整性：沪深两市均须 >0，且两市日期一致；盘中时段两市日期均须为今日
        String invalidReason = null;
        if (shAmt == null || szAmt == null) {
            invalidReason = "沪深单市场实时成交额缺失或为0";
        } else if (shDate != null && szDate != null && !shDate.equals(szDate)) {
            invalidReason = "沪深两市行情日期不一致（上证 " + shDate + " / 深证 " + szDate + "）";
        } else if (tradingSession && ((shDate != null && !shDate.equals(now.toLocalDate()))
                || (szDate != null && !szDate.equals(now.toLocalDate())))) {
            invalidReason = "盘中行情日期未切换至今日";
        }

        if (invalidReason != null) {
            BigDecimal refYi = (history != null && history.latestShSzAmountYuan() != null
                    && history.latestShSzAmountYuan().signum() > 0)
                    ? toYi(history.latestShSzAmountYuan(), 0)
                    : null;
            String refDate = (history != null && history.latestDate() != null)
                    ? history.latestDate().toString()
                    : null;
            String note = refYi != null
                    ? (invalidReason + "，暂不计算放缩量、全天预估与量能温度（参考 "
                        + (refDate != null ? refDate + " " : "") + "历史收盘 " + refYi.toPlainString() + " 亿）")
                    : (invalidReason + "，暂不计算放缩量与量能温度");
            return new TurnoverView(
                    null, bjYi, null, null, "UNKNOWN",
                    "实时成交额待完整更新",
                    false, null, null, null, null, null,
                    true, refYi, refDate, note);
        }

        // 统一主口径为沪深两市（sh000001 + sz399001），与放缩量基准及 market_flow_daily 完全对齐；北证50独立列示
        BigDecimal currentShSzYuan = shAmt.add(szAmt);
        BigDecimal totalYi = toYi(currentShSzYuan, 0);

        // 搜狐日线在盘中尚不含当日，此时 history.latestDate < marketDate，昨日(T-1)全天成交额是 latest 而非 prev(T-2)
        BigDecimal prevDayFullYuan = null;
        if (history != null) {
            if (history.latestDate() != null && marketDate != null && history.latestDate().isBefore(marketDate)
                    && history.latestShSzAmountYuan() != null && history.latestShSzAmountYuan().signum() > 0) {
                prevDayFullYuan = history.latestShSzAmountYuan();
            } else {
                prevDayFullYuan = history.prevShSzAmountYuan();
            }
        }

        if (totalYi == null || prevDayFullYuan == null || prevDayFullYuan.signum() <= 0) {
            return new TurnoverView(totalYi, bjYi, null, null, "UNKNOWN", "上一日成交额对比待更新",
                    false, null, null, null, null, null);
        }

        boolean intraday = tradingSession && marketDate.equals(now.toLocalDate());
        BigDecimal comparePrevYuan = prevDayFullYuan;
        BigDecimal estimatedFullDayYi = null;
        if (intraday) {
            int elapsedMinutes = elapsedTradingMinutes(now.toLocalTime());
            if (elapsedMinutes < 10) {
                return new TurnoverView(totalYi, bjYi, toYi(prevDayFullYuan, 0), null, "UNKNOWN",
                        "早盘放缩量待 09:40 确认", true, null, null, null, null, null);
            }
            if (elapsedMinutes < 240) {
                double frac = intradayVolumeFraction(elapsedMinutes);
                BigDecimal fracDec = BigDecimal.valueOf(frac);
                comparePrevYuan = prevDayFullYuan.multiply(fracDec).setScale(0, RoundingMode.HALF_UP);
                if (frac > 0.0) {
                    BigDecimal estFullYuan = currentShSzYuan.divide(fracDec, 0, RoundingMode.HALF_UP);
                    estimatedFullDayYi = toYi(estFullYuan, 0);
                }
            }
        }

        BigDecimal diffYi = toYi(currentShSzYuan.subtract(comparePrevYuan), 0);
        if (diffYi == null) {
            return new TurnoverView(totalYi, bjYi, toYi(prevDayFullYuan, 0), null, "UNKNOWN", "",
                    intraday, estimatedFullDayYi, null, null, null, null);
        }
        String dir;
        String label;
        if (diffYi.compareTo(BigDecimal.valueOf(15)) > 0) {
            dir = "EXPAND";
            label = (intraday ? "较上日同期估算放量 +" : "较上一日放量 +") + diffYi.toPlainString() + "亿";
        } else if (diffYi.compareTo(BigDecimal.valueOf(-15)) < 0) {
            dir = "SHRINK";
            label = (intraday ? "较上日同期估算缩量 " : "较上一日缩量 ") + diffYi.toPlainString() + "亿";
        } else {
            dir = "FLAT";
            label = intraday ? "与上日同期量能基本持平" : "与上一日量能基本持平";
        }
        return new TurnoverView(totalYi, bjYi, toYi(prevDayFullYuan, 0), diffYi, dir, label,
                intraday, estimatedFullDayYi, null, null, null, null);
    }

    /** 按 A 股日内 U 型分段曲线返回累计成交额占比（0.0 ~ 1.0）。 */
    static double intradayVolumeFraction(int elapsedMinutes) {
        if (elapsedMinutes <= 0) return 0.0;
        if (elapsedMinutes >= 240) return 1.0;
        for (int i = 1; i < INTRADAY_VOL_MINUTES.length; i++) {
            int x1 = INTRADAY_VOL_MINUTES[i];
            if (elapsedMinutes <= x1) {
                int x0 = INTRADAY_VOL_MINUTES[i - 1];
                double y0 = INTRADAY_VOL_CUM_RATIO[i - 1];
                double y1 = INTRADAY_VOL_CUM_RATIO[i];
                return y0 + (y1 - y0) * ((double) (elapsedMinutes - x0) / (double) (x1 - x0));
            }
        }
        return 1.0;
    }

    static int elapsedTradingMinutes(LocalTime t) {
        if (t.isBefore(LocalTime.of(9, 30))) return 0;
        if (!t.isAfter(LocalTime.of(11, 30))) {
            return (int) Duration.between(LocalTime.of(9, 30), t).toMinutes();
        }
        if (t.isBefore(LocalTime.of(13, 0))) return 120;
        if (t.isBefore(LocalTime.of(15, 0))) {
            return 120 + (int) Duration.between(LocalTime.of(13, 0), t).toMinutes();
        }
        return 240;
    }

    private static StyleCompareView buildStyleCompare(RawQuote large, RawQuote small) {
        BigDecimal largePct = large == null ? null : scale2(large.pctChange());
        BigDecimal smallPct = small == null ? null : scale2(small.pctChange());
        String verdict = "大小盘待确认";
        if (largePct != null && smallPct != null) {
            double diff = smallPct.subtract(largePct).doubleValue();
            if (diff <= -0.45) {
                verdict = smallPct.signum() < 0 ? "小盘股更弱" : "大盘蓝筹领涨";
            } else if (diff >= 0.45) {
                verdict = "小盘弹性更强";
            } else {
                verdict = "大小盘表现均衡";
            }
        }
        return new StyleCompareView("沪深300", largePct, "中证1000", smallPct, verdict);
    }

    private static List<PulseNewsItem> pickSpotlightNews(List<PulseNewsItem> feed, int max, LocalDate today) {
        if (feed.isEmpty()) return List.of();
        String todayPrefix = today == null ? "" : today.toString();
        List<PulseNewsItem> prioritized = new ArrayList<>(feed);
        prioritized.sort(Comparator.comparingInt((PulseNewsItem item) -> spotlightScore(item, todayPrefix)).reversed()
                .thenComparing(PulseNewsItem::publishedAt, Comparator.reverseOrder()));
        return prioritized.size() <= max ? List.copyOf(prioritized) : List.copyOf(prioritized.subList(0, max));
    }

    private static int spotlightScore(PulseNewsItem item, String todayPrefix) {
        int s = item.important() ? 30 : 0;
        if (MarketPulseDTO.TIER_L1.equals(item.tier())) s += 25;
        String t = item.title();
        boolean isToday = !todayPrefix.isEmpty()
                && item.publishedAt() != null
                && item.publishedAt().startsWith(todayPrefix);
        boolean isMarketRecap = t.contains("收评") || t.contains("午评") || t.contains("开盘") || t.contains("三大指数");
        if (isToday) {
            s += 45;
            if (isMarketRecap) s += 50;
        } else if (isMarketRecap) {
            // 隔日旧收评/午评在今日开盘后降权，避免次日盘中仍霸占「大盘点评」头条
            s -= 45;
        }
        if (t.contains("政治局") || t.contains("国务院") || t.contains("央行") || t.contains("证监会")) s += 40;
        if (item.tags().contains("A股")) s += 25;
        if (item.tags().contains("焦点")) s += 20;
        return s;
    }

    private static String buildRuleMarketHeadline(
            List<IndexCard> indices, BreadthView breadth, TurnoverView turnover,
            List<PulseNewsItem> spotlight, LocalDate today) {
        String todayPrefix = today == null ? "" : today.toString();
        if (!spotlight.isEmpty()) {
            for (PulseNewsItem item : spotlight) {
                boolean isToday = todayPrefix.isEmpty()
                        || (item.publishedAt() != null && item.publishedAt().startsWith(todayPrefix));
                if (isToday && (item.title().contains("收评") || item.title().contains("午评"))) {
                    return item.title();
                }
            }
        }
        StringBuilder sb = new StringBuilder();
        IndexCard sh = indices.isEmpty() ? null : indices.get(0);
        if (sh != null && sh.price() != null && sh.pctChange() != null) {
            sb.append("上证指数报 ").append(sh.price().toPlainString())
                    .append("（").append(signedPctText(sh.pctChange())).append("）");
        }
        if (turnover != null && turnover.totalAmountYi() != null) {
            if (!sb.isEmpty()) sb.append("，");
            sb.append("两市成交 ").append(turnover.totalAmountYi().toPlainString()).append(" 亿");
            if (turnover.changeLabel() != null && !turnover.changeLabel().isBlank()) {
                sb.append("（").append(turnover.changeLabel()).append("）");
            }
        }
        if (breadth != null && breadth.available()) {
            if (!sb.isEmpty()) sb.append("，");
            sb.append("全市场涨 ").append(breadth.upCount()).append(" / 跌 ").append(breadth.downCount());
        }
        return sb.isEmpty() ? "实时汇总大盘点位与主流 ETF 最新消息面动态" : sb.toString();
    }

    private static boolean isPreOpenSession(LocalDateTime now, LocalDate marketDate, String status) {
        if ("PRE_OPEN".equals(status) || "CALL_AUCTION".equals(status)) {
            return true;
        }
        return now != null
                && ChinaTradingCalendar.isTradingDay(now.toLocalDate())
                && now.toLocalTime().isBefore(LocalTime.of(9, 30))
                && (marketDate == null || !marketDate.equals(now.toLocalDate()));
    }

    private static boolean isBroadMarketRecapNoise(String title) {
        if (title == null || title.isBlank()) return false;
        return title.contains("收评") || title.contains("午评") || title.contains("早评")
                || title.contains("ETF两市成交额") || title.contains("两市成交额报");
    }

    private static boolean isEligibleForEtf(EtfSpec spec, PulseNewsItem item) {
        if (spec == null || item == null) return false;
        String title = item.title() == null ? "" : item.title();
        String content = item.content() == null ? "" : item.content();
        if (NewsRadarRuleEngine.isHardNoise(title, content)) {
            return false;
        }
        // 纯海外本土事件禁止误贴国内行业/宽基/红利 ETF（跨境/黄金/全球定价半导体除外）
        boolean globalPriced = spec.qdii() || spec.gold() || "512480".equals(spec.code());
        if (!globalPriced && NewsRadarRuleEngine.isForeignDomesticContext(title, content)) {
            return false;
        }
        if (NewsRadarRuleEngine.isExcludedForTarget(spec.code(), title, content)) {
            return false;
        }
        // 非宽基 ETF 屏蔽“A股收评/午评/ETF两市成交额”类大盘泛播报，避免冲淡行业专属消息
        if (!CAT_BROAD.equals(spec.category()) && isBroadMarketRecapNoise(title)) {
            return false;
        }
        return true;
    }

    private static boolean matchesKeywordsPrecisely(PulseNewsItem item, List<String> keywords) {
        if (item == null || keywords == null || keywords.isEmpty()) return false;
        String title = item.title() == null ? "" : item.title();
        String content = item.content() == null ? "" : item.content();
        // 1. 标题精准命中（带 ASCII 词边界校验，杜绝 AIRBUS/DETAIL 误中 AI）
        for (String kw : keywords) {
            if (kw != null && !kw.isBlank() && NewsRadarRuleEngine.countKeywordMatches(title, kw) > 0) {
                return true;
            }
        }
        // 2. 正文命中需满足高信号强度（出现 >= 2 次或命中 >= 2 个不同关键词，或为 L1/L2 重磅），防止正文顺带一提误关联
        int distinct = 0;
        int total = 0;
        for (String kw : keywords) {
            if (kw == null || kw.isBlank()) continue;
            int cnt = NewsRadarRuleEngine.countKeywordMatches(content, kw);
            if (cnt > 0) {
                distinct++;
                total += cnt;
            }
        }
        boolean strongTier = MarketPulseDTO.TIER_L1.equals(item.tier()) || MarketPulseDTO.TIER_L2.equals(item.tier());
        return distinct >= 2 || total >= 2 || (strongTier && total >= 1);
    }

    private static List<String> buildFactorCatalysts(
            String signal,
            int bullishNews,
            int bearishNews,
            int l1BullishCount,
            List<PulseNewsItem> topNews,
            ValuationQuadrantView quadrant,
            PremiumRiskView premiumRisk,
            PriceVolumeVerifyView tapeVerify,
            boolean preOpenSession) {
        List<String> tags = new ArrayList<>();
        if (l1BullishCount > 0) {
            tags.add("L1硬核催化");
        } else if (bullishNews > 0 && bearishNews == 0) {
            tags.add("正向消息" + bullishNews + "条");
        } else if (bearishNews > 0 && bullishNews == 0) {
            tags.add("偏空扰动" + bearishNews + "条");
        } else if (bullishNews > 0 && bearishNews > 0) {
            tags.add("多空分歧" + bullishNews + "多/" + bearishNews + "空");
        }
        boolean hasMultiSource = topNews.stream().anyMatch(n -> n.source() != null && n.source().contains("多源"));
        if (hasMultiSource && tags.size() < 3) {
            tags.add("多源印证");
        }
        if (preOpenSession && tags.size() < 3) {
            tags.add("盘前隔夜研判");
        }
        if (quadrant != null && tags.size() < 3) {
            boolean peBasis = MarketPulseDTO.METRIC_BASIS_PE.equals(quadrant.metricBasis());
            switch (quadrant.quadrantCode()) {
                case "LOW_BULLISH" -> tags.add(peBasis ? "长短共振关注" : "价格低位共振");
                case "LOW_ACCUMULATE" -> tags.add(peBasis ? "长线低估区" : "价格低位·无PE");
                case "HIGH_HARVEST" -> tags.add(peBasis ? "高位防兑现" : "价格高位防兑现");
                case "HIGH_DEFEND" -> tags.add(peBasis ? "高位严防守" : "价格高位严防守");
                default -> { /* skip */ }
            }
        }
        if (premiumRisk != null && ("DANGER".equals(premiumRisk.level()) || "WARN".equals(premiumRisk.level())) && tags.size() < 3) {
            tags.add("注意场内溢价");
        }
        if (!preOpenSession && tapeVerify != null && "CONFIRMED_STRONG".equals(tapeVerify.verifyCode()) && tags.size() < 3) {
            tags.add("放量收强确认");
        }
        if (tags.isEmpty() && MarketPulseDTO.SIGNAL_WAIT.equals(signal)) {
            tags.add("暂缺单边催化");
        }
        return tags.size() <= 3 ? List.copyOf(tags) : List.copyOf(tags.subList(0, 3));
    }

    private static boolean matchesNameLoosely(PulseNewsItem item, String etfName) {
        if (etfName == null || etfName.isBlank()) return false;
        String stem = etfName.replaceAll("(?i)ETF", "").trim();
        return stem.length() >= 2 && (item.title().contains(stem) || item.content().contains(stem));
    }

    private static boolean isFreshWithinHours(LocalDateTime now, String pubText, int hours) {
        if (pubText == null || pubText.isBlank()) return false;
        try {
            LocalDateTime pub = LocalDateTime.parse(pubText, DT_FMT);
            long diff = Duration.between(pub, now).toHours();
            return diff >= -1 && diff <= hours;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static String shortCatalystLabel(String title) {
        if (title == null) return "";
        String s = title.replaceAll("^A股(收评|午评|早评)[：:]\\s*", "").trim();
        int colon = s.indexOf('：');
        if (colon >= 3 && colon <= 14) {
            return s.substring(0, colon).trim();
        }
        return truncateText(s, 14);
    }

    private static List<String> sanitizeTags(List<String> tags) {
        if (tags == null || tags.isEmpty()) return List.of();
        List<String> out = new ArrayList<>();
        for (String t : tags) {
            if (t != null && !t.isBlank()) {
                String clean = t.trim();
                if (!out.contains(clean)) out.add(clean);
            }
        }
        return List.copyOf(out);
    }

    private static BigDecimal quoteAmount(RawQuote q) {
        return q == null ? null : q.amountYuan();
    }

    private static BigDecimal positiveOrNull(BigDecimal v) {
        return v != null && v.signum() > 0 ? v : null;
    }

    private static BigDecimal toYi(BigDecimal yuan, int scale) {
        if (yuan == null) return null;
        return yuan.divide(YI, scale, RoundingMode.HALF_UP);
    }

    private static BigDecimal scale2(BigDecimal v) {
        return v == null ? null : v.setScale(2, RoundingMode.HALF_UP);
    }

    private static BigDecimal scale3IfEtf(BigDecimal v) {
        return v == null ? null : v.setScale(3, RoundingMode.HALF_UP);
    }

    private static String signedPctText(BigDecimal pct) {
        if (pct == null) return "--";
        BigDecimal s = scale2(pct);
        return (s.signum() > 0 ? "+" : "") + s.toPlainString() + "%";
    }

    static String truncateText(String s, int max) {
        if (s == null) return "";
        String t = s.trim();
        return t.length() <= max ? t : t.substring(0, max - 1) + "…";
    }

    static String weekdayCn(DayOfWeek dow) {
        return switch (dow) {
            case MONDAY -> "星期一";
            case TUESDAY -> "星期二";
            case WEDNESDAY -> "星期三";
            case THURSDAY -> "星期四";
            case FRIDAY -> "星期五";
            case SATURDAY -> "星期六";
            case SUNDAY -> "星期日";
        };
    }

    private static String shortHash(String input) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 8);
        } catch (Exception e) {
            return Integer.toHexString(input.hashCode());
        }
    }
}

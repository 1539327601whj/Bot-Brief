package com.ai.daily.newsradar;

import com.ai.daily.newsradar.NewsRadarCrawlerClient.RawCrawledNews;
import com.ai.daily.newsradar.NewsRadarDTO.FeedStats;
import com.ai.daily.newsradar.NewsRadarDTO.ImpactTarget;
import com.ai.daily.newsradar.NewsRadarDTO.NewsItemView;
import com.ai.daily.newsradar.NewsRadarDTO.TargetCatalogItem;
import com.ai.daily.newsradar.NewsRadarDTO.TargetHeatItem;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 「实时资讯雷达」纯函数研判与标的映射引擎（ADR-026）。
 *
 * <p>零网络、零数据库依赖，100% 确定性可单测：
 * <ol>
 *   <li>跨源标题提炼、HTML 清洗、去重指纹与多源印证合并；</li>
 *   <li>30 只核心 ETF 标的/行业字典 + 跨资产反向传导规则（美债/美元/黄金/避险/国产替代/集采/猪周期/宽基政策），
 *       让用户一眼看清每条新闻「对什么利好、对什么利空」；</li>
 *   <li>分层有效时长模型（政策中期 7 天 / 宏观重磅 3 天 / 数据业绩 48h / 行业催化 24h / 盘面播报 12h），
 *       精准筛选「最重要且目前有效」的置顶区块，与下方「时间由近及远」全量流解耦。</li>
 * </ol>
 */
public final class NewsRadarRuleEngine {

    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final DateTimeFormatter HM_FMT = DateTimeFormatter.ofPattern("HH:mm");
    private static final Pattern BRACKET_HEAD = Pattern.compile("^\\s*【([^】]{4,90})】\\s*(.*)$", Pattern.DOTALL);
    private static final Pattern HTML_TAG = Pattern.compile("<[^>]*>");
    private static final Pattern MULTI_SPACE = Pattern.compile("[ \\t\\x0B\\f\\r]+");
    private static final Pattern MULTI_NL = Pattern.compile("\\n{3,}");
    private static final Pattern STOCK_CODE_6 = Pattern.compile("(?<!\\d)((?:00|30|60|68|83|87|92)\\d{4})(?!\\d)");

    /** 批量清洗与降噪结果（保留有效入库列表与被过滤的噪音条数）。 */
    public record BatchAnalyzeResult(
            List<AnalyzedNews> accepted,
            int filteredNoiseCount
    ) {}

    /** 纯海外本土事件时仍允许映射的全球统一定价资产（黄金、原油能化、有色大宗、全球半导体、美股）。 */
    private static final Set<String> GLOBAL_PRICED_CODES = Set.of(
            "518880", "159981", "159944", "512480", "513100", "513500"
    );

    /** 海外前沿硬科技突破时允许跨市场映射的 A 股高景气科技赛道（如 Figure→机器人、OpenAI→AI、SpaceX→卫星）。 */
    private static final Set<String> GLOBAL_TECH_MAPPED_CODES = Set.of(
            "562500", "515070", "512480", "159206", "515030"
    );

    /** 全球前沿硬科技标杆主体/主题锚点（用于识别海外产业催化映射，区别于纯海外本土零售/餐饮/社会杂讯）。 */
    private static final List<String> GLOBAL_TECH_LEADER_ANCHORS = List.of(
            "Figure", "Optimus", "波士顿动力", "Unitree", "宇树", "人形机器人", "具身智能",
            "OpenAI", "Anthropic", "DeepSeek", "英伟达", "NVIDIA", "台积电", "ASML", "光刻机",
            "特斯拉", "SpaceX", "星链", "低轨卫星", "固态电池", "自动驾驶", "Robotaxi", "量子计算", "脑机接口"
    );

    /** 强金融/政策豁免词：命中任一词时绝不被硬噪音规则误杀。 */
    private static final List<String> HARD_FINANCE_SAFEGUARD_WORDS = List.of(
            "中国央行", "人民银行", "央行公开市场", "央行开展", "央行购金", "MLF", "逆回购",
            "降准", "降息", "国常会", "政治局", "国务院", "财政部", "证监会", "金融监管总局",
            "美联储", "A股", "沪深300", "上证指数", "创业板", "科创板", "港股", "中概", "美股", "ETF",
            "涨停", "跌停", "业绩预告", "业绩快报", "增持", "回购", "减持", "分红", "IPO", "并购重组",
            "集采", "LPR", "PMI", "社融", "CPI", "PPI", "GDP", "非农", "金价", "油价", "人民币", "关税", "芯片禁令"
    );

    /** 明确非投资类社会/气象/基建贯通/文体八卦/纯学术噪音词。 */
    private static final List<String> HARD_NOISE_WORDS = List.of(
            "气象台", "低温雨雪", "雨雪冰冻", "暴雨预警", "台风预警", "大雾预警", "高温预警",
            "暴雪预警", "寒潮预警", "沙尘暴预警", "地震台网", "级地震",
            "大桥主体", "主体结构贯通", "隧道贯通", "全线贯通", "高速公路通车", "正式通车", "合武高铁",
            "黎曼猜想", "数学猜想", "哥德巴赫", "论文手稿", "学术论文",
            "诺贝尔文学", "奥斯卡奖", "金球奖", "世界杯", "奥运会", "英超", "意甲", "NBA", "CBA",
            "体育局长", "假赌黑", "饭圈", "科普要闻", "今日科普",
            "地方选举", "竞选活动", "阿玛尼", "路易威登", "古驰", "香奈儿", "依视路",
            "警方通报", "刑事拘留", "交通事故", "火灾事故", "涉嫌严重违纪违法", "接受纪律审查", "监察调查"
    );

    /** 局部网络安全/会员信息泄露噪音词（未涉国内网安监管/政策时过滤）。 */
    private static final List<String> CYBER_NOISE_WORDS = List.of(
            "网络攻击", "遭网络攻击", "遭受网络攻击", "会员信息遭外泄", "会员信息泄露",
            "个人信息泄露", "用户信息泄露", "暂停网上会员服务", "勒索软件"
    );

    private static final Pattern FULL_LENGTH_INFRA = Pattern.compile("全长\\d+(?:\\.\\d+)?\\s*(?:米|公里|千米)");
    private static final Pattern MANUSCRIPT_NOISE = Pattern.compile("连发\\d+篇手稿");

    /** 标题中出现以下国家/地区/海外本土主体词且未涉中国/中资锚点时，禁止映射到中国本土行业 ETF。 */
    private static final List<String> FOREIGN_COUNTRY_WORDS = List.of(
            "韩国", "日本", "英国", "法国", "德国", "意大利", "西班牙", "印度", "越南", "泰国",
            "澳大利亚", "加拿大", "巴西", "墨西哥", "阿根廷", "土耳其", "波兰", "瑞士", "瑞典",
            "挪威", "荷兰", "比利时", "印尼", "马来西亚", "新加坡", "菲律宾", "新西兰", "南非",
            "乐天", "全日空", "韩元", "日元", "欧莱雅"
    );

    /** 外国/区域央行显式词表（区分中国央行，避免泰国/韩国/印尼等海外央行误判为 A 股 L1 宏观重磅）。 */
    private static final List<String> FOREIGN_CENTRAL_BANK_WORDS = List.of(
            "泰国央行", "泰央行", "韩国央行", "韩央行", "日本央行", "日央行", "英国央行", "英央行", "英格兰银行",
            "欧洲央行", "欧央行", "印尼央行", "印度尼西亚央行", "印度央行", "澳洲央行", "澳大利亚央行", "澳联储",
            "新西兰央行", "纽联储", "加拿大央行", "加央行", "巴西央行", "墨西哥央行", "阿根廷央行",
            "土耳其央行", "土央行", "俄罗斯央行", "俄央行", "瑞士央行", "瑞央行", "瑞典央行", "挪威央行",
            "波兰央行", "南非央行", "菲律宾央行", "马来西亚央行", "越南央行", "捷克央行", "匈牙利央行",
            "智利央行", "哥伦比亚央行", "秘鲁央行", "埃及央行", "以色列央行", "沙特央行", "阿联酋央行",
            "巴基斯坦央行", "斯里兰卡央行", "哈萨克斯坦央行", "冰岛央行", "丹麦央行", "乌克兰央行", "新加坡金管局"
    );

    /** 海外主要发达经济体央行（全球流动性外溢较强，分级保留 L2，但绝不广播为中国 A 股广谱利好）。 */
    private static final List<String> MAJOR_FOREIGN_CENTRAL_BANK_WORDS = List.of(
            "日本央行", "日央行", "欧洲央行", "欧央行", "英国央行", "英央行", "英格兰银行"
    );

    /** 中国央行专属锚点（避免裸词「央行」把外国央行误认为中国央行）。 */
    private static final List<String> CHINA_CENTRAL_BANK_ANCHORS = List.of(
            "中国央行", "人民银行", "央行公开市场", "央行开展", "央行公告", "央行行长", "央行主管",
            "央行购金", "央行降准", "央行降息", "潘功胜", "MLF", "LPR", "逆回购"
    );

    /** 中国/中资/跨境直接关联锚点词。 */
    private static final List<String> CHINA_ANCHOR_WORDS = List.of(
            "中国", "我国", "国内", "A股", "沪深", "港股", "中概", "对华", "人民币", "离岸人民币",
            "国务院", "商务部", "发改委", "工信部", "中国央行", "人民银行", "央行公开市场", "央行开展",
            "央行公告", "央行购金", "潘功胜", "MLF", "LPR", "逆回购", "海关", "出口", "进口",
            "腾讯", "阿里巴巴", "阿里云", "拼多多", "美团", "小米", "京东", "比亚迪", "宁德时代",
            "华为", "茅台", "中芯国际", "百度", "网易", "哔哩哔哩", "南向资金", "北向资金"
    );

    /** 严禁在 AI 聚焦总结出现的违规承诺词汇。 */
    public static final List<String> BANNED_ADVICE_WORDS = List.of(
            "必涨", "稳赚", "保证收益", "目标价", "建议满仓", "立即买入", "推荐股票", "上涨概率", "下跌概率", "翻倍", "梭哈"
    );

    /** 核心可筛选 ETF 标的规格定义。 */
    public record TargetSpec(
            String code,
            String name,
            String groupKey,
            String groupLabel,
            List<String> directKeywords,
            List<String> macroKeywords,
            List<String> aliasCodes
    ) {}

    /** 标准化待落库新闻记录。 */
    public record AnalyzedNews(
            String fingerprint,
            String title,
            String content,
            String source,
            List<String> corroboratedSources,
            String url,
            LocalDateTime publishedAt,
            LocalDate publishDate,
            String tier,
            String tierLabel,
            int importanceScore,
            boolean sourceImportant,
            String polarity,
            String polarityLabel,
            String polarityReason,
            int validityHours,
            LocalDateTime validUntil,
            String validityLabel,
            List<ImpactTarget> impacts,
            String targetCodesCsv,
            List<String> rawTags,
            boolean aiRefined,
            String aiNote,
            List<String> stockCodes,
            String leadEtfCode,
            BigDecimal t1ReturnPct,
            BigDecimal t3ReturnPct
    ) {
        public AnalyzedNews(
                String fingerprint, String title, String content, String source,
                List<String> corroboratedSources, String url, LocalDateTime publishedAt,
                LocalDate publishDate, String tier, String tierLabel, int importanceScore,
                boolean sourceImportant, String polarity, String polarityLabel, String polarityReason,
                int validityHours, LocalDateTime validUntil, String validityLabel,
                List<ImpactTarget> impacts, String targetCodesCsv, List<String> rawTags) {
            this(fingerprint, title, content, source, corroboratedSources, url, publishedAt,
                    publishDate, tier, tierLabel, importanceScore, sourceImportant, polarity,
                    polarityLabel, polarityReason, validityHours, validUntil, validityLabel,
                    impacts, targetCodesCsv, rawTags, false, null, List.of(),
                    (impacts != null && !impacts.isEmpty()) ? impacts.get(0).code() : null,
                    null, null);
        }
    }

    public static final List<TargetSpec> TARGET_CATALOG = List.of(
            // —— 核心宽基 ——
            new TargetSpec("510300", "沪深300ETF", "broad", "核心宽基",
                    List.of("沪深300", "510300", "大盘蓝筹", "蓝筹股", "核心资产", "富时A50", "A50期指", "权重股",
                            "A股", "沪深两市", "上证指数", "三大指数", "白马股"),
                    List.of("央行", "降准", "降息", "LPR", "政治局", "国务院", "国常会", "财政政策", "货币政策",
                            "社融", "GDP", "PMI", "汇金", "平准", "类平准", "印花税", "稳股市", "资本市场",
                            "中长期资金", "险资入市", "离岸人民币", "加征关税", "经济工作会议"),
                    List.of("510310", "510330", "159919", "000300")),
            new TargetSpec("510050", "上证50ETF", "broad", "核心宽基",
                    List.of("上证50", "510050", "超大盘", "蓝筹权重", "央企权重"),
                    List.of("汇金", "平准", "类平准", "降准", "降息", "险资举牌", "市值管理", "政治局", "国常会"),
                    List.of("000016")),
            new TargetSpec("510500", "中证500ETF", "broad", "核心宽基",
                    List.of("中证500", "510500", "中盘股", "专精特新", "制造业", "工业企业利润"),
                    List.of("PMI", "降准", "降息", "国常会", "稳增长", "两市成交"),
                    List.of("000905", "512500")),
            new TargetSpec("512100", "中证1000ETF", "broad", "核心宽基",
                    List.of("中证1000", "512100", "小微盘", "中小盘", "北证50", "专精特新", "并购重组"),
                    List.of("降准", "两市成交", "量化"),
                    List.of("000852", "159845")),
            new TargetSpec("159915", "创业板ETF", "broad", "核心宽基",
                    List.of("创业板", "159915", "双创", "宁德时代", "成长股", "阳光电源", "东方财富"),
                    List.of("降准", "降息", "汇金", "类平准", "资本市场", "新能源", "算力"),
                    List.of("399006", "159952", "159781")),
            new TargetSpec("588000", "科创50ETF", "tech", "科技成长",
                    List.of("科创50", "科创板", "588000", "双创", "硬科技", "自主可控", "中芯国际", "国产替代", "科创100"),
                    List.of("半导体", "芯片", "大基金", "工信部", "人工智能"),
                    List.of("000688", "588220", "588080")),

            // —— 科技成长 ——
            new TargetSpec("512480", "半导体ETF", "tech", "科技成长",
                    List.of("半导体", "芯片", "512480", "588170", "588200", "159516", "科创半导体", "半导体设备",
                            "光刻机", "晶圆", "存储芯片", "HBM", "GPU", "算力芯片", "国产算力", "封测",
                            "大基金", "国产替代", "中芯国际", "寒武纪", "华为海思", "昇腾", "摩尔线程", "英伟达", "台积电"),
                    List.of(),
                    List.of("588170", "588200", "159516", "159995", "512760")),
            new TargetSpec("562500", "机器人ETF", "tech", "科技成长",
                    List.of("机器人", "人形机器人", "具身智能", "宇树", "宇树科技", "Unitree", "Figure",
                            "Optimus", "智元机器人", "优必选", "波士顿动力", "灵巧手", "减速器", "谐波减速器",
                            "行星滚柱丝杠", "丝杠", "空心杯电机", "六维力传感器", "工业机器人", "机器狗",
                            "协作机器人", "562500", "159530", "159770"),
                    List.of(),
                    List.of("159530", "159770", "562360", "H30590")),
            new TargetSpec("515070", "人工智能ETF", "tech", "科技成长",
                    List.of("人工智能", "AI", "大模型", "515070", "算力", "国产算力", "智算", "数据中心",
                            "光模块", "CPO", "智能体", "Agent", "多模态", "OpenAI", "Anthropic", "DeepSeek",
                            "通义千问", "豆包", "智谱", "Kimi", "AI应用", "算力租赁", "具身智能"),
                    List.of(),
                    List.of("159819", "515230")),
            new TargetSpec("159994", "5G通信ETF", "tech", "科技成长",
                    List.of("5G", "6G", "通信设备", "通信板块", "光通信", "光模块", "CPO", "三大运营商",
                            "电信运营商", "基站", "算力网络", "卫星通信", "159994"),
                    List.of(),
                    List.of("515880")),
            new TargetSpec("515030", "新能源车ETF", "tech", "科技成长",
                    List.of("新能源车", "新能源汽车", "锂电", "动力电池", "固态电池", "充电桩", "智能驾驶",
                            "自动驾驶", "乘联会", "比亚迪", "宁德时代", "特斯拉", "造车新势力", "515030"),
                    List.of(),
                    List.of("515700", "159806")),

            // —— 制造军工 ——
            new TargetSpec("512660", "军工ETF", "defense", "制造军工",
                    List.of("军工", "国防", "航天", "商业航天", "低空经济", "航空发动机", "无人机", "船舶", "导弹", "512660"),
                    List.of(),
                    List.of("512810", "512710")),
            new TargetSpec("159206", "卫星ETF", "defense", "制造军工",
                    List.of("卫星互联网", "商业航天", "星网", "千帆星座", "星链", "火箭发射", "低轨卫星", "卫星", "航天", "159206"),
                    List.of(),
                    List.of("563230")),

            // —— 消费医药农业 ——
            new TargetSpec("159672", "主要消费ETF", "consumer", "消费医药农业",
                    List.of("促消费", "扩内需", "内需", "社零", "社会消费品零售", "消费品零售", "零售额",
                            "以旧换新", "消费板块", "大消费", "居民消费", "老年消费", "消费复苏",
                            "白酒", "茅台", "五粮液", "食品饮料", "免税", "家电", "159672", "159928"),
                    List.of(),
                    List.of("159928", "512690", "159936")),
            new TargetSpec("159847", "医疗ETF", "consumer", "消费医药农业",
                    List.of("医药", "医疗", "创新药", "集采", "医保", "国家医保局", "医保局", "CXO",
                            "医疗器械", "药监局", "生物医药", "临床试验", "159847"),
                    List.of(),
                    List.of("512170", "512010", "159992")),
            new TargetSpec("159865", "养殖ETF", "consumer", "消费医药农业",
                    List.of("养殖", "生猪", "猪价", "猪周期", "能繁母猪", "猪肉", "牧原", "温氏",
                            "饲料", "鸡肉", "禽畜", "农业农村部", "畜牧", "159865"),
                    List.of(),
                    List.of("516760")),

            // —— 金融地产 ——
            new TargetSpec("512000", "券商ETF", "finance", "金融地产",
                    List.of("券商", "证券", "资本市场", "证监会", "并购重组", "两市成交", "印花税",
                            "互换便利", "类平准", "汇金", "两融", "投行", "IPO", "512000"),
                    List.of("降准", "稳股市", "中长期资金"),
                    List.of("512880")),
            new TargetSpec("159253", "中证银行ETF", "finance", "金融地产",
                    List.of("银行", "净息差", "息差", "降准", "LPR", "信贷", "社融", "存量房贷",
                            "国有大行", "城商行", "险资举牌", "159253"),
                    List.of(),
                    List.of("512800")),
            new TargetSpec("512200", "房地产ETF", "finance", "金融地产",
                    List.of("房地产", "地产", "楼市", "房价", "房贷", "LPR", "城中村", "商品房",
                            "二手房", "住建部", "土拍", "保交楼", "保障房", "512200"),
                    List.of(),
                    List.of("515060", "512640")),

            // —— 红利与周期能源 ——
            new TargetSpec("512890", "红利低波ETF", "dividend", "红利防守",
                    List.of("红利", "高股息", "分红", "央企", "国企改革", "市值管理", "险资",
                            "险资举牌", "长线资金", "中特估", "公用事业", "512890"),
                    List.of(),
                    List.of("510880", "515080", "512530", "159510")),
            new TargetSpec("515220", "煤炭ETF", "cyclical", "周期能源",
                    List.of("煤炭", "动力煤", "焦煤", "煤价", "火电", "能源保供", "515220"),
                    List.of(),
                    List.of()),
            new TargetSpec("159981", "能源化工ETF", "cyclical", "周期能源",
                    List.of("原油", "油价", "布伦特", "WTI", "OPEC", "欧佩克", "石油", "天然气",
                            "化工", "煤化工", "成品油", "159981"),
                    List.of(),
                    List.of("516020")),
            new TargetSpec("159944", "有色材料ETF", "cyclical", "周期能源",
                    List.of("有色", "有色金属", "铜价", "沪铜", "铝", "稀土", "锂矿", "碳酸锂",
                            "白银", "大宗商品", "钢铁", "铁矿石", "159944"),
                    List.of(),
                    List.of("512400", "515210")),
            new TargetSpec("512580", "环保碳中和ETF", "cyclical", "周期能源",
                    List.of("环保", "碳中和", "双碳", "绿电", "光伏", "风电", "储能", "新能源装机", "特高压", "512580"),
                    List.of(),
                    List.of("515790")),
            new TargetSpec("159869", "游戏ETF", "media", "传媒数字",
                    List.of("游戏", "版号", "网游", "手游", "电竞", "动漫", "159869"),
                    List.of(),
                    List.of("516010")),
            new TargetSpec("512980", "传媒ETF", "media", "传媒数字",
                    List.of("传媒", "影视", "票房", "短剧", "广告", "出版", "文旅", "512980"),
                    List.of(),
                    List.of()),

            // —— 黄金避险与海外跨境 ——
            new TargetSpec("518880", "黄金ETF", "overseas_gold", "黄金与海外",
                    List.of("黄金", "金价", "COMEX", "沪金", "现货黄金", "央行购金", "上海金", "518880", "518800"),
                    List.of("美联储", "降息", "加息", "美债", "美元指数", "避险", "地缘冲突", "通胀"),
                    List.of("518800", "159934", "159937")),
            new TargetSpec("513180", "恒生科技ETF", "overseas_gold", "黄金与海外",
                    List.of("恒生科技", "恒科", "港股", "恒生指数", "恒指", "腾讯", "阿里巴巴", "阿里云",
                            "美团", "小米", "京东", "南向资金", "港交所", "平台经济", "513180"),
                    List.of("美联储", "降息", "加息", "离岸人民币"),
                    List.of("513130", "159740", "159822", "520560")),
            new TargetSpec("513050", "中概互联ETF", "overseas_gold", "黄金与海外",
                    List.of("中概", "中概股", "中概互联", "金龙指数", "中国金龙", "拼多多", "阿里巴巴",
                            "阿里云", "腾讯", "百度", "网易", "哔哩哔哩", "平台经济", "513050"),
                    List.of("美联储", "离岸人民币", "加征关税"),
                    List.of("159605", "513330")),
            new TargetSpec("513100", "纳指ETF", "overseas_gold", "黄金与海外",
                    List.of("纳指", "纳斯达克", "美股", "英伟达", "苹果", "微软", "谷歌", "亚马逊",
                            "Meta", "特斯拉", "科技七巨头", "513100"),
                    List.of("美联储", "非农", "美国CPI", "美国PCE", "美债收益率", "降息", "加息"),
                    List.of("513300", "159941")),
            new TargetSpec("513500", "标普500ETF", "overseas_gold", "黄金与海外",
                    List.of("标普500", "标普", "道指", "道琼斯", "美股", "华尔街", "513500"),
                    List.of("美联储", "非农", "美国CPI", "美国经济", "美债收益率", "降息", "加息"),
                    List.of("513650"))
    );

    private static final Map<String, TargetSpec> BY_CODE = new LinkedHashMap<>();
    private static final Map<String, String> ALIAS_TO_CANONICAL = new LinkedHashMap<>();

    static {
        for (TargetSpec spec : TARGET_CATALOG) {
            BY_CODE.put(spec.code(), spec);
            ALIAS_TO_CANONICAL.put(spec.code(), spec.code());
            for (String alias : spec.aliasCodes()) {
                ALIAS_TO_CANONICAL.putIfAbsent(alias, spec.code());
            }
        }
    }

    // —— 强政策/长时效词库 ——
    private static final List<String> POLICY_LONG_WORDS = List.of(
            "政治局", "国务院", "国常会", "经济工作会议", "央行", "降准", "降息", "特别国债",
            "专项债", "平准", "类平准", "汇金", "印花税", "互换便利", "大基金", "行动方案",
            "指导意见", "五年规划", "标准体系", "建设指南", "产业发展规划", "专项规划", "实施方案",
            "发展纲要", "若干政策", "若干措施", "九部门", "八部门", "七部门", "六部门", "五部门",
            "加征关税", "关税", "美联储利率决议", "联邦基金利率", "出口管制", "制裁"
    );

    /** 国家部委/权威产业政策制定主体（叠加政策文件关键词时升级为 L1 产业政策，7 天有效）。 */
    private static final List<String> MINISTRY_POLICY_ACTORS = List.of(
            "工信部", "工业和信息化部", "发改委", "国家发改委", "国家发展改革委", "科技部", "商务部",
            "财政部", "国家能源局", "国家医保局", "药监局", "证监会", "金融监管总局", "国资委",
            "网信办", "多部门", "联合印发", "联合发布"
    );

    private static final List<String> MINISTRY_POLICY_DOCS = List.of(
            "指南", "标准体系", "国家标准", "行动方案", "实施方案", "指导意见", "发展规划",
            "专项规划", "工作方案", "发展纲要", "若干措施", "若干政策", "管理办法", "试点通知"
    );

    /** 产业商业化里程碑关键词（捕捉未上市/海内外龙头进厂部署、量产交付、集中实训等实质落地事件）。 */
    private static final List<String> INDUSTRY_MILESTONE_WORDS = List.of(
            "进入工厂", "部署到", "落地工厂", "汽车零部件工厂", "产线", "生产线", "上下料",
            "批量交付", "规模量产", "正式量产", "量产下线", "开启量产", "量产交付",
            "商业化落地", "商业化运营", "开启商业化", "真实环境训练", "集中训练", "公开路测",
            "Robotaxi", "正式投产", "试生产", "获定点", "定点通知", "装车量产", "成功发射",
            "首飞成功", "组网发射", "临床试验", "获批上市", "流片成功", "点亮成功", "突破性进展",
            "正式发布新一代", "重磅发布", "开源发布"
    );

    /** 产业商业化主体/赛道锚点（防止非科技泛新闻误升格为 L2 产业商业化）。 */
    private static final List<String> INDUSTRY_TECH_ANCHORS = List.of(
            "机器人", "人形机器人", "具身智能", "宇树", "Unitree", "Figure", "Optimus", "智元", "优必选",
            "半导体", "芯片", "光刻机", "算力", "GPU", "HBM", "人工智能", "大模型", "AI", "智能体",
            "OpenAI", "Anthropic", "DeepSeek", "英伟达", "华为", "昇腾", "中芯国际", "寒武纪",
            "固态电池", "动力电池", "新能源车", "新能源汽车", "自动驾驶", "智能驾驶", "特斯拉", "比亚迪",
            "宁德时代", "小鹏", "商业航天", "卫星", "火箭", "低空经济", "eVTOL", "无人机",
            "创新药", "生物医药", "脑机接口", "量子计算", "可控核聚变", "光伏", "储能"
    );

    private static final List<String> DATA_EVENT_WORDS = List.of(
            "PMI", "社融", "CPI", "PPI", "GDP", "非农", "社零", "乘联会", "证监会", "发改委",
            "财政部", "工信部", "住建部", "医保局", "药监局", "商务部", "能源局", "业绩预告",
            "业绩快报", "增持", "回购", "中标", "大单", "获批", "分红", "版号", "集采", "LPR"
    );

    private static final List<String> SHORT_TAPE_WORDS = List.of(
            "收评", "午评", "早评", "盘中", "异动拉升", "直线拉升", "闪崩", "跳水", "两市成交",
            "涨幅扩大", "跌幅扩大", "翻红", "翻绿", "开盘", "收盘"
    );

    /** 多事件聚合类早晚报/要闻汇总标题特征词：禁止用全篇单一极性暴力广播给下属所有 ETF。 */
    private static final List<String> ROUNDUP_TITLE_WORDS = List.of(
            "早间要闻", "要闻汇总", "新闻汇总", "资讯汇总", "市场要闻", "财经要闻", "今日要闻",
            "早盘要闻", "午间要闻", "晚间要闻", "盘前要闻", "盘后要闻", "隔夜要闻", "隔夜外盘",
            "华尔街见闻早餐", "见闻早餐", "财经早餐", "每日早餐", "财经早报", "投资早报",
            "盘前必读", "每日早报", "新闻联播", "每日精选", "一周要闻", "每日盘点", "收盘综述",
            "早报|", "早报｜", "早报 |", "晚报|", "晚报｜", "晚报 |", "早餐|", "早餐｜", "早餐 |"
    );

    /** 高歧义/转折/预期落地信号词（用于跨资产防反转和同事件进展升级检测）。 */
    private static final List<String> DOUBLE_REVERSAL_EFFECTIVE_WORDS = List.of(
            "自动生效", "成为法律", "成为立法", "继续推进", "照常生效", "仍将生效", "绕过总统"
    );

    private static final List<String> HAWKISH_PRICED_IN_WORDS = List.of(
            "充分计量", "充分计价", "已计价", "已消化", "已反映", "预期消化", "计入",
            "靴子落地", "加息落地", "走出右侧", "较为平稳", "整理态势", "接近尾声",
            "停止加息", "不再加息", "利空出尽"
    );

    private static final Pattern CLAUSE_SPLIT_PATTERN = Pattern.compile("[。！？；\\n]+");
    private static final Pattern EXPLICIT_GAIN_PATTERN = Pattern.compile(
            "(?:大涨|暴涨|飙升|拉升|反弹|翻红|收涨|领涨|走高|走强|涨超|涨近|上涨|涨\\d+(?:\\.\\d+)?%)");
    private static final Pattern EXPLICIT_DROP_PATTERN = Pattern.compile(
            "(?:大跌|暴跌|重挫|跳水|下挫|翻绿|收跌|领跌|走低|走弱|跌超|跌近|下跌|跌\\d+(?:\\.\\d+)?%)");

    // —— 方向极性词库（剔除「落地/加速/部署/印发/优化/交付/调查/回调」等易误伤中性词，改用无歧义复合短语） ——
    private static final List<String> POSITIVE_WORDS = List.of(
            "利好", "支持", "扶持", "补贴", "降准", "降息", "宽松", "靠前发力", "加大力度", "推动实施",
            "平准", "类平准", "增持", "回购", "获批", "中标", "大单", "超预期", "大增", "新高",
            "突破", "回暖", "复苏", "提振", "走强", "大涨", "领涨", "净流入", "扩内需", "促消费",
            "稳增长", "稳股市", "坚定维护", "上调", "企稳", "反弹", "国产替代", "自主可控",
            "产能去化", "降价结束", "放宽", "政策落地", "商业化落地", "补贴落地", "订单落地", "落地工厂",
            "成长加速", "复苏加速", "景气加速", "国产替代加速", "进程加速", "订单加速",
            "部署到", "产线部署", "工厂部署", "进厂", "量产", "投产", "批量交付", "量产交付",
            "交付创新高", "交付大增", "商用", "商业化", "上岗", "定点", "装车",
            "试产", "试生产", "首飞", "组网", "流片", "规模化", "集中训练", "正式开启", "突破性"
    );

    private static final List<String> NEGATIVE_WORDS = List.of(
            "利空", "大跌", "暴跌", "重挫", "跳水", "下挫", "走弱", "承压", "压制", "下滑", "亏损",
            "不及预期", "低于预期", "减持", "净流出", "处罚", "立案", "风险警示", "退市",
            "制裁", "管制", "出口限制", "加征关税", "违约", "下调", "鹰派", "推迟降息", "加息",
            "美元走强", "美债收益率飙升", "破位", "杀跌", "大幅回调", "深度回调",
            "立案调查", "反垄断调查", "反倾销调查", "安全调查", "被调查", "控费", "集采降价",
            "过剩", "暴雷", "爆炸", "冲突升级"
    );

    /** 子句级否定修饰词（不再滥放「美元」等非否定词）。 */
    private static final List<String> NEGATION_WORDS = List.of(
            "不签署", "不会签署", "拒绝签署", "不签", "拒签", "不急于",
            "未能", "不会", "不再", "尚无", "否认", "并非", "难以", "暂不", "没有", "消除",
            "推迟", "延迟", "延后", "放缓", "取消", "暂停", "受阻", "拒绝", "撤回", "撤销",
            "放弃", "停止", "叫停", "解除", "免除", "未", "无", "不"
    );

    /** 含「不」但并不表否定的常见汉语固定词（匹配前先抹除避免误杀）。 */
    private static final List<String> NON_NEGATION_BU_WORDS = List.of(
            "不仅", "不但", "不过", "不断", "不止", "不低于", "不少于", "不限于", "不可逆", "不得不", "不亚于"
    );

    // —— 跨资产专项判定词 ——
    private static final List<String> FED_HAWKISH = List.of(
            "鹰派", "推迟降息", "加息", "维持高利率", "不急于降息", "美元走强", "美元飙升",
            "美债收益率飙升", "美债收益率上行", "通胀反弹", "通胀超预期"
    );
    private static final List<String> FED_DOVISH = List.of(
            "鸽派", "降息", "降息预期升温", "支持降息", "美元走弱", "美元下跌",
            "美债收益率回落", "美债收益率下行", "通胀降温", "通胀低于预期"
    );
    private static final List<String> SAFE_HAVEN_UP = List.of(
            "央行购金", "增持黄金", "地缘冲突", "地缘紧张", "避险升温", "避险需求",
            "战事升级", "袭击", "金价创历史新高", "金价大涨", "金价上涨", "现货黄金上涨"
    );
    private static final List<String> SAFE_HAVEN_DOWN = List.of(
            "暂停购金", "金价大跌", "金价跳水", "金价下跌", "停火协议", "局势缓和"
    );
    private static final List<String> EXPORT_CONTROL = List.of(
            "出口管制", "出口限制", "芯片禁令", "实体清单", "限制对华", "芯片管制", "芯片限制"
    );
    private static final List<String> SELF_RELIANCE = List.of(
            "国产替代", "自主可控", "大基金", "突破", "量产", "自研"
    );
    private static final List<String> PIG_UP = List.of(
            "猪价上涨", "猪价反弹", "生猪价格上涨", "能繁母猪下降", "产能去化", "扭亏为盈", "猪肉涨价"
    );
    private static final List<String> PIG_DOWN = List.of(
            "猪价下跌", "猪价走低", "生猪价格下跌", "生猪过剩", "产能过剩", "猪肉降价"
    );
    private static final List<String> PHARMA_BEAR = List.of(
            "集采降价", "医保控费", "飞检", "医疗反腐", "价格下调"
    );
    private static final List<String> PHARMA_BULL = List.of(
            "创新药", "医保谈判", "商保", "获批上市", "纳入医保", "支持医药", "临床突破"
    );

    private NewsRadarRuleEngine() {}

    public static TargetSpec findTarget(String code) {
        if (code == null) return null;
        String c = code.trim();
        String canonical = ALIAS_TO_CANONICAL.getOrDefault(c, c);
        return BY_CODE.get(canonical);
    }

    /** 将用户任意持仓 ETF 代码/名称映射到最接近的标准主题代码，兼容同指数不同基金公司 ETF。 */
    public static String canonicalTargetCode(String rawCode, String name) {
        if (rawCode != null) {
            String c = rawCode.trim();
            if (ALIAS_TO_CANONICAL.containsKey(c)) {
                return ALIAS_TO_CANONICAL.get(c);
            }
        }
        String n = name == null ? "" : name.toUpperCase(Locale.ROOT);
        if (containsAny(n, "沪深300", "300ETF")) return "510300";
        if (containsAny(n, "上证50")) return "510050";
        if (containsAny(n, "中证500")) return "510500";
        if (containsAny(n, "中证1000")) return "512100";
        if (containsAny(n, "创业板", "双创")) return "159915";
        if (containsAny(n, "科创半导", "半导", "芯片")) return "512480";
        if (containsAny(n, "科创")) return "588000";
        if (containsAny(n, "机器人", "人形机器人", "具身智能")) return "562500";
        if (containsAny(n, "人工智能", "AI", "算力")) return "515070";
        if (containsAny(n, "5G", "通信")) return "159994";
        if (containsAny(n, "新能源车", "电池", "锂电")) return "515030";
        if (containsAny(n, "卫星", "商业航天")) return "159206";
        if (containsAny(n, "军工", "国防", "航天")) return "512660";
        if (containsAny(n, "养殖", "农业", "畜牧")) return "159865";
        if (containsAny(n, "消费", "白酒", "食品")) return "159672";
        if (containsAny(n, "医药", "医疗", "创新药")) return "159847";
        if (containsAny(n, "券商", "证券")) return "512000";
        if (containsAny(n, "银行")) return "159253";
        if (containsAny(n, "地产", "房地产")) return "512200";
        if (containsAny(n, "红利", "高股息", "低波")) return "512890";
        if (containsAny(n, "煤炭")) return "515220";
        if (containsAny(n, "能源", "原油", "油气", "化工")) return "159981";
        if (containsAny(n, "有色", "稀土", "材料")) return "159944";
        if (containsAny(n, "环保", "碳中和", "光伏")) return "512580";
        if (containsAny(n, "游戏")) return "159869";
        if (containsAny(n, "传媒", "影视")) return "512980";
        if (containsAny(n, "黄金", "上海金") && !containsAny(n, "黄金股")) return "518880";
        if (containsAny(n, "恒生科技", "恒科", "港股科技")) return "513180";
        if (containsAny(n, "中概")) return "513050";
        if (containsAny(n, "纳指", "纳斯达克")) return "513100";
        if (containsAny(n, "标普")) return "513500";
        return rawCode == null ? null : rawCode.trim();
    }

    /** 构造前端可选标的目录（合并标准 30 只 ETF + 用户实盘持仓标记）。 */
    public static List<TargetCatalogItem> buildCatalog(Map<String, String> userHoldingsCodeToName) {
        Map<String, String> holdings = userHoldingsCodeToName == null ? Map.of() : userHoldingsCodeToName;
        Map<String, String> canonicalToHoldingName = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : holdings.entrySet()) {
            String canon = canonicalTargetCode(e.getKey(), e.getValue());
            if (canon != null) {
                canonicalToHoldingName.putIfAbsent(canon, e.getValue());
            }
        }
        List<TargetCatalogItem> list = new ArrayList<>();
        for (TargetSpec spec : TARGET_CATALOG) {
            String hName = holdings.getOrDefault(spec.code(), canonicalToHoldingName.get(spec.code()));
            list.add(new TargetCatalogItem(
                    spec.code(),
                    spec.name(),
                    spec.groupKey(),
                    spec.groupLabel(),
                    hName != null,
                    hName,
                    spec.code()));
        }
        return list;
    }

    /** 批量清洗、噪音门禁过滤、跨源去重印证并分析原始爬取新闻。 */
    public static List<AnalyzedNews> analyzeBatch(List<RawCrawledNews> rawList, LocalDateTime now) {
        return analyzeBatchWithStats(rawList, now).accepted();
    }

    /** 批量清洗、噪音过滤与跨源合并（额外返回被过滤掉的低价值/非投资噪音条数）。 */
    public static BatchAnalyzeResult analyzeBatchWithStats(List<RawCrawledNews> rawList, LocalDateTime now) {
        return analyzeBatchWithStats(rawList, now, Set.of());
    }

    /**
     * 批量清洗、噪音过滤与跨源合并（支持用户自定义监控词全链路豁免与重要度提权，不触发推送）。
     */
    public static BatchAnalyzeResult analyzeBatchWithStats(
            List<RawCrawledNews> rawList, LocalDateTime now, Set<String> watchedKeywords) {
        if (rawList == null || rawList.isEmpty()) return new BatchAnalyzeResult(List.of(), 0);
        LocalDateTime refNow = now == null ? LocalDateTime.now() : now;
        List<String> cleanWatchKws = sanitizeWatchKeywords(watchedKeywords);

        List<RawCrawledNews> ordered = new ArrayList<>();
        for (RawCrawledNews r : rawList) {
            if (r != null) ordered.add(r);
        }
        ordered.sort(Comparator.comparing(
                (RawCrawledNews r) -> r.publishedAt() == null ? refNow : r.publishedAt()).reversed());

        List<AnalyzedNews> accepted = new ArrayList<>();
        List<String> acceptedTitleKeys = new ArrayList<>();
        int filteredNoiseCount = 0;

        for (RawCrawledNews raw : ordered) {
            TitleBody tb = extractTitleAndContent(raw.rawTitle(), raw.rawContent());
            if (tb.title().length() < 5) {
                filteredNoiseCount++;
                continue;
            }

            // 第一层门禁：明确非投资类社会/气象/基建贯通/海外网络安全/纯学术杂讯直接拦截
            if (isHardNoise(tb.title(), tb.content())) {
                filteredNoiseCount++;
                continue;
            }

            String titleKey = normalizeTitle(tb.title());
            if (titleKey.isEmpty()) continue;

            String source = (raw.source() == null || raw.source().isBlank()) ? "财经快讯" : raw.source().trim();
            LocalDateTime pubAt = raw.publishedAt() != null ? raw.publishedAt() : refNow;
            // 防止偶发脏时间戳超过当前时间太远
            if (pubAt.isAfter(refNow.plusMinutes(10))) {
                pubAt = refNow;
            }
            int dupIdx = findSameEventIndex(accepted, acceptedTitleKeys, tb.title(), titleKey, pubAt);
            if (dupIdx >= 0) {
                // 跨源/同事件印证：同一事件被多个权威源报道或出现后续反转进展时，合并印证来源、个股代码并保留最完整内容
                AnalyzedNews existing = accepted.get(dupIdx);
                Set<String> mergedStocks = new LinkedHashSet<>(existing.stockCodes() == null ? List.of() : existing.stockCodes());
                if (raw.stockCodeHints() != null) {
                    for (String h : raw.stockCodeHints()) {
                        if (h != null && h.trim().matches("\\d{6}")) mergedStocks.add(h.trim());
                    }
                }
                boolean stockAdded = mergedStocks.size() > (existing.stockCodes() == null ? 0 : existing.stockCodes().size());
                boolean progression = hasMaterialProgression(existing.title(), existing.content(), tb.title(), tb.content());
                if (!existing.corroboratedSources().contains(source) || stockAdded || progression) {
                    List<String> mergedSources = new ArrayList<>(existing.corroboratedSources());
                    if (!mergedSources.contains(source)) mergedSources.add(source);
                    int boostedScore = Math.min(100, existing.importanceScore()
                            + (mergedSources.size() > existing.corroboratedSources().size() ? 10 : 0));
                    boolean mergedImportant = existing.sourceImportant() || raw.sourceImportant();
                    String betterTitle = progression ? truncate(tb.title(), 310) : existing.title();
                    String betterContent = (progression || tb.content().length() > existing.content().length())
                            ? tb.content() : existing.content();
                    String betterUrl = (existing.url() == null || existing.url().isBlank()) ? raw.url() : existing.url();
                    if (progression) {
                        AnalyzedNews reAnalyzed = analyzeSingle(
                                existing.fingerprint(), betterTitle, betterContent, existing.source(), betterUrl,
                                existing.publishedAt(), existing.rawTags(), mergedImportant, List.copyOf(mergedStocks));
                        accepted.set(dupIdx, new AnalyzedNews(
                                reAnalyzed.fingerprint(),
                                reAnalyzed.title(),
                                reAnalyzed.content(),
                                reAnalyzed.source(),
                                List.copyOf(mergedSources),
                                reAnalyzed.url(),
                                reAnalyzed.publishedAt(),
                                reAnalyzed.publishDate(),
                                reAnalyzed.tier(),
                                reAnalyzed.tierLabel(),
                                Math.max(boostedScore, reAnalyzed.importanceScore()),
                                mergedImportant,
                                reAnalyzed.polarity(),
                                reAnalyzed.polarityLabel(),
                                reAnalyzed.polarityReason(),
                                reAnalyzed.validityHours(),
                                reAnalyzed.validUntil(),
                                reAnalyzed.validityLabel(),
                                reAnalyzed.impacts(),
                                reAnalyzed.targetCodesCsv(),
                                reAnalyzed.rawTags(),
                                false,
                                null,
                                List.copyOf(mergedStocks),
                                reAnalyzed.leadEtfCode(),
                                existing.t1ReturnPct(),
                                existing.t3ReturnPct()));
                    } else {
                        accepted.set(dupIdx, new AnalyzedNews(
                                existing.fingerprint(),
                                betterTitle,
                                betterContent,
                                existing.source(),
                                List.copyOf(mergedSources),
                                betterUrl,
                                existing.publishedAt(),
                                existing.publishDate(),
                                existing.tier(),
                                existing.tierLabel(),
                                boostedScore,
                                mergedImportant,
                                existing.polarity(),
                                existing.polarityLabel(),
                                existing.polarityReason(),
                                existing.validityHours(),
                                existing.validUntil(),
                                existing.validityLabel(),
                                existing.impacts(),
                                existing.targetCodesCsv(),
                                existing.rawTags(),
                                existing.aiRefined(),
                                existing.aiNote(),
                                List.copyOf(mergedStocks),
                                existing.leadEtfCode(),
                                existing.t1ReturnPct(),
                                existing.t3ReturnPct()));
                    }
                }
                continue;
            }

            String fingerprint = sha256Short(pubAt.toLocalDate() + "|" + titleKey);
            AnalyzedNews analyzed = analyzeSingle(
                    fingerprint, tb.title(), tb.content(), source, raw.url(),
                    pubAt, raw.tags(), raw.sourceImportant(), raw.stockCodeHints());

            // 命中用户自定义主题监控词时：无条件豁免三无 L3 丢弃，打标「监控词:xxx」并提升重要度分直通高价值与 AI 精标
            List<String> watchHits = matchWatchedKeywords(tb.title(), tb.content(), cleanWatchKws);
            if (!watchHits.isEmpty()) {
                analyzed = boostForWatchedKeywords(analyzed, watchHits);
            }

            // 第二层门禁：非 L1/L2、非官方标红、非用户监控词、无任何 ETF 映射且无个股代码关联的纯水快讯不入库
            if (watchHits.isEmpty() && !shouldKeepOnIngest(analyzed)) {
                filteredNoiseCount++;
                continue;
            }

            accepted.add(analyzed);
            acceptedTitleKeys.add(titleKey);
        }
        return new BatchAnalyzeResult(accepted, filteredNoiseCount);
    }

    /** 判断新闻是否属于明确非金融/无交易价值的硬噪音（气象预警、大桥贯通、海外会员数据泄露、纯学术猜想等）。 */
    public static boolean isHardNoise(String title, String content) {
        String t = title == null ? "" : title;
        String c = content == null ? "" : content;
        String combined = t + "\n" + c;
        if (containsAny(combined, HARD_FINANCE_SAFEGUARD_WORDS)) {
            return false;
        }
        if (containsAny(combined, HARD_NOISE_WORDS)
                || FULL_LENGTH_INFRA.matcher(t).find()
                || MANUSCRIPT_NOISE.matcher(t).find()) {
            return true;
        }
        if (containsAny(combined, CYBER_NOISE_WORDS)
                && !containsAny(combined, "网信办", "工信部", "公安部", "网络安全", "信创", "A股", "上市公司")) {
            return true;
        }
        return false;
    }

    /** 判断分析后的快讯是否具备入库价值（拦截三无纯水 L3 快讯；命中用户监控词则放行）。 */
    public static boolean shouldKeepOnIngest(AnalyzedNews news) {
        if (news == null) return false;
        if (isHardNoise(news.title(), news.content())) return false;
        if (hasWatchKeywordTag(news.rawTags())) return true;
        if (NewsRadarDTO.TIER_L1.equals(news.tier()) || NewsRadarDTO.TIER_L2.equals(news.tier())) return true;
        if (news.sourceImportant()) return true;
        if (news.impacts() != null && !news.impacts().isEmpty()) return true;
        return news.stockCodes() != null && !news.stockCodes().isEmpty();
    }

    /** 判断一条展示新闻是否满足前端「精简高价值模式」门槛（同步拦截历史库里尚未清除的硬噪音）。 */
    public static boolean isHighValue(NewsItemView item) {
        if (item == null) return false;
        if (isHardNoise(item.title(), item.content())) return false;
        if (hasWatchKeywordTag(item.rawTags())) return true;
        if (NewsRadarDTO.TIER_L1.equals(item.tier()) || NewsRadarDTO.TIER_L2.equals(item.tier())) return true;
        if (item.sourceImportant() || item.aiRefined() || item.hitsUserHolding()) return true;
        if (item.impacts() != null && !item.impacts().isEmpty()) {
            boolean hasDirectional = !NewsRadarDTO.POLARITY_NEUTRAL.equals(item.polarity());
            boolean hasStrongTarget = item.impacts().stream().anyMatch(it -> it.relevanceScore() >= 84);
            if (hasDirectional || hasStrongTarget) return true;
        }
        return item.stockCodes() != null && !item.stockCodes().isEmpty();
    }

    public static boolean hasWatchKeywordTag(List<String> rawTags) {
        if (rawTags == null || rawTags.isEmpty()) return false;
        for (String tag : rawTags) {
            if (tag != null && tag.startsWith("监控词:")) return true;
        }
        return false;
    }

    /** 单条新闻核心规则解析：重要度分级 + 有效时长 + 逐标的方向性利好/利空映射。 */
    public static AnalyzedNews analyzeSingle(
            String fingerprint,
            String title,
            String content,
            String source,
            String url,
            LocalDateTime publishedAt,
            List<String> rawTags,
            boolean sourceImportant,
            List<String> stockCodeHints) {

        List<String> cleanTags = sanitizeTags(rawTags);
        String combined = title + "\n" + content;
        boolean roundup = isRoundupDigest(title, content);

        // 1. 重要度分级（L1 硬核 / L2 政策数据 / L3 常规快讯；聚合早晚报不抬升为 L1 避免挤占单事件核心精选）
        TierInfo tier = detectTier(title, content, cleanTags);

        // 2. 文本基础极性（修复中性词误判、分句否定与已计价加息过滤）
        BasePolarity basePol = detectBasePolarity(combined);

        // 3. 逐标的定向映射（聚合稿走分句归因禁止广播，跨资产规则防否定/Price-in/双重反转误判）
        ImpactAnalysisResult impactResult = mapImpactsDetailed(title, content, tier.tier(), basePol, stockCodeHints, roundup);
        List<ImpactTarget> impacts = impactResult.impacts();

        // 4. 综合全篇方向（结合逐标的方向，做到标题标签和下面标的标签 100% 自洽）
        OverallPolarity overall = resolveOverallPolarity(basePol, impacts, impactResult.conservativeNeutral(), impactResult.neutralReason());

        // 5. 有效时长模型（区分政策中期、宏观重磅、数据业绩、行业催化、短线盘面播报/早晚报汇总）
        ValidityInfo validity = resolveValidity(title, combined, tier.tier(), sourceImportant, !impacts.isEmpty(), roundup);
        LocalDateTime validUntil = publishedAt.plusHours(validity.hours());

        // 6. 综合重要度分 0..100（产业商业化里程碑额外提权，聚合早晚报限顶不挤占单事件置顶位）
        boolean industryMilestone = "L2 产业商业化".equals(tier.label());
        int score = computeImportanceScore(
                tier.tier(), sourceImportant, overall.polarity(), impacts, validity.hours(), industryMilestone, roundup);

        StringBuilder codesCsv = new StringBuilder();
        if (!impacts.isEmpty()) {
            codesCsv.append(",");
            for (ImpactTarget it : impacts) {
                codesCsv.append(it.code()).append(",");
            }
        }

        List<String> extractedStocks = extractStockCodes(combined, stockCodeHints);
        String leadEtf = impacts.isEmpty() ? null : impacts.get(0).code();

        return new AnalyzedNews(
                fingerprint,
                truncate(title, 310),
                content,
                source,
                List.of(source),
                url == null || url.isBlank() ? null : url.trim(),
                publishedAt,
                publishedAt.toLocalDate(),
                tier.tier(),
                tier.label(),
                score,
                sourceImportant,
                overall.polarity(),
                overall.label(),
                overall.reason(),
                validity.hours(),
                validUntil,
                validity.label(),
                impacts,
                codesCsv.toString(),
                cleanTags,
                false,
                null,
                extractedStocks,
                leadEtf,
                null,
                null);
    }

    /** 将数据库/分析实体转成前端展示视图，动态计算「目前是否有效」「剩余生效时间」与「是否命中用户持仓」。 */
    public static NewsItemView toView(
            Long id,
            AnalyzedNews news,
            LocalDateTime now,
            Map<String, String> userHoldingsCodeToName) {

        LocalDateTime refNow = now == null ? LocalDateTime.now() : now;
        boolean effectiveNow = news.validUntil() != null && !refNow.isAfter(news.validUntil());
        String validityBadge = buildValidityBadge(news.validUntil(), refNow);
        String timeAgo = formatTimeAgo(news.publishedAt(), refNow);

        List<String> matchedHoldingNames = new ArrayList<>();
        if (userHoldingsCodeToName != null && !userHoldingsCodeToName.isEmpty()
                && !isHardNoise(news.title(), news.content())) {
            Set<String> strongImpactCodes = new LinkedHashSet<>();
            for (ImpactTarget it : news.impacts()) {
                // 仅高相关/强传导标的计入持仓命中，杜绝正文低相关顺带提及误报
                if (it.relevanceScore() >= 76) {
                    strongImpactCodes.add(it.code());
                }
            }
            Set<String> directStocks = news.stockCodes() == null ? Set.of() : new LinkedHashSet<>(news.stockCodes());
            for (Map.Entry<String, String> e : userHoldingsCodeToName.entrySet()) {
                String rawCode = e.getKey();
                String hName = e.getValue();
                String canon = canonicalTargetCode(rawCode, hName);
                String strippedName = hName == null ? "" : stripFundBrand(hName);
                boolean hit = strongImpactCodes.contains(rawCode)
                        || directStocks.contains(rawCode)
                        || (canon != null && strongImpactCodes.contains(canon))
                        || (strippedName.length() >= 2 && news.title().contains(strippedName));
                if (hit && hName != null && !matchedHoldingNames.contains(hName)) {
                    matchedHoldingNames.add(hName);
                }
            }
        }

        return new NewsItemView(
                id,
                news.fingerprint(),
                news.title(),
                news.content(),
                news.source(),
                news.corroboratedSources(),
                news.url(),
                news.publishedAt().format(DT_FMT),
                news.publishDate().toString(),
                timeAgo,
                news.tier(),
                news.tierLabel(),
                news.importanceScore(),
                news.sourceImportant(),
                news.polarity(),
                news.polarityLabel(),
                news.polarityReason(),
                news.validityHours(),
                news.validUntil().format(DT_FMT),
                effectiveNow,
                validityBadge,
                news.validityLabel(),
                news.impacts(),
                news.rawTags(),
                !matchedHoldingNames.isEmpty(),
                matchedHoldingNames,
                news.aiRefined(),
                news.aiNote(),
                news.stockCodes() == null ? List.of() : news.stockCodes(),
                news.leadEtfCode(),
                news.t1ReturnPct(),
                news.t3ReturnPct());
    }

    /** 判断某条新闻是否命中用户选择的标的筛选（精准单选/多选过滤）。 */
    public static boolean matchesTargetFilter(NewsItemView item, Set<String> selectedCanonicalCodes, Set<String> selectedRawKeywords) {
        if ((selectedCanonicalCodes == null || selectedCanonicalCodes.isEmpty())
                && (selectedRawKeywords == null || selectedRawKeywords.isEmpty())) {
            return true;
        }
        if (selectedCanonicalCodes != null && !selectedCanonicalCodes.isEmpty()) {
            for (ImpactTarget it : item.impacts()) {
                if (selectedCanonicalCodes.contains(it.code())) {
                    return true;
                }
            }
            if (item.stockCodes() != null) {
                for (String sc : item.stockCodes()) {
                    if (selectedCanonicalCodes.contains(sc)) {
                        return true;
                    }
                }
            }
        }
        if (selectedRawKeywords != null && !selectedRawKeywords.isEmpty()) {
            String text = (item.title() + " " + item.content()).toLowerCase(Locale.ROOT);
            for (String kw : selectedRawKeywords) {
                if (kw != null && kw.length() >= 2 && text.contains(kw.toLowerCase(Locale.ROOT))) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 核心双区拆分：
     * - 上区：当前筛选条件下「最重要且目前有效」的高含金量资讯（按重要度分降序、发布时间降序）；
     * - 下区：当前筛选条件下全量时间线（严格按发布时间由近及远降序）。
     */
    public static List<NewsItemView> selectImportantEffective(List<NewsItemView> filtered, int maxCount) {
        if (filtered == null || filtered.isEmpty()) return List.of();
        return filtered.stream()
                .filter(NewsItemView::effectiveNow)
                .filter(n -> n.importanceScore() >= 52
                        || NewsRadarDTO.TIER_L1.equals(n.tier())
                        || n.sourceImportant()
                        || (NewsRadarDTO.TIER_L2.equals(n.tier()) && !NewsRadarDTO.POLARITY_NEUTRAL.equals(n.polarity())))
                .sorted(Comparator
                        // 未经 AI 精标的多事件聚合早晚报沉底，避免挤占高价值单事件的核心精选位置
                        .comparingInt((NewsItemView n) -> (isRoundupDigest(n.title(), n.content()) && !n.aiRefined()) ? 1 : 0)
                        .thenComparingInt(n -> n.hitsUserHolding() ? 0 : 1)
                        .thenComparing(Comparator.comparingInt(NewsItemView::importanceScore).reversed())
                        .thenComparing(NewsItemView::publishedAt, Comparator.reverseOrder()))
                .limit(Math.max(1, maxCount))
                .toList();
    }

    /** 计算当前筛选集合的统计摘要与最热受影响 ETF 榜单。 */
    public static FeedStats computeStats(List<NewsItemView> filtered, int importantCount, long totalStoredInDb) {
        return computeStats(filtered, importantCount, totalStoredInDb, 0);
    }

    public static FeedStats computeStats(
            List<NewsItemView> filtered,
            int importantCount,
            long totalStoredInDb,
            int filteredNoiseCount) {
        int effective = 0, bull = 0, bear = 0, mixed = 0, neutral = 0;
        for (NewsItemView n : filtered) {
            if (n.effectiveNow()) effective++;
            switch (n.polarity()) {
                case NewsRadarDTO.POLARITY_BULLISH -> bull++;
                case NewsRadarDTO.POLARITY_BEARISH -> bear++;
                case NewsRadarDTO.POLARITY_MIXED -> mixed++;
                default -> neutral++;
            }
        }
        return new FeedStats(filtered.size(), importantCount, effective, bull, bear, mixed, neutral,
                totalStoredInDb, Math.max(0, filteredNoiseCount));
    }

    public static List<TargetHeatItem> computeHotTargets(
            List<NewsItemView> filtered,
            Map<String, String> userHoldingsCodeToName,
            int limit) {
        Set<String> heldCanonical = new LinkedHashSet<>();
        if (userHoldingsCodeToName != null) {
            for (Map.Entry<String, String> e : userHoldingsCodeToName.entrySet()) {
                heldCanonical.add(e.getKey());
                String canon = canonicalTargetCode(e.getKey(), e.getValue());
                if (canon != null) heldCanonical.add(canon);
            }
        }
        record Acc(String code, String name, String sector, int[] counts) {}
        Map<String, Acc> map = new LinkedHashMap<>();
        for (NewsItemView item : filtered) {
            for (ImpactTarget it : item.impacts()) {
                Acc acc = map.computeIfAbsent(it.code(),
                        k -> new Acc(it.code(), it.name(), it.sector(), new int[4]));
                acc.counts()[0]++;
                if (NewsRadarDTO.POLARITY_BULLISH.equals(it.direction())) acc.counts()[1]++;
                else if (NewsRadarDTO.POLARITY_BEARISH.equals(it.direction())) acc.counts()[2]++;
                else acc.counts()[3]++;
            }
        }
        return map.values().stream()
                .sorted(Comparator
                        .comparingInt((Acc a) -> a.counts()[0]).reversed()
                        .thenComparingInt(a -> -(a.counts()[1] + a.counts()[2])))
                .limit(Math.max(1, limit))
                .map(a -> new TargetHeatItem(
                        a.code(), a.name(), a.sector(),
                        a.counts()[0], a.counts()[1], a.counts()[2], a.counts()[3],
                        heldCanonical.contains(a.code())))
                .toList();
    }

    /** DeepSeek 超时或 Demo 模式时的纯规则聚焦总结 Markdown。 */
    public static String buildRuleSummaryMarkdown(
            String scopeLabel,
            List<NewsItemView> importantEffective,
            List<NewsItemView> filtered,
            List<TargetHeatItem> hotTargets) {
        StringBuilder md = new StringBuilder();
        md.append("### 一、核心催化脉络（").append(scopeLabel).append("）\n");
        if (filtered.isEmpty()) {
            md.append("- 当前筛选条件下暂无已入库快讯，可放宽日期/筛选条件或点击「立即实时爬取」补充最新资讯。\n");
            return md.toString();
        }
        long bull = filtered.stream().filter(n -> NewsRadarDTO.POLARITY_BULLISH.equals(n.polarity())).count();
        long bear = filtered.stream().filter(n -> NewsRadarDTO.POLARITY_BEARISH.equals(n.polarity())).count();
        long active = filtered.stream().filter(NewsItemView::effectiveNow).count();
        md.append("- 共匹配 **").append(filtered.size()).append(" 条**资讯（其中目前生效中 **").append(active)
                .append(" 条**，偏利好 **").append(bull).append("** / 偏利空 **").append(bear).append("**）。\n");
        for (NewsItemView top : importantEffective.stream().limit(4).toList()) {
            md.append("- [").append(top.tierLabel()).append(" · **").append(top.polarityLabel()).append("**] ")
                    .append(top.title()).append("（").append(top.validityBadge()).append("）\n");
        }

        md.append("\n### 二、最受影响的标的/板块对照\n");
        if (hotTargets.isEmpty()) {
            md.append("- 当前资讯以综合宏观播报为主，未集中指向单一行业 ETF。\n");
        } else {
            for (TargetHeatItem h : hotTargets.stream().limit(6).toList()) {
                md.append("- **").append(h.name()).append("（").append(h.code()).append("）**：关联 ")
                        .append(h.totalCount()).append(" 条（利好 ").append(h.bullishCount())
                        .append(" / 利空 ").append(h.bearishCount()).append("）\n");
            }
        }

        md.append("\n### 三、客观跟踪观察要点\n");
        md.append("- 优先区分 **L1 政策/真金白银落地** 与 **L3 短期情绪快讯**，持续关注仍处「生效中」窗口的高权重事件，并结合估值分位与场内 IOPV 溢价综合核验。\n");
        return md.toString();
    }

    public static boolean containsBannedAdviceWord(String text) {
        if (text == null || text.isBlank()) return false;
        for (String w : BANNED_ADVICE_WORDS) {
            if (text.contains(w)) return true;
        }
        return false;
    }

    // ------------------------------------------------------------------
    // 内部判定逻辑
    // ------------------------------------------------------------------

    private record TierInfo(String tier, String label) {}
    private record BasePolarity(String polarity, String label, int netScore, String reason) {}
    private record OverallPolarity(String polarity, String label, String reason) {}
    private record ValidityInfo(int hours, String label) {}
    private record TitleBody(String title, String content) {}
    private record ImpactAnalysisResult(List<ImpactTarget> impacts, boolean conservativeNeutral, String neutralReason) {}

    /** 识别多事件聚合型早晚报/要闻汇总稿件（此类稿件绝不能套用全篇单一方向广播给所有 ETF）。 */
    public static boolean isRoundupDigest(String title, String content) {
        String safeTitle = title == null ? "" : title.trim();
        if (safeTitle.isEmpty()) return false;
        if (containsAny(safeTitle, ROUNDUP_TITLE_WORDS)) {
            return true;
        }
        return safeTitle.endsWith("早餐")
                || safeTitle.endsWith("早报")
                || safeTitle.endsWith("晚报")
                || safeTitle.endsWith("要闻汇总")
                || safeTitle.endsWith("盘点");
    }

    /** 识别高歧义反转/聚合新闻（供突发推送兜底拦截：若未能 AI 精标则禁止直推）。 */
    public static boolean isHighAmbiguityForUnrefinedPush(String title, String content) {
        if (isRoundupDigest(title, content)) return true;
        String text = (title == null ? "" : title) + "\n" + (content == null ? "" : content);
        return containsAny(text, DOUBLE_REVERSAL_EFFECTIVE_WORDS)
                || containsAny(text, "态度反转", "态度再反转", "改口");
    }

    private static TierInfo detectTier(String title, String content, List<String> tags) {
        String safeTitle = title == null ? "" : title;
        String safeContent = content == null ? "" : content;
        String text = safeTitle + "\n" + safeContent;

        // 聚合型早晚报/要闻汇总最高归为 L2，防止正文中顺带提及国务院/亿元等词将其误升格为 L1 挤占单事件置顶位
        if (isRoundupDigest(safeTitle, safeContent)) {
            return new TierInfo(NewsRadarDTO.TIER_L2, "L2 综合要闻汇总");
        }

        boolean foreignCb = isForeignCentralBank(safeTitle, safeContent);
        boolean foreignDomestic = isForeignDomesticContext(safeTitle, safeContent);
        if ((foreignCb || foreignDomestic)
                && !containsAny(text, "美联储", "对华", "出口管制", "芯片禁令", "制裁")
                && !containsAny(text, CHINA_CENTRAL_BANK_ANCHORS)) {
            if (isMajorForeignCentralBank(text)) {
                return new TierInfo(NewsRadarDTO.TIER_L2, "L2 海外主要央行");
            }
            if (foreignCb) {
                return new TierInfo(NewsRadarDTO.TIER_L3, "L3 海外央行快讯");
            }
        }

        if (containsAny(text, POLICY_LONG_WORDS)) {
            if (foreignDomestic && !containsAny(text, "美联储", "关税", "出口管制", "制裁")) {
                return new TierInfo(NewsRadarDTO.TIER_L3, "L3 海外宏观快讯");
            }
            return new TierInfo(NewsRadarDTO.TIER_L1, "L1 重磅政策");
        }
        // 国家部委联合发布的产业标准体系/建设指南/发展规划/实施方案：归 L1 产业政策（7 天有效）
        if (!foreignDomestic && !foreignCb
                && containsAny(text, MINISTRY_POLICY_ACTORS)
                && containsAny(text, MINISTRY_POLICY_DOCS)) {
            return new TierInfo(NewsRadarDTO.TIER_L1, "L1 产业政策");
        }
        if ((text.contains("亿元") || text.contains("万亿"))
                && containsAny(text, "投资", "订单", "增持", "回购", "补贴", "融资", "分红")
                && !containsAny(text, "收评", "午评", "两市成交")) {
            return new TierInfo(NewsRadarDTO.TIER_L1, "L1 硬核资金");
        }
        // 产业商业化里程碑事件（如人形机器人进厂部署、400 台真机集中训练、Robotaxi 开启运营、固态电池量产等）
        if (!containsAny(safeTitle, SHORT_TAPE_WORDS)
                && containsAny(text, INDUSTRY_MILESTONE_WORDS)
                && containsAny(text, INDUSTRY_TECH_ANCHORS)) {
            return new TierInfo(NewsRadarDTO.TIER_L2, "L2 产业商业化");
        }
        if (containsAny(text, DATA_EVENT_WORDS) || (tags != null && (tags.contains("宏观") || tags.contains("焦点")))) {
            return new TierInfo(NewsRadarDTO.TIER_L2, "L2 行业与数据");
        }
        return new TierInfo(NewsRadarDTO.TIER_L3, "L3 实时快讯");
    }

    private static BasePolarity detectBasePolarity(String text) {
        int pos = 0, neg = 0;
        List<String> posHits = new ArrayList<>();
        List<String> negHits = new ArrayList<>();
        for (String w : POSITIVE_WORDS) {
            if ("走强".equals(w) && isOnlyDollarOrYieldStrong(text)) {
                continue;
            }
            if (containsUnnegated(text, w)) {
                pos++;
                if (posHits.size() < 3) posHits.add(w);
            }
        }
        for (String w : NEGATIVE_WORDS) {
            if ("加息".equals(w) && !hasNonPricedInUnnegatedOccurrence(text, "加息")) {
                continue;
            }
            if (containsUnnegated(text, w)) {
                neg++;
                if (negHits.size() < 3) negHits.add(w);
            }
        }
        if (pos > 0 && neg > 0 && Math.abs(pos - neg) <= 1 && (pos + neg) >= 3) {
            return new BasePolarity(NewsRadarDTO.POLARITY_MIXED, "多空交织", 0,
                    "同时触发正面词（" + String.join("、", posHits) + "）与压制词（" + String.join("、", negHits) + "）");
        }
        if (pos > neg) {
            return new BasePolarity(NewsRadarDTO.POLARITY_BULLISH, "利好", pos - neg,
                    "偏暖信号：" + String.join("、", posHits));
        }
        if (neg > pos) {
            return new BasePolarity(NewsRadarDTO.POLARITY_BEARISH, "利空", pos - neg,
                    "偏空扰动：" + String.join("、", negHits));
        }
        return new BasePolarity(NewsRadarDTO.POLARITY_NEUTRAL, "中性", 0, "客观资讯披露，暂无单边情绪倾向");
    }

    /** 针对多事件聚合稿件的逐标的局部子句定向评估：每只 ETF 仅依据包含自身关键词的句子判定方向，严禁全篇广播。 */
    private static ImpactAnalysisResult mapRoundupImpacts(
            String safeTitle,
            String safeContent,
            boolean foreignDomestic,
            List<String> stockCodeHints) {
        String text = safeTitle + "\n" + safeContent;
        String[] clauses = CLAUSE_SPLIT_PATTERN.split(text);
        Map<String, ImpactTarget> byCode = new LinkedHashMap<>();
        boolean globalTechLeaderEvent = containsAny(text, GLOBAL_TECH_LEADER_ANCHORS);

        for (TargetSpec spec : TARGET_CATALOG) {
            if (foreignDomestic
                    && !GLOBAL_PRICED_CODES.contains(spec.code())
                    && !(globalTechLeaderEvent && GLOBAL_TECH_MAPPED_CODES.contains(spec.code()))) {
                continue;
            }
            if (isExcludedForTarget(spec.code(), safeTitle, safeContent)) {
                continue;
            }
            String firstTrigger = null;
            StringBuilder localCtx = new StringBuilder();
            int hitClauses = 0;
            for (String clause : clauses) {
                if (clause == null || clause.isBlank()) continue;
                String kw = firstMatchedKeyword(clause, spec.directKeywords());
                if (kw != null) {
                    if (firstTrigger == null) firstTrigger = kw;
                    hitClauses++;
                    localCtx.append(clause).append("。");
                }
            }
            boolean codeHintHit = stockCodeHints != null && (stockCodeHints.contains(spec.code())
                    || spec.aliasCodes().stream().anyMatch(stockCodeHints::contains));
            if (firstTrigger == null && !codeHintHit) continue;

            String trigger = firstTrigger != null ? firstTrigger : spec.code();
            String dir = detectClauseDirection(localCtx.toString());
            int rel = !NewsRadarDTO.POLARITY_NEUTRAL.equals(dir)
                    ? Math.min(88, 80 + hitClauses * 2)
                    : 74;
            String reason = switch (dir) {
                case NewsRadarDTO.POLARITY_BULLISH -> "要闻分句涉及「" + trigger + "」且局部走势/表述偏暖";
                case NewsRadarDTO.POLARITY_BEARISH -> "要闻分句涉及「" + trigger + "」且局部走势/表述偏弱";
                default -> "要闻汇总提及「" + trigger + "」，多空信息并存待细看";
            };
            putImpact(byCode, spec.code(), dir, reason, rel);
        }

        List<ImpactTarget> sorted = byCode.values().stream()
                .sorted(Comparator.comparingInt(ImpactTarget::relevanceScore).reversed())
                .limit(6)
                .toList();
        return new ImpactAnalysisResult(sorted, true, "多事件聚合要闻：已按分句独立研判各标的，未套用全篇单一方向");
    }

    /** 局部子句极性判定（优先识别显式行情涨跌幅，其次使用无歧义词典）。 */
    private static String detectClauseDirection(String clauseText) {
        if (clauseText == null || clauseText.isBlank()) return NewsRadarDTO.POLARITY_NEUTRAL;
        int gain = countRegexMatches(EXPLICIT_GAIN_PATTERN, clauseText);
        int drop = countRegexMatches(EXPLICIT_DROP_PATTERN, clauseText);
        if (gain > 0 || drop > 0) {
            if (gain > drop) return NewsRadarDTO.POLARITY_BULLISH;
            if (drop > gain) return NewsRadarDTO.POLARITY_BEARISH;
            return NewsRadarDTO.POLARITY_NEUTRAL;
        }
        BasePolarity bp = detectBasePolarity(clauseText);
        if (NewsRadarDTO.POLARITY_BULLISH.equals(bp.polarity())) return NewsRadarDTO.POLARITY_BULLISH;
        if (NewsRadarDTO.POLARITY_BEARISH.equals(bp.polarity())) return NewsRadarDTO.POLARITY_BEARISH;
        return NewsRadarDTO.POLARITY_NEUTRAL;
    }

    private static int countRegexMatches(Pattern pattern, String text) {
        int count = 0;
        Matcher m = pattern.matcher(text);
        while (m.find()) count++;
        return count;
    }

    private static ImpactAnalysisResult mapImpactsDetailed(
            String title,
            String content,
            String tier,
            BasePolarity basePol,
            List<String> stockCodeHints,
            boolean roundup) {

        String safeTitle = title == null ? "" : title;
        String safeContent = content == null ? "" : content;
        String text = safeTitle + "\n" + safeContent;

        // 若属于硬噪音，直接不贴任何行业 ETF 标签
        if (isHardNoise(safeTitle, safeContent)) {
            return new ImpactAnalysisResult(List.of(), false, null);
        }

        boolean foreignDomestic = isForeignDomesticContext(safeTitle, safeContent);

        // 0. 多事件聚合早晚报/要闻汇总：走严格分句归因，绝不全局广播
        if (roundup) {
            return mapRoundupImpacts(safeTitle, safeContent, foreignDomestic, stockCodeHints);
        }

        Map<String, ImpactTarget> byCode = new LinkedHashMap<>();
        boolean isMacroStrong = NewsRadarDTO.TIER_L1.equals(tier) || NewsRadarDTO.TIER_L2.equals(tier);
        boolean conservativeNeutral = false;
        String neutralReason = null;

        // 1. 跨资产专项规则优先（升级：全面引入分句否定校验、Price-in 已计价排除与双重反转识别）
        boolean fedHawk = hasEffectiveFedHawkish(safeTitle, safeContent);
        boolean fedDove = containsAnyUnnegated(text, FED_DOVISH);
        boolean safeUp = containsAnyUnnegated(text, SAFE_HAVEN_UP);
        boolean safeDown = containsAnyUnnegated(text, SAFE_HAVEN_DOWN);
        boolean exportCtrlMentioned = containsAny(text, EXPORT_CONTROL);
        boolean exportCtrlTitleNegated = containsAny(safeTitle, EXPORT_CONTROL)
                && !containsAnyUnnegated(safeTitle, EXPORT_CONTROL);
        boolean exportCtrlActive = !exportCtrlTitleNegated && containsAnyUnnegated(text, EXPORT_CONTROL);
        boolean exportCtrlDoubleReversal = exportCtrlMentioned && !exportCtrlActive
                && containsAny(text, DOUBLE_REVERSAL_EFFECTIVE_WORDS);
        boolean exportCtrlNegated = exportCtrlMentioned && !exportCtrlActive && !exportCtrlDoubleReversal;
        boolean selfRel = containsAnyUnnegated(text, SELF_RELIANCE);
        boolean pigUp = containsAnyUnnegated(text, PIG_UP);
        boolean pigDown = containsAnyUnnegated(text, PIG_DOWN);
        boolean pharmaBear = containsAnyUnnegated(text, PHARMA_BEAR);
        boolean pharmaBull = containsAnyUnnegated(text, PHARMA_BULL);

        if (safeUp && !safeDown) {
            putImpact(byCode, "518880", NewsRadarDTO.POLARITY_BULLISH, "避险需求/购金催化支撑金价", 92);
            if (!foreignDomestic && containsAny(text, "地缘", "战争", "袭击", "军事", "国防")) {
                putImpact(byCode, "512660", NewsRadarDTO.POLARITY_BULLISH, "地缘扰动升温提振国防军工关注度", 80);
            }
            if (containsAny(text, "原油", "油价", "中东", "红海", "霍尔木兹", "石油")) {
                putImpact(byCode, "159981", NewsRadarDTO.POLARITY_BULLISH, "供给担忧推动原油与能化走强", 82);
            }
        } else if (safeDown && !safeUp) {
            putImpact(byCode, "518880", NewsRadarDTO.POLARITY_BEARISH, "避险情绪降温或购金放缓压制金价", 88);
        }

        if (fedHawk && !fedDove) {
            putImpact(byCode, "518880", NewsRadarDTO.POLARITY_BEARISH, "鹰派/强美元预期压制黄金定价", 86);
            putImpact(byCode, "513100", NewsRadarDTO.POLARITY_BEARISH, "高利率预期压制美股成长估值", 86);
            putImpact(byCode, "513500", NewsRadarDTO.POLARITY_BEARISH, "利率高位预期对美股大盘形成估值约束", 80);
            putImpact(byCode, "513180", NewsRadarDTO.POLARITY_BEARISH, "海外流动性预期收紧压制港股科技", 78);
        } else if (fedDove && !fedHawk && containsAny(text, "美联储", "美元", "美债", "美国")) {
            putImpact(byCode, "518880", NewsRadarDTO.POLARITY_BULLISH, "降息与弱美元预期利好黄金", 86);
            putImpact(byCode, "513100", NewsRadarDTO.POLARITY_BULLISH, "宽松预期改善美股科技估值", 86);
            putImpact(byCode, "513500", NewsRadarDTO.POLARITY_BULLISH, "降息预期提振美股大盘风险偏好", 80);
            putImpact(byCode, "513180", NewsRadarDTO.POLARITY_BULLISH, "全球流动性改善利好港股外资回流", 78);
        }

        if (exportCtrlMentioned && containsAny(text, "芯片", "半导体", "光刻机", "算力", "GPU")) {
            if (exportCtrlDoubleReversal) {
                // 双重反转（如拒绝签署但允许自动生效）：严禁草率判单边，标为中性观察待 AI 精标拆解多空
                putImpact(byCode, "512480", NewsRadarDTO.POLARITY_NEUTRAL,
                        "涉华芯片管制现双重反转（拒签但允许自动生效），短期扰动与国产替代逻辑交织", 92);
                putImpact(byCode, "588000", NewsRadarDTO.POLARITY_NEUTRAL,
                        "外部芯片法案推进存在博弈，硬科技影响待结合细则观察", 84);
                conservativeNeutral = true;
                neutralReason = "涉华芯片管制出现双重反转（拒签但允许自动生效），多空传导复杂，待 AI 精标细化";
            } else if (exportCtrlNegated) {
                // 明确不签/取消/放弃出口限制：绝不可反判为利空半导体！
                putImpact(byCode, "512480", NewsRadarDTO.POLARITY_NEUTRAL,
                        "外部涉华芯片限制预期缓和（拒签/不签署表态），风险压制缓解待观察落地", 90);
                if (containsAny(text, "科创", "自主可控", "AI芯片", "人工智能")) {
                    putImpact(byCode, "588000", NewsRadarDTO.POLARITY_NEUTRAL,
                            "外部芯片限制担忧边际缓和，硬科技情绪影响待结合后续动向观察", 82);
                }
                conservativeNeutral = true;
                neutralReason = "外部芯片管制遭到明确否决/不签署表态，未形成单边利空冲击";
            } else if (exportCtrlActive) {
                if (selfRel) {
                    putImpact(byCode, "512480", NewsRadarDTO.POLARITY_BULLISH, "外部管制加速国产替代与自主可控逻辑", 90);
                    putImpact(byCode, "588000", NewsRadarDTO.POLARITY_BULLISH, "硬科技自主可控催化升温", 82);
                } else {
                    putImpact(byCode, "512480", NewsRadarDTO.POLARITY_BEARISH, "外部出口管制带来产业链短期扰动", 86);
                }
                if (containsAny(text, "英伟达", "美股", "AMD", "博通")) {
                    putImpact(byCode, "513100", NewsRadarDTO.POLARITY_BEARISH, "美股芯片龙头海外需求预期承压", 80);
                }
            }
        }

        if (!foreignDomestic) {
            if (pigUp && !pigDown) {
                putImpact(byCode, "159865", NewsRadarDTO.POLARITY_BULLISH, "猪价回暖/产能去化改善养殖盈利", 90);
            } else if (pigDown && !pigUp) {
                putImpact(byCode, "159865", NewsRadarDTO.POLARITY_BEARISH, "猪价承压或供给偏松压制养殖利润", 88);
            }

            if (containsAny(text, "医药", "医疗", "医保", "集采", "创新药")) {
                if (pharmaBear && !pharmaBull) {
                    putImpact(byCode, "159847", NewsRadarDTO.POLARITY_BEARISH, "集采或控费政策短期压制盈利预期", 86);
                } else if (pharmaBull && !pharmaBear) {
                    putImpact(byCode, "159847", NewsRadarDTO.POLARITY_BULLISH, "创新药支付端或审批政策持续向好", 86);
                }
            }
        }

        // 2. 扫描全量核心 ETF 标的字典（标题核心优先 + 正文频次门槛 + 国别主体隔离 + 场景排除）
        boolean globalTechLeaderEvent = containsAny(text, GLOBAL_TECH_LEADER_ANCHORS);
        for (TargetSpec spec : TARGET_CATALOG) {
            if (byCode.containsKey(spec.code())) continue;

            // 纯海外非中资本土事件（如韩国乐天、日本全日空）禁止误贴中国本土行业/宽基/中概 ETF；
            // 但全球硬科技标杆龙头突破（如 Figure/OpenAI/英伟达/SpaceX/ASML）允许跨市场映射到对应科技赛道
            if (foreignDomestic
                    && !GLOBAL_PRICED_CODES.contains(spec.code())
                    && !(globalTechLeaderEvent && GLOBAL_TECH_MAPPED_CODES.contains(spec.code()))) {
                continue;
            }
            // 专项场景负向排除（如海缆标准决议不贴卫星ETF、纯数学手稿不贴AI ETF、消费投诉不贴消费ETF）
            if (isExcludedForTarget(spec.code(), safeTitle, safeContent)) {
                continue;
            }

            String titleHit = firstMatchedKeyword(safeTitle, spec.directKeywords());
            boolean codeHintHit = stockCodeHints != null && (stockCodeHints.contains(spec.code())
                    || spec.aliasCodes().stream().anyMatch(stockCodeHints::contains));

            String bodyHit = null;
            int bodySignalStrength = 0;
            if (titleHit == null && !codeHintHit) {
                BodyHit bh = matchBodyDirectKeywords(safeContent, spec.directKeywords());
                bodyHit = bh.firstKeyword();
                bodySignalStrength = bh.signalStrength();
            }

            // 仅正文偶尔顺带提 1 次宽泛词且非 L1/L2 时，不贴标签，杜绝误关联
            boolean validBodyHit = bodyHit != null && (bodySignalStrength >= 2 || isMacroStrong);
            // 若命中了已计价加息（如铝价研报背景段提“已充分计量加息”），不因正文顺带提“加息”触发海外/黄金 macroKeywords 误映射
            String macroHit = (titleHit == null && !codeHintHit && !validBodyHit && isMacroStrong && !foreignDomestic)
                    ? firstEffectiveMacroKeyword(safeTitle, safeContent, spec.macroKeywords()) : null;

            if (titleHit == null && !codeHintHit && !validBodyHit && macroHit == null) continue;

            int rel;
            String trigger;
            boolean direct;
            if (titleHit != null) {
                rel = 90;
                trigger = titleHit;
                direct = true;
            } else if (codeHintHit) {
                rel = 86;
                trigger = spec.code();
                direct = true;
            } else if (validBodyHit) {
                rel = bodySignalStrength >= 2 ? 82 : 76;
                trigger = bodyHit;
                direct = true;
            } else {
                rel = 74;
                trigger = macroHit;
                direct = false;
            }

            String dir = conservativeNeutral || NewsRadarDTO.POLARITY_MIXED.equals(basePol.polarity())
                    ? NewsRadarDTO.POLARITY_NEUTRAL : basePol.polarity();
            String reason = buildImpactReason(spec, dir, trigger, direct);
            putImpact(byCode, spec.code(), dir, reason, rel);
        }

        List<ImpactTarget> sorted = byCode.values().stream()
                .sorted(Comparator.comparingInt(ImpactTarget::relevanceScore).reversed())
                .limit(6)
                .toList();
        return new ImpactAnalysisResult(sorted, conservativeNeutral, neutralReason);
    }

    /** 判断是否存在真实有效的美联储鹰派/加息冲击（排除否定修饰及“已充分计价/落地走出右侧”背景提及）。 */
    private static boolean hasEffectiveFedHawkish(String title, String content) {
        String text = (title == null ? "" : title) + "\n" + (content == null ? "" : content);
        for (String kw : FED_HAWKISH) {
            if (hasNonPricedInUnnegatedOccurrence(text, kw)) {
                return true;
            }
        }
        return false;
    }

    /** 过滤宏观看板关键词：排除被否定或处于已计价背景中的“加息”误触发海外宽基/黄金映射。 */
    private static String firstEffectiveMacroKeyword(String title, String content, List<String> macroKeywords) {
        if (macroKeywords == null || macroKeywords.isEmpty()) return null;
        String text = (title == null ? "" : title) + "\n" + (content == null ? "" : content);
        for (String kw : macroKeywords) {
            if (kw == null || kw.isEmpty()) continue;
            if ("加息".equals(kw) && !hasNonPricedInUnnegatedOccurrence(text, kw)) {
                continue;
            }
            if (countKeywordMatches(text, kw) > 0) {
                return kw;
            }
        }
        return null;
    }

    /** 判断文本中“走强”是否全部被“美元/美债收益率”修饰（美元走强属于鹰派压制，不应算 A 股/黄金正向词）。 */
    private static boolean isOnlyDollarOrYieldStrong(String text) {
        if (text == null || text.isEmpty()) return false;
        int from = 0;
        boolean foundAny = false;
        while (from <= text.length() - 2) {
            int idx = text.indexOf("走强", from);
            if (idx < 0) break;
            foundAny = true;
            String prefix = text.substring(Math.max(0, idx - 6), idx);
            if (!prefix.contains("美元") && !prefix.contains("美债")) {
                return false;
            }
            from = idx + 2;
        }
        return foundAny;
    }

    /** 检查关键词是否存在至少一处“未被否定，且所在子句未出现 Price-in/已计价/利空出尽”的实质出现。 */
    private static boolean hasNonPricedInUnnegatedOccurrence(String text, String keyword) {
        if (text == null || keyword == null || keyword.isEmpty()) return false;
        String[] clauses = CLAUSE_SPLIT_PATTERN.split(text);
        for (String clause : clauses) {
            if (clause == null || !clause.contains(keyword)) continue;
            if (!containsUnnegated(clause, keyword)) continue;
            if (containsAny(clause, HAWKISH_PRICED_IN_WORDS)) continue;
            return true;
        }
        return false;
    }

    private record BodyHit(String firstKeyword, int signalStrength) {}

    /** 检测是否为纯海外本土非中资事件（标题含具体外国地名/主体且全文无任何中国/中资锚点）。 */
    public static boolean isForeignDomesticContext(String title, String content) {
        String safeTitle = title == null ? "" : title;
        String safeContent = content == null ? "" : content;
        if (!containsAny(safeTitle, FOREIGN_COUNTRY_WORDS) && !containsAny(safeTitle, FOREIGN_CENTRAL_BANK_WORDS)) {
            return false;
        }
        String combined = safeTitle + "\n" + safeContent;
        return !containsAny(combined, CHINA_ANCHOR_WORDS);
    }

    /** 检测新闻主角是否为外国央行（如泰国/韩国/日本/欧洲/英国等央行，且不涉中国央行或美联储）。 */
    public static boolean isForeignCentralBank(String title, String content) {
        String safeTitle = title == null ? "" : title;
        String safeContent = content == null ? "" : content;
        String combined = safeTitle + "\n" + safeContent;
        if (containsAny(combined, CHINA_CENTRAL_BANK_ANCHORS) || containsAny(combined, "美联储")) {
            return false;
        }
        if (containsAny(safeTitle, FOREIGN_CENTRAL_BANK_WORDS)) {
            return true;
        }
        if (containsAny(safeTitle, FOREIGN_COUNTRY_WORDS)
                && containsAny(safeTitle, "央行", "降息", "加息", "基准利率", "货币政策", "利率决议")) {
            return true;
        }
        return containsAny(safeContent, FOREIGN_CENTRAL_BANK_WORDS) && !containsAny(safeTitle, CHINA_ANCHOR_WORDS);
    }

    /** 检测是否涉及欧/日/英等海外主要发达经济体央行。 */
    public static boolean isMajorForeignCentralBank(String text) {
        return containsAny(text, MAJOR_FOREIGN_CENTRAL_BANK_WORDS);
    }

    /** 针对易误伤 ETF 的专项场景排除。 */
    public static boolean isExcludedForTarget(String targetCode, String title, String content) {
        String combined = (title == null ? "" : title) + "\n" + (content == null ? "" : content);
        return switch (targetCode) {
            case "159206" -> // 国际海缆/气象/电视新闻顺带提了“卫星”，标题非航天卫星主角时排除
                    containsAny(title, "海缆", "海底光缆", "气象", "广播电视", "导航失灵")
                            && !containsAny(title, "卫星", "航天", "火箭", "星链", "星座");
            case "562500" -> // 扫地机器人家电促销或聊天/客服/营销水帖排除
                    containsAny(combined, "扫地机器人", "客服机器人", "外呼机器人", "电销机器人", "聊天机器人骗局")
                            && !containsAny(combined, "人形机器人", "具身智能", "工业机器人", "宇树", "Figure", "Optimus", "减速器", "灵巧手");
            case "515070" -> // 纯数学猜想/学术手稿非商业化算力事件排除
                    containsAny(combined, "黎曼猜想", "数学猜想", "手稿")
                            && !containsAny(combined, "算力", "芯片", "融资", "上市", "商业化", "业绩", "订单");
            case "159672" -> // 消费者投诉/信息泄露/体育整顿非消费基本面排除
                    containsAny(combined, "消费者信息", "消费投诉", "会员信息", "体育局", "假赌黑", "饭圈", "科普要闻")
                            && !containsAny(combined, "促消费", "扩内需", "社零", "白酒", "以旧换新", "消费股");
            case "159869" -> // 政治/博弈类“游戏规则/零和游戏”排除
                    containsAny(combined, "零和游戏", "政治游戏", "数字游戏")
                            && !containsAny(combined, "版号", "网游", "手游", "电竞", "游戏公司", "游戏股");
            default -> false;
        };
    }

    /** 检查正文中的直接关键词命中强度：统计命中的不同关键词数与出现次数，过滤正文顺带一提的弱相关。 */
    private static BodyHit matchBodyDirectKeywords(String body, List<String> keywords) {
        if (body == null || body.isBlank() || keywords == null || keywords.isEmpty()) {
            return new BodyHit(null, 0);
        }
        String first = null;
        int distinctHits = 0;
        int totalOccurrences = 0;
        for (String kw : keywords) {
            if (kw == null || kw.isEmpty()) continue;
            int cnt = countKeywordMatches(body, kw);
            if (cnt > 0) {
                if (first == null) first = kw;
                distinctHits++;
                totalOccurrences += cnt;
            }
        }
        int strength = Math.max(distinctHits, totalOccurrences);
        return new BodyHit(first, strength);
    }

    /** 关键词精准匹配：对纯 ASCII 英文/数字词（如 AI、CPO、GPU、5G）实施词边界校验，避免英文单词内部误命中。 */
    private static String firstMatchedKeyword(String text, List<String> keywords) {
        if (text == null || text.isEmpty() || keywords == null) return null;
        for (String kw : keywords) {
            if (kw != null && !kw.isEmpty() && countKeywordMatches(text, kw) > 0) {
                return kw;
            }
        }
        return null;
    }

    public static int countKeywordMatches(String text, String keyword) {
        if (text == null || keyword == null || keyword.isEmpty()) return 0;
        boolean asciiWord = isAsciiAlphaNum(keyword);
        int count = 0;
        int from = 0;
        int len = keyword.length();
        while (from <= text.length() - len) {
            int idx = text.indexOf(keyword, from);
            if (idx < 0) break;
            boolean ok = true;
            if (asciiWord) {
                if (idx > 0 && isAsciiLetterOrDigit(text.charAt(idx - 1))) ok = false;
                int after = idx + len;
                if (ok && after < text.length() && isAsciiLetterOrDigit(text.charAt(after))) ok = false;
            }
            if (ok) count++;
            from = idx + len;
        }
        return count;
    }

    private static boolean isAsciiAlphaNum(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (!isAsciiLetterOrDigit(s.charAt(i))) return false;
        }
        return !s.isEmpty();
    }

    private static boolean isAsciiLetterOrDigit(char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9');
    }

    private static void putImpact(Map<String, ImpactTarget> map, String code, String direction, String reason, int relevance) {
        TargetSpec spec = BY_CODE.get(code);
        if (spec == null) return;
        String dirLabel = switch (direction) {
            case NewsRadarDTO.POLARITY_BULLISH -> "利好";
            case NewsRadarDTO.POLARITY_BEARISH -> "利空";
            default -> "相关";
        };
        map.put(code, new ImpactTarget(spec.code(), spec.name(), spec.groupLabel(), direction, dirLabel, reason, relevance));
    }

    private static String buildImpactReason(TargetSpec spec, String dir, String trigger, boolean direct) {
        String prefix = direct ? ("直接涉及「" + trigger + "」") : ("宏观政策「" + trigger + "」传导");
        return switch (dir) {
            case NewsRadarDTO.POLARITY_BULLISH -> prefix + "，对" + spec.name() + "形成偏暖催化";
            case NewsRadarDTO.POLARITY_BEARISH -> prefix + "，对" + spec.name() + "带来偏空压制";
            default -> prefix + "，与" + spec.name() + "相关，建议结合盘面观察";
        };
    }

    private static OverallPolarity resolveOverallPolarity(
            BasePolarity base,
            List<ImpactTarget> impacts,
            boolean conservativeNeutral,
            String neutralReason) {
        long bull = impacts.stream().filter(i -> NewsRadarDTO.POLARITY_BULLISH.equals(i.direction())).count();
        long bear = impacts.stream().filter(i -> NewsRadarDTO.POLARITY_BEARISH.equals(i.direction())).count();
        if (bull > 0 && bear > 0) {
            return new OverallPolarity(NewsRadarDTO.POLARITY_MIXED, "多空交织",
                    "跨板块分化：同时对部分标的利好、对另一部分标的利空");
        }
        if (bull > 0) {
            return new OverallPolarity(NewsRadarDTO.POLARITY_BULLISH, "利好", base.reason());
        }
        if (bear > 0) {
            return new OverallPolarity(NewsRadarDTO.POLARITY_BEARISH, "利空", base.reason());
        }
        if (conservativeNeutral) {
            return new OverallPolarity(NewsRadarDTO.POLARITY_NEUTRAL, "中性",
                    neutralReason != null ? neutralReason : "复杂/多空交织资讯，保持中性观察待 AI 精标");
        }
        return new OverallPolarity(base.polarity(), base.label(), base.reason());
    }

    private static ValidityInfo resolveValidity(
            String title,
            String text,
            String tier,
            boolean sourceImportant,
            boolean hasTargets,
            boolean roundup) {
        if (roundup) {
            return new ValidityInfo(12, "早晚报/要闻汇总（12h）");
        }
        if (containsAny(title, SHORT_TAPE_WORDS) || containsAny(text, SHORT_TAPE_WORDS)) {
            return new ValidityInfo(12, "盘面短时效（12h）");
        }
        if (NewsRadarDTO.TIER_L1.equals(tier) && (containsAny(text,
                "政治局", "国务院", "国常会", "经济工作会议", "降准", "降息", "特别国债",
                "平准", "类平准", "汇金", "大基金", "关税", "五年规划", "行动方案",
                "标准体系", "建设指南", "产业发展规划", "专项规划", "实施方案", "发展纲要",
                "若干政策", "若干措施", "九部门", "八部门", "七部门", "六部门", "五部门")
                || (containsAny(text, MINISTRY_POLICY_ACTORS) && containsAny(text, MINISTRY_POLICY_DOCS)))) {
            return new ValidityInfo(168, "政策中期有效（7天）");
        }
        if (NewsRadarDTO.TIER_L1.equals(tier)) {
            return new ValidityInfo(72, "宏观重磅有效（3天）");
        }
        if (NewsRadarDTO.TIER_L2.equals(tier)) {
            return new ValidityInfo(48, "数据/行业有效（48h）");
        }
        if (sourceImportant || hasTargets) {
            return new ValidityInfo(24, "热点催化有效（24h）");
        }
        return new ValidityInfo(12, "常规快讯（12h）");
    }

    private static int computeImportanceScore(
            String tier,
            boolean sourceImportant,
            String polarity,
            List<ImpactTarget> impacts,
            int validityHours,
            boolean industryMilestone,
            boolean roundup) {
        int score = switch (tier) {
            case NewsRadarDTO.TIER_L1 -> 56;
            case NewsRadarDTO.TIER_L2 -> 38;
            default -> 20;
        };
        if (sourceImportant) score += 16;
        if (industryMilestone) score += 10;
        if (!NewsRadarDTO.POLARITY_NEUTRAL.equals(polarity)) score += 12;
        if (!impacts.isEmpty()) score += Math.min(12, 6 + impacts.size() * 2);
        if (validityHours >= 72) score += 8;
        if (roundup) {
            // 聚合早晚报限顶 63 分：可进入 AI 精标候选池，但不会压过真正单事件 L1 政策霸占核心精选顶部
            return Math.min(63, score);
        }
        return Math.min(100, score);
    }

    private static List<String> sanitizeWatchKeywords(Set<String> watchedKeywords) {
        if (watchedKeywords == null || watchedKeywords.isEmpty()) return List.of();
        List<String> out = new ArrayList<>();
        for (String kw : watchedKeywords) {
            if (kw == null) continue;
            String s = kw.trim();
            if (s.length() >= 2 && s.length() <= 30) out.add(s);
        }
        return out;
    }

    private static List<String> matchWatchedKeywords(String title, String content, List<String> watchedKeywords) {
        if (watchedKeywords == null || watchedKeywords.isEmpty()) return List.of();
        String combinedLower = ((title == null ? "" : title) + "\n" + (content == null ? "" : content))
                .toLowerCase(Locale.ROOT);
        List<String> hits = new ArrayList<>();
        for (String kw : watchedKeywords) {
            if (combinedLower.contains(kw.toLowerCase(Locale.ROOT))) {
                hits.add(kw);
                if (hits.size() >= 2) break;
            }
        }
        return hits;
    }

    private static AnalyzedNews boostForWatchedKeywords(AnalyzedNews base, List<String> watchHits) {
        List<String> mergedTags = new ArrayList<>(base.rawTags() == null ? List.of() : base.rawTags());
        for (String kw : watchHits) {
            String tag = "监控词:" + kw;
            if (!mergedTags.contains(tag)) mergedTags.add(tag);
        }
        int boostedScore = Math.min(100, Math.max(base.importanceScore() + 14, 64));
        int validHours = Math.max(base.validityHours(), 48);
        LocalDateTime validUntil = base.publishedAt().plusHours(validHours);
        String validLabel = validHours > base.validityHours() ? "关注主题有效（48h）" : base.validityLabel();
        return new AnalyzedNews(
                base.fingerprint(), base.title(), base.content(), base.source(), base.corroboratedSources(),
                base.url(), base.publishedAt(), base.publishDate(),
                base.tier(), base.tierLabel(), boostedScore, base.sourceImportant(),
                base.polarity(), base.polarityLabel(), base.polarityReason(),
                validHours, validUntil, validLabel,
                base.impacts(), base.targetCodesCsv(), List.copyOf(mergedTags),
                base.aiRefined(), base.aiNote(), base.stockCodes(), base.leadEtfCode(),
                base.t1ReturnPct(), base.t3ReturnPct());
    }

    private static String buildValidityBadge(LocalDateTime validUntil, LocalDateTime now) {
        if (validUntil == null) return "常规资讯";
        if (now.isAfter(validUntil)) return "已过时效";
        Duration rem = Duration.between(now, validUntil);
        long hours = rem.toHours();
        if (hours >= 48) {
            return "生效中 · 剩 " + (hours / 24) + " 天";
        }
        if (hours >= 1) {
            return "生效中 · 剩 " + hours + "h";
        }
        long mins = Math.max(1, rem.toMinutes());
        return "生效中 · 剩 " + mins + "m";
    }

    private static String formatTimeAgo(LocalDateTime publishedAt, LocalDateTime now) {
        if (publishedAt == null) return "";
        if (publishedAt.isAfter(now)) return "刚刚";
        Duration d = Duration.between(publishedAt, now);
        long mins = d.toMinutes();
        if (mins < 2) return "刚刚";
        if (mins < 60) return mins + " 分钟前";
        long hours = d.toHours();
        if (hours < 24 && publishedAt.toLocalDate().equals(now.toLocalDate())) {
            return hours + " 小时前";
        }
        if (publishedAt.toLocalDate().equals(now.toLocalDate().minusDays(1))) {
            return "昨天 " + publishedAt.format(HM_FMT);
        }
        return publishedAt.format(DT_FMT);
    }

    private static TitleBody extractTitleAndContent(String rawTitle, String rawContent) {
        String cleanTitle = cleanHtml(rawTitle);
        String cleanBody = cleanHtml(rawContent);
        if (cleanBody.isEmpty()) cleanBody = cleanTitle;

        String candidate = !cleanTitle.isEmpty() && cleanTitle.startsWith("【") ? cleanTitle : cleanBody;
        Matcher m = BRACKET_HEAD.matcher(candidate);
        if (m.matches()) {
            String head = m.group(1).trim();
            String rest = m.group(2).trim();
            String full = rest.isEmpty() ? head : ("【" + head + "】\n" + rest);
            if (cleanBody.length() > full.length()) full = cleanBody;
            return new TitleBody(head, full);
        }
        if (!cleanTitle.isEmpty() && !cleanTitle.equals(cleanBody)) {
            return new TitleBody(truncate(cleanTitle, 90), cleanBody);
        }
        int cut = firstSentenceEnd(cleanBody);
        String derived = (cut > 6 && cut <= 80) ? cleanBody.substring(0, cut).trim() : truncate(cleanBody, 68);
        return new TitleBody(derived, cleanBody);
    }

    private static String cleanHtml(String html) {
        if (html == null || html.isBlank()) return "";
        String s = html.replaceAll("(?i)<br\\s*/?>", "\n").replaceAll("(?i)</p>", "\n");
        s = HTML_TAG.matcher(s).replaceAll("");
        s = s.replace("&nbsp;", " ").replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&#39;", "'").replace("&amp;", "&");
        s = MULTI_SPACE.matcher(s).replaceAll(" ");
        s = MULTI_NL.matcher(s).replaceAll("\n\n");
        return s.strip();
    }

    private static int firstSentenceEnd(String text) {
        for (int i = 0; i < Math.min(text.length(), 82); i++) {
            char c = text.charAt(i);
            if (c == '。' || c == '！' || c == '？' || c == '；' || c == '\n') return i;
        }
        return -1;
    }

    /** 跨事件实体锚点表（用于同事件聚类，将不同媒体改写标题的同一突发事件合并为 1 条多源印证卡片）。 */
    private static final List<String> EVENT_ENTITY_ANCHORS = List.of(
            "特朗普", "拜登", "美联储", "鲍威尔", "普京", "泽连斯基", "乌克兰", "俄罗斯", "伊朗", "以色列", "中东",
            "中国央行", "人民银行", "央行", "国务院", "政治局", "国常会", "财政部", "证监会", "发改委", "工信部", "商务部",
            "日本央行", "欧洲央行", "英国央行", "韩国央行", "泰国央行",
            "英伟达", "特斯拉", "苹果", "微软", "谷歌", "亚马逊", "华为", "中芯国际", "寒武纪",
            "比亚迪", "宁德时代", "茅台", "腾讯", "阿里巴巴", "小米", "美团", "拼多多", "宇树", "Figure", "OpenAI", "DeepSeek",
            "芯片管制", "法案", "关税", "降准", "降息", "加息", "逆回购", "非农", "通胀", "CPI", "PPI", "PMI", "GDP", "LPR",
            "半导体", "芯片", "光刻机", "人形机器人", "机器人", "黄金", "金价", "原油", "油价", "铜价", "铝价",
            "生猪", "猪价", "集采", "创新药", "分红", "回购", "增持", "平准", "汇金", "不签"
    );

    /** 互斥主体词（若两条新闻分别只含不同的国家/公司/央行主体，严禁误合并为同事件）。 */
    private static final List<String> EXCLUSIVE_SUBJECTS = List.of(
            "泰国", "韩国", "日本", "英国", "欧洲", "德国", "法国", "印度", "越南", "印尼", "澳洲", "加拿大", "巴西", "俄罗斯",
            "宁德时代", "比亚迪", "特斯拉", "宇树", "Figure", "Optimus", "英伟达", "苹果", "微软", "华为", "小米", "腾讯", "阿里巴巴", "茅台", "中芯国际"
    );

    private static int findSameEventIndex(
            List<AnalyzedNews> accepted,
            List<String> keys,
            String candidateTitle,
            String candidateKey,
            LocalDateTime candidateTime) {
        for (int i = 0; i < accepted.size(); i++) {
            if (keys.get(i).equals(candidateKey)) {
                return i;
            }
            AnalyzedNews ex = accepted.get(i);
            if (isSameEvent(ex.title(), candidateTitle, ex.publishedAt(), candidateTime)) {
                return i;
            }
        }
        return -1;
    }

    /**
     * 判断两条新闻是否属于同一突发事件（兼容不同媒体改写标题，单批与跨批次入库共用）。
     */
    public static boolean isSameEvent(
            String titleA,
            String titleB,
            LocalDateTime timeA,
            LocalDateTime timeB) {
        if (titleA == null || titleB == null || titleA.isBlank() || titleB.isBlank()) return false;
        if (timeA != null && timeB != null && Math.abs(Duration.between(timeA, timeB).toHours()) > 12) {
            return false;
        }
        String normA = normalizeTitle(titleA);
        String normB = normalizeTitle(titleB);
        if (normA.isEmpty() || normB.isEmpty()) return false;
        if (normA.equals(normB)) return true;

        // 互斥主体护栏（优先于字符相似度：如「泰国央行维持基准利率不变」vs「韩国央行维持基准利率不变」绝不可误合并）
        Set<String> subjA = extractExclusiveSubjects(titleA);
        Set<String> subjB = extractExclusiveSubjects(titleB);
        if (!subjA.isEmpty() && !subjB.isEmpty()) {
            boolean sharesAny = false;
            for (String s : subjA) {
                if (subjB.contains(s)) {
                    sharesAny = true;
                    break;
                }
            }
            if (!sharesAny) return false;
        }

        double rawSim = titleSimilarity(normA, normB);
        if (isRoundupDigest(titleA, "") || isRoundupDigest(titleB, "")) {
            return rawSim >= 0.72;
        }
        if (rawSim >= 0.70) return true;

        String canonA = canonicalizeEventTitle(titleA);
        String canonB = canonicalizeEventTitle(titleB);
        if (titleSimilarity(canonA, canonB) >= 0.65) return true;

        Set<String> anchorsA = extractEventAnchors(canonA);
        Set<String> anchorsB = extractEventAnchors(canonB);
        int sharedAnchors = intersectionSize(anchorsA, anchorsB);
        if (sharedAnchors >= 3) {
            return true;
        }
        if (sharedAnchors >= 2) {
            double bigramOverlap = bigramOverlapCoeff(canonA, canonB);
            return bigramOverlap >= 0.42;
        }
        return false;
    }

    /**
     * 检测同事件后续报道是否带来了实质性新进展（例如新增“自动生效”反转信息或内容明显更完整），
     * 若为 true 则在合并时刷新标题/正文并重置 ai_refined=0 重新走 AI 精标。
     */
    public static boolean hasMaterialProgression(
            String oldTitle,
            String oldContent,
            String newTitle,
            String newContent) {
        String oldText = (oldTitle == null ? "" : oldTitle) + "\n" + (oldContent == null ? "" : oldContent);
        String newText = (newTitle == null ? "" : newTitle) + "\n" + (newContent == null ? "" : newContent);
        boolean oldHasReversal = containsAny(oldText, DOUBLE_REVERSAL_EFFECTIVE_WORDS);
        boolean newHasReversal = containsAny(newText, DOUBLE_REVERSAL_EFFECTIVE_WORDS);
        if (!oldHasReversal && newHasReversal) {
            return true;
        }
        if (oldHasReversal && !newHasReversal) {
            return false;
        }
        int oldLen = oldContent == null ? 0 : oldContent.length();
        int newLen = newContent == null ? 0 : newContent.length();
        return newLen > oldLen + 60;
    }

    private static String canonicalizeEventTitle(String title) {
        String s = title == null ? "" : title;
        s = s.replaceAll("拒绝签署|不会签署|不签署|拒签|不签", "不签")
                .replaceAll("涉华AI芯片出口管制|涉华芯片出口管制|AI芯片出口管制|芯片出口管制|出口管制|芯片管制|芯片限制|出口限制", "芯片管制")
                .replaceAll("涉华|对华|中美", "涉华")
                .replaceAll("下调存款准备金率|降准", "降准")
                .replaceAll("下调基准利率|下调政策利率|降息", "降息")
                .replaceAll("态度再反转|态度反转|最新回应|重磅|突发|快讯|速递|改口称|改口|发文称|发文|警告称|警告|表示|宣布|知情人士称|消息人士称|外媒称|据报道", "");
        return normalizeTitle(s);
    }

    private static Set<String> extractEventAnchors(String canonTitle) {
        Set<String> out = new LinkedHashSet<>();
        if (canonTitle == null || canonTitle.isEmpty()) return out;
        String lower = canonTitle.toLowerCase(Locale.ROOT);
        for (String a : EVENT_ENTITY_ANCHORS) {
            if (lower.contains(a.toLowerCase(Locale.ROOT))) {
                out.add(a);
            }
        }
        return out;
    }

    private static Set<String> extractExclusiveSubjects(String title) {
        Set<String> out = new LinkedHashSet<>();
        if (title == null || title.isEmpty()) return out;
        String lower = title.toLowerCase(Locale.ROOT);
        for (String s : EXCLUSIVE_SUBJECTS) {
            if (lower.contains(s.toLowerCase(Locale.ROOT))) {
                out.add(s);
            }
        }
        return out;
    }

    private static int intersectionSize(Set<String> a, Set<String> b) {
        int c = 0;
        for (String x : a) {
            if (b.contains(x)) c++;
        }
        return c;
    }

    private static double bigramOverlapCoeff(String a, String b) {
        if (a == null || b == null || a.length() < 2 || b.length() < 2) return 0.0;
        Set<String> ga = new LinkedHashSet<>();
        Set<String> gb = new LinkedHashSet<>();
        for (int i = 0; i <= a.length() - 2; i++) ga.add(a.substring(i, i + 2));
        for (int i = 0; i <= b.length() - 2; i++) gb.add(b.substring(i, i + 2));
        int min = Math.min(ga.size(), gb.size());
        return min == 0 ? 0.0 : (double) intersectionSize(ga, gb) / min;
    }

    private static String normalizeTitle(String title) {
        if (title == null) return "";
        return title.toLowerCase(Locale.ROOT)
                .replaceAll("[\\p{Punct}\\p{IsPunctuation}\\s　]+", "")
                .trim();
    }

    private static double titleSimilarity(String a, String b) {
        if (a == null || b == null || a.isEmpty() || b.isEmpty()) return 0.0;
        if (a.equals(b)) return 1.0;
        if (a.length() < 3 || b.length() < 3) {
            return a.contains(b) || b.contains(a) ? 0.8 : 0.0;
        }
        Set<String> ga = trigrams(a);
        Set<String> gb = trigrams(b);
        int inter = 0;
        for (String g : ga) {
            if (gb.contains(g)) inter++;
        }
        int union = ga.size() + gb.size() - inter;
        return union == 0 ? 0.0 : (double) inter / union;
    }

    private static Set<String> trigrams(String s) {
        Set<String> out = new LinkedHashSet<>();
        for (int i = 0; i <= s.length() - 3; i++) {
            out.add(s.substring(i, i + 3));
        }
        return out;
    }

    private static List<String> extractStockCodes(String text, List<String> hints) {
        Set<String> out = new LinkedHashSet<>();
        if (hints != null) {
            for (String h : hints) {
                if (h != null && h.trim().matches("\\d{6}")) {
                    out.add(h.trim());
                }
            }
        }
        if (text != null && !text.isBlank()) {
            Matcher m = STOCK_CODE_6.matcher(text);
            while (m.find() && out.size() < 10) {
                out.add(m.group(1));
            }
        }
        return List.copyOf(out);
    }

    private static List<String> sanitizeTags(List<String> raw) {
        if (raw == null || raw.isEmpty()) return List.of();
        Set<String> set = new LinkedHashSet<>();
        for (String t : raw) {
            if (t == null) continue;
            String s = t.trim();
            if (!s.isEmpty() && s.length() <= 16) set.add(s);
            if (set.size() >= 6) break;
        }
        return List.copyOf(set);
    }

    private static boolean containsAny(String text, List<String> words) {
        if (text == null || words == null) return false;
        for (String w : words) {
            if (w != null && !w.isEmpty() && text.contains(w)) return true;
        }
        return false;
    }

    private static boolean containsAny(String text, String... words) {
        if (text == null || words == null) return false;
        for (String w : words) {
            if (w != null && !w.isEmpty() && text.contains(w)) return true;
        }
        return false;
    }

    private static String firstContained(String text, List<String> words) {
        if (text == null || words == null) return null;
        for (String w : words) {
            if (w != null && !w.isEmpty() && text.contains(w)) return w;
        }
        return null;
    }

    private static boolean containsAnyUnnegated(String text, List<String> words) {
        if (text == null || words == null) return false;
        for (String w : words) {
            if (w != null && !w.isEmpty() && containsUnnegated(text, w)) return true;
        }
        return false;
    }

    /**
     * 子句级未否定匹配：遍历关键词的所有出现位置，在当前子句内向前回看至多 28 字（遇标点截断，跨过书名号），
     * 排除“不仅/不断/不过”等非否定组合，并检查同子句后置否定（如“出口管制法案没有必要/遭否决”）。
     */
    private static boolean containsUnnegated(String text, String keyword) {
        if (text == null || keyword == null || keyword.isEmpty()) return false;
        int from = 0;
        int len = keyword.length();
        while (from <= text.length() - len) {
            int idx = text.indexOf(keyword, from);
            if (idx < 0) break;
            if (!isNegatedAt(text, idx, len)) {
                return true;
            }
            from = idx + len;
        }
        return false;
    }

    private static boolean isNegatedAt(String text, int idx, int kwLen) {
        int start = Math.max(0, idx - 28);
        for (int i = idx - 1; i >= start; i--) {
            char c = text.charAt(i);
            if (c == '，' || c == '。' || c == '；' || c == '！' || c == '？' || c == '：'
                    || c == ',' || c == ';' || c == ':' || c == '\n'
                    || c == '（' || c == '）' || c == '(' || c == ')') {
                start = i + 1;
                break;
            }
        }
        String prefix = text.substring(start, idx);
        if (!prefix.isEmpty()) {
            String cleaned = prefix;
            for (String safe : NON_NEGATION_BU_WORDS) {
                cleaned = cleaned.replace(safe, "");
            }
            for (String neg : NEGATION_WORDS) {
                if (cleaned.contains(neg)) {
                    return true;
                }
            }
        }
        // 后置否定（如「该芯片出口管制法案没有必要/遭否决/未通过」）
        int afterStart = Math.min(text.length(), idx + kwLen);
        int afterEnd = Math.min(text.length(), afterStart + 14);
        for (int i = afterStart; i < afterEnd; i++) {
            char c = text.charAt(i);
            if (c == '，' || c == '。' || c == '；' || c == '！' || c == '？' || c == '\n') {
                afterEnd = i;
                break;
            }
        }
        if (afterEnd > afterStart) {
            String suffix = text.substring(afterStart, afterEnd);
            if (containsAny(suffix, "没有必要", "毫无必要", "被否决", "遭否决", "未通过", "作废", "取消", "豁免", "解除")) {
                return true;
            }
        }
        return false;
    }

    private static String stripFundBrand(String name) {
        return name.replaceAll("(?i)(ETF|LOF|联接|基金|华泰柏瑞|华夏|易方达|南方|广发|嘉实|博时|富国|鹏华|国泰|天弘|华安|招商|工银|国联安|华宝)", "").trim();
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }

    private static String sha256Short(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] bytes = md.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(bytes).substring(0, 32);
        } catch (Exception e) {
            return Integer.toHexString(input.hashCode());
        }
    }
}

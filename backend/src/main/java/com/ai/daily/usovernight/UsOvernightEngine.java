package com.ai.daily.usovernight;

import com.ai.daily.usovernight.UsOvernightDTO.AfterHoursAlertItem;
import com.ai.daily.usovernight.UsOvernightDTO.EtfTimelineCheck;
import com.ai.daily.usovernight.UsOvernightDTO.HolidayThemeMove;
import com.ai.daily.usovernight.UsOvernightDTO.HolidayWindowSummary;
import com.ai.daily.usovernight.UsOvernightDTO.NewsEvidenceItem;
import com.ai.daily.usovernight.UsOvernightDTO.PreMarketUsOvernightExcerpt;
import com.ai.daily.usovernight.UsOvernightDTO.RankedMoverItem;
import com.ai.daily.usovernight.UsOvernightDTO.ThemeObservationCard;
import com.ai.daily.usovernight.UsOvernightDTO.UsOvernightBriefingView;
import com.ai.daily.usovernight.UsOvernightDTO.UsQuoteItem;
import com.ai.daily.usovernight.UsOvernightDTO.VerificationBucketStat;
import com.ai.daily.usovernight.UsOvernightDTO.VerificationLedgerView;
import com.ai.daily.usovernight.UsOvernightDTO.VerificationOutcomeRow;
import com.ai.daily.usovernight.UsOvernightDTO.VolatilityShadowResult;
import com.ai.daily.usovernight.UsOvernightMarketClient.RawOvernightNews;
import com.ai.daily.usovernight.UsOvernightMarketClient.RawUsQuote;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 「美股隔夜复盘与 A 股开盘观察」纯函数核心引擎（零网络、零数据库依赖，100% 确定性可单测，ADR-043）。
 *
 * <p>核心职责：
 * <ol>
 *   <li>三层美股观察池管理（4 大指数 / 11 个 SPDR GICS 一级行业 / 10 个细分主题 / 龙头与同类对照组，对照组绝不挤占行业榜）；</li>
 *   <li>{@link #evaluateVolatilityShadow}：严格 60 日样本标准差 Z-score 并行试算与公司行动隔离守卫（拦截 SOXX 等未复权拆股，绝不猜比例自动复权，绝不连坐当晚行情）；</li>
 *   <li>国内长假多晚连乘累计、缺日检测与中途反转识别；</li>
 *   <li>美股→A 股静态多对多产业映射、同业一致性检验、出口管制双向分流、强制「等待确认」规则与盘后显著异动警示；</li>
 *   <li>四栏不可变追踪核验（盘前原判不变，右侧标注 09:26 开盘 / 约 10:00 延续 / 盘中低开反转或机会失效）；</li>
 *   <li>按 {@code (targetATradeDate, etfCode)} 严格去重的跨市场传导验证账本聚合，样本量未满 20 笔不下胜率定论；</li>
 *   <li>AI 证据编号强校验、合规禁词拦截、纯规则兜底与企微 4096 字节紧凑推送。</li>
 * </ol>
 */
public final class UsOvernightEngine {

    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100L);
    private static final BigDecimal TRIAL_ABS_PCT = new BigDecimal("1.00");
    private static final BigDecimal TRIAL_EXCESS_PP = new BigDecimal("0.50");
    private static final BigDecimal RELATIVE_STRONG_EXCESS_PP = new BigDecimal("1.50");
    private static final BigDecimal AFTER_HOURS_ALERT_PCT = new BigDecimal("3.00");
    private static final BigDecimal CORPORATE_ACTION_JUMP_PCT = new BigDecimal("35.00");

    public static final List<String> BANNED_WORDS = List.of(
            "必涨", "稳赚", "保本", "保证收益", "目标价", "建议满仓", "满仓",
            "立即买入", "推荐股票", "上涨概率", "下跌概率", "翻倍", "梭哈", "加杠杆", "无脑买", "抄底满上"
    );

    private static final List<String> EXPORT_CONTROL_KEYWORDS = List.of(
            "出口管制", "芯片禁令", "实体清单", "限制对华", "对华出口限制", "对华关税", "加征关税",
            "export control", "export ban", "chip curb", "tariff"
    );

    private static final List<String> EARNINGS_GUIDANCE_KEYWORDS = List.of(
            "财报", "业绩", "指引", "盈利", "营收超预期", "不及预期", "盘后",
            "earnings", "guidance", "quarterly", "after-hours", "after hours"
    );

    private static final List<String> PURE_PRICE_NOISE_PATTERNS = List.of(
            "涨超", "跌超", "涨逾", "跌逾", "收涨", "收跌", "低开", "高开", "直线拉升"
    );

    private UsOvernightEngine() {
    }

    // =========================================================================
    // 1. 三层美股观察池规格（4 指数 + 11 SPDR + 10 细分主题 + 对照组）
    // =========================================================================

    public record UsWatchSpec(
            String ticker,
            String name,
            String bucket,
            String tencentSymbol,
            String sinaSymbol,
            String sinaDailySymbol,
            String marketExposure,
            List<String> newsKeywords
    ) {
    }

    public static final List<UsWatchSpec> US_WATCH_CATALOG = List.of(
            // —— 基准大盘（不参与行业排名） ——
            new UsWatchSpec("SPX", "标普500", UsOvernightDTO.BUCKET_INDEX, "usINX", null, ".inx",
                    "美国大盘基准", List.of("标普", "S&P 500", "美股", "美联储", "美债")),
            new UsWatchSpec("IXIC", "纳斯达克综合", UsOvernightDTO.BUCKET_INDEX, "usIXIC", null, ".ixic",
                    "美国科技/成长大盘基准", List.of("纳指", "纳斯达克", "Nasdaq", "科技股")),
            new UsWatchSpec("DJI", "道琼斯工业", UsOvernightDTO.BUCKET_INDEX, "usDJI", null, ".dji",
                    "美国传统蓝筹大盘", List.of("道指", "道琼斯", "Dow")),
            new UsWatchSpec("HXC", "中国金龙指数", UsOvernightDTO.BUCKET_INDEX, "usHXC", null, ".hxc",
                    "美股上市中概股（离岸）", List.of("金龙", "中概", "中概股")),

            // —— 11 个 State Street SPDR GICS 一级行业 ETF ——
            new UsWatchSpec("XLK", "科技行业 XLK", UsOvernightDTO.BUCKET_SECTOR_SPDR, "usXLK", "gb_xlk", "xlk",
                    "美国上市·美股标普科技一级行业", List.of("科技板块", "信息技术", "XLK", "微软", "苹果", "英伟达")),
            new UsWatchSpec("XLC", "通信服务 XLC", UsOvernightDTO.BUCKET_SECTOR_SPDR, "usXLC", "gb_xlc", "xlc",
                    "美国上市·美股标普通信服务", List.of("通信服务", "电信板块", "XLC", "Meta", "谷歌", "Alphabet")),
            new UsWatchSpec("XLY", "可选消费 XLY", UsOvernightDTO.BUCKET_SECTOR_SPDR, "usXLY", "gb_xly", "xly",
                    "美国上市·美股可选消费", List.of("可选消费", "非必需消费", "XLY", "亚马逊", "特斯拉")),
            new UsWatchSpec("XLP", "必选消费 XLP", UsOvernightDTO.BUCKET_SECTOR_SPDR, "usXLP", "gb_xlp", "xlp",
                    "美国上市·美股必需消费（弱传导）", List.of("必需消费", "必选消费", "XLP", "零售")),
            new UsWatchSpec("XLE", "能源行业 XLE", UsOvernightDTO.BUCKET_SECTOR_SPDR, "usXLE", "gb_xle", "xle",
                    "美国上市·美股油气能源", List.of("能源板块", "能源业", "XLE", "原油", "布油", "美油", "OPEC", "伊朗")),
            new UsWatchSpec("XLF", "金融行业 XLF", UsOvernightDTO.BUCKET_SECTOR_SPDR, "usXLF", "gb_xlf", "xlf",
                    "美国上市·美股金融银行（弱传导）", List.of("金融板块", "银行业", "区域银行", "XLF", "美联储")),
            new UsWatchSpec("XLV", "医疗保健 XLV", UsOvernightDTO.BUCKET_SECTOR_SPDR, "usXLV", "gb_xlv", "xlv",
                    "美国上市·美股综合医疗", List.of("医疗保健", "医药", "XLV", "礼来", "FDA")),
            new UsWatchSpec("XLI", "工业板块 XLI", UsOvernightDTO.BUCKET_SECTOR_SPDR, "usXLI", "gb_xli", "xli",
                    "美国上市·美股工业制造", List.of("工业板块", "航空航天", "XLI", "波音", "国防")),
            new UsWatchSpec("XLB", "基础材料 XLB", UsOvernightDTO.BUCKET_SECTOR_SPDR, "usXLB", "gb_xlb", "xlb",
                    "美国上市·美股原材料化工金属", List.of("原材料", "基础材料", "XLB", "铜", "金属", "化工", "关税")),
            new UsWatchSpec("XLRE", "房地产 XLRE", UsOvernightDTO.BUCKET_SECTOR_SPDR, "usXLRE", "gb_xlre", "xlre",
                    "美国上市·美股REITs地产（弱传导）", List.of("房地产", "地产ETF", "XLRE", "美债收益率")),
            new UsWatchSpec("XLU", "公用事业 XLU", UsOvernightDTO.BUCKET_SECTOR_SPDR, "usXLU", "gb_xlu", "xlu",
                    "美国上市·美股电力公用事业（弱传导）", List.of("公用事业", "电力", "XLU", "核电")),

            // —— 10 个核心细分主题 ETF（单独排名，标注实际持仓市场） ——
            new UsWatchSpec("BUG", "网络安全 BUG", UsOvernightDTO.BUCKET_THEMATIC, "usBUG", "gb_bug", "bug",
                    "美国上市·全球网络安全主题（美股为主）",
                    List.of("网络安全", "网安", "数据安全", "AI安全", "黑客", "模型失窃", "漏洞", "cybersecurity", "hack", "CrowdStrike", "Palo Alto", "Zscaler", "Fortinet", "Gemini")),
            new UsWatchSpec("IGV", "软件科技 IGV", UsOvernightDTO.BUCKET_THEMATIC, "usIGV", "gb_igv", "igv",
                    "美国上市·北美软件与SaaS（非纯网安）",
                    List.of("软件", "SaaS", "云计算", "AI应用", "企业软件", "IGV", "微软", "甲骨文", "赛富时", "Palantir", "software")),
            new UsWatchSpec("SOXX", "半导体 SOXX", UsOvernightDTO.BUCKET_THEMATIC, "usSOXX", "gb_soxx", "soxx",
                    "美国上市·美国及全球半导体（含台积电/ASML ADR）",
                    List.of("半导体", "芯片", "算力", "存储芯片", "光刻机", "SOXX", "英伟达", "博通", "美光", "AMD", "台积电", "Nvidia", "semiconductor", "chip")),
            new UsWatchSpec("BOTZ", "机器人AI BOTZ", UsOvernightDTO.BUCKET_THEMATIC, "usBOTZ", "gb_botz", "botz",
                    "美国上市·全球机器人与AI（含日欧美持仓）",
                    List.of("机器人", "人形机器人", "具身智能", "物理AI", "自动驾驶", "BOTZ", "Optimus", "Figure", "robotics")),
            new UsWatchSpec("LIT", "锂电池 LIT", UsOvernightDTO.BUCKET_THEMATIC, "usLIT", "gb_lit", "lit",
                    "美国上市·全球锂矿与电池供应链（含中澳美持仓）",
                    List.of("锂电", "锂矿", "电池", "电动车", "固态电池", "LIT", "特斯拉", "碳酸锂", "lithium")),
            new UsWatchSpec("TAN", "光伏太阳能 TAN", UsOvernightDTO.BUCKET_THEMATIC, "usTAN", "gb_tan", "tan",
                    "美国上市·全球太阳能光伏（含中美欧企业）",
                    List.of("光伏", "太阳能", "反倾销", "清洁能源", "TAN", "solar")),
            new UsWatchSpec("XBI", "生物科技 XBI", UsOvernightDTO.BUCKET_THEMATIC, "usXBI", "gb_xbi", "xbi",
                    "美国上市·美股等权生物科技/创新药",
                    List.of("生物科技", "创新药", "临床", "FDA", "XBI", "biotech", "减肥药", "礼来")),
            new UsWatchSpec("KWEB", "中概互联网 KWEB", UsOvernightDTO.BUCKET_THEMATIC, "usKWEB", "gb_kweb", "kweb",
                    "美国上市·离岸中国互联网（仅作情绪/港股映射）",
                    List.of("中概", "互联网", "KWEB", "阿里", "拼多多", "腾讯", "百度", "京东", "B站", "美团")),
            new UsWatchSpec("GDX", "金矿股 GDX", UsOvernightDTO.BUCKET_THEMATIC, "usGDX", "gb_gdx", "gdx",
                    "美国上市·全球金矿开采商（弹性高于现货金）",
                    List.of("黄金", "金价", "金矿", "避险", "美联储", "GDX", "gold", "央行购金")),
            new UsWatchSpec("COPX", "铜矿股 COPX", UsOvernightDTO.BUCKET_THEMATIC, "usCOPX", "gb_copx", "copx",
                    "美国上市·全球铜矿企业（高度受铜价与关税影响）",
                    List.of("铜", "铜价", "铜矿", "精炼铜", "铜关税", "COPX", "copper", "LME", "COMEX")),

            // —— 对照组与龙头个股（严禁参与行业/主题排名，仅作同业确认与龙头归因） ——
            new UsWatchSpec("SOX", "费城半导体指数", UsOvernightDTO.BUCKET_CONTROL, null, "gb_sox", ".sox",
                    "半导体指数对照（与 SOXX 分列）", List.of("费城半导体", "SOX", "半导体")),
            new UsWatchSpec("CIBR", "网络安全 CIBR", UsOvernightDTO.BUCKET_CONTROL, "usCIBR", "gb_cibr", "cibr",
                    "网安同类 ETF 对照", List.of("网络安全", "CIBR", "cybersecurity")),
            new UsWatchSpec("SMH", "半导体 SMH", UsOvernightDTO.BUCKET_CONTROL, "usSMH", "gb_smh", "smh",
                    "半导体同类 ETF 对照", List.of("半导体", "SMH")),
            new UsWatchSpec("CLOU", "云计算 CLOU", UsOvernightDTO.BUCKET_CONTROL, "usCLOU", "gb_clou", "clou",
                    "云计算同类 ETF 对照", List.of("云计算", "SaaS", "CLOU")),
            new UsWatchSpec("USO", "原油基金 USO", UsOvernightDTO.BUCKET_CONTROL, "usUSO", "gb_uso", "uso",
                    "国际原油期货对照", List.of("原油", "美油", "布油", "油价", "OPEC", "伊朗")),
            new UsWatchSpec("XME", "金属采矿 XME", UsOvernightDTO.BUCKET_CONTROL, "usXME", "gb_xme", "xme",
                    "美股金属采矿对照", List.of("金属", "采矿", "钢铁", "铜", "XME")),
            new UsWatchSpec("NVDA", "英伟达 NVDA", UsOvernightDTO.BUCKET_CONTROL, "usNVDA", "gb_nvda", "nvda",
                    "AI 算力芯片总龙头", List.of("英伟达", "Nvidia", "NVDA", "黄仁勋", "GPU")),
            new UsWatchSpec("AVGO", "博通 AVGO", UsOvernightDTO.BUCKET_CONTROL, "usAVGO", "gb_avgo", "avgo",
                    "ASIC 与光通信龙头", List.of("博通", "Broadcom", "AVGO")),
            new UsWatchSpec("MU", "美光科技 MU", UsOvernightDTO.BUCKET_CONTROL, "usMU", "gb_mu", "mu",
                    "HBM/存储芯片龙头", List.of("美光", "Micron", "存储芯片", "HBM")),
            new UsWatchSpec("AMD", "超威半导体 AMD", UsOvernightDTO.BUCKET_CONTROL, "usAMD", "gb_amd", "amd",
                    "CPU/GPU 芯片龙头", List.of("AMD", "苏姿丰")),
            new UsWatchSpec("TSM", "台积电 TSM", UsOvernightDTO.BUCKET_CONTROL, "usTSM", "gb_tsm", "tsm",
                    "全球晶圆代工龙头", List.of("台积电", "TSMC", "晶圆")),
            new UsWatchSpec("CRWD", "CrowdStrike", UsOvernightDTO.BUCKET_CONTROL, "usCRWD", "gb_crwd", "crwd",
                    "美股网安龙头", List.of("CrowdStrike", "CRWD", "网络安全")),
            new UsWatchSpec("PANW", "派拓网络 PANW", UsOvernightDTO.BUCKET_CONTROL, "usPANW", "gb_panw", "panw",
                    "美股网安龙头", List.of("Palo Alto", "派拓", "PANW", "网络安全")),
            new UsWatchSpec("ZS", "Zscaler ZS", UsOvernightDTO.BUCKET_CONTROL, "usZS", "gb_zs", "zs",
                    "美股云安全龙头", List.of("Zscaler", "网络安全")),
            new UsWatchSpec("FTNT", "飞塔信息 FTNT", UsOvernightDTO.BUCKET_CONTROL, "usFTNT", "gb_ftnt", "ftnt",
                    "美股网安龙头", List.of("Fortinet", "飞塔", "网络安全")),
            new UsWatchSpec("TSLA", "特斯拉 TSLA", UsOvernightDTO.BUCKET_CONTROL, "usTSLA", "gb_tsla", "tsla",
                    "电动车/智驾/人形机器人龙头", List.of("特斯拉", "Tesla", "TSLA", "马斯克", "Optimus", "Robotaxi")),
            new UsWatchSpec("MSFT", "微软 MSFT", UsOvernightDTO.BUCKET_CONTROL, "usMSFT", "gb_msft", "msft",
                    "云与企业软件龙头", List.of("微软", "Microsoft", "MSFT", "Azure")),
            new UsWatchSpec("GOOGL", "谷歌 GOOGL", UsOvernightDTO.BUCKET_CONTROL, "usGOOGL", "gb_googl", "googl",
                    "AI 大模型与云龙头", List.of("谷歌", "Google", "Alphabet", "Gemini")),
            new UsWatchSpec("META", "Meta", UsOvernightDTO.BUCKET_CONTROL, "usMETA", "gb_meta", "meta",
                    "AI 应用与社交广告龙头", List.of("Meta", "扎克伯格")),
            new UsWatchSpec("PLTR", "Palantir", UsOvernightDTO.BUCKET_CONTROL, "usPLTR", "gb_pltr", "pltr",
                    "AI 企业软件与国防数据龙头", List.of("Palantir", "PLTR", "AI软件")),
            new UsWatchSpec("BABA", "阿里巴巴 BABA", UsOvernightDTO.BUCKET_CONTROL, "usBABA", "gb_baba", "baba",
                    "中概互联网龙头", List.of("阿里", "阿里巴巴", "阿里云", "BABA")),
            new UsWatchSpec("PDD", "拼多多 PDD", UsOvernightDTO.BUCKET_CONTROL, "usPDD", "gb_pdd", "pdd",
                    "中概电商龙头", List.of("拼多多", "PDD"))
    );

    private static final Map<String, UsWatchSpec> BY_TICKER = new LinkedHashMap<>();
    private static final Map<String, UsWatchSpec> BY_TENCENT = new LinkedHashMap<>();
    private static final Map<String, UsWatchSpec> BY_SINA = new LinkedHashMap<>();

    static {
        for (UsWatchSpec s : US_WATCH_CATALOG) {
            BY_TICKER.put(s.ticker(), s);
            if (s.tencentSymbol() != null) BY_TENCENT.put(s.tencentSymbol(), s);
            if (s.sinaSymbol() != null) BY_SINA.put(s.sinaSymbol().toLowerCase(Locale.ROOT), s);
        }
    }

    public static UsWatchSpec byTicker(String ticker) {
        return ticker == null ? null : BY_TICKER.get(ticker.trim().toUpperCase(Locale.ROOT));
    }

    public static UsWatchSpec byTencentSymbol(String sym) {
        return sym == null ? null : BY_TENCENT.get(sym.trim());
    }

    public static UsWatchSpec bySinaSymbol(String sym) {
        return sym == null ? null : BY_SINA.get(sym.trim().toLowerCase(Locale.ROOT));
    }

    // =========================================================================
    // 2. 美股主题 → A 股 ETF 静态产业映射表（多对多、明确纯度/机制/反向场景）
    // =========================================================================

    public record MappedEtfSpec(String code, String name, String tencentSymbol, boolean benchmark) {
    }

    public record ThemeMappingSpec(
            String themeKey,
            String themeName,
            String primaryTicker,
            List<String> peerEtfs,
            List<String> leaderTickers,
            String couplingStrength,
            String transmissionMechanism,
            String purityNote,
            String reverseScenario,
            String confirmCondition,
            String invalidateCondition,
            boolean exportControlSensitive,
            List<MappedEtfSpec> mappedEtfs
    ) {
    }

    public static final MappedEtfSpec BENCH_CSI300 = new MappedEtfSpec("510300", "沪深300ETF", "sh510300", true);
    public static final MappedEtfSpec BENCH_CHINEXT = new MappedEtfSpec("159915", "创业板ETF", "sz159915", true);

    public static final List<ThemeMappingSpec> THEME_MAPPINGS = List.of(
            new ThemeMappingSpec(
                    "cybersecurity", "网络安全 / 软件信创",
                    "BUG", List.of("CIBR"), List.of("CRWD", "PANW", "ZS", "FTNT"),
                    UsOvernightDTO.COUPLING_STRONG,
                    "产业预期共振：海外 AI 安全事件或安全支出预期上修，易带动国内网安、数据安全及信创开盘重估。",
                    "A 股无纯网安大市值 ETF；159852 / 515230 为广义软件指数（含办公/ERP/网安），需与纯网安板块分开评估。",
                    "若仅海外单家安全公司财报波动，或国内缺乏政策/订单呼应且开盘缩量回落，则难以延续。",
                    "集合竞价温和开盘（未大幅透支），开盘后网安与数据安全板块广度扩散、10:00 维持开盘价上方。",
                    "大幅高开（>2.5%）后缩量回落并失守开盘价，或仅极少数个股独涨，立即撤销追强观察。",
                    false,
                    List.of(
                            new MappedEtfSpec("159852", "软件ETF嘉实", "sz159852", false),
                            new MappedEtfSpec("515230", "软件ETF国泰", "sh515230", false)
                    )),
            new ThemeMappingSpec(
                    "software_cloud", "AI 软件与云计算",
                    "IGV", List.of("CLOU"), List.of("MSFT", "PLTR"),
                    UsOvernightDTO.COUPLING_MEDIUM,
                    "产业预期与风险偏好传导：北美 SaaS 与云资本开支景气度映射 A 股 AI 应用、云计算与算力租赁情绪。",
                    "IGV 涵盖广义北美软件，与网络安全（BUG）表现可能明显分化；516510/515070 同时受国内大模型催化影响。",
                    "若国内 AI 应用端受算力硬件拖累或前期已提前大涨，可能出现冲高回落。",
                    "IGV 与 CLOU 同步跑赢纳指，早盘国内云计算/AI 应用放量站稳开盘价。",
                    "高开低走跌破开盘价，或海外仅由微软/甲骨文单股权重拉动而同业分化。",
                    false,
                    List.of(
                            new MappedEtfSpec("516510", "云计算ETF易方达", "sh516510", false),
                            new MappedEtfSpec("515070", "人工智能ETF", "sh515070", false)
                    )),
            new ThemeMappingSpec(
                    "semiconductor", "半导体与算力硬件",
                    "SOXX", List.of("SOX", "SMH"), List.of("NVDA", "AVGO", "MU", "AMD", "TSM"),
                    UsOvernightDTO.COUPLING_STRONG,
                    "基本面供应链 + 估值共振：海外算力/存储/设备景气直接影响光模块、PCB 及芯片估值锚。",
                    "光模块/海外算力供应链（515880）与国产替代芯片/设备（588200 / 588170 / 512480）对海外消息弹性不同，不可一概而论。",
                    "若遇对华芯片出口管制，海外芯片跌但国产替代设备可能反向走强；若国内放量收复昨收应及时解除暂避。",
                    "SOXX、SOX 与核心龙头同向走强/走弱，且 09:26–10:00 国内芯片与通信设备方向一致。",
                    "开盘低开后国内资金放量拉升并收复昨收（如跑赢沪深300），或国产替代独立走强时，下调海外利空权重。",
                    true,
                    List.of(
                            new MappedEtfSpec("512480", "半导体ETF", "sh512480", false),
                            new MappedEtfSpec("588200", "科创芯片ETF", "sh588200", false),
                            new MappedEtfSpec("588170", "科创半导体ETF", "sh588170", false),
                            new MappedEtfSpec("515880", "通信ETF国泰", "sh515880", false)
                    )),
            new ThemeMappingSpec(
                    "robotics_ev", "机器人与智能驾驶",
                    "BOTZ", List.of(), List.of("TSLA", "NVDA"),
                    UsOvernightDTO.COUPLING_MEDIUM,
                    "产业前沿预期传导：海外具身智能、特斯拉 Optimus/FSD 与全球自动化景气度影响 A 股机器人情绪。",
                    "BOTZ 为全球持仓（含日欧工业机器人），与国内人形机器人供应链存在结构差异，暴露未做精确重合核算。",
                    "国内机器人板块更受工信部政策、国内本体厂商量产进展和融资资金影响，海外走弱时常出现独立行情。",
                    "BOTZ 与 TSLA 同向共振，且早盘国内机器人本体/丝杠/减速器核心标的放量跟随。",
                    "若仅因日本/欧洲工业股拖累 BOTZ 而特斯拉走强，或开盘 30 分钟国内放量逆势翻红，撤销单向判断。",
                    false,
                    List.of(
                            new MappedEtfSpec("562500", "机器人ETF华夏", "sh562500", false),
                            new MappedEtfSpec("159530", "机器人ETF易方达", "sz159530", false)
                    )),
            new ThemeMappingSpec(
                    "lithium_battery", "锂电池与新能源车",
                    "LIT", List.of(), List.of("TSLA"),
                    UsOvernightDTO.COUPLING_MEDIUM,
                    "全球供应链交叉持仓：LIT 本身持有中美锂矿与电池龙头，与 A 股电池/新能源车存在双向映射。",
                    "LIT 为全球主题基金而非纯美股行业，且国内碳酸锂期货与新能源车销量占比更高。",
                    "国内锂价政策或排产数据可直接主导走势，覆盖海外隔夜涨跌。",
                    "LIT 显著异动且与国内碳酸锂/新能源车早盘竞价同向。",
                    "开盘后锂电产业链反向运行并跌破/收复开盘价。",
                    false,
                    List.of(
                            new MappedEtfSpec("159755", "电池ETF广发", "sz159755", false),
                            new MappedEtfSpec("515030", "新能源车ETF", "sh515030", false)
                    )),
            new ThemeMappingSpec(
                    "solar", "光伏与清洁能源",
                    "TAN", List.of(), List.of(),
                    UsOvernightDTO.COUPLING_MEDIUM,
                    "政策关税与估值联动：美国光伏补贴、反倾销税率与利率预期变化影响全球光伏情绪。",
                    "TAN 持仓偏北美户用及逆变器，国内光伏组件产能与反内卷政策仍是核心定价变量。",
                    "美国对华光伏反倾销/关税利好美本土光伏（TAN 涨）但对国内出口链可能是利空，必须警惕反向传导。",
                    "核对消息是否涉及贸易关税（区分利好美本土还是全球需求），再看国内光伏开盘承接。",
                    "涉及对华反倾销/关税时严禁按同向解读；开盘反向波动即失效。",
                    true,
                    List.of(
                            new MappedEtfSpec("515790", "光伏ETF", "sh515790", false),
                            new MappedEtfSpec("516160", "新能源ETF", "sh516160", false)
                    )),
            new ThemeMappingSpec(
                    "biotech", "生物科技与创新药",
                    "XBI", List.of("XLV"), List.of(),
                    UsOvernightDTO.COUPLING_MEDIUM,
                    "全球利率与创新药出海风险偏好：美债利率与 FDA 审批/BD 交易情绪外溢至创新药板块。",
                    "XBI 偏美国中小生物科技，国内创新药与医疗同时受医保谈判、集采与港股流动性的强影响。",
                    "国内医保/药监政策或港股创新药独立行情可能完全压倒 XBI 方向。",
                    "XBI 与 XLV 同向，且早盘 A 股/港股创新药开盘同向确认。",
                    "缺乏行业级催化（仅利率波动）或 10:00 价格反向跌破/站上开盘价。",
                    false,
                    List.of(
                            new MappedEtfSpec("159992", "创新药ETF", "sz159992", false),
                            new MappedEtfSpec("512170", "医疗ETF华宝", "sh512170", false)
                    )),
            new ThemeMappingSpec(
                    "china_adr", "中概互联与港股科技",
                    "KWEB", List.of("HXC"), List.of("BABA", "PDD"),
                    UsOvernightDTO.COUPLING_STRONG,
                    "同源离岸定价：美股中概互联与港股恒生科技高度同资产，直接影响次日港股及场内 QDII 开盘定价。",
                    "513050 / 513180 为跨境 ETF，场内价格叠加离岸人民币汇率与 IOPV 折溢价，严防高溢价追高。",
                    "若早盘港股通南向资金大幅反向买卖或国内突发宏观政策，可能盘中反转。",
                    "KWEB 与 HXC 同向，且场内溢价率可控（<1.5%）、港股 09:30 开盘承接一致。",
                    "场内溢价率 ≥1.5% 或高开后失守开盘价；国内港股突发政策反转。",
                    false,
                    List.of(
                            new MappedEtfSpec("513050", "中概互联网ETF", "sh513050", false),
                            new MappedEtfSpec("513180", "恒生科技ETF", "sh513180", false)
                    )),
            new ThemeMappingSpec(
                    "gold_miners", "黄金与黄金股",
                    "GDX", List.of(), List.of(),
                    UsOvernightDTO.COUPLING_STRONG,
                    "全球统一定价商品：COMEX 金价与美股金矿股（GDX）直接传导至沪金与 A 股黄金股开盘定价。",
                    "518880 跟踪黄金现货，517520 跟踪沪深港黄金股（弹性更高，且含股市 Beta）。",
                    "人民币汇率大幅波动或亚洲盘早间现货黄金跳涨/跳水可迅速改变隔夜结论。",
                    "GDX 异动与早间现货黄金方向一致，10:00 维持趋势。",
                    "亚洲盘金价早间反向拉回，或黄金股高开低走跌破开盘价。",
                    false,
                    List.of(
                            new MappedEtfSpec("518880", "黄金ETF华安", "sh518880", false),
                            new MappedEtfSpec("517520", "黄金股ETF", "sh517520", false)
                    )),
            new ThemeMappingSpec(
                    "copper_metals", "铜矿与有色金属",
                    "COPX", List.of("XME", "XLB"), List.of(),
                    UsOvernightDTO.COUPLING_STRONG,
                    "全球大宗商品定价：LME/COMEX 铜价、关税变动与海外铜矿股直接传导至国内有色金属开盘。",
                    "COPX 聚焦铜矿，512400 为广义有色金属（含铜/铝/稀土/黄金/锂），受沪铜夜盘与国内工业需求共同定价。",
                    "若仅因美国区域关税造成 COMEX 与 LME 铜价大幅劈叉，国内沪铜未必等幅跟随。",
                    "COPX 与 XLB/XME 同向，且早盘沪铜与国内有色板块放量确认。",
                    "开盘高开后回吐跌破开盘价，或国内工业金属期货早盘转弱。",
                    false,
                    List.of(
                            new MappedEtfSpec("512400", "有色金属ETF", "sh512400", false),
                            new MappedEtfSpec("159944", "有色材料ETF", "sz159944", false)
                    )),
            new ThemeMappingSpec(
                    "energy_oil", "能源油气",
                    "XLE", List.of("USO"), List.of(),
                    UsOvernightDTO.COUPLING_STRONG,
                    "全球统一定价商品：国际原油（USO/布油）与地缘局势直接映射国内油气与能源化工开盘。",
                    "561360 偏油气开采，159981 含煤炭与化工，高油价对中游化工有时反而形成成本压制。",
                    "地缘消息瞬息万变，亚洲时段油价反转会立刻改写隔夜收盘方向。",
                    "XLE 与 USO 同向走强/走弱，且亚洲早盘布伦特原油未出现反向跳空。",
                    "早盘油价快速回吐或油气股高开低走跌破开盘价。",
                    false,
                    List.of(
                            new MappedEtfSpec("561360", "石油ETF国泰", "sh561360", false),
                            new MappedEtfSpec("159981", "能源化工ETF", "sz159981", false)
                    )),
            // —— 弱关联行业：仅作美股复盘与等待确认参考，严禁直接推演为 A 股机会或暂避 ——
            new ThemeMappingSpec(
                    "us_real_estate", "房地产（美股弱传导）",
                    "XLRE", List.of(), List.of(),
                    UsOvernightDTO.COUPLING_WEAK,
                    "弱关联参考：美股 REITs 主要受美债利率驱动，A 股房地产核心看国内政策、房贷利率与销售数据。",
                    "主题同名但驱动变量高度割裂，仅记录美股表现，不作为 A 股地产开盘买卖依据。",
                    "国内楼市政策独立决定 A 股地产走势。",
                    "必须以国内政策与盘中量价为准。",
                    "美股信号本身不构成 A 股地产开盘有效信号。",
                    false,
                    List.of(new MappedEtfSpec("512200", "房地产ETF", "sh512200", false))),
            new ThemeMappingSpec(
                    "us_financials", "金融银行（美股弱传导）",
                    "XLF", List.of(), List.of(),
                    UsOvernightDTO.COUPLING_WEAK,
                    "弱关联参考：美股银行受美联储利率曲线与区域信贷影响，A 股银行核心看国内息差与高股息资金。",
                    "仅作全球风险偏好背景，不直接传导至 A 股银行或券商。",
                    "国内货币政策与红利资金独立定价。",
                    "以国内社融、LPR 与红利风格资金为准。",
                    "美股银行波动不对 A 股银行构成直接方向结论。",
                    false,
                    List.of(new MappedEtfSpec("512800", "银行ETF华宝", "sh512800", false))),
            new ThemeMappingSpec(
                    "us_consumer_staples", "必选消费（美股弱传导）",
                    "XLP", List.of(), List.of(),
                    UsOvernightDTO.COUPLING_WEAK,
                    "弱关联参考：美股必选消费反映美国本土通胀与防御偏好，A 股白酒/食品饮料主要看国内社零与内需。",
                    "仅作美股防御情绪参考，不直接推导 A 股消费方向。",
                    "国内消费政策与批价独立主导。",
                    "以国内消费数据与盘中资金为准。",
                    "美股必选消费不构成 A 股消费方向信号。",
                    false,
                    List.of(new MappedEtfSpec("159928", "消费ETF汇添富", "sz159928", false)))
    );

    /** 返回去重后的全部映射 A 股 ETF + 2 只基准宽基（供每日 09:26 / 10:00 / 15:40 独立全池采样）。 */
    public static List<MappedEtfSpec> allTrackedAShareEtfs() {
        Map<String, MappedEtfSpec> uniq = new LinkedHashMap<>();
        uniq.put(BENCH_CSI300.code(), BENCH_CSI300);
        uniq.put(BENCH_CHINEXT.code(), BENCH_CHINEXT);
        for (ThemeMappingSpec tm : THEME_MAPPINGS) {
            for (MappedEtfSpec e : tm.mappedEtfs()) {
                uniq.putIfAbsent(e.code(), e);
            }
        }
        return List.copyOf(uniq.values());
    }

    // =========================================================================
    // 3. 60 日波动率影子试算 + 公司行动（未复权拆股）硬熔断守卫
    // =========================================================================

    /**
     * 计算某只美股 ETF 相对标普 500 的 60 日超额收益样本标准差与标准 Z 分数（不含观察日 {@code obsDate}）。
     *
     * <p>严格执行：
     * <ol>
     *   <li>取严格早于 {@code obsDate} 且与标普共同存在的最近 61 个交易日收盘，计算 60 个日收益差 {@code e_i = r_etf_i - r_spx_i}；</li>
     *   <li>检测任一相邻交易日是否出现 {@code |r_etf| > 35%}（如 SOXX 2026-11-05 一拆三导致的 -70.72% 未复权跳变）、
     *       价格非正、对齐交易日不足 60 个或标准差为 0；</li>
     *   <li>一旦检出异常，立即返回 {@code SUSPENDED} 且 {@code sampleStd60dPp = null / zScore60d = null}，
     *       **绝不按幅度猜测拆股比例自动复权**，且不影响当晚行情本身展示；</li>
     *   <li>正常序列按标准定义 {@code z = (obsExcessPp - mean_60) / sampleStd_60}（样本标准差 {@code ddof=1}）。</li>
     * </ol>
     */
    public static VolatilityShadowResult evaluateVolatilityShadow(
            LocalDate obsDate,
            BigDecimal obsExcessPp,
            Map<LocalDate, BigDecimal> etfCloses,
            Map<LocalDate, BigDecimal> spxCloses) {
        if (obsDate == null || obsExcessPp == null || etfCloses == null || spxCloses == null) {
            return new VolatilityShadowResult(
                    UsOvernightDTO.VOL_INSUFFICIENT, null, null, null, null, null,
                    "缺少历史日线或基准超额，暂不计算 60 日波动率");
        }
        // 取严格早于 obsDate 的共同交易日（升序）
        TreeSet<LocalDate> common = new TreeSet<>();
        for (LocalDate d : etfCloses.keySet()) {
            if (d != null && d.isBefore(obsDate) && spxCloses.containsKey(d)) {
                common.add(d);
            }
        }
        List<LocalDate> sorted = new ArrayList<>(common);
        if (sorted.size() < 61) {
            return new VolatilityShadowResult(
                    UsOvernightDTO.VOL_INSUFFICIENT, null, null, null, null, null,
                    "对齐标普有效历史交易日不足 61 日（当前 " + sorted.size() + " 日），暂停 60 日波动率试算");
        }
        List<LocalDate> window = sorted.subList(sorted.size() - 61, sorted.size());
        double[] excessPp = new double[60];

        for (int i = 1; i < window.size(); i++) {
            LocalDate prevD = window.get(i - 1);
            LocalDate curD = window.get(i);
            BigDecimal pPrev = etfCloses.get(prevD);
            BigDecimal pCur = etfCloses.get(curD);
            BigDecimal bPrev = spxCloses.get(prevD);
            BigDecimal bCur = spxCloses.get(curD);
            if (pPrev == null || pCur == null || bPrev == null || bCur == null
                    || pPrev.signum() <= 0 || pCur.signum() <= 0 || bPrev.signum() <= 0 || bCur.signum() <= 0) {
                return new VolatilityShadowResult(
                        UsOvernightDTO.VOL_SUSPENDED, null, null, null, curD.toString(), null,
                        "窗口内存在非正价格或缺失收盘（" + curD + "），已暂停 60 日波动率试算");
            }
            BigDecimal etfRetPct = pCur.subtract(pPrev).multiply(HUNDRED).divide(pPrev, 4, RoundingMode.HALF_UP);
            BigDecimal spxRetPct = bCur.subtract(bPrev).multiply(HUNDRED).divide(bPrev, 4, RoundingMode.HALF_UP);
            // 公司行动异常跳变熔断（例如未复权 1:3 拆股 -70.72%，不自动猜测拆股比例）
            if (etfRetPct.abs().compareTo(CORPORATE_ACTION_JUMP_PCT) > 0) {
                BigDecimal jump = etfRetPct.setScale(2, RoundingMode.HALF_UP);
                return new VolatilityShadowResult(
                        UsOvernightDTO.VOL_SUSPENDED, null, null, null, curD.toString(), jump,
                        "检测到 " + curD + " 单日未复权异常跳变 " + signedPct(jump)
                                + "（疑似拆股/公司行动），已停用 60 日波动率，不影响当晚行情");
            }
            if (spxRetPct.abs().compareTo(CORPORATE_ACTION_JUMP_PCT) > 0) {
                BigDecimal jump = spxRetPct.setScale(2, RoundingMode.HALF_UP);
                return new VolatilityShadowResult(
                        UsOvernightDTO.VOL_SUSPENDED, null, null, null, curD.toString(), jump,
                        "基准标普日线在 " + curD + " 存在异常跳变 " + signedPct(jump) + "，已停用 60 日波动率");
            }
            excessPp[i - 1] = etfRetPct.doubleValue() - spxRetPct.doubleValue();
        }

        double sum = 0.0;
        for (double v : excessPp) sum += v;
        double mean = sum / excessPp.length;

        double sq = 0.0;
        for (double v : excessPp) {
            double diff = v - mean;
            sq += diff * diff;
        }
        double sampleStd = Math.sqrt(sq / (excessPp.length - 1));
        if (!Double.isFinite(sampleStd) || sampleStd < 1e-6) {
            return new VolatilityShadowResult(
                    UsOvernightDTO.VOL_SUSPENDED, null, null, null, null, null,
                    "60 日超额样本标准差为零或无效，暂停波动率试算");
        }
        double z = (obsExcessPp.doubleValue() - mean) / sampleStd;
        BigDecimal meanBd = BigDecimal.valueOf(mean).setScale(2, RoundingMode.HALF_UP);
        BigDecimal stdBd = BigDecimal.valueOf(sampleStd).setScale(2, RoundingMode.HALF_UP);
        BigDecimal zBd = BigDecimal.valueOf(z).setScale(2, RoundingMode.HALF_UP);
        String note = String.format("60日超额均值 %s pp · 样本标准差 %s pp · Z=%s（影子试算）",
                signedPp(meanBd), stdBd.toPlainString(), zBd.toPlainString());
        return new VolatilityShadowResult(UsOvernightDTO.VOL_OK, meanBd, stdBd, zBd, null, null, note);
    }

    // =========================================================================
    // 4. 国内长假多晚连乘累计与中途反转分析
    // =========================================================================

    /**
     * 计算多晚美东常规盘的连乘累计收益 {@code ∏(1 + r_i) - 1}，识别缺失日期与中途反转。
     *
     * @param expectedUsDates 预期应纳入的全部美东交易日（升序）
     * @param dailyPctByTickerDate ticker -> (usTradeDate -> pctChange)
     */
    public static HolidayWindowSummary evaluateHolidayWindow(
            List<LocalDate> expectedUsDates,
            Map<String, Map<LocalDate, BigDecimal>> dailyPctByTickerDate) {
        if (expectedUsDates == null || expectedUsDates.size() <= 1) {
            List<String> dates = expectedUsDates == null ? List.of()
                    : expectedUsDates.stream().map(LocalDate::toString).toList();
            return new HolidayWindowSummary(false, dates, List.of(), false, null, List.of());
        }

        // 检查 SPX 是否缺失任意中间美东交易日
        Map<LocalDate, BigDecimal> spxSeries = dailyPctByTickerDate == null
                ? Map.of() : dailyPctByTickerDate.getOrDefault("SPX", Map.of());
        List<String> missingDates = new ArrayList<>();
        for (LocalDate d : expectedUsDates) {
            if (!spxSeries.containsKey(d)) {
                missingDates.add(d.toString());
            }
        }
        boolean complete = missingDates.isEmpty();
        LocalDate lastDate = expectedUsDates.get(expectedUsDates.size() - 1);

        List<String> focusTickers = List.of("SPX", "IXIC", "HXC", "SOXX", "BUG", "IGV", "KWEB", "GDX", "COPX", "XLE");
        List<HolidayThemeMove> moves = new ArrayList<>();
        boolean anyReversal = false;

        for (String tk : focusTickers) {
            UsWatchSpec spec = byTicker(tk);
            if (spec == null) continue;
            Map<LocalDate, BigDecimal> s = dailyPctByTickerDate == null
                    ? Map.of() : dailyPctByTickerDate.getOrDefault(tk, Map.of());
            BigDecimal lastPct = s.get(lastDate);

            // 若缺任一中间美东交易日，不展示完整区间累计
            boolean allPresent = true;
            double compound = 1.0;
            double priorCompound = 1.0;
            for (int i = 0; i < expectedUsDates.size(); i++) {
                LocalDate d = expectedUsDates.get(i);
                BigDecimal r = s.get(d);
                if (r == null) {
                    allPresent = false;
                    break;
                }
                double factor = 1.0 + r.doubleValue() / 100.0;
                compound *= factor;
                if (i < expectedUsDates.size() - 1) {
                    priorCompound *= factor;
                }
            }
            BigDecimal cumPct = allPresent
                    ? BigDecimal.valueOf((compound - 1.0) * 100.0).setScale(2, RoundingMode.HALF_UP)
                    : null;
            BigDecimal priorPct = allPresent
                    ? BigDecimal.valueOf((priorCompound - 1.0) * 100.0).setScale(2, RoundingMode.HALF_UP)
                    : null;

            boolean reversed = false;
            String note;
            if (!allPresent) {
                note = "区间缺日，暂不计算完整累计（最后一晚 " + signedPct(lastPct) + "）";
            } else {
                if (priorPct != null && lastPct != null
                        && priorPct.abs().doubleValue() >= 1.5
                        && lastPct.abs().doubleValue() >= 0.8
                        && priorPct.signum() != lastPct.signum()) {
                    reversed = true;
                    anyReversal = true;
                    note = String.format("中途反转：前段累计 %s，最后一晚回撤/反抽 %s（区间累计 %s）",
                            signedPct(priorPct), signedPct(lastPct), signedPct(cumPct));
                } else {
                    note = String.format("区间累计 %s（最后一晚 %s）", signedPct(cumPct), signedPct(lastPct));
                }
            }
            moves.add(new HolidayThemeMove(tk, spec.name(), cumPct, lastPct, reversed, note));
        }

        String summary;
        if (!complete) {
            summary = String.format("国内休市覆盖 %d 晚美股（%s 至 %s），缺失 %d 个中间美东交易日（%s），已暂停展示完整区间累计，优先参考最后一晚行情。",
                    expectedUsDates.size(), expectedUsDates.get(0), lastDate, missingDates.size(), String.join("、", missingDates));
        } else {
            summary = String.format("国内休市共累计 %d 晚美股常规盘（%s 至 %s），已按区间连乘汇总%s。",
                    expectedUsDates.size(), expectedUsDates.get(0), lastDate,
                    anyReversal ? "，部分板块出现前涨后跌/前跌后涨中途反转，开盘需防错判" : "");
        }
        return new HolidayWindowSummary(
                true,
                expectedUsDates.stream().map(LocalDate::toString).toList(),
                List.copyOf(missingDates),
                anyReversal,
                summary,
                List.copyOf(moves));
    }

    // =========================================================================
    // 5. 核心编排纯函数：构建行情表、正负榜、盘后警示、证据匹配与 A 股三档观察卡
    // =========================================================================

    public record EngineInput(
            LocalDate targetATradeDate,
            LocalDate latestUsTradeDate,
            List<LocalDate> sourceUsDates,
            boolean usMarketClosed,
            String usClosedReason,
            LocalDateTime infoCutoffAt,
            Map<String, RawUsQuote> rawQuotes,
            Map<String, VolatilityShadowResult> volatilityByTicker,
            HolidayWindowSummary holidayWindow,
            List<RawOvernightNews> rawNews,
            Map<String, BigDecimal> yesterdayASharePctByEtfCode
    ) {
    }

    public record ComputedBriefing(
            String headlineSummary,
            List<UsQuoteItem> benchmarks,
            List<RankedMoverItem> sectorTopUp,
            List<RankedMoverItem> sectorTopDown,
            List<RankedMoverItem> allSectors,
            List<RankedMoverItem> thematicTopUp,
            List<RankedMoverItem> thematicTopDown,
            List<RankedMoverItem> allThematics,
            List<UsQuoteItem> controls,
            List<AfterHoursAlertItem> afterHoursAlerts,
            List<NewsEvidenceItem> evidences,
            List<ThemeObservationCard> opportunityCards,
            List<ThemeObservationCard> avoidCards,
            List<ThemeObservationCard> waitCards
    ) {
    }

    public static ComputedBriefing compute(EngineInput in) {
        LocalDate targetUsDate = in.latestUsTradeDate();
        Map<String, RawUsQuote> rawMap = in.rawQuotes() == null ? Map.of() : in.rawQuotes();
        Map<String, VolatilityShadowResult> volMap = in.volatilityByTicker() == null ? Map.of() : in.volatilityByTicker();
        Map<String, BigDecimal> yestAShare = in.yesterdayASharePctByEtfCode() == null
                ? Map.of() : in.yesterdayASharePctByEtfCode();

        // 若美国单边休市（无新增常规盘），不复发旧行情信号，仍保留窗口内新增事件供核阅
        List<NewsEvidenceItem> evidences = buildFrozenEvidences(in.rawNews(), in.infoCutoffAt());
        if (in.usMarketClosed() || targetUsDate == null) {
            String headline = in.usClosedReason() != null && !in.usClosedReason().isBlank()
                    ? in.usClosedReason()
                    : "美股昨夜休市，无新增常规盘行情，今日 A 股不产出新的美股隔夜方向信号。";
            return new ComputedBriefing(
                    headline, List.of(), List.of(), List.of(), List.of(),
                    List.of(), List.of(), List.of(), List.of(), List.of(),
                    evidences, List.of(), List.of(), List.of());
        }

        // 1. 严格校验标普500 / 纳指是否与 targetUsDate 同一美东常规盘
        RawUsQuote rawSpx = validForDate(rawMap.get("SPX"), targetUsDate);
        RawUsQuote rawIxic = validForDate(rawMap.get("IXIC"), targetUsDate);
        BigDecimal spxPct = rawSpx == null ? null : rawSpx.pctChange();
        BigDecimal ixicPct = rawIxic == null ? null : rawIxic.pctChange();

        // 2. 构建全观察池标准报价项（区分常规盘与盘后延展）
        Map<String, UsQuoteItem> quoteByTicker = new LinkedHashMap<>();
        List<UsQuoteItem> benchmarks = new ArrayList<>();
        List<UsQuoteItem> sectors = new ArrayList<>();
        List<UsQuoteItem> thematics = new ArrayList<>();
        List<UsQuoteItem> controls = new ArrayList<>();

        for (UsWatchSpec spec : US_WATCH_CATALOG) {
            RawUsQuote raw = rawMap.get(spec.ticker());
            RawUsQuote aligned = validForDate(raw, targetUsDate);
            String missingReason = null;
            if (raw == null || raw.closePrice() == null) {
                missingReason = "报价缺失";
            } else if (aligned == null) {
                missingReason = "报价日期不匹配（收到 " + raw.regularSessionDate() + "，预期 " + targetUsDate + "）";
            }

            BigDecimal pct = aligned == null ? null : aligned.pctChange();
            BigDecimal excessSpx = (pct != null && spxPct != null && !"SPX".equals(spec.ticker()))
                    ? pct.subtract(spxPct).setScale(2, RoundingMode.HALF_UP) : null;
            BigDecimal excessIxic = (pct != null && ixicPct != null && !"IXIC".equals(spec.ticker()))
                    ? pct.subtract(ixicPct).setScale(2, RoundingMode.HALF_UP) : null;

            VolatilityShadowResult vol = volMap.get(spec.ticker());
            // 盘后延展仅在日期不早于 targetUsDate 且有效非空时纳入（避免周一误把上周五盘后写成当前异动）
            BigDecimal ahPrice = null;
            BigDecimal ahPct = null;
            String ahTimeEt = null;
            String ahPhase = null;
            String ahCapturedAt = null;
            if (aligned != null && aligned.afterHoursPrice() != null && aligned.afterHoursPct() != null
                    && aligned.afterHoursDate() != null && !aligned.afterHoursDate().isBefore(targetUsDate)) {
                ahPrice = aligned.afterHoursPrice();
                ahPct = aligned.afterHoursPct();
                ahTimeEt = aligned.afterHoursTimeEt();
                ahPhase = UsTradingCalendar.describeAfterHoursPhase(targetUsDate, in.infoCutoffAt());
                ahCapturedAt = aligned.afterHoursCapturedAt();
            }

            UsQuoteItem item = new UsQuoteItem(
                    aligned != null ? aligned.symbol() : (spec.tencentSymbol() != null ? spec.tencentSymbol() : spec.sinaSymbol()),
                    spec.ticker(),
                    spec.name(),
                    spec.bucket(),
                    spec.marketExposure(),
                    aligned == null ? null : aligned.closePrice(),
                    aligned == null ? null : aligned.prevClose(),
                    pct,
                    excessSpx,
                    excessIxic,
                    aligned == null ? null : aligned.source(),
                    aligned == null ? null : targetUsDate.toString(),
                    aligned == null ? null : aligned.regularSessionTimeEt(),
                    ahPrice, ahPct, ahTimeEt, ahPhase, ahCapturedAt,
                    vol == null ? null : vol.status(),
                    vol == null ? null : vol.sampleStd60dPp(),
                    vol == null ? null : vol.zScore60d(),
                    vol == null ? null : vol.note(),
                    missingReason);

            quoteByTicker.put(spec.ticker(), item);
            switch (spec.bucket()) {
                case UsOvernightDTO.BUCKET_INDEX -> benchmarks.add(item);
                case UsOvernightDTO.BUCKET_SECTOR_SPDR -> sectors.add(item);
                case UsOvernightDTO.BUCKET_THEMATIC -> thematics.add(item);
                default -> controls.add(item);
            }
        }

        // 3. 构建 11 行业榜与 10 细分主题榜（按日涨跌幅降序；正榜只留 >0 允许空榜，负榜只留 <0 允许空榜）
        List<RankedMoverItem> allSectors = rankBucket(sectors, quoteByTicker, evidences, spxPct);
        List<RankedMoverItem> sectorTopUp = topUp(allSectors, 3);
        List<RankedMoverItem> sectorTopDown = topDown(allSectors, 3);

        List<RankedMoverItem> allThematics = rankBucket(thematics, quoteByTicker, evidences, spxPct);
        List<RankedMoverItem> thematicTopUp = topUp(allThematics, 3);
        List<RankedMoverItem> thematicTopDown = topDown(allThematics, 3);

        // 4. 盘后显著异动独立警示条（|盘后涨跌| >= 3% 或盘后财报快讯触发，与常规盘严格隔离）
        List<AfterHoursAlertItem> afterHoursAlerts = detectAfterHoursAlerts(
                quoteByTicker, evidences, targetUsDate, in.infoCutoffAt());

        // 5. 生成 A 股开盘三档观察卡（机会观察 / 暂避风险 / 等待确认）
        List<ThemeObservationCard> opportunityCards = new ArrayList<>();
        List<ThemeObservationCard> avoidCards = new ArrayList<>();
        List<ThemeObservationCard> waitCards = new ArrayList<>();

        for (ThemeMappingSpec tm : THEME_MAPPINGS) {
            List<ThemeObservationCard> built = evaluateThemeMapping(
                    tm, quoteByTicker, evidences, spxPct, yestAShare, targetUsDate);
            for (ThemeObservationCard card : built) {
                switch (card.tier()) {
                    case UsOvernightDTO.TIER_OPPORTUNITY -> opportunityCards.add(card);
                    case UsOvernightDTO.TIER_AVOID -> avoidCards.add(card);
                    default -> waitCards.add(card);
                }
            }
        }

        // 排序：强传导在前
        Comparator<ThemeObservationCard> cardSort = Comparator
                .comparingInt((ThemeObservationCard c) -> couplingRank(c.couplingStrength()))
                .thenComparing(ThemeObservationCard::themeKey);
        opportunityCards.sort(cardSort);
        avoidCards.sort(cardSort);
        waitCards.sort(cardSort);

        String headline = buildHeadlineSummary(
                targetUsDate, rawSpx, rawIxic,
                thematicTopUp, thematicTopDown, sectorTopUp, sectorTopDown,
                opportunityCards.size(), avoidCards.size(), afterHoursAlerts.size(), in.holidayWindow());

        return new ComputedBriefing(
                headline,
                List.copyOf(benchmarks),
                sectorTopUp, sectorTopDown, allSectors,
                thematicTopUp, thematicTopDown, allThematics,
                List.copyOf(controls),
                afterHoursAlerts,
                evidences,
                List.copyOf(opportunityCards),
                List.copyOf(avoidCards),
                List.copyOf(waitCards));
    }

    private static List<RankedMoverItem> rankBucket(
            List<UsQuoteItem> items,
            Map<String, UsQuoteItem> allQuotes,
            List<NewsEvidenceItem> evidences,
            BigDecimal spxPct) {
        List<RankedMoverItem> ranked = new ArrayList<>();
        for (UsQuoteItem q : items) {
            String tag = classifyTrialSignal(q.pctChange(), q.excessVsSpxPp());
            String tagLabel = signalTagLabel(tag);
            List<String> matchedEvs = matchEvidencesForTicker(q.ticker(), evidences);

            // 同业对照校验（如有配置）
            ThemeMappingSpec mapping = findMappingByPrimaryTicker(q.ticker());
            PeerCheck peer = evaluatePeerConsensus(q, mapping, allQuotes);

            // 归因分层（严禁把“同业也跌”当原因）
            ReasonResult reason = buildReasonSummary(q, peer, matchedEvs, evidences, spxPct);
            ranked.add(new RankedMoverItem(
                    q, tag, tagLabel, peer.code(), peer.summary(),
                    reason.tier(), reasonTierLabel(reason.tier()), reason.summary(), matchedEvs));
        }
        ranked.sort((a, b) -> {
            BigDecimal pa = a.quote().pctChange();
            BigDecimal pb = b.quote().pctChange();
            if (pa == null && pb == null) return a.quote().ticker().compareTo(b.quote().ticker());
            if (pa == null) return 1;
            if (pb == null) return -1;
            return pb.compareTo(pa);
        });
        return List.copyOf(ranked);
    }

    private static List<RankedMoverItem> topUp(List<RankedMoverItem> sortedDesc, int limit) {
        return sortedDesc.stream()
                .filter(r -> r.quote().hasValidRegularClose() && r.quote().pctChange().signum() > 0)
                .limit(limit)
                .toList();
    }

    private static List<RankedMoverItem> topDown(List<RankedMoverItem> sortedDesc, int limit) {
        List<RankedMoverItem> neg = new ArrayList<>(sortedDesc.stream()
                .filter(r -> r.quote().hasValidRegularClose() && r.quote().pctChange().signum() < 0)
                .toList());
        neg.sort(Comparator.comparing(r -> r.quote().pctChange()));
        return neg.size() <= limit ? List.copyOf(neg) : List.copyOf(neg.subList(0, limit));
    }

    static String classifyTrialSignal(BigDecimal pctChange, BigDecimal excessVsSpxPp) {
        if (pctChange == null || excessVsSpxPp == null) {
            return UsOvernightDTO.SIGNAL_NORMAL;
        }
        if (pctChange.compareTo(TRIAL_ABS_PCT) >= 0 && excessVsSpxPp.compareTo(TRIAL_EXCESS_PP) >= 0) {
            return UsOvernightDTO.SIGNAL_STRONG_UP;
        }
        if (pctChange.compareTo(TRIAL_ABS_PCT.negate()) <= 0 && excessVsSpxPp.compareTo(TRIAL_EXCESS_PP.negate()) <= 0) {
            return UsOvernightDTO.SIGNAL_STRONG_DOWN;
        }
        if (pctChange.signum() > 0 && excessVsSpxPp.compareTo(RELATIVE_STRONG_EXCESS_PP) >= 0) {
            return UsOvernightDTO.SIGNAL_RELATIVE_STRONG;
        }
        return UsOvernightDTO.SIGNAL_NORMAL;
    }

    private record PeerCheck(String code, String summary, boolean alignedWithPrimary, boolean leaderDiverged) {
    }

    private static PeerCheck evaluatePeerConsensus(
            UsQuoteItem primary, ThemeMappingSpec tm, Map<String, UsQuoteItem> allQuotes) {
        if (primary == null || !primary.hasValidRegularClose() || tm == null) {
            return new PeerCheck("NO_PEER", "无同类对照或暂无有效报价", true, false);
        }
        int dir = primary.pctChange().signum();
        int peerAligned = 0;
        int peerOpposed = 0;
        List<String> parts = new ArrayList<>();
        for (String pt : tm.peerEtfs()) {
            UsQuoteItem pq = allQuotes.get(pt);
            if (pq == null || !pq.hasValidRegularClose()) continue;
            parts.add(pt + " " + signedPct(pq.pctChange()));
            if (pq.pctChange().signum() == dir && dir != 0) peerAligned++;
            else if (pq.pctChange().signum() == -dir && pq.pctChange().abs().doubleValue() >= 0.4) peerOpposed++;
        }
        int leaderAligned = 0;
        int leaderOpposed = 0;
        for (String lt : tm.leaderTickers()) {
            UsQuoteItem lq = allQuotes.get(lt);
            if (lq == null || !lq.hasValidRegularClose()) continue;
            if (parts.size() < 4) parts.add(lt + " " + signedPct(lq.pctChange()));
            if (lq.pctChange().signum() == dir && dir != 0) leaderAligned++;
            else if (lq.pctChange().signum() == -dir && lq.pctChange().abs().doubleValue() >= 0.8) leaderOpposed++;
        }
        if (parts.isEmpty()) {
            return new PeerCheck("NO_PEER", "单标的观察，无外部同类对照", true, false);
        }
        if (peerOpposed > 0) {
            return new PeerCheck("DIVERGED", "同类 ETF 分化（" + String.join(" / ", parts) + "）", false, true);
        }
        if (leaderOpposed >= 2 && leaderAligned == 0) {
            return new PeerCheck("LEADER_DIVERGED", "龙头走势分化（" + String.join(" / ", parts) + "）", false, true);
        }
        if (peerAligned > 0 || leaderAligned >= 2) {
            return new PeerCheck("CONSENSUS", "同业共振（" + String.join(" / ", parts) + "）", true, false);
        }
        return new PeerCheck("MIXED", "对照：" + String.join(" / ", parts), true, false);
    }

    private record ReasonResult(String tier, String summary) {
    }

    private static ReasonResult buildReasonSummary(
            UsQuoteItem q, PeerCheck peer, List<String> matchedEvs,
            List<NewsEvidenceItem> allEvidences, BigDecimal spxPct) {
        if (!q.hasValidRegularClose()) {
            return new ReasonResult(UsOvernightDTO.REASON_PENDING,
                    q.missingReason() != null ? q.missingReason() : "常规盘有效报价缺失");
        }
        String structure;
        if (spxPct != null && q.pctChange().signum() != 0 && spxPct.signum() != 0
                && q.pctChange().signum() != spxPct.signum()) {
            structure = q.pctChange().signum() > 0 ? "逆势跑赢标普 " + signedPp(q.excessVsSpxPp())
                    : "逆势走弱，跑输标普 " + signedPp(q.excessVsSpxPp());
        } else if (q.excessVsSpxPp() != null) {
            structure = "与大盘同向，相对标普 " + signedPp(q.excessVsSpxPp());
        } else {
            structure = "常规盘 " + signedPct(q.pctChange());
        }

        if (matchedEvs.isEmpty()) {
            return new ReasonResult(
                    UsOvernightDTO.REASON_PENDING,
                    structure + "；价格表现已确认，直接催化原因待核实（当前隔夜库未抓到对应一级报道）。");
        }
        Map<String, NewsEvidenceItem> evMap = new LinkedHashMap<>();
        for (NewsEvidenceItem e : allEvidences) evMap.put(e.evidenceId(), e);
        NewsEvidenceItem top = evMap.get(matchedEvs.get(0));
        if (top == null) {
            return new ReasonResult(UsOvernightDTO.REASON_PENDING, structure + "；直接原因待核实。");
        }
        boolean purePriceOnly = isPurePriceChatter(top.title());
        if (purePriceOnly && matchedEvs.size() == 1) {
            return new ReasonResult(
                    UsOvernightDTO.REASON_PENDING,
                    structure + "；仅见盘面涨跌播报（" + top.evidenceId() + "），具体基本面原因待核实。");
        }
        String tier = UsOvernightDTO.EVIDENCE_OFFICIAL.equals(top.evidenceClass())
                || UsOvernightDTO.EVIDENCE_MEDIA.equals(top.evidenceClass())
                ? UsOvernightDTO.REASON_REPORTED
                : UsOvernightDTO.REASON_CONCURRENT;
        String evTag = "[" + String.join("/", matchedEvs.subList(0, Math.min(2, matchedEvs.size()))) + "]";
        return new ReasonResult(tier, structure + "；关联线索 " + evTag + "：" + truncate(top.title(), 54));
    }

    /** 评估单组美股主题 → A 股观察卡（支持出口管制双向分流与强制等待确认规则）。 */
    private static List<ThemeObservationCard> evaluateThemeMapping(
            ThemeMappingSpec tm,
            Map<String, UsQuoteItem> quotes,
            List<NewsEvidenceItem> evidences,
            BigDecimal spxPct,
            Map<String, BigDecimal> yestAShare,
            LocalDate usTradeDate) {
        UsQuoteItem primary = quotes.get(tm.primaryTicker());
        // 缺少有效报价或缺失标普基准 -> 仅在强关联时产出等待确认卡，否则跳过避免噪音
        if (primary == null || !primary.hasValidRegularClose() || spxPct == null) {
            if (!UsOvernightDTO.COUPLING_STRONG.equals(tm.couplingStrength())) {
                return List.of();
            }
            return List.of(buildCard(tm, UsOvernightDTO.TIER_WAIT_CONFIRM, "NEUTRAL",
                    "开盘等待核验",
                    "海外行情或标普基准缺失，暂停输出方向结论。",
                    "报价缺失，待补齐后再分类。",
                    UsOvernightDTO.REASON_PENDING, List.of(), tm.mappedEtfs()));
        }

        String sigTag = classifyTrialSignal(primary.pctChange(), primary.excessVsSpxPp());
        PeerCheck peer = evaluatePeerConsensus(primary, tm, quotes);

        // 检查单只龙头大波动但板块未达阈值的「个股特有事件」
        UsQuoteItem extremeLeader = null;
        for (String lt : tm.leaderTickers()) {
            UsQuoteItem lq = quotes.get(lt);
            if (lq != null && lq.hasValidRegularClose() && lq.pctChange().abs().doubleValue() >= 3.0) {
                if (extremeLeader == null || lq.pctChange().abs().compareTo(extremeLeader.pctChange().abs()) > 0) {
                    extremeLeader = lq;
                }
            }
        }

        // 无显著异动且无极强龙头波动 -> 不占首屏卡片位
        if (UsOvernightDTO.SIGNAL_NORMAL.equals(sigTag) && extremeLeader == null) {
            return List.of();
        }

        List<String> matchedEvs = matchEvidencesForTheme(tm, evidences);
        boolean hasExportControl = containsExportControlEvidence(matchedEvs, evidences);
        String domesticNote = buildDomesticContextNote(tm, yestAShare);

        // 1. 弱关联行业（地产/金融/必选消费）：严禁提升为机会或暂避，仅保留等待确认参考
        if (UsOvernightDTO.COUPLING_WEAK.equals(tm.couplingStrength())) {
            if (UsOvernightDTO.SIGNAL_NORMAL.equals(sigTag)) return List.of();
            return List.of(buildCard(tm, UsOvernightDTO.TIER_WAIT_CONFIRM, "NEUTRAL",
                    "弱关联参考（主看国内变量）",
                    formatOverseasSummary(primary, peer, extremeLeader),
                    domesticNote + " 属弱传导行业，美股波动不作为 A 股开盘方向依据。",
                    matchedEvs.isEmpty() ? UsOvernightDTO.REASON_PENDING : UsOvernightDTO.REASON_CONCURRENT,
                    matchedEvs, tm.mappedEtfs()));
        }

        // 2. 仅个股大波动但板块 ETF 本身未达阈值 -> 个股特有事件，强制等待确认
        if (UsOvernightDTO.SIGNAL_NORMAL.equals(sigTag) && extremeLeader != null) {
            return List.of(buildCard(tm, UsOvernightDTO.TIER_WAIT_CONFIRM, "NEUTRAL",
                    "个股异动 · 等待行业确认",
                    extremeLeader.name() + " " + signedPct(extremeLeader.pctChange())
                            + "，但板块 " + primary.ticker() + " 仅 " + signedPct(primary.pctChange()) + "（未形成行业共振）。",
                    "单只海外龙头波动不得直接扩展至整个国内产业链，先查是否为个股特有事件。",
                    matchedEvs.isEmpty() ? UsOvernightDTO.REASON_PENDING : UsOvernightDTO.REASON_CONCURRENT,
                    matchedEvs, tm.mappedEtfs()));
        }

        // 3. 出口管制/芯片禁令/反倾销关税双向分流（严禁给半导体/光伏贴单一方向）
        if (tm.exportControlSensitive() && hasExportControl && "semiconductor".equals(tm.themeKey())) {
            List<MappedEtfSpec> overseasSupply = tm.mappedEtfs().stream()
                    .filter(e -> "515880".equals(e.code())).toList();
            List<MappedEtfSpec> domesticSub = tm.mappedEtfs().stream()
                    .filter(e -> !"515880".equals(e.code())).toList();
            List<ThemeObservationCard> split = new ArrayList<>();
            if (!overseasSupply.isEmpty()) {
                ThemeMappingSpec supSpec = new ThemeMappingSpec(
                        "semiconductor_supply", "海外算力供应链（出口管制承压）",
                        tm.primaryTicker(), tm.peerEtfs(), tm.leaderTickers(),
                        UsOvernightDTO.COUPLING_STRONG,
                        "命中出口管制/关税线索，海外芯片与算力需求预期受抑，优先防海外供应链低开。",
                        "515880 通信设备含光模块等海外算力敞口，与国产替代设备逻辑不同。",
                        "若管制落地弱于预期或盘中放量翻红，解除承压判断。",
                        tm.confirmCondition(), tm.invalidateCondition(), true, overseasSupply);
                split.add(buildCard(supSpec, UsOvernightDTO.TIER_AVOID, "BEARISH",
                        "开盘承压，10:00 再核对",
                        formatOverseasSummary(primary, peer, extremeLeader),
                        "已按出口管制规则与国产替代拆列。" + domesticNote,
                        UsOvernightDTO.REASON_REPORTED, matchedEvs, overseasSupply));
            }
            if (!domesticSub.isEmpty()) {
                ThemeMappingSpec subSpec = new ThemeMappingSpec(
                        "semiconductor_domestic", "国产替代半导体（出口管制双向分歧）",
                        tm.primaryTicker(), tm.peerEtfs(), tm.leaderTickers(),
                        UsOvernightDTO.COUPLING_STRONG,
                        "出口管制对海外算力偏空但可能催化国产替代自主可控，存在明显双向分歧，强制等待开盘资金定调。",
                        "512480 / 588200 / 588170 兼具国产替代属性，不可直接套用美股半导体单向利空。",
                        "若盘中跟跌破开盘价则归于风险扩散；若放量走强则确认为国产替代独立主线。",
                        "观察 09:26–10:00 国产设备/材料龙头是否放量独立翻红。",
                        "若与海外供应链同跌且 10:00 位于昨收与开盘价下方，放弃反转预期。",
                        true, domesticSub);
                split.add(buildCard(subSpec, UsOvernightDTO.TIER_WAIT_CONFIRM, "NEUTRAL",
                        "政策分歧 · 10:00 看资金定调",
                        formatOverseasSummary(primary, peer, extremeLeader),
                        "命中出口管制/关税关键词，强制降级等待确认，禁止单一贴标。" + domesticNote,
                        UsOvernightDTO.REASON_REPORTED, matchedEvs, domesticSub));
            }
            return split;
        }

        // 4. 相对强势提示（如 IGV +0.89% 但相对标普 +1.73pp）：放入等待确认并清晰标明“相对强势”
        if (UsOvernightDTO.SIGNAL_RELATIVE_STRONG.equals(sigTag)) {
            return List.of(buildCard(tm, UsOvernightDTO.TIER_WAIT_CONFIRM, "BULLISH",
                    "相对强势 · 开盘观察承接",
                    formatOverseasSummary(primary, peer, extremeLeader) + "（绝对涨幅 <1% 但显著跑赢标普）",
                    domesticNote + " 属相对强势候选，强度低于高涨幅领涨板块，需结合开盘量价确认。",
                    matchedEvs.isEmpty() ? UsOvernightDTO.REASON_PENDING : UsOvernightDTO.REASON_CONCURRENT,
                    matchedEvs, tm.mappedEtfs()));
        }

        // 5. 同业分化强制降级等待确认
        if (!peer.alignedWithPrimary()) {
            return List.of(buildCard(tm, UsOvernightDTO.TIER_WAIT_CONFIRM, "NEUTRAL",
                    "同业分化 · 等待开盘确认",
                    formatOverseasSummary(primary, peer, extremeLeader),
                    "同类 ETF 或核心龙头走势分化，海外共振证据不足，强制降级等待确认。" + domesticNote,
                    matchedEvs.isEmpty() ? UsOvernightDTO.REASON_PENDING : UsOvernightDTO.REASON_CONCURRENT,
                    matchedEvs, tm.mappedEtfs()));
        }

        // 6. 正常强上涨 → 机会观察；强下跌 → 暂避风险（均写清作用时段：开盘至 10:00）
        String reasonTier = matchedEvs.isEmpty() ? UsOvernightDTO.REASON_PENDING : UsOvernightDTO.REASON_REPORTED;
        if (UsOvernightDTO.SIGNAL_STRONG_UP.equals(sigTag)) {
            return List.of(buildCard(tm, UsOvernightDTO.TIER_OPPORTUNITY, "BULLISH",
                    "开盘观察，10:00 核验延续",
                    formatOverseasSummary(primary, peer, extremeLeader),
                    domesticNote,
                    reasonTier, matchedEvs, tm.mappedEtfs()));
        }
        return List.of(buildCard(tm, UsOvernightDTO.TIER_AVOID, "BEARISH",
                "开盘承压，10:00 再核对",
                formatOverseasSummary(primary, peer, extremeLeader),
                domesticNote,
                reasonTier, matchedEvs, tm.mappedEtfs()));
    }

    private static ThemeObservationCard buildCard(
            ThemeMappingSpec tm, String tier, String direction, String windowLabel,
            String overseasSummary, String domesticNote, String reasonTier,
            List<String> evidenceIds, List<MappedEtfSpec> etfs) {
        List<EtfTimelineCheck> placeholders = new ArrayList<>();
        for (MappedEtfSpec e : etfs) {
            placeholders.add(new EtfTimelineCheck(
                    e.code(), e.name(), null, null, null, null, null, null,
                    null, null, null, null, null, null, null, false,
                    null, UsOvernightDTO.CLOSE_PENDING, null, null, null,
                    UsOvernightDTO.VALID_PRE_OPEN, "待开盘核验", "盘前已冻结，等待 09:26 集合竞价与 10:00 核验"));
        }
        return new ThemeObservationCard(
                tm.themeKey(), tm.themeName(), tier, tierLabel(tier), direction, windowLabel,
                tm.couplingStrength(), couplingLabel(tm.couplingStrength()),
                tm.transmissionMechanism(), overseasSummary, tm.purityNote(),
                tm.reverseScenario(), tm.confirmCondition(), tm.invalidateCondition(),
                domesticNote, reasonTier, reasonTierLabel(reasonTier),
                List.copyOf(evidenceIds), List.copyOf(placeholders),
                UsOvernightDTO.VALID_PRE_OPEN, "盘前冻结", "盘前判断已记录，待开盘后四栏逐点核验");
    }

    /** 检测盘后显著异动（|盘后涨跌| >= 3% 或命中盘后财报/指引快讯，严格与常规盘隔离）。 */
    private static List<AfterHoursAlertItem> detectAfterHoursAlerts(
            Map<String, UsQuoteItem> quotes,
            List<NewsEvidenceItem> evidences,
            LocalDate targetUsDate,
            LocalDateTime infoCutoffAt) {
        List<AfterHoursAlertItem> out = new ArrayList<>();
        for (UsQuoteItem q : quotes.values()) {
            if (!q.hasValidRegularClose()) continue;
            boolean bigAhMove = q.afterHoursPrice() != null && q.afterHoursPct() != null
                    && q.afterHoursPct().abs().compareTo(AFTER_HOURS_ALERT_PCT) >= 0;
            List<String> earningsEvs = findEarningsEvidencesForTicker(q.ticker(), evidences);
            if (!bigAhMove && earningsEvs.isEmpty()) continue;
            if (!bigAhMove && q.afterHoursPrice() == null && earningsEvs.isEmpty()) continue;

            List<String> themes = new ArrayList<>();
            List<String> etfs = new ArrayList<>();
            for (ThemeMappingSpec tm : THEME_MAPPINGS) {
                if (tm.primaryTicker().equals(q.ticker())
                        || tm.peerEtfs().contains(q.ticker())
                        || tm.leaderTickers().contains(q.ticker())) {
                    themes.add(tm.themeName());
                    for (MappedEtfSpec e : tm.mappedEtfs()) {
                        if (!etfs.contains(e.name() + "(" + e.code() + ")")) {
                            etfs.add(e.name() + "(" + e.code() + ")");
                        }
                    }
                }
            }
            String trigger = bigAhMove && !earningsEvs.isEmpty()
                    ? "盘后财报/指引催化且延展波动 " + signedPct(q.afterHoursPct())
                    : (bigAhMove ? "盘后延展大幅异动 " + signedPct(q.afterHoursPct()) : "盘后财报/指引新披露（报价待确认）");
            String phase = q.afterHoursPhase() != null
                    ? q.afterHoursPhase()
                    : UsTradingCalendar.describeAfterHoursPhase(targetUsDate, infoCutoffAt);
            out.add(new AfterHoursAlertItem(
                    q.ticker(), q.name(), q.closePrice(),
                    q.afterHoursPrice(), q.afterHoursPct(),
                    q.afterHoursTimeEt(), phase,
                    q.afterHoursCapturedAt() != null ? q.afterHoursCapturedAt() : (infoCutoffAt == null ? null : infoCutoffAt.format(DT_FMT)),
                    trigger, themes, etfs, earningsEvs));
        }
        out.sort((a, b) -> {
            BigDecimal pa = a.afterHoursPct() == null ? BigDecimal.ZERO : a.afterHoursPct().abs();
            BigDecimal pb = b.afterHoursPct() == null ? BigDecimal.ZERO : b.afterHoursPct().abs();
            return pb.compareTo(pa);
        });
        return out.size() <= 6 ? List.copyOf(out) : List.copyOf(out.subList(0, 6));
    }

    // =========================================================================
    // 6. 四栏核验纯函数（盘前判断永不被覆盖，仅更新右侧实时/收盘核验状态）
    // =========================================================================

    public static EtfTimelineCheck evaluateEtfTimeline(
            String tier,
            EtfTimelineCheck raw,
            BigDecimal benchmarkFullDayPct) {
        if (raw == null) return null;
        BigDecimal openGap = pctChange(raw.prevClose(), raw.openPrice());
        BigDecimal ret1000 = pctChange(raw.openPrice(), raw.price1000());
        BigDecimal intraday = pctChange(raw.openPrice(), raw.closePrice());
        BigDecimal fullDay = pctChange(raw.prevClose(), raw.closePrice());

        // 最新动态表现（未收盘时使用盘中最新快照，严格标注 latestIsIntraday）
        BigDecimal refPrice = UsOvernightDTO.CLOSE_SETTLED.equals(raw.closeStatus()) && raw.closePrice() != null
                ? raw.closePrice()
                : (raw.latestPrice() != null ? raw.latestPrice() : raw.price1000());
        BigDecimal refVsPrev = pctChange(raw.prevClose(), refPrice);
        BigDecimal refVsOpen = pctChange(raw.openPrice(), refPrice);

        String statusCode;
        String statusLabel;
        String statusNote;
        String suffix = UsOvernightDTO.CLOSE_SETTLED.equals(raw.closeStatus())
                ? "（收盘已结算）"
                : (raw.latestTime() != null ? "（" + raw.latestTime() + " 盘中快照，尚未收盘）" : "");

        if (raw.openPrice() == null) {
            statusCode = UsOvernightDTO.VALID_PRE_OPEN;
            statusLabel = "待开盘核验";
            statusNote = "尚未采集到有效开盘价（竞价无成交或未开盘）。";
        } else if (UsOvernightDTO.TIER_OPPORTUNITY.equals(tier)) {
            if (refVsOpen != null && refVsOpen.doubleValue() < -0.10) {
                statusCode = UsOvernightDTO.VALID_INVALIDATED;
                statusLabel = "机会判断已失效 · 跌破开盘价";
                statusNote = String.format("开盘 %s，后续回落至开盘价下方（较开盘 %s），按盘前纪律撤销追强%s。",
                        signedPct(openGap), signedPct(refVsOpen), suffix);
            } else if (ret1000 != null && ret1000.doubleValue() >= 0.30) {
                statusCode = UsOvernightDTO.VALID_CONTINUING;
                statusLabel = "10:00 强势延续";
                statusNote = String.format("开盘 %s，约 10:00 相对开盘 %s%s，承接有效%s。",
                        signedPct(openGap), signedPct(ret1000),
                        refVsPrev != null ? "，最新相对昨收 " + signedPct(refVsPrev) : "", suffix);
            } else if (refVsOpen != null && refVsOpen.signum() >= 0) {
                statusCode = UsOvernightDTO.VALID_CONTINUING;
                statusLabel = "维持开盘价上方";
                statusNote = String.format("开盘 %s，现相对开盘 %s%s。",
                        signedPct(openGap), signedPct(refVsOpen), suffix);
            } else {
                statusCode = UsOvernightDTO.VALID_PENDING;
                statusLabel = "已开盘 · 待 10:00 核验";
                statusNote = "开盘 " + signedPct(openGap) + "，等待约 10:00 延续核验。";
            }
        } else if (UsOvernightDTO.TIER_AVOID.equals(tier)) {
            boolean recoveredPrev = refVsPrev != null && refVsPrev.doubleValue() >= 0.20;
            boolean beatBench = refVsPrev != null && benchmarkFullDayPct != null
                    && refVsPrev.subtract(benchmarkFullDayPct).doubleValue() >= 0.30;
            if (recoveredPrev && (benchmarkFullDayPct == null || beatBench)) {
                statusCode = UsOvernightDTO.VALID_REVERSED_UP;
                statusLabel = "低开后反转 · 暂避已失效";
                statusNote = String.format("开盘 %s%s，后续收复昨收（相对昨收 %s%s），海外利空压制解除%s。",
                        signedPct(openGap),
                        ret1000 != null ? "，约 10:00 较开盘 " + signedPct(ret1000) : "",
                        signedPct(refVsPrev),
                        benchmarkFullDayPct != null ? "，同期沪深300 " + signedPct(benchmarkFullDayPct) : "",
                        suffix);
            } else if (ret1000 != null && ret1000.doubleValue() < 0) {
                statusCode = UsOvernightDTO.VALID_STILL_WEAK;
                statusLabel = "10:00 仍弱 · 风险未解除";
                statusNote = String.format("开盘 %s，约 10:00 较开盘 %s，海外承压延续%s。",
                        signedPct(openGap), signedPct(ret1000), suffix);
            } else if (openGap != null && openGap.signum() < 0) {
                statusCode = UsOvernightDTO.VALID_STILL_WEAK;
                statusLabel = "开盘低开兑现";
                statusNote = "开盘 " + signedPct(openGap) + "，等待 10:00 复核是否继续走弱或反抽。";
            } else {
                statusCode = UsOvernightDTO.VALID_PENDING;
                statusLabel = "未显著低开 · 观察承接";
                statusNote = "开盘 " + signedPct(openGap) + "，未见明显海外低开冲击，持续跟踪。";
            }
        } else {
            statusCode = UsOvernightDTO.VALID_PENDING;
            statusLabel = UsOvernightDTO.CLOSE_SETTLED.equals(raw.closeStatus()) ? "已收盘记录" : "盘中跟踪中";
            statusNote = String.format("开盘 %s%s%s。",
                    signedPct(openGap),
                    ret1000 != null ? " · 约10:00较开盘 " + signedPct(ret1000) : "",
                    refVsPrev != null ? " · 相对昨收 " + signedPct(refVsPrev) : "");
        }

        return new EtfTimelineCheck(
                raw.etfCode(), raw.etfName(), raw.prevClose(),
                raw.openPrice(), raw.openSource(), raw.openCapturedAt(),
                openGap, raw.openPremiumPct(),
                raw.price1000(), raw.price1000Time(), raw.price1000Source(),
                ret1000, raw.turnover1000Yuan(),
                raw.latestPrice(), raw.latestTime(), raw.latestIsIntraday(),
                raw.closePrice(), raw.closeStatus(), intraday, fullDay, benchmarkFullDayPct,
                statusCode, statusLabel, statusNote);
    }

    /** 将多个 ETF 的核验状态汇总回整张观察卡的顶部验证徽标（绝不修改左侧盘前 tier）。 */
    public static ThemeObservationCard attachOutcomesToCard(
            ThemeObservationCard card,
            Map<String, EtfTimelineCheck> outcomeByCode,
            BigDecimal benchmarkFullDayPct) {
        if (card == null) return null;
        List<EtfTimelineCheck> enriched = new ArrayList<>();
        int invalidated = 0, reversed = 0, continuing = 0, stillWeak = 0;
        for (EtfTimelineCheck base : card.etfChecks()) {
            EtfTimelineCheck live = outcomeByCode == null ? null : outcomeByCode.get(base.etfCode());
            EtfTimelineCheck evaluated = evaluateEtfTimeline(card.tier(), live != null ? live : base, benchmarkFullDayPct);
            enriched.add(evaluated);
            switch (evaluated.validationStatus()) {
                case UsOvernightDTO.VALID_INVALIDATED -> invalidated++;
                case UsOvernightDTO.VALID_REVERSED_UP -> reversed++;
                case UsOvernightDTO.VALID_CONTINUING -> continuing++;
                case UsOvernightDTO.VALID_STILL_WEAK -> stillWeak++;
                default -> { /* skip */ }
            }
        }
        String cardStatus = card.cardValidationStatus();
        String cardLabel = card.cardValidationLabel();
        String cardNote = card.cardValidationNote();
        if (invalidated > 0) {
            cardStatus = UsOvernightDTO.VALID_INVALIDATED;
            cardLabel = "机会条件部分/全部失效";
            cardNote = "存在映射 ETF 跌破开盘价，已触发盘前失效条件（左侧 08:15 原判保持只读留痕）。";
        } else if (reversed > 0) {
            cardStatus = UsOvernightDTO.VALID_REVERSED_UP;
            cardLabel = "低开后反转 · 暂避解除";
            cardNote = "映射 ETF 已收复昨收并跑赢或强于预期，盘前开盘承压判断解除（原判留痕）。";
        } else if (continuing > 0) {
            cardStatus = UsOvernightDTO.VALID_CONTINUING;
            cardLabel = "开盘后延续确认";
            cardNote = "约 10:00 及后续表现位于开盘价上方，符合盘前延续确认条件。";
        } else if (stillWeak > 0) {
            cardStatus = UsOvernightDTO.VALID_STILL_WEAK;
            cardLabel = "开盘承压兑现 · 仍偏弱";
            cardNote = "开盘低开且约 10:00 仍弱于开盘价，盘前暂避判断持续有效。";
        }
        return new ThemeObservationCard(
                card.themeKey(), card.themeName(), card.tier(), card.tierLabel(), card.direction(),
                card.activeWindowLabel(), card.couplingStrength(), card.couplingLabel(),
                card.transmissionMechanism(), card.overseasSummary(), card.purityNote(),
                card.reverseScenario(), card.confirmCondition(), card.invalidateCondition(),
                card.domesticNote(), card.reasonTier(), card.reasonTierLabel(),
                card.evidenceIds(), List.copyOf(enriched),
                cardStatus, cardLabel, cardNote);
    }

    // =========================================================================
    // 7. 严格按 (targetATradeDate, etfCode) 去重的验证账本聚合
    // =========================================================================

    public record DedupAttributionSummary(
            String etfCode,
            String etfName,
            String dedupBucket,
            String dedupDirection,
            int themeCount
    ) {
    }

    /**
     * 将同日多主题映射归并到唯一 ETF 维度：
     * <ul>
     *   <li>同日同一 ETF 命中多个同向主题：合并保留 1 笔，{@code themeCount > 1}；</li>
     *   <li>同日同一 ETF 同时命中机会与暂避（方向冲突）：自动归为 {@code CONFLICT_WAIT}，绝不重复计入机会或暂避；</li>
     *   <li>未命中的映射池 ETF 保留为 {@code NO_SIGNAL} 作为无信号基线对照。</li>
     * </ul>
     */
    public static Map<String, DedupAttributionSummary> deduplicateEtfAttributions(
            List<ThemeObservationCard> opportunityCards,
            List<ThemeObservationCard> avoidCards,
            List<ThemeObservationCard> waitCards) {
        Map<String, Set<String>> bucketsByCode = new LinkedHashMap<>();
        Map<String, Set<String>> dirsByCode = new LinkedHashMap<>();
        Map<String, Integer> themeCountByCode = new LinkedHashMap<>();
        Map<String, String> nameByCode = new LinkedHashMap<>();

        List<ThemeObservationCard> all = new ArrayList<>();
        if (opportunityCards != null) all.addAll(opportunityCards);
        if (avoidCards != null) all.addAll(avoidCards);
        if (waitCards != null) all.addAll(waitCards);

        for (ThemeObservationCard c : all) {
            if (c.etfChecks() == null) continue;
            for (EtfTimelineCheck e : c.etfChecks()) {
                nameByCode.putIfAbsent(e.etfCode(), e.etfName());
                bucketsByCode.computeIfAbsent(e.etfCode(), k -> new LinkedHashSet<>()).add(c.tier());
                dirsByCode.computeIfAbsent(e.etfCode(), k -> new LinkedHashSet<>()).add(c.direction());
                themeCountByCode.merge(e.etfCode(), 1, Integer::sum);
            }
        }

        Map<String, DedupAttributionSummary> out = new LinkedHashMap<>();
        for (MappedEtfSpec spec : allTrackedAShareEtfs()) {
            Set<String> bs = bucketsByCode.get(spec.code());
            if (bs == null || bs.isEmpty()) {
                out.put(spec.code(), new DedupAttributionSummary(
                        spec.code(), spec.name(), UsOvernightDTO.DEDUP_NO_SIGNAL, "NEUTRAL", 0));
                continue;
            }
            boolean hasOpp = bs.contains(UsOvernightDTO.TIER_OPPORTUNITY);
            boolean hasAvoid = bs.contains(UsOvernightDTO.TIER_AVOID);
            String dedupBucket;
            String dedupDir;
            if (hasOpp && hasAvoid) {
                dedupBucket = UsOvernightDTO.DEDUP_CONFLICT_WAIT;
                dedupDir = "CONFLICT";
            } else if (hasOpp) {
                dedupBucket = UsOvernightDTO.TIER_OPPORTUNITY;
                dedupDir = "BULLISH";
            } else if (hasAvoid) {
                dedupBucket = UsOvernightDTO.TIER_AVOID;
                dedupDir = "BEARISH";
            } else {
                dedupBucket = UsOvernightDTO.TIER_WAIT_CONFIRM;
                dedupDir = "NEUTRAL";
            }
            out.put(spec.code(), new DedupAttributionSummary(
                    spec.code(), nameByCode.getOrDefault(spec.code(), spec.name()),
                    dedupBucket, dedupDir, themeCountByCode.getOrDefault(spec.code(), 0)));
        }
        return out;
    }

    /** 聚合验证账本统计（强制按 (date, etfCode) 去重；样本量 <20 不做高胜率宣称）。 */
    public static VerificationLedgerView aggregateVerificationLedger(
            int lookbackDays, List<VerificationOutcomeRow> rawRows) {
        List<VerificationOutcomeRow> safe = rawRows == null ? List.of() : rawRows;
        // 二次防御性按 (date, etfCode) 去重
        Map<String, VerificationOutcomeRow> unique = new LinkedHashMap<>();
        for (VerificationOutcomeRow r : safe) {
            if (r == null || r.targetATradeDate() == null || r.etfCode() == null) continue;
            unique.putIfAbsent(r.targetATradeDate() + "|" + r.etfCode(), r);
        }
        List<VerificationOutcomeRow> rows = new ArrayList<>(unique.values());
        List<String> order = List.of(
                UsOvernightDTO.TIER_OPPORTUNITY,
                UsOvernightDTO.TIER_AVOID,
                UsOvernightDTO.TIER_WAIT_CONFIRM,
                UsOvernightDTO.DEDUP_CONFLICT_WAIT,
                UsOvernightDTO.DEDUP_NO_SIGNAL
        );
        List<VerificationBucketStat> buckets = new ArrayList<>();
        for (String b : order) {
            List<VerificationOutcomeRow> sub = rows.stream().filter(r -> b.equals(r.dedupBucket())).toList();
            if (sub.isEmpty()) continue;
            int distinctDays = (int) sub.stream().map(VerificationOutcomeRow::targetATradeDate).distinct().count();
            boolean isAvoid = UsOvernightDTO.TIER_AVOID.equals(b);
            List<BigDecimal> gaps = sub.stream().map(VerificationOutcomeRow::openGapPct).filter(v -> v != null).toList();
            List<BigDecimal> r10 = sub.stream().map(VerificationOutcomeRow::ret1000VsOpenPct).filter(v -> v != null).toList();
            List<BigDecimal> intra = sub.stream().map(VerificationOutcomeRow::intradayRetPct).filter(v -> v != null).toList();
            List<BigDecimal> full = sub.stream().map(VerificationOutcomeRow::fullDayRetPct).filter(v -> v != null).toList();
            List<BigDecimal> excess = sub.stream()
                    .filter(r -> r.fullDayRetPct() != null && r.csi300FullDayPct() != null)
                    .map(r -> r.fullDayRetPct().subtract(r.csi300FullDayPct()))
                    .toList();
            boolean sufficient = distinctDays >= 20 && sub.size() >= 20;
            buckets.add(new VerificationBucketStat(
                    b, bucketLabel(b), distinctDays, sub.size(), sufficient,
                    winRate(gaps, isAvoid), median(gaps),
                    r10.size(), median(r10),
                    full.size(), median(intra), median(full), median(excess)));
        }
        List<VerificationOutcomeRow> recent = rows.size() <= 30 ? List.copyOf(rows) : List.copyOf(rows.subList(0, 30));
        String note = rows.isEmpty()
                ? "上线首日起同步记录全映射池与基准宽基的开盘缺口、约 10:00 收益与收盘日内收益（含无信号基线日），按独立交易日与去重 ETF 统计。"
                : String.format("近 %d 日累计去重记录 %d 笔（含无信号基线对照；独立交易日未满 20 天仅展示原始中位数与计数，不作胜率外推）。",
                        lookbackDays, rows.size());
        return new VerificationLedgerView(lookbackDays, rows.size(), List.copyOf(buckets), recent, note);
    }

    // =========================================================================
    // 8. 证据冻结、AI 提示词与严格引用校验、盘前 3-5 行摘要与企微推送
    // =========================================================================

    static List<NewsEvidenceItem> buildFrozenEvidences(List<RawOvernightNews> rawNews, LocalDateTime infoCutoffAt) {
        if (rawNews == null || rawNews.isEmpty()) return List.of();
        List<RawOvernightNews> filtered = new ArrayList<>();
        Set<String> seenKeys = new LinkedHashSet<>();

        for (RawOvernightNews n : rawNews) {
            if (n == null || n.title() == null || n.title().isBlank()) continue;
            // 严防未来信息污染历史归档
            if (infoCutoffAt != null && n.publishedAt() != null && n.publishedAt().isAfter(infoCutoffAt)) {
                continue;
            }
            String norm = normalizeDedupKey(n.title());
            if (!seenKeys.add(norm)) continue;
            filtered.add(n);
        }
        filtered.sort(Comparator
                .comparingInt((RawOvernightNews n) -> evidenceClassOrder(n.evidenceClass()))
                .thenComparing(n -> n.publishedAt() == null ? LocalDateTime.MIN : n.publishedAt(), Comparator.reverseOrder()));

        List<NewsEvidenceItem> out = new ArrayList<>();
        int idx = 1;
        for (RawOvernightNews n : filtered) {
            String combined = n.title() + " " + (n.summary() == null ? "" : n.summary());
            List<String> matchedTickers = new ArrayList<>();
            List<String> matchedThemes = new ArrayList<>();
            for (UsWatchSpec s : US_WATCH_CATALOG) {
                if (matchesAnyKeyword(combined, s.newsKeywords())) {
                    matchedTickers.add(s.ticker());
                }
            }
            for (ThemeMappingSpec tm : THEME_MAPPINGS) {
                if (matchedTickers.contains(tm.primaryTicker())
                        || tm.peerEtfs().stream().anyMatch(matchedTickers::contains)
                        || tm.leaderTickers().stream().anyMatch(matchedTickers::contains)) {
                    matchedThemes.add(tm.themeKey());
                }
            }
            if (matchedTickers.isEmpty() && out.size() >= 12) continue;
            out.add(new NewsEvidenceItem(
                    "E" + (idx++),
                    n.title().trim(),
                    n.summary() == null ? n.title().trim() : truncate(n.summary().trim(), 220),
                    n.source() == null ? "公开财经源" : n.source(),
                    n.evidenceClass(),
                    evidenceClassLabel(n.evidenceClass()),
                    n.url(),
                    formatDt(n.eventTime()),
                    formatDt(n.disclosedAt()),
                    formatDt(n.publishedAt()),
                    formatDt(n.ingestedAt()),
                    List.copyOf(matchedTickers),
                    List.copyOf(matchedThemes)));
            if (out.size() >= 24) break;
        }
        return List.copyOf(out);
    }

    public static String buildAiSystemPrompt() {
        return """
                你是 BriefMind 美股隔夜复盘与 A 股开盘观察助手。请严格基于提供的美股常规盘真实报价、相对标普/纳指超额（百分点）、盘后独立异动和带编号的新闻证据 [E1]..[En]，输出 350~550 字的中文 Markdown 复盘：
                ### 一、昨晚美股定调与领涨/领跌主线
                ### 二、可核实的原因与待核实项（每条归因必须标明引用编号如 [E1]，无编号则明确写“直接原因待核实”，绝不把“同业也跌”当原因）
                ### 三、今日 A 股开盘观察与失效边界（区分开盘承压/机会与 10:00 核验条件，说明高开不等于可延续收益）
                硬性红线：
                1. 只能引用材料中的数字、代码与证据编号，严禁自造数字、来源或新闻；
                2. 严禁出现「必涨、稳赚、保本、保证收益、目标价、建议满仓、满仓、立即买入、推荐股票、上涨概率、下跌概率、翻倍、梭哈、加杠杆」等违规词；
                3. 明确区分美东常规盘与盘后延展，区分广义软件与纯网安、区分海外算力供应链与国产替代。
                """;
    }

    public static String buildAiUserPrompt(LocalDate targetATradeDate, LocalDate latestUsDate, ComputedBriefing c) {
        StringBuilder sb = new StringBuilder();
        sb.append("【目标 A 股开盘日】").append(targetATradeDate)
                .append(" ｜ 【美东常规盘】").append(latestUsDate == null ? "休市" : latestUsDate).append("\n");
        sb.append("【总览】").append(c.headlineSummary()).append("\n\n【美股大盘】");
        for (UsQuoteItem b : c.benchmarks()) {
            sb.append(b.name()).append(" ").append(signedPct(b.pctChange())).append("；");
        }
        sb.append("\n【主题领涨】");
        for (RankedMoverItem m : c.thematicTopUp()) {
            sb.append(m.quote().name()).append(" ").append(signedPct(m.quote().pctChange()))
                    .append("（超标普 ").append(signedPp(m.quote().excessVsSpxPp())).append("，证据")
                    .append(m.evidenceIds()).append("）；");
        }
        sb.append("\n【主题领跌】");
        for (RankedMoverItem m : c.thematicTopDown()) {
            sb.append(m.quote().name()).append(" ").append(signedPct(m.quote().pctChange()))
                    .append("（超标普 ").append(signedPp(m.quote().excessVsSpxPp())).append("，证据")
                    .append(m.evidenceIds()).append("）；");
        }
        if (!c.afterHoursAlerts().isEmpty()) {
            sb.append("\n【盘后独立异动】");
            for (AfterHoursAlertItem a : c.afterHoursAlerts()) {
                sb.append(a.ticker()).append(" ").append(a.triggerReason()).append("（").append(a.afterHoursPhase()).append("）；");
            }
        }
        sb.append("\n\n【可用新闻证据（仅允许引用下列编号）】\n");
        if (c.evidences().isEmpty()) {
            sb.append("- 无可用新闻证据，所有涨跌原因必须写“价格表现已确认，直接原因待核实”。\n");
        } else {
            for (NewsEvidenceItem e : c.evidences().stream().limit(14).toList()) {
                sb.append("- [").append(e.evidenceId()).append("][").append(e.evidenceClassLabel()).append("] ")
                        .append(e.source()).append(" ").append(e.publishedAt() == null ? "" : e.publishedAt())
                        .append("：").append(e.title()).append("\n");
            }
        }
        sb.append("\n【A 股三档观察卡】\n");
        for (ThemeObservationCard card : c.opportunityCards()) {
            sb.append("- [机会观察] ").append(card.themeName()).append("：").append(card.overseasSummary())
                    .append("｜失效：").append(card.invalidateCondition()).append("\n");
        }
        for (ThemeObservationCard card : c.avoidCards()) {
            sb.append("- [暂避风险] ").append(card.themeName()).append("：").append(card.overseasSummary())
                    .append("｜失效：").append(card.invalidateCondition()).append("\n");
        }
        return sb.toString();
    }

    /** 校验 AI 文本：拦截禁词、拦截虚构证据编号（如无证据却编造 [E99]），未通过即回退纯规则版。 */
    public static boolean isValidAiMarkdown(String reply, List<NewsEvidenceItem> validEvidences) {
        if (reply == null || reply.trim().length() < 80) return false;
        if (containsBannedWord(reply)) return false;
        Set<String> validIds = new LinkedHashSet<>();
        if (validEvidences != null) {
            for (NewsEvidenceItem e : validEvidences) validIds.add(e.evidenceId());
        }
        Matcher m = Pattern.compile("\\[(E\\d+)]").matcher(reply);
        while (m.find()) {
            if (!validIds.contains(m.group(1))) {
                return false;
            }
        }
        return true;
    }

    public static String buildRuleSummaryMarkdown(LocalDate targetATradeDate, LocalDate latestUsDate, ComputedBriefing c) {
        StringBuilder md = new StringBuilder();
        md.append("### 一、美股常规盘总览（美东 ")
                .append(latestUsDate == null ? "休市" : latestUsDate)
                .append(" → A 股 ").append(targetATradeDate).append("）\n");
        md.append("- ").append(c.headlineSummary()).append("\n");
        if (!c.thematicTopUp().isEmpty()) {
            md.append("- **细分主题领涨**：");
            md.append(String.join("；", c.thematicTopUp().stream()
                    .map(m -> m.quote().name() + " " + signedPct(m.quote().pctChange())
                            + "（超标普 " + signedPp(m.quote().excessVsSpxPp()) + "）").toList())).append("\n");
        } else {
            md.append("- **细分主题领涨**：当晚主题全线收跌，上涨榜为空。\n");
        }
        if (!c.thematicTopDown().isEmpty()) {
            md.append("- **细分主题领跌**：");
            md.append(String.join("；", c.thematicTopDown().stream()
                    .map(m -> m.quote().name() + " " + signedPct(m.quote().pctChange())
                            + "（超标普 " + signedPp(m.quote().excessVsSpxPp()) + "）").toList())).append("\n");
        }
        if (!c.afterHoursAlerts().isEmpty()) {
            md.append("- **盘后独立警示**：");
            md.append(String.join("；", c.afterHoursAlerts().stream()
                    .map(a -> a.ticker() + " " + a.triggerReason() + "（" + a.afterHoursPhase() + "）").toList())).append("\n");
        }
        md.append("\n### 二、A 股开盘三档观察与 10:00 核验边界\n");
        if (!c.opportunityCards().isEmpty()) {
            for (ThemeObservationCard card : c.opportunityCards()) {
                md.append("- **【机会观察】").append(card.themeName()).append("**（").append(card.activeWindowLabel())
                        .append("）：").append(card.overseasSummary())
                        .append("；失效条件：").append(card.invalidateCondition()).append("\n");
            }
        }
        if (!c.avoidCards().isEmpty()) {
            for (ThemeObservationCard card : c.avoidCards()) {
                md.append("- **【暂避风险】").append(card.themeName()).append("**（").append(card.activeWindowLabel())
                        .append("）：").append(card.overseasSummary())
                        .append("；反转解除：").append(card.invalidateCondition()).append("\n");
            }
        }
        if (c.opportunityCards().isEmpty() && c.avoidCards().isEmpty()) {
            md.append("- 当晚美股无触发强传导异动阈值的细分主题，A 股开盘以国内消息面与自身量价为主。\n");
        }
        md.append("\n> ").append(UsOvernightDTO.DISCLAIMER);
        return md.toString();
    }

    /** 构造嵌入 08:40 现有盘前简报的 3–5 行紧凑摘要（零修改现有盘前评分与仓位规则）。 */
    public static PreMarketUsOvernightExcerpt buildPreMarketExcerpt(UsOvernightBriefingView view) {
        if (view == null || !view.available()) return null;
        List<String> lines = new ArrayList<>();
        if (view.usMarketClosed()) {
            lines.add(view.usClosedReason() != null ? view.usClosedReason() : "美股昨夜休市，无新增常规盘信号。");
        } else {
            StringBuilder idxLine = new StringBuilder("美东 " + view.latestUsTradeDate() + "：");
            for (UsQuoteItem b : view.benchmarks()) {
                if ("SPX".equals(b.ticker()) || "IXIC".equals(b.ticker()) || "HXC".equals(b.ticker())) {
                    idxLine.append(b.name()).append(" ").append(signedPct(b.pctChange())).append(" / ");
                }
            }
            lines.add(idxLine.toString().replaceAll(" / $", ""));
            if (!view.opportunityCards().isEmpty()) {
                lines.add("机会观察：" + String.join("；", view.opportunityCards().stream().limit(3)
                        .map(c -> c.themeName() + "（" + c.etfChecks().stream().limit(2)
                                .map(e -> e.etfCode()).reduce((a, b) -> a + "/" + b).orElse("") + "）").toList()));
            }
            if (!view.avoidCards().isEmpty()) {
                lines.add("暂避风险：" + String.join("；", view.avoidCards().stream().limit(3)
                        .map(c -> c.themeName() + "（" + c.etfChecks().stream().limit(2)
                                .map(e -> e.etfCode()).reduce((a, b) -> a + "/" + b).orElse("") + "）").toList()));
            }
            if (!view.afterHoursAlerts().isEmpty()) {
                AfterHoursAlertItem ah = view.afterHoursAlerts().get(0);
                lines.add("盘后警示：" + ah.ticker() + " " + ah.triggerReason() + "（" + ah.afterHoursPhase() + "）");
            }
            if (lines.size() < 2) {
                lines.add("无强传导异动，今日开盘以国内主线与量价为主。");
            }
        }
        if (lines.size() > 5) lines = new ArrayList<>(lines.subList(0, 5));
        return new PreMarketUsOvernightExcerpt(
                view.briefingId(),
                view.targetATradeDate(),
                view.latestUsTradeDate(),
                view.usMarketClosed(),
                view.infoCutoffAt(),
                view.headlineSummary(),
                List.copyOf(lines),
                view.opportunityCards().size(),
                view.avoidCards().size(),
                view.afterHoursAlerts().size());
    }

    public static String buildPushTitle(UsOvernightBriefingView view) {
        return "🌙【美股隔夜复盘】" + view.targetATradeDate()
                + (view.usMarketClosed() ? " · 美股休市"
                : (" · 机会" + view.opportunityCards().size() + "/暂避" + view.avoidCards().size()));
    }

    /** 手动推送企微 4096 字节防截断紧凑版。 */
    public static String formatCompactPushMarkdown(UsOvernightBriefingView view) {
        StringBuilder md = new StringBuilder();
        md.append("### ").append(view.targetATradeDate()).append(" 美股隔夜复盘与 A 股开盘观察\n");
        md.append("> 信息截止：").append(view.infoCutoffAt() == null ? "" : view.infoCutoffAt())
                .append("（v").append(view.versionNo()).append("）\n");
        if (view.headlineSummary() != null) {
            md.append("> ").append(view.headlineSummary()).append("\n\n");
        }
        if (!view.opportunityCards().isEmpty()) {
            md.append("#### 一、机会观察（开盘至 10:00 核验）\n");
            for (ThemeObservationCard c : view.opportunityCards().stream().limit(4).toList()) {
                md.append("- **").append(c.themeName()).append("**：").append(truncate(c.overseasSummary(), 52))
                        .append("｜ETF：").append(c.etfChecks().stream().map(e -> e.etfName() + "(" + e.etfCode() + ")")
                                .reduce((a, b) -> a + "、 " + b).orElse("--")).append("\n");
            }
        }
        if (!view.avoidCards().isEmpty()) {
            md.append("\n#### 二、暂避风险（开盘承压，10:00 再核对）\n");
            for (ThemeObservationCard c : view.avoidCards().stream().limit(4).toList()) {
                md.append("- **").append(c.themeName()).append("**：").append(truncate(c.overseasSummary(), 52))
                        .append("｜ETF：").append(c.etfChecks().stream().map(e -> e.etfName() + "(" + e.etfCode() + ")")
                                .reduce((a, b) -> a + "、" + b).orElse("--")).append("\n");
            }
        }
        if (!view.afterHoursAlerts().isEmpty()) {
            md.append("\n#### 三、盘后延展独立警示\n");
            for (AfterHoursAlertItem a : view.afterHoursAlerts().stream().limit(3).toList()) {
                md.append("- **").append(a.ticker()).append("**：").append(a.triggerReason())
                        .append("（").append(a.afterHoursPhase()).append("）\n");
            }
        }
        String footer = "\n> 注：开盘跳空不等于开盘后可获延续收益，请结合 09:26 竞价与 10:00 承接核验。仅供参考，不构成投资建议。";
        if ((md.toString() + footer).getBytes(StandardCharsets.UTF_8).length <= 3800) {
            md.append(footer);
        }
        return md.toString();
    }

    public static boolean containsBannedWord(String text) {
        if (text == null || text.isBlank()) return false;
        for (String w : BANNED_WORDS) {
            if (text.contains(w)) return true;
        }
        return false;
    }

    // =========================================================================
    // 内部纯函数辅助方法
    // =========================================================================

    private static RawUsQuote validForDate(RawUsQuote q, LocalDate targetDate) {
        if (q == null || q.closePrice() == null || q.regularSessionDate() == null || targetDate == null) return null;
        return targetDate.equals(q.regularSessionDate()) ? q : null;
    }

    private static ThemeMappingSpec findMappingByPrimaryTicker(String ticker) {
        for (ThemeMappingSpec tm : THEME_MAPPINGS) {
            if (tm.primaryTicker().equals(ticker)) return tm;
        }
        return null;
    }

    private static List<String> matchEvidencesForTicker(String ticker, List<NewsEvidenceItem> evidences) {
        List<String> ids = new ArrayList<>();
        for (NewsEvidenceItem e : evidences) {
            if (e.matchedTickers().contains(ticker)) {
                ids.add(e.evidenceId());
                if (ids.size() >= 3) break;
            }
        }
        return List.copyOf(ids);
    }

    private static List<String> matchEvidencesForTheme(ThemeMappingSpec tm, List<NewsEvidenceItem> evidences) {
        List<String> ids = new ArrayList<>();
        for (NewsEvidenceItem e : evidences) {
            if (e.matchedThemes().contains(tm.themeKey()) || e.matchedTickers().contains(tm.primaryTicker())) {
                ids.add(e.evidenceId());
                if (ids.size() >= 4) break;
            }
        }
        return List.copyOf(ids);
    }

    private static List<String> findEarningsEvidencesForTicker(String ticker, List<NewsEvidenceItem> evidences) {
        List<String> ids = new ArrayList<>();
        for (NewsEvidenceItem e : evidences) {
            if (!e.matchedTickers().contains(ticker)) continue;
            String text = e.title() + " " + e.summary();
            if (matchesAnyKeyword(text, EARNINGS_GUIDANCE_KEYWORDS)) {
                ids.add(e.evidenceId());
                if (ids.size() >= 2) break;
            }
        }
        return List.copyOf(ids);
    }

    private static boolean containsExportControlEvidence(List<String> ids, List<NewsEvidenceItem> evidences) {
        if (ids == null || ids.isEmpty()) return false;
        Set<String> set = Set.copyOf(ids);
        for (NewsEvidenceItem e : evidences) {
            if (!set.contains(e.evidenceId())) continue;
            if (matchesAnyKeyword(e.title() + " " + e.summary(), EXPORT_CONTROL_KEYWORDS)) {
                return true;
            }
        }
        return false;
    }

    private static String buildDomesticContextNote(ThemeMappingSpec tm, Map<String, BigDecimal> yestAShare) {
        List<String> notes = new ArrayList<>();
        for (MappedEtfSpec e : tm.mappedEtfs()) {
            BigDecimal y = yestAShare.get(e.code());
            if (y != null && y.doubleValue() >= 3.0) {
                notes.add(e.name() + "(" + e.code() + ")昨日已涨 " + signedPct(y)
                        + "（前期涨幅较大，若消息为昨收后首次披露仍需开盘核对承接）");
            }
        }
        return notes.isEmpty() ? "国内催化与竞价广度待开盘确认。" : String.join("；", notes) + "。";
    }

    private static String formatOverseasSummary(UsQuoteItem primary, PeerCheck peer, UsQuoteItem leader) {
        StringBuilder sb = new StringBuilder();
        sb.append(primary.ticker()).append(" ").append(signedPct(primary.pctChange()))
                .append("（相对标普 ").append(signedPp(primary.excessVsSpxPp())).append("）");
        if (peer != null && !"NO_PEER".equals(peer.code())) {
            sb.append(" · ").append(peer.summary());
        } else if (leader != null) {
            sb.append(" · 龙头 ").append(leader.ticker()).append(" ").append(signedPct(leader.pctChange()));
        }
        return sb.toString();
    }

    private static String buildHeadlineSummary(
            LocalDate usDate, RawUsQuote spx, RawUsQuote ixic,
            List<RankedMoverItem> thUp, List<RankedMoverItem> thDown,
            List<RankedMoverItem> secUp, List<RankedMoverItem> secDown,
            int oppCnt, int avoidCnt, int ahCnt, HolidayWindowSummary holiday) {
        StringBuilder sb = new StringBuilder();
        if (holiday != null && holiday.multiNight()) {
            sb.append("长假跨 ").append(holiday.usTradeDates().size()).append(" 晚美股 · ");
        }
        sb.append("美东 ").append(usDate);
        if (spx != null) sb.append(" 标普 ").append(signedPct(spx.pctChange()));
        if (ixic != null) sb.append(" / 纳指 ").append(signedPct(ixic.pctChange()));
        if (!thUp.isEmpty()) {
            RankedMoverItem top = thUp.get(0);
            sb.append("｜领涨：").append(top.quote().name()).append(" ").append(signedPct(top.quote().pctChange()));
        } else if (!secUp.isEmpty()) {
            RankedMoverItem top = secUp.get(0);
            sb.append("｜领涨：").append(top.quote().name()).append(" ").append(signedPct(top.quote().pctChange()));
        } else {
            sb.append("｜板块普跌无上涨项");
        }
        if (!thDown.isEmpty()) {
            RankedMoverItem low = thDown.get(0);
            sb.append("｜领跌：").append(low.quote().name()).append(" ").append(signedPct(low.quote().pctChange()));
        } else if (!secDown.isEmpty()) {
            RankedMoverItem low = secDown.get(0);
            sb.append("｜领跌：").append(low.quote().name()).append(" ").append(signedPct(low.quote().pctChange()));
        }
        sb.append("｜A股开盘：机会观察 ").append(oppCnt).append(" / 暂避风险 ").append(avoidCnt);
        if (ahCnt > 0) sb.append(" / 盘后警示 ").append(ahCnt);
        sb.append("。");
        return sb.toString();
    }

    private static boolean matchesAnyKeyword(String text, List<String> keywords) {
        if (text == null || text.isBlank() || keywords == null) return false;
        String lower = text.toLowerCase(Locale.ROOT);
        for (String kw : keywords) {
            if (kw != null && !kw.isBlank() && lower.contains(kw.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isPurePriceChatter(String title) {
        if (title == null) return false;
        boolean hasPriceWord = matchesAnyKeyword(title, PURE_PRICE_NOISE_PATTERNS);
        boolean hasCauseWord = title.contains("因") || title.contains("由于") || title.contains("宣布")
                || title.contains("发布") || title.contains("披露") || title.contains("关税")
                || title.contains("纪要") || title.contains("财报") || title.contains("失窃")
                || title.contains("攻击") || title.contains("hack") || title.contains("tariff");
        return hasPriceWord && !hasCauseWord;
    }

    private static String normalizeDedupKey(String title) {
        String clean = title.replaceAll("[\\s\\p{Punct}【】（）()《》“”‘’，。：；、]+", "").toLowerCase(Locale.ROOT);
        return clean.length() > 36 ? clean.substring(0, 36) : clean;
    }

    private static int evidenceClassOrder(String cls) {
        if (UsOvernightDTO.EVIDENCE_OFFICIAL.equals(cls)) return 0;
        if (UsOvernightDTO.EVIDENCE_MEDIA.equals(cls)) return 1;
        return 2;
    }

    private static int couplingRank(String strength) {
        if (UsOvernightDTO.COUPLING_STRONG.equals(strength)) return 0;
        if (UsOvernightDTO.COUPLING_MEDIUM.equals(strength)) return 1;
        return 2;
    }

    public static String signalTagLabel(String tag) {
        return switch (tag == null ? "" : tag) {
            case UsOvernightDTO.SIGNAL_STRONG_UP -> "强势异动";
            case UsOvernightDTO.SIGNAL_STRONG_DOWN -> "显著走弱";
            case UsOvernightDTO.SIGNAL_RELATIVE_STRONG -> "相对强势";
            default -> "常规波动";
        };
    }

    public static String tierLabel(String tier) {
        return switch (tier == null ? "" : tier) {
            case UsOvernightDTO.TIER_OPPORTUNITY -> "机会观察";
            case UsOvernightDTO.TIER_AVOID -> "暂避风险";
            default -> "等待确认";
        };
    }

    public static String bucketLabel(String bucket) {
        return switch (bucket == null ? "" : bucket) {
            case UsOvernightDTO.TIER_OPPORTUNITY -> "机会观察";
            case UsOvernightDTO.TIER_AVOID -> "暂避风险";
            case UsOvernightDTO.TIER_WAIT_CONFIRM -> "等待确认";
            case UsOvernightDTO.DEDUP_CONFLICT_WAIT -> "分歧降级";
            case UsOvernightDTO.DEDUP_NO_SIGNAL -> "无信号基线";
            default -> bucket;
        };
    }

    public static String couplingLabel(String strength) {
        return switch (strength == null ? "" : strength) {
            case UsOvernightDTO.COUPLING_STRONG -> "强传导";
            case UsOvernightDTO.COUPLING_MEDIUM -> "中传导";
            default -> "弱参考";
        };
    }

    public static String evidenceClassLabel(String cls) {
        return switch (cls == null ? "" : cls) {
            case UsOvernightDTO.EVIDENCE_OFFICIAL -> "公告/披露";
            case UsOvernightDTO.EVIDENCE_MEDIA -> "媒体归因";
            default -> "聚合转载";
        };
    }

    public static String reasonTierLabel(String tier) {
        return switch (tier == null ? "" : tier) {
            case UsOvernightDTO.REASON_REPORTED -> "报道明确归因";
            case UsOvernightDTO.REASON_CONCURRENT -> "同期相关事件";
            default -> "原因待核实";
        };
    }

    public static BigDecimal pctChange(BigDecimal base, BigDecimal target) {
        if (base == null || target == null || base.signum() <= 0) return null;
        return target.subtract(base).multiply(HUNDRED).divide(base, 2, RoundingMode.HALF_UP);
    }

    private static BigDecimal winRate(List<BigDecimal> values, boolean avoidGroup) {
        if (values == null || values.isEmpty()) return null;
        long wins = values.stream().filter(v -> avoidGroup ? v.signum() <= 0 : v.signum() > 0).count();
        return BigDecimal.valueOf(wins * 100.0 / values.size()).setScale(1, RoundingMode.HALF_UP);
    }

    private static BigDecimal median(List<BigDecimal> values) {
        if (values == null || values.isEmpty()) return null;
        List<BigDecimal> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        int n = sorted.size();
        if (n % 2 == 1) return sorted.get(n / 2).setScale(2, RoundingMode.HALF_UP);
        return sorted.get(n / 2 - 1).add(sorted.get(n / 2)).divide(BigDecimal.valueOf(2), 2, RoundingMode.HALF_UP);
    }

    private static String signedPct(BigDecimal v) {
        if (v == null) return "--";
        BigDecimal s = v.setScale(2, RoundingMode.HALF_UP);
        return (s.signum() > 0 ? "+" : "") + s.toPlainString() + "%";
    }

    private static String signedPp(BigDecimal v) {
        if (v == null) return "--";
        BigDecimal s = v.setScale(2, RoundingMode.HALF_UP);
        return (s.signum() > 0 ? "+" : "") + s.toPlainString() + "pp";
    }

    private static String formatDt(LocalDateTime dt) {
        return dt == null ? null : dt.format(DT_FMT);
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }
}

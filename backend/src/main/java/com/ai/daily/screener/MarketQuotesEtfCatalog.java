package com.ai.daily.screener;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 「市场行情（/market-quotes）」全行业高市值、高流动性旗舰 ETF 精选矩阵（134 只）。
 *
 * <p>每只标的均已绑定经实测核验的官方同口径 PE 估值路由（池内指数 / 中证官网 6 位代码 / 蛋卷代码 / 无 PE 类别说明），
 * 避免依赖第三方基金页 HTML 临时抓取导致部分旗舰 ETF 漏显示 1/3/5/10 年 PE 分位。
 */
public final class MarketQuotesEtfCatalog {

    public static final String SEC_BROAD = "核心宽基";
    public static final String SEC_TECH = "科技与AI";
    public static final String SEC_NEW_ENERGY = "新能源与制造";
    public static final String SEC_HEALTHCARE = "医药医疗";
    public static final String SEC_CONSUMER = "大消费与农业";
    public static final String SEC_CYCLICAL = "周期与基建";
    public static final String SEC_FINANCE_DIV = "金融与红利";
    public static final String SEC_OVERSEAS_BOND = "海外与商品债";

    // 板块分类与板块轮动专用 11 同质板块（将「海外与商品债」按资产属性拆细，避免港美股与国债/黄金相互抵消）
    public static final String RSEC_HK_CN = "港股与中概";
    public static final String RSEC_OVERSEAS_DM = "美日欧海外";
    public static final String RSEC_GOLD_COMMODITY = "黄金与商品";
    public static final String RSEC_BOND_FIXED = "债券与固收";

    public static final String PE_POOL = "pool";
    public static final String PE_CSINDEX = IndexFundPool.SOURCE_CSINDEX;
    public static final String PE_DANJUAN = IndexFundPool.SOURCE_DANJUAN;
    public static final String PE_CNINDEX = CnindexValuationClient.SOURCE_CNINDEX;
    public static final String PE_NIKKEI = NikkeiValuationClient.SOURCE_NIKKEI;
    public static final String PE_NON_EQUITY = "non-equity";

    public static final List<String> SECTOR_ORDER = List.of(
            SEC_BROAD,
            SEC_TECH,
            SEC_NEW_ENERGY,
            SEC_HEALTHCARE,
            SEC_CONSUMER,
            SEC_CYCLICAL,
            SEC_FINANCE_DIV,
            SEC_OVERSEAS_BOND
    );

    public static final List<String> ROTATION_SECTOR_ORDER = List.of(
            SEC_BROAD,
            SEC_TECH,
            SEC_NEW_ENERGY,
            SEC_HEALTHCARE,
            SEC_CONSUMER,
            SEC_CYCLICAL,
            SEC_FINANCE_DIV,
            RSEC_HK_CN,
            RSEC_OVERSEAS_DM,
            RSEC_GOLD_COMMODITY,
            RSEC_BOND_FIXED
    );

    private static final java.util.Set<String> HK_CN_CODES = java.util.Set.of(
            "513180", "513130", "513330", "159792", "513050", "159920", "510900"
    );
    private static final java.util.Set<String> GOLD_COMMODITY_CODES = java.util.Set.of(
            "518880", "159937", "159934", "159985"
    );
    private static final java.util.Set<String> BOND_FIXED_CODES = java.util.Set.of(
            "511360", "511380", "511520", "511090", "511260"
    );

    public static boolean isGrowthMainlineRotationSector(String rotationSector) {
        return SEC_TECH.equals(rotationSector)
                || SEC_NEW_ENERGY.equals(rotationSector)
                || SEC_HEALTHCARE.equals(rotationSector)
                || RSEC_HK_CN.equals(rotationSector)
                || RSEC_OVERSEAS_DM.equals(rotationSector);
    }

    public record Entry(
            String code,
            String name,
            String sector,
            String market,
            String peSource,
            String peIndexCode,
            String peIndexName
    ) {
        public String tencentSymbol() {
            return market.toLowerCase(Locale.ROOT) + code;
        }

        /** 板块分类与板块轮动使用的 11 个同质资产板块名。 */
        public String rotationSector() {
            if (!SEC_OVERSEAS_BOND.equals(sector)) {
                return sector;
            }
            if (HK_CN_CODES.contains(code)) return RSEC_HK_CN;
            if (GOLD_COMMODITY_CODES.contains(code)) return RSEC_GOLD_COMMODITY;
            if (BOND_FIXED_CODES.contains(code)) return RSEC_BOND_FIXED;
            return RSEC_OVERSEAS_DM;
        }

        /**
         * 同指数赛道去重键：同一板块内跟踪同一标的/指数的姐妹 ETF 共享同一 trackKey，
         * 板块均涨跌与涨跌分布按去重赛道等权计算，避免多只同类 ETF（如 4 只沪深300 / 3 只黄金）重复加权失真。
         */
        public String trackKey() {
            String rsec = rotationSector();
            String idx = trackName();
            return rsec + "::" + idx;
        }

        /** 赛道展示名（优先跟踪指数名，非股票固收/商品资产按细分品种区分）。 */
        public String trackName() {
            if (PE_NON_EQUITY.equals(peSource)) {
                if ("518880".equals(code) || "159937".equals(code) || "159934".equals(code)) {
                    return "黄金现货";
                }
                if ("159985".equals(code)) return "豆粕商品";
                if ("511360".equals(code)) return "短融债券";
                if ("511380".equals(code)) return "可转债";
                if ("511520".equals(code)) return "政金债";
                if ("511090".equals(code)) return "30年国债";
                if ("511260".equals(code)) return "10年国债";
            }
            if (peIndexName != null && !peIndexName.isBlank()) {
                return peIndexName.trim();
            }
            return name != null && !name.isBlank() ? name.trim() : code;
        }

        /** 是否属于结构性高成长主线（科技与AI、新能源与制造、医药医疗，以及双创/纳指/恒科宽基）。 */
        public boolean isGrowthMainline() {
            if (SEC_TECH.equals(sector) || SEC_NEW_ENERGY.equals(sector) || SEC_HEALTHCARE.equals(sector)) {
                return true;
            }
            if (name == null) return false;
            return name.contains("创业板") || name.contains("科创") || name.contains("双创")
                    || name.contains("纳指") || name.contains("恒生科技") || name.contains("中概")
                    || name.contains("标普500");
        }
    }

    private static Entry pool(String code, String name, String sector, String poolIndexCode, String indexName) {
        return new Entry(code, name, sector, mkt(code), PE_POOL, poolIndexCode, indexName);
    }

    private static Entry csi(String code, String name, String sector, String csindexCode, String indexName) {
        return new Entry(code, name, sector, mkt(code), PE_CSINDEX, csindexCode, indexName);
    }

    private static Entry dj(String code, String name, String sector, String danjuanCode, String indexName) {
        return new Entry(code, name, sector, mkt(code), PE_DANJUAN, danjuanCode, indexName);
    }

    private static Entry cni(String code, String name, String sector, String cnindexCode, String indexName) {
        return new Entry(code, name, sector, mkt(code), PE_CNINDEX, cnindexCode, indexName);
    }

    private static Entry nikkei(String code, String name, String sector, String indexName) {
        return new Entry(code, name, sector, mkt(code), PE_NIKKEI, NikkeiValuationClient.INDEX_CODE_N225, indexName);
    }

    private static Entry noPeIndex(String code, String name, String sector, String indexName) {
        return new Entry(code, name, sector, mkt(code), null, null, indexName);
    }

    private static Entry nonEquity(String code, String name, String sector, String assetDesc) {
        return new Entry(code, name, sector, mkt(code), PE_NON_EQUITY, null, assetDesc);
    }

    private static String mkt(String code) {
        return code.startsWith("5") ? "SH" : "SZ";
    }

    public static final List<Entry> ALL = List.of(
            // ==================== 1. 核心宽基（23 只） ====================
            pool("510300", "沪深300ETF华泰柏瑞", SEC_BROAD, "SH000300", "沪深300"),
            pool("510310", "沪深300ETF易方达", SEC_BROAD, "SH000300", "沪深300"),
            pool("510330", "沪深300ETF华夏", SEC_BROAD, "SH000300", "沪深300"),
            pool("159919", "沪深300ETF嘉实", SEC_BROAD, "SH000300", "沪深300"),
            csi("159338", "中证A500ETF国泰", SEC_BROAD, "000510", "中证A500"),
            csi("512050", "A500ETF华夏", SEC_BROAD, "000510", "中证A500"),
            pool("510500", "中证500ETF南方", SEC_BROAD, "SH000905", "中证500"),
            pool("512500", "中证500ETF华夏", SEC_BROAD, "SH000905", "中证500"),
            pool("512100", "中证1000ETF南方", SEC_BROAD, "SH000852", "中证1000"),
            pool("159845", "中证1000ETF华夏", SEC_BROAD, "SH000852", "中证1000"),
            csi("563300", "中证2000ETF华泰柏瑞", SEC_BROAD, "932000", "中证2000"),
            pool("510050", "上证50ETF华夏", SEC_BROAD, "SH000016", "上证50"),
            csi("510180", "上证180ETF华安", SEC_BROAD, "000010", "上证180"),
            csi("510210", "上证指数ETF富国", SEC_BROAD, "000001", "上证指数"),
            pool("159915", "创业板ETF易方达", SEC_BROAD, "SZ399006", "创业板指"),
            cni("159949", "创业板50ETF华安", SEC_BROAD, "399673", "创业板50"),
            pool("588000", "科创50ETF华夏", SEC_BROAD, "SH000688", "科创50"),
            pool("588080", "科创50ETF易方达", SEC_BROAD, "SH000688", "科创50"),
            pool("588220", "科创100ETF鹏华", SEC_BROAD, "SH000698", "科创100"),
            csi("588230", "科创200ETF华泰柏瑞", SEC_BROAD, "000699", "科创200"),
            pool("159781", "科创创业ETF易方达", SEC_BROAD, "CSI931643", "科创创业50"),
            pool("515800", "中证800ETF汇添富", SEC_BROAD, "SH000906", "中证800"),
            dj("159901", "深证100ETF易方达", SEC_BROAD, "SZ399330", "深证100"),

            // ==================== 2. 科技与AI（25 只） ====================
            csi("588170", "科创半导体ETF华夏", SEC_TECH, "950125", "科创半导体材料设备"),
            csi("588710", "科创半导体设备ETF华泰柏瑞", SEC_TECH, "950125", "科创半导体材料设备"),
            csi("588200", "科创芯片ETF嘉实", SEC_TECH, "000685", "科创芯片"),
            csi("159516", "半导体设备ETF国泰", SEC_TECH, "931743", "半导体材料设备"),
            csi("560780", "半导体设备ETF广发", SEC_TECH, "931743", "半导体材料设备"),
            cni("159995", "芯片ETF华夏", SEC_TECH, "980017", "国证半导体芯片"),
            pool("512480", "半导体ETF国联安", SEC_TECH, "CSIH30184", "中证半导体"),
            csi("515880", "通信ETF国泰", SEC_TECH, "931160", "中证全指通信设备"),
            pool("515050", "通信ETF华夏", SEC_TECH, "CSI931079", "5G通信"),
            pool("159994", "通信ETF银华", SEC_TECH, "CSI931079", "5G通信"),
            cni("159530", "机器人ETF易方达", SEC_TECH, "980022", "国证机器人产业"),
            csi("562500", "机器人ETF华夏", SEC_TECH, "H30590", "中证机器人"),
            csi("159770", "机器人ETF天弘", SEC_TECH, "H30590", "中证机器人"),
            pool("159819", "人工智能ETF易方达", SEC_TECH, "CSI930713", "中证人工智能"),
            pool("515070", "人工智能ETF华夏", SEC_TECH, "CSI930713", "中证人工智能"),
            csi("588790", "科创AIETF博时", SEC_TECH, "950180", "科创AI"),
            csi("159852", "软件ETF嘉实", SEC_TECH, "930601", "中证软件服务"),
            csi("515230", "软件ETF国泰", SEC_TECH, "H30202", "中证全指软件"),
            pool("159869", "游戏ETF华夏", SEC_TECH, "CSI930901", "动漫游戏"),
            pool("512980", "传媒ETF广发", SEC_TECH, "SZ399971", "中证传媒"),
            csi("159851", "金融科技ETF华宝", SEC_TECH, "930986", "中证金融科技"),
            csi("516510", "云计算ETF易方达", SEC_TECH, "930851", "中证云计算"),
            cni("159732", "消费电子ETF华夏", SEC_TECH, "980030", "国证消费电子"),
            pool("515000", "科技ETF华宝", SEC_TECH, "CSI931087", "中证科技龙头"),
            csi("515400", "大数据ETF富国", SEC_TECH, "930902", "中证大数据"),

            // ==================== 3. 新能源与制造（19 只） ====================
            csi("159326", "电网设备ETF华夏", SEC_NEW_ENERGY, "931994", "中证电网设备"),
            cni("159206", "卫星ETF永赢", SEC_NEW_ENERGY, "980018", "国证商用卫星通信"),
            csi("512630", "卫星ETF广发", SEC_NEW_ENERGY, "931594", "中证卫星产业"),
            csi("563530", "卫星ETF易方达", SEC_NEW_ENERGY, "931594", "中证卫星产业"),
            csi("159611", "电力ETF广发", SEC_NEW_ENERGY, "H30199", "中证全指电力"),
            csi("561560", "电力ETF华泰柏瑞", SEC_NEW_ENERGY, "H30199", "中证全指电力"),
            csi("512710", "军工龙头ETF富国", SEC_NEW_ENERGY, "931066", "中证军工龙头"),
            pool("512660", "军工ETF国泰", SEC_NEW_ENERGY, "SZ399967", "中证军工"),
            pool("512680", "军工ETF广发", SEC_NEW_ENERGY, "SZ399967", "中证军工"),
            pool("512810", "军工ETF华宝", SEC_NEW_ENERGY, "SZ399967", "中证军工"),
            csi("512670", "国防ETF鹏华", SEC_NEW_ENERGY, "399973", "中证国防"),
            cni("159755", "电池ETF广发", SEC_NEW_ENERGY, "980032", "国证新能源车电池"),
            csi("159796", "电池ETF汇添富", SEC_NEW_ENERGY, "931719", "中证电池主题"),
            csi("561910", "电池ETF招商", SEC_NEW_ENERGY, "931719", "中证电池主题"),
            csi("515790", "光伏ETF华泰柏瑞", SEC_NEW_ENERGY, "931151", "中证光伏产业"),
            csi("516160", "新能源ETF南方", SEC_NEW_ENERGY, "399808", "中证新能源"),
            pool("515030", "新能源车ETF华夏", SEC_NEW_ENERGY, "CSI930997", "中证新能源车"),
            csi("159667", "工业母机ETF国泰", SEC_NEW_ENERGY, "931866", "中证机床"),
            csi("516520", "智能驾驶ETF华泰柏瑞", SEC_NEW_ENERGY, "930721", "中证智能汽车"),

            // ==================== 4. 医药医疗（10 只） ====================
            pool("512170", "医疗ETF华宝", SEC_HEALTHCARE, "SZ399989", "中证医疗"),
            csi("513120", "港股创新药ETF广发", SEC_HEALTHCARE, "931787", "中证香港创新药"),
            noPeIndex("159570", "港股通创新药ETF汇添富", SEC_HEALTHCARE, "国证港股通创新药指数"),
            csi("512010", "医药ETF易方达", SEC_HEALTHCARE, "000913", "沪深300医药卫生"),
            csi("159992", "创新药ETF银华", SEC_HEALTHCARE, "931152", "中证创新药产业"),
            noPeIndex("513060", "恒生医疗ETF博时", SEC_HEALTHCARE, "恒生医疗保健指数"),
            csi("159883", "医疗器械ETF永赢", SEC_HEALTHCARE, "H30217", "中证全指医疗器械"),
            cni("159859", "生物医药ETF天弘", SEC_HEALTHCARE, "399441", "国证生物医药"),
            csi("512290", "生物医药ETF国泰", SEC_HEALTHCARE, "930726", "中证生物医药"),
            csi("560080", "中药ETF汇添富", SEC_HEALTHCARE, "930641", "中证中药"),

            // ==================== 5. 大消费与农业（8 只） ====================
            pool("159928", "消费ETF汇添富", SEC_CONSUMER, "SH000932", "主要消费"),
            csi("512690", "酒ETF鹏华", SEC_CONSUMER, "399987", "中证酒"),
            csi("159865", "养殖ETF国泰", SEC_CONSUMER, "930707", "中证畜牧养殖"),
            csi("515650", "消费50ETF富国", SEC_CONSUMER, "931139", "中证消费50"),
            csi("515170", "食品饮料ETF华夏", SEC_CONSUMER, "000815", "中证细分食品饮料"),
            csi("159766", "旅游ETF富国", SEC_CONSUMER, "930633", "中证旅游"),
            csi("159825", "农业ETF富国", SEC_CONSUMER, "000949", "中证农业"),
            csi("159996", "家电ETF国泰", SEC_CONSUMER, "930697", "中证全指家用电器"),

            // ==================== 6. 周期与基建（14 只） ====================
            csi("512400", "有色金属ETF南方", SEC_CYCLICAL, "000819", "中证申万有色金属"),
            csi("517520", "黄金股ETF永赢", SEC_CYCLICAL, "931238", "中证沪深港黄金股"),
            csi("159562", "黄金股ETF华夏", SEC_CYCLICAL, "931238", "中证沪深港黄金股"),
            csi("159870", "化工ETF鹏华", SEC_CYCLICAL, "000813", "中证细分化工"),
            csi("516020", "化工ETF华宝", SEC_CYCLICAL, "000813", "中证细分化工"),
            pool("515220", "煤炭ETF国泰", SEC_CYCLICAL, "SZ399998", "中证煤炭"),
            csi("516150", "稀土ETF嘉实", SEC_CYCLICAL, "930598", "中证稀土产业"),
            csi("516780", "稀土ETF华泰柏瑞", SEC_CYCLICAL, "930598", "中证稀土产业"),
            pool("512200", "房地产ETF南方", SEC_CYCLICAL, "CSI931775", "中证房地产"),
            pool("159981", "能源化工ETF建信", SEC_CYCLICAL, "SH000986", "全指能源"),
            csi("561360", "石油ETF国泰", SEC_CYCLICAL, "H30198", "中证油气产业"),
            csi("516970", "基建ETF广发", SEC_CYCLICAL, "399995", "中证基建工程"),
            csi("515210", "钢铁ETF国泰", SEC_CYCLICAL, "930606", "中证钢铁"),
            csi("159745", "建材ETF国泰", SEC_CYCLICAL, "931009", "中证全指建筑材料"),

            // ==================== 7. 金融与红利（13 只） ====================
            pool("512880", "证券ETF国泰", SEC_FINANCE_DIV, "SZ399975", "证券公司"),
            pool("512000", "券商ETF华宝", SEC_FINANCE_DIV, "SZ399975", "证券公司"),
            pool("512890", "红利低波ETF华泰柏瑞", SEC_FINANCE_DIV, "CSIH30269", "红利低波"),
            pool("510880", "红利ETF华泰柏瑞", SEC_FINANCE_DIV, "SH000015", "上证红利"),
            pool("515180", "红利ETF易方达", SEC_FINANCE_DIV, "SH000922", "中证红利"),
            pool("515080", "中证红利ETF招商", SEC_FINANCE_DIV, "SH000922", "中证红利"),
            csi("512070", "证券保险ETF易方达", SEC_FINANCE_DIV, "H30035", "沪深300非银行金融"),
            cni("159201", "自由现金流ETF华夏", SEC_FINANCE_DIV, "980092", "国证自由现金流"),
            pool("512800", "银行ETF华宝", SEC_FINANCE_DIV, "SZ399986", "中证银行"),
            noPeIndex("513630", "港股低波红利ETF摩根", SEC_FINANCE_DIV, "标普港股通低波红利指数"),
            csi("513530", "港股通红利ETF华泰柏瑞", SEC_FINANCE_DIV, "930914", "中证港股通高股息"),
            noPeIndex("159545", "港股通红利低波ETF易方达", SEC_FINANCE_DIV, "恒生港股通红利低波动指数"),
            pool("512700", "银行ETF南方", SEC_FINANCE_DIV, "SZ399986", "中证银行"),

            // ==================== 8. 海外与商品债（25 只） ====================
            nonEquity("511360", "短融ETF海富通", SEC_OVERSEAS_BOND, "债券/短融类固收 ETF"),
            nonEquity("518880", "黄金ETF华安", SEC_OVERSEAS_BOND, "黄金现货商品 ETF"),
            nonEquity("159937", "黄金ETF博时", SEC_OVERSEAS_BOND, "黄金现货商品 ETF"),
            nonEquity("159934", "黄金ETF易方达", SEC_OVERSEAS_BOND, "黄金现货商品 ETF"),
            nonEquity("511380", "可转债ETF博时", SEC_OVERSEAS_BOND, "可转债固收类 ETF"),
            nonEquity("511520", "政金债ETF富国", SEC_OVERSEAS_BOND, "政策性金融债固收 ETF"),
            nonEquity("511090", "30年国债ETF鹏扬", SEC_OVERSEAS_BOND, "30年期国债固收 ETF"),
            nonEquity("511260", "十年国债ETF国泰", SEC_OVERSEAS_BOND, "10年期国债固收 ETF"),
            pool("513180", "恒生科技ETF华夏", SEC_OVERSEAS_BOND, "HKHSTECH", "恒生科技"),
            pool("513130", "恒生科技ETF华泰柏瑞", SEC_OVERSEAS_BOND, "HKHSTECH", "恒生科技"),
            noPeIndex("513330", "恒生互联网ETF华夏", SEC_OVERSEAS_BOND, "恒生互联网科技业指数"),
            csi("159792", "港股通互联网ETF富国", SEC_OVERSEAS_BOND, "931637", "中证港股通互联网"),
            pool("513050", "中概互联网ETF易方达", SEC_OVERSEAS_BOND, "CSIH30533", "中概互联50"),
            pool("159941", "纳指ETF广发", SEC_OVERSEAS_BOND, "NDX", "纳指100"),
            pool("513100", "纳指ETF国泰", SEC_OVERSEAS_BOND, "NDX", "纳指100"),
            pool("513300", "纳斯达克ETF华夏", SEC_OVERSEAS_BOND, "NDX", "纳指100"),
            noPeIndex("159509", "纳指科技ETF景顺", SEC_OVERSEAS_BOND, "纳斯达克科技市值加权指数"),
            pool("513500", "标普500ETF博时", SEC_OVERSEAS_BOND, "SP500", "标普500"),
            pool("159655", "标普500ETF华夏", SEC_OVERSEAS_BOND, "SP500", "标普500"),
            dj("159920", "恒生ETF华夏", SEC_OVERSEAS_BOND, "HKHSI", "恒生指数"),
            pool("510900", "恒生中国企业ETF易方达", SEC_OVERSEAS_BOND, "HKHSCEI", "国企指数"),
            nonEquity("159985", "豆粕ETF华夏", SEC_OVERSEAS_BOND, "商品期货 ETF"),
            nikkei("513520", "日经ETF华夏", SEC_OVERSEAS_BOND, "东京日经225"),
            nikkei("513000", "日经225ETF易方达", SEC_OVERSEAS_BOND, "东京日经225"),
            noPeIndex("513290", "纳指生物科技ETF汇添富", SEC_OVERSEAS_BOND, "纳斯达克生物科技指数"),
            pool("513030", "德国ETF华安", SEC_OVERSEAS_BOND, "GDAXI", "德国DAX")
    );

    private static final Map<String, Entry> BY_CODE = buildIndex();

    private static Map<String, Entry> buildIndex() {
        Map<String, Entry> m = new LinkedHashMap<>(ALL.size() * 2);
        for (Entry e : ALL) {
            if (m.putIfAbsent(e.code(), e) != null) {
                throw new IllegalStateException("MarketQuotesEtfCatalog 存在重复 ETF 代码：" + e.code());
            }
        }
        return Map.copyOf(m);
    }

    private MarketQuotesEtfCatalog() {}

    public static Entry byCode(String code) {
        return code == null ? null : BY_CODE.get(code.trim());
    }
}

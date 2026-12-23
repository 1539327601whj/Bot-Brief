package com.ai.daily.screener;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 「市场行情（/market-quotes）」全行业高市值、高流动性旗舰 ETF 精选矩阵（134 只）。
 *
 * <p>选品原则：
 * <ul>
 *   <li>覆盖 8 大板块（核心宽基 / 科技与AI / 新能源与制造 / 医药医疗 / 大消费与农业 / 周期与基建 / 金融与红利 / 海外与商品债），
 *       补齐主流细分行业缺口；</li>
 *   <li>同一跟踪指数优先挑选市值规模大、场内换手与流动性居前的旗舰产品（热门宽基与核心赛道保留双旗舰便于对照），
 *       剔除迷你低流动性品种；</li>
 *   <li>全部代码均按交易所规则校验（5 开头 SH，1 开头 SZ），134 只刚好 3 次腾讯批量报价（50 只/批），毫秒级返回且严控外呼频率。</li>
 * </ul>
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

    public record Entry(String code, String name, String sector, String market) {
        public String tencentSymbol() {
            return market.toLowerCase(Locale.ROOT) + code;
        }
    }

    private static Entry sh(String code, String name, String sector) {
        return new Entry(code, name, sector, "SH");
    }

    private static Entry sz(String code, String name, String sector) {
        return new Entry(code, name, sector, "SZ");
    }

    public static final List<Entry> ALL = List.of(
            // ==================== 1. 核心宽基（23 只） ====================
            sh("510300", "沪深300ETF华泰柏瑞", SEC_BROAD),
            sh("510310", "沪深300ETF易方达", SEC_BROAD),
            sh("510330", "沪深300ETF华夏", SEC_BROAD),
            sz("159919", "沪深300ETF嘉实", SEC_BROAD),
            sz("159338", "中证A500ETF国泰", SEC_BROAD),
            sh("512050", "A500ETF华夏", SEC_BROAD),
            sh("510500", "中证500ETF南方", SEC_BROAD),
            sh("512500", "中证500ETF华夏", SEC_BROAD),
            sh("512100", "中证1000ETF南方", SEC_BROAD),
            sz("159845", "中证1000ETF华夏", SEC_BROAD),
            sh("563300", "中证2000ETF华泰柏瑞", SEC_BROAD),
            sh("510050", "上证50ETF华夏", SEC_BROAD),
            sh("510180", "上证180ETF华安", SEC_BROAD),
            sh("510210", "上证指数ETF富国", SEC_BROAD),
            sz("159915", "创业板ETF易方达", SEC_BROAD),
            sz("159949", "创业板50ETF华安", SEC_BROAD),
            sh("588000", "科创50ETF华夏", SEC_BROAD),
            sh("588080", "科创50ETF易方达", SEC_BROAD),
            sh("588220", "科创100ETF鹏华", SEC_BROAD),
            sh("588230", "科创200ETF华泰柏瑞", SEC_BROAD),
            sz("159781", "科创创业ETF易方达", SEC_BROAD),
            sh("515800", "中证800ETF汇添富", SEC_BROAD),
            sz("159901", "深证100ETF易方达", SEC_BROAD),

            // ==================== 2. 科技与AI（24 只） ====================
            sh("588170", "科创半导体ETF华夏", SEC_TECH),
            sh("588200", "科创芯片ETF嘉实", SEC_TECH),
            sz("159516", "半导体设备ETF国泰", SEC_TECH),
            sh("560780", "半导体设备ETF广发", SEC_TECH),
            sz("159995", "芯片ETF华夏", SEC_TECH),
            sh("512480", "半导体ETF国联安", SEC_TECH),
            sh("515880", "通信ETF国泰", SEC_TECH),
            sh("515050", "通信ETF华夏", SEC_TECH),
            sz("159994", "通信ETF银华", SEC_TECH),
            sz("159530", "机器人ETF易方达", SEC_TECH),
            sh("562500", "机器人ETF华夏", SEC_TECH),
            sz("159770", "机器人ETF天弘", SEC_TECH),
            sz("159819", "人工智能ETF易方达", SEC_TECH),
            sh("515070", "人工智能ETF华夏", SEC_TECH),
            sh("588790", "科创AIETF博时", SEC_TECH),
            sz("159852", "软件ETF嘉实", SEC_TECH),
            sh("515230", "软件ETF国泰", SEC_TECH),
            sz("159869", "游戏ETF华夏", SEC_TECH),
            sh("512980", "传媒ETF广发", SEC_TECH),
            sz("159851", "金融科技ETF华宝", SEC_TECH),
            sh("516510", "云计算ETF易方达", SEC_TECH),
            sz("159732", "消费电子ETF华夏", SEC_TECH),
            sh("515000", "科技ETF华宝", SEC_TECH),
            sh("515400", "大数据ETF富国", SEC_TECH),

            // ==================== 3. 新能源与制造（17 只） ====================
            sz("159326", "电网设备ETF华夏", SEC_NEW_ENERGY),
            sz("159206", "卫星ETF永赢", SEC_NEW_ENERGY),
            sh("512630", "卫星ETF广发", SEC_NEW_ENERGY),
            sz("159611", "电力ETF广发", SEC_NEW_ENERGY),
            sh("561560", "电力ETF华泰柏瑞", SEC_NEW_ENERGY),
            sh("512710", "军工龙头ETF富国", SEC_NEW_ENERGY),
            sh("512660", "军工ETF国泰", SEC_NEW_ENERGY),
            sh("512680", "军工ETF广发", SEC_NEW_ENERGY),
            sh("512670", "国防ETF鹏华", SEC_NEW_ENERGY),
            sz("159755", "电池ETF广发", SEC_NEW_ENERGY),
            sz("159796", "电池ETF汇添富", SEC_NEW_ENERGY),
            sh("561910", "电池ETF招商", SEC_NEW_ENERGY),
            sh("515790", "光伏ETF华泰柏瑞", SEC_NEW_ENERGY),
            sh("516160", "新能源ETF南方", SEC_NEW_ENERGY),
            sh("515030", "新能源车ETF华夏", SEC_NEW_ENERGY),
            sz("159667", "工业母机ETF国泰", SEC_NEW_ENERGY),
            sh("516520", "智能驾驶ETF华泰柏瑞", SEC_NEW_ENERGY),

            // ==================== 4. 医药医疗（10 只） ====================
            sh("512170", "医疗ETF华宝", SEC_HEALTHCARE),
            sh("513120", "港股创新药ETF广发", SEC_HEALTHCARE),
            sz("159570", "港股通创新药ETF汇添富", SEC_HEALTHCARE),
            sh("512010", "医药ETF易方达", SEC_HEALTHCARE),
            sz("159992", "创新药ETF银华", SEC_HEALTHCARE),
            sh("513060", "恒生医疗ETF博时", SEC_HEALTHCARE),
            sz("159883", "医疗器械ETF永赢", SEC_HEALTHCARE),
            sz("159859", "生物医药ETF天弘", SEC_HEALTHCARE),
            sh("512290", "生物医药ETF国泰", SEC_HEALTHCARE),
            sh("560080", "中药ETF汇添富", SEC_HEALTHCARE),

            // ==================== 5. 大消费与农业（8 只） ====================
            sz("159928", "消费ETF汇添富", SEC_CONSUMER),
            sh("512690", "酒ETF鹏华", SEC_CONSUMER),
            sz("159865", "养殖ETF国泰", SEC_CONSUMER),
            sh("515650", "消费50ETF富国", SEC_CONSUMER),
            sh("515170", "食品饮料ETF华夏", SEC_CONSUMER),
            sz("159766", "旅游ETF富国", SEC_CONSUMER),
            sz("159825", "农业ETF富国", SEC_CONSUMER),
            sz("159996", "家电ETF国泰", SEC_CONSUMER),

            // ==================== 6. 周期与基建（14 只） ====================
            sh("512400", "有色金属ETF南方", SEC_CYCLICAL),
            sh("517520", "黄金股ETF永赢", SEC_CYCLICAL),
            sz("159562", "黄金股ETF华夏", SEC_CYCLICAL),
            sz("159870", "化工ETF鹏华", SEC_CYCLICAL),
            sh("516020", "化工ETF华宝", SEC_CYCLICAL),
            sh("515220", "煤炭ETF国泰", SEC_CYCLICAL),
            sh("516150", "稀土ETF嘉实", SEC_CYCLICAL),
            sh("516780", "稀土ETF华泰柏瑞", SEC_CYCLICAL),
            sh("512200", "房地产ETF南方", SEC_CYCLICAL),
            sz("159981", "能源化工ETF建信", SEC_CYCLICAL),
            sh("561360", "石油ETF国泰", SEC_CYCLICAL),
            sh("516970", "基建ETF广发", SEC_CYCLICAL),
            sh("515210", "钢铁ETF国泰", SEC_CYCLICAL),
            sz("159745", "建材ETF国泰", SEC_CYCLICAL),

            // ==================== 7. 金融与红利（13 只） ====================
            sh("512880", "证券ETF国泰", SEC_FINANCE_DIV),
            sh("512000", "券商ETF华宝", SEC_FINANCE_DIV),
            sh("512890", "红利低波ETF华泰柏瑞", SEC_FINANCE_DIV),
            sh("510880", "红利ETF华泰柏瑞", SEC_FINANCE_DIV),
            sh("515180", "红利ETF易方达", SEC_FINANCE_DIV),
            sh("515080", "中证红利ETF招商", SEC_FINANCE_DIV),
            sh("512070", "证券保险ETF易方达", SEC_FINANCE_DIV),
            sz("159201", "自由现金流ETF华夏", SEC_FINANCE_DIV),
            sh("512800", "银行ETF华宝", SEC_FINANCE_DIV),
            sh("513630", "港股低波红利ETF摩根", SEC_FINANCE_DIV),
            sh("513530", "港股通红利ETF华泰柏瑞", SEC_FINANCE_DIV),
            sz("159545", "港股通红利低波ETF易方达", SEC_FINANCE_DIV),
            sh("512700", "银行ETF南方", SEC_FINANCE_DIV),

            // ==================== 8. 海外与商品债（25 只） ====================
            sh("511360", "短融ETF海富通", SEC_OVERSEAS_BOND),
            sh("518880", "黄金ETF华安", SEC_OVERSEAS_BOND),
            sz("159937", "黄金ETF博时", SEC_OVERSEAS_BOND),
            sz("159934", "黄金ETF易方达", SEC_OVERSEAS_BOND),
            sh("511380", "可转债ETF博时", SEC_OVERSEAS_BOND),
            sh("511520", "政金债ETF富国", SEC_OVERSEAS_BOND),
            sh("511090", "30年国债ETF鹏扬", SEC_OVERSEAS_BOND),
            sh("511260", "十年国债ETF国泰", SEC_OVERSEAS_BOND),
            sh("513180", "恒生科技ETF华夏", SEC_OVERSEAS_BOND),
            sh("513130", "恒生科技ETF华泰柏瑞", SEC_OVERSEAS_BOND),
            sh("513330", "恒生互联网ETF华夏", SEC_OVERSEAS_BOND),
            sz("159792", "港股通互联网ETF富国", SEC_OVERSEAS_BOND),
            sh("513050", "中概互联网ETF易方达", SEC_OVERSEAS_BOND),
            sz("159941", "纳指ETF广发", SEC_OVERSEAS_BOND),
            sh("513100", "纳指ETF国泰", SEC_OVERSEAS_BOND),
            sh("513300", "纳斯达克ETF华夏", SEC_OVERSEAS_BOND),
            sz("159509", "纳指科技ETF景顺", SEC_OVERSEAS_BOND),
            sh("513500", "标普500ETF博时", SEC_OVERSEAS_BOND),
            sz("159655", "标普500ETF华夏", SEC_OVERSEAS_BOND),
            sz("159920", "恒生ETF华夏", SEC_OVERSEAS_BOND),
            sh("510900", "恒生中国企业ETF易方达", SEC_OVERSEAS_BOND),
            sz("159985", "豆粕ETF华夏", SEC_OVERSEAS_BOND),
            sh("513520", "日经ETF华夏", SEC_OVERSEAS_BOND),
            sh("513290", "纳指生物科技ETF汇添富", SEC_OVERSEAS_BOND),
            sh("513030", "德国ETF华安", SEC_OVERSEAS_BOND)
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

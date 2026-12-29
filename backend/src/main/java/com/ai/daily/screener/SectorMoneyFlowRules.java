package com.ai.daily.screener;

import com.ai.daily.marketflow.MarketFlowDTO.EtfShareFlowRow;
import com.ai.daily.screener.SectorMoneyFlowClient.RawSectorFlow;
import com.ai.daily.screener.SectorMoneyFlowDTO.RelatedFlagshipEtf;
import com.ai.daily.screener.SectorMoneyFlowDTO.SectorFlowItem;
import com.ai.daily.screener.SectorMoneyFlowDTO.SectorFlowSnapshot;
import com.ai.daily.screener.SectorMoneyFlowDTO.SectorHistoryPoint;
import com.ai.daily.screener.SectorMoneyFlowDTO.SectorHistoryView;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * A 股 48 行业板块资金流向确定性规则引擎（纯计算、零 I/O）。
 *
 * <p>核心能力：
 * <ol>
 *   <li>将 48 个新浪行业板块精准映射到 {@link MarketQuotesEtfCatalog} 中经核验的高市值高流动性旗舰 ETF；</li>
 *   <li>输出「板块涨跌幅 × 净资金流向」四象限量价共振/背离标签（量价共振、拉高派发警示、逆势吸筹、资金出逃、震荡平衡）；</li>
 *   <li>结合历史收盘归档序列计算 3/5/10 日累计净流、连续净流入/流出天数与「昨出今入」拐点信号。</li>
 * </ol>
 */
public final class SectorMoneyFlowRules {

    private SectorMoneyFlowRules() {
    }

    public static final String SOURCE_LABEL = "新浪财经 48 行业主动资金流";
    public static final String METHODOLOGY_NOTE =
            "口径说明：盘中板块资金净流入（主动买盘 − 主动卖盘）反映日内资金抢筹/砸盘情绪，受机构拆单影响，不宜仅凭单日金额追涨；"
                    + "建议结合收盘归档后的连续 3~5 日流向、量价背离标签，并与「成交与资金」页的交易所 ETF 份额净申赎（T+1 实盘增量）交叉印证。";

    private static final BigDecimal YI = BigDecimal.valueOf(100_000_000L);
    private static final BigDecimal TURN_POSITIVE_MIN_YI = new BigDecimal("0.50");
    private static final BigDecimal STALE_MATCH_TOLERANCE_YUAN = BigDecimal.valueOf(10_000L);
    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /**
     * 判断新浪返回是否为早盘清零重置期的全零快照（所有行业净流入、总流入、总流出均为 0）。
     */
    static boolean isAllZeroSnapshot(List<RawSectorFlow> rows) {
        if (rows == null || rows.isEmpty()) return false;
        for (RawSectorFlow r : rows) {
            if (r == null) continue;
            if (r.netAmount() != null && r.netAmount().signum() != 0) return false;
            if (r.inflowAmount() != null && r.inflowAmount().signum() != 0) return false;
            if (r.outflowAmount() != null && r.outflowAmount().signum() != 0) return false;
        }
        return true;
    }

    /**
     * 指纹比对判断新浪返回是否命中了「昨日收盘僵尸节点」：
     * 当至少 2 个重叠行业且 ≥ 80% 行业的净流入金额与上一交易日收盘归档几乎完全一致（误差 ≤ 1 万元），
     * 同时存在非零匹配项时，判定为新浪旧集群节点回传昨日快照。
     */
    static boolean matchesPreviousArchiveFingerprint(
            List<RawSectorFlow> liveRows, List<DailySectorRow> prevArchiveRows) {
        if (liveRows == null || liveRows.size() < 2
                || prevArchiveRows == null || prevArchiveRows.size() < 2) {
            return false;
        }
        Map<String, BigDecimal> prevNetByCode = new LinkedHashMap<>(prevArchiveRows.size() * 2);
        for (DailySectorRow prev : prevArchiveRows) {
            if (prev != null && prev.sectorCode() != null && prev.netAmount() != null) {
                prevNetByCode.put(prev.sectorCode(), prev.netAmount());
            }
        }
        if (prevNetByCode.size() < 2) return false;

        int compared = 0;
        int matched = 0;
        int nonZeroMatched = 0;
        for (RawSectorFlow cur : liveRows) {
            if (cur == null || cur.sectorCode() == null || cur.netAmount() == null) continue;
            BigDecimal prevNet = prevNetByCode.get(cur.sectorCode());
            if (prevNet == null) continue;
            compared++;
            if (cur.netAmount().subtract(prevNet).abs().compareTo(STALE_MATCH_TOLERANCE_YUAN) <= 0) {
                matched++;
                if (prevNet.signum() != 0) {
                    nonZeroMatched++;
                }
            }
        }
        return compared >= 2 && nonZeroMatched >= 1 && (matched * 100 >= compared * 80);
    }

    /** 持久化与规则计算共用的单行业单交易日行模型（金额单位：元）。 */
    public record DailySectorRow(
            LocalDate tradeDate,
            String sectorCode,
            String sectorName,
            BigDecimal inflowAmount,
            BigDecimal outflowAmount,
            BigDecimal netAmount,
            BigDecimal netRatioPct,
            BigDecimal pctChange,
            String leaderSymbol,
            String leaderName,
            BigDecimal leaderPctChange,
            String source,
            LocalDateTime capturedAt
    ) {
        public BigDecimal netYi() {
            return yuanToYi(netAmount);
        }

        public BigDecimal inflowYi() {
            return yuanToYi(inflowAmount);
        }

        public BigDecimal outflowYi() {
            return yuanToYi(outflowAmount);
        }
    }

    public record QuadrantTag(String code, String label) {
    }

    public record PersistenceTag(String code, String label) {
    }

    public record LeaderSyncTag(String code, String label) {
    }

    /** 单只 ETF 交易所官方份额近 3/5/10 日净申赎摘要（纯计算、零 I/O）。 */
    public record EtfFlowSummary(
            String etfCode,
            BigDecimal netFlow3dYi,
            BigDecimal netFlow5dYi,
            BigDecimal netFlow10dYi,
            int streakDays,
            String asOfDate,
            int validDays
    ) {
    }

    /** 汇总单只 ETF 升序份额流记录为近 3/5/10 日净申赎与连申/连赎天数（缺失不补 0）。 */
    public static EtfFlowSummary summarizeEtfFlows(String etfCode, List<EtfShareFlowRow> ascRows) {
        if (ascRows == null || ascRows.isEmpty()) {
            return new EtfFlowSummary(etfCode, null, null, null, 0, null, 0);
        }
        List<EtfShareFlowRow> valid = ascRows.stream()
                .filter(r -> r != null && r.tradeDate() != null && r.estNetFlow() != null)
                .sorted(Comparator.comparing(EtfShareFlowRow::tradeDate))
                .toList();
        if (valid.isEmpty()) {
            return new EtfFlowSummary(etfCode, null, null, null, 0, null, 0);
        }
        BigDecimal f3 = sumEtfTailYi(valid, 3, 2);
        BigDecimal f5 = sumEtfTailYi(valid, 5, 3);
        BigDecimal f10 = sumEtfTailYi(valid, 10, 5);
        int streak = computeEtfFlowStreak(valid);
        String asOf = valid.get(valid.size() - 1).tradeDate().toString();
        return new EtfFlowSummary(etfCode, f3, f5, f10, streak, asOf, valid.size());
    }

    private static BigDecimal sumEtfTailYi(List<EtfShareFlowRow> asc, int window, int minSamples) {
        if (asc.size() < minSamples) return null;
        int start = Math.max(0, asc.size() - window);
        BigDecimal sumYuan = BigDecimal.ZERO;
        for (int i = start; i < asc.size(); i++) {
            sumYuan = sumYuan.add(asc.get(i).estNetFlow());
        }
        return sumYuan.divide(YI, 2, RoundingMode.HALF_UP);
    }

    private static int computeEtfFlowStreak(List<EtfShareFlowRow> asc) {
        if (asc.isEmpty()) return 0;
        BigDecimal last = asc.get(asc.size() - 1).estNetFlow();
        if (last == null || last.signum() == 0) return 0;
        int sign = last.signum();
        int count = 0;
        for (int i = asc.size() - 1; i >= 0; i--) {
            BigDecimal cur = asc.get(i).estNetFlow();
            if (cur == null || cur.signum() != sign) break;
            count++;
        }
        return sign > 0 ? count : -count;
    }

    /** 交叉判断「行业多日资金流 × 关联 ETF 官方份额净申赎」持续性。 */
    public static PersistenceTag classifyPersistence(
            BigDecimal sectorNet3dYi,
            BigDecimal sectorNet5dYi,
            int sectorStreak,
            BigDecimal etfNet5dYi,
            Integer etfStreakObj) {
        int etfStreak = etfStreakObj == null ? 0 : etfStreakObj;
        boolean sectorIn = (sectorNet5dYi != null && sectorNet5dYi.compareTo(new BigDecimal("1.00")) >= 0)
                || (sectorNet3dYi != null && sectorNet3dYi.compareTo(new BigDecimal("1.00")) >= 0 && sectorStreak >= 2);
        boolean sectorOut = (sectorNet5dYi != null && sectorNet5dYi.compareTo(new BigDecimal("-1.50")) <= 0)
                || sectorStreak <= -3;
        boolean etfIn = (etfNet5dYi != null && etfNet5dYi.compareTo(new BigDecimal("0.80")) >= 0)
                || etfStreak >= 3;
        boolean etfOut = (etfNet5dYi != null && etfNet5dYi.compareTo(new BigDecimal("-0.80")) <= 0)
                || etfStreak <= -3;

        if (sectorIn && etfIn) {
            return new PersistenceTag(SectorMoneyFlowDTO.PERSISTENCE_STRONG_SUSTAINED, "行业+ETF双线持续流入");
        }
        if (sectorIn && etfOut) {
            return new PersistenceTag(SectorMoneyFlowDTO.PERSISTENCE_SECTOR_ONLY_PULSE, "行业活跃·ETF反呈净赎");
        }
        if (sectorOut && etfIn) {
            return new PersistenceTag(SectorMoneyFlowDTO.PERSISTENCE_ETF_ACCUMULATING, "行业偏弱·ETF逆势净申");
        }
        if (sectorOut && etfOut) {
            return new PersistenceTag(SectorMoneyFlowDTO.PERSISTENCE_SUSTAINED_OUTFLOW, "行业+ETF双线持续流出");
        }
        if (etfIn) {
            return new PersistenceTag(SectorMoneyFlowDTO.PERSISTENCE_ETF_ACCUMULATING, "ETF份额持续净申购");
        }
        if (sectorIn && sectorStreak >= 2) {
            return new PersistenceTag(SectorMoneyFlowDTO.PERSISTENCE_SECTOR_ONLY_PULSE, "行业连入·待ETF份额确认");
        }
        if (sectorOut) {
            return new PersistenceTag(SectorMoneyFlowDTO.PERSISTENCE_SUSTAINED_OUTFLOW, "行业多日持续净流出");
        }
        return new PersistenceTag(SectorMoneyFlowDTO.PERSISTENCE_NEUTRAL, "多日资金流向中性");
    }

    /** 判断当日行业代表股与关联 ETF 是否同步走强或出现分化（纯计算）。 */
    public static LeaderSyncTag classifyLeaderSync(BigDecimal leaderPct, BigDecimal etfPct) {
        if (leaderPct == null || etfPct == null) {
            return new LeaderSyncTag("UNAVAILABLE", "代表股同步状态待数据补齐");
        }
        double lp = leaderPct.doubleValue();
        double ep = etfPct.doubleValue();
        if (lp >= 1.5 && ep >= 0.8) {
            return new LeaderSyncTag("SYNC_STRONG", "代表股与ETF同步走强");
        }
        if (lp >= 2.0 && ep <= 0.2) {
            return new LeaderSyncTag("LEADER_SOLO", "代表股独涨·ETF未跟涨");
        }
        if (ep >= 1.0 && lp <= 0.0) {
            return new LeaderSyncTag("ETF_LEAD", "ETF走强·板块内部轮动");
        }
        if (lp <= -1.5 && ep <= -0.8) {
            return new LeaderSyncTag("SYNC_WEAK", "代表股与ETF同步走弱");
        }
        return new LeaderSyncTag("NEUTRAL", "代表股与ETF温和联动");
    }

    /** 结构性高成长主线行业代码集（屏蔽传统夕阳周期，聚焦科技/AI/医药/高端制造/军工/新能源）。 */
    public static final java.util.Set<String> GROWTH_MAINLINE_SECTORS = java.util.Set.of(
            "new_dzqj", "new_dzxx", "new_yqyb", "new_cmyl",
            "new_swzz", "new_ylqx",
            "new_jxhy", "new_fzjx", "new_qczz", "new_fdsb", "new_dqhy", "new_fjzz", "new_cbzz"
    );

    public static boolean isGrowthMainline(String sectorCode) {
        return sectorCode != null && GROWTH_MAINLINE_SECTORS.contains(sectorCode.trim());
    }

    /**
     * 新浪 48 行业板块 → {@link MarketQuotesEtfCatalog} 高市值高流动性旗舰 ETF 代码映射。
     * 所有代码均受单元测试校验，确保与旗舰 ETF 池完全一致。
     */
    static final Map<String, List<String>> SECTOR_ETF_CODES = buildSectorEtfMapping();

    private static Map<String, List<String>> buildSectorEtfMapping() {
        Map<String, List<String>> m = new LinkedHashMap<>(64);
        // 金融与红利
        m.put("new_jrhy", List.of("512880", "512800", "512070")); // 金融行业 -> 证券/银行/证券保险
        m.put("new_jtys", List.of("512890", "510880"));           // 交通运输 -> 红利低波/上证红利
        m.put("new_glql", List.of("512890", "515180"));           // 公路桥梁 -> 红利低波/中证红利
        m.put("new_wzwm", List.of("510880", "512890"));           // 物资外贸 -> 上证红利/红利低波

        // 科技与 AI / 电子通信 / 传媒
        m.put("new_dzqj", List.of("588170", "588200", "512480")); // 电子器件 -> 科创半导体/科创芯片/半导体
        m.put("new_dzxx", List.of("159819", "515880", "159852")); // 电子信息 -> AI/通信/软件
        m.put("new_yqyb", List.of("159516", "562500", "159732")); // 仪器仪表 -> 半导体设备/机器人/消费电子
        m.put("new_cmyl", List.of("512980", "159869"));           // 传媒娱乐 -> 传媒/游戏

        // 医药医疗
        m.put("new_swzz", List.of("512010", "159992", "512290")); // 生物制药 -> 医药/创新药/生物医药
        m.put("new_ylqx", List.of("512170", "159883"));           // 医疗器械 -> 医疗/医疗器械

        // 新能源与高端制造 / 军工 / 电力
        m.put("new_jxhy", List.of("159530", "562500", "159667")); // 机械行业 -> 机器人/工业母机
        m.put("new_fzjx", List.of("159667", "562500"));           // 纺织机械 -> 工业母机/机器人
        m.put("new_qczz", List.of("515030", "516520", "159755")); // 汽车制造 -> 新能源车/智能驾驶/电池
        m.put("new_mtc", List.of("515030"));                      // 摩托车 -> 新能源车
        m.put("new_fdsb", List.of("159326", "515790", "516160")); // 发电设备 -> 电网设备/光伏/新能源
        m.put("new_dqhy", List.of("159326", "159755", "516160")); // 电器行业 -> 电网设备/电池/新能源
        m.put("new_dlhy", List.of("159611", "561560", "512890")); // 电力行业 -> 电力/红利低波
        m.put("new_fjzz", List.of("512660", "512710", "512630")); // 飞机制造 -> 军工/军工龙头/卫星
        m.put("new_cbzz", List.of("512660", "512670"));           // 船舶制造 -> 军工/国防
        m.put("new_hbhy", List.of("516160", "159611"));           // 环保行业 -> 新能源/电力
        m.put("new_gsgq", List.of("159611", "512890"));           // 供水供气 -> 电力/红利低波

        // 大消费与农林牧渔
        m.put("new_nlmy", List.of("159865", "159825"));           // 农林牧渔 -> 养殖/农业
        m.put("new_ljhy", List.of("512690", "515170", "159928")); // 酿酒行业 -> 酒/食品饮料/消费
        m.put("new_sphy", List.of("159928", "515170"));           // 食品行业 -> 消费/食品饮料
        m.put("new_jdhy", List.of("159996", "515650"));           // 家电行业 -> 家电/消费50
        m.put("new_sybh", List.of("159928", "515650"));           // 商业百货 -> 消费/消费50
        m.put("new_jdly", List.of("159766", "515650"));           // 酒店旅游 -> 旅游/消费50
        m.put("new_fzhy", List.of("515650"));                     // 纺织行业 -> 消费50
        m.put("new_fzxl", List.of("515650"));                     // 服装鞋类 -> 消费50
        m.put("new_ysbz", List.of("159928"));                     // 印刷包装 -> 消费

        // 周期、化工、金属、能源、地产基建
        m.put("new_ysjs", List.of("512400", "516150", "517520")); // 有色金属 -> 有色金属/稀土/黄金股
        m.put("new_mthy", List.of("515220", "510880"));           // 煤炭行业 -> 煤炭/红利
        m.put("new_syhy", List.of("561360", "159981"));           // 石油行业 -> 石油/能源化工
        m.put("new_hghy", List.of("159870", "516020"));           // 化工行业 -> 化工
        m.put("new_nyhf", List.of("159870", "159825"));           // 农药化肥 -> 化工/农业
        m.put("new_hqhy", List.of("159870", "516020"));           // 化纤行业 -> 化工
        m.put("new_slzp", List.of("159870"));                     // 塑料制品 -> 化工
        m.put("new_zzhy", List.of("159870"));                     // 造纸行业 -> 化工
        m.put("new_gthy", List.of("515210", "510880"));           // 钢铁行业 -> 钢铁/红利
        m.put("new_fdc", List.of("512200", "516970"));            // 房地产 -> 房地产/基建
        m.put("new_kfq", List.of("512200", "516970"));            // 开发区 -> 房地产/基建
        m.put("new_jzjc", List.of("516970", "159745"));           // 建筑建材 -> 基建/建材
        m.put("new_snhy", List.of("159745", "516970"));           // 水泥行业 -> 建材/基建
        m.put("new_blhy", List.of("159745", "515790"));           // 玻璃行业 -> 建材/光伏
        m.put("new_jjhy", List.of("159745", "159996"));           // 家具行业 -> 建材/家电
        m.put("new_tchy", List.of("159745"));                     // 陶瓷行业 -> 建材

        // 综合与其它
        m.put("new_zhhy", List.of("510500"));                     // 综合行业 -> 中证500
        m.put("new_qtxy", List.of("512100"));                     // 其它行业 -> 中证1000
        return Map.copyOf(m);
    }

    /** 反查 ETF 代码对应的主行业板块代码（必须置于 SECTOR_ETF_CODES 初始化之后）。 */
    private static final Map<String, String> ETF_PRIMARY_SECTOR = buildEtfPrimarySectorMap();

    private static Map<String, String> buildEtfPrimarySectorMap() {
        Map<String, String> out = new LinkedHashMap<>();
        // 明确优先映射默认核心 ETF 到最具代表性的新浪行业板块
        out.put("512480", "new_dzqj"); // 半导体 -> 电子器件
        out.put("588000", "new_dzqj"); // 科创50 -> 电子器件
        out.put("515070", "new_dzxx"); // 人工智能 -> 电子信息
        out.put("515030", "new_qczz"); // 新能源车 -> 汽车制造
        out.put("159847", "new_ylqx"); // 医疗ETF -> 医疗器械
        out.put("159672", "new_sphy"); // 主要消费 -> 食品行业
        out.put("512000", "new_jrhy"); // 券商ETF -> 金融行业
        out.put("512890", "new_dlhy"); // 红利低波 -> 电力行业
        out.put("562500", "new_jxhy"); // 机器人ETF -> 机械行业
        // 其余从 SECTOR_ETF_CODES 自动补全首条匹配
        for (Map.Entry<String, List<String>> e : SECTOR_ETF_CODES.entrySet()) {
            for (String code : e.getValue()) {
                out.putIfAbsent(code, e.getKey());
            }
        }
        return Map.copyOf(out);
    }

    public static String primarySectorCodeForEtf(String etfCode) {
        if (etfCode == null || etfCode.isBlank()) return null;
        return ETF_PRIMARY_SECTOR.get(etfCode.trim());
    }

    public static java.util.Set<String> allMappedEtfCodes() {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        for (List<String> list : SECTOR_ETF_CODES.values()) {
            out.addAll(list);
        }
        return out;
    }

    public static List<RelatedFlagshipEtf> resolveRelatedEtfs(String sectorCode) {
        return resolveRelatedEtfs(sectorCode, Map.of());
    }

    public static List<RelatedFlagshipEtf> resolveRelatedEtfs(
            String sectorCode, Map<String, EtfFlowSummary> etfFlowByCode) {
        if (sectorCode == null) return List.of();
        List<String> codes = SECTOR_ETF_CODES.get(sectorCode);
        if (codes == null || codes.isEmpty()) return List.of();
        List<RelatedFlagshipEtf> out = new ArrayList<>(codes.size());
        for (String code : codes) {
            MarketQuotesEtfCatalog.Entry entry = MarketQuotesEtfCatalog.byCode(code);
            if (entry != null) {
                EtfFlowSummary flow = etfFlowByCode == null ? null : etfFlowByCode.get(entry.code());
                out.add(new RelatedFlagshipEtf(
                        entry.code(),
                        entry.name(),
                        entry.sector(),
                        flow == null ? null : flow.netFlow3dYi(),
                        flow == null ? null : flow.netFlow5dYi(),
                        flow == null ? null : flow.netFlow10dYi(),
                        flow == null || flow.validDays() == 0 ? null : flow.streakDays(),
                        flow == null ? null : flow.asOfDate()
                ));
            }
        }
        return out;
    }

    public static List<DailySectorRow> toDailyRows(
            List<RawSectorFlow> rawList,
            LocalDate tradeDate,
            LocalDateTime capturedAt) {
        if (rawList == null || rawList.isEmpty()) return List.of();
        List<DailySectorRow> out = new ArrayList<>(rawList.size());
        for (RawSectorFlow r : rawList) {
            out.add(new DailySectorRow(
                    tradeDate,
                    r.sectorCode(),
                    r.sectorName(),
                    r.inflowAmount(),
                    r.outflowAmount(),
                    r.netAmount(),
                    r.netRatioPct(),
                    r.pctChange(),
                    r.leaderSymbol(),
                    r.leaderName(),
                    r.leaderPctChange(),
                    SectorMoneyFlowClient.PROVIDER_SINA_MONEYFLOW,
                    capturedAt
            ));
        }
        return out;
    }

    /**
     * 板块涨跌幅 × 资金净流向 四象限量价背离分类。
     */
    public static QuadrantTag classifyQuadrant(BigDecimal pctChange, BigDecimal netYi, BigDecimal netRatioPct) {
        if (pctChange == null || netYi == null) {
            return new QuadrantTag(SectorMoneyFlowDTO.QUADRANT_NEUTRAL, "震荡平衡");
        }
        double pct = pctChange.doubleValue();
        double net = netYi.doubleValue();
        double ratio = netRatioPct == null ? 0.0 : netRatioPct.doubleValue();

        if (pct >= 0.50 && (net >= 1.00 || ratio >= 2.00)) {
            return new QuadrantTag(SectorMoneyFlowDTO.QUADRANT_RESONANCE_UP, "量价共振");
        }
        if (pct >= 0.50 && (net <= -1.00 || ratio <= -2.00)) {
            return new QuadrantTag(SectorMoneyFlowDTO.QUADRANT_DIVERGE_DISTRIBUTE, "拉高派发警示");
        }
        if (pct <= -0.30 && (net >= 0.80 || ratio >= 2.00)) {
            return new QuadrantTag(SectorMoneyFlowDTO.QUADRANT_DIP_ACCUMULATE, "逆势吸筹");
        }
        if (pct <= -0.50 && (net <= -1.50 || ratio <= -3.00)) {
            return new QuadrantTag(SectorMoneyFlowDTO.QUADRANT_PANIC_OUTFLOW, "资金出逃");
        }
        return new QuadrantTag(SectorMoneyFlowDTO.QUADRANT_NEUTRAL, "震荡平衡");
    }

    /**
     * 组装完整的板块资金流看板快照。
     *
     * @param mode            LIVE / HISTORY / FALLBACK_HISTORY
     * @param tradeDate       当前展示归属交易日
     * @param capturedAt      抓取或归档时间
     * @param currentRows     当前展示交易日的全部行业行
     * @param historicalRows  数据库中 {@code trade_date <= tradeDate} 的最近若干交易日行（可包含 tradeDate，本方法会自动用 currentRows 覆盖同日）
     * @param historyDates    数据库已归档的全部可用交易日（降序）
     * @param archivedToday   当前 tradeDate 是否已写入收盘历史表
     * @param degradationNote 降级或限流说明（正常时为 null）
     */
    public static SectorFlowSnapshot buildSnapshot(
            String mode,
            LocalDate tradeDate,
            LocalDateTime capturedAt,
            List<DailySectorRow> currentRows,
            List<DailySectorRow> historicalRows,
            List<LocalDate> historyDates,
            boolean archivedToday,
            String degradationNote) {
        return buildSnapshot(mode, tradeDate, capturedAt, currentRows, historicalRows,
                historyDates, archivedToday, degradationNote, Map.of());
    }

    public static SectorFlowSnapshot buildSnapshot(
            String mode,
            LocalDate tradeDate,
            LocalDateTime capturedAt,
            List<DailySectorRow> currentRows,
            List<DailySectorRow> historicalRows,
            List<LocalDate> historyDates,
            boolean archivedToday,
            String degradationNote,
            Map<String, EtfFlowSummary> etfFlowByCode) {

        // 按 sectorCode 聚合每日序列（按 tradeDate 升序，currentRows 覆盖同日历史，防止当日实时与归档重复计数）
        Map<String, TreeMap<LocalDate, DailySectorRow>> seriesBySector = new LinkedHashMap<>();
        if (historicalRows != null) {
            for (DailySectorRow row : historicalRows) {
                if (row == null || row.sectorCode() == null || row.tradeDate() == null) continue;
                if (row.tradeDate().isAfter(tradeDate)) continue;
                seriesBySector
                        .computeIfAbsent(row.sectorCode(), k -> new TreeMap<>())
                        .put(row.tradeDate(), row);
            }
        }
        if (currentRows != null) {
            for (DailySectorRow row : currentRows) {
                if (row == null || row.sectorCode() == null || row.tradeDate() == null) continue;
                seriesBySector
                        .computeIfAbsent(row.sectorCode(), k -> new TreeMap<>())
                        .put(row.tradeDate(), row);
            }
        }

        List<SectorFlowItem> allItems = new ArrayList<>();
        int inflowCount = 0;
        int outflowCount = 0;
        BigDecimal totalNetYi = BigDecimal.ZERO;

        if (currentRows != null) {
            for (DailySectorRow row : currentRows) {
                BigDecimal inflowYi = row.inflowYi();
                BigDecimal outflowYi = row.outflowYi();
                BigDecimal netYi = row.netYi();
                BigDecimal netRatio = scale2(row.netRatioPct());
                BigDecimal pct = scale2(row.pctChange());
                BigDecimal leaderPct = scale2(row.leaderPctChange());

                if (netYi != null) {
                    totalNetYi = totalNetYi.add(netYi);
                    if (netYi.signum() > 0) inflowCount++;
                    else if (netYi.signum() < 0) outflowCount++;
                }

                TreeMap<LocalDate, DailySectorRow> sectorSeries =
                        seriesBySector.getOrDefault(row.sectorCode(), new TreeMap<>());
                List<DailySectorRow> asc = new ArrayList<>(sectorSeries.values());

                BigDecimal net3d = sumTailYi(asc, 3, 2);
                BigDecimal net5d = sumTailYi(asc, 5, 3);
                BigDecimal net10d = sumTailYi(asc, 10, 5);
                int streakDays = computeStreakDays(asc);
                boolean turnPositive = isTurnPositive(asc);
                QuadrantTag quadrant = classifyQuadrant(pct, netYi, netRatio);

                List<RelatedFlagshipEtf> relatedEtfs = resolveRelatedEtfs(row.sectorCode(), etfFlowByCode);
                BigDecimal etf5dSum = null;
                Integer leadEtfStreak = null;
                String etfAsOf = null;
                for (RelatedFlagshipEtf etf : relatedEtfs) {
                    if (etf.netFlow5dYi() != null) {
                        etf5dSum = etf5dSum == null ? etf.netFlow5dYi() : etf5dSum.add(etf.netFlow5dYi());
                    }
                    if (leadEtfStreak == null && etf.flowStreakDays() != null) {
                        leadEtfStreak = etf.flowStreakDays();
                    }
                    if (etf.flowAsOfDate() != null
                            && (etfAsOf == null || etf.flowAsOfDate().compareTo(etfAsOf) > 0)) {
                        etfAsOf = etf.flowAsOfDate();
                    }
                }
                if (etf5dSum != null) {
                    etf5dSum = etf5dSum.setScale(2, RoundingMode.HALF_UP);
                }
                PersistenceTag persistence = classifyPersistence(net3d, net5d, streakDays, etf5dSum, leadEtfStreak);

                allItems.add(new SectorFlowItem(
                        row.sectorCode(),
                        row.sectorName(),
                        inflowYi,
                        outflowYi,
                        netYi,
                        netRatio,
                        pct,
                        row.leaderSymbol(),
                        row.leaderName(),
                        leaderPct,
                        quadrant.code(),
                        quadrant.label(),
                        net3d,
                        net5d,
                        net10d,
                        streakDays,
                        turnPositive,
                        relatedEtfs,
                        etf5dSum,
                        leadEtfStreak,
                        etfAsOf,
                        persistence.code(),
                        persistence.label()
                ));
            }
        }

        allItems.sort(Comparator.comparing(
                SectorFlowItem::netYi,
                Comparator.nullsLast(Comparator.reverseOrder())
        ));

        List<SectorFlowItem> inflowTop = allItems.stream()
                .filter(i -> i.netYi() != null && i.netYi().signum() > 0)
                .limit(10)
                .toList();

        List<SectorFlowItem> outflowTop = allItems.stream()
                .filter(i -> i.netYi() != null && i.netYi().signum() < 0)
                .sorted(Comparator.comparing(SectorFlowItem::netYi))
                .limit(10)
                .toList();

        List<SectorFlowItem> streakSectors = allItems.stream()
                .filter(i -> i.streakDays() >= 2)
                .sorted(Comparator.comparingInt(SectorFlowItem::streakDays).reversed()
                        .thenComparing(SectorFlowItem::netYi, Comparator.nullsLast(Comparator.reverseOrder())))
                .limit(10)
                .toList();

        List<SectorFlowItem> turnPositiveSectors = allItems.stream()
                .filter(SectorFlowItem::turnPositive)
                .sorted(Comparator.comparing(
                        SectorFlowItem::netYi,
                        Comparator.nullsLast(Comparator.reverseOrder())))
                .limit(10)
                .toList();

        List<String> dateStrings = historyDates == null ? List.of()
                : historyDates.stream().map(LocalDate::toString).toList();

        return new SectorFlowSnapshot(
                mode,
                tradeDate.toString(),
                capturedAt == null ? "" : capturedAt.format(DT_FMT),
                SOURCE_LABEL,
                archivedToday,
                dateStrings.size(),
                dateStrings,
                inflowCount,
                outflowCount,
                totalNetYi.setScale(2, RoundingMode.HALF_UP),
                inflowTop.isEmpty() ? null : inflowTop.get(0),
                outflowTop.isEmpty() ? null : outflowTop.get(0),
                streakSectors,
                turnPositiveSectors,
                inflowTop,
                outflowTop,
                allItems,
                degradationNote,
                METHODOLOGY_NOTE
        );
    }

    /** 构建单行业 20~30 交易日资金流趋势视图。 */
    public static SectorHistoryView buildHistoryView(
            String sectorCode,
            String fallbackName,
            List<DailySectorRow> ascRows) {

        List<DailySectorRow> ordered = ascRows == null ? List.of()
                : ascRows.stream()
                .filter(r -> r != null && r.tradeDate() != null)
                .sorted(Comparator.comparing(DailySectorRow::tradeDate))
                .toList();

        String sectorName = ordered.isEmpty()
                ? (fallbackName == null ? sectorCode : fallbackName)
                : ordered.get(ordered.size() - 1).sectorName();

        List<SectorHistoryPoint> points = ordered.stream()
                .map(r -> new SectorHistoryPoint(
                        r.tradeDate().toString(),
                        r.inflowYi(),
                        r.outflowYi(),
                        r.netYi(),
                        scale2(r.netRatioPct()),
                        scale2(r.pctChange()),
                        r.leaderName()
                ))
                .toList();

        return new SectorHistoryView(
                sectorCode,
                sectorName,
                resolveRelatedEtfs(sectorCode),
                sumTailYi(ordered, 5, 2),
                sumTailYi(ordered, 10, 5),
                sumTailYi(ordered, 20, 10),
                computeStreakDays(ordered),
                points
        );
    }

    static BigDecimal sumTailYi(List<DailySectorRow> asc, int window, int minSamples) {
        if (asc == null || asc.size() < minSamples) return null;
        int start = Math.max(0, asc.size() - window);
        BigDecimal sum = BigDecimal.ZERO;
        for (int i = start; i < asc.size(); i++) {
            BigDecimal net = asc.get(i).netYi();
            if (net != null) {
                sum = sum.add(net);
            }
        }
        return sum.setScale(2, RoundingMode.HALF_UP);
    }

    static int computeStreakDays(List<DailySectorRow> asc) {
        if (asc == null || asc.isEmpty()) return 0;
        BigDecimal lastNet = asc.get(asc.size() - 1).netYi();
        if (lastNet == null || lastNet.signum() == 0) return 0;
        int sign = lastNet.signum();
        int count = 0;
        for (int i = asc.size() - 1; i >= 0; i--) {
            BigDecimal cur = asc.get(i).netYi();
            if (cur == null || cur.signum() != sign) break;
            count++;
        }
        return sign > 0 ? count : -count;
    }

    static boolean isTurnPositive(List<DailySectorRow> asc) {
        if (asc == null || asc.size() < 2) return false;
        BigDecimal prev = asc.get(asc.size() - 2).netYi();
        BigDecimal today = asc.get(asc.size() - 1).netYi();
        if (prev == null || today == null) return false;
        return prev.signum() < 0 && today.compareTo(TURN_POSITIVE_MIN_YI) >= 0;
    }

    static BigDecimal yuanToYi(BigDecimal yuan) {
        if (yuan == null) return null;
        return yuan.divide(YI, 2, RoundingMode.HALF_UP);
    }

    private static BigDecimal scale2(BigDecimal v) {
        return v == null ? null : v.setScale(2, RoundingMode.HALF_UP);
    }
}

package com.ai.daily.service;

import com.ai.daily.entity.EtfPriceHistory;
import com.ai.daily.entity.MarketValuationHistory;
import com.ai.daily.newsradar.NewsRadarRepository;
import com.ai.daily.newsradar.NewsRadarRuleEngine;
import com.ai.daily.screener.EtfPriceSeriesSelector;
import com.ai.daily.screener.IndexFundPool;
import com.ai.daily.screener.PricePosition;
import com.ai.daily.screener.PricePositionCalculator;
import com.ai.daily.screener.v2.ValuationMath;
import com.ai.daily.warehouse.WarehouseRepository;
import com.ai.daily.warehouse.WarehouseRows;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * AI 对话（{@code /chat}）的本地投研数仓只读事实检索器。
 *
 * <p><b>三条铁律</b>：
 * <ol>
 *   <li><b>100% 零外部网络请求</b>：只读本地 {@code md_*} 数仓、{@code market_valuation_history}
 *       与 {@code etf_price_history}，绝不在对话线程触发东财/腾讯外呼或消耗限速额度；</li>
 *   <li><b>规则定数字，AI 只做转述与对比</b>（ADR-001）：所有分位、年化、回撤由确定性计算器产出，
 *       缺失项明确标注「本地暂未同步」，绝不补 0；</li>
 *   <li><b>容错隔离</b>：单表为空或数仓未初始化时静默返回空列表，不影响简报文本对话。</li>
 * </ol>
 */
@Slf4j
@Component
public class ChatMarketFactsRetriever {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final int MAX_TARGETS = 3;
    private static final Pattern CODE_6 = Pattern.compile("(?<!\\d)((?:00|15|30|39|51|56|58|60|68|89)\\d{4})(?!\\d)");
    private static final Pattern CJK_NAME = Pattern.compile("[\\u4e00-\\u9fff]{2,6}");
    private static final String VALUATION_SOURCE_STOCK = "eastmoney-valueanalysis";
    private static final String ADJ_QFQ = "QFQ";

    /** 高频口语简称 → 代表 ETF 代码快捷映射（指数池名称之外的常用口语词）。 */
    private static final Map<String, String> ALIAS_TO_ETF = Map.ofEntries(
            Map.entry("沪深300", "510300"),
            Map.entry("中证500", "510500"),
            Map.entry("创业板etf", "159915"),
            Map.entry("科创50", "588000"),
            Map.entry("科创100", "588220"),
            Map.entry("双创50", "159781"),
            Map.entry("科创创业", "159781"),
            Map.entry("半导体etf", "512480"),
            Map.entry("芯片etf", "512480"),
            Map.entry("人工智能etf", "515070"),
            Map.entry("红利低波", "512890"),
            Map.entry("恒生科技", "513180"),
            Map.entry("纳指", "513100"),
            Map.entry("纳斯达克", "513100"),
            Map.entry("标普500", "513500"),
            Map.entry("黄金etf", "518880"),
            Map.entry("军工etf", "512660"),
            Map.entry("医疗etf", "159847"),
            Map.entry("消费etf", "159672"),
            Map.entry("券商etf", "512000"),
            Map.entry("新能源车etf", "515030")
    );

    private static final Set<String> GENERIC_WORDS = Set.of(
            "最近", "今天", "今日", "现在", "目前", "估值", "行情", "消息面", "利好", "利空",
            "分位", "年化", "回撤", "对比", "比较", "哪个", "怎么看", "怎么样", "多少", "什么",
            "位置", "可以", "适合", "底仓", "波段", "股票", "指数", "基金", "市场", "大盘",
            "主力", "资金", "成交额", "人工智能", "半导体", "芯片", "大模型", "科技", "红利"
    );

    private final IndexFundPool indexFundPool;
    private final MarketValuationHistoryService valuationHistoryService;
    private final EtfPriceHistoryService etfPriceHistoryService;
    private final WarehouseRepository warehouseRepository;
    @Nullable
    private final NewsRadarRepository newsRadarRepository;

    @Autowired
    public ChatMarketFactsRetriever(
            @Nullable IndexFundPool indexFundPool,
            @Nullable MarketValuationHistoryService valuationHistoryService,
            @Nullable EtfPriceHistoryService etfPriceHistoryService,
            @Nullable WarehouseRepository warehouseRepository,
            @Nullable NewsRadarRepository newsRadarRepository) {
        this.indexFundPool = indexFundPool;
        this.valuationHistoryService = valuationHistoryService;
        this.etfPriceHistoryService = etfPriceHistoryService;
        this.warehouseRepository = warehouseRepository;
        this.newsRadarRepository = newsRadarRepository;
    }

    public ChatMarketFactsRetriever(
            @Nullable IndexFundPool indexFundPool,
            @Nullable MarketValuationHistoryService valuationHistoryService,
            @Nullable EtfPriceHistoryService etfPriceHistoryService,
            @Nullable WarehouseRepository warehouseRepository) {
        this(indexFundPool, valuationHistoryService, etfPriceHistoryService, warehouseRepository, null);
    }

    public record FactPassage(
            String lookupCode,
            String title,
            String asOf,
            String heading,
            String body
    ) {
    }

    public List<FactPassage> retrieve(String query) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        try {
            LocalDate today = LocalDate.now(SHANGHAI);
            List<Target> targets = detectTargets(query);
            if (targets.isEmpty()) {
                FactPassage generalNews = buildGeneralNewsRadarPassage(query, today);
                return generalNews == null ? List.of() : List.of(generalNews);
            }
            List<FactPassage> out = new ArrayList<>();
            for (Target target : targets) {
                FactPassage passage = target.isEtfOrIndex()
                        ? buildEtfOrIndexPassage(target, today)
                        : buildStockPassage(target, today);
                if (passage != null) {
                    out.add(passage);
                }
                if (out.size() >= MAX_TARGETS) {
                    break;
                }
            }
            return out;
        } catch (Exception e) {
            log.debug("AI 对话提取本地数仓事实跳过：{}", e.getMessage());
            return List.of();
        }
    }

    private record Target(String code, String name, String assetType, IndexFundPool.Fund poolFund) {
        boolean isEtfOrIndex() {
            return "ETF".equals(assetType) || "INDEX".equals(assetType) || poolFund != null;
        }
    }

    private List<Target> detectTargets(String query) {
        String lower = query.toLowerCase(Locale.ROOT);
        Map<String, Target> found = new LinkedHashMap<>();

        // 1. 显式 6 位代码匹配
        Matcher m = CODE_6.matcher(lower);
        while (m.find() && found.size() < MAX_TARGETS) {
            String code = m.group(1);
            IndexFundPool.Fund byEtf = indexFundPool == null ? null : indexFundPool.byEtfCode(code);
            if (byEtf != null) {
                found.putIfAbsent("ETF:" + code, new Target(code, byEtf.etfName(), "ETF", byEtf));
                continue;
            }
            IndexFundPool.Fund byCsi = indexFundPool == null ? null : indexFundPool.byCsindexCode(code);
            if (byCsi != null) {
                String lookup = byCsi.etfCode() != null ? byCsi.etfCode() : code;
                found.putIfAbsent("IDX:" + byCsi.indexCode(),
                        new Target(lookup, byCsi.indexName(), byCsi.etfCode() != null ? "ETF" : "INDEX", byCsi));
                continue;
            }
            if (code.startsWith("5") || code.startsWith("159") || code.startsWith("15")) {
                String name = lookupWarehouseName("ETF", code);
                found.putIfAbsent("ETF:" + code, new Target(code, name != null ? name : ("ETF " + code), "ETF", null));
            } else {
                String name = lookupWarehouseName("STOCK", code);
                found.putIfAbsent("STOCK:" + code, new Target(code, name != null ? name : ("个股 " + code), "STOCK", null));
            }
        }

        // 2. 高频口语简称映射
        for (Map.Entry<String, String> entry : ALIAS_TO_ETF.entrySet()) {
            if (found.size() >= MAX_TARGETS) break;
            if (lower.contains(entry.getKey())) {
                String etfCode = entry.getValue();
                IndexFundPool.Fund poolFund = indexFundPool == null ? null : indexFundPool.byEtfCode(etfCode);
                String label = poolFund != null && poolFund.etfName() != null ? poolFund.etfName() : entry.getKey().toUpperCase(Locale.ROOT);
                found.putIfAbsent("ETF:" + etfCode, new Target(etfCode, label, "ETF", poolFund));
            }
        }

        // 3. 指数池全量名称匹配
        if (indexFundPool != null && found.size() < MAX_TARGETS) {
            for (IndexFundPool.Fund f : indexFundPool.funds()) {
                if (found.size() >= MAX_TARGETS) break;
                String etfName = f.etfName() == null ? "" : f.etfName().toLowerCase(Locale.ROOT);
                String idxName = f.indexName() == null ? "" : f.indexName().toLowerCase(Locale.ROOT);
                if ((!etfName.isEmpty() && lower.contains(etfName))
                        || (idxName.length() >= 3 && lower.contains(idxName))) {
                    String code = f.etfCode() != null ? f.etfCode() : f.indexCode();
                    found.putIfAbsent("ETF:" + code,
                            new Target(code, f.etfName() != null ? f.etfName() : f.indexName(),
                                    f.etfCode() != null ? "ETF" : "INDEX", f));
                }
            }
        }

        // 4. 本地数仓 md_instrument 股票专名精确匹配（如「贵州茅台」「宁德时代」）
        if (warehouseRepository != null && found.size() < MAX_TARGETS) {
            Matcher cjk = CJK_NAME.matcher(query);
            while (cjk.find() && found.size() < MAX_TARGETS) {
                String token = cjk.group();
                if (token.length() < 3 || GENERIC_WORDS.contains(token)) continue;
                List<WarehouseRows.Instrument> hits = warehouseRepository.searchInstruments(token, 3);
                for (WarehouseRows.Instrument inst : hits) {
                    if (inst.name() != null && query.contains(inst.name()) && !"INDEX".equals(inst.assetType())) {
                        found.putIfAbsent(inst.instrumentCode(),
                                new Target(inst.rawCode(), inst.name(), inst.assetType(), null));
                        break;
                    }
                }
            }
        }

        return new ArrayList<>(found.values());
    }

    private String lookupWarehouseName(String assetType, String rawCode) {
        if (warehouseRepository == null) return null;
        try {
            return warehouseRepository.findInstrumentByRaw(assetType, rawCode)
                    .map(WarehouseRows.Instrument::name)
                    .orElse(null);
        } catch (Exception e) {
            return null;
        }
    }

    private FactPassage buildEtfOrIndexPassage(Target target, LocalDate today) {
        String etfCode = target.poolFund() != null && target.poolFund().etfCode() != null
                ? target.poolFund().etfCode()
                : target.code();
        List<PricePositionCalculator.Bar> bars = loadEtfBars(etfCode, today);
        MarketValuationHistory val = loadIndexValuation(target.poolFund());

        if (bars.isEmpty() && val == null) {
            return null;
        }

        StringBuilder sb = new StringBuilder();
        String title = (target.name() != null ? target.name() : etfCode) + "（" + etfCode + "）本地数仓实盘与估值快照";
        sb.append("标的：").append(target.name() != null ? target.name() : etfCode)
                .append("（代码 ").append(etfCode).append("，类型 ").append(target.assetType()).append("）\n");

        String asOf = today.toString();
        if (target.poolFund() != null) {
            sb.append("跟踪指数：").append(target.poolFund().indexName())
                    .append("（").append(target.poolFund().indexCode()).append("）\n");
        }

        if (val != null) {
            if (val.getTradeDate() != null) {
                asOf = val.getTradeDate().toString();
            }
            sb.append("指数估值（口径 ").append(val.getSource() != null ? val.getSource() : target.poolFund().valuationSource())
                    .append("，数据日 ").append(val.getTradeDate()).append("）：")
                    .append("PE(TTM)=").append(fmt(val.getPeTtm(), 2))
                    .append("，历史 PE 分位=").append(fmt(val.getPePercentile(), 1)).append("%\n");
        } else {
            sb.append("指数估值：本地仓库暂无该标的绑定的指数 PE 历史分位\n");
        }

        if (!bars.isEmpty()) {
            PricePositionCalculator.Bar latestBar = bars.get(bars.size() - 1);
            asOf = latestBar.date().toString();
            PricePosition pos = PricePositionCalculator.compute(bars);
            sb.append("最新本地收盘价：").append(fmt(latestBar.close(), 3))
                    .append("（截止 ").append(latestBar.date()).append("，本地样本 ").append(bars.size()).append(" 根前复权日线）\n");
            if (pos.isAvailable()) {
                sb.append("一年价格位置分位：").append(fmtPct(pos.getPricePercentile()))
                        .append("，距一年高点回撤：-").append(fmtPct(pos.getDrawdownFromHigh()))
                        .append("，对 MA20：").append(fmtSignedPct(pos.getVsMa20()))
                        .append("，对 MA250：").append(fmtSignedPct(pos.getVsMa250())).append("\n");
                sb.append("长期趋势指标：近 3 年年化(CAGR)=").append(pos.getThreeYearCagr() == null ? "样本不足" : fmtSignedPct(pos.getThreeYearCagr()))
                        .append("，近 5 年年化(CAGR)=").append(pos.getFiveYearCagr() == null ? "样本不足" : fmtSignedPct(pos.getFiveYearCagr()))
                        .append("，近 3 年最大回撤=").append(pos.getMaxDrawdownThreeYear() == null ? "样本不足" : fmtPct(pos.getMaxDrawdownThreeYear()))
                        .append("（回撤修复：").append(pos.getThreeYearDrawdownRecovered() == null ? "未确认"
                                : (pos.getThreeYearDrawdownRecovered() ? "已修复前高" : "尚未回到前高")).append("）\n");
            }
        } else {
            sb.append("价格与长期年化：本地日线暂未同步，可前往代码查询页实时拉取\n");
        }
        appendRecentRadarNews(sb, etfCode, target.name(), today);
        sb.append("数据说明：以上均为本地数仓确定性计算事实，仅供参考核对，不构成投资建议。");

        return new FactPassage(
                etfCode,
                title,
                asOf,
                asOf + " · 数仓事实 · " + title,
                sb.toString()
        );
    }

    private FactPassage buildStockPassage(Target target, LocalDate today) {
        if (warehouseRepository == null) return null;
        String key = "STOCK:" + target.code();
        List<WarehouseRows.PriceBar> priceRows = warehouseRepository.latestPrices(key, ADJ_QFQ, 1400);
        List<WarehouseRows.ValuationPoint> valPoints =
                warehouseRepository.valuationSeries(key, VALUATION_SOURCE_STOCK, today.minusYears(10));
        List<WarehouseRows.FinancialReport> fins =
                warehouseRepository.financialsAvailableAsOf(target.code(), today, 12);

        if (priceRows.isEmpty() && valPoints.isEmpty() && fins.isEmpty()) {
            return null;
        }

        StringBuilder sb = new StringBuilder();
        String title = (target.name() != null ? target.name() : target.code()) + "（" + target.code() + "）本地数仓基本面与量价快照";
        sb.append("个股：").append(target.name() != null ? target.name() : target.code())
                .append("（代码 ").append(target.code()).append("）\n");

        String asOf = today.toString();
        Optional<WarehouseRows.Instrument> instOpt = warehouseRepository.findInstrument(key);
        instOpt.ifPresent(inst -> {
            if (inst.industry() != null && !inst.industry().isBlank()) {
                sb.append("所属行业：").append(inst.industry()).append("\n");
            }
        });

        if (!valPoints.isEmpty()) {
            WarehouseRows.ValuationPoint lastVal = valPoints.get(valPoints.size() - 1);
            ValuationMath.Percentiles pcts = ValuationMath.compute(valPoints);
            BigDecimal pePct = pcts.pe().get(lastVal.tradeDate());
            asOf = lastVal.tradeDate().toString();
            sb.append("同源估值（东财估值分析，截止 ").append(lastVal.tradeDate()).append("）：")
                    .append("PE(TTM)=").append(fmt(lastVal.peTtm(), 2))
                    .append("，自身历史 PE 分位=").append(pePct == null ? "亏损或未确认" : fmt(pePct, 1) + "%")
                    .append("，PB=").append(fmt(lastVal.pbMrq(), 2)).append("\n");
        } else {
            sb.append("同源估值历史：本地仓库待同步（可在代码查询页按需拉取）\n");
        }

        if (!priceRows.isEmpty()) {
            WarehouseRows.PriceBar lastBar = priceRows.get(priceRows.size() - 1);
            asOf = lastBar.tradeDate().toString();
            List<PricePositionCalculator.Bar> bars = priceRows.stream()
                    .filter(b -> b.tradeDate() != null && b.closePrice() != null && b.closePrice().signum() > 0)
                    .map(b -> new PricePositionCalculator.Bar(b.tradeDate(), b.closePrice()))
                    .toList();
            PricePosition pos = PricePositionCalculator.compute(bars);
            sb.append("最新本地收盘价：").append(fmt(lastBar.closePrice(), 2))
                    .append("（截止 ").append(lastBar.tradeDate()).append("，样本 ").append(bars.size()).append(" 根日线）\n");
            if (pos.isAvailable()) {
                sb.append("一年价格分位：").append(fmtPct(pos.getPricePercentile()))
                        .append("，近 3 年年化=").append(pos.getThreeYearCagr() == null ? "样本不足" : fmtSignedPct(pos.getThreeYearCagr()))
                        .append("，近 5 年年化=").append(pos.getFiveYearCagr() == null ? "样本不足" : fmtSignedPct(pos.getFiveYearCagr()))
                        .append("，近 3 年最大回撤=").append(pos.getMaxDrawdownThreeYear() == null ? "样本不足" : fmtPct(pos.getMaxDrawdownThreeYear()))
                        .append("（").append(Boolean.TRUE.equals(pos.getThreeYearDrawdownRecovered()) ? "已修复" : "未修复或未确认").append("）\n");
            }
        }

        if (!fins.isEmpty()) {
            WarehouseRows.FinancialReport latestFin = fins.get(0);
            sb.append("最近披露财报（报告期 ").append(latestFin.reportDate()).append("）：")
                    .append("营收同比=").append(fmtSignedPct(latestFin.revenueYoy()))
                    .append("，归母净利同比=").append(fmtSignedPct(latestFin.netProfitYoy()))
                    .append("，ROE=").append(fmtPct(latestFin.roe())).append("\n");
        }
        appendRecentRadarNews(sb, target.code(), target.name(), today);
        sb.append("数据说明：以上均为本地数仓确定性计算事实，仅供参考核对，不构成投资建议。");

        return new FactPassage(
                target.code(),
                title,
                asOf,
                asOf + " · 数仓事实 · " + title,
                sb.toString()
        );
    }

    private List<PricePositionCalculator.Bar> loadEtfBars(String etfCode, LocalDate today) {
        List<PricePositionCalculator.Bar> fromWarehouse = List.of();
        if (warehouseRepository != null && etfCode.matches("\\d{6}")) {
            try {
                fromWarehouse = warehouseRepository.latestPrices("ETF:" + etfCode, ADJ_QFQ, 1500).stream()
                        .filter(b -> b.tradeDate() != null && b.closePrice() != null && b.closePrice().signum() > 0)
                        .map(b -> new PricePositionCalculator.Bar(b.tradeDate(), b.closePrice()))
                        .toList();
            } catch (Exception ignored) {
            }
        }
        List<PricePositionCalculator.Bar> fromHistory = List.of();
        if (etfPriceHistoryService != null && etfCode.matches("\\d{6}")) {
            try {
                List<EtfPriceSeriesSelector.Point> pts = new ArrayList<>();
                for (EtfPriceHistory row : etfPriceHistoryService.latestBatch(
                        List.of(etfCode), today.minusDays(2000), EtfPriceHistoryService.QFQ)) {
                    pts.add(new EtfPriceSeriesSelector.Point(
                            row.getTradeDate(), row.getClose(), row.getSource(), row.getAdjustmentType()));
                }
                fromHistory = EtfPriceSeriesSelector.select(pts, 1500);
            } catch (Exception ignored) {
            }
        }
        if (fromWarehouse.isEmpty()) return fromHistory;
        if (fromHistory.isEmpty()) return fromWarehouse;
        boolean preferHistory = EtfPriceSeriesSelector.preferCandidate(
                fromHistory.get(fromHistory.size() - 1).date(),
                fromHistory.size(),
                fromWarehouse.get(fromWarehouse.size() - 1).date(),
                fromWarehouse.size()
        );
        return preferHistory ? fromHistory : fromWarehouse;
    }

    private void appendRecentRadarNews(StringBuilder sb, String rawCode, String name, LocalDate today) {
        if (newsRadarRepository == null || rawCode == null) return;
        try {
            String canon = NewsRadarRuleEngine.canonicalTargetCode(rawCode, name);
            List<NewsRadarRepository.StoredNewsRow> news =
                    newsRadarRepository.queryRecentForCode(canon, rawCode, today.minusDays(7), 3);
            if (news.isEmpty()) return;
            sb.append("近 7 天多源实时资讯（新浪/同花顺/华尔街见闻入库）：\n");
            for (NewsRadarRepository.StoredNewsRow row : news) {
                NewsRadarRuleEngine.AnalyzedNews n = row.news();
                sb.append("  - [").append(n.publishDate()).append(" · ").append(n.tierLabel())
                        .append(" · ").append(n.polarityLabel()).append(n.aiRefined() ? " · AI精标" : "")
                        .append("] ").append(n.title());
                if (n.aiNote() != null && !n.aiNote().isBlank()) {
                    sb.append("（").append(n.aiNote()).append("）");
                }
                sb.append("\n");
            }
        } catch (Exception ignored) {
        }
    }

    private FactPassage buildGeneralNewsRadarPassage(String query, LocalDate today) {
        if (newsRadarRepository == null) return null;
        if (!query.contains("新闻") && !query.contains("消息") && !query.contains("利好")
                && !query.contains("利空") && !query.contains("政策") && !query.contains("资讯")) {
            return null;
        }
        try {
            List<NewsRadarRepository.StoredNewsRow> rows =
                    newsRadarRepository.queryPublishedSince(today.minusDays(2).atStartOfDay(), 8);
            if (rows.isEmpty()) return null;
            StringBuilder sb = new StringBuilder("近 48 小时多源实时财经重磅资讯摘要（新浪/同花顺/华尔街见闻）：\n");
            for (NewsRadarRepository.StoredNewsRow r : rows.stream().limit(6).toList()) {
                NewsRadarRuleEngine.AnalyzedNews n = r.news();
                sb.append("- [").append(n.publishedAt().toString().replace('T', ' '))
                        .append(" · ").append(n.tierLabel()).append(" · ").append(n.polarityLabel())
                        .append("] ").append(n.title());
                if (n.aiNote() != null && !n.aiNote().isBlank()) {
                    sb.append("｜精解：").append(n.aiNote());
                }
                sb.append("\n");
            }
            return new FactPassage(
                    "NEWS_RADAR",
                    "近 48 小时多源实时重磅财经资讯",
                    today.toString(),
                    today + " · 实时资讯雷达 · 多源重磅汇总",
                    sb.toString());
        } catch (Exception e) {
            return null;
        }
    }

    private MarketValuationHistory loadIndexValuation(IndexFundPool.Fund fund) {
        if (fund == null || !fund.hasValuation() || valuationHistoryService == null) {
            return null;
        }
        try {
            Map<String, MarketValuationHistory> map = valuationHistoryService.latestForIndices(
                    List.of(new MarketValuationHistoryService.Key(fund.indexCode(), fund.percentileMethod())));
            return map.get(fund.indexCode());
        } catch (Exception e) {
            return null;
        }
    }

    private static String fmt(BigDecimal v, int scale) {
        return v == null ? "未确认" : v.setScale(scale, RoundingMode.HALF_UP).toPlainString();
    }

    private static String fmtPct(BigDecimal v) {
        return v == null ? "未确认" : v.setScale(1, RoundingMode.HALF_UP).toPlainString() + "%";
    }

    private static String fmtSignedPct(BigDecimal v) {
        if (v == null) return "未确认";
        BigDecimal scaled = v.setScale(1, RoundingMode.HALF_UP);
        return (scaled.signum() > 0 ? "+" : "") + scaled.toPlainString() + "%";
    }
}

package com.ai.daily.service;

import com.ai.daily.entity.EtfPriceHistory;
import com.ai.daily.entity.MarketValuationHistory;
import com.ai.daily.newsradar.NewsRadarRepository;
import com.ai.daily.newsradar.NewsRadarRuleEngine;
import com.ai.daily.portfolio.PortfolioBriefingRepository;
import com.ai.daily.portfolio.PortfolioDTO;
import com.ai.daily.portfolio.PortfolioRepository;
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
            Map.entry("机器人etf", "562500"),
            Map.entry("人形机器人", "562500"),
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
    @Nullable
    private final PortfolioRepository portfolioRepository;
    @Nullable
    private final PortfolioBriefingRepository briefingRepository;

    @Autowired
    public ChatMarketFactsRetriever(
            @Nullable IndexFundPool indexFundPool,
            @Nullable MarketValuationHistoryService valuationHistoryService,
            @Nullable EtfPriceHistoryService etfPriceHistoryService,
            @Nullable WarehouseRepository warehouseRepository,
            @Nullable NewsRadarRepository newsRadarRepository,
            @Nullable PortfolioRepository portfolioRepository,
            @Nullable PortfolioBriefingRepository briefingRepository) {
        this.indexFundPool = indexFundPool;
        this.valuationHistoryService = valuationHistoryService;
        this.etfPriceHistoryService = etfPriceHistoryService;
        this.warehouseRepository = warehouseRepository;
        this.newsRadarRepository = newsRadarRepository;
        this.portfolioRepository = portfolioRepository;
        this.briefingRepository = briefingRepository;
    }

    public ChatMarketFactsRetriever(
            @Nullable IndexFundPool indexFundPool,
            @Nullable MarketValuationHistoryService valuationHistoryService,
            @Nullable EtfPriceHistoryService etfPriceHistoryService,
            @Nullable WarehouseRepository warehouseRepository,
            @Nullable NewsRadarRepository newsRadarRepository) {
        this(indexFundPool, valuationHistoryService, etfPriceHistoryService, warehouseRepository,
                newsRadarRepository, null, null);
    }

    public ChatMarketFactsRetriever(
            @Nullable IndexFundPool indexFundPool,
            @Nullable MarketValuationHistoryService valuationHistoryService,
            @Nullable EtfPriceHistoryService etfPriceHistoryService,
            @Nullable WarehouseRepository warehouseRepository) {
        this(indexFundPool, valuationHistoryService, etfPriceHistoryService, warehouseRepository,
                null, null, null);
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
        return retrieve(query, null);
    }

    /** 面向指定登录用户检索本地数仓 + 实盘持仓上下文事实（100% 零外呼，ADR-034）。 */
    public List<FactPassage> retrieve(String query, @Nullable Long userId) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        try {
            LocalDate today = LocalDate.now(SHANGHAI);
            List<FactPassage> out = new ArrayList<>();

            // 0. 若登录用户提问涉及个人持仓/仓位/盈亏/对我影响，优先零外呼注入其云端实盘持仓快照
            if (userId != null && portfolioRepository != null && isPortfolioRelatedQuery(query)) {
                FactPassage portfolioPassage = buildUserPortfolioPassage(userId, today);
                if (portfolioPassage != null) {
                    out.add(portfolioPassage);
                }
            }

            List<Target> targets = detectTargets(query);
            if (targets.isEmpty()) {
                FactPassage generalNews = buildGeneralNewsRadarPassage(query, today);
                if (generalNews != null) {
                    out.add(generalNews);
                }
                return out;
            }
            for (Target target : targets) {
                if (out.size() >= MAX_TARGETS) {
                    break;
                }
                FactPassage passage = target.isEtfOrIndex()
                        ? buildEtfOrIndexPassage(target, today)
                        : buildStockPassage(target, today);
                if (passage != null) {
                    out.add(passage);
                }
            }
            return out;
        } catch (Exception e) {
            log.debug("AI 对话提取本地数仓事实跳过：{}", e.getMessage());
            return List.of();
        }
    }

    public static boolean isPortfolioRelatedQuery(String query) {
        if (query == null || query.isBlank()) return false;
        String q = query.toLowerCase(Locale.ROOT);
        for (String kw : List.of(
                "持仓", "仓位", "我的组合", "我的账户", "我买的", "我持有", "我手里", "我拿着",
                "对我", "浮亏", "浮盈", "加仓", "减仓", "调仓", "补仓", "分散", "超配",
                "重叠", "重仓", "早报", "午间研判", "盘后复盘", "我的etf", "我的股票", "体检")) {
            if (q.contains(kw)) return true;
        }
        return false;
    }

    private FactPassage buildUserPortfolioPassage(Long userId, LocalDate today) {
        if (portfolioRepository == null) return null;
        try {
            List<PortfolioRepository.HoldingRow> holdings = portfolioRepository.listHoldings(userId);
            if (holdings == null || holdings.isEmpty()) return null;
            PortfolioRepository.AccountRow acc = portfolioRepository.findAccount(userId).orElse(null);

            BigDecimal totalCost = BigDecimal.ZERO;
            BigDecimal totalRefMv = BigDecimal.ZERO;
            int pricedCount = 0;
            Map<String, BigDecimal> groupRefMv = new LinkedHashMap<>();
            Map<String, BigDecimal> refPriceByCode = new LinkedHashMap<>();
            for (PortfolioRepository.HoldingRow h : holdings) {
                if (h.shares() <= 0) continue;
                BigDecimal c = h.totalCost() == null ? BigDecimal.ZERO : h.totalCost();
                totalCost = totalCost.add(c);
                BigDecimal refPrice = lookupLatestLocalClose(h.assetType(), h.rawCode(), today);
                BigDecimal mv = null;
                if (refPrice != null && refPrice.signum() > 0) {
                    refPriceByCode.put(h.rawCode(), refPrice);
                    mv = refPrice.multiply(BigDecimal.valueOf(h.shares())).setScale(2, RoundingMode.HALF_UP);
                    pricedCount++;
                } else if (h.brokerMarketValue() != null && h.brokerMarketValue().signum() > 0) {
                    mv = h.brokerMarketValue();
                    pricedCount++;
                }
                BigDecimal weightBasis = mv != null ? mv : c;
                totalRefMv = totalRefMv.add(weightBasis);
                groupRefMv.merge(PortfolioDTO.labelOfGroup(h.assetGroup()), weightBasis, BigDecimal::add);
            }
            BigDecimal cash = (acc != null && acc.cashBalance() != null) ? acc.cashBalance() : BigDecimal.ZERO;
            BigDecimal totalAssets = totalRefMv.add(cash);
            BigDecimal totalPnl = pricedCount > 0 ? totalRefMv.subtract(totalCost) : null;
            BigDecimal totalPnlPct = (totalPnl != null && totalCost.signum() > 0)
                    ? totalPnl.multiply(BigDecimal.valueOf(100)).divide(totalCost, 2, RoundingMode.HALF_UP)
                    : null;

            StringBuilder sb = new StringBuilder();
            sb.append("【当前用户的云端实盘持仓快照（来自 /portfolio，仅本用户私有可见）】\n");
            if (acc != null && acc.brokerName() != null) {
                sb.append("账户备注：").append(acc.brokerName());
                if (acc.lastSyncAt() != null) sb.append("（最近同步 ").append(acc.lastSyncAt().toString().replace('T', ' ')).append("）");
                sb.append("\n");
            }
            long activeCount = holdings.stream().filter(h -> h.shares() > 0).count();
            sb.append("持仓标的数量：").append(activeCount).append(" 只")
                    .append("｜总投入成本：").append(fmt(totalCost, 2)).append(" 元");
            if (pricedCount > 0 && totalPnl != null) {
                sb.append("｜参考总市值：").append(fmt(totalRefMv, 2)).append(" 元")
                        .append("｜估算浮盈亏：").append(totalPnl.signum() >= 0 ? "+" : "").append(fmt(totalPnl, 2)).append(" 元");
                if (totalPnlPct != null) {
                    sb.append("（").append(totalPnlPct.signum() >= 0 ? "+" : "").append(totalPnlPct).append("%）");
                }
            }
            sb.append("｜可用现金：").append(fmt(cash, 2)).append(" 元\n");

            if (!groupRefMv.isEmpty() && totalAssets.signum() > 0) {
                sb.append(pricedCount > 0 ? "赛道参考市值占比：" : "赛道成本占比：");
                int gi = 0;
                for (Map.Entry<String, BigDecimal> e : groupRefMv.entrySet()) {
                    if (gi++ > 0) sb.append("；");
                    BigDecimal pct = e.getValue().multiply(BigDecimal.valueOf(100))
                            .divide(totalAssets, 1, RoundingMode.HALF_UP);
                    sb.append(e.getKey()).append(" ").append(pct).append("%");
                }
                sb.append("\n");
            }

            sb.append("持仓明细（按成本由高到低）：\n");
            Map<String, String> holdingCodeName = new LinkedHashMap<>();
            int shown = 0;
            for (PortfolioRepository.HoldingRow h : holdings) {
                if (h.shares() <= 0) continue;
                holdingCodeName.put(h.rawCode(), h.name());
                if (shown < 12) {
                    BigDecimal refPx = refPriceByCode.get(h.rawCode());
                    BigDecimal mv = refPx != null
                            ? refPx.multiply(BigDecimal.valueOf(h.shares())).setScale(2, RoundingMode.HALF_UP)
                            : (h.brokerMarketValue() != null && h.brokerMarketValue().signum() > 0 ? h.brokerMarketValue() : h.totalCost());
                    BigDecimal w = totalAssets.signum() > 0 && mv != null
                            ? mv.multiply(BigDecimal.valueOf(100)).divide(totalAssets, 1, RoundingMode.HALF_UP)
                            : BigDecimal.ZERO;
                    sb.append("  - ").append(h.name()).append("（").append(h.rawCode()).append(" · ")
                            .append(PortfolioDTO.labelOfGroup(h.assetGroup())).append("）：")
                            .append(h.shares()).append(" 份，成本价 ").append(fmt(h.avgCost(), 4));
                    if (refPx != null && h.avgCost() != null && h.avgCost().signum() > 0) {
                        BigDecimal pnlPct = refPx.subtract(h.avgCost())
                                .multiply(BigDecimal.valueOf(100))
                                .divide(h.avgCost(), 2, RoundingMode.HALF_UP);
                        sb.append(" 元，参考收盘价 ").append(fmt(refPx, 4))
                                .append(" 元（浮盈 ").append(pnlPct.signum() >= 0 ? "+" : "").append(pnlPct).append("%）");
                    } else {
                        sb.append(" 元");
                    }
                    sb.append("，约占总资产 ").append(w).append("%\n");
                    shown++;
                }
            }

            if (briefingRepository != null) {
                try {
                    briefingRepository.findLatest(userId).ifPresent(br -> sb
                            .append("最近一次持仓时段研判（").append(br.tradeDate()).append(" · ")
                            .append(br.sessionType()).append("）：")
                            .append(br.marketSummary() == null ? "已归档" : br.marketSummary()).append("\n"));
                } catch (Exception ignored) {}
            }

            if (newsRadarRepository != null && !holdingCodeName.isEmpty()) {
                try {
                    List<NewsRadarRepository.StoredNewsRow> recent =
                            newsRadarRepository.queryPublishedSince(today.minusDays(2).atStartOfDay(), 40);
                    List<String> matchedLines = new ArrayList<>();
                    for (NewsRadarRepository.StoredNewsRow r : recent) {
                        var v = NewsRadarRuleEngine.toView(r.id(), r.news(), today.atTime(23, 59), holdingCodeName);
                        if (v.hitsUserHolding() && NewsRadarRuleEngine.isHighValue(v)) {
                            matchedLines.add("  - [" + v.publishDate() + " · " + v.polarityLabel() + " · 命中："
                                    + String.join("、", v.matchedHoldingNames()) + "] " + v.title());
                            if (matchedLines.size() >= 5) break;
                        }
                    }
                    if (!matchedLines.isEmpty()) {
                        sb.append("近 48 小时命中您实盘持仓的高价值资讯：\n");
                        for (String line : matchedLines) sb.append(line).append("\n");
                    }
                } catch (Exception ignored) {}
            }

            sb.append("合规提示：请基于以上客观持仓数据提供风险分析、分散度与多空影响拆解，严禁出现确定性收益承诺或直接交易指令。");
            return new FactPassage(
                    "PORTFOLIO",
                    "我的实盘持仓与风控快照",
                    today.toString(),
                    today + " · 私有实盘持仓 · 云端同步快照",
                    sb.toString());
        } catch (Exception e) {
            log.debug("AI 对话注入个人持仓快照跳过：{}", e.getMessage());
            return null;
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

    /** 零外呼读取单只标的最近一根本地前复权收盘价，供 AI 持仓上下文估算实时参考市值与浮盈亏。 */
    @Nullable
    private BigDecimal lookupLatestLocalClose(String assetType, String rawCode, LocalDate today) {
        if (rawCode == null || rawCode.isBlank()) return null;
        try {
            if ("ETF".equalsIgnoreCase(assetType)) {
                List<PricePositionCalculator.Bar> bars = loadEtfBars(rawCode.trim(), today);
                if (!bars.isEmpty()) {
                    return bars.get(bars.size() - 1).close();
                }
            }
            if (warehouseRepository != null) {
                String prefix = "ETF".equalsIgnoreCase(assetType) ? "ETF:" : "STOCK:";
                List<WarehouseRows.PriceBar> wBars = warehouseRepository.latestPrices(prefix + rawCode.trim(), ADJ_QFQ, 1);
                if (wBars != null && !wBars.isEmpty()) {
                    return wBars.get(wBars.size() - 1).closePrice();
                }
            }
        } catch (Exception ignored) {
        }
        return null;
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

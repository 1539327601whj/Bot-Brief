package com.ai.daily.screener;

import com.ai.daily.entity.EtfPriceHistory;
import com.ai.daily.screener.GlobalBenchmarkKlineDTO.GlobalBenchmarkKlineView;
import com.ai.daily.screener.GlobalBenchmarkKlineDTO.PeValuationSummary;
import com.ai.daily.screener.GlobalBenchmarkKlineDTO.RelatedEtfLink;
import com.ai.daily.screener.GlobalBenchmarkKlineRepository.DailyBarRow;
import com.ai.daily.screener.MarketPulseDTO.GlobalBenchmarkCard;
import com.ai.daily.screener.MarketPulseRuleEngine.GlobalSpec;
import com.ai.daily.screener.MarketQuotesDTO.MarketQuotesBoardView;
import com.ai.daily.screener.MarketQuotesDTO.QuoteListItem;
import com.ai.daily.screener.MarketQuotesDTO.QuoteSearchHit;
import com.ai.daily.service.EtfPriceHistoryService;
import com.ai.daily.warehouse.InstrumentCode;
import com.ai.daily.warehouse.InstrumentResolver;
import com.ai.daily.warehouse.WarehouseRepository;
import com.ai.daily.warehouse.WarehouseRows;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * 「市场行情（/market-quotes）」与全站通用 K 线看盘编排服务（ADR-040）。
 *
 * <ul>
 *   <li>支持 A 股个股、场内 ETF、核心大盘指数与 12 项全球跨市场风向统一查 K 线；</li>
 *   <li>严守数据纪律：零东财外呼、本地数仓优先、缺失时仅温和走腾讯前复权翻页日线并做进程内缓存；</li>
 *   <li>严守 {@code md_price_daily} 单源锁，绝不跨源混写既有数仓表。</li>
 * </ul>
 */
@Slf4j
@Service
public class MarketQuotesService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final BigDecimal YI = BigDecimal.valueOf(100_000_000L);
    private static final long BOARD_CACHE_SECONDS = 30;
    private static final long QUOTE_CACHE_SECONDS = 45;
    private static final long KLINE_CACHE_MINUTES = 10;
    private static final int KLINE_CACHE_MAX = 128;
    private static final int TENCENT_MAX_PAGES = 8; // 8 * 800 = 最多 6,400 个交易日（约 26 年）

    record StaticSpec(String code, String tencentSymbol, String name, String assetType, String tag, String market) {}

    static final List<StaticSpec> CORE_INDICES = List.of(
            new StaticSpec("SH000001", "sh000001", "上证指数", "INDEX", "A股核心指数", "SH"),
            new StaticSpec("SZ399001", "sz399001", "深证成指", "INDEX", "A股核心指数", "SZ"),
            new StaticSpec("SZ399006", "sz399006", "创业板指", "INDEX", "成长宽基", "SZ"),
            new StaticSpec("SH000688", "sh000688", "科创50", "INDEX", "硬科技宽基", "SH"),
            new StaticSpec("SH000300", "sh000300", "沪深300", "INDEX", "蓝筹宽基", "SH"),
            new StaticSpec("SH000905", "sh000905", "中证500", "INDEX", "中盘宽基", "SH"),
            new StaticSpec("SH000852", "sh000852", "中证1000", "INDEX", "小盘宽基", "SH"),
            new StaticSpec("SH000016", "sh000016", "上证50", "INDEX", "超大盘蓝筹", "SH"),
            new StaticSpec("BJ899050", "bj899050", "北证50", "INDEX", "北交所宽基", "BJ")
    );

    static final List<StaticSpec> BELLWETHER_STOCKS = List.of(
            new StaticSpec("600519", "sh600519", "贵州茅台", "STOCK", "白酒消费", "SH"),
            new StaticSpec("300750", "sz300750", "宁德时代", "STOCK", "锂电新能源", "SZ"),
            new StaticSpec("002594", "sz002594", "比亚迪", "STOCK", "新能源汽车", "SZ"),
            new StaticSpec("688981", "sh688981", "中芯国际", "STOCK", "半导体晶圆", "SH"),
            new StaticSpec("688256", "sh688256", "寒武纪", "STOCK", "AI算力芯片", "SH"),
            new StaticSpec("601138", "sh601138", "工业富联", "STOCK", "AI算力硬件", "SH"),
            new StaticSpec("300308", "sz300308", "中际旭创", "STOCK", "光模块CPO", "SZ"),
            new StaticSpec("600036", "sh600036", "招商银行", "STOCK", "银行蓝筹", "SH"),
            new StaticSpec("601318", "sh601318", "中国平安", "STOCK", "保险金融", "SH"),
            new StaticSpec("300059", "sz300059", "东方财富", "STOCK", "互联网券商", "SZ"),
            new StaticSpec("601899", "sh601899", "紫金矿业", "STOCK", "有色黄金", "SH"),
            new StaticSpec("600938", "sh600938", "中国海油", "STOCK", "能源高股息", "SH"),
            new StaticSpec("600900", "sh600900", "长江电力", "STOCK", "公用高股息", "SH"),
            new StaticSpec("000333", "sz000333", "美的集团", "STOCK", "白电制造", "SZ"),
            new StaticSpec("002475", "sz002475", "立讯精密", "STOCK", "消费电子", "SZ"),
            new StaticSpec("300760", "sz300760", "迈瑞医疗", "STOCK", "医疗器械", "SZ")
    );

    private static final Set<String> GLOBAL_SYMBOL_SET = MarketPulseRuleEngine.GLOBAL_BENCHMARKS.stream()
            .map(GlobalSpec::symbol)
            .collect(Collectors.toUnmodifiableSet());

    private static final Map<String, StaticSpec> CORE_INDEX_BY_KEY = buildIndexLookup();

    private static Map<String, StaticSpec> buildIndexLookup() {
        Map<String, StaticSpec> m = new LinkedHashMap<>();
        for (StaticSpec s : CORE_INDICES) {
            m.put(s.code().toUpperCase(Locale.ROOT), s);
            m.put(s.tencentSymbol().toUpperCase(Locale.ROOT), s);
        }
        return Map.copyOf(m);
    }

    private final GlobalBenchmarkKlineService globalBenchmarkKlineService;
    private final InstrumentResolver instrumentResolver;
    private final IndexFundPool indexFundPool;
    private final WarehouseRepository warehouseRepository;
    private final EtfPriceHistoryService etfPriceHistoryService;
    private final AltQuoteSource altQuoteSource;
    private final TencentInstrumentSearchClient searchClient;
    private final ScreenerCache screenerCache;
    private final MarketPulseClient marketPulseClient;
    @Nullable
    private final MarketPulseService marketPulseService;
    @Nullable
    private final KlinePeValuationResolver peValuationResolver;

    @Autowired
    public MarketQuotesService(
            GlobalBenchmarkKlineService globalBenchmarkKlineService,
            InstrumentResolver instrumentResolver,
            IndexFundPool indexFundPool,
            WarehouseRepository warehouseRepository,
            EtfPriceHistoryService etfPriceHistoryService,
            AltQuoteSource altQuoteSource,
            TencentInstrumentSearchClient searchClient,
            ScreenerCache screenerCache,
            MarketPulseClient marketPulseClient,
            @Nullable MarketPulseService marketPulseService,
            @Nullable KlinePeValuationResolver peValuationResolver) {
        this.globalBenchmarkKlineService = globalBenchmarkKlineService;
        this.instrumentResolver = instrumentResolver;
        this.indexFundPool = indexFundPool;
        this.warehouseRepository = warehouseRepository;
        this.etfPriceHistoryService = etfPriceHistoryService;
        this.altQuoteSource = altQuoteSource;
        this.searchClient = searchClient;
        this.screenerCache = screenerCache;
        this.marketPulseClient = marketPulseClient;
        this.marketPulseService = marketPulseService;
        this.peValuationResolver = peValuationResolver;
    }

    /** 兼容既有 10 参构造器（历史单测零修改）。 */
    public MarketQuotesService(
            GlobalBenchmarkKlineService globalBenchmarkKlineService,
            InstrumentResolver instrumentResolver,
            IndexFundPool indexFundPool,
            WarehouseRepository warehouseRepository,
            EtfPriceHistoryService etfPriceHistoryService,
            AltQuoteSource altQuoteSource,
            TencentInstrumentSearchClient searchClient,
            ScreenerCache screenerCache,
            MarketPulseClient marketPulseClient,
            @Nullable MarketPulseService marketPulseService) {
        this(globalBenchmarkKlineService, instrumentResolver, indexFundPool, warehouseRepository,
                etfPriceHistoryService, altQuoteSource, searchClient, screenerCache,
                marketPulseClient, marketPulseService, null);
    }

    private record CachedBoard(MarketQuotesBoardView view, LocalDateTime at) {}
    private record CachedQuote(MarketDataClient.EtfQuote quote, LocalDateTime at) {}
    private record CachedBars(List<DailyBarRow> bars, String source, LocalDateTime at) {}

    private volatile CachedBoard boardCache;
    private final Map<String, CachedQuote> quoteCache = new ConcurrentHashMap<>();
    private final Map<String, CachedBars> barsCache = new ConcurrentHashMap<>();

    // ==================================================================
    // 1. 市场行情板（核心指数 / 主流 ETF / 龙头个股 / 全球跨市场）
    // ==================================================================

    public MarketQuotesBoardView getBoard() {
        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        CachedBoard hit = boardCache;
        if (hit != null && Duration.between(hit.at(), now).getSeconds() < BOARD_CACHE_SECONDS) {
            return hit.view();
        }

        // 分别批量拉取指数、ETF、龙头个股实时报价（指数单批避免 sh000001 与 sz000001 键碰撞）
        List<StaticSpec> etfSpecs = curatedEtfSpecs();
        Map<String, MarketDataClient.EtfQuote> indexQuotes = fetchQuotesSafe(
                CORE_INDICES.stream().map(StaticSpec::tencentSymbol).toList());
        Map<String, MarketDataClient.EtfQuote> etfQuotes = fetchQuotesSafe(
                etfSpecs.stream().map(StaticSpec::tencentSymbol).toList());
        Map<String, MarketDataClient.EtfQuote> stockQuotes = fetchQuotesSafe(
                BELLWETHER_STOCKS.stream().map(StaticSpec::tencentSymbol).toList());

        List<QuoteListItem> indices = new ArrayList<>(CORE_INDICES.size());
        for (StaticSpec s : CORE_INDICES) {
            String bare = s.tencentSymbol().substring(2);
            indices.add(toListItem(s, indexQuotes.get(bare), 2));
        }

        List<QuoteListItem> etfs = new ArrayList<>(etfSpecs.size());
        for (StaticSpec s : etfSpecs) {
            etfs.add(toListItem(s, etfQuotes.get(s.code()), 3));
        }
        // 默认优先按市值规模降序、再按日成交额降序排序，让大市值高流动性旗舰 ETF 排在最前面
        etfs.sort(Comparator
                .comparing(QuoteListItem::marketCapYi, Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(QuoteListItem::amountYi, Comparator.nullsLast(Comparator.reverseOrder())));

        List<QuoteListItem> stocks = new ArrayList<>(BELLWETHER_STOCKS.size());
        for (StaticSpec s : BELLWETHER_STOCKS) {
            stocks.add(toListItem(s, stockQuotes.get(s.code()), 2));
        }

        List<QuoteListItem> globals = loadGlobalItems();

        MarketQuotesBoardView view = new MarketQuotesBoardView(
                now.format(DT_FMT), indices, etfs, stocks, globals);
        boardCache = new CachedBoard(view, now);
        return view;
    }

    // ==================================================================
    // 2. 全市场代码 / 名称 / 拼音检索（股票 + ETF + 指数 + 全球风向）
    // ==================================================================

    public List<QuoteSearchHit> search(String rawQuery, int limit) {
        String q = rawQuery == null ? "" : rawQuery.strip();
        int safeLimit = Math.max(1, Math.min(limit, 20));
        if (q.isEmpty()) {
            return List.of();
        }
        String lower = q.toLowerCase(Locale.ROOT);
        String upper = q.toUpperCase(Locale.ROOT);
        Map<String, QuoteSearchHit> dedup = new LinkedHashMap<>();

        // 1) 全球 12 项风向
        for (GlobalSpec g : MarketPulseRuleEngine.GLOBAL_BENCHMARKS) {
            if (g.symbol().toLowerCase(Locale.ROOT).contains(lower)
                    || g.name().toLowerCase(Locale.ROOT).contains(lower)
                    || g.regionTag().toLowerCase(Locale.ROOT).contains(lower)) {
                dedup.putIfAbsent("GLOBAL:" + g.symbol(),
                        new QuoteSearchHit(g.symbol(), g.name(), "GLOBAL", g.regionTag(), "GLOBAL"));
            }
        }

        // 2) 核心 A 股指数
        for (StaticSpec idx : CORE_INDICES) {
            if (idx.code().toLowerCase(Locale.ROOT).contains(lower)
                    || idx.name().toLowerCase(Locale.ROOT).contains(lower)
                    || idx.tencentSymbol().toLowerCase(Locale.ROOT).contains(lower)) {
                dedup.putIfAbsent("INDEX:" + idx.code(),
                        new QuoteSearchHit(idx.code(), idx.name(), "INDEX", idx.tag(), idx.market()));
            }
        }

        // 3) 全行业旗舰 ETF 精选矩阵（134 只高市值高流动性代表）
        for (MarketQuotesEtfCatalog.Entry e : MarketQuotesEtfCatalog.ALL) {
            if (e.code().contains(q)
                    || e.name().toLowerCase(Locale.ROOT).contains(lower)
                    || e.sector().toLowerCase(Locale.ROOT).contains(lower)) {
                dedup.putIfAbsent("ETF:" + e.code(),
                        new QuoteSearchHit(e.code(), e.name(), "ETF", e.sector(), e.market()));
            }
        }

        // 4) 指数池主流 ETF
        for (IndexFundPool.Fund f : indexFundPool.withEtf()) {
            if (f.etfCode() == null || f.etfCode().isBlank()) continue;
            String etfName = f.etfName() != null && !f.etfName().isBlank() ? f.etfName() : f.indexName();
            if (f.etfCode().contains(q)
                    || (etfName != null && etfName.toLowerCase(Locale.ROOT).contains(lower))
                    || (f.indexName() != null && f.indexName().toLowerCase(Locale.ROOT).contains(lower))) {
                String market = f.etfCode().startsWith("5") ? "SH" : "SZ";
                dedup.putIfAbsent("ETF:" + f.etfCode(),
                        new QuoteSearchHit(f.etfCode(), etfName, "ETF", "核心ETF", market));
            }
        }

        // 4) 本地数仓 md_instrument（5,000+ A 股与全量场内 ETF，零外呼）
        try {
            for (WarehouseRows.Instrument ins : warehouseRepository.searchInstruments(q, 14)) {
                if (ins == null || ins.rawCode() == null) continue;
                String type = ins.assetType() == null ? "STOCK" : ins.assetType().toUpperCase(Locale.ROOT);
                String code = "INDEX".equals(type) ? ins.rawCode().toUpperCase(Locale.ROOT) : ins.rawCode();
                String tag = ins.industry() != null && !ins.industry().isBlank()
                        ? ins.industry()
                        : ("ETF".equals(type) ? "场内ETF" : "INDEX".equals(type) ? "指数" : "A股个股");
                dedup.putIfAbsent(type + ":" + code,
                        new QuoteSearchHit(code, ins.name() == null ? code : ins.name(), type, tag,
                                ins.market() == null ? "" : ins.market()));
            }
        } catch (Exception e) {
            log.debug("本地数仓标的检索跳过 q={}: {}", q, e.getMessage());
        }

        // 5) 腾讯 smartbox 实时联想（支持代码、名称与拼音如 gzmt / ndsd，带冷却保护）
        if (dedup.size() < safeLimit) {
            for (TencentInstrumentSearchClient.Hint h : searchClient.search(q, safeLimit)) {
                String mkt = h.market() == null ? "" : h.market().toUpperCase(Locale.ROOT);
                String rawType = h.type() == null ? "" : h.type().toUpperCase(Locale.ROOT);
                String assetType;
                String code;
                String tag;
                if (rawType.startsWith("ZS") || ("SH".equals(mkt) && h.code().startsWith("000"))
                        || h.code().startsWith("399") || h.code().startsWith("899")) {
                    assetType = "INDEX";
                    code = mkt + h.code();
                    tag = "大盘指数";
                } else if (rawType.contains("ETF") || h.code().startsWith("5") || h.code().startsWith("1")) {
                    assetType = "ETF";
                    code = h.code();
                    tag = "场内ETF";
                } else {
                    assetType = "STOCK";
                    code = h.code();
                    tag = "A股个股";
                }
                dedup.putIfAbsent(assetType + ":" + code,
                        new QuoteSearchHit(code, h.name(), assetType, tag, mkt));
            }
        }

        // 6) 若用户直接键入合法 6 位数字代码但前面未命中，补一条直达项
        if (q.matches("\\d{6}") && dedup.values().stream().noneMatch(x -> x.code().equals(upper))) {
            boolean etfLike = q.startsWith("5") || q.startsWith("1");
            String mkt = InstrumentCode.guessMarket(q);
            dedup.putIfAbsent("DIRECT:" + q, new QuoteSearchHit(
                    q, (etfLike ? "ETF " : "股票 ") + q, etfLike ? "ETF" : "STOCK", "代码直达", mkt));
        }

        return dedup.values().stream().limit(safeLimit).toList();
    }

    // ==================================================================
    // 3. 通用全历史 K 线与位置趋势诊断（全球 / 指数 / ETF / 个股四合一）
    // ==================================================================

    public GlobalBenchmarkKlineView getKline(String rawCode, String range, boolean isAdmin) {
        if (rawCode == null || rawCode.isBlank()) {
            throw new IllegalArgumentException("请提供有效的证券代码或指标代码");
        }
        String trimmed = rawCode.strip();

        // 1) 全球 12 项风向：直接走全球跨市场全历史库
        if (GLOBAL_SYMBOL_SET.contains(trimmed)) {
            return globalBenchmarkKlineService.getKline(trimmed, range, isAdmin);
        }

        // 2) A 股核心指数 / 场内 ETF / A 股个股
        StaticSpec knownIndex = CORE_INDEX_BY_KEY.get(trimmed.toUpperCase(Locale.ROOT));
        InstrumentCode instrument;
        if (knownIndex != null) {
            instrument = InstrumentCode.index(knownIndex.code(), knownIndex.market());
        } else {
            instrument = instrumentResolver.resolve(trimmed);
        }

        String tencentSym = toTencentSymbol(instrument);
        if (tencentSym == null) {
            throw new IllegalArgumentException("暂不支持该代码格式：" + trimmed);
        }

        String displaySymbol = instrument.isIndex() ? instrument.rawCode() : instrument.rawCode();
        int priceScale = instrument.isEtf() ? 3 : 2;

        // 查本地元数据 + 实时报价
        Optional<WarehouseRows.Instrument> meta = findInstrumentSafe(instrument);
        MarketDataClient.EtfQuote liveQuote = fetchSingleQuoteCached(tencentSym);

        String displayName = resolveDisplayName(knownIndex, instrument, meta.orElse(null), liveQuote);
        String regionTag = resolveRegionTag(knownIndex, instrument, meta.orElse(null));

        // 读全历史日 K（10 分钟内存缓存 → 本地数仓 → 腾讯前复权翻页拉满 → ETF 预取表兜底）
        List<DailyBarRow> bars = loadFullHistoryBars(instrument, tencentSym, displaySymbol, meta.orElse(null));

        GlobalBenchmarkCard liveCard = null;
        if (liveQuote != null && liveQuote.price() != null && liveQuote.price().signum() > 0) {
            String qt = liveQuote.quoteTime() != null ? liveQuote.quoteTime().format(DT_FMT) : "";
            liveCard = new GlobalBenchmarkCard(
                    displaySymbol, displayName, regionTag,
                    liveQuote.price(), liveQuote.pctChange(), qt);
        }

        List<RelatedEtfLink> relatedLinks = buildRelatedLinks(instrument, displayName, meta.orElse(null));
        String dirNote = buildDirectionNote(instrument, liveQuote);
        PeValuationSummary peValuation = peValuationResolver == null
                ? null
                : peValuationResolver.resolveForInstrument(instrument, meta.orElse(null), liveQuote);

        return GlobalBenchmarkKlineRules.buildInstrumentView(
                displaySymbol,
                displayName,
                regionTag,
                range,
                priceScale,
                bars,
                liveCard,
                false,
                false,
                dirNote,
                relatedLinks,
                peValuation);
    }

    // ------------------------------------------------------------------
    // 内部取数与拼装工具
    // ------------------------------------------------------------------

    private List<DailyBarRow> loadFullHistoryBars(
            InstrumentCode instrument, String tencentSym, String displaySymbol,
            @Nullable WarehouseRows.Instrument meta) {
        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        CachedBars memHit = barsCache.get(tencentSym);
        if (memHit != null && Duration.between(memHit.at(), now).toMinutes() < KLINE_CACHE_MINUTES) {
            return memHit.bars();
        }

        LocalDate today = now.toLocalDate();
        List<DailyBarRow> localBars = loadLocalWarehouseBars(instrument, displaySymbol, today);
        // 避免把仅含 1 年短日线的本地库误判为「全历史」，导致 3 年 / 5 年价格分位缺失
        boolean coversSinceListing = meta != null && meta.listDate() != null && !localBars.isEmpty()
                && !localBars.get(0).tradeDate().isAfter(meta.listDate().plusDays(45));
        boolean localIsFreshAndFull = !localBars.isEmpty()
                && (localBars.size() >= 1250 || (coversSinceListing && localBars.size() >= 60))
                && !localBars.get(localBars.size() - 1).tradeDate().isBefore(today.minusDays(4))
                && hasUsableVolume(localBars);

        if (localIsFreshAndFull) {
            cacheBars(tencentSym, localBars, localBars.get(localBars.size() - 1).source(), now);
            return localBars;
        }

        // 本地缺长历史、缺成交量或滞后时，温和翻页拉取腾讯前复权全历史日 K（零东财外呼）
        List<DailyBarRow> tencentBars = fetchTencentFullHistory(tencentSym, displaySymbol, now);
        if (!tencentBars.isEmpty() && tencentBars.size() >= localBars.size()) {
            cacheBars(tencentSym, tencentBars, "tencent-qfq-kline", now);
            return tencentBars;
        }

        if (!localBars.isEmpty()) {
            cacheBars(tencentSym, localBars, localBars.get(localBars.size() - 1).source(), now);
            return localBars;
        }

        if (!tencentBars.isEmpty()) {
            cacheBars(tencentSym, tencentBars, "tencent-qfq-kline", now);
            return tencentBars;
        }

        // 兜底：若为 ETF 且腾讯处于冷却，尝试读本地 etf_price_history 预取表
        if (instrument.isEtf()) {
            List<DailyBarRow> etfHist = loadPrefetchedEtfBars(instrument.rawCode(), displaySymbol);
            if (!etfHist.isEmpty()) {
                return etfHist;
            }
        }
        return List.of();
    }

    private List<DailyBarRow> loadLocalWarehouseBars(
            InstrumentCode instrument, String displaySymbol, LocalDate today) {
        try {
            List<WarehouseRows.PriceBar> rows = warehouseRepository.pricesBetween(
                    instrument.key(), "QFQ", LocalDate.of(1990, 1, 1), today);
            if (rows == null || rows.isEmpty()) return List.of();
            List<DailyBarRow> out = new ArrayList<>(rows.size());
            BigDecimal prevClose = null;
            for (WarehouseRows.PriceBar r : rows) {
                if (r.openPrice() == null || r.highPrice() == null || r.lowPrice() == null || r.closePrice() == null) {
                    continue;
                }
                if (r.closePrice().signum() <= 0) continue;
                BigDecimal hi = r.highPrice().max(r.openPrice()).max(r.closePrice()).max(r.lowPrice());
                BigDecimal lo = r.lowPrice().min(r.openPrice()).min(r.closePrice()).min(r.highPrice());
                BigDecimal pct = r.pctChange();
                if (pct == null && prevClose != null && prevClose.signum() > 0) {
                    pct = r.closePrice().subtract(prevClose)
                            .multiply(BigDecimal.valueOf(100))
                            .divide(prevClose, 4, RoundingMode.HALF_UP);
                }
                out.add(new DailyBarRow(
                        displaySymbol, r.tradeDate(), r.openPrice(), hi, lo, r.closePrice(),
                        r.volume() != null && r.volume().signum() > 0 ? r.volume() : null,
                        pct, r.source() == null ? "warehouse-qfq" : r.source(), r.fetchedAt()));
                prevClose = r.closePrice();
            }
            return out;
        } catch (Exception e) {
            log.debug("读取本地 md_price_daily 失败 key={}: {}", instrument.key(), e.getMessage());
            return List.of();
        }
    }

    private List<DailyBarRow> loadPrefetchedEtfBars(String rawCode, String displaySymbol) {
        try {
            List<EtfPriceHistory> rows = etfPriceHistoryService.latestBatch(
                    List.of(rawCode), LocalDate.of(2005, 1, 1), EtfPriceHistoryService.QFQ);
            if (rows == null || rows.isEmpty()) return List.of();
            List<EtfPriceSeriesSelector.Point> pts = rows.stream()
                    .map(r -> new EtfPriceSeriesSelector.Point(r.getTradeDate(), r.getClose(), r.getSource(), r.getAdjustmentType()))
                    .toList();
            List<EtfPriceSeriesSelector.Point> chosen = EtfPriceSeriesSelector.selectPoints(pts, 6000);
            if (chosen.isEmpty()) return List.of();
            String src = chosen.get(0).source();
            Map<LocalDate, EtfPriceHistory> byDate = new TreeMap<>();
            for (EtfPriceHistory r : rows) {
                if (r.getSource() != null && src.equals(r.getSource().trim())) {
                    byDate.put(r.getTradeDate(), r);
                }
            }
            List<DailyBarRow> out = new ArrayList<>(byDate.size());
            BigDecimal prevClose = null;
            for (EtfPriceHistory r : byDate.values()) {
                if (r.getOpen() == null || r.getHigh() == null || r.getLow() == null || r.getClose() == null) continue;
                BigDecimal pct = (prevClose != null && prevClose.signum() > 0)
                        ? r.getClose().subtract(prevClose).multiply(BigDecimal.valueOf(100))
                                .divide(prevClose, 4, RoundingMode.HALF_UP)
                        : null;
                out.add(new DailyBarRow(
                        displaySymbol, r.getTradeDate(), r.getOpen(), r.getHigh(), r.getLow(), r.getClose(),
                        null, pct, src, r.getFetchedAt()));
                prevClose = r.getClose();
            }
            return out;
        } catch (Exception e) {
            log.debug("读取本地 etf_price_history 失败 code={}: {}", rawCode, e.getMessage());
            return List.of();
        }
    }

    private List<DailyBarRow> fetchTencentFullHistory(
            String tencentSym, String displaySymbol, LocalDateTime now) {
        if (screenerCache.inCooldown(AltQuoteSource.PROVIDER_TENCENT)) {
            return List.of();
        }
        TreeMap<LocalDate, MarketDataClient.KlineRow> byDate = new TreeMap<>();
        LocalDate end = null;
        for (int page = 0; page < TENCENT_MAX_PAGES; page++) {
            if (screenerCache.inCooldown(AltQuoteSource.PROVIDER_TENCENT)) break;
            if (page > 0) {
                try {
                    Thread.sleep(100L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            MarketDataClient.KlineRowsOutcome outcome =
                    altQuoteSource.fetchTencentKlineRowsBySymbol(tencentSym, end, AltQuoteSource.TENCENT_KLINE_MAX_ROWS);
            if (outcome == null || !outcome.ok()) {
                if (outcome != null && outcome.throttled()) {
                    screenerCache.enterCooldown(AltQuoteSource.PROVIDER_TENCENT);
                }
                break;
            }
            int before = byDate.size();
            LocalDate earliest = null;
            for (MarketDataClient.KlineRow row : outcome.rows()) {
                if (row == null || row.tradeDate() == null || row.closePrice() == null || row.closePrice().signum() <= 0) {
                    continue;
                }
                if (row.openPrice() == null || row.highPrice() == null || row.lowPrice() == null) continue;
                if (row.openPrice().signum() <= 0 || row.highPrice().signum() <= 0 || row.lowPrice().signum() <= 0) continue;
                byDate.put(row.tradeDate(), row);
                if (earliest == null || row.tradeDate().isBefore(earliest)) {
                    earliest = row.tradeDate();
                }
            }
            if (earliest == null || byDate.size() == before || outcome.rows().size() < 200) {
                break;
            }
            end = earliest.minusDays(1);
        }
        if (byDate.isEmpty()) return List.of();

        List<DailyBarRow> out = new ArrayList<>(byDate.size());
        BigDecimal prevClose = null;
        for (MarketDataClient.KlineRow r : byDate.values()) {
            BigDecimal hi = r.highPrice().max(r.openPrice()).max(r.closePrice()).max(r.lowPrice());
            BigDecimal lo = r.lowPrice().min(r.openPrice()).min(r.closePrice()).min(r.highPrice());
            BigDecimal pct = r.pctChange();
            if (pct == null && prevClose != null && prevClose.signum() > 0) {
                pct = r.closePrice().subtract(prevClose)
                        .multiply(BigDecimal.valueOf(100))
                        .divide(prevClose, 4, RoundingMode.HALF_UP);
            }
            out.add(new DailyBarRow(
                    displaySymbol, r.tradeDate(), r.openPrice(), hi, lo, r.closePrice(),
                    r.volume() != null && r.volume().signum() > 0 ? r.volume() : null,
                    pct, "tencent-qfq-kline", now));
            prevClose = r.closePrice();
        }
        return out;
    }

    private void cacheBars(String key, List<DailyBarRow> bars, String source, LocalDateTime now) {
        if (barsCache.size() >= KLINE_CACHE_MAX) {
            barsCache.clear();
        }
        barsCache.put(key, new CachedBars(List.copyOf(bars), source, now));
    }

    private static boolean hasUsableVolume(List<DailyBarRow> bars) {
        int recent = Math.min(bars.size(), 30);
        int withVol = 0;
        for (int i = bars.size() - recent; i < bars.size(); i++) {
            if (bars.get(i).volume() != null && bars.get(i).volume().signum() > 0) withVol++;
        }
        return withVol >= Math.max(3, recent / 3);
    }

    private MarketDataClient.EtfQuote fetchSingleQuoteCached(String tencentSym) {
        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        CachedQuote hit = quoteCache.get(tencentSym);
        if (hit != null && Duration.between(hit.at(), now).getSeconds() < QUOTE_CACHE_SECONDS) {
            return hit.quote();
        }
        if (screenerCache.inCooldown(AltQuoteSource.PROVIDER_TENCENT)) {
            return hit == null ? null : hit.quote();
        }
        try {
            Map<String, MarketDataClient.EtfQuote> map = altQuoteSource.fetchTencentQuotesBySymbols(List.of(tencentSym));
            String bare = tencentSym.substring(2);
            MarketDataClient.EtfQuote q = map.get(bare);
            if (q != null) {
                if (quoteCache.size() > 512) quoteCache.clear();
                quoteCache.put(tencentSym, new CachedQuote(q, now));
            }
            return q;
        } catch (MarketDataException.MarketDataRateLimitedException e) {
            screenerCache.enterCooldown(AltQuoteSource.PROVIDER_TENCENT);
            return hit == null ? null : hit.quote();
        } catch (Exception e) {
            log.debug("拉取单标的实时报价失败 sym={}: {}", tencentSym, e.getMessage());
            return hit == null ? null : hit.quote();
        }
    }

    private Map<String, MarketDataClient.EtfQuote> fetchQuotesSafe(List<String> symbols) {
        if (symbols.isEmpty() || screenerCache.inCooldown(AltQuoteSource.PROVIDER_TENCENT)) {
            return Map.of();
        }
        try {
            return altQuoteSource.fetchTencentQuotesBySymbols(symbols);
        } catch (MarketDataException.MarketDataRateLimitedException e) {
            screenerCache.enterCooldown(AltQuoteSource.PROVIDER_TENCENT);
            return Map.of();
        } catch (Exception e) {
            log.warn("批量拉取行情板报价失败: {}", e.getMessage());
            return Map.of();
        }
    }

    private List<StaticSpec> curatedEtfSpecs() {
        List<StaticSpec> list = new ArrayList<>(MarketQuotesEtfCatalog.ALL.size());
        for (MarketQuotesEtfCatalog.Entry e : MarketQuotesEtfCatalog.ALL) {
            list.add(new StaticSpec(e.code(), e.tencentSymbol(), e.name(), "ETF", e.sector(), e.market()));
        }
        return list;
    }

    private List<QuoteListItem> loadGlobalItems() {
        Map<String, GlobalBenchmarkCard> bySym = new LinkedHashMap<>();
        if (marketPulseService != null) {
            marketPulseService.peekCachedSnapshot()
                    .map(snap -> snap.overview() == null ? null : snap.overview().globalBenchmarks())
                    .ifPresent(list -> {
                        if (list != null) {
                            for (GlobalBenchmarkCard c : list) bySym.put(c.symbol(), c);
                        }
                    });
        }
        if (bySym.isEmpty()) {
            try {
                bySym.putAll(marketPulseClient.fetchGlobalBenchmarks());
            } catch (Exception e) {
                log.debug("拉取全球跨市场实时报价失败: {}", e.getMessage());
            }
        }
        List<QuoteListItem> out = new ArrayList<>(MarketPulseRuleEngine.GLOBAL_BENCHMARKS.size());
        for (GlobalSpec g : MarketPulseRuleEngine.GLOBAL_BENCHMARKS) {
            GlobalBenchmarkCard c = bySym.get(g.symbol());
            int scale = GlobalBenchmarkKlineRules.priceScaleOf(g.symbol());
            out.add(new QuoteListItem(
                    g.symbol(), g.name(), "GLOBAL", g.regionTag(), "GLOBAL",
                    c == null ? null : c.price(),
                    c == null ? null : c.pctChange(),
                    null, null, null,
                    c == null ? "" : c.quoteTime(),
                    scale));
        }
        return out;
    }

    private QuoteListItem toListItem(StaticSpec s, MarketDataClient.EtfQuote q, int scale) {
        BigDecimal amtYi = (q != null && q.amount() != null && q.amount().signum() > 0)
                ? q.amount().divide(YI, 2, RoundingMode.HALF_UP)
                : null;
        BigDecimal capYi = (q != null && q.marketCap() != null && q.marketCap().signum() > 0)
                ? q.marketCap().divide(YI, 1, RoundingMode.HALF_UP)
                : null;
        String qt = (q != null && q.quoteTime() != null) ? q.quoteTime().format(DT_FMT) : "";
        String name = (q != null && q.name() != null && !q.name().isBlank()) ? q.name() : s.name();
        return new QuoteListItem(
                s.code(), name, s.assetType(), s.tag(), s.market(),
                q == null ? null : q.price(),
                q == null ? null : q.pctChange(),
                amtYi,
                capYi,
                q == null ? null : q.premiumRatePct(),
                qt,
                scale);
    }

    private Optional<WarehouseRows.Instrument> findInstrumentSafe(InstrumentCode instrument) {
        try {
            return warehouseRepository.findInstrument(instrument.key());
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    static String toTencentSymbol(InstrumentCode instrument) {
        if (instrument == null || instrument.rawCode() == null) return null;
        String raw = instrument.rawCode().toUpperCase(Locale.ROOT);
        if (raw.startsWith("SH") || raw.startsWith("SZ") || raw.startsWith("BJ")) {
            String digits = raw.substring(2);
            if (digits.matches("\\d{6}")) {
                return raw.substring(0, 2).toLowerCase(Locale.ROOT) + digits;
            }
            return null;
        }
        if (!raw.matches("\\d{6}")) return null;
        String mkt = instrument.market();
        if (mkt == null || mkt.isBlank()) {
            mkt = InstrumentCode.guessMarket(raw);
        }
        if ("SH".equalsIgnoreCase(mkt) || "SZ".equalsIgnoreCase(mkt) || "BJ".equalsIgnoreCase(mkt)) {
            return mkt.toLowerCase(Locale.ROOT) + raw;
        }
        return null;
    }

    private String resolveDisplayName(
            StaticSpec knownIndex,
            InstrumentCode instrument,
            WarehouseRows.Instrument meta,
            MarketDataClient.EtfQuote liveQuote) {
        if (knownIndex != null) return knownIndex.name();
        if (liveQuote != null && liveQuote.name() != null && !liveQuote.name().isBlank()) {
            return liveQuote.name();
        }
        if (meta != null && meta.name() != null && !meta.name().isBlank()) {
            return meta.name();
        }
        if (instrument.isEtf()) {
            MarketQuotesEtfCatalog.Entry catEntry = MarketQuotesEtfCatalog.byCode(instrument.rawCode());
            if (catEntry != null) return catEntry.name();
            IndexFundPool.Fund f = indexFundPool.byEtfCode(instrument.rawCode());
            if (f != null && f.etfName() != null && !f.etfName().isBlank()) return f.etfName();
        }
        return instrument.rawCode();
    }

    private String resolveRegionTag(
            StaticSpec knownIndex, InstrumentCode instrument, WarehouseRows.Instrument meta) {
        if (knownIndex != null) return knownIndex.tag();
        if (instrument.isIndex()) return "A股指数";
        if (instrument.isEtf()) {
            MarketQuotesEtfCatalog.Entry catEntry = MarketQuotesEtfCatalog.byCode(instrument.rawCode());
            if (catEntry != null) return "ETF · " + catEntry.sector();
            IndexFundPool.Fund f = indexFundPool.byEtfCode(instrument.rawCode());
            if (f != null && f.category() != null && !f.category().isBlank()) {
                return "ETF · " + f.category();
            }
            return "场内ETF";
        }
        if (meta != null && meta.industry() != null && !meta.industry().isBlank()) {
            return "A股 · " + meta.industry();
        }
        return "A股个股";
    }

    private List<RelatedEtfLink> buildRelatedLinks(
            InstrumentCode instrument, String displayName, WarehouseRows.Instrument meta) {
        List<RelatedEtfLink> links = new ArrayList<>();
        String lookupCode = instrument.rawCode();
        links.add(new RelatedEtfLink(
                lookupCode,
                displayName,
                instrument.isStock()
                        ? "直达「代码查询」查看六维评分、财报与估值分位"
                        : instrument.isEtf()
                            ? "直达「代码查询」查看估值分位、实时溢价与持仓穿透"
                            : "直达「代码查询」查看指数历史估值分位与成分股"));

        if (instrument.isIndex()) {
            IndexFundPool.Fund f = indexFundPool.byIndexCode(instrument.rawCode());
            if (f != null && f.hasEtf()) {
                links.add(new RelatedEtfLink(
                        f.etfCode(),
                        f.etfName() != null ? f.etfName() : f.indexName() + "ETF",
                        "跟踪该指数的代表场内 ETF"));
            }
        } else if (instrument.isEtf() && meta != null && meta.trackingIndexCode() != null) {
            IndexFundPool.Fund f = indexFundPool.byIndexCode(meta.trackingIndexCode());
            if (f != null && f.indexName() != null) {
                links.add(new RelatedEtfLink(
                        meta.trackingIndexCode(),
                        f.indexName(),
                        "该 ETF 跟踪的目标指数估值锚"));
            }
        }
        return links;
    }

    private static String buildDirectionNote(InstrumentCode instrument, MarketDataClient.EtfQuote q) {
        StringBuilder sb = new StringBuilder();
        if (instrument.isEtf()) {
            sb.append("前复权日 K 已消除分红拆分影响，更真实反映长期持仓回报。");
            if (q != null && q.premiumRatePct() != null) {
                sb.append(" 当前场内估算溢价率：")
                        .append(q.premiumRatePct().signum() > 0 ? "+" : "")
                        .append(q.premiumRatePct().setScale(2, RoundingMode.HALF_UP))
                        .append("%。");
            }
        } else if (instrument.isStock()) {
            sb.append("个股前复权 K 线可直观辨别多年大周期位置与均线结构，建议配合「代码查询」核对财报质量与 PE/PB 分位。");
            if (q != null && q.peTtm() != null && q.peTtm().signum() > 0) {
                sb.append(" 实时 PE(TTM) ").append(q.peTtm().setScale(1, RoundingMode.HALF_UP));
                if (q.pb() != null && q.pb().signum() > 0) {
                    sb.append(" · PB ").append(q.pb().setScale(2, RoundingMode.HALF_UP));
                }
                sb.append("。");
            }
        } else {
            sb.append("大盘宽基指数日/周/月 K 线适合判断市场所处大周期水位与风格强弱，建议与成交额及资金流账本交叉验证。");
        }
        return sb.toString();
    }
}

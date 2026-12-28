package com.ai.daily.backtest;

import com.ai.daily.backtest.StrategyBacktestDTO.EtfOption;
import com.ai.daily.entity.EtfPriceHistory;
import com.ai.daily.entity.MarketValuationHistory;
import com.ai.daily.screener.ChinaTradingCalendar;
import com.ai.daily.screener.EtfPriceSeriesSelector;
import com.ai.daily.screener.GlobalBenchmarkKlineRepository;
import com.ai.daily.screener.IndexFundPool;
import com.ai.daily.screener.MarketQuotesKlineRepository;
import com.ai.daily.screener.v2.EtfLiveKlineService;
import com.ai.daily.service.EtfPriceHistoryService;
import com.ai.daily.service.MarketValuationHistoryService;
import com.ai.daily.warehouse.InstrumentCode;
import com.ai.daily.warehouse.WarehouseRepository;
import com.ai.daily.warehouse.WarehouseRows;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * 为 ETF 策略回测准备**同源前复权日线（含指标预热期）**与**跟踪指数同源历史估值**。
 *
 * <p>优先零外呼复用本地 {@code md_price_daily} 与 {@code etf_price_history}；
 * 当某只 ETF 本地历史尚未覆盖请求的回测起点（或本地无数据）时，按需通过既有
 * {@link EtfLiveKlineService}（腾讯前复权日线，不触碰东财封禁面）补齐一次十年长历史并落库。
 */
@Slf4j
@Service
public class BacktestDataService {

    private static final Pattern ETF_CODE_PATTERN = Pattern.compile("^\\d{6}$");
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    /** 往前多取 420 个自然日（约 280 个交易日）作为 MA250 / 年价格分位等长窗口指标的预热期。 */
    private static final int WARMUP_CALENDAR_DAYS = 420;

    /** 估值滚动分位往前多读 5 年同源历史。 */
    private static final int VALUATION_WARMUP_YEARS = 5;

    private final WarehouseRepository warehouseRepository;
    private final EtfPriceHistoryService etfPriceHistoryService;
    private final EtfLiveKlineService etfLiveKlineService;
    private final MarketValuationHistoryService valuationHistoryService;
    private final IndexFundPool indexFundPool;
    @Nullable
    private final MarketQuotesKlineRepository marketQuotesKlineRepository;
    /** 记录已做过长历史回补的 ETF（避免对次新 ETF 反复触发翻页抓取），按上限 512 防止无界膨胀。 */
    private final Map<String, LocalDate> longBackfillChecked = new ConcurrentHashMap<>();

    @Autowired
    public BacktestDataService(
            WarehouseRepository warehouseRepository,
            EtfPriceHistoryService etfPriceHistoryService,
            EtfLiveKlineService etfLiveKlineService,
            MarketValuationHistoryService valuationHistoryService,
            IndexFundPool indexFundPool,
            @Nullable MarketQuotesKlineRepository marketQuotesKlineRepository) {
        this.warehouseRepository = warehouseRepository;
        this.etfPriceHistoryService = etfPriceHistoryService;
        this.etfLiveKlineService = etfLiveKlineService;
        this.valuationHistoryService = valuationHistoryService;
        this.indexFundPool = indexFundPool;
        this.marketQuotesKlineRepository = marketQuotesKlineRepository;
    }

    public BacktestDataService(
            WarehouseRepository warehouseRepository,
            EtfPriceHistoryService etfPriceHistoryService,
            EtfLiveKlineService etfLiveKlineService,
            MarketValuationHistoryService valuationHistoryService,
            IndexFundPool indexFundPool) {
        this(warehouseRepository, etfPriceHistoryService, etfLiveKlineService,
                valuationHistoryService, indexFundPool, null);
    }

    public record PreparedMarketData(
            Map<String, Object> marketData,
            List<String> notes
    ) {}

    public List<EtfOption> recommendedEtfs() {
        List<EtfOption> list = new ArrayList<>();
        for (IndexFundPool.Fund fund : indexFundPool.withEtf()) {
            list.add(new EtfOption(
                    fund.etfCode(),
                    fund.etfName() != null && !fund.etfName().isBlank() ? fund.etfName() : fund.indexName(),
                    fund.category(),
                    fund.indexCode(),
                    fund.indexName(),
                    fund.hasValuation()
            ));
        }
        return list;
    }

    public PreparedMarketData prepare(List<String> symbols, String benchmarkCode,
                                      LocalDate startDate, LocalDate endDate) {
        LocalDate today = LocalDate.now(SHANGHAI);
        LocalDate effectiveEnd = endDate.isAfter(today) ? today : endDate;
        LocalDate warmupFrom = startDate.minusDays(WARMUP_CALENDAR_DAYS);

        Set<String> allCodes = new LinkedHashSet<>();
        for (String s : symbols) {
            allCodes.add(validateEtfCode(s));
        }
        if (benchmarkCode != null && !benchmarkCode.isBlank()) {
            allCodes.add(validateEtfCode(benchmarkCode));
        }

        Map<String, Object> marketData = new LinkedHashMap<>();
        List<String> notes = new ArrayList<>();

        for (String code : allCodes) {
            InstrumentCode etf = InstrumentCode.etf(code, InstrumentCode.guessMarket(code));
            IndexFundPool.Fund poolFund = indexFundPool.byEtfCode(code);
            Optional<WarehouseRows.Instrument> dbInst = safeFindInstrument(code);

            String displayName = resolveName(code, poolFund, dbInst);
            List<WarehouseRows.PriceBar> bars = loadBestLocalBars(etf, warmupFrom, effectiveEnd);

            LocalDate listDate = dbInst.map(WarehouseRows.Instrument::listDate).orElse(null);
            boolean coveredSinceListing = listDate != null && !bars.isEmpty()
                    && !bars.get(0).tradeDate().isAfter(listDate.plusDays(15));
            LocalDate lastChecked = longBackfillChecked.get(code);
            boolean checkedRecently = lastChecked != null && !lastChecked.isBefore(today.minusDays(7));
            boolean needsLongBackfill = bars.isEmpty()
                    || (!coveredSinceListing && !checkedRecently && bars.get(0).tradeDate().isAfter(startDate.plusDays(20)));

            LocalDateTime nowTs = LocalDateTime.now(SHANGHAI);
            LocalDate expectedClosed = (ChinaTradingCalendar.isTradingDay(today)
                    && !nowTs.toLocalTime().isBefore(LocalTime.of(15, 10)))
                    ? today
                    : ChinaTradingCalendar.previousTradingDay(today);
            LocalDate expectedTail = effectiveEnd.isBefore(expectedClosed) ? effectiveEnd : expectedClosed;
            boolean needsTailRefresh = !bars.isEmpty()
                    && (bars.get(bars.size() - 1).tradeDate().isBefore(expectedTail)
                    && (ChronoUnit.DAYS.between(bars.get(bars.size() - 1).tradeDate(), effectiveEnd) > 5
                    || (effectiveEnd.equals(today) && ChinaTradingCalendar.isTradingDay(today)
                    && !nowTs.toLocalTime().isBefore(LocalTime.of(15, 10)))));

            if (needsLongBackfill || needsTailRefresh) {
                if (needsLongBackfill) {
                    if (longBackfillChecked.size() >= 512) longBackfillChecked.clear();
                    longBackfillChecked.put(code, today);
                }
                List<WarehouseRows.PriceBar> fetched = etfLiveKlineService.fetchAndStore(
                        etf, displayName, needsLongBackfill);
                if (!fetched.isEmpty()) {
                    bars = loadBestLocalBars(etf, warmupFrom, effectiveEnd);
                    if (bars.isEmpty()) {
                        bars = fetched.stream()
                                .filter(b -> !b.tradeDate().isBefore(warmupFrom) && !b.tradeDate().isAfter(effectiveEnd))
                                .toList();
                    }
                }
            }

            if (bars.isEmpty()) {
                throw new IllegalArgumentException(
                        "ETF " + code + "（" + displayName + "）本地无历史日线且按需同步未取到数据，请核对代码是否为沪深场内 ETF");
            }

            LocalDate firstBarDate = bars.get(0).tradeDate();
            if (firstBarDate.isAfter(startDate.plusDays(10))) {
                notes.add(code + "（" + displayName + "）最早可用前复权日线始于 " + firstBarDate
                        + "（晚于设定起点 " + startDate + "），上市前时段按未上市处理");
            }

            List<Map<String, Object>> barMaps = new ArrayList<>(bars.size());
            for (WarehouseRows.PriceBar b : bars) {
                Map<String, Object> m = new LinkedHashMap<>(7);
                m.put("date", b.tradeDate().toString());
                m.put("open", b.openPrice() != null ? b.openPrice() : b.closePrice());
                m.put("high", b.highPrice() != null ? b.highPrice() : b.closePrice());
                m.put("low", b.lowPrice() != null ? b.lowPrice() : b.closePrice());
                m.put("close", b.closePrice());
                m.put("volume", b.volume());
                m.put("amount", b.amount());
                barMaps.add(m);
            }

            List<Map<String, Object>> valuationMaps = loadValuations(
                    code, displayName, poolFund, dbInst, warmupFrom.minusYears(VALUATION_WARMUP_YEARS), effectiveEnd, notes);

            Map<String, Object> feed = new LinkedHashMap<>();
            feed.put("code", code);
            feed.put("name", displayName);
            feed.put("bars", barMaps);
            feed.put("valuations", valuationMaps);
            marketData.put(code, feed);
        }

        return new PreparedMarketData(marketData, notes);
    }

    public static String validateEtfCode(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("ETF 代码不能为空");
        }
        String clean = raw.trim().toUpperCase();
        if (clean.startsWith("ETF:")) {
            clean = clean.substring(4).trim();
        } else if (clean.startsWith("SH") || clean.startsWith("SZ")) {
            clean = clean.substring(2).trim();
        }
        if (!ETF_CODE_PATTERN.matcher(clean).matches()) {
            throw new IllegalArgumentException("暂仅支持 6 位沪深场内 ETF 代码，输入值非法：" + raw);
        }
        char first = clean.charAt(0);
        // 沪市 ETF 常见 51xxxx / 56xxxx / 58xxxx，深市 ETF 常见 159xxx（兼顾 LOF/分级转化场内基金 50/16）
        if (first != '5' && !clean.startsWith("15") && !clean.startsWith("16")) {
            throw new IllegalArgumentException("代码 " + clean + " 不是沪深场内 ETF（沪市以 51/56/58 开头，深市以 159 开头）");
        }
        return clean;
    }

    private Optional<WarehouseRows.Instrument> safeFindInstrument(String code) {
        try {
            return warehouseRepository.findInstrumentByRaw("ETF", code);
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    private static String resolveName(String code, IndexFundPool.Fund poolFund,
                                      Optional<WarehouseRows.Instrument> dbInst) {
        if (poolFund != null && poolFund.etfName() != null && !poolFund.etfName().isBlank()) {
            return poolFund.etfName();
        }
        if (dbInst.isPresent() && dbInst.get().name() != null && !dbInst.get().name().isBlank()) {
            return dbInst.get().name();
        }
        return "ETF " + code;
    }

    private List<WarehouseRows.PriceBar> loadBestLocalBars(InstrumentCode etf,
                                                           LocalDate from, LocalDate to) {
        List<WarehouseRows.PriceBar> warehouseBars = List.of();
        try {
            List<WarehouseRows.PriceBar> raw = warehouseRepository.pricesBetween(
                    etf.key(), EtfPriceSeriesSelector.QFQ, from, to);
            warehouseBars = sameSourceWarehouseBars(raw);
        } catch (RuntimeException e) {
            log.debug("读取 md_price_daily 跳过 {}: {}", etf.key(), e.getMessage());
        }

        List<WarehouseRows.PriceBar> historyBars = List.of();
        try {
            List<EtfPriceHistory> rows = etfPriceHistoryService.latestBatch(
                    List.of(etf.rawCode()), from, EtfPriceHistoryService.QFQ);
            rows = rows.stream().filter(r -> r.getTradeDate() != null && !r.getTradeDate().isAfter(to)).toList();
            historyBars = sameSourceHistoryBars(etf, rows);
        } catch (RuntimeException e) {
            log.debug("读取 etf_price_history 跳过 {}: {}", etf.rawCode(), e.getMessage());
        }

        List<WarehouseRows.PriceBar> best = warehouseBars;
        if (EtfPriceSeriesSelector.preferCandidate(
                historyBars.isEmpty() ? null : historyBars.get(historyBars.size() - 1).tradeDate(),
                historyBars.size(),
                best.isEmpty() ? null : best.get(best.size() - 1).tradeDate(),
                best.size())) {
            best = historyBars;
        }

        // 第三路：复用 15:15 已落库的 market_quotes_kline_daily（全历史前复权日 K），避免 15:25/15:48 模拟盘滞后 T-1
        List<WarehouseRows.PriceBar> quotesBars = loadMarketQuotesBars(etf, from, to);
        if (EtfPriceSeriesSelector.preferCandidate(
                quotesBars.isEmpty() ? null : quotesBars.get(quotesBars.size() - 1).tradeDate(),
                quotesBars.size(),
                best.isEmpty() ? null : best.get(best.size() - 1).tradeDate(),
                best.size())) {
            best = quotesBars;
        }
        return best;
    }

    private List<WarehouseRows.PriceBar> loadMarketQuotesBars(InstrumentCode etf, LocalDate from, LocalDate to) {
        if (marketQuotesKlineRepository == null || etf == null || etf.market() == null || etf.market().isBlank()) {
            return List.of();
        }
        String sym = etf.market().toLowerCase(Locale.ROOT) + etf.rawCode();
        try {
            List<GlobalBenchmarkKlineRepository.DailyBarRow> rows =
                    marketQuotesKlineRepository.findFromAsc(sym, from, sym);
            if (rows == null || rows.isEmpty()) return List.of();
            List<WarehouseRows.PriceBar> out = new ArrayList<>(rows.size());
            for (GlobalBenchmarkKlineRepository.DailyBarRow r : rows) {
                if (r == null || r.tradeDate() == null || r.tradeDate().isAfter(to)
                        || r.closePrice() == null || r.closePrice().signum() <= 0) {
                    continue;
                }
                out.add(new WarehouseRows.PriceBar(
                        etf.key(), r.tradeDate(), EtfPriceSeriesSelector.QFQ,
                        r.openPrice(), r.highPrice(), r.lowPrice(), r.closePrice(),
                        r.volume(), null, null, r.pctChange(), r.source(), r.fetchedAt()));
            }
            return out;
        } catch (RuntimeException e) {
            log.debug("读取 market_quotes_kline_daily 跳过 {}: {}", sym, e.getMessage());
            return List.of();
        }
    }

    private static List<WarehouseRows.PriceBar> sameSourceWarehouseBars(List<WarehouseRows.PriceBar> rows) {
        if (rows == null || rows.isEmpty()) return List.of();
        if (rows.stream().map(WarehouseRows.PriceBar::source).distinct().count() <= 1) return rows;
        List<EtfPriceSeriesSelector.Point> pts = rows.stream()
                .map(r -> new EtfPriceSeriesSelector.Point(r.tradeDate(), r.closePrice(), r.source(), r.adjType()))
                .toList();
        List<EtfPriceSeriesSelector.Point> chosen = EtfPriceSeriesSelector.selectPoints(pts, 4000);
        if (chosen.isEmpty()) return List.of();
        String chosenSource = chosen.get(0).source();
        return rows.stream()
                .filter(r -> r.source() != null && chosenSource.equals(r.source().trim()))
                .toList();
    }

    private static List<WarehouseRows.PriceBar> sameSourceHistoryBars(InstrumentCode etf,
                                                                      List<EtfPriceHistory> rows) {
        if (rows == null || rows.isEmpty()) return List.of();
        List<EtfPriceSeriesSelector.Point> pts = rows.stream()
                .map(r -> new EtfPriceSeriesSelector.Point(
                        r.getTradeDate(), r.getClose(), r.getSource(), r.getAdjustmentType()))
                .toList();
        List<EtfPriceSeriesSelector.Point> chosen = EtfPriceSeriesSelector.selectPoints(pts, 4000);
        if (chosen.isEmpty()) return List.of();
        String source = chosen.get(0).source();
        Map<LocalDate, EtfPriceHistory> byDate = new LinkedHashMap<>();
        for (EtfPriceHistory r : rows) {
            if (r.getSource() != null && source.equals(r.getSource().trim())) {
                byDate.put(r.getTradeDate(), r);
            }
        }
        List<WarehouseRows.PriceBar> out = new ArrayList<>(chosen.size());
        for (EtfPriceSeriesSelector.Point pt : chosen) {
            EtfPriceHistory r = byDate.get(pt.date());
            if (r == null) continue;
            out.add(new WarehouseRows.PriceBar(
                    etf.key(), r.getTradeDate(), EtfPriceHistoryService.QFQ,
                    r.getOpen(), r.getHigh(), r.getLow(), r.getClose(),
                    null, null, null, null, r.getSource(), r.getFetchedAt()
            ));
        }
        return out;
    }

    private List<Map<String, Object>> loadValuations(String code,
                                                     String displayName,
                                                     IndexFundPool.Fund poolFund,
                                                     Optional<WarehouseRows.Instrument> dbInst,
                                                     LocalDate from,
                                                     LocalDate to,
                                                     List<String> notes) {
        IndexFundPool.Fund fund = poolFund;
        if (fund == null && dbInst.isPresent() && dbInst.get().trackingIndexCode() != null) {
            fund = indexFundPool.byIndexCode(dbInst.get().trackingIndexCode());
        }
        if (fund == null || !fund.hasValuation() || fund.percentileMethod() == null) {
            return List.of();
        }
        try {
            List<MarketValuationHistory> valRows = valuationHistoryService.historyBetween(
                    fund.indexCode(), fund.percentileMethod(), from, to);
            if (valRows.isEmpty()) {
                notes.add(code + "（" + displayName + "）关联指数 " + fund.indexName() + " 本地暂无历史 PE 序列");
                return List.of();
            }
            List<Map<String, Object>> out = new ArrayList<>(valRows.size());
            for (MarketValuationHistory r : valRows) {
                Map<String, Object> m = new LinkedHashMap<>(5);
                m.put("date", r.getTradeDate().toString());
                m.put("pe", r.getPeTtm());
                m.put("pb", r.getPb());
                m.put("dividendYield", r.getDividendYield());
                m.put("pePercentile", r.getPePercentile());
                out.add(m);
            }
            return out;
        } catch (RuntimeException e) {
            log.debug("读取指数估值历史跳过 {}: {}", fund.indexCode(), e.getMessage());
            return List.of();
        }
    }
}

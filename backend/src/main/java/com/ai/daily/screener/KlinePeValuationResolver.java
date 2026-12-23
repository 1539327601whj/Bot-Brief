package com.ai.daily.screener;

import com.ai.daily.entity.MarketValuationHistory;
import com.ai.daily.screener.GlobalBenchmarkKlineDTO.PeValuationSummary;
import com.ai.daily.service.MarketValuationHistoryService;
import com.ai.daily.warehouse.InstrumentCode;
import com.ai.daily.warehouse.WarehouseRepository;
import com.ai.daily.warehouse.WarehouseRows;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 全站通用 K 线终端的同口径 PE(TTM) 多周期（1/3/5/10 年）估值解析服务。
 *
 * <ul>
 *   <li><b>严守同源纪律</b>：中证系指数/ETF 只读中证口径、蛋卷系只读蛋卷口径、A 股个股只读本地东财估值分析，绝不跨源拼接；</li>
 *   <li><b>严守零东财外呼</b>：个股 100% 仅读本地 {@code md_valuation_daily}（缺失时可展示腾讯实时 PE 快照并提示去代码查询同步）；</li>
 *   <li><b>10 年完整优先</b>：指数/ETF 优先读本地 {@code market_valuation_history}，仅当本地跨度不足 10 年或滞后时，温和向同一官方源（中证/蛋卷）拉取长历史并做 30 分钟进程内缓存；</li>
 *   <li><b>绝对隔离容错</b>：任何估值读库或外呼异常均温和降级，绝不影响 K 线主链返回。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KlinePeValuationResolver {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final long LIVE_CACHE_OK_MINUTES = 30;
    private static final long LIVE_CACHE_FAIL_MINUTES = 3;
    private static final int LIVE_CACHE_MAX = 128;
    private static final int FULL_10Y_BUFFER_DAYS = 45;

    private static final Map<String, String> GLOBAL_TO_POOL_INDEX = Map.of(
            "usINX", "SP500",
            "hkHSTECH", "HKHSTECH"
    );

    private final IndexFundPool indexFundPool;
    private final MarketValuationHistoryService valuationHistoryService;
    private final WarehouseRepository warehouseRepository;
    private final OffPoolIndexClient offPoolIndexClient;
    private final ScreenerCache screenerCache;

    private record CachedLiveSeries(
            List<RollingPercentile.Point> points,
            String source,
            String sourceLabel,
            String frequency,
            LocalDateTime at,
            boolean ok
    ) {}

    private final Map<String, CachedLiveSeries> liveSeriesCache = new ConcurrentHashMap<>();

    /**
     * 解析 A 股个股 / 场内 ETF / A 股指数的 PE(TTM) 多周期估值与分位。
     */
    public PeValuationSummary resolveForInstrument(
            InstrumentCode instrument,
            @Nullable WarehouseRows.Instrument meta,
            @Nullable MarketDataClient.EtfQuote liveQuote) {
        if (instrument == null) {
            return GlobalBenchmarkKlineRules.peUnavailable("未识别的标的代码，暂无 PE 估值信息。");
        }
        LocalDate today = LocalDate.now(SHANGHAI);
        try {
            if (instrument.isStock()) {
                return resolveStock(instrument, liveQuote, today);
            }
            if (instrument.isEtf()) {
                return resolveEtf(instrument, meta, liveQuote, today);
            }
            if (instrument.isIndex()) {
                return resolveIndex(instrument, today);
            }
            return GlobalBenchmarkKlineRules.peUnavailable("当前标的类别暂无市盈率 PE 口径。");
        } catch (Exception e) {
            log.warn("解析 K 线 PE 估值降级 key={}: {}", instrument.key(), e.getMessage());
            return GlobalBenchmarkKlineRules.peUnavailable("当前标的 PE 估值暂未就绪，下方已保留多周期价格分位参考。");
        }
    }

    /**
     * 解析全球 12 项跨市场指标的 PE(TTM) 多周期估值（仅精确匹配同指数口径，绝不张冠李戴）。
     */
    public PeValuationSummary resolveForGlobalSymbol(String symbol) {
        if (symbol == null || symbol.isBlank()) {
            return GlobalBenchmarkKlineRules.peUnavailable("当前全球指标暂无 PE 口径。");
        }
        String poolIndexCode = GLOBAL_TO_POOL_INDEX.get(symbol.trim());
        if (poolIndexCode != null) {
            IndexFundPool.Fund fund = indexFundPool.byIndexCode(poolIndexCode);
            if (fund != null && fund.hasValuation()) {
                try {
                    return resolvePoolFund(fund, LocalDate.now(SHANGHAI));
                } catch (Exception e) {
                    log.warn("解析全球指标 PE 估值降级 symbol={}: {}", symbol, e.getMessage());
                }
            }
        }
        if ("hf_GC".equals(symbol) || "hf_OIL".equals(symbol) || "DINIW".equals(symbol)
                || "fx_susdcnh".equals(symbol) || "hf_CHA50CFD".equals(symbol)) {
            return GlobalBenchmarkKlineRules.peUnavailable(
                    "商品、外汇与期指类品种无市盈率 PE 口径，下方已保留多周期历史价格分位参考。");
        }
        return GlobalBenchmarkKlineRules.peUnavailable(
                "该海外指标暂未接入同口径 10 年历史 PE 数据源，下方已保留多周期历史价格分位参考。");
    }

    // ------------------------------------------------------------------
    // 个股（100% 本地数仓，零东财外呼）
    // ------------------------------------------------------------------

    private PeValuationSummary resolveStock(
            InstrumentCode instrument,
            @Nullable MarketDataClient.EtfQuote liveQuote,
            LocalDate today) {
        List<WarehouseRows.ValuationPoint> rows = List.of();
        try {
            rows = warehouseRepository.valuationSeries(
                    instrument.key(), CodeLookupService.SOURCE_VALUEANALYSIS, today.minusYears(11));
        } catch (Exception e) {
            log.debug("读取本地个股估值历史跳过 key={}: {}", instrument.key(), e.getMessage());
        }

        List<RollingPercentile.Point> points = new ArrayList<>(rows.size());
        for (WarehouseRows.ValuationPoint r : rows) {
            if (r != null && r.tradeDate() != null && r.peTtm() != null && r.peTtm().signum() > 0) {
                points.add(new RollingPercentile.Point(r.tradeDate(), r.peTtm()));
            }
        }
        if (points.size() >= 2) {
            return GlobalBenchmarkKlineRules.buildPeValuation(
                    points,
                    null,
                    null,
                    CodeLookupService.SOURCE_VALUEANALYSIS,
                    "东财估值分析（本地数仓）",
                    detectFrequency(points),
                    null);
        }

        if (liveQuote != null && liveQuote.peTtm() != null && liveQuote.peTtm().signum() > 0) {
            String asOf = liveQuote.quoteTime() != null
                    ? liveQuote.quoteTime().toLocalDate().toString()
                    : today.toString();
            return GlobalBenchmarkKlineRules.peSnapshotOnly(
                    liveQuote.peTtm(),
                    asOf,
                    null,
                    null,
                    AltQuoteSource.PROVIDER_TENCENT,
                    "腾讯实时行情",
                    "本地数仓暂无该股历史 PE 序列，可点右侧「位置简报 → 代码查询」同步后查看近 1/3/5/10 年 PE 分位。");
        }
        return GlobalBenchmarkKlineRules.peUnavailable(
                "该个股当前无正值 PE(TTM)（可能亏损）或本地数仓暂无历史估值，下方已保留多周期价格分位参考。");
    }

    // ------------------------------------------------------------------
    // ETF（映射跟踪指数，同源读库/补长）
    // ------------------------------------------------------------------

    private PeValuationSummary resolveEtf(
            InstrumentCode instrument,
            @Nullable WarehouseRows.Instrument meta,
            @Nullable MarketDataClient.EtfQuote liveQuote,
            LocalDate today) {
        IndexFundPool.Fund fund = indexFundPool.byEtfCode(instrument.rawCode());
        if (fund == null && meta != null && meta.trackingIndexCode() != null) {
            String tracking = normalizeTrackingIndex(meta.trackingIndexCode());
            if (tracking != null) {
                fund = indexFundPool.byIndexCode(tracking);
            }
        }
        if (fund != null && fund.hasValuation()) {
            return resolvePoolFund(fund, today);
        }

        String displayName = firstNonBlank(
                liveQuote == null ? null : liveQuote.name(),
                meta == null ? null : meta.name());
        if (displayName != null && displayName.matches(".*(?:黄金|金价|商品|豆粕|有色期货|能化|国债|政金债|城投债|可转债|货币|短融|REIT).*")
                && !displayName.matches(".*(?:黄金股|黄金产业|金矿).*")) {
            return GlobalBenchmarkKlineRules.peUnavailable(
                    "商品、黄金、债券及货币类 ETF 无市盈率 PE 口径，下方已保留多周期历史价格分位参考。");
        }
        return GlobalBenchmarkKlineRules.peUnavailable(
                "该场内 ETF 暂未匹配到含历史 PE 的跟踪指数，下方已保留多周期历史价格分位参考。");
    }

    // ------------------------------------------------------------------
    // A 股指数（池内指数 + 池外确定性路由）
    // ------------------------------------------------------------------

    private PeValuationSummary resolveIndex(InstrumentCode instrument, LocalDate today) {
        String code = instrument.rawCode().toUpperCase(Locale.ROOT);
        IndexFundPool.Fund fund = indexFundPool.byIndexCode(code);
        if (fund != null && fund.hasValuation()) {
            return resolvePoolFund(fund, today);
        }

        // 池外指数仅按确定性规则路由单一官方源（例如 SH000001 -> 中证 000001；SZ399001 -> 蛋卷 SZ399001），绝不跨源切换
        String indexName = null;
        for (var s : MarketQuotesService.CORE_INDICES) {
            if (s.code().equalsIgnoreCase(code)) {
                indexName = s.name();
                break;
            }
        }
        if (code.startsWith("SH") && code.length() == 8 && code.substring(2).matches("\\d{6}")) {
            String csCode = code.substring(2);
            CachedLiveSeries live = fetchLiveIndexSeriesCached(
                    IndexFundPool.SOURCE_CSINDEX, csCode, "中证官网（中证口径）");
            if (live != null && live.ok() && live.points().size() >= 2) {
                return GlobalBenchmarkKlineRules.buildPeValuation(
                        live.points(), code, indexName,
                        live.source(), live.sourceLabel(), live.frequency(), null);
            }
        } else if (code.startsWith("SZ") && code.length() == 8 && code.substring(2).matches("\\d{6}")) {
            CachedLiveSeries live = fetchLiveIndexSeriesCached(
                    IndexFundPool.SOURCE_DANJUAN, code, "蛋卷（蛋卷口径）");
            if (live != null && live.ok() && live.points().size() >= 2) {
                return GlobalBenchmarkKlineRules.buildPeValuation(
                        live.points(), code, indexName,
                        live.source(), live.sourceLabel(), live.frequency(), null);
            }
        }
        return GlobalBenchmarkKlineRules.peUnavailable(
                "该指数暂未接入免费 10 年历史 PE 数据源，下方已保留多周期历史价格分位参考。");
    }

    // ------------------------------------------------------------------
    // 池内指数核心取数（本地库优先 → 跨度不足 10 年时温和向同源补长并缓存）
    // ------------------------------------------------------------------

    private PeValuationSummary resolvePoolFund(IndexFundPool.Fund fund, LocalDate today) {
        List<RollingPercentile.Point> dbPoints = loadDbIndexPePoints(
                fund.indexCode(), fund.percentileMethod(), today.minusYears(11), today);

        String source = fund.valuationSource();
        String sourceLabel = sourceLabelOf(fund);

        if (coversFullTenYearsAndFresh(dbPoints, today)) {
            return GlobalBenchmarkKlineRules.buildPeValuation(
                    dbPoints,
                    fund.indexCode(),
                    fund.indexName(),
                    source,
                    sourceLabel,
                    detectFrequency(dbPoints),
                    null);
        }

        // 本地缺失、不足 10 年跨度或滞后时，向同一钉死来源（中证/蛋卷）拉取长历史并走 30 分钟缓存
        CachedLiveSeries live = null;
        if (IndexFundPool.SOURCE_CSINDEX.equals(source) && fund.hasCsindexCode()) {
            live = fetchLiveIndexSeriesCached(IndexFundPool.SOURCE_CSINDEX, fund.csindexCode(), sourceLabel);
        } else if (IndexFundPool.SOURCE_DANJUAN.equals(source)
                && fund.danjuanCode() != null && !fund.danjuanCode().isBlank()) {
            live = fetchLiveIndexSeriesCached(IndexFundPool.SOURCE_DANJUAN, fund.danjuanCode(), sourceLabel);
        }

        if (live != null && live.ok() && live.points().size() >= 2
                && preferLiveOverDb(live.points(), dbPoints)) {
            return GlobalBenchmarkKlineRules.buildPeValuation(
                    live.points(),
                    fund.indexCode(),
                    fund.indexName(),
                    live.source(),
                    live.sourceLabel(),
                    live.frequency(),
                    null);
        }

        if (dbPoints.size() >= 2) {
            return GlobalBenchmarkKlineRules.buildPeValuation(
                    dbPoints,
                    fund.indexCode(),
                    fund.indexName(),
                    source,
                    sourceLabel,
                    detectFrequency(dbPoints),
                    null);
        }

        if (dbPoints.size() == 1) {
            RollingPercentile.Point p = dbPoints.get(0);
            return GlobalBenchmarkKlineRules.peSnapshotOnly(
                    p.value(), p.date().toString(),
                    fund.indexCode(), fund.indexName(),
                    source, sourceLabel,
                    "本地仅有单日 PE 估值记录，暂无法计算多周期 PE 分位。");
        }

        return GlobalBenchmarkKlineRules.peUnavailable(
                "暂未获取到跟踪指数「" + fund.indexName() + "」的历史 PE 数据，下方已保留多周期价格分位参考。");
    }

    private List<RollingPercentile.Point> loadDbIndexPePoints(
            String indexCode, String method, LocalDate from, LocalDate to) {
        if (valuationHistoryService == null || indexCode == null || method == null) {
            return List.of();
        }
        try {
            List<MarketValuationHistory> rows = valuationHistoryService.historyBetween(indexCode, method, from, to);
            if (rows == null || rows.isEmpty()) return List.of();
            List<RollingPercentile.Point> out = new ArrayList<>(rows.size());
            for (MarketValuationHistory r : rows) {
                if (r != null && r.getTradeDate() != null
                        && r.getPeTtm() != null && r.getPeTtm().signum() > 0) {
                    out.add(new RollingPercentile.Point(r.getTradeDate(), r.getPeTtm()));
                }
            }
            return out;
        } catch (Exception e) {
            log.debug("读取本地 market_valuation_history 失败 index={} method={}: {}",
                    indexCode, method, e.getMessage());
            return List.of();
        }
    }

    private CachedLiveSeries fetchLiveIndexSeriesCached(
            String source, String sourceCode, String sourceLabel) {
        if (offPoolIndexClient == null) return null;
        String cacheKey = source + ":" + sourceCode;
        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        CachedLiveSeries hit = liveSeriesCache.get(cacheKey);
        if (hit != null) {
            long ttl = hit.ok() ? LIVE_CACHE_OK_MINUTES : LIVE_CACHE_FAIL_MINUTES;
            if (Duration.between(hit.at(), now).toMinutes() < ttl) {
                return hit;
            }
        }
        if (screenerCache != null && screenerCache.inCooldown(source)) {
            return hit;
        }
        try {
            OffPoolIndexClient.Result res;
            String freq;
            if (IndexFundPool.SOURCE_CSINDEX.equals(source)) {
                res = offPoolIndexClient.fetch(new OffPoolIndexResolver.Route(
                        OffPoolIndexResolver.Source.CSINDEX, sourceCode, "中证口径"));
                freq = "daily";
            } else if (IndexFundPool.SOURCE_DANJUAN.equals(source)) {
                res = offPoolIndexClient.fetchDanjuanHistory(sourceCode);
                freq = "weekly";
            } else {
                return null;
            }
            CachedLiveSeries entry;
            if (res != null && res.ok() && res.hasHistory()) {
                entry = new CachedLiveSeries(
                        List.copyOf(res.points()), source, sourceLabel, freq, now, true);
            } else {
                entry = new CachedLiveSeries(List.of(), source, sourceLabel, freq, now, false);
            }
            if (liveSeriesCache.size() >= LIVE_CACHE_MAX) {
                liveSeriesCache.clear();
            }
            liveSeriesCache.put(cacheKey, entry);
            return entry;
        } catch (MarketDataException.MarketDataRateLimitedException e) {
            if (screenerCache != null) {
                screenerCache.enterCooldown(source);
            }
            log.warn("拉取历史 PE 触发冷却 source={} code={}", source, sourceCode);
            return hit;
        } catch (Exception e) {
            log.debug("拉取历史 PE 失败 source={} code={}: {}", source, sourceCode, e.getMessage());
            CachedLiveSeries fail = new CachedLiveSeries(List.of(), source, sourceLabel, "daily", now, false);
            if (liveSeriesCache.size() < LIVE_CACHE_MAX) {
                liveSeriesCache.put(cacheKey, fail);
            }
            return fail;
        }
    }

    static boolean coversFullTenYearsAndFresh(List<RollingPercentile.Point> asc, LocalDate today) {
        if (asc == null || asc.size() < 180) return false;
        LocalDate first = asc.get(0).date();
        LocalDate last = asc.get(asc.size() - 1).date();
        if (first == null || last == null) return false;
        boolean full10Y = !first.isAfter(last.minusYears(10).plusDays(FULL_10Y_BUFFER_DAYS));
        boolean fresh = !last.isBefore(today.minusDays(7));
        return full10Y && fresh;
    }

    static boolean preferLiveOverDb(
            List<RollingPercentile.Point> liveAsc, List<RollingPercentile.Point> dbAsc) {
        if (liveAsc == null || liveAsc.size() < 2) return false;
        if (dbAsc == null || dbAsc.size() < 2) return true;
        long liveSpan = ChronoUnit.DAYS.between(liveAsc.get(0).date(), liveAsc.get(liveAsc.size() - 1).date());
        long dbSpan = ChronoUnit.DAYS.between(dbAsc.get(0).date(), dbAsc.get(dbAsc.size() - 1).date());
        if (liveSpan > dbSpan + 90) return true;
        LocalDate liveLast = liveAsc.get(liveAsc.size() - 1).date();
        LocalDate dbLast = dbAsc.get(dbAsc.size() - 1).date();
        return liveSpan >= dbSpan - 30 && liveLast.isAfter(dbLast);
    }

    static String detectFrequency(List<RollingPercentile.Point> asc) {
        if (asc == null || asc.size() < 3) return "daily";
        long spanDays = ChronoUnit.DAYS.between(asc.get(0).date(), asc.get(asc.size() - 1).date());
        double avgGap = spanDays / (double) (asc.size() - 1);
        return avgGap >= 4.5 ? "weekly" : "daily";
    }

    private static String sourceLabelOf(IndexFundPool.Fund fund) {
        if (IndexFundPool.SOURCE_CSINDEX.equals(fund.valuationSource())) {
            return "中证官网（中证口径）";
        }
        if (IndexFundPool.SOURCE_DANJUAN.equals(fund.valuationSource())) {
            return "蛋卷（蛋卷口径）";
        }
        return fund.valuationSource() == null ? "估值源" : fund.valuationSource();
    }

    private static String normalizeTrackingIndex(String stored) {
        if (stored == null || stored.isBlank()) return null;
        String value = stored.strip().toUpperCase(Locale.ROOT);
        String prefix = InstrumentCode.INDEX + ":";
        if (value.startsWith(prefix)) {
            value = value.substring(prefix.length()).strip();
        }
        return value.isEmpty() ? null : value;
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) return a;
        if (b != null && !b.isBlank()) return b;
        return null;
    }
}

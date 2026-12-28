package com.ai.daily.portfolio;

import com.ai.daily.portfolio.WatchlistRepository.WatchlistRow;
import com.ai.daily.screener.AltQuoteSource;
import com.ai.daily.screener.IndexFundPool;
import com.ai.daily.screener.MarketDataClient;
import com.ai.daily.screener.MarketQuotesEtfCatalog;
import com.ai.daily.warehouse.InstrumentCode;
import com.ai.daily.warehouse.WarehouseRepository;
import com.ai.daily.warehouse.WarehouseRows;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 个人云端自选观察池服务（ADR-034）：
 * <ul>
 *   <li>支持任意 A 股 / ETF 上云管理、批量从浏览器旧 {@code localStorage} 迁移上云；</li>
 *   <li>支持为未买入的观察标的设定「心理击球价」，联动 {@code PortfolioAnalyticsService} 一键创建到价条件预警；</li>
 *   <li>联动实时资讯雷达（{@code /news-radar}）实现「持仓 + 自选」一键聚焦，并接入巨潮官方公告防雷雷达。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WatchlistService {

    private static final int MAX_ITEMS = 60;
    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    private final WatchlistRepository watchlistRepository;
    @Nullable
    private final PortfolioAnalyticsRepository analyticsRepository;
    @Nullable
    private final AltQuoteSource altQuoteSource;
    @Nullable
    private final IndexFundPool indexFundPool;
    @Nullable
    private final WarehouseRepository warehouseRepository;

    public record WatchlistItemView(
            Long id,
            String rawCode,
            String assetType,
            String name,
            String note,
            BigDecimal targetBuyPrice,
            BigDecimal livePrice,
            BigDecimal pctChange,
            BigDecimal premiumRatePct,
            BigDecimal distanceToTargetPct,
            boolean reachedTarget,
            String updatedAt
    ) {}

    public record UpsertWatchlistRequest(
            String rawCode,
            String assetType,
            String name,
            String note,
            BigDecimal targetBuyPrice,
            Boolean createPriceAlert
    ) {}

    public List<WatchlistItemView> listWithLiveQuotes(Long userId, boolean demoMode) {
        if (demoMode) {
            return List.of(
                    new WatchlistItemView(1L, "510300", "ETF", "沪深300ETF", "宽基核心观察",
                            new BigDecimal("3.7500"), new BigDecimal("3.9200"), new BigDecimal("0.42"),
                            new BigDecimal("0.04"), new BigDecimal("4.53"), false, "演示数据"),
                    new WatchlistItemView(2L, "512890", "ETF", "红利低波ETF", "防守底仓观察",
                            new BigDecimal("1.0800"), new BigDecimal("1.1150"), new BigDecimal("-0.18"),
                            new BigDecimal("-0.02"), new BigDecimal("3.24"), false, "演示数据"));
        }
        List<WatchlistRow> rows = watchlistRepository.listByUser(userId);
        if (rows.isEmpty()) return List.of();

        Map<String, MarketDataClient.EtfQuote> quotes = fetchBatchQuotes(rows);
        List<WatchlistItemView> out = new ArrayList<>(rows.size());
        for (WatchlistRow r : rows) {
            MarketDataClient.EtfQuote q = quotes.get(r.rawCode());
            BigDecimal live = (q != null && q.price() != null && q.price().signum() > 0) ? q.price() : null;
            BigDecimal pct = q != null ? q.pctChange() : null;
            BigDecimal prem = q != null ? q.premiumRatePct() : null;
            BigDecimal dist = null;
            boolean reached = false;
            if (live != null && r.targetBuyPrice() != null && r.targetBuyPrice().signum() > 0) {
                dist = live.subtract(r.targetBuyPrice())
                        .multiply(HUNDRED)
                        .divide(r.targetBuyPrice(), 2, RoundingMode.HALF_UP);
                reached = live.compareTo(r.targetBuyPrice()) <= 0;
            }
            out.add(new WatchlistItemView(
                    r.id(),
                    r.rawCode(),
                    r.assetType(),
                    r.name(),
                    r.note(),
                    r.targetBuyPrice(),
                    live,
                    pct,
                    prem,
                    dist,
                    reached,
                    r.updatedAt() == null ? null : r.updatedAt().format(DT_FMT)));
        }
        return out;
    }

    public List<WatchlistItemView> upsert(Long userId, UpsertWatchlistRequest req) {
        upsertInternal(userId, req);
        return listWithLiveQuotes(userId, false);
    }

    private void upsertInternal(Long userId, UpsertWatchlistRequest req) {
        if (req == null || req.rawCode() == null || !req.rawCode().trim().matches("^[01345689]\\d{5}$")) {
            throw new IllegalArgumentException("请输入 6 位有效 A 股或 ETF 代码");
        }
        String code = req.rawCode().trim();
        List<WatchlistRow> current = watchlistRepository.listByUser(userId);
        boolean exists = current.stream().anyMatch(r -> code.equals(r.rawCode()));
        if (!exists && current.size() >= MAX_ITEMS) {
            throw new IllegalArgumentException("重点关注/自选观察池最多支持 " + MAX_ITEMS + " 只标的，请先精简后再添加");
        }

        String assetType = resolveAssetType(code, req.assetType());
        String name = resolveName(code, assetType, req.name());
        String note = (req.note() == null || req.note().isBlank()) ? null : req.note().trim();
        if (note != null && note.length() > 200) note = note.substring(0, 200);
        BigDecimal target = (req.targetBuyPrice() != null && req.targetBuyPrice().signum() > 0)
                ? req.targetBuyPrice().setScale(4, RoundingMode.HALF_UP) : null;

        watchlistRepository.upsert(userId, code, assetType, name, note, target);

        // 若设置了心理击球价并勾选自动建闹钟，一键联动创建「现价跌破」到价条件预警
        if (Boolean.TRUE.equals(req.createPriceAlert()) && target != null && analyticsRepository != null) {
            try {
                boolean alreadyHas = analyticsRepository.listPriceAlerts(userId).stream()
                        .anyMatch(a -> code.equals(a.rawCode())
                                && PortfolioAnalyticsDTO.COND_PRICE_BELOW.equals(a.conditionType())
                                && a.thresholdValue() != null
                                && a.thresholdValue().compareTo(target) == 0);
                if (!alreadyHas) {
                    analyticsRepository.insertPriceAlert(
                            userId, code, name, PortfolioAnalyticsDTO.COND_PRICE_BELOW, target,
                            note != null ? ("自选击球价：" + note) : "自选观察池到价提醒");
                }
            } catch (Exception e) {
                log.debug("自选观察池自动建到价闹钟跳过 code={}: {}", code, e.getMessage());
            }
        }
    }

    public List<WatchlistItemView> batchSync(Long userId, List<UpsertWatchlistRequest> items) {
        if (items != null) {
            for (UpsertWatchlistRequest item : items) {
                if (item == null || item.rawCode() == null || !item.rawCode().trim().matches("^[01345689]\\d{5}$")) {
                    continue;
                }
                try {
                    upsertInternal(userId, item);
                } catch (RuntimeException ignored) {}
            }
        }
        return listWithLiveQuotes(userId, false);
    }

    public List<WatchlistItemView> delete(Long userId, String rawCode) {
        if (rawCode != null && !rawCode.isBlank()) {
            watchlistRepository.delete(userId, rawCode.trim());
        }
        return listWithLiveQuotes(userId, false);
    }

    public Map<String, String> loadWatchlistCodeToName(Long userId) {
        Map<String, String> map = new LinkedHashMap<>();
        if (userId == null) return map;
        try {
            for (WatchlistRow r : watchlistRepository.listByUser(userId)) {
                map.put(r.rawCode(), r.name());
            }
        } catch (Exception e) {
            log.debug("读取云端自选池映射跳过：{}", e.getMessage());
        }
        return map;
    }

    private Map<String, MarketDataClient.EtfQuote> fetchBatchQuotes(List<WatchlistRow> rows) {
        if (altQuoteSource == null || rows.isEmpty()) return Map.of();
        List<String> symbols = new ArrayList<>(rows.size());
        for (WatchlistRow r : rows) {
            String m = InstrumentCode.guessMarket(r.rawCode());
            if (m != null) symbols.add(m.toLowerCase(Locale.ROOT) + r.rawCode());
        }
        if (symbols.isEmpty()) return Map.of();
        try {
            return altQuoteSource.fetchTencentQuotesBySymbols(symbols);
        } catch (Exception e) {
            log.debug("自选观察池批量行情拉取跳过：{}", e.getMessage());
            return Map.of();
        }
    }

    private String resolveAssetType(String code, String requested) {
        if ("ETF".equalsIgnoreCase(requested) || "STOCK".equalsIgnoreCase(requested)) {
            return requested.toUpperCase(Locale.ROOT);
        }
        if (code.startsWith("51") || code.startsWith("56") || code.startsWith("58") || code.startsWith("159")) {
            return "ETF";
        }
        return "STOCK";
    }

    private String resolveName(String code, String assetType, String requested) {
        if (requested != null && !requested.isBlank() && !requested.trim().equals(code)) {
            return requested.trim();
        }
        MarketQuotesEtfCatalog.Entry catEntry = MarketQuotesEtfCatalog.byCode(code);
        if (catEntry != null && catEntry.name() != null && !catEntry.name().isBlank()) {
            return catEntry.name();
        }
        if (indexFundPool != null) {
            IndexFundPool.Fund f = indexFundPool.byEtfCode(code);
            if (f != null && f.etfName() != null && !f.etfName().isBlank()) return f.etfName();
        }
        if (warehouseRepository != null) {
            try {
                String fromWarehouse = warehouseRepository.findInstrumentByRaw(assetType, code)
                        .or(() -> warehouseRepository.findInstrumentByRaw("ETF", code))
                        .or(() -> warehouseRepository.findInstrumentByRaw("STOCK", code))
                        .map(WarehouseRows.Instrument::name)
                        .filter(n -> n != null && !n.isBlank() && !n.trim().equals(code))
                        .orElse(null);
                if (fromWarehouse != null) return fromWarehouse;
            } catch (Exception ignored) {}
        }
        if (altQuoteSource != null) {
            try {
                String m = InstrumentCode.guessMarket(code);
                if (m != null) {
                    Map<String, MarketDataClient.EtfQuote> quotes =
                            altQuoteSource.fetchTencentQuotesBySymbols(List.of(m.toLowerCase(Locale.ROOT) + code));
                    MarketDataClient.EtfQuote q = quotes.get(code);
                    if (q != null && q.name() != null && !q.name().isBlank() && !q.name().trim().equals(code)) {
                        return q.name().trim();
                    }
                }
            } catch (Exception e) {
                log.debug("通过实时行情解析重点关注标的名称跳过 code={}: {}", code, e.getMessage());
            }
        }
        return code;
    }
}

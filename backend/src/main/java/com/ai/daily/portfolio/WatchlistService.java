package com.ai.daily.portfolio;

import com.ai.daily.entity.PushChannel;
import com.ai.daily.portfolio.PortfolioAnalyticsRepository.PriceAlertRow;
import com.ai.daily.portfolio.PortfolioRepository.AccountRow;
import com.ai.daily.portfolio.WatchlistRepository.WatchlistRow;
import com.ai.daily.screener.AltQuoteSource;
import com.ai.daily.screener.IndexFundPool;
import com.ai.daily.screener.MarketDataClient;
import com.ai.daily.screener.MarketQuotesEtfCatalog;
import com.ai.daily.service.PushChannelService;
import com.ai.daily.warehouse.InstrumentCode;
import com.ai.daily.warehouse.WarehouseRepository;
import com.ai.daily.warehouse.WarehouseRows;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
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
public class WatchlistService {

    public static final String ALERT_STATUS_CREATED = "CREATED";
    public static final String ALERT_STATUS_ALREADY_ACTIVE = "ALREADY_ACTIVE";
    public static final String ALERT_STATUS_EXISTING_DISABLED = "EXISTING_DISABLED";
    public static final String ALERT_STATUS_FAILED = "FAILED";

    private static final int MAX_ITEMS = 60;
    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final WatchlistRepository watchlistRepository;
    @Nullable
    private final PortfolioAnalyticsRepository analyticsRepository;
    @Nullable
    private final AltQuoteSource altQuoteSource;
    @Nullable
    private final IndexFundPool indexFundPool;
    @Nullable
    private final WarehouseRepository warehouseRepository;
    @Nullable
    private final PortfolioRepository portfolioRepository;
    @Nullable
    private final PushChannelService pushChannelService;

    @Autowired
    public WatchlistService(
            WatchlistRepository watchlistRepository,
            @Nullable PortfolioAnalyticsRepository analyticsRepository,
            @Nullable AltQuoteSource altQuoteSource,
            @Nullable IndexFundPool indexFundPool,
            @Nullable WarehouseRepository warehouseRepository,
            @Nullable PortfolioRepository portfolioRepository,
            @Nullable PushChannelService pushChannelService) {
        this.watchlistRepository = watchlistRepository;
        this.analyticsRepository = analyticsRepository;
        this.altQuoteSource = altQuoteSource;
        this.indexFundPool = indexFundPool;
        this.warehouseRepository = warehouseRepository;
        this.portfolioRepository = portfolioRepository;
        this.pushChannelService = pushChannelService;
    }

    /** 兼容既有 5 参构造器（单测零修改）。 */
    public WatchlistService(
            WatchlistRepository watchlistRepository,
            @Nullable PortfolioAnalyticsRepository analyticsRepository,
            @Nullable AltQuoteSource altQuoteSource,
            @Nullable IndexFundPool indexFundPool,
            @Nullable WarehouseRepository warehouseRepository) {
        this(watchlistRepository, analyticsRepository, altQuoteSource, indexFundPool,
                warehouseRepository, null, null);
    }

    record AlertOutcome(
            String status,
            Long alertId,
            String message,
            Boolean externalPushReady,
            String externalPushNote
    ) {}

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
            String updatedAt,
            String priceAlertStatus,
            String priceAlertMessage,
            Long priceAlertId,
            Boolean externalPushReady,
            String externalPushNote
    ) {
        /** 向后兼容既有 12 参构造器。 */
        public WatchlistItemView(
                Long id, String rawCode, String assetType, String name, String note,
                BigDecimal targetBuyPrice, BigDecimal livePrice, BigDecimal pctChange,
                BigDecimal premiumRatePct, BigDecimal distanceToTargetPct,
                boolean reachedTarget, String updatedAt) {
            this(id, rawCode, assetType, name, note, targetBuyPrice, livePrice, pctChange,
                    premiumRatePct, distanceToTargetPct, reachedTarget, updatedAt,
                    null, null, null, null, null);
        }

        WatchlistItemView withAlertOutcome(AlertOutcome outcome) {
            if (outcome == null) return this;
            return new WatchlistItemView(
                    id, rawCode, assetType, name, note, targetBuyPrice, livePrice, pctChange,
                    premiumRatePct, distanceToTargetPct, reachedTarget, updatedAt,
                    outcome.status(), outcome.message(), outcome.alertId(),
                    outcome.externalPushReady(), outcome.externalPushNote());
        }
    }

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
        AlertOutcome outcome = upsertInternal(userId, req);
        List<WatchlistItemView> list = listWithLiveQuotes(userId, false);
        if (outcome == null || req == null || req.rawCode() == null) {
            return list;
        }
        String code = req.rawCode().trim();
        List<WatchlistItemView> enriched = new ArrayList<>(list.size());
        for (WatchlistItemView item : list) {
            if (code.equals(item.rawCode())) {
                enriched.add(item.withAlertOutcome(outcome));
            } else {
                enriched.add(item);
            }
        }
        return enriched;
    }

    private AlertOutcome upsertInternal(Long userId, UpsertWatchlistRequest req) {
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

        // 若设置了心理击球价并勾选自动建闹钟，如实区分：新建成功 / 已有有效提醒 / 已有停用提醒 / 创建失败；
        // 严禁吞掉异常假装成功，亦严禁擅自修改用户的推送总开关。
        if (!Boolean.TRUE.equals(req.createPriceAlert()) || target == null) {
            return null;
        }
        if (analyticsRepository == null) {
            return new AlertOutcome(ALERT_STATUS_FAILED, null,
                    "心理击球价已保存，但预警服务暂不可用，未能建立到价提醒", null, null);
        }
        try {
            List<PriceAlertRow> existing = analyticsRepository.listPriceAlerts(userId);
            List<PriceAlertRow> samePrice = existing.stream()
                    .filter(a -> code.equals(a.rawCode())
                            && PortfolioAnalyticsDTO.COND_PRICE_BELOW.equals(a.conditionType())
                            && a.thresholdValue() != null
                            && a.thresholdValue().compareTo(target) == 0)
                    .toList();

            PriceAlertRow activeMatch = samePrice.stream().filter(PriceAlertRow::enabled).findFirst().orElse(null);
            if (activeMatch != null) {
                PushReadiness pr = inspectExternalPushReadiness(userId);
                return new AlertOutcome(
                        ALERT_STATUS_ALREADY_ACTIVE,
                        activeMatch.id(),
                        "心理击球价已保存；该价位已存在生效中的跌破提醒，无需重复创建",
                        pr.ready(),
                        pr.note());
            }

            PriceAlertRow disabledMatch = samePrice.stream().filter(a -> !a.enabled()).findFirst().orElse(null);
            if (disabledMatch != null) {
                PushReadiness pr = inspectExternalPushReadiness(userId);
                return new AlertOutcome(
                        ALERT_STATUS_EXISTING_DISABLED,
                        disabledMatch.id(),
                        "击球价已保存，但该价位已存在一条已停用的提醒，目前不会触发通知",
                        pr.ready(),
                        pr.note());
            }

            analyticsRepository.insertPriceAlert(
                    userId, code, name, PortfolioAnalyticsDTO.COND_PRICE_BELOW, target,
                    note != null ? ("自选击球价：" + note) : "自选观察池到价提醒");

            Long createdId = null;
            try {
                createdId = analyticsRepository.listPriceAlerts(userId).stream()
                        .filter(a -> a.enabled()
                                && code.equals(a.rawCode())
                                && PortfolioAnalyticsDTO.COND_PRICE_BELOW.equals(a.conditionType())
                                && a.thresholdValue() != null
                                && a.thresholdValue().compareTo(target) == 0)
                        .map(PriceAlertRow::id)
                        .findFirst()
                        .orElse(null);
            } catch (Exception ignored) {
            }
            PushReadiness pr = inspectExternalPushReadiness(userId);
            return new AlertOutcome(
                    ALERT_STATUS_CREATED,
                    createdId,
                    "心理击球价已保存，并已创建现价跌破提醒",
                    pr.ready(),
                    pr.note());
        } catch (Exception e) {
            log.warn("自选观察池自动建到价闹钟失败 code={}: {}", code, e.getMessage());
            String reason = e.getMessage() == null || e.getMessage().isBlank() ? "数据库写入异常" : e.getMessage();
            return new AlertOutcome(
                    ALERT_STATUS_FAILED,
                    null,
                    "击球价已保存，但创建到价提醒失败（" + reason + "），请前往「我的持仓」手动核对",
                    null,
                    null);
        }
    }

    private record PushReadiness(Boolean ready, String note) {}

    /** 只读检查持仓总推送开关与启用渠道，绝不修改用户原有推送设置。 */
    private PushReadiness inspectExternalPushReadiness(Long userId) {
        if (portfolioRepository == null) {
            return new PushReadiness(null, null);
        }
        try {
            AccountRow acc = portfolioRepository.findAccount(userId).orElse(null);
            if (acc == null || !acc.pushEnabled()) {
                return new PushReadiness(false,
                        "外部通知尚未开启（我的持仓总推送开关处于关闭状态，提醒仅在页面内显示）");
            }
            if (pushChannelService != null) {
                List<PushChannel> enabled = pushChannelService.listEnabledByUser(userId);
                if (enabled == null || enabled.isEmpty()) {
                    return new PushReadiness(false,
                            "外部通知尚未就绪（未配置启用的推送渠道，提醒仅在页面内显示）");
                }
                String json = acc.pushChannelIdsJson();
                if (json != null && !json.isBlank()) {
                    try {
                        List<Long> ids = MAPPER.readValue(json, new TypeReference<>() {});
                        if (ids != null && !ids.isEmpty()
                                && enabled.stream().noneMatch(c -> ids.contains(c.getId()))) {
                            return new PushReadiness(false,
                                    "外部通知尚未就绪（已勾选的持仓推送渠道均未启用，提醒仅在页面内显示）");
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
            return new PushReadiness(true, null);
        } catch (Exception e) {
            log.debug("读取用户持仓推送开关状态跳过 userId={}: {}", userId, e.getMessage());
            return new PushReadiness(null, null);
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

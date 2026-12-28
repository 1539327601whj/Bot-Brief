package com.ai.daily.portfolio;

import com.ai.daily.entity.EtfPriceHistory;
import com.ai.daily.entity.PushChannel;
import com.ai.daily.entity.Report;
import com.ai.daily.portfolio.PortfolioAnalyticsDTO.CreatePriceAlertRequest;
import com.ai.daily.portfolio.PortfolioAnalyticsDTO.DailySnapshotPoint;
import com.ai.daily.portfolio.PortfolioAnalyticsDTO.PnlContributionItem;
import com.ai.daily.portfolio.PortfolioAnalyticsDTO.PortfolioAnalyticsView;
import com.ai.daily.portfolio.PortfolioAnalyticsDTO.PriceAlertView;
import com.ai.daily.portfolio.PortfolioAnalyticsDTO.TradeLogItem;
import com.ai.daily.portfolio.PortfolioAnalyticsDTO.WhatIfAdjustment;
import com.ai.daily.portfolio.PortfolioAnalyticsDTO.WhatIfComparisonView;
import com.ai.daily.portfolio.PortfolioAnalyticsDTO.WhatIfGroupShift;
import com.ai.daily.portfolio.PortfolioAnalyticsDTO.WhatIfRequest;
import com.ai.daily.portfolio.PortfolioAnalyticsDTO.WhatIfSnapshotSummary;
import com.ai.daily.portfolio.PortfolioAnalyticsRepository.DailySnapshotRow;
import com.ai.daily.portfolio.PortfolioAnalyticsRepository.PriceAlertRow;
import com.ai.daily.portfolio.PortfolioAnalyticsRepository.TradeLogRow;
import com.ai.daily.portfolio.PortfolioDTO.HoldingDiagnosisView;
import com.ai.daily.portfolio.PortfolioDTO.HoldingView;
import com.ai.daily.portfolio.PortfolioDTO.PortfolioOverviewView;
import com.ai.daily.portfolio.PortfolioDTO.StyleExposureView;
import com.ai.daily.portfolio.PortfolioRepository.AccountRow;
import com.ai.daily.portfolio.PortfolioRepository.HoldingRow;
import com.ai.daily.screener.AltQuoteSource;
import com.ai.daily.screener.ChinaTradingCalendar;
import com.ai.daily.screener.EtfPriceSeriesSelector;
import com.ai.daily.screener.GlobalBenchmarkKlineRepository;
import com.ai.daily.screener.MarketDataClient;
import com.ai.daily.screener.MarketQuotesKlineRepository;
import com.ai.daily.screener.PricePositionCalculator;
import com.ai.daily.service.EtfPriceHistoryService;
import com.ai.daily.service.PushChannelService;
import com.ai.daily.service.PushLogService;
import com.ai.daily.service.push.PushDispatcher;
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
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Map;
import java.util.Set;

/**
 * 个人实盘持仓复盘分析服务（ADR-028）：
 * <ol>
 *   <li>每日收盘净值快照与「个人实盘 vs 沪深300基准」曲线对比、最大回撤与盈亏贡献排行；</li>
 *   <li>同花顺同步自动 diff 交易流水查询（无手工记账）；</li>
 *   <li>单标的条件预警闹钟 CRUD 与盘中触发推送；</li>
 *   <li>零外呼 What-If 调仓沙盘推演（对比调仓前后的健康分、风格暴露、集中度与高相关对数）。</li>
 * </ol>
 */
@Slf4j
@Service
public class PortfolioAnalyticsService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Set<String> VALID_CONDITIONS = Set.of(
            PortfolioAnalyticsDTO.COND_PRICE_BELOW,
            PortfolioAnalyticsDTO.COND_PRICE_ABOVE,
            PortfolioAnalyticsDTO.COND_PE_PCT_BELOW,
            PortfolioAnalyticsDTO.COND_PREMIUM_BELOW,
            PortfolioAnalyticsDTO.COND_PREMIUM_ABOVE,
            PortfolioAnalyticsDTO.COND_PNL_PCT_BELOW,
            PortfolioAnalyticsDTO.COND_PNL_PCT_ABOVE,
            PortfolioAnalyticsDTO.COND_RECLAIM_MA20);

    private final PortfolioAnalyticsRepository analyticsRepository;
    private final PortfolioRepository portfolioRepository;
    private final PortfolioService portfolioService;
    private final AltQuoteSource altQuoteSource;
    private final EtfPriceHistoryService etfPriceHistoryService;
    @Nullable
    private final WarehouseRepository warehouseRepository;
    private final PushChannelService pushChannelService;
    private final PushDispatcher pushDispatcher;
    @Nullable
    private final PushLogService pushLogService;
    @Nullable
    private final MarketQuotesKlineRepository marketQuotesKlineRepository;
    private final Clock clock;

    @Autowired
    public PortfolioAnalyticsService(
            PortfolioAnalyticsRepository analyticsRepository,
            PortfolioRepository portfolioRepository,
            PortfolioService portfolioService,
            AltQuoteSource altQuoteSource,
            EtfPriceHistoryService etfPriceHistoryService,
            @Nullable WarehouseRepository warehouseRepository,
            PushChannelService pushChannelService,
            PushDispatcher pushDispatcher,
            @Nullable PushLogService pushLogService,
            @Nullable MarketQuotesKlineRepository marketQuotesKlineRepository) {
        this(analyticsRepository, portfolioRepository, portfolioService, altQuoteSource,
                etfPriceHistoryService, warehouseRepository, pushChannelService, pushDispatcher,
                pushLogService, marketQuotesKlineRepository, Clock.system(SHANGHAI));
    }

    PortfolioAnalyticsService(
            PortfolioAnalyticsRepository analyticsRepository,
            PortfolioRepository portfolioRepository,
            PortfolioService portfolioService,
            AltQuoteSource altQuoteSource,
            EtfPriceHistoryService etfPriceHistoryService,
            @Nullable WarehouseRepository warehouseRepository,
            PushChannelService pushChannelService,
            PushDispatcher pushDispatcher,
            Clock clock) {
        this(analyticsRepository, portfolioRepository, portfolioService, altQuoteSource,
                etfPriceHistoryService, warehouseRepository, pushChannelService, pushDispatcher,
                null, null, clock);
    }

    PortfolioAnalyticsService(
            PortfolioAnalyticsRepository analyticsRepository,
            PortfolioRepository portfolioRepository,
            PortfolioService portfolioService,
            AltQuoteSource altQuoteSource,
            EtfPriceHistoryService etfPriceHistoryService,
            @Nullable WarehouseRepository warehouseRepository,
            PushChannelService pushChannelService,
            PushDispatcher pushDispatcher,
            @Nullable PushLogService pushLogService,
            Clock clock) {
        this(analyticsRepository, portfolioRepository, portfolioService, altQuoteSource,
                etfPriceHistoryService, warehouseRepository, pushChannelService, pushDispatcher,
                pushLogService, null, clock);
    }

    PortfolioAnalyticsService(
            PortfolioAnalyticsRepository analyticsRepository,
            PortfolioRepository portfolioRepository,
            PortfolioService portfolioService,
            AltQuoteSource altQuoteSource,
            EtfPriceHistoryService etfPriceHistoryService,
            @Nullable WarehouseRepository warehouseRepository,
            PushChannelService pushChannelService,
            PushDispatcher pushDispatcher,
            @Nullable PushLogService pushLogService,
            @Nullable MarketQuotesKlineRepository marketQuotesKlineRepository,
            Clock clock) {
        this.analyticsRepository = analyticsRepository;
        this.portfolioRepository = portfolioRepository;
        this.portfolioService = portfolioService;
        this.altQuoteSource = altQuoteSource;
        this.etfPriceHistoryService = etfPriceHistoryService;
        this.warehouseRepository = warehouseRepository;
        this.pushChannelService = pushChannelService;
        this.pushDispatcher = pushDispatcher;
        this.pushLogService = pushLogService;
        this.marketQuotesKlineRepository = marketQuotesKlineRepository;
        this.clock = clock;
    }

    // ------------------------------------------------------------------
    // 1. 自动 diff 交易流水纯函数（供 PortfolioService 在同步/增删持仓时调用）
    // ------------------------------------------------------------------

    public static List<TradeLogRow> computeTradeDiffs(
            Long userId,
            LocalDate tradeDate,
            List<HoldingRow> beforeList,
            List<HoldingRow> afterList,
            String syncSource) {
        return computeTradeDiffs(userId, tradeDate, beforeList, afterList, syncSource, null);
    }

    public static List<TradeLogRow> computeTradeDiffs(
            Long userId,
            LocalDate tradeDate,
            List<HoldingRow> beforeList,
            List<HoldingRow> afterList,
            String syncSource,
            @Nullable Map<String, BigDecimal> livePricesByCode) {
        Map<String, HoldingRow> before = new LinkedHashMap<>();
        if (beforeList != null) {
            for (HoldingRow h : beforeList) before.put(h.rawCode(), h);
        }
        Map<String, HoldingRow> after = new LinkedHashMap<>();
        if (afterList != null) {
            for (HoldingRow h : afterList) after.put(h.rawCode(), h);
        }

        List<TradeLogRow> diffs = new ArrayList<>();
        String src = (syncSource == null || syncSource.isBlank()) ? "THS_IMPORT" : syncSource;

        // 1. 新增 / 加仓 / 减仓
        for (HoldingRow a : after.values()) {
            HoldingRow b = before.get(a.rawCode());
            if (b == null) {
                BigDecimal amt = a.totalCost() != null ? a.totalCost()
                        : a.avgCost().multiply(BigDecimal.valueOf(a.shares())).setScale(2, RoundingMode.HALF_UP);
                diffs.add(new TradeLogRow(
                        null, userId, tradeDate, a.instrumentCode(), a.rawCode(), a.assetType(), a.name(),
                        "BUY_NEW", a.shares(), 0L, a.shares(), a.avgCost(), amt,
                        null, a.avgCost(), src,
                        String.format("新开仓 %d 份，成本价 %.3f 元", a.shares(), a.avgCost().doubleValue()),
                        null));
            } else if (a.shares() != b.shares()) {
                long delta = a.shares() - b.shares();
                String action = delta > 0 ? "ADD" : "REDUCE";
                BigDecimal refPrice = a.avgCost();
                if (delta > 0) {
                    // 加仓隐含买入价 = (新总成本 - 旧总成本) / 新增份额（更准确反映本次买入价而非摊薄后均价）
                    BigDecimal aCost = a.totalCost() != null ? a.totalCost()
                            : a.avgCost().multiply(BigDecimal.valueOf(a.shares()));
                    BigDecimal bCost = b.totalCost() != null ? b.totalCost()
                            : b.avgCost().multiply(BigDecimal.valueOf(b.shares()));
                    BigDecimal diffCost = aCost.subtract(bCost);
                    if (diffCost.signum() > 0) {
                        BigDecimal implied = diffCost.divide(BigDecimal.valueOf(delta), 4, RoundingMode.HALF_UP);
                        if (implied.signum() > 0) {
                            refPrice = implied;
                        }
                    }
                } else {
                    // 减仓优先使用当日实盘/收盘现价估算卖出成交价，缺失时回退原持仓成本价
                    BigDecimal lp = livePricesByCode == null ? null : livePricesByCode.get(a.rawCode());
                    if (lp != null && lp.signum() > 0) {
                        refPrice = lp.setScale(4, RoundingMode.HALF_UP);
                    }
                }
                BigDecimal estAmt = refPrice.multiply(BigDecimal.valueOf(Math.abs(delta))).setScale(2, RoundingMode.HALF_UP);
                String note = delta > 0
                        ? String.format("加仓 +%d 份（%d → %d），估算买入价 %.3f，均价 %.3f → %.3f",
                                delta, b.shares(), a.shares(), refPrice.doubleValue(), b.avgCost().doubleValue(), a.avgCost().doubleValue())
                        : String.format("减仓 %d 份（%d → %d），参考价 %.3f，均价 %.3f → %.3f",
                                delta, b.shares(), a.shares(), refPrice.doubleValue(), b.avgCost().doubleValue(), a.avgCost().doubleValue());
                diffs.add(new TradeLogRow(
                        null, userId, tradeDate, a.instrumentCode(), a.rawCode(), a.assetType(), a.name(),
                        action, delta, b.shares(), a.shares(), refPrice, estAmt,
                        b.avgCost(), a.avgCost(), src, note, null));
            }
        }

        // 2. 清仓
        for (HoldingRow b : before.values()) {
            if (!after.containsKey(b.rawCode())) {
                BigDecimal lp = livePricesByCode == null ? null : livePricesByCode.get(b.rawCode());
                BigDecimal refPrice = (lp != null && lp.signum() > 0) ? lp.setScale(4, RoundingMode.HALF_UP) : b.avgCost();
                BigDecimal amt = refPrice.multiply(BigDecimal.valueOf(b.shares())).setScale(2, RoundingMode.HALF_UP);
                diffs.add(new TradeLogRow(
                        null, userId, tradeDate, b.instrumentCode(), b.rawCode(), b.assetType(), b.name(),
                        "SELL_ALL", -b.shares(), b.shares(), 0L, refPrice, amt,
                        b.avgCost(), null, src,
                        String.format("清仓卖出 %d 份（参考价 %.3f 元，原成本 %.3f 元）",
                                b.shares(), refPrice.doubleValue(), b.avgCost().doubleValue()),
                        null));
            }
        }
        return diffs;
    }

    // ------------------------------------------------------------------
    // 2. 每日净值快照记录 & 实盘复盘分析总览
    // ------------------------------------------------------------------

    public boolean recordDailySnapshot(Long userId, PortfolioOverviewView overview) {
        if (overview == null || overview.totalCount() == 0 || overview.totalAssets() == null) return false;
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDate today = now.toLocalDate();
        if (!ChinaTradingCalendar.isTradingDay(today) || overview.pricedCount() <= 0
                || overview.quoteAsOf() == null) return false;
        LocalDateTime stamp = LocalDateTime.parse(overview.quoteAsOf(), TIME_FMT);
        // 收盘确认：行情时点达到 15:00+，或当前已收盘且最新行情在 14:59+（兼容冷门 ETF 最后一笔 14:59 成交）
        boolean closedStamp = stamp.toLocalDate().equals(today)
                && (stamp.getHour() >= 15
                || (stamp.getHour() == 14 && stamp.getMinute() >= 59 && !now.toLocalTime().isBefore(LocalTime.of(15, 0))));
        if (!closedStamp) return false;

        BigDecimal dayPnl = computeContinuityDayPnl(userId, today, overview);
        BigDecimal csi300 = fetchCsi300Price(today);
        DailySnapshotRow row = new DailySnapshotRow(
                null,
                userId,
                today,
                overview.totalAssets(),
                overview.totalMarketValue(),
                overview.cashBalance(),
                overview.totalCost(),
                overview.totalPnl(),
                overview.totalPnlPct(),
                dayPnl,
                csi300,
                overview.totalCount(),
                overview.health() == null ? 0 : overview.health().score());
        analyticsRepository.upsertDailySnapshot(row);
        return true;
    }

    /**
     * 计算当日连续可衔接的保守日盈亏：
     * - 停牌个股按 0 日盈亏计入，避免单只停牌股导致整账户快照断档；
     * - 当日有常规调仓时，仅按存量份额 min(盘前份额, 收盘份额) 核算日盈亏，避免虚增新买仓位收益，同时保持历史净值曲线连续不断档。
     */
    @Nullable
    private BigDecimal computeContinuityDayPnl(Long userId, LocalDate today, PortfolioOverviewView overview) {
        List<HoldingView> holdings = overview.holdings() == null ? List.of() : overview.holdings();
        if (holdings.isEmpty()) return null;
        long withPnl = holdings.stream().filter(h -> h.todayPnl() != null).count();
        if (withPnl == 0) return null;

        boolean hasTrades = analyticsRepository != null && analyticsRepository.hasTradesOn(userId, today);
        if (!hasTrades) {
            if (withPnl == holdings.size()) {
                return overview.todayPnl();
            }
            // 个别标的停牌（有最新价但无日盈亏）时按已计价标的汇总（覆盖率不足 70% 则留空）
            if (withPnl * 10 >= holdings.size() * 7) {
                return holdings.stream()
                        .map(HoldingView::todayPnl)
                        .filter(Objects::nonNull)
                        .reduce(BigDecimal.ZERO, BigDecimal::add)
                        .setScale(2, RoundingMode.HALF_UP);
            }
            return null;
        }

        // 当日有调仓：反查今日各标的盘前原始份额，仅对存量共享份额核算当日价格变动
        Map<String, Long> earliestBeforeShares = new LinkedHashMap<>();
        try {
            List<TradeLogRow> recentLogs = analyticsRepository.listTradeLogs(userId, 80);
            if (recentLogs != null) {
                for (int i = recentLogs.size() - 1; i >= 0; i--) {
                    TradeLogRow t = recentLogs.get(i);
                    if (t != null && today.equals(t.tradeDate()) && t.rawCode() != null) {
                        earliestBeforeShares.putIfAbsent(t.rawCode(), Math.max(0L, t.beforeShares()));
                    }
                }
            }
        } catch (Exception ignored) {
        }

        BigDecimal sum = BigDecimal.ZERO;
        for (HoldingView h : holdings) {
            if (h.todayPnl() == null) continue;
            Long beforeShares = earliestBeforeShares.get(h.rawCode());
            if (beforeShares == null) {
                sum = sum.add(h.todayPnl());
            } else {
                long carryShares = Math.min(beforeShares, Math.max(0L, h.shares()));
                if (carryShares > 0 && h.livePrice() != null && h.prevClose() != null) {
                    sum = sum.add(h.livePrice().subtract(h.prevClose()).multiply(BigDecimal.valueOf(carryShares)));
                }
            }
        }
        return sum.setScale(2, RoundingMode.HALF_UP);
    }

    public int recordAllUsersDailySnapshots() {
        List<Long> userIds = portfolioRepository.findUserIdsWithHoldings();
        int count = 0;
        for (Long uid : userIds) {
            try {
                PortfolioOverviewView ov = portfolioService.overview(uid);
                if (recordDailySnapshot(uid, ov)) count++;
            } catch (Exception e) {
                log.debug("每日净值快照记录跳过 userId={}: {}", uid, e.getMessage());
            }
        }
        return count;
    }

    public PortfolioAnalyticsView getAnalytics(Long userId, boolean demoMode, int days) {
        if (demoMode) {
            return buildDemoAnalytics();
        }
        PortfolioOverviewView overview = portfolioService.overview(userId);
        // 页面读取不写入收盘快照。
        List<DailySnapshotRow> rawSnaps = analyticsRepository.listSnapshots(userId, days);
        List<DailySnapshotPoint> navCurve = buildNavCurve(rawSnaps);
        BigDecimal latestPortRet = navCurve.isEmpty() ? null : navCurve.get(navCurve.size() - 1).portfolioCumReturnPct();
        BigDecimal latestCsiRet = navCurve.isEmpty() ? null : navCurve.get(navCurve.size() - 1).csi300CumReturnPct();
        BigDecimal latestExcess = (latestPortRet != null && latestCsiRet != null)
                ? latestPortRet.subtract(latestCsiRet).setScale(2, RoundingMode.HALF_UP) : null;
        BigDecimal maxDd = computeMaxDrawdownPct(navCurve);

        List<PnlContributionItem> contribs = overview.holdings().stream()
                .map(h -> new PnlContributionItem(
                        h.rawCode(), h.name(), h.assetGroupLabel(),
                        h.weightPct(), h.pnl(), h.pnlPct(), h.todayPnl()))
                .sorted(Comparator.comparing(
                        (PnlContributionItem c) -> c.pnlAmount() == null ? BigDecimal.ZERO : c.pnlAmount()).reversed())
                .toList();

        List<TradeLogItem> tradeLogs = analyticsRepository.listTradeLogs(userId, 50).stream()
                .map(r -> new TradeLogItem(
                        r.id(), r.tradeDate().toString(), r.rawCode(), r.assetType(), r.name(),
                        r.actionType(), PortfolioAnalyticsDTO.labelOfAction(r.actionType()),
                        r.deltaShares(), r.beforeShares(), r.afterShares(),
                        r.refPrice(), r.estAmount(), r.beforeAvgCost(), r.afterAvgCost(),
                        r.syncSource(), r.note(),
                        r.createdAt() == null ? "" : r.createdAt().format(TIME_FMT)))
                .toList();

        List<PriceAlertView> alerts = evaluateAlertsForOverview(userId, overview);

        return new PortfolioAnalyticsView(
                navCurve.size(),
                latestPortRet,
                latestCsiRet,
                latestExcess,
                maxDd,
                navCurve,
                contribs,
                tradeLogs,
                alerts);
    }

    // ------------------------------------------------------------------
    // 3. 单标的条件预警闹钟管理与盘中巡检推送
    // ------------------------------------------------------------------

    public List<PriceAlertView> createAlert(Long userId, CreatePriceAlertRequest req) {
        if (req == null || req.rawCode() == null || !req.rawCode().trim().matches("\\d{6}")) {
            throw new IllegalArgumentException("请输入 6 位有效证券代码");
        }
        if (req.conditionType() == null || !VALID_CONDITIONS.contains(req.conditionType().trim())) {
            throw new IllegalArgumentException("不支持的预警条件类型");
        }
        String condType = req.conditionType().trim();
        BigDecimal threshold = req.thresholdValue();
        if (threshold == null) {
            if (PortfolioAnalyticsDTO.COND_RECLAIM_MA20.equals(condType)) {
                threshold = BigDecimal.ZERO;
            } else {
                throw new IllegalArgumentException("请填写有效的预警阈值");
            }
        }
        String code = req.rawCode().trim();
        String name = (req.name() == null || req.name().isBlank()) ? code : req.name().trim();
        String note = req.note() == null ? null : req.note().trim();
        if (note != null && note.length() > 200) note = note.substring(0, 200);

        analyticsRepository.insertPriceAlert(userId, code, name, condType,
                threshold.setScale(4, RoundingMode.HALF_UP), note);
        return evaluateAlertsForOverview(userId, portfolioService.overview(userId));
    }

    public void toggleAlert(Long userId, Long alertId, boolean enabled) {
        analyticsRepository.updateAlertEnabled(userId, alertId, enabled);
    }

    public void deleteAlert(Long userId, Long alertId) {
        analyticsRepository.deletePriceAlert(userId, alertId);
    }

    public int deleteTradeLog(Long userId, Long id) {
        if (id == null || id <= 0) {
            throw new IllegalArgumentException("无效的交易流水 ID");
        }
        return analyticsRepository.deleteTradeLog(userId, id);
    }

    public int deleteTradeLogs(Long userId, List<Long> ids, LocalDate tradeDate, boolean clearAll) {
        if (ids != null && !ids.isEmpty()) {
            List<Long> validIds = ids.stream()
                    .filter(id -> id != null && id > 0)
                    .distinct()
                    .toList();
            if (validIds.isEmpty()) {
                throw new IllegalArgumentException("请选择有效的交易流水记录");
            }
            return analyticsRepository.deleteTradeLogsByIds(userId, validIds);
        }
        if (tradeDate != null) {
            return analyticsRepository.deleteTradeLogsByDate(userId, tradeDate);
        }
        if (clearAll) {
            return analyticsRepository.deleteAllTradeLogs(userId);
        }
        throw new IllegalArgumentException("请指定要删除的流水 ID、日期，或显式确认清空全部流水");
    }

    /** 盘中定时巡检所有用户的条件预警，命中即推送企业微信/飞书/钉钉（同日同闹钟防重）。 */
    public int checkAndPushConditionAlerts() {
        List<PriceAlertRow> allEnabled = analyticsRepository.listAllEnabledAlerts();
        if (allEnabled.isEmpty()) return 0;

        LocalDateTime now = LocalDateTime.now(clock);
        LocalDate today = now.toLocalDate();
        Map<Long, List<PriceAlertRow>> byUser = new LinkedHashMap<>();
        for (PriceAlertRow r : allEnabled) {
            if (today.equals(r.lastTriggeredDate())) continue;
            byUser.computeIfAbsent(r.userId(), k -> new ArrayList<>()).add(r);
        }

        int pushedUsers = 0;
        for (Map.Entry<Long, List<PriceAlertRow>> entry : byUser.entrySet()) {
            Long userId = entry.getKey();
            try {
                PortfolioOverviewView ov = portfolioService.overview(userId);
                List<PriceAlertView> evaluated = evaluateAlertRowsWithExtraQuotes(entry.getValue(), ov);
                List<PriceAlertView> triggered = evaluated.stream().filter(PriceAlertView::currentlyTriggered).toList();
                if (triggered.isEmpty()) continue;

                AccountRow acc = portfolioRepository.findAccount(userId).orElse(null);
                // 严格尊重用户持仓总推送开关：关闭总开关时不再外推条件预警
                if (acc == null || !acc.pushEnabled()) continue;
                List<PushChannel> channels = resolveChannels(userId, acc.pushChannelIdsJson());
                if (channels.isEmpty()) continue;

                // 按单条 alertId + channelId 独立 CAS 幂等，避免并发或同日新增命中导致旧预警被二次推送
                boolean anyUserSent = false;
                for (PriceAlertView t : triggered) {
                    String title = "⏰【持仓条件预警触发】" + t.name() + "（" + t.rawCode() + "）";
                    StringBuilder md = new StringBuilder("### 个人持仓单标的条件预警触发\n\n");
                    md.append("- **").append(t.name()).append("（").append(t.rawCode()).append("）**：")
                            .append(t.conditionLabel()).append(" **").append(t.thresholdValue().stripTrailingZeros().toPlainString())
                            .append("** → ").append(t.statusText());
                    if (t.note() != null && !t.note().isBlank()) {
                        md.append("（备注：").append(t.note()).append("）");
                    }
                    md.append("\n\n> ").append(PortfolioDTO.DISCLAIMER);

                    Report virtualReport = new Report();
                    virtualReport.setId(0L);
                    virtualReport.setEdition("portfolio_price_alert");
                    virtualReport.setReportDate(today);
                    virtualReport.setDisplayTime(now.toLocalTime().withSecond(0).withNano(0));
                    virtualReport.setTitle(title);
                    virtualReport.setSummary(title);
                    virtualReport.setContent(md.toString());
                    virtualReport.setCreatedAt(now);

                    int ok = 0;
                    for (PushChannel ch : channels) {
                        Long logId = null;
                        if (pushLogService != null) {
                            String dispatchKey = "pf-alert:" + today + ":" + userId + ":" + t.id() + ":" + ch.getId();
                            logId = pushLogService.claimScheduled(
                                    userId, null, ch.getId(), ch.getChannelType(), dispatchKey);
                            if (logId == null) continue;
                        }
                        try {
                            pushDispatcher.sendOne(ch, virtualReport);
                            if (pushLogService != null && logId != null) pushLogService.markSuccess(logId);
                            ok++;
                        } catch (Exception e) {
                            if (pushLogService != null && logId != null) pushLogService.markFailed(logId, e.getMessage());
                        }
                    }
                    if (ok > 0) {
                        analyticsRepository.markAlertTriggered(t.id(), today);
                        anyUserSent = true;
                    }
                }
                if (anyUserSent) {
                    pushedUsers++;
                }
            } catch (Exception e) {
                log.debug("条件预警巡检跳过 userId={}: {}", userId, e.getMessage());
            }
        }
        return pushedUsers;
    }

    // ------------------------------------------------------------------
    // 4. 零外呼 What-If 调仓沙盘推演
    // ------------------------------------------------------------------

    public WhatIfComparisonView simulateWhatIf(Long userId, boolean demoMode, WhatIfRequest req) {
        PortfolioOverviewView beforeOv = demoMode ? portfolioService.demoOverview() : portfolioService.overview(userId);
        List<WhatIfAdjustment> adjs = (req == null || req.adjustments() == null) ? List.of() : req.adjustments();

        // 当前持仓拷贝
        Map<String, SimHolding> simMap = new LinkedHashMap<>();
        for (HoldingView h : beforeOv.holdings()) {
            BigDecimal price = (h.livePrice() != null && h.livePrice().signum() > 0) ? h.livePrice() : h.avgCost();
            simMap.put(h.rawCode(), new SimHolding(
                    h.rawCode(), h.name(), h.assetGroup(), h.shares(), price, h.marketValue()));
        }

        BigDecimal beforeCash = beforeOv.cashBalance() == null ? BigDecimal.ZERO : beforeOv.cashBalance();
        BigDecimal afterCash = beforeCash;

        for (WhatIfAdjustment adj : adjs) {
            if (adj == null || adj.rawCode() == null || adj.rawCode().isBlank()) continue;
            String code = adj.rawCode().trim();
            SimHolding existing = simMap.get(code);
            if (existing != null) {
                BigDecimal deltaAmt;
                long nextShares;
                if (adj.deltaShares() != null && adj.deltaShares() != 0) {
                    long clampedDelta = Math.max(-existing.shares, adj.deltaShares());
                    nextShares = existing.shares + clampedDelta;
                    deltaAmt = existing.price.multiply(BigDecimal.valueOf(clampedDelta));
                } else if (adj.deltaAmountYuan() != null && adj.deltaAmountYuan().signum() != 0) {
                    BigDecimal rawDelta = adj.deltaAmountYuan();
                    BigDecimal nextMv = existing.marketValue.add(rawDelta).max(BigDecimal.ZERO);
                    deltaAmt = nextMv.subtract(existing.marketValue);
                    nextShares = existing.price.signum() > 0
                            ? nextMv.divide(existing.price, 0, RoundingMode.HALF_UP).longValue()
                            : existing.shares;
                } else {
                    continue;
                }
                BigDecimal nextMv = existing.marketValue.add(deltaAmt).max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
                afterCash = afterCash.subtract(deltaAmt).max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
                if (nextShares <= 0 || nextMv.signum() <= 0) {
                    simMap.remove(code);
                } else {
                    simMap.put(code, new SimHolding(code, existing.name, existing.assetGroup, nextShares, existing.price, nextMv));
                }
            } else if (adj.deltaAmountYuan() != null && adj.deltaAmountYuan().signum() > 0) {
                // 模拟新买入一只未持有 ETF（如红利低波/沪深300/黄金）
                String name = (adj.name() != null && !adj.name().isBlank()) ? adj.name().trim() : ("拟新增 " + code);
                String group = (adj.assetGroup() != null && !adj.assetGroup().isBlank())
                        ? adj.assetGroup().trim()
                        : TonghuashunHoldingsParser.inferAssetGroup("ETF", code, name);
                BigDecimal buyAmt = adj.deltaAmountYuan().setScale(2, RoundingMode.HALF_UP);
                afterCash = afterCash.subtract(buyAmt).max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
                simMap.put(code, new SimHolding(code, name, group, 1000L, BigDecimal.ONE, buyAmt));
            }
        }

        // 加载本地 60 日日线计算调仓前后高相关对数（零外呼）
        Set<String> allCodes = new LinkedHashSet<>();
        beforeOv.holdings().forEach(h -> allCodes.add(h.rawCode()));
        allCodes.addAll(simMap.keySet());
        Map<String, List<PricePositionCalculator.Bar>> localBars = loadLocalBarsForCorrelation(allCodes);

        WhatIfSnapshotSummary beforeSum = summarizeSim(
                beforeOv.holdings().stream().map(h -> new SimHolding(h.rawCode(), h.name(), h.assetGroup(), h.shares(),
                        h.livePrice() != null ? h.livePrice() : h.avgCost(), h.marketValue())).toList(),
                beforeCash, beforeOv.health() == null ? 0 : beforeOv.health().score(), localBars);

        List<SimHolding> afterHoldings = List.copyOf(simMap.values());
        int afterHealth = estimateHealthScore(afterHoldings, afterCash, beforeOv.account());
        WhatIfSnapshotSummary afterSum = summarizeSim(afterHoldings, afterCash, afterHealth, localBars);

        List<WhatIfGroupShift> shifts = computeGroupShifts(
                beforeOv.holdings().stream().map(h -> new SimHolding(h.rawCode(), h.name(), h.assetGroup(), h.shares(), BigDecimal.ONE, h.marketValue())).toList(),
                beforeCash, afterHoldings, afterCash);

        List<String> notes = buildWhatIfNotes(beforeSum, afterSum, shifts);
        return new WhatIfComparisonView(
                beforeSum,
                afterSum,
                afterSum.healthScore() - beforeSum.healthScore(),
                afterSum.cashBalance().subtract(beforeSum.cashBalance()).setScale(2, RoundingMode.HALF_UP),
                shifts,
                notes);
    }

    private record SimHolding(String code, String name, String assetGroup, long shares, BigDecimal price, BigDecimal marketValue) {}

    private WhatIfSnapshotSummary summarizeSim(
            List<SimHolding> holdings, BigDecimal cash, int healthScore,
            Map<String, List<PricePositionCalculator.Bar>> bars) {
        BigDecimal mv = holdings.stream().map(SimHolding::marketValue).reduce(BigDecimal.ZERO, BigDecimal::add).setScale(2, RoundingMode.HALF_UP);
        BigDecimal total = mv.add(cash).setScale(2, RoundingMode.HALF_UP);
        BigDecimal posRatio = total.signum() > 0 ? mv.multiply(HUNDRED).divide(total, 1, RoundingMode.HALF_UP) : BigDecimal.ZERO;

        BigDecimal maxSinglePct = BigDecimal.ZERO;
        String topName = "--";
        BigDecimal growth = BigDecimal.ZERO, defense = cash, balanced = BigDecimal.ZERO;
        Set<String> growthGroups = Set.of("technology", "chinext", "manufacturing", "overseas");
        Set<String> defGroups = Set.of("dividend", "gold", "bond", "cash");

        for (SimHolding h : holdings) {
            BigDecimal w = total.signum() > 0 ? h.marketValue().multiply(HUNDRED).divide(total, 1, RoundingMode.HALF_UP) : BigDecimal.ZERO;
            if (w.compareTo(maxSinglePct) > 0) {
                maxSinglePct = w;
                topName = h.name();
            }
            if (growthGroups.contains(h.assetGroup())) growth = growth.add(h.marketValue());
            else if (defGroups.contains(h.assetGroup())) defense = defense.add(h.marketValue());
            else balanced = balanced.add(h.marketValue());
        }

        BigDecimal gPct = total.signum() > 0 ? growth.multiply(HUNDRED).divide(total, 1, RoundingMode.HALF_UP) : BigDecimal.ZERO;
        BigDecimal dPct = total.signum() > 0 ? defense.multiply(HUNDRED).divide(total, 1, RoundingMode.HALF_UP) : BigDecimal.ZERO;
        BigDecimal bPct = HUNDRED.subtract(gPct).subtract(dPct).max(BigDecimal.ZERO).setScale(1, RoundingMode.HALF_UP);
        String styleLabel = gPct.compareTo(new BigDecimal("65")) >= 0 ? "高弹性进攻型"
                : gPct.compareTo(new BigDecimal("45")) >= 0 ? "偏成长进取型"
                : dPct.compareTo(new BigDecimal("50")) >= 0 ? "稳健防守型" : "攻守均衡型";

        // 统计 >= 0.75 高相关对数
        List<HoldingView> pseudo = holdings.stream()
                .map(h -> new HoldingView(null, h.code(), h.code(), "ETF", "SH", h.name(), h.assetGroup(),
                        PortfolioDTO.labelOfGroup(h.assetGroup()), h.shares(), h.shares(), h.price(),
                        h.marketValue(), h.price(), h.price(), BigDecimal.ZERO, null, null,
                        h.marketValue(), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                        BigDecimal.ZERO, null, null, null, null))
                .toList();
        var corr = PortfolioDeepDiagnosis.computeCorrelations(pseudo, bars, 60);
        int highCorr = (int) corr.pairs().stream().filter(p -> "HIGH".equals(p.riskLevel())).count();

        return new WhatIfSnapshotSummary(
                total, mv, cash, posRatio, holdings.size(), healthScore,
                maxSinglePct, topName, new StyleExposureView(gPct, dPct, bPct, styleLabel), highCorr);
    }

    private static int estimateHealthScore(List<SimHolding> holdings, BigDecimal cash, PortfolioDTO.AccountSettingsView acc) {
        if (holdings.isEmpty()) return 60;
        BigDecimal mv = holdings.stream().map(SimHolding::marketValue).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal total = mv.add(cash);
        if (total.signum() <= 0) return 60;
        BigDecimal maxSingleLimit = acc != null && acc.maxSingleWeightPct() != null ? acc.maxSingleWeightPct() : new BigDecimal("25");
        BigDecimal maxGroupLimit = acc != null && acc.maxGroupWeightPct() != null ? acc.maxGroupWeightPct() : new BigDecimal("40");

        int score = 92;
        Map<String, BigDecimal> byGroup = new HashMap<>();
        for (SimHolding h : holdings) {
            BigDecimal w = h.marketValue().multiply(HUNDRED).divide(total, 2, RoundingMode.HALF_UP);
            if (w.compareTo(maxSingleLimit) > 0) score -= 8;
            byGroup.merge(h.assetGroup(), w, BigDecimal::add);
        }
        for (BigDecimal gw : byGroup.values()) {
            if (gw.compareTo(maxGroupLimit) > 0) score -= 10;
        }
        if (byGroup.size() >= 4) score += 6;
        else if (byGroup.size() <= 2) score -= 10;
        return Math.max(30, Math.min(100, score));
    }

    private static List<WhatIfGroupShift> computeGroupShifts(
            List<SimHolding> beforeH, BigDecimal beforeCash, List<SimHolding> afterH, BigDecimal afterCash) {
        Map<String, BigDecimal> bMap = groupPctMap(beforeH, beforeCash);
        Map<String, BigDecimal> aMap = groupPctMap(afterH, afterCash);
        Set<String> keys = new LinkedHashSet<>();
        keys.addAll(bMap.keySet());
        keys.addAll(aMap.keySet());
        List<WhatIfGroupShift> out = new ArrayList<>();
        for (String k : keys) {
            BigDecimal bp = bMap.getOrDefault(k, BigDecimal.ZERO);
            BigDecimal ap = aMap.getOrDefault(k, BigDecimal.ZERO);
            out.add(new WhatIfGroupShift(k, PortfolioDTO.labelOfGroup(k), bp, ap, ap.subtract(bp).setScale(1, RoundingMode.HALF_UP)));
        }
        out.sort(Comparator.comparing((WhatIfGroupShift s) -> s.afterPct()).reversed());
        return out;
    }

    private static Map<String, BigDecimal> groupPctMap(List<SimHolding> hs, BigDecimal cash) {
        BigDecimal mv = hs.stream().map(SimHolding::marketValue).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal total = mv.add(cash);
        Map<String, BigDecimal> raw = new LinkedHashMap<>();
        for (SimHolding h : hs) raw.merge(h.assetGroup(), h.marketValue(), BigDecimal::add);
        if (cash.signum() > 0) raw.put("cash", cash);
        Map<String, BigDecimal> pct = new LinkedHashMap<>();
        if (total.signum() > 0) {
            raw.forEach((k, v) -> pct.put(k, v.multiply(HUNDRED).divide(total, 1, RoundingMode.HALF_UP)));
        }
        return pct;
    }

    private static List<String> buildWhatIfNotes(WhatIfSnapshotSummary b, WhatIfSnapshotSummary a, List<WhatIfGroupShift> shifts) {
        List<String> notes = new ArrayList<>();
        int ds = a.healthScore() - b.healthScore();
        if (ds > 0) notes.add("模拟调仓后组合健康分预计提升 +" + ds + " 分（" + b.healthScore() + " → " + a.healthScore() + "），分散度有所改善。");
        else if (ds < 0) notes.add("模拟调仓后组合健康分下降 " + ds + " 分（" + b.healthScore() + " → " + a.healthScore() + "），需留意集中度升高。");
        else notes.add("模拟调仓后组合健康分保持平稳（" + a.healthScore() + " 分）。");

        notes.add(String.format("攻守风格由「%s（成长 %s%% / 防守 %s%%）」调整为「%s（成长 %s%% / 防守 %s%%）」。",
                b.styleExposure().styleLabel(), b.styleExposure().growthPct(), b.styleExposure().defensePct(),
                a.styleExposure().styleLabel(), a.styleExposure().growthPct(), a.styleExposure().defensePct()));

        if (a.highCorrelationPairCount() < b.highCorrelationPairCount()) {
            notes.add("高共振持仓对（相关系数 ≥ 0.75）从 " + b.highCorrelationPairCount() + " 对降至 " + a.highCorrelationPairCount() + " 对，有效降低了同涨同跌风险。");
        } else if (a.highCorrelationPairCount() > b.highCorrelationPairCount()) {
            notes.add("提示：高共振持仓对增加至 " + a.highCorrelationPairCount() + " 对，建议留意同赛道叠加波动。");
        }
        return notes;
    }

    // ------------------------------------------------------------------
    // 辅助工具方法
    // ------------------------------------------------------------------

    /** 按可核算日的估算盈亏复利累计，调仓日或数据断点后重新建基线。 */
    static List<DailySnapshotPoint> buildNavCurve(List<DailySnapshotRow> rows) {
        if (rows == null || rows.isEmpty()) return List.of();
        // 排除旧版本周末误写。缺失收益、交易日断档后，仅展示最近连续可核算区间。
        List<DailySnapshotRow> trading = rows.stream()
                .filter(r -> ChinaTradingCalendar.isTradingDay(r.tradeDate()))
                .sorted(Comparator.comparing(DailySnapshotRow::tradeDate)).toList();
        if (trading.isEmpty()) return List.of();
        int start = 0;
        for (int i = 1; i < trading.size(); i++) {
            DailySnapshotRow row = trading.get(i);
            if (row.dayPnl() == null || !trading.get(i-1).tradeDate().equals(
                    ChinaTradingCalendar.previousTradingDay(row.tradeDate()))) start = i;
        }
        rows = trading.subList(start, trading.size());
        // 首日无基准时从首个共同有效日重新对齐。若全段无基准，仍展示组合曲线。
        for (int i = 0; i < rows.size(); i++) {
            BigDecimal price = rows.get(i).benchmarkCsi300Close();
            if (price != null && price.signum() > 0) {
                rows = rows.subList(i, rows.size());
                break;
            }
        }
        BigDecimal baseCsi = rows.get(0).benchmarkCsi300Close();
        List<DailySnapshotPoint> out = new ArrayList<>(rows.size());
        double nav = 1.0;
        for (int i = 0; i < rows.size(); i++) {
            DailySnapshotRow r = rows.get(i);
            if (i > 0) {
                double dailyRet = computeTimeWeightedDailyReturn(r);
                nav = nav * (1.0 + dailyRet);
            }
            BigDecimal portRet = BigDecimal.valueOf((nav - 1.0) * 100.0).setScale(2, RoundingMode.HALF_UP);
            BigDecimal csiRet = (baseCsi != null && baseCsi.signum() > 0 && r.benchmarkCsi300Close() != null && r.benchmarkCsi300Close().signum() > 0)
                    ? r.benchmarkCsi300Close().subtract(baseCsi).multiply(HUNDRED).divide(baseCsi, 2, RoundingMode.HALF_UP)
                    : null;
            BigDecimal excess = csiRet == null ? null : portRet.subtract(csiRet).setScale(2, RoundingMode.HALF_UP);
            out.add(new DailySnapshotPoint(
                    r.tradeDate().toString(), r.totalAssets(), r.marketValue(), r.cashBalance(),
                    r.totalCost(), r.totalPnl(), r.totalPnlPct(), r.dayPnl(),
                    portRet, csiRet, excess, r.holdingsCount(), r.healthScore()));
        }
        return out;
    }

    private static double computeTimeWeightedDailyReturn(DailySnapshotRow curr) {
        BigDecimal currAssets = curr.totalAssets();
        BigDecimal dayPnl = curr.dayPnl();
        if (currAssets != null && currAssets.signum() > 0 && dayPnl != null) {
            BigDecimal effectiveBase = currAssets.subtract(dayPnl);
            if (effectiveBase.signum() > 0) {
                double r = dayPnl.doubleValue() / effectiveBase.doubleValue();
                // 防止异常数据造成单日极端畸变（A 股 ETF/个股单日组合波动极难超过 ±25%）
                return Math.max(-0.25, Math.min(0.25, r));
            }
        }
        return 0.0;
    }

    static BigDecimal computeMaxDrawdownPct(List<DailySnapshotPoint> curve) {
        if (curve == null || curve.size() < 2) return BigDecimal.ZERO;
        BigDecimal peak = BigDecimal.ZERO;
        BigDecimal maxDd = BigDecimal.ZERO;
        for (DailySnapshotPoint p : curve) {
            BigDecimal nav = HUNDRED.add(p.portfolioCumReturnPct() == null ? BigDecimal.ZERO : p.portfolioCumReturnPct());
            if (nav.compareTo(peak) > 0) peak = nav;
            if (peak.signum() > 0) {
                BigDecimal dd = peak.subtract(nav).multiply(HUNDRED).divide(peak, 2, RoundingMode.HALF_UP);
                if (dd.compareTo(maxDd) > 0) maxDd = dd;
            }
        }
        return maxDd.negate();
    }

    private List<PriceAlertView> evaluateAlertsForOverview(Long userId, PortfolioOverviewView overview) {
        return evaluateAlertRowsWithExtraQuotes(analyticsRepository.listPriceAlerts(userId), overview);
    }

    private List<PriceAlertView> evaluateAlertRowsWithExtraQuotes(List<PriceAlertRow> rows, PortfolioOverviewView overview) {
        if (rows == null || rows.isEmpty()) return List.of();
        Set<String> held = new LinkedHashSet<>();
        if (overview != null && overview.holdings() != null) {
            for (HoldingView h : overview.holdings()) held.add(h.rawCode());
        }
        List<String> extraSymbols = new ArrayList<>();
        for (PriceAlertRow r : rows) {
            if (!held.contains(r.rawCode()) && r.rawCode() != null && r.rawCode().matches("\\d{6}")) {
                String m = InstrumentCode.guessMarket(r.rawCode());
                if (m != null) extraSymbols.add(m.toLowerCase(Locale.ROOT) + r.rawCode());
            }
        }
        Map<String, MarketDataClient.EtfQuote> extraQuotes = Map.of();
        if (!extraSymbols.isEmpty() && altQuoteSource != null) {
            try {
                extraQuotes = altQuoteSource.fetchTencentQuotesBySymbols(extraSymbols);
            } catch (Exception e) {
                log.debug("未持仓自选预警批量行情跳过：{}", e.getMessage());
            }
        }
        Set<String> ma20Codes = new LinkedHashSet<>();
        for (PriceAlertRow r : rows) {
            if (PortfolioAnalyticsDTO.COND_RECLAIM_MA20.equals(r.conditionType())
                    && r.rawCode() != null && r.rawCode().matches("\\d{6}")) {
                ma20Codes.add(r.rawCode());
            }
        }
        Map<String, List<PricePositionCalculator.Bar>> ma20Bars = ma20Codes.isEmpty()
                ? Map.of() : loadLocalBarsForCorrelation(ma20Codes);
        return evaluateAlertRows(rows, overview, extraQuotes, ma20Bars, LocalDate.now(clock));
    }

    static List<PriceAlertView> evaluateAlertRows(List<PriceAlertRow> rows, PortfolioOverviewView overview) {
        return evaluateAlertRows(rows, overview, Map.of(), Map.of(), LocalDate.now(SHANGHAI));
    }

    static List<PriceAlertView> evaluateAlertRows(
            List<PriceAlertRow> rows,
            PortfolioOverviewView overview,
            Map<String, MarketDataClient.EtfQuote> extraQuotesByCodeOrSymbol) {
        return evaluateAlertRows(rows, overview, extraQuotesByCodeOrSymbol, Map.of(), LocalDate.now(SHANGHAI));
    }

    static List<PriceAlertView> evaluateAlertRows(
            List<PriceAlertRow> rows,
            PortfolioOverviewView overview,
            Map<String, MarketDataClient.EtfQuote> extraQuotesByCodeOrSymbol,
            Map<String, List<PricePositionCalculator.Bar>> barsByRawCode,
            LocalDate today) {
        Map<String, HoldingView> byCode = new HashMap<>();
        if (overview != null && overview.holdings() != null) {
            for (HoldingView h : overview.holdings()) byCode.put(h.rawCode(), h);
        }
        Map<String, MarketDataClient.EtfQuote> extraByCode = new HashMap<>();
        if (extraQuotesByCodeOrSymbol != null) {
            extraQuotesByCodeOrSymbol.forEach((k, v) -> {
                if (k == null || v == null) return;
                extraByCode.put(k, v);
                String digits = k.replaceAll("\\D", "");
                if (digits.length() == 6) extraByCode.put(digits, v);
            });
        }
        List<PriceAlertView> out = new ArrayList<>();
        for (PriceAlertRow r : rows) {
            HoldingView h = byCode.get(r.rawCode());
            BigDecimal curVal = null;
            boolean triggered = false;
            String status = "监控中";

            if (PortfolioAnalyticsDTO.COND_RECLAIM_MA20.equals(r.conditionType())) {
                BigDecimal live = h != null ? h.livePrice()
                        : (extraByCode.get(r.rawCode()) != null ? extraByCode.get(r.rawCode()).price() : null);
                List<PricePositionCalculator.Bar> bars = barsByRawCode == null
                        ? List.of() : barsByRawCode.getOrDefault(r.rawCode(), List.of());
                Ma20ReclaimCheck chk = evaluateMa20Reclaim(live, bars, today, r.thresholdValue());
                if (chk != null) {
                    curVal = chk.distPct();
                    triggered = chk.reclaimed();
                    String distStr = (chk.distPct().signum() >= 0 ? "+" : "") + chk.distPct().setScale(2, RoundingMode.HALF_UP) + "%";
                    String maStr = chk.ma20().setScale(3, RoundingMode.HALF_UP).toPlainString();
                    String liveStr = live.setScale(3, RoundingMode.HALF_UP).toPlainString();
                    if (triggered) {
                        status = "已站回 MA20 企稳！现价 " + liveStr + "（MA20 " + maStr + "，偏离 " + distStr + "）";
                    } else if (chk.distPct().signum() < 0) {
                        status = "均线下方等待中 · 现价 " + liveStr + " vs MA20 " + maStr + "（" + distStr + "）";
                    } else {
                        status = "已位于 MA20 上方 · 现价 " + liveStr + " vs MA20 " + maStr + "（" + distStr + "）";
                    }
                } else {
                    status = "待补近 20 日行情以计算 MA20";
                }
            } else if (h != null) {
                HoldingDiagnosisView d = h.diagnosis();
                switch (r.conditionType()) {
                    case PortfolioAnalyticsDTO.COND_PRICE_BELOW -> {
                        curVal = h.livePrice();
                        triggered = curVal != null && curVal.compareTo(r.thresholdValue()) <= 0;
                    }
                    case PortfolioAnalyticsDTO.COND_PRICE_ABOVE -> {
                        curVal = h.livePrice();
                        triggered = curVal != null && curVal.compareTo(r.thresholdValue()) >= 0;
                    }
                    case PortfolioAnalyticsDTO.COND_PE_PCT_BELOW -> {
                        curVal = d == null ? null : d.pePercentile();
                        triggered = curVal != null && curVal.compareTo(r.thresholdValue()) <= 0;
                    }
                    case PortfolioAnalyticsDTO.COND_PREMIUM_BELOW -> {
                        curVal = h.premiumRatePct();
                        triggered = curVal != null && curVal.compareTo(r.thresholdValue()) <= 0;
                    }
                    case PortfolioAnalyticsDTO.COND_PREMIUM_ABOVE -> {
                        curVal = h.premiumRatePct();
                        triggered = curVal != null && curVal.compareTo(r.thresholdValue()) >= 0;
                    }
                    case PortfolioAnalyticsDTO.COND_PNL_PCT_BELOW -> {
                        curVal = h.pnlPct();
                        triggered = curVal != null && curVal.compareTo(r.thresholdValue()) <= 0;
                    }
                    case PortfolioAnalyticsDTO.COND_PNL_PCT_ABOVE -> {
                        curVal = h.pnlPct();
                        triggered = curVal != null && curVal.compareTo(r.thresholdValue()) >= 0;
                    }
                    default -> {}
                }
                if (curVal != null) {
                    status = (triggered ? "已触发！当前 " : "当前 ") + curVal.setScale(2, RoundingMode.HALF_UP);
                } else {
                    status = "待补指标数据";
                }
            } else {
                // 未持仓自选标的：支持实时现价与 ETF IOPV 溢价提醒（打通“看中自选 -> 跌到位叫我”闭环）
                MarketDataClient.EtfQuote q = extraByCode.get(r.rawCode());
                if (q != null) {
                    switch (r.conditionType()) {
                        case PortfolioAnalyticsDTO.COND_PRICE_BELOW -> {
                            curVal = q.price();
                            triggered = curVal != null && curVal.compareTo(r.thresholdValue()) <= 0;
                        }
                        case PortfolioAnalyticsDTO.COND_PRICE_ABOVE -> {
                            curVal = q.price();
                            triggered = curVal != null && curVal.compareTo(r.thresholdValue()) >= 0;
                        }
                        case PortfolioAnalyticsDTO.COND_PREMIUM_BELOW -> {
                            curVal = q.premiumRatePct();
                            triggered = curVal != null && curVal.compareTo(r.thresholdValue()) <= 0;
                        }
                        case PortfolioAnalyticsDTO.COND_PREMIUM_ABOVE -> {
                            curVal = q.premiumRatePct();
                            triggered = curVal != null && curVal.compareTo(r.thresholdValue()) >= 0;
                        }
                        default -> {}
                    }
                    if (curVal != null) {
                        status = (triggered ? "已触发！自选现值 " : "自选盯盘中 · 当前 ") + curVal.setScale(3, RoundingMode.HALF_UP);
                    } else {
                        status = "自选标的暂不支持该浮盈亏指标";
                    }
                } else {
                    status = "自选盯盘待刷新行情";
                }
            }

            out.add(new PriceAlertView(
                    r.id(), r.rawCode(), r.name(), r.conditionType(),
                    PortfolioAnalyticsDTO.labelOfCondition(r.conditionType()),
                    r.thresholdValue(), r.note(), r.enabled(),
                    r.lastTriggeredDate() == null ? null : r.lastTriggeredDate().toString(),
                    r.triggeredCount(), curVal, r.enabled() && triggered, status));
        }
        return out;
    }

    record Ma20ReclaimCheck(BigDecimal ma20, BigDecimal distPct, boolean prevBelowMa20, boolean reclaimed) {}

    /**
     * 纯函数判定「重新站上 20 日均线（MA20）右侧企稳信号」：
     * 仅当昨日收盘仍在昨日 MA20 下方、且今日现价相对最新 MA20 偏离 >= {@code minBufferPct}% 时触发，
     * 避免已长期处于均线上方的标的误报。
     */
    static Ma20ReclaimCheck evaluateMa20Reclaim(
            BigDecimal livePrice,
            List<PricePositionCalculator.Bar> barsAsc,
            LocalDate today,
            BigDecimal minBufferPct) {
        if (livePrice == null || livePrice.signum() <= 0 || barsAsc == null || barsAsc.size() < 20) {
            return null;
        }
        List<PricePositionCalculator.Bar> valid = barsAsc.stream()
                .filter(b -> b != null && b.date() != null && b.close() != null && b.close().signum() > 0)
                .sorted(Comparator.comparing(PricePositionCalculator.Bar::date))
                .toList();
        if (valid.size() < 20) return null;

        LocalDate refToday = today == null ? LocalDate.now(SHANGHAI) : today;
        List<PricePositionCalculator.Bar> prevClosed = valid.stream()
                .filter(b -> b.date().isBefore(refToday))
                .toList();
        // 若本地最后一根就是今日收盘，回退到去掉最后一根作为昨日收盘序列
        if (prevClosed.size() < 20) {
            if (valid.size() >= 21) {
                prevClosed = valid.subList(0, valid.size() - 1);
            } else {
                prevClosed = valid;
            }
        }
        if (prevClosed.size() < 20) return null;

        BigDecimal prevSum = BigDecimal.ZERO;
        int n = prevClosed.size();
        for (int i = n - 20; i < n; i++) {
            prevSum = prevSum.add(prevClosed.get(i).close());
        }
        BigDecimal prevMa20 = prevSum.divide(BigDecimal.valueOf(20), 6, RoundingMode.HALF_UP);
        BigDecimal prevClose = prevClosed.get(n - 1).close();
        boolean prevBelow = prevClose.compareTo(prevMa20) < 0;

        // 今日动态 MA20 = 过去 19 个已收盘日 + 今日最新现价
        BigDecimal curSum = livePrice;
        for (int i = n - 19; i < n; i++) {
            curSum = curSum.add(prevClosed.get(i).close());
        }
        BigDecimal curMa20 = curSum.divide(BigDecimal.valueOf(20), 6, RoundingMode.HALF_UP);
        if (curMa20.signum() <= 0) return null;

        BigDecimal distPct = livePrice.subtract(curMa20)
                .multiply(HUNDRED)
                .divide(curMa20, 2, RoundingMode.HALF_UP);
        BigDecimal buffer = minBufferPct == null ? BigDecimal.ZERO : minBufferPct;
        boolean reclaimed = prevBelow && distPct.compareTo(buffer) >= 0;
        return new Ma20ReclaimCheck(curMa20.setScale(4, RoundingMode.HALF_UP), distPct, prevBelow, reclaimed);
    }

    BigDecimal fetchCsi300Price(LocalDate today) {
        try {
            Map<String, MarketDataClient.EtfQuote> q = altQuoteSource.fetchTencentQuotesBySymbols(List.of("sh510300"));
            MarketDataClient.EtfQuote csi = q.get("510300");
            if (csi != null && csi.quoteTime() != null && csi.quoteTime().toLocalDate().equals(today)
                    && csi.quoteTime().getHour() >= 15 && csi.price() != null && csi.price().signum() > 0) {
                return csi.price().setScale(4, RoundingMode.HALF_UP);
            }
        } catch (Exception ignored) {}
        try {
            List<EtfPriceHistory> hist = etfPriceHistoryService.latestBatch(List.of("510300"), today.minusDays(20), EtfPriceHistoryService.QFQ);
            if (hist != null && !hist.isEmpty()) {
                return hist.stream().filter(h -> today.equals(h.getTradeDate()) && h.getClose() != null
                        && h.getClose().signum() > 0).map(EtfPriceHistory::getClose).findFirst().orElse(null);
            }
        } catch (Exception ignored) {}
        return null;
    }

    private Map<String, List<PricePositionCalculator.Bar>> loadLocalBarsForCorrelation(Set<String> codes) {
        Map<String, List<PricePositionCalculator.Bar>> out = new HashMap<>();
        if (codes == null || codes.isEmpty()) return out;
        LocalDate from = LocalDate.now(clock).minusDays(140);

        // 1. etf_price_history
        try {
            Map<String, List<EtfPriceSeriesSelector.Point>> pts = new HashMap<>();
            for (EtfPriceHistory row : etfPriceHistoryService.latestBatch(List.copyOf(codes), from, EtfPriceHistoryService.QFQ)) {
                pts.computeIfAbsent(row.getFundCode(), k -> new ArrayList<>())
                        .add(new EtfPriceSeriesSelector.Point(row.getTradeDate(), row.getClose(), row.getSource(), row.getAdjustmentType()));
            }
            pts.forEach((c, p) -> {
                List<PricePositionCalculator.Bar> sel = EtfPriceSeriesSelector.select(p, 100);
                if (sel.size() >= 20) out.put(c, sel);
            });
        } catch (Exception ignored) {}

        // 2. market_quotes_kline_daily（新鲜度优先，不混源）
        if (marketQuotesKlineRepository != null) {
            try {
                Map<String, String> symToCode = new LinkedHashMap<>();
                for (String code : codes) {
                    if (code != null && code.matches("\\d{6}")) {
                        String m = InstrumentCode.guessMarket(code);
                        if (m != null) symToCode.put(m.toLowerCase(Locale.ROOT) + code, code);
                    }
                }
                if (!symToCode.isEmpty()) {
                    Map<String, List<GlobalBenchmarkKlineRepository.DailyBarRow>> persisted =
                            marketQuotesKlineRepository.findFromBatchAsc(symToCode.keySet(), from);
                    persisted.forEach((sym, rows) -> {
                        String code = symToCode.get(sym);
                        if (code == null || rows == null || rows.size() < 20) return;
                        List<PricePositionCalculator.Bar> cand = rows.stream()
                                .filter(r -> r.tradeDate() != null && r.closePrice() != null && r.closePrice().signum() > 0)
                                .map(r -> new PricePositionCalculator.Bar(r.tradeDate(), r.closePrice()))
                                .toList();
                        if (cand.size() < 20) return;
                        List<PricePositionCalculator.Bar> curr = out.get(code);
                        LocalDate currLast = (curr == null || curr.isEmpty()) ? null : curr.get(curr.size() - 1).date();
                        LocalDate candLast = cand.get(cand.size() - 1).date();
                        if (EtfPriceSeriesSelector.preferCandidate(candLast, cand.size(), currLast, curr == null ? 0 : curr.size())) {
                            out.put(code, cand);
                        }
                    });
                }
            } catch (Exception ignored) {}
        }

        // 3. md_price_daily 兜底（同样按新鲜度优先）
        if (warehouseRepository != null) {
            for (String code : codes) {
                try {
                    List<WarehouseRows.PriceBar> bars = warehouseRepository.latestPrices("ETF:" + code, "QFQ", 100);
                    if (bars.size() < 20) bars = warehouseRepository.latestPrices("STOCK:" + code, "QFQ", 100);
                    if (bars.size() >= 20) {
                        List<PricePositionCalculator.Bar> cand = bars.stream()
                                .filter(b -> b.tradeDate() != null && b.closePrice() != null && b.closePrice().signum() > 0)
                                .map(b -> new PricePositionCalculator.Bar(b.tradeDate(), b.closePrice()))
                                .toList();
                        if (cand.size() < 20) continue;
                        List<PricePositionCalculator.Bar> curr = out.get(code);
                        LocalDate currLast = (curr == null || curr.isEmpty()) ? null : curr.get(curr.size() - 1).date();
                        LocalDate candLast = cand.get(cand.size() - 1).date();
                        if (EtfPriceSeriesSelector.preferCandidate(candLast, cand.size(), currLast, curr == null ? 0 : curr.size())) {
                            out.put(code, cand);
                        }
                    }
                } catch (Exception ignored) {}
            }
        }
        return out;
    }

    private List<PushChannel> resolveChannels(Long userId, String channelIdsJson) {
        List<PushChannel> enabled = pushChannelService.listEnabledByUser(userId);
        if (enabled == null || enabled.isEmpty()) return List.of();
        if (channelIdsJson == null || channelIdsJson.isBlank()) return enabled;
        try {
            List<Long> ids = MAPPER.readValue(channelIdsJson, new TypeReference<>() {});
            if (ids == null || ids.isEmpty()) return enabled;
            return enabled.stream().filter(c -> ids.contains(c.getId())).toList();
        } catch (Exception e) {
            return enabled;
        }
    }

    private PortfolioAnalyticsView buildDemoAnalytics() {
        LocalDate today = LocalDate.now(clock);
        List<DailySnapshotPoint> demoCurve = List.of(
                new DailySnapshotPoint(today.minusDays(6).toString(), new BigDecimal("100000"), new BigDecimal("82000"), new BigDecimal("18000"), new BigDecimal("80000"), new BigDecimal("2000"), new BigDecimal("2.50"), new BigDecimal("350"), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, 4, 82),
                new DailySnapshotPoint(today.minusDays(4).toString(), new BigDecimal("101800"), new BigDecimal("83800"), new BigDecimal("18000"), new BigDecimal("80000"), new BigDecimal("3800"), new BigDecimal("4.75"), new BigDecimal("1800"), new BigDecimal("1.80"), new BigDecimal("0.95"), new BigDecimal("0.85"), 4, 84),
                new DailySnapshotPoint(today.minusDays(2).toString(), new BigDecimal("101200"), new BigDecimal("83200"), new BigDecimal("18000"), new BigDecimal("80000"), new BigDecimal("3200"), new BigDecimal("4.00"), new BigDecimal("-600"), new BigDecimal("1.20"), new BigDecimal("0.50"), new BigDecimal("0.70"), 4, 83),
                new DailySnapshotPoint(today.toString(), new BigDecimal("103150"), new BigDecimal("85150"), new BigDecimal("18000"), new BigDecimal("80000"), new BigDecimal("5150"), new BigDecimal("6.44"), new BigDecimal("1950"), new BigDecimal("3.15"), new BigDecimal("1.40"), new BigDecimal("1.75"), 4, 86));
        return new PortfolioAnalyticsView(
                demoCurve.size(), new BigDecimal("3.15"), new BigDecimal("1.40"), new BigDecimal("1.75"), new BigDecimal("-0.59"),
                demoCurve, List.of(), List.of(), List.of());
    }
}

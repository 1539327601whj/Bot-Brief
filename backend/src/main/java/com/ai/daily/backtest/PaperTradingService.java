package com.ai.daily.backtest;

import com.ai.daily.backtest.BacktestRepository.StrategyRow;
import com.ai.daily.backtest.StrategyBacktestDTO.PaperPositionItem;
import com.ai.daily.backtest.StrategyBacktestDTO.PaperSignalAction;
import com.ai.daily.backtest.StrategyBacktestDTO.PaperTradingStateView;
import com.ai.daily.backtest.StrategyBacktestDTO.PortfolioEtfItem;
import com.ai.daily.backtest.StrategyBacktestDTO.StrategyDetail;
import com.ai.daily.backtest.StrategyBacktestService.PaperSandboxResult;
import com.ai.daily.entity.PushChannel;
import com.ai.daily.entity.Report;
import com.ai.daily.portfolio.PortfolioDTO;
import com.ai.daily.portfolio.PortfolioRepository;
import com.ai.daily.portfolio.PortfolioRepository.HoldingRow;
import com.ai.daily.screener.ChinaTradingCalendar;
import com.ai.daily.service.PushChannelService;
import com.ai.daily.service.PushLogService;
import com.ai.daily.service.push.PushDispatcher;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.lang.Nullable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 策略回测二期服务（ADR-029）：
 * <ol>
 *   <li>每日收盘（15:25，经中国 A 股法定节假日门禁）自动按最新前复权收盘价运行开启模拟盘的策略；</li>
 *   <li>对比当日最新调仓信号（{@code pendingSignals} / 最近成交 / 目标持仓权重变化），落库 {@code paper_state_json} 并按需推送到用户推送渠道；</li>
 *   <li>提供「一键导入我的实盘持仓 ETF」接口，把个人实盘持有 ETF 直接送入回测池验证。</li>
 * </ol>
 */
@Slf4j
@Service
public class PaperTradingService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final Pattern ETF_CODE_PATTERN = Pattern.compile("^(5|1)\\d{5}$");
    private static final int PAPER_LOOKBACK_CALENDAR_DAYS = 270;
    private static final int MAX_PORTFOLIO_ETFS = 15;

    private final BacktestRepository backtestRepository;
    private final StrategyBacktestService backtestService;
    private final PortfolioRepository portfolioRepository;
    private final PushChannelService pushChannelService;
    private final PushDispatcher pushDispatcher;
    private final ObjectMapper objectMapper;
    @Nullable
    private final PaperNavRepository paperNavRepository;
    @Nullable
    private final PushLogService pushLogService;

    @Value("${strategy.paper-trading.scheduler-enabled:true}")
    private boolean schedulerEnabled;

    @Autowired
    public PaperTradingService(
            BacktestRepository backtestRepository,
            StrategyBacktestService backtestService,
            PortfolioRepository portfolioRepository,
            PushChannelService pushChannelService,
            PushDispatcher pushDispatcher,
            ObjectMapper objectMapper,
            @Nullable PaperNavRepository paperNavRepository,
            @Nullable PushLogService pushLogService) {
        this.backtestRepository = backtestRepository;
        this.backtestService = backtestService;
        this.portfolioRepository = portfolioRepository;
        this.pushChannelService = pushChannelService;
        this.pushDispatcher = pushDispatcher;
        this.objectMapper = objectMapper;
        this.paperNavRepository = paperNavRepository;
        this.pushLogService = pushLogService;
    }

    PaperTradingService(
            BacktestRepository backtestRepository,
            StrategyBacktestService backtestService,
            PortfolioRepository portfolioRepository,
            PushChannelService pushChannelService,
            PushDispatcher pushDispatcher,
            ObjectMapper objectMapper) {
        this(backtestRepository, backtestService, portfolioRepository, pushChannelService,
                pushDispatcher, objectMapper, null, null);
    }

    public record PaperNavPoint(
            String tradeDate,
            BigDecimal nav,
            BigDecimal benchmarkNav,
            BigDecimal cumReturnPct,
            BigDecimal benchmarkReturnPct,
            BigDecimal excessReturnPct,
            BigDecimal dailyReturnPct,
            String positionSummary
    ) {}

    public record PaperNavCurveView(
            Long strategyId,
            String strategyName,
            String benchmarkCode,
            int trackedDays,
            BigDecimal latestReturnPct,
            BigDecimal latestBenchmarkReturnPct,
            BigDecimal latestExcessReturnPct,
            List<PaperNavPoint> points
    ) {}

    /**
     * 读取当前用户实盘持仓中的沪深场内 ETF（按市值占比降序，最多 15 只），用于一键导入策略回测池。
     */
    public List<PortfolioEtfItem> listUserPortfolioEtfs(Long userId) {
        List<HoldingRow> holdings = portfolioRepository.listHoldings(userId);
        if (holdings == null || holdings.isEmpty()) {
            return List.of();
        }
        List<HoldingRow> etfHoldings = new ArrayList<>();
        double totalVal = 0.0;
        for (HoldingRow h : holdings) {
            if (h.shares() <= 0 || h.rawCode() == null) continue;
            String code = h.rawCode().trim();
            boolean isEtf = "ETF".equalsIgnoreCase(h.assetType()) || ETF_CODE_PATTERN.matcher(code).matches();
            if (!isEtf || !ETF_CODE_PATTERN.matcher(code).matches()) continue;
            etfHoldings.add(h);
            totalVal += estimateHoldingValue(h);
        }
        if (etfHoldings.isEmpty()) {
            return List.of();
        }
        final double denom = totalVal > 0 ? totalVal : 1.0;
        return etfHoldings.stream()
                .map(h -> {
                    double val = estimateHoldingValue(h);
                    double weight = round2(val / denom * 100.0);
                    return new PortfolioEtfItem(
                            h.rawCode().trim(),
                            h.name() != null && !h.name().isBlank() ? h.name().trim() : h.rawCode().trim(),
                            h.assetGroup() != null ? h.assetGroup() : "宽基/其他",
                            h.shares(),
                            weight
                    );
                })
                .sorted(Comparator.comparingDouble(PortfolioEtfItem::weightPct).reversed())
                .limit(MAX_PORTFOLIO_ETFS)
                .toList();
    }

    /**
     * 开启/关闭指定已保存策略的每日收盘模拟盘自动跟踪。
     */
    public StrategyDetail togglePaperTrading(Long userId, Long strategyId, boolean enabled) {
        int updated = backtestRepository.updatePaperTradingToggle(strategyId, userId, enabled);
        if (updated == 0) {
            throw new IllegalArgumentException("未找到该策略或无权操作（id=" + strategyId + "）");
        }
        return backtestService.getStrategy(userId, strategyId);
    }

    /**
     * 立即执行一次模拟盘收盘信号核算，更新 {@code paper_state_json}，并在存在调仓信号或显式要求时推送。
     */
    public PaperTradingStateView runPaperCheck(Long userId, Long strategyId, boolean forcePush) {
        StrategyRow row = backtestRepository.findStrategyByIdAndUser(strategyId, userId)
                .orElseThrow(() -> new IllegalArgumentException("未找到该策略或无权操作（id=" + strategyId + "）"));
        return executeAndPersistPaperStep(row, forcePush);
    }

    /**
     * 每个中国 A 股交易日 15:48（在 15:15 日线同步与盘后数据落定之后）自动核算所有已开启模拟盘的策略，触发调仓信号即推送提醒。
     */
    @Scheduled(cron = "0 48 15 * * MON-FRI", zone = "Asia/Shanghai")
    public void scheduledDailyPaperTracking() {
        if (!schedulerEnabled) return;
        LocalDate today = LocalDate.now(SHANGHAI);
        if (!ChinaTradingCalendar.isTradingDay(today)) {
            log.debug("今日 {} 为非交易日，跳过模拟盘收盘信号核算", today);
            return;
        }
        List<StrategyRow> enabledList = backtestRepository.findPaperEnabledStrategies();
        if (enabledList.isEmpty()) return;
        log.info("开始执行每日收盘模拟盘信号核算（共 {} 个开启策略）", enabledList.size());
        for (StrategyRow row : enabledList) {
            try {
                PaperTradingStateView state = executeAndPersistPaperStep(row, false);
                log.info("模拟盘核算完成 strategyId={} name={} signalDate={} hasAction={} pushed={}",
                        row.id(), row.name(), state.lastSignalDate(), state.hasActionSignal(), state.pushed());
            } catch (Exception e) {
                log.warn("模拟盘定时核算策略失败 strategyId={} name={}: {}", row.id(), row.name(), e.getMessage());
            }
        }
    }

    PaperTradingStateView executeAndPersistPaperStep(StrategyRow row, boolean forcePush) {
        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        LocalDate today = now.toLocalDate();
        // 锚定稳定起点（优先按策略创建日前推 180 天，且保证不早于 540 天、不晚于 270 天前），
        // 避免每日滑动 today.minusDays(270) 导致 bar_index 与调仓周期漂移。
        LocalDate fallbackStart = today.minusDays(PAPER_LOOKBACK_CALENDAR_DAYS);
        LocalDate anchoredStart = row.createdAt() == null
                ? fallbackStart
                : row.createdAt().toLocalDate().minusDays(180);
        if (anchoredStart.isAfter(fallbackStart)) {
            anchoredStart = fallbackStart;
        }
        LocalDate minStart = today.minusDays(540);
        LocalDate startDate = anchoredStart.isBefore(minStart) ? minStart : anchoredStart;

        PaperSandboxResult res = backtestService.executeForPaperTracking(row, startDate, today);
        if (!res.ok()) {
            PaperTradingStateView failed = new PaperTradingStateView(
                    row.id(), row.name(), row.paperTradingEnabled(),
                    row.lastSignalDate() == null ? null : row.lastSignalDate().toString(),
                    TS_FMT.format(now), 1.0, 0.0, 0.0, false,
                    "模拟盘沙箱运算未通过：" + res.errorMessage(),
                    List.of(), List.of(), false, 0, res.errorMessage()
            );
            persistState(row.id(), row.userId(), row.lastSignalDate(), failed);
            return failed;
        }

        PaperTradingStateView computed = buildPaperStateFromReport(
                row, res.report(), res.metrics(), now, row.paperStateJson());

        boolean alreadyProcessedToday = row.lastSignalDate() != null
                && computed.lastSignalDate() != null
                && row.lastSignalDate().toString().equals(computed.lastSignalDate());

        boolean shouldPush = forcePush || (row.paperTradingEnabled() && computed.hasActionSignal() && !alreadyProcessedToday);
        int pushedChannels = 0;
        if (shouldPush) {
            pushedChannels = pushPaperSignal(row, computed, now, !forcePush);
        }

        PaperTradingStateView finalState = new PaperTradingStateView(
                computed.strategyId(),
                computed.strategyName(),
                computed.enabled(),
                computed.lastSignalDate(),
                computed.runAt(),
                computed.nav(),
                computed.periodReturnPct(),
                computed.maxDrawdownPct(),
                computed.hasActionSignal(),
                computed.signalHeadline(),
                computed.targetPositions(),
                computed.recentSignals(),
                pushedChannels > 0,
                pushedChannels,
                null
        );

        LocalDate sigDate = parseDateQuiet(finalState.lastSignalDate(), today);
        persistState(row.id(), row.userId(), sigDate, finalState);
        recordDailyPaperNavQuietly(row, res.report(), finalState, sigDate);
        return finalState;
    }

    /** 查询某策略开启模拟盘以来的样本外每日跟踪净值曲线 vs 基准（ADR-034）。 */
    public PaperNavCurveView getPaperNavCurve(Long userId, Long strategyId, int limitDays) {
        StrategyRow row = backtestRepository.findStrategyByIdAndUser(strategyId, userId)
                .orElseThrow(() -> new IllegalArgumentException("未找到该策略或无权查看（id=" + strategyId + "）"));
        List<PaperNavRepository.PaperNavRow> rows = paperNavRepository == null
                ? List.of()
                : paperNavRepository.listByStrategyAsc(strategyId, limitDays);
        return buildPaperNavCurveView(row.id(), row.name(), row.benchmarkCode(), rows);
    }

    /** 纯函数将样本外每日净值归一化为自跟踪首日起的累计收益率与超额收益曲线（100% 可单测）。 */
    static PaperNavCurveView buildPaperNavCurveView(
            Long strategyId,
            String strategyName,
            String benchmarkCode,
            List<PaperNavRepository.PaperNavRow> rows) {
        if (rows == null || rows.isEmpty()) {
            return new PaperNavCurveView(strategyId, strategyName, benchmarkCode, 0,
                    BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, List.of());
        }
        BigDecimal hundred = BigDecimal.valueOf(100);
        BigDecimal baseNav = rows.get(0).nav() != null && rows.get(0).nav().signum() > 0 ? rows.get(0).nav() : BigDecimal.ONE;
        BigDecimal baseBench = null;
        for (PaperNavRepository.PaperNavRow r : rows) {
            if (r.benchmarkNav() != null && r.benchmarkNav().signum() > 0) {
                baseBench = r.benchmarkNav();
                break;
            }
        }

        List<PaperNavPoint> points = new ArrayList<>(rows.size());
        for (PaperNavRepository.PaperNavRow r : rows) {
            BigDecimal nav = r.nav() != null && r.nav().signum() > 0 ? r.nav() : baseNav;
            BigDecimal retPct = nav.subtract(baseNav).multiply(hundred).divide(baseNav, 2, RoundingMode.HALF_UP);
            BigDecimal bRetPct = BigDecimal.ZERO;
            if (baseBench != null && r.benchmarkNav() != null && r.benchmarkNav().signum() > 0) {
                bRetPct = r.benchmarkNav().subtract(baseBench).multiply(hundred).divide(baseBench, 2, RoundingMode.HALF_UP);
            }
            BigDecimal excess = retPct.subtract(bRetPct).setScale(2, RoundingMode.HALF_UP);
            points.add(new PaperNavPoint(
                    r.tradeDate().toString(),
                    nav.setScale(4, RoundingMode.HALF_UP),
                    r.benchmarkNav() == null ? null : r.benchmarkNav().setScale(4, RoundingMode.HALF_UP),
                    retPct,
                    bRetPct,
                    excess,
                    r.dailyReturnPct() == null ? BigDecimal.ZERO : r.dailyReturnPct().setScale(2, RoundingMode.HALF_UP),
                    r.positionSummary()));
        }
        PaperNavPoint last = points.get(points.size() - 1);
        return new PaperNavCurveView(
                strategyId, strategyName, benchmarkCode, points.size(),
                last.cumReturnPct(), last.benchmarkReturnPct(), last.excessReturnPct(), points);
    }

    @SuppressWarnings("unchecked")
    private void recordDailyPaperNavQuietly(
            StrategyRow row, Map<String, Object> report, PaperTradingStateView state, LocalDate tradeDate) {
        if (paperNavRepository == null || report == null || tradeDate == null) return;
        try {
            double navVal = state.nav() > 0 ? state.nav() : 1.0;
            Double benchNavVal = null;
            double equityVal = navVal * 100_000.0;
            double dayRetPct = 0.0;

            Object curveObj = report.get("equityCurve");
            double rawLastNav = navVal;
            Double rawPrevNav = null;
            Double rawLastBench = null;
            Double rawPrevBench = null;
            if (curveObj instanceof List<?> list && !list.isEmpty()) {
                Object lastObj = list.get(list.size() - 1);
                if (lastObj instanceof Map<?, ?> lastMap) {
                    // engine.py 输出字段为 strategyNav / totalValue / benchmarkNav（同时兼容旧测试 nav / equity）
                    Object navField = lastMap.containsKey("strategyNav") ? lastMap.get("strategyNav") : lastMap.get("nav");
                    Object eqField = lastMap.containsKey("totalValue") ? lastMap.get("totalValue") : lastMap.get("equity");
                    rawLastNav = toDouble(navField, navVal);
                    if (lastMap.get("benchmarkNav") != null) {
                        rawLastBench = toDouble(lastMap.get("benchmarkNav"), 1.0);
                    }
                    equityVal = toDouble(eqField, rawLastNav * 100_000.0);
                    if (list.size() >= 2 && list.get(list.size() - 2) instanceof Map<?, ?> prevMap) {
                        Object prevNavField = prevMap.containsKey("strategyNav") ? prevMap.get("strategyNav") : prevMap.get("nav");
                        double pn = toDouble(prevNavField, 0.0);
                        if (pn > 0) {
                            rawPrevNav = pn;
                            dayRetPct = (rawLastNav - pn) / pn * 100.0;
                        }
                        if (prevMap.get("benchmarkNav") != null) {
                            double pb = toDouble(prevMap.get("benchmarkNav"), 0.0);
                            if (pb > 0) rawPrevBench = pb;
                        }
                    }
                }
            }

            // 以已落库的上一样本外交易日净值为基线按当日真实日收益率连续递推，免疫窗口起止变化带来的跳变
            java.util.Optional<PaperNavRepository.PaperNavRow> prevSaved =
                    paperNavRepository.findLatestBefore(row.id(), tradeDate);
            if (prevSaved.isPresent() && prevSaved.get().nav() != null && prevSaved.get().nav().signum() > 0) {
                double prevOosNav = prevSaved.get().nav().doubleValue();
                navVal = prevOosNav * (1.0 + dayRetPct / 100.0);
                if (rawLastBench != null && rawPrevBench != null && rawPrevBench > 0
                        && prevSaved.get().benchmarkNav() != null && prevSaved.get().benchmarkNav().signum() > 0) {
                    double benchDayRet = (rawLastBench - rawPrevBench) / rawPrevBench;
                    benchNavVal = prevSaved.get().benchmarkNav().doubleValue() * (1.0 + benchDayRet);
                } else {
                    benchNavVal = rawLastBench;
                }
            } else {
                // 首个样本外点以 1.0 起步（若已有当日涨跌则按 1 + dayRet 起步）
                navVal = 1.0 + dayRetPct / 100.0;
                if (rawLastBench != null && rawPrevBench != null && rawPrevBench > 0) {
                    benchNavVal = 1.0 + (rawLastBench - rawPrevBench) / rawPrevBench;
                } else if (rawLastBench != null) {
                    benchNavVal = 1.0;
                }
            }
            String posSummary = state.targetPositions() == null || state.targetPositions().isEmpty()
                    ? "空仓防守"
                    : state.targetPositions().stream().limit(4)
                            .map(p -> p.name() + "(" + p.weightPct() + "%)")
                            .collect(java.util.stream.Collectors.joining("、"));

            paperNavRepository.upsertDailyPoint(
                    row.id(), row.userId(), tradeDate,
                    BigDecimal.valueOf(navVal).setScale(6, RoundingMode.HALF_UP),
                    benchNavVal == null ? null : BigDecimal.valueOf(benchNavVal).setScale(6, RoundingMode.HALF_UP),
                    BigDecimal.valueOf(equityVal).setScale(2, RoundingMode.HALF_UP),
                    BigDecimal.valueOf(dayRetPct).setScale(4, RoundingMode.HALF_UP),
                    posSummary);
        } catch (Exception e) {
            log.debug("记录模拟盘样本外每日净值跳过 strategyId={}: {}", row.id(), e.getMessage());
        }
    }

    /**
     * 纯函数解析沙箱回测报告 + 上次状态快照，生成结构化模拟盘信号摘要（便于单测直接验证）。
     */
    static PaperTradingStateView buildPaperStateFromReport(
            StrategyRow row,
            Map<String, Object> report,
            Map<String, Object> metrics,
            LocalDateTime now,
            String previousStateJson) {
        String actualEndDate = report.get("endDate") != null
                ? String.valueOf(report.get("endDate"))
                : now.toLocalDate().toString();

        double totalReturnPct = toDouble(metrics.get("totalReturnPct"), 0.0);
        double maxDrawdownPct = toDouble(metrics.get("maxDrawdownPct"), 0.0);
        double nav = round4(1.0 + totalReturnPct / 100.0);

        List<PaperPositionItem> targetPositions = extractPositions(report.get("finalPositions"));
        List<PaperSignalAction> recentSignals = new ArrayList<>();

        // 1. 提取期末最新交易日收盘发出的待执行调仓信号（pendingSignals）
        List<PaperSignalAction> pending = extractPendingSignals(report.get("pendingSignals"), actualEndDate);
        recentSignals.addAll(pending);

        // 2. 提取最新 1~2 个交易日内实际发生的成交信号（如 SAME_CLOSE 或最新开盘刚成交的轮动）
        List<PaperSignalAction> latestTrades = extractRecentTrades(report.get("trades"), actualEndDate);
        if (pending.isEmpty()) {
            recentSignals.addAll(latestTrades);
        } else {
            for (PaperSignalAction tr : latestTrades) {
                if (recentSignals.size() < 8) recentSignals.add(tr);
            }
        }

        // 3. 对比上一次保存的模拟盘持仓权重，检测组合是否发生明显换仓（≥5%）
        boolean holdingsChanged = detectHoldingsDrift(previousStateJson, targetPositions);
        boolean hasAction = !pending.isEmpty() || !latestTrades.isEmpty() || holdingsChanged;

        String headline = buildHeadline(actualEndDate, totalReturnPct, targetPositions, pending, latestTrades, holdingsChanged);

        return new PaperTradingStateView(
                row.id(),
                row.name(),
                row.paperTradingEnabled(),
                actualEndDate,
                TS_FMT.format(now),
                nav,
                round2(totalReturnPct),
                round2(maxDrawdownPct),
                hasAction,
                headline,
                targetPositions,
                recentSignals,
                false,
                0,
                null
        );
    }

    private int pushPaperSignal(StrategyRow row, PaperTradingStateView state, LocalDateTime now, boolean scheduledCas) {
        List<PushChannel> channels = resolveChannels(row.userId(), row.pushChannelIdsJson());
        if (channels.isEmpty()) return 0;

        String title = (state.hasActionSignal() ? "⚡【模拟盘调仓信号】" : "📌【模拟盘收盘追踪】")
                + row.name() + " · " + state.lastSignalDate();
        String md = buildPushMarkdown(state);

        Report virtualReport = new Report();
        virtualReport.setId(0L);
        virtualReport.setEdition("strategy_paper_signal");
        virtualReport.setReportDate(now.toLocalDate());
        virtualReport.setDisplayTime(now.toLocalTime().withSecond(0).withNano(0));
        virtualReport.setTitle(title);
        virtualReport.setSummary(state.signalHeadline());
        virtualReport.setContent(md);
        virtualReport.setCreatedAt(now);

        int ok = 0;
        for (PushChannel ch : channels) {
            Long logId = null;
            if (pushLogService != null && scheduledCas) {
                String dispatchKey = "paper-signal:" + row.id() + ":" + state.lastSignalDate() + ":" + ch.getId();
                logId = pushLogService.claimScheduled(
                        row.userId(), null, ch.getId(), ch.getChannelType(), dispatchKey);
                if (logId == null) continue;
            }
            try {
                pushDispatcher.sendOne(ch, virtualReport);
                if (pushLogService != null && logId != null) pushLogService.markSuccess(logId);
                ok++;
            } catch (Exception e) {
                if (pushLogService != null && logId != null) pushLogService.markFailed(logId, e.getMessage());
                log.debug("模拟盘信号推送跳过 channelId={}: {}", ch.getId(), e.getMessage());
            }
        }
        return ok;
    }

    private List<PushChannel> resolveChannels(Long userId, String channelIdsJson) {
        List<PushChannel> all = pushChannelService.listEnabledByUser(userId);
        if (all == null || all.isEmpty()) return List.of();
        if (channelIdsJson == null || channelIdsJson.isBlank()) return all;
        try {
            List<Long> ids = objectMapper.readValue(channelIdsJson, new TypeReference<>() {});
            if (ids == null || ids.isEmpty()) return all;
            return all.stream().filter(c -> ids.contains(c.getId())).toList();
        } catch (Exception e) {
            return all;
        }
    }

    static String buildPushMarkdown(PaperTradingStateView state) {
        StringBuilder md = new StringBuilder();
        md.append("### 模拟盘跟踪：").append(state.strategyName()).append("\n\n");
        md.append("- **核算交易日**：").append(state.lastSignalDate()).append("\n");
        md.append("- **最新结论**：").append(state.signalHeadline()).append("\n");
        md.append("- **近半年区间绩效**：累计 ")
                .append(state.periodReturnPct() >= 0 ? "+" : "").append(state.periodReturnPct())
                .append("% · 最大回撤 -").append(state.maxDrawdownPct()).append("%\n\n");

        if (!state.recentSignals().isEmpty()) {
            md.append("**最新调仓 / 信号明细**：\n");
            for (PaperSignalAction sig : state.recentSignals()) {
                md.append("- **").append(sig.action()).append("** ").append(sig.code())
                        .append(" ").append(sig.name()).append("（").append(sig.targetInfo()).append("）：")
                        .append(sig.reason()).append("\n");
            }
            md.append("\n");
        }

        md.append("**当前模拟目标持仓**：\n");
        if (state.targetPositions().isEmpty()) {
            md.append("- 空仓持币避险（仓位 0%）\n");
        } else {
            for (PaperPositionItem pos : state.targetPositions()) {
                md.append("- ").append(pos.code()).append(" ").append(pos.name())
                        .append("：目标权重 **").append(pos.weightPct()).append("%**")
                        .append("（浮盈 ").append(pos.unrealizedPnlPct() >= 0 ? "+" : "")
                        .append(pos.unrealizedPnlPct()).append("%）\n");
            }
        }
        md.append("\n> ").append(PortfolioDTO.DISCLAIMER);
        return md.toString();
    }

    private void persistState(Long strategyId, Long userId, LocalDate lastSignalDate, PaperTradingStateView view) {
        try {
            String json = objectMapper.writeValueAsString(view);
            backtestRepository.updatePaperState(strategyId, userId, lastSignalDate, json);
        } catch (Exception e) {
            log.warn("写入模拟盘状态失败 strategyId={}: {}", strategyId, e.getMessage());
        }
    }

    private static List<PaperPositionItem> extractPositions(Object raw) {
        if (!(raw instanceof List<?> list)) return List.of();
        List<PaperPositionItem> out = new ArrayList<>();
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> m)) continue;
            String code = str(m.get("code"));
            if (code.isBlank()) continue;
            double weight = toDouble(m.get("weight"), 0.0);
            double weightPct = weight <= 1.01 ? round2(weight * 100.0) : round2(weight);
            double uPct = toDouble(m.get("unrealized_pnl_pct"), 0.0);
            // engine.py 恒定输出小数比例（如 0.064 = 6.4%、2.5 = 250%），直接乘 100 杜绝浮盈超 200% 时误判单位
            double uPctDisplay = round2(uPct * 100.0);
            out.add(new PaperPositionItem(
                    code,
                    strOr(m.get("name"), code),
                    weightPct,
                    Math.round(toDouble(m.get("shares"), 0.0)),
                    round2(toDouble(m.get("market_value"), 0.0)),
                    uPctDisplay
            ));
        }
        out.sort(Comparator.comparingDouble(PaperPositionItem::weightPct).reversed());
        return out;
    }

    private static List<PaperSignalAction> extractPendingSignals(Object raw, String fallbackDate) {
        if (!(raw instanceof List<?> list)) return List.of();
        List<PaperSignalAction> out = new ArrayList<>();
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> m)) continue;
            String code = str(m.get("code"));
            if (code.isBlank()) continue;
            String kind = str(m.get("kind")).toUpperCase(java.util.Locale.ROOT);
            double val = toDouble(m.get("value"), 0.0);
            String actionLabel = switch (kind) {
                case "TARGET_WEIGHT", "ORDER_TARGET_PERCENT" -> val <= 0.001 ? "次日计划清仓" : "次日目标调仓";
                case "CLOSE" -> "次日计划清仓";
                case "TARGET_VALUE" -> val <= 0.01 ? "次日计划清仓" : "次日目标市值调仓";
                case "DELTA_VALUE", "DELTA_SHARES" -> val >= 0 ? "次日计划买入" : "次日计划卖出";
                case "BUY" -> "次日计划买入";
                case "SELL" -> "次日计划卖出";
                default -> "次日待执行信号";
            };
            String targetInfo = switch (kind) {
                case "TARGET_WEIGHT", "ORDER_TARGET_PERCENT" ->
                        val <= 0.001 ? "目标仓位 0%（清仓）" : "目标仓位 " + round2(val * 100.0) + "%";
                case "CLOSE" -> "目标仓位 0%（清仓）";
                case "TARGET_VALUE" -> "目标市值 " + round2(val) + " 元";
                case "DELTA_VALUE" -> (val >= 0 ? "买入约 " : "卖出约 ") + round2(Math.abs(val)) + " 元";
                case "DELTA_SHARES" -> (val >= 0 ? "买入 " : "卖出 ") + Math.round(Math.abs(val)) + " 份";
                default -> "目标值 " + round2(val);
            };
            out.add(new PaperSignalAction(
                    code,
                    strOr(m.get("name"), code),
                    actionLabel,
                    targetInfo,
                    strOr(m.get("reason"), "策略收盘触发"),
                    strOr(m.get("signalDate"), fallbackDate)
            ));
        }
        return out;
    }

    private static List<PaperSignalAction> extractRecentTrades(Object raw, String endDateStr) {
        if (!(raw instanceof List<?> list) || list.isEmpty()) return List.of();
        LocalDate endDate = parseDateQuiet(endDateStr, null);
        LocalDate cutoff = endDate != null ? endDate.minusDays(3) : null;
        List<PaperSignalAction> out = new ArrayList<>();
        for (int i = list.size() - 1; i >= 0 && out.size() < 6; i--) {
            Object item = list.get(i);
            if (!(item instanceof Map<?, ?> m)) continue;
            String tradeDateStr = str(m.get("date"));
            LocalDate td = parseDateQuiet(tradeDateStr, null);
            if (cutoff != null && td != null && td.isBefore(cutoff)) {
                break;
            }
            String side = str(m.get("side"));
            String action = "BUY".equalsIgnoreCase(side) ? "近期模拟买入" : "近期模拟卖出";
            double weightAfter = round2(toDouble(m.get("positionWeightAfterPct"), 0.0));
            out.add(new PaperSignalAction(
                    str(m.get("code")),
                    strOr(m.get("name"), str(m.get("code"))),
                    action,
                    "操作后仓位 " + weightAfter + "%",
                    strOr(m.get("reason"), "策略规则触发"),
                    tradeDateStr
            ));
        }
        return out;
    }

    private static boolean detectHoldingsDrift(String previousStateJson, List<PaperPositionItem> current) {
        if (previousStateJson == null || previousStateJson.isBlank()) return false;
        try {
            ObjectMapper om = new ObjectMapper();
            Map<String, Object> prev = om.readValue(previousStateJson, new TypeReference<>() {});
            Object prevRaw = prev.get("targetPositions");
            if (!(prevRaw instanceof List<?> prevList)) return false;
            Map<String, Double> prevMap = new LinkedHashMap<>();
            for (Object o : prevList) {
                if (o instanceof Map<?, ?> m) {
                    String c = str(m.get("code"));
                    if (!c.isBlank()) prevMap.put(c, toDouble(m.get("weightPct"), 0.0));
                }
            }
            Map<String, Double> currMap = new LinkedHashMap<>();
            for (PaperPositionItem p : current) {
                currMap.put(p.code(), p.weightPct());
            }
            if (!prevMap.keySet().equals(currMap.keySet())) return true;
            for (Map.Entry<String, Double> e : currMap.entrySet()) {
                double diff = Math.abs(e.getValue() - prevMap.getOrDefault(e.getKey(), 0.0));
                if (diff >= 5.0) return true;
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    private static String buildHeadline(
            String endDate,
            double periodReturnPct,
            List<PaperPositionItem> positions,
            List<PaperSignalAction> pending,
            List<PaperSignalAction> recentTrades,
            boolean holdingsChanged) {
        if (!pending.isEmpty()) {
            PaperSignalAction first = pending.get(0);
            return "⚡ 触发次日待执行调仓（共 " + pending.size() + " 条）："
                    + first.code() + " " + first.name() + " → " + first.targetInfo();
        }
        if (!recentTrades.isEmpty()) {
            PaperSignalAction first = recentTrades.get(0);
            return "🔄 最新交易日附近有调仓：" + first.action() + " " + first.code() + " " + first.name();
        }
        if (holdingsChanged) {
            return "⚖ 组合目标持仓权重已变更，请核对最新模拟目标仓位";
        }
        if (positions.isEmpty()) {
            return "🛡 当前处于空仓避险状态（" + endDate + " · 近半年区间 " + formatSignedPct(periodReturnPct) + "）";
        }
        PaperPositionItem top = positions.get(0);
        return "✅ 维持当前模拟持仓：首位 " + top.code() + " " + top.name()
                + "（" + top.weightPct() + "%，近半年 " + formatSignedPct(periodReturnPct) + "）";
    }

    private static double estimateHoldingValue(HoldingRow h) {
        if (h.brokerMarketValue() != null && h.brokerMarketValue().compareTo(BigDecimal.ZERO) > 0) {
            return h.brokerMarketValue().doubleValue();
        }
        if (h.totalCost() != null && h.totalCost().compareTo(BigDecimal.ZERO) > 0) {
            return h.totalCost().doubleValue();
        }
        if (h.avgCost() != null && h.avgCost().compareTo(BigDecimal.ZERO) > 0) {
            return h.avgCost().doubleValue() * h.shares();
        }
        return h.shares();
    }

    private static String formatSignedPct(double v) {
        return (v >= 0 ? "+" : "") + round2(v) + "%";
    }

    private static double toDouble(Object v, double fallback) {
        if (v instanceof Number n) return n.doubleValue();
        if (v instanceof String s) {
            try {
                return Double.parseDouble(s.trim());
            } catch (Exception ignored) {}
        }
        return fallback;
    }

    private static String str(Object v) {
        return v == null ? "" : String.valueOf(v).trim();
    }

    private static String strOr(Object v, String fallback) {
        String s = str(v);
        return s.isEmpty() ? fallback : s;
    }

    private static LocalDate parseDateQuiet(String raw, LocalDate fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        try {
            return LocalDate.parse(raw.trim());
        } catch (Exception e) {
            return fallback;
        }
    }

    private static double round2(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return 0.0;
        return BigDecimal.valueOf(v).setScale(2, RoundingMode.HALF_UP).doubleValue();
    }

    private static double round4(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return 1.0;
        return BigDecimal.valueOf(v).setScale(4, RoundingMode.HALF_UP).doubleValue();
    }
}

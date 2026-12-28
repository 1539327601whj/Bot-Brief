package com.ai.daily.portfolio;

import com.ai.daily.entity.PushChannel;
import com.ai.daily.entity.Report;
import com.ai.daily.newsradar.MacroCalendarService;
import com.ai.daily.newsradar.NewsRadarDTO.MacroCalendarEvent;
import com.ai.daily.newsradar.NewsRadarDTO.MacroCalendarResponse;
import com.ai.daily.newsradar.NewsRadarRuleEngine;
import com.ai.daily.portfolio.PortfolioAnalyticsDTO.DailySnapshotPoint;
import com.ai.daily.portfolio.PortfolioAnalyticsDTO.PnlContributionItem;
import com.ai.daily.portfolio.PortfolioAnalyticsDTO.PortfolioAnalyticsView;
import com.ai.daily.portfolio.PortfolioAnalyticsDTO.TradeLogItem;
import com.ai.daily.portfolio.PortfolioAnalyticsDTO.WeeklyReviewView;
import com.ai.daily.portfolio.PortfolioDTO.HoldingView;
import com.ai.daily.portfolio.PortfolioDTO.PortfolioOverviewView;
import com.ai.daily.portfolio.PortfolioDTO.PushReportResponse;
import com.ai.daily.portfolio.PortfolioRepository.AccountRow;
import com.ai.daily.screener.ChinaTradingCalendar;
import com.ai.daily.screener.MarketDataClient;
import com.ai.daily.service.AiClientService;
import com.ai.daily.service.AiClientService.AiMessage;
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
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 个人实盘「每周五复盘周报」自动生成与推送服务（ADR-031）：
 * <ul>
 *   <li>聚合本周时间加权收益率（TWR）vs 沪深 300 基准超额、区间最大回撤、盈亏贡献 Top3、本周同花顺自动 diff 调仓流水与下周重磅财经日历预警；</li>
 *   <li>支持 DeepSeek 深度复盘润色（合规零违规词 + 超时/Demo 秒级纯规则降级）；</li>
 *   <li>每个中国 A 股周五交易日 16:00 自动向开启持仓推送的用户发送周报（经 {@link PushLogService#claimScheduled} CAS 防重）。</li>
 * </ul>
 */
@Slf4j
@Service
public class PortfolioWeeklyReviewService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final PortfolioService portfolioService;
    private final PortfolioAnalyticsService analyticsService;
    private final PortfolioRepository portfolioRepository;
    @Nullable
    private final MacroCalendarService macroCalendarService;
    @Nullable
    private final AiClientService aiClientService;
    private final PushChannelService pushChannelService;
    private final PushDispatcher pushDispatcher;
    @Nullable
    private final PushLogService pushLogService;
    @Nullable
    private final PortfolioDisciplineRepository disciplineRepository;

    @Value("${portfolio.monitor.enabled:true}")
    private boolean schedulerEnabled = true;

    @Autowired
    public PortfolioWeeklyReviewService(
            PortfolioService portfolioService,
            PortfolioAnalyticsService analyticsService,
            PortfolioRepository portfolioRepository,
            @Nullable MacroCalendarService macroCalendarService,
            @Nullable AiClientService aiClientService,
            PushChannelService pushChannelService,
            PushDispatcher pushDispatcher,
            @Nullable PushLogService pushLogService,
            @Nullable PortfolioDisciplineRepository disciplineRepository) {
        this.portfolioService = portfolioService;
        this.analyticsService = analyticsService;
        this.portfolioRepository = portfolioRepository;
        this.macroCalendarService = macroCalendarService;
        this.aiClientService = aiClientService;
        this.pushChannelService = pushChannelService;
        this.pushDispatcher = pushDispatcher;
        this.pushLogService = pushLogService;
        this.disciplineRepository = disciplineRepository;
    }

    public PortfolioWeeklyReviewService(
            PortfolioService portfolioService,
            PortfolioAnalyticsService analyticsService,
            PortfolioRepository portfolioRepository,
            @Nullable MacroCalendarService macroCalendarService,
            @Nullable AiClientService aiClientService,
            PushChannelService pushChannelService,
            PushDispatcher pushDispatcher,
            @Nullable PushLogService pushLogService) {
        this(portfolioService, analyticsService, portfolioRepository, macroCalendarService,
                aiClientService, pushChannelService, pushDispatcher, pushLogService, null);
    }

    public WeeklyReviewView generateWeeklyReview(Long userId, boolean demoMode, boolean useAi) {
        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        LocalDate today = now.toLocalDate();
        LocalDate monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        LocalDate friday = monday.plusDays(4);
        String weekLabel = monday + " ~ " + (today.isBefore(friday) ? today : friday) + " 实盘周报";

        PortfolioOverviewView overview = demoMode ? portfolioService.demoOverview() : portfolioService.overview(userId);
        PortfolioAnalyticsView analytics = analyticsService.getAnalytics(userId, demoMode, 30);

        // 提取本周（含上周/节前最后一个收盘点作为周起点基准）净值点计算本周区间收益与超额，跨长假亦不丢失周一收益
        List<DailySnapshotPoint> allCurve = analytics.navCurve() == null ? List.of() : analytics.navCurve();
        List<DailySnapshotPoint> weekCurve = selectWeekCurve(allCurve, monday);

        BigDecimal weekRet = computePeriodDiff(weekCurve, true, null);
        BigDecimal csiWeekRet = computePeriodDiff(weekCurve, false, null);
        BigDecimal excessRet = (weekRet != null && csiWeekRet != null)
                ? weekRet.subtract(csiWeekRet).setScale(2, RoundingMode.HALF_UP) : null;
        BigDecimal maxDd = PortfolioAnalyticsService.computeMaxDrawdownPct(weekCurve);

        List<PnlContributionItem> contribs = analytics.pnlContributions() == null ? List.of() : analytics.pnlContributions();
        List<PnlContributionItem> topWinners = contribs.stream()
                .filter(c -> c.pnlAmount() != null && c.pnlAmount().signum() > 0)
                .sorted(Comparator.comparing(PnlContributionItem::pnlAmount).reversed())
                .limit(3)
                .toList();
        List<PnlContributionItem> topLosers = contribs.stream()
                .filter(c -> c.pnlAmount() != null && c.pnlAmount().signum() < 0)
                .sorted(Comparator.comparing(PnlContributionItem::pnlAmount))
                .limit(3)
                .toList();

        List<TradeLogItem> weekTrades = (analytics.tradeLogs() == null ? List.<TradeLogItem>of() : analytics.tradeLogs())
                .stream()
                .filter(t -> {
                    LocalDate d = parseDate(t.tradeDate());
                    return d != null && !d.isBefore(monday);
                })
                .limit(12)
                .toList();

        List<String> upcomingMacro = loadUpcomingHoldingMacro(overview);
        PortfolioDisciplineService.LedgerSummary ledgerSummary = null;
        if (!demoMode && disciplineRepository != null && userId != null) {
            try {
                ledgerSummary = PortfolioDisciplineService.computeLedgerSummary(
                        disciplineRepository.listCashflows(userId, 200), overview.totalPnl());
            } catch (Exception ignored) {
            }
        }

        String fallbackMd = buildDeterministicMarkdown(
                weekLabel, overview, weekCurve.size(), weekRet, csiWeekRet, excessRet, maxDd,
                topWinners, topLosers, weekTrades, upcomingMacro, ledgerSummary);

        String finalMd = fallbackMd;
        boolean aiGenerated = false;
        if (useAi && !demoMode && aiClientService != null && overview.totalCount() > 0) {
            try {
                String sysPrompt = "你是 BriefMind 个人实盘复盘教练。请严格基于用户提供的本周真实账户净值、盈亏贡献、调仓流水与下周重磅日程，写一份精炼客观的中文 Markdown 周度复盘报告（约 450–700 字）。\n"
                        + "纪律：\n"
                        + "1. 只能引用输入中的真实标的与数值，严禁编造；\n"
                        + "2. 严禁出现「必涨、稳赚、保证收益、目标价、建议满仓、立即买入、推荐股票、上涨概率、下跌概率、翻倍」等违规承诺词；\n"
                        + "3. 按三节输出：\n"
                        + "   ### 一、本周真实表现与风格归因\n"
                        + "   ### 二、本周调仓与仓位结构复核\n"
                        + "   ### 三、下周重磅日程与风控纪律提醒";
                String reply = aiClientService.chat(
                        List.of(new AiMessage("system", sysPrompt), new AiMessage("user", fallbackMd)),
                        0.25, 1300, 30_000);
                if (reply != null && reply.length() >= 100
                        && !reply.startsWith("AI 服务暂未配置")
                        && !reply.startsWith("AI 调用失败")
                        && !NewsRadarRuleEngine.containsBannedAdviceWord(reply)) {
                    finalMd = reply.trim();
                    aiGenerated = true;
                }
            } catch (Exception e) {
                log.warn("个人实盘周报 DeepSeek 润色降级纯规则版：{}", e.getMessage());
            }
        }

        return new WeeklyReviewView(
                weekLabel,
                monday.toString(),
                today.toString(),
                weekCurve.size(),
                weekRet,
                csiWeekRet,
                excessRet,
                maxDd,
                overview.totalAssets(),
                overview.totalPnl(),
                overview.totalPnlPct(),
                overview.health() == null ? 0 : overview.health().score(),
                topWinners,
                topLosers,
                weekTrades,
                upcomingMacro,
                finalMd,
                aiGenerated,
                TS_FMT.format(now),
                PortfolioDTO.DISCLAIMER
        );
    }

    public PushReportResponse pushWeeklyReviewNow(Long userId) {
        WeeklyReviewView review = generateWeeklyReview(userId, false, true);
        AccountRow acc = portfolioRepository.findAccount(userId).orElse(null);
        List<PushChannel> channels = resolveChannels(userId, acc == null ? null : acc.pushChannelIdsJson());
        if (channels.isEmpty()) {
            throw new IllegalArgumentException("您尚未配置可用的推送渠道，请先前往「推送渠道」绑定企业微信/飞书/钉钉/邮箱。");
        }
        int sent = dispatchWeeklyReport(userId, review, channels, false);
        int failed = Math.max(0, channels.size() - sent);
        String title = "📘【实盘周报】" + review.weekLabel();
        return new PushReportResponse(sent, failed, title, review.weekLabel(), review.summaryMarkdown());
    }

    /** 每个中国 A 股周五交易日 16:00 自动为开启持仓推送的用户发送实盘复盘周报。 */
    @Scheduled(cron = "0 0 16 * * FRI", zone = "Asia/Shanghai")
    public void scheduledFridayWeeklyReview() {
        if (!schedulerEnabled) return;
        LocalDate today = LocalDate.now(SHANGHAI);
        if (!ChinaTradingCalendar.isTradingDay(today)) {
            log.debug("周五 {} 为非交易日，跳过实盘复盘周报推送", today);
            return;
        }
        List<AccountRow> accounts = portfolioRepository.findPushEnabledAccounts();
        if (accounts.isEmpty()) return;
        int okUsers = 0;
        for (AccountRow acc : accounts) {
            try {
                List<PushChannel> channels = resolveChannels(acc.userId(), acc.pushChannelIdsJson());
                if (channels.isEmpty()) continue;
                WeeklyReviewView review = generateWeeklyReview(acc.userId(), false, true);
                if (review.latestTotalAssets() == null || review.latestTotalAssets().signum() <= 0) continue;
                int sent = dispatchWeeklyReport(acc.userId(), review, channels, true);
                if (sent > 0) okUsers++;
            } catch (Exception e) {
                log.warn("周五实盘周报自动推送失败 userId={}: {}", acc.userId(), e.getMessage());
            }
        }
        if (okUsers > 0) {
            log.info("周五个人实盘复盘周报自动推送完成：覆盖 {} 位用户", okUsers);
        }
    }

    private int dispatchWeeklyReport(Long userId, WeeklyReviewView review, List<PushChannel> channels, boolean dedupByWeek) {
        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        Report virtualReport = new Report();
        virtualReport.setId(0L);
        virtualReport.setEdition("portfolio_weekly_review");
        virtualReport.setReportDate(now.toLocalDate());
        virtualReport.setDisplayTime(now.toLocalTime().withSecond(0).withNano(0));
        virtualReport.setTitle("📘【实盘周报】" + review.weekLabel()
                + " · 本周 " + fmtSignedPct(review.weekReturnPct()));
        virtualReport.setSummary(review.weekLabel());
        virtualReport.setContent(review.summaryMarkdown() + "\n\n> " + PortfolioDTO.DISCLAIMER);
        virtualReport.setCreatedAt(now);

        int sent = 0;
        for (PushChannel ch : channels) {
            Long logId = null;
            if (dedupByWeek && pushLogService != null) {
                String dispatchKey = "portfolio-weekly:" + review.fromDate() + ":" + userId + ":" + ch.getId();
                logId = pushLogService.claimScheduled(userId, null, ch.getId(), ch.getChannelType(), dispatchKey);
                if (logId == null) continue;
            }
            try {
                pushDispatcher.sendOne(ch, virtualReport);
                if (pushLogService != null && logId != null) pushLogService.markSuccess(logId);
                sent++;
            } catch (Exception e) {
                if (pushLogService != null && logId != null) {
                    pushLogService.markFailed(logId, MarketDataClient.shortReason(e));
                }
                log.debug("周报推送单渠道跳过 userId={} ch={}: {}", userId, ch.getId(), e.getMessage());
            }
        }
        return sent;
    }

    private List<String> loadUpcomingHoldingMacro(PortfolioOverviewView overview) {
        if (macroCalendarService == null) return List.of();
        try {
            Map<String, String> holdingMap = new LinkedHashMap<>();
            if (overview != null && overview.holdings() != null) {
                for (HoldingView h : overview.holdings()) {
                    holdingMap.put(h.rawCode(), h.name());
                }
            }
            MacroCalendarResponse cal = macroCalendarService.upcomingEvents(7, holdingMap);
            if (cal == null || cal.events() == null) return List.of();
            List<String> lines = new ArrayList<>();
            for (MacroCalendarEvent ev : cal.events()) {
                if (lines.size() >= 5) break;
                if (ev.hitsUserHolding() || ev.importance() >= 3) {
                    String hitTag = ev.hitsUserHolding()
                            ? "（命中持仓：" + String.join("、", ev.matchedHoldingNames()) + "）"
                            : "";
                    lines.add(ev.countdownLabel() + " [" + ev.country() + "] " + ev.title() + hitTag);
                }
            }
            return lines;
        } catch (Exception e) {
            return List.of();
        }
    }

    /**
     * 选取本周区间净值序列：自动向前追溯严格早于本周一的最后一个交易日快照作为基准点，
     * 即使经过春节/国庆长假或上周五缺档，也不会丢掉周一的收益。
     */
    static List<DailySnapshotPoint> selectWeekCurve(List<DailySnapshotPoint> allCurve, LocalDate monday) {
        if (allCurve == null || allCurve.isEmpty() || monday == null) return List.of();
        DailySnapshotPoint baseline = null;
        List<DailySnapshotPoint> inWeek = new ArrayList<>();
        for (DailySnapshotPoint p : allCurve) {
            LocalDate d = parseDate(p.tradeDate());
            if (d == null) continue;
            if (d.isBefore(monday)) {
                baseline = p;
            } else {
                inWeek.add(p);
            }
        }
        List<DailySnapshotPoint> result = new ArrayList<>(inWeek.size() + 1);
        if (baseline != null) {
            result.add(baseline);
        }
        result.addAll(inWeek);
        return result;
    }

    static BigDecimal computePeriodDiff(List<DailySnapshotPoint> points, boolean portfolio, BigDecimal fallback) {
        if (points == null || points.size() < 2) return fallback;
        DailySnapshotPoint first = points.get(0);
        DailySnapshotPoint last = points.get(points.size() - 1);
        BigDecimal startPct = portfolio ? first.portfolioCumReturnPct() : first.csi300CumReturnPct();
        BigDecimal endPct = portfolio ? last.portfolioCumReturnPct() : last.csi300CumReturnPct();
        if (startPct == null || endPct == null) return null;
        double startNav = 1.0 + startPct.doubleValue() / 100.0;
        double endNav = 1.0 + endPct.doubleValue() / 100.0;
        if (startNav <= 0.01) return endPct.subtract(startPct).setScale(2, RoundingMode.HALF_UP);
        return BigDecimal.valueOf((endNav / startNav - 1.0) * 100.0).setScale(2, RoundingMode.HALF_UP);
    }

    static String buildDeterministicMarkdown(
            String weekLabel,
            PortfolioOverviewView ov,
            int snapDays,
            BigDecimal weekRet,
            BigDecimal csiRet,
            BigDecimal excessRet,
            BigDecimal maxDd,
            List<PnlContributionItem> winners,
            List<PnlContributionItem> losers,
            List<TradeLogItem> trades,
            List<String> macroAlerts) {
        return buildDeterministicMarkdown(weekLabel, ov, snapDays, weekRet, csiRet, excessRet, maxDd,
                winners, losers, trades, macroAlerts, null);
    }

    static String buildDeterministicMarkdown(
            String weekLabel,
            PortfolioOverviewView ov,
            int snapDays,
            BigDecimal weekRet,
            BigDecimal csiRet,
            BigDecimal excessRet,
            BigDecimal maxDd,
            List<PnlContributionItem> winners,
            List<PnlContributionItem> losers,
            List<TradeLogItem> trades,
            List<String> macroAlerts,
            @Nullable PortfolioDisciplineService.LedgerSummary ledgerSummary) {
        StringBuilder md = new StringBuilder();
        md.append("### 一、").append(weekLabel).append("收益与大盘对照\n\n");
        md.append("- **时间加权（TWR）本周收益**：**").append(fmtSignedPct(weekRet))
                .append("**（同期沪深 300 ").append(fmtSignedPct(csiRet))
                .append("，超额 **").append(fmtSignedPct(excessRet)).append("**；区间最大回撤 ")
                .append(fmtSignedPct(maxDd)).append("，样本 ").append(snapDays).append(" 个净值点）。\n");
        md.append("- **当前账户现状**：总资产 ").append(fmtMoney(ov.totalAssets()))
                .append("，累计浮盈亏 ").append(fmtSignedMoney(ov.totalPnl()))
                .append("（").append(fmtSignedPct(ov.totalPnlPct())).append("），组合健康分 **")
                .append(ov.health() == null ? 0 : ov.health().score()).append(" / 100**。\n");
        if (ledgerSummary != null && (ledgerSummary.totalRealizedPnl().signum() != 0 || ledgerSummary.totalDividend().signum() != 0)) {
            md.append("- **含已实现与分红的真实综合收益**：已实现盈亏 ").append(fmtSignedMoney(ledgerSummary.totalRealizedPnl()))
                    .append(" + 现金分红 ").append(fmtSignedMoney(ledgerSummary.totalDividend()))
                    .append(" + 当前浮盈 ").append(fmtSignedMoney(ledgerSummary.currentUnrealizedPnl()))
                    .append(" = **").append(fmtSignedMoney(ledgerSummary.trueTotalReturnYuan())).append("**。\n");
        }
        md.append("\n");

        md.append("### 二、持仓盈亏贡献与本周调仓复盘\n\n");
        if (!winners.isEmpty()) {
            md.append("- **累计盈利贡献领先**：");
            md.append(String.join("；", winners.stream()
                    .map(w -> w.name() + "(" + w.rawCode() + ") " + fmtSignedMoney(w.pnlAmount()) + " / " + fmtSignedPct(w.pnlPct()))
                    .toList())).append("。\n");
        }
        if (!losers.isEmpty()) {
            md.append("- **累计浮亏拖累居前**：");
            md.append(String.join("；", losers.stream()
                    .map(l -> l.name() + "(" + l.rawCode() + ") " + fmtSignedMoney(l.pnlAmount()) + " / " + fmtSignedPct(l.pnlPct()))
                    .toList())).append("。\n");
        }
        if (trades.isEmpty()) {
            md.append("- **本周同花顺调仓流水**：本周未记录份额变动（保持原仓位纪律）。\n");
        } else {
            md.append("- **本周同花顺自动 diff 调仓（").append(trades.size()).append(" 笔）**：");
            md.append(String.join("；", trades.stream().limit(5)
                    .map(t -> t.tradeDate() + " " + t.actionLabel() + " " + t.name() + " " + (t.deltaShares() > 0 ? "+" : "") + t.deltaShares() + "份")
                    .toList())).append("。\n");
        }

        md.append("\n### 三、下周重磅财经日程预警与风控要点\n\n");
        if (macroAlerts.isEmpty()) {
            md.append("- 未来 7 天暂未命中高星级中美宏观日程，建议持续关注组合单标的占比与 ETF 场内溢价变化。\n");
        } else {
            for (String line : macroAlerts) {
                md.append("- ").append(line).append("\n");
            }
        }
        return md.toString();
    }

    private List<PushChannel> resolveChannels(Long userId, String channelIdsJson) {
        List<PushChannel> all = pushChannelService.listEnabledByUser(userId);
        if (all == null || all.isEmpty()) return List.of();
        if (channelIdsJson == null || channelIdsJson.isBlank()) return all;
        try {
            List<Long> ids = MAPPER.readValue(channelIdsJson, new TypeReference<>() {});
            if (ids == null || ids.isEmpty()) return all;
            return all.stream().filter(c -> ids.contains(c.getId())).toList();
        } catch (Exception e) {
            return all;
        }
    }

    private static LocalDate parseDate(String s) {
        if (s == null || s.isBlank()) return null;
        try {
            return LocalDate.parse(s.trim());
        } catch (Exception e) {
            return null;
        }
    }

    private static String fmtSignedPct(BigDecimal v) {
        if (v == null) return "--";
        return (v.signum() > 0 ? "+" : "") + v.setScale(2, RoundingMode.HALF_UP) + "%";
    }

    private static String fmtMoney(BigDecimal v) {
        if (v == null) return "--";
        return v.setScale(2, RoundingMode.HALF_UP) + " 元";
    }

    private static String fmtSignedMoney(BigDecimal v) {
        if (v == null) return "--";
        return (v.signum() > 0 ? "+" : "") + v.setScale(2, RoundingMode.HALF_UP) + " 元";
    }
}

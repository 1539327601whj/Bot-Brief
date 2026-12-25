package com.ai.daily.portfolio;

import com.ai.daily.entity.EtfPriceHistory;
import com.ai.daily.entity.MarketValuationHistory;
import com.ai.daily.entity.PushChannel;
import com.ai.daily.entity.Report;
import com.ai.daily.newsradar.MacroCalendarService;
import com.ai.daily.newsradar.NewsRadarDTO;
import com.ai.daily.newsradar.NewsRadarRepository;
import com.ai.daily.newsradar.NewsRadarRuleEngine;
import com.ai.daily.portfolio.PortfolioBriefingDTO.BriefingEventItem;
import com.ai.daily.portfolio.PortfolioBriefingDTO.BriefingHistorySlot;
import com.ai.daily.portfolio.PortfolioBriefingDTO.BriefingReportView;
import com.ai.daily.portfolio.PortfolioBriefingDTO.EtfOpportunityPick;
import com.ai.daily.portfolio.PortfolioBriefingDTO.HoldingBriefingImpact;
import com.ai.daily.portfolio.PortfolioDTO.HoldingView;
import com.ai.daily.portfolio.PortfolioDTO.PortfolioOverviewView;
import com.ai.daily.portfolio.PortfolioDTO.PushReportResponse;
import com.ai.daily.screener.AltQuoteSource;
import com.ai.daily.screener.ChinaTradingCalendar;
import com.ai.daily.screener.EtfPriceSeriesSelector;
import com.ai.daily.screener.IndexFundPool;
import com.ai.daily.screener.MarketDataClient;
import com.ai.daily.screener.MarketPulseDTO;
import com.ai.daily.screener.MarketPulseService;
import com.ai.daily.screener.PricePosition;
import com.ai.daily.screener.PricePositionCalculator;
import com.ai.daily.service.AiClientService;
import com.ai.daily.service.EtfPriceHistoryService;
import com.ai.daily.service.MarketValuationHistoryService;
import com.ai.daily.service.PushChannelService;
import com.ai.daily.service.push.PushDispatcher;
import com.ai.daily.warehouse.InstrumentCode;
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
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 个人持仓每日三时段（盘前 / 午间盘中 / 盘后）新闻政策研判与优质 ETF 推荐编排服务（ADR-025）。
 */
@Slf4j
@Service
public class PortfolioBriefingService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final PortfolioBriefingRepository briefingRepository;
    private final PortfolioRepository portfolioRepository;
    private final PortfolioService portfolioService;
    @Nullable
    private final MarketPulseService marketPulseService;
    private final IndexFundPool indexFundPool;
    private final AltQuoteSource altQuoteSource;
    private final MarketValuationHistoryService valuationHistoryService;
    private final EtfPriceHistoryService etfPriceHistoryService;
    @Nullable
    private final AiClientService aiClientService;
    private final PushChannelService pushChannelService;
    private final PushDispatcher pushDispatcher;
    @Nullable
    private final NewsRadarRepository newsRadarRepository;
    @Nullable
    private final MacroCalendarService macroCalendarService;
    private final Clock clock;

    @Autowired
    public PortfolioBriefingService(
            PortfolioBriefingRepository briefingRepository,
            PortfolioRepository portfolioRepository,
            PortfolioService portfolioService,
            @Nullable MarketPulseService marketPulseService,
            IndexFundPool indexFundPool,
            AltQuoteSource altQuoteSource,
            MarketValuationHistoryService valuationHistoryService,
            EtfPriceHistoryService etfPriceHistoryService,
            @Nullable AiClientService aiClientService,
            PushChannelService pushChannelService,
            PushDispatcher pushDispatcher,
            @Nullable NewsRadarRepository newsRadarRepository,
            @Nullable MacroCalendarService macroCalendarService) {
        this(briefingRepository, portfolioRepository, portfolioService, marketPulseService,
                indexFundPool, altQuoteSource, valuationHistoryService, etfPriceHistoryService,
                aiClientService, pushChannelService, pushDispatcher, newsRadarRepository,
                macroCalendarService, Clock.system(SHANGHAI));
    }

    PortfolioBriefingService(
            PortfolioBriefingRepository briefingRepository,
            PortfolioRepository portfolioRepository,
            PortfolioService portfolioService,
            @Nullable MarketPulseService marketPulseService,
            IndexFundPool indexFundPool,
            AltQuoteSource altQuoteSource,
            MarketValuationHistoryService valuationHistoryService,
            EtfPriceHistoryService etfPriceHistoryService,
            @Nullable AiClientService aiClientService,
            PushChannelService pushChannelService,
            PushDispatcher pushDispatcher,
            Clock clock) {
        this(briefingRepository, portfolioRepository, portfolioService, marketPulseService,
                indexFundPool, altQuoteSource, valuationHistoryService, etfPriceHistoryService,
                aiClientService, pushChannelService, pushDispatcher, null, null, clock);
    }

    PortfolioBriefingService(
            PortfolioBriefingRepository briefingRepository,
            PortfolioRepository portfolioRepository,
            PortfolioService portfolioService,
            @Nullable MarketPulseService marketPulseService,
            IndexFundPool indexFundPool,
            AltQuoteSource altQuoteSource,
            MarketValuationHistoryService valuationHistoryService,
            EtfPriceHistoryService etfPriceHistoryService,
            @Nullable AiClientService aiClientService,
            PushChannelService pushChannelService,
            PushDispatcher pushDispatcher,
            @Nullable NewsRadarRepository newsRadarRepository,
            @Nullable MacroCalendarService macroCalendarService,
            Clock clock) {
        this.briefingRepository = briefingRepository;
        this.portfolioRepository = portfolioRepository;
        this.portfolioService = portfolioService;
        this.marketPulseService = marketPulseService;
        this.indexFundPool = indexFundPool;
        this.altQuoteSource = altQuoteSource;
        this.valuationHistoryService = valuationHistoryService;
        this.etfPriceHistoryService = etfPriceHistoryService;
        this.aiClientService = aiClientService;
        this.pushChannelService = pushChannelService;
        this.pushDispatcher = pushDispatcher;
        this.newsRadarRepository = newsRadarRepository;
        this.macroCalendarService = macroCalendarService;
        this.clock = clock;
    }

    /** 根据当前北京时间自动推荐当前所处时段。 */
    public String defaultSessionType() {
        LocalTime t = LocalTime.now(clock);
        if (t.isBefore(LocalTime.of(11, 25))) {
            return PortfolioBriefingDTO.SESSION_PRE_MARKET;
        }
        if (t.isBefore(LocalTime.of(14, 55))) {
            return PortfolioBriefingDTO.SESSION_MIDDAY;
        }
        return PortfolioBriefingDTO.SESSION_POST_MARKET;
    }

    /**
     * 读取已归档的指定时段研判（纯读库零外呼）；若不存在则返回最近历史列表，由用户按需点击生成。
     */
    public BriefingReportView getPersisted(Long userId, String rawSessionType, LocalDate date, boolean demoMode) {
        String session = normalizeSession(rawSessionType);
        LocalDate targetDate = date != null ? date : LocalDate.now(clock);
        if (demoMode) {
            return buildDemoBriefing(session, targetDate);
        }
        List<BriefingHistorySlot> history = listHistory(userId);
        Optional<PortfolioBriefingRepository.BriefingRow> exact = briefingRepository.findBySlot(userId, targetDate, session);
        if (exact.isPresent()) {
            return deserializeRow(exact.get(), history);
        }
        if (rawSessionType == null || rawSessionType.isBlank()) {
            Optional<PortfolioBriefingRepository.BriefingRow> latest = briefingRepository.findLatest(userId);
            if (latest.isPresent()) {
                return deserializeRow(latest.get(), history);
            }
        }
        return new BriefingReportView(
                null, targetDate.toString(), session, PortfolioBriefingDTO.sessionLabel(session),
                null, 0, 0, 0, 0, List.of(), List.of(), List.of(),
                null, false, false, null, history, PortfolioDTO.DISCLAIMER);
    }

    /**
     * 立即生成（或刷新）指定时段的完整新闻/政策持仓研判与优质 ETF 推荐并持久化归档。
     */
    public BriefingReportView generate(Long userId, String rawSessionType, LocalDate date, boolean demoMode) {
        String session = normalizeSession(rawSessionType);
        LocalDate targetDate = date != null ? date : LocalDate.now(clock);
        if (demoMode) {
            return buildDemoBriefing(session, targetDate);
        }

        LocalDateTime now = LocalDateTime.now(clock);
        PortfolioOverviewView overview = portfolioService.overview(userId);
        if (overview.totalCount() == 0) {
            throw new IllegalArgumentException("当前尚无云端持仓记录，请先导入同花顺持仓后再生成三时段研判");
        }

        // 1. 拉取实时 7x24 新闻/政策快讯 + 全球隔夜风向（复用 MarketPulse 缓存，零东财风险）
        List<String> heldEtfs = overview.holdings().stream()
                .filter(h -> InstrumentCode.ETF.equals(h.assetType()))
                .map(HoldingView::rawCode)
                .limit(25)
                .toList();
        MarketPulseDTO.PulseSnapshot pulse = null;
        if (marketPulseService != null) {
            try {
                pulse = marketPulseService.snapshot(heldEtfs, false, false);
            } catch (Exception e) {
                log.warn("获取市场观察实时消息面失败，降级使用内存缓存: {}", e.getMessage());
                pulse = marketPulseService.peekCachedSnapshot().orElse(null);
            }
        }

        // 2. 零东财外呼构建 47 池候选 ETF 事实（1 次腾讯批量报价 + 本地批量估值与日线）
        List<PortfolioBriefingEngine.EtfCandidateFacts> candidates = buildEtfCandidates(pulse, targetDate);

        // 2.5 接通多源实时资讯库（新浪 + 同花顺 + 华尔街见闻 + 人民财讯 + 东财 7x24 持久化完整隔夜/当日流）+ 未来 48h 财经日历前瞻
        List<BriefingEventItem> radarAndCalendarEvents = loadNewsRadarAndCalendarEvents(session, targetDate, now, overview);

        // 3. 规则引擎完成新闻匹配、逐只利好/利空与短长线底座 + 未持有 ETF 精选
        PortfolioBriefingEngine.ComputedBriefing computed = PortfolioBriefingEngine.compute(
                session, overview, pulse, radarAndCalendarEvents, candidates);

        // 4. 调用 DeepSeek 生成综合总结（失败自动回退规则完整总结）
        boolean aiGenerated = false;
        String summaryMd = null;
        if (aiClientService != null) {
            try {
                List<AiClientService.AiMessage> msgs = List.of(
                        new AiClientService.AiMessage("system", PortfolioBriefingEngine.buildAiSystemPrompt(session)),
                        new AiClientService.AiMessage("user",
                                PortfolioBriefingEngine.buildAiUserFactsPrompt(session, targetDate, overview, computed)));
                String reply = aiClientService.chat(msgs, 0.35, 1800, 45_000);
                if (isUsableAiReply(reply)) {
                    aiGenerated = true;
                    summaryMd = reply.trim();
                }
            } catch (Exception e) {
                log.warn("DeepSeek 生成持仓三时段研判失败，降级使用规则版总结: {}", e.getMessage());
            }
        }
        if (summaryMd == null) {
            summaryMd = PortfolioBriefingEngine.buildRuleSummaryMarkdown(session, targetDate, overview, computed);
        }

        // 5. 持久化归档
        PortfolioBriefingRepository.BriefingRow row = new PortfolioBriefingRepository.BriefingRow(
                null, userId, targetDate, session, computed.marketSummary(),
                writeJson(computed.headlineEvents()),
                writeJson(computed.holdingImpacts()),
                writeJson(computed.etfPicks()),
                summaryMd, aiGenerated, false, now);
        briefingRepository.upsert(row);

        List<BriefingHistorySlot> history = listHistory(userId);
        Optional<PortfolioBriefingRepository.BriefingRow> saved = briefingRepository.findBySlot(userId, targetDate, session);
        return PortfolioBriefingEngine.toView(
                saved.map(PortfolioBriefingRepository.BriefingRow::id).orElse(null),
                targetDate, session, computed, summaryMd, aiGenerated,
                saved.map(PortfolioBriefingRepository.BriefingRow::pushed).orElse(false),
                now, history);
    }

    /** 手动把指定时段的持仓研判推送到用户已启用的推送渠道。 */
    public PushReportResponse pushBriefingNow(Long userId, String rawSessionType, LocalDate date) {
        String session = normalizeSession(rawSessionType);
        LocalDate targetDate = date != null ? date : LocalDate.now(clock);
        BriefingReportView view = getPersisted(userId, session, targetDate, false);
        if (view.summaryMarkdown() == null || view.summaryMarkdown().isBlank()) {
            view = generate(userId, session, targetDate, false);
        }

        PortfolioRepository.AccountRow acc = portfolioRepository.findAccount(userId).orElse(null);
        List<Long> boundIds = acc == null ? List.of() : parseLongList(acc.pushChannelIdsJson());
        List<PushChannel> targets = resolveTargetChannels(userId, boundIds);
        if (targets.isEmpty()) {
            throw new IllegalArgumentException("您尚未配置或启用任何推送渠道，请先前往「推送渠道」配置企业微信、飞书、钉钉或邮箱");
        }

        String title = PortfolioBriefingEngine.buildPushTitle(view);
        String md = PortfolioBriefingEngine.formatPushMarkdown(view);
        LocalDateTime now = LocalDateTime.now(clock);
        Report virtualReport = buildVirtualReport(targetDate, now, title, view.marketSummary(), md);

        int sent = 0;
        int failed = 0;
        for (PushChannel ch : targets) {
            try {
                pushDispatcher.sendOne(ch, virtualReport);
                sent++;
            } catch (Exception e) {
                failed++;
                log.warn("推送持仓时段研判失败 user={} session={} channel={}: {}",
                        userId, session, ch.getId(), e.getMessage());
            }
        }
        if (sent > 0) {
            briefingRepository.markPushed(userId, targetDate, session);
        }
        return new PushReportResponse(sent, failed, title, view.marketSummary(), md);
    }

    /**
     * 定时任务入口：在工作日盘前（08:40）/ 午间（12:00）/ 盘后（15:20）为全部有持仓的用户自动生成归档，
     * 并为开启自动推送的用户做 CAS 幂等分发。
     */
    public int runScheduledSession(String sessionType) {
        String session = normalizeSession(sessionType);
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDate today = now.toLocalDate();
        List<Long> userIds = portfolioRepository.findUserIdsWithHoldings();
        int generated = 0;

        for (Long userId : userIds) {
            try {
                BriefingReportView report = generate(userId, session, today, false);
                generated++;

                PortfolioRepository.AccountRow acc = portfolioRepository.findAccount(userId).orElse(null);
                if (acc == null || !acc.pushEnabled()) continue;

                List<PushChannel> targets = resolveTargetChannels(userId, parseLongList(acc.pushChannelIdsJson()));
                if (targets.isEmpty()) continue;

                String title = PortfolioBriefingEngine.buildPushTitle(report);
                String md = PortfolioBriefingEngine.formatPushMarkdown(report);
                Report virtualReport = buildVirtualReport(today, now, title, report.marketSummary(), md);
                Map<Long, Report> byChannel = new LinkedHashMap<>();
                for (PushChannel ch : targets) byChannel.put(ch.getId(), virtualReport);

                String slotKey = "portfolio_briefing_" + session.toLowerCase(Locale.ROOT);
                PushDispatcher.DispatchResult res = pushDispatcher.dispatchScheduledByChannel(
                        userId, byChannel, slotKey, today);
                if (res.ok() > 0) {
                    briefingRepository.markPushed(userId, today, session);
                    if (PortfolioBriefingDTO.SESSION_POST_MARKET.equals(session)) {
                        portfolioRepository.markHealthPushed(userId, today);
                    }
                }
            } catch (Exception e) {
                log.warn("定时生成/推送持仓时段研判失败 user={} session={}: {}", userId, session, e.getMessage());
            }
        }
        return generated;
    }

    // ------------------------------------------------------------------
    // 47 池候选 ETF 零东财外呼构建
    // ------------------------------------------------------------------

    private List<PortfolioBriefingEngine.EtfCandidateFacts> buildEtfCandidates(
            MarketPulseDTO.PulseSnapshot pulse, LocalDate today) {
        List<IndexFundPool.Fund> pool = indexFundPool.withEtf();
        if (pool == null || pool.isEmpty()) return List.of();

        // 1. 单次腾讯批量行情（47 只一次打完）
        List<String> symbols = new ArrayList<>(pool.size());
        List<String> etfCodes = new ArrayList<>(pool.size());
        List<MarketValuationHistoryService.Key> valKeys = new ArrayList<>();
        for (IndexFundPool.Fund f : pool) {
            if (f.etfCode() == null) continue;
            etfCodes.add(f.etfCode());
            String m = InstrumentCode.guessMarket(f.etfCode());
            if (m != null) symbols.add(m.toLowerCase(Locale.ROOT) + f.etfCode());
            if (f.indexCode() != null && f.percentileMethod() != null) {
                valKeys.add(new MarketValuationHistoryService.Key(f.indexCode(), f.percentileMethod()));
            }
        }

        Map<String, MarketDataClient.EtfQuote> quotes = Map.of();
        try {
            quotes = altQuoteSource.fetchTencentQuotesBySymbols(symbols);
        } catch (Exception e) {
            log.debug("候选 ETF 腾讯批量行情降级: {}", e.getMessage());
        }

        // 2. 批量读本地指数 PE 分位（零外呼）
        Map<String, MarketValuationHistory> valMap = Map.of();
        try {
            valMap = valuationHistoryService.latestForIndices(valKeys);
        } catch (Exception ignored) {
            // optional
        }

        // 3. 批量读本地 ETF 1 年日线（零外呼）
        Map<String, List<EtfPriceSeriesSelector.Point>> pointsByCode = new HashMap<>();
        try {
            List<EtfPriceHistory> hist = etfPriceHistoryService.latestBatch(
                    etfCodes, today.minusDays(400), EtfPriceHistoryService.QFQ);
            if (hist != null) {
                for (EtfPriceHistory h : hist) {
                    if (h.getFundCode() == null || h.getTradeDate() == null || h.getClose() == null) continue;
                    pointsByCode.computeIfAbsent(h.getFundCode(), k -> new ArrayList<>())
                            .add(new EtfPriceSeriesSelector.Point(
                                    h.getTradeDate(), h.getClose(), h.getSource(), h.getAdjustmentType()));
                }
            }
        } catch (Exception ignored) {
            // optional
        }

        // 4. 映射 MarketPulse 已有 ETF 信号
        Map<String, MarketPulseDTO.EtfPulseCard> pulseCardMap = new HashMap<>();
        if (pulse != null && pulse.etfs() != null) {
            for (MarketPulseDTO.EtfPulseCard c : pulse.etfs()) {
                if (c.code() != null) pulseCardMap.put(c.code(), c);
            }
        }

        List<PortfolioBriefingEngine.EtfCandidateFacts> out = new ArrayList<>(pool.size());
        for (IndexFundPool.Fund f : pool) {
            String code = f.etfCode();
            if (code == null) continue;
            MarketDataClient.EtfQuote q = quotes.get(code);
            MarketValuationHistory mv = f.indexCode() == null ? null : valMap.get(f.indexCode());
            MarketPulseDTO.EtfPulseCard pc = pulseCardMap.get(code);

            BigDecimal pricePct = null;
            String trendKey = "UNKNOWN";
            List<EtfPriceSeriesSelector.Point> pts = pointsByCode.get(code);
            if (pts != null && pts.size() >= 20) {
                List<PricePositionCalculator.Bar> bars = EtfPriceSeriesSelector.select(pts, 280);
                if (bars.size() >= 20) {
                    PricePosition pp = PricePositionCalculator.compute(bars);
                    if (pp != null && pp.isAvailable()) pricePct = pp.getPricePercentile();
                    if (bars.size() >= 60) {
                        BigDecimal last = q != null && q.price() != null ? q.price() : bars.get(bars.size() - 1).close();
                        BigDecimal ma20 = avgClose(bars, 20);
                        BigDecimal ma60 = avgClose(bars, 60);
                        if (last != null && ma20 != null && ma60 != null) {
                            if (last.compareTo(ma20) >= 0 && ma20.compareTo(ma60) >= 0) trendKey = "UP";
                            else if (last.compareTo(ma20) < 0 && ma20.compareTo(ma60) < 0) trendKey = "DOWN";
                            else trendKey = "SIDEWAYS";
                        }
                    }
                }
            }

            String etfName = f.etfName() != null ? f.etfName() : f.indexName();
            String assetGroup = TonghuashunHoldingsParser.inferAssetGroup(InstrumentCode.ETF, code, etfName);
            out.add(new PortfolioBriefingEngine.EtfCandidateFacts(
                    f,
                    assetGroup,
                    q != null ? q.price() : null,
                    q != null ? q.pctChange() : null,
                    q != null ? q.premiumRatePct() : null,
                    mv != null ? mv.getPeTtm() : null,
                    mv != null ? mv.getPePercentile() : null,
                    pricePct,
                    trendKey,
                    pc != null ? pc.signal() : null,
                    pc != null ? pc.headline() : null));
        }
        return out;
    }

    // ------------------------------------------------------------------
    // Demo 演示研判 & 序列化辅助
    // ------------------------------------------------------------------

    private BriefingReportView buildDemoBriefing(String session, LocalDate targetDate) {
        LocalDateTime now = LocalDateTime.now(clock);
        PortfolioOverviewView demoOverview = portfolioService.demoOverview();
        List<BriefingEventItem> demoEvents = List.of(
                new BriefingEventItem("DEMO-1", "央行重申保持流动性合理充裕，支持实体经济与资本市场平稳运行",
                        "示范政策快讯", now.format(TIME_FMT), MarketPulseDTO.TIER_L1, "L1 政策重磅",
                        "POSITIVE", "偏利好", List.of("510300", "510880"), List.of("沪深300ETF", "红利ETF"), null),
                new BriefingEventItem("DEMO-2", "纳斯达克隔夜上涨 +1.35%，但场内跨境 ETF 实时溢价走阔至 3.7%",
                        "全球外盘风向", now.format(TIME_FMT), "GLOBAL", "隔夜/外盘风向",
                        "POSITIVE", "偏利好", List.of("513100"), List.of("纳指ETF"), null)
        );
        PortfolioBriefingEngine.ComputedBriefing computed = PortfolioBriefingEngine.compute(
                session, demoOverview, null, demoEvents, List.of());
        String md = PortfolioBriefingEngine.buildRuleSummaryMarkdown(session, targetDate, demoOverview, computed);
        return PortfolioBriefingEngine.toView(
                0L, targetDate, session, computed, md, false, false, now,
                List.of(new BriefingHistorySlot(0L, targetDate.toString(), session,
                        PortfolioBriefingDTO.sessionLabel(session), false, false, now.format(TIME_FMT))));
    }

    private List<BriefingHistorySlot> listHistory(Long userId) {
        return briefingRepository.listRecentSlots(userId, 500).stream()
                .map(r -> new BriefingHistorySlot(
                        r.id(), r.tradeDate().toString(), r.sessionType(),
                        PortfolioBriefingDTO.sessionLabel(r.sessionType()),
                        r.aiGenerated(), r.pushed(),
                        r.generatedAt() == null ? null : r.generatedAt().format(TIME_FMT)))
                .toList();
    }

    private BriefingReportView deserializeRow(
            PortfolioBriefingRepository.BriefingRow r, List<BriefingHistorySlot> history) {
        List<BriefingEventItem> events = readJsonList(r.headlineEventsJson(), new TypeReference<>() {});
        List<HoldingBriefingImpact> impacts = readJsonList(r.holdingImpactsJson(), new TypeReference<>() {});
        List<EtfOpportunityPick> picks = readJsonList(r.etfPicksJson(), new TypeReference<>() {});
        int bull = 0, bear = 0, mix = 0, neu = 0;
        for (HoldingBriefingImpact i : impacts) {
            switch (i.impactKey()) {
                case "BULLISH" -> bull++;
                case "BEARISH" -> bear++;
                case "MIXED" -> mix++;
                default -> neu++;
            }
        }
        return new BriefingReportView(
                r.id(), r.tradeDate().toString(), r.sessionType(),
                PortfolioBriefingDTO.sessionLabel(r.sessionType()),
                r.marketSummary(), bull, bear, mix, neu,
                events, impacts, picks, r.summaryMarkdown(),
                r.aiGenerated(), r.pushed(),
                r.generatedAt() == null ? null : r.generatedAt().format(TIME_FMT),
                history, PortfolioDTO.DISCLAIMER);
    }

    private List<PushChannel> resolveTargetChannels(Long userId, List<Long> boundIds) {
        List<PushChannel> enabled = pushChannelService.listEnabledByUser(userId);
        if (enabled == null || enabled.isEmpty()) return List.of();
        if (boundIds == null || boundIds.isEmpty()) return enabled;
        Set<Long> set = new LinkedHashSet<>(boundIds);
        List<PushChannel> filtered = enabled.stream().filter(c -> set.contains(c.getId())).toList();
        return filtered.isEmpty() ? enabled : filtered;
    }

    private List<BriefingEventItem> loadNewsRadarAndCalendarEvents(
            String session, LocalDate targetDate, LocalDateTime now, PortfolioOverviewView overview) {
        List<BriefingEventItem> out = new ArrayList<>();

        // 1. 拉取对应时段窗口的持久化多源实时资讯（盘前严格按上一交易日 15:00 至今日开盘前，覆盖周末与节假日）
        if (newsRadarRepository != null) {
            try {
                LocalDate effectiveDate = targetDate != null ? targetDate : now.toLocalDate();
                LocalDateTime since;
                LocalDateTime until;
                if (PortfolioBriefingDTO.SESSION_PRE_MARKET.equals(session)) {
                    LocalDate prevTradingDay = ChinaTradingCalendar.previousTradingDay(effectiveDate);
                    since = prevTradingDay.atTime(15, 0);
                    LocalDateTime preOpenCut = effectiveDate.atTime(9, 25);
                    until = effectiveDate.equals(now.toLocalDate()) && now.isBefore(preOpenCut) ? now : preOpenCut;
                } else if (PortfolioBriefingDTO.SESSION_MIDDAY.equals(session)) {
                    since = effectiveDate.atTime(8, 30);
                    until = effectiveDate.equals(now.toLocalDate()) ? now : effectiveDate.atTime(13, 0);
                } else {
                    since = effectiveDate.atStartOfDay();
                    until = effectiveDate.equals(now.toLocalDate()) ? now : effectiveDate.atTime(23, 59, 59);
                }
                List<NewsRadarRepository.StoredNewsRow> rows = newsRadarRepository.queryPublishedBetween(since, until, 120);
                for (NewsRadarRepository.StoredNewsRow r : rows) {
                    NewsRadarRuleEngine.AnalyzedNews n = r.news();
                    if (n == null || NewsRadarRuleEngine.isHardNoise(n.title(), n.content())) continue;
                    String pol = switch (n.polarity()) {
                        case NewsRadarDTO.POLARITY_BULLISH -> "POSITIVE";
                        case NewsRadarDTO.POLARITY_BEARISH -> "NEGATIVE";
                        default -> "NEUTRAL";
                    };
                    String polLabel = switch (n.polarity()) {
                        case NewsRadarDTO.POLARITY_BULLISH -> "偏利好";
                        case NewsRadarDTO.POLARITY_BEARISH -> "偏利空";
                        case NewsRadarDTO.POLARITY_MIXED -> "多空交织";
                        default -> "中性";
                    };
                    String title = n.aiRefined() && n.aiNote() != null && !n.aiNote().isBlank()
                            ? (n.title() + "【AI精标：" + n.aiNote() + "】")
                            : n.title();
                    String src = n.corroboratedSources().size() >= 2
                            ? String.join("/", n.corroboratedSources()) + "（多源印证）"
                            : n.source();
                    // 完整保留已精标的逐 ETF 传导映射，杜绝丢失 AI 语义精标与跨资产正反传导结论
                    List<String> mappedCodes = new ArrayList<>();
                    List<String> mappedNames = new ArrayList<>();
                    if (n.impacts() != null) {
                        for (NewsRadarDTO.ImpactTarget it : n.impacts()) {
                            if (it.code() != null && it.relevanceScore() >= 74) {
                                mappedCodes.add(it.code());
                                mappedNames.add(it.name() + "(" + it.directionLabel() + ")");
                            }
                        }
                    }
                    out.add(new BriefingEventItem(
                            "RADAR:" + n.fingerprint(),
                            title,
                            src,
                            n.publishedAt().format(TIME_FMT),
                            n.tier(),
                            n.tierLabel(),
                            pol,
                            polLabel,
                            List.copyOf(mappedCodes),
                            List.copyOf(mappedNames),
                            n.url()));
                }
            } catch (Exception e) {
                log.debug("持仓三时段研判读取多源资讯库跳过: {}", e.getMessage());
            }
        }

        // 2. 注入未来 48 小时命中的重磅宏观财经日程前瞻（事前预警）
        if (macroCalendarService != null) {
            try {
                Map<String, String> holdingMap = new LinkedHashMap<>();
                for (HoldingView h : overview.holdings()) {
                    holdingMap.put(h.rawCode(), h.name());
                }
                NewsRadarDTO.MacroCalendarResponse cal = macroCalendarService.upcomingEvents(2, holdingMap);
                for (NewsRadarDTO.MacroCalendarEvent ev : cal.events()) {
                    if (ev.importance() < 3 && !ev.hitsUserHolding()) continue;
                    String title = "【财经日程前瞻 · " + ev.countdownLabel() + "】" + ev.country() + " " + ev.title()
                            + (ev.forecast() != null && !ev.forecast().isBlank() ? "（预期 " + ev.forecast() + ev.unit() + "）" : "");
                    out.add(new BriefingEventItem(
                            "CAL:" + ev.id(),
                            title,
                            "未来重磅财经日历",
                            ev.eventTime(),
                            MarketPulseDTO.TIER_L2,
                            "日程前瞻",
                            "NEUTRAL",
                            "重磅日程",
                            List.of(),
                            List.of(),
                            null));
                    if (out.size() >= 90) break;
                }
            } catch (Exception e) {
                log.debug("持仓三时段研判注入财经日历跳过: {}", e.getMessage());
            }
        }
        return out;
    }

    private static Report buildVirtualReport(LocalDate today, LocalDateTime now,
                                             String title, String summary, String markdown) {
        Report r = new Report();
        r.setId(0L);
        r.setEdition("portfolio_briefing");
        r.setReportDate(today);
        r.setDisplayTime(now.toLocalTime().withSecond(0).withNano(0));
        r.setTitle(title);
        r.setSummary(summary);
        r.setContent(markdown);
        r.setCreatedAt(now);
        return r;
    }

    private String normalizeSession(String raw) {
        if (raw == null || raw.isBlank()) return defaultSessionType();
        String up = raw.trim().toUpperCase(Locale.ROOT);
        return switch (up) {
            case PortfolioBriefingDTO.SESSION_PRE_MARKET,
                    PortfolioBriefingDTO.SESSION_MIDDAY,
                    PortfolioBriefingDTO.SESSION_POST_MARKET -> up;
            default -> defaultSessionType();
        };
    }

    private static BigDecimal avgClose(List<PricePositionCalculator.Bar> bars, int n) {
        if (bars.size() < n) return null;
        BigDecimal sum = BigDecimal.ZERO;
        for (int i = bars.size() - n; i < bars.size(); i++) {
            sum = sum.add(bars.get(i).close());
        }
        return sum.divide(BigDecimal.valueOf(n), 4, RoundingMode.HALF_UP);
    }

    private static boolean isUsableAiReply(String reply) {
        if (reply == null || reply.isBlank()) return false;
        String trimmed = reply.trim();
        return !trimmed.startsWith("AI 服务暂未配置")
                && !trimmed.startsWith("AI 调用失败")
                && !trimmed.startsWith("AI 返回")
                && !trimmed.startsWith("AI 输出被")
                && !trimmed.startsWith("AI 只返回了")
                && trimmed.length() >= 80;
    }

    private static String writeJson(Object obj) {
        try {
            return MAPPER.writeValueAsString(obj);
        } catch (Exception e) {
            return "[]";
        }
    }

    private static <T> List<T> readJsonList(String json, TypeReference<List<T>> type) {
        if (json == null || json.isBlank()) return List.of();
        try {
            List<T> list = MAPPER.readValue(json, type);
            return list == null ? List.of() : list;
        } catch (Exception ignored) {
            return List.of();
        }
    }

    private static List<Long> parseLongList(String json) {
        return readJsonList(json, new TypeReference<>() {});
    }
}

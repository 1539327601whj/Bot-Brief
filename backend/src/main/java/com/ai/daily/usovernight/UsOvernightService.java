package com.ai.daily.usovernight;

import com.ai.daily.entity.PushChannel;
import com.ai.daily.entity.Report;
import com.ai.daily.newsradar.NewsRadarRepository;
import com.ai.daily.newsradar.NewsRadarRepository.StoredNewsRow;
import com.ai.daily.newsradar.NewsRadarRuleEngine.AnalyzedNews;
import com.ai.daily.portfolio.PortfolioRepository;
import com.ai.daily.portfolio.PortfolioRepository.AccountRow;
import com.ai.daily.screener.ChinaTradingCalendar;
import com.ai.daily.screener.GlobalBenchmarkKlineRepository.DailyBarRow;
import com.ai.daily.screener.MarketPulseRuleEngine.RawQuote;
import com.ai.daily.screener.MarketQuotesKlineRepository;
import com.ai.daily.service.AiClientService;
import com.ai.daily.service.AiClientService.AiMessage;
import com.ai.daily.service.PushChannelService;
import com.ai.daily.service.push.PushDispatcher;
import com.ai.daily.usovernight.UsOvernightDTO.AfterHoursAlertItem;
import com.ai.daily.usovernight.UsOvernightDTO.EtfTimelineCheck;
import com.ai.daily.usovernight.UsOvernightDTO.HistorySlot;
import com.ai.daily.usovernight.UsOvernightDTO.HolidayWindowSummary;
import com.ai.daily.usovernight.UsOvernightDTO.NewsEvidenceItem;
import com.ai.daily.usovernight.UsOvernightDTO.OutcomeRefreshResponse;
import com.ai.daily.usovernight.UsOvernightDTO.PreMarketUsOvernightExcerpt;
import com.ai.daily.usovernight.UsOvernightDTO.PushResponse;
import com.ai.daily.usovernight.UsOvernightDTO.RankedMoverItem;
import com.ai.daily.usovernight.UsOvernightDTO.ThemeObservationCard;
import com.ai.daily.usovernight.UsOvernightDTO.UsOvernightBriefingView;
import com.ai.daily.usovernight.UsOvernightDTO.UsQuoteItem;
import com.ai.daily.usovernight.UsOvernightDTO.VerificationLedgerView;
import com.ai.daily.usovernight.UsOvernightDTO.VolatilityShadowResult;
import com.ai.daily.usovernight.UsOvernightEngine.ComputedBriefing;
import com.ai.daily.usovernight.UsOvernightEngine.DedupAttributionSummary;
import com.ai.daily.usovernight.UsOvernightEngine.EngineInput;
import com.ai.daily.usovernight.UsOvernightEngine.MappedEtfSpec;
import com.ai.daily.usovernight.UsOvernightEngine.UsWatchSpec;
import com.ai.daily.usovernight.UsOvernightMarketClient.MinutePoint;
import com.ai.daily.usovernight.UsOvernightMarketClient.RawOvernightNews;
import com.ai.daily.usovernight.UsOvernightMarketClient.RawUsQuote;
import com.ai.daily.usovernight.UsOvernightRepository.AttributionRow;
import com.ai.daily.usovernight.UsOvernightRepository.BriefingRow;
import com.ai.daily.usovernight.UsOvernightRepository.OutcomeRow;
import com.ai.daily.usovernight.UsOvernightRepository.SessionRow;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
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
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 「美股隔夜复盘与 A 股开盘观察」全链路编排服务（ADR-043）。
 */
@Slf4j
@Service
public class UsOvernightService {

    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final DateTimeFormatter HM_FMT = DateTimeFormatter.ofPattern("HH:mm");
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private final UsOvernightRepository repository;
    private final UsOvernightMarketClient marketClient;
    @Nullable
    private final NewsRadarRepository newsRadarRepository;
    @Nullable
    private final MarketQuotesKlineRepository klineRepository;
    @Nullable
    private final AiClientService aiClientService;
    @Nullable
    private final PushChannelService pushChannelService;
    @Nullable
    private final PushDispatcher pushDispatcher;
    @Nullable
    private final PortfolioRepository portfolioRepository;
    private final Clock clock;

    private record StoredRankingsPayload(
            List<UsQuoteItem> benchmarks,
            List<RankedMoverItem> sectorTopUp,
            List<RankedMoverItem> sectorTopDown,
            List<RankedMoverItem> allSectors,
            List<RankedMoverItem> thematicTopUp,
            List<RankedMoverItem> thematicTopDown,
            List<RankedMoverItem> allThematics,
            List<UsQuoteItem> controls
    ) {
    }

    private record StoredObservationsPayload(
            List<ThemeObservationCard> opportunityCards,
            List<ThemeObservationCard> avoidCards,
            List<ThemeObservationCard> waitCards
    ) {
    }

    @Autowired
    public UsOvernightService(
            UsOvernightRepository repository,
            UsOvernightMarketClient marketClient,
            @Nullable NewsRadarRepository newsRadarRepository,
            @Nullable MarketQuotesKlineRepository klineRepository,
            @Nullable AiClientService aiClientService,
            @Nullable PushChannelService pushChannelService,
            @Nullable PushDispatcher pushDispatcher,
            @Nullable PortfolioRepository portfolioRepository) {
        this(repository, marketClient, newsRadarRepository, klineRepository, aiClientService,
                pushChannelService, pushDispatcher, portfolioRepository, Clock.system(UsTradingCalendar.SHANGHAI));
    }

    UsOvernightService(
            UsOvernightRepository repository,
            UsOvernightMarketClient marketClient,
            @Nullable NewsRadarRepository newsRadarRepository,
            @Nullable MarketQuotesKlineRepository klineRepository,
            @Nullable AiClientService aiClientService,
            @Nullable PushChannelService pushChannelService,
            @Nullable PushDispatcher pushDispatcher,
            @Nullable PortfolioRepository portfolioRepository,
            Clock clock) {
        this.repository = repository;
        this.marketClient = marketClient;
        this.newsRadarRepository = newsRadarRepository;
        this.klineRepository = klineRepository;
        this.aiClientService = aiClientService;
        this.pushChannelService = pushChannelService;
        this.pushDispatcher = pushDispatcher;
        this.portfolioRepository = portfolioRepository;
        this.clock = clock;
    }

    // =========================================================================
    // 1. 读侧（纯读归档，绝不因刷新页面重复耗用 AI）
    // =========================================================================

    public UsOvernightBriefingView getBriefing(
            @Nullable LocalDate targetDate, @Nullable LocalDate usDate, boolean demoMode) {
        LocalDate today = LocalDate.now(clock);
        LocalDate effectiveA = targetDate != null ? targetDate : ChinaTradingCalendar.nextOrSameTradingDay(today);
        List<HistorySlot> history = listHistorySlots();
        VerificationLedgerView ledger = getVerificationLedger(30);

        Optional<BriefingRow> rowOpt;
        if (usDate != null) {
            rowOpt = repository.findLatestByUsDate(usDate);
        } else if (targetDate != null) {
            rowOpt = repository.findLatestByTargetDate(targetDate);
        } else {
            rowOpt = repository.findLatestByTargetDate(effectiveA).or(repository::findLatestOverall);
        }

        if (rowOpt.isEmpty()) {
            if (demoMode) {
                return buildDemoBriefing(history, ledger);
            }
            return emptyView(effectiveA, history, ledger);
        }
        return toView(rowOpt.get(), history, ledger);
    }

    public VerificationLedgerView getVerificationLedger(int lookbackDays) {
        int safe = Math.max(7, Math.min(90, lookbackDays));
        try {
            LocalDate from = LocalDate.now(clock).minusDays(safe);
            return UsOvernightEngine.aggregateVerificationLedger(
                    safe, repository.findRecentVerificationRows(from, 600));
        } catch (Exception e) {
            log.debug("读取美股隔夜验证账本跳过：{}", e.getMessage());
            return UsOvernightEngine.aggregateVerificationLedger(safe, List.of());
        }
    }

    /** 供 08:40 盘前 ETF 简报只读接入 3–5 行摘要（零额外 AI 消耗、不改现有盘前评分与仓位规则）。 */
    public Optional<PreMarketUsOvernightExcerpt> findPreMarketExcerpt(LocalDate targetATradeDate) {
        if (targetATradeDate == null) return Optional.empty();
        try {
            Optional<BriefingRow> rowOpt = repository.findLatestByTargetDate(targetATradeDate);
            if (rowOpt.isEmpty()) return Optional.empty();
            UsOvernightBriefingView view = toView(rowOpt.get(), List.of(), null);
            return Optional.ofNullable(UsOvernightEngine.buildPreMarketExcerpt(view));
        } catch (Exception e) {
            log.debug("读取盘前美股隔夜摘要跳过：{}", e.getMessage());
            return Optional.empty();
        }
    }

    /** 08:40 盘前简报实际外发时回写推送留痕至对应的不可变 briefing_id。 */
    public void recordPreMarketPushTrace(Long briefingId, String excerptText) {
        if (briefingId == null || briefingId <= 0) return;
        try {
            repository.recordPushTrace(briefingId, LocalDateTime.now(clock), excerptText);
        } catch (Exception e) {
            log.debug("回写美股隔夜盘前推送留痕跳过 briefingId={}: {}", briefingId, e.getMessage());
        }
    }

    // =========================================================================
    // 2. 06:15 每晚纯量化落库（覆盖周六与国内长假，0 AI 消耗）
    // =========================================================================

    public boolean captureUsCloseSession(@Nullable LocalDate expectedUsDate) {
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDate usDate = expectedUsDate != null
                ? expectedUsDate
                : UsTradingCalendar.justClosedUsSessionForBeijingMorning(now.toLocalDate());
        if (usDate == null || !UsTradingCalendar.isUsTradingDay(usDate)) {
            log.info("美股常规盘快照跳过：北京时间 {} 前一美东日非美股交易日", now.toLocalDate());
            return false;
        }
        List<String> notes = new ArrayList<>();
        Map<String, RawUsQuote> quotes = marketClient.fetchUsUniverseQuotes(now, notes);
        if (quotes.isEmpty()) {
            log.warn("06:15 采集美股常规盘行情为空（usDate={}）", usDate);
            return false;
        }
        persistSessionSnapshot(usDate, quotes, notes, now);
        log.info("美股常规盘快照已独立归档：us_trade_date={}，采集标的 {} 只", usDate, quotes.size());
        return true;
    }

    // =========================================================================
    // 3. 08:15 盘前冻结判断（每日最多 1 次 AI）/ 手动刷新（追加新版本，不覆写旧版）
    // =========================================================================

    public UsOvernightBriefingView generateBriefing(
            @Nullable LocalDate requestedATradeDate, String stage, boolean allowAi) {
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDate today = now.toLocalDate();
        LocalDate targetATradeDate = requestedATradeDate != null
                ? requestedATradeDate
                : ChinaTradingCalendar.nextOrSameTradingDay(today);

        List<LocalDate> expectedUsDates = UsTradingCalendar.usSessionsForATradeDate(targetATradeDate);
        boolean usClosed = expectedUsDates.isEmpty();
        LocalDate latestUsDate = usClosed ? null : expectedUsDates.get(expectedUsDates.size() - 1);
        String closedReason = usClosed ? UsTradingCalendar.closedReasonForATradeDate(targetATradeDate) : null;

        List<String> notes = new ArrayList<>();
        Map<String, RawUsQuote> rawQuotes = Map.of();
        Map<String, VolatilityShadowResult> volShadow = new LinkedHashMap<>();
        HolidayWindowSummary holidayWindow = new HolidayWindowSummary(
                false, expectedUsDates.stream().map(LocalDate::toString).toList(),
                List.of(), false, null, List.of());

        if (!usClosed && latestUsDate != null) {
            // 1. 拉取最新美股常规盘与盘后延展行情，并顺手落库当晚独立快照
            rawQuotes = marketClient.fetchUsUniverseQuotes(now, notes);
            if (!rawQuotes.isEmpty()) {
                persistSessionSnapshot(latestUsDate, rawQuotes, notes, now);
            }
            // 2. 60 日波动率影子试算（带 SOXX 等未复权拆股硬熔断）+ 国内长假多晚连乘
            Map<LocalDate, BigDecimal> spxDaily = marketClient.fetchSinaUsDailyCloses(".inx", today);
            RawUsQuote spxQ = rawQuotes.get("SPX");
            BigDecimal spxPct = (spxQ != null && latestUsDate.equals(spxQ.regularSessionDate())) ? spxQ.pctChange() : null;

            Map<String, Map<LocalDate, BigDecimal>> dailyPctForHoliday = new LinkedHashMap<>();
            if (expectedUsDates.size() > 1) {
                populateDailyPctFromSeries("SPX", spxDaily, expectedUsDates, dailyPctForHoliday);
            }
            for (UsWatchSpec spec : UsOvernightEngine.US_WATCH_CATALOG) {
                if (!UsOvernightDTO.BUCKET_SECTOR_SPDR.equals(spec.bucket())
                        && !UsOvernightDTO.BUCKET_THEMATIC.equals(spec.bucket())) {
                    continue;
                }
                RawUsQuote q = rawQuotes.get(spec.ticker());
                if (spec.sinaDailySymbol() == null) continue;
                Map<LocalDate, BigDecimal> closes = marketClient.fetchSinaUsDailyCloses(spec.sinaDailySymbol(), today);
                if (q != null && latestUsDate.equals(q.regularSessionDate()) && q.pctChange() != null && spxPct != null) {
                    BigDecimal excess = q.pctChange().subtract(spxPct).setScale(2, RoundingMode.HALF_UP);
                    volShadow.put(spec.ticker(),
                            UsOvernightEngine.evaluateVolatilityShadow(latestUsDate, excess, closes, spxDaily));
                }
                if (expectedUsDates.size() > 1) {
                    populateDailyPctFromSeries(spec.ticker(), closes, expectedUsDates, dailyPctForHoliday);
                }
            }
            if (expectedUsDates.size() > 1) {
                for (String extra : List.of("IXIC", "HXC")) {
                    UsWatchSpec sp = UsOvernightEngine.byTicker(extra);
                    if (sp != null && sp.sinaDailySymbol() != null) {
                        populateDailyPctFromSeries(extra,
                                marketClient.fetchSinaUsDailyCloses(sp.sinaDailySymbol(), today),
                                expectedUsDates, dailyPctForHoliday);
                    }
                }
                holidayWindow = UsOvernightEngine.evaluateHolidayWindow(expectedUsDates, dailyPctForHoliday);
            }
        }

        // 3. 汇聚隔夜专用新闻候选（复用持久化 NewsRadar + 华尔街见闻美股/新浪美股，严格卡死 <= infoCutoffAt）
        LocalDateTime newsFrom = latestUsDate != null
                ? UsTradingCalendar.regularCloseBeijing(UsTradingCalendar.previousUsTradingDay(latestUsDate)).minusHours(2)
                : now.minusHours(24);
        List<RawOvernightNews> rawNews = collectOvernightNewsCandidates(newsFrom, now, notes);

        // 4. 读取各映射 A 股 ETF 昨日收盘涨跌（仅作「前期涨幅较大」客观背景提示）
        Map<String, BigDecimal> yestASharePct = loadYesterdayASharePct(targetATradeDate);

        // 5. 执行纯函数决策引擎
        ComputedBriefing computed = UsOvernightEngine.compute(new EngineInput(
                targetATradeDate, latestUsDate, expectedUsDates, usClosed, closedReason,
                now, rawQuotes, volShadow, holidayWindow, rawNews, yestASharePct));

        // 6. AI 总结：每个 A 股交易日最多自动调用 1 次 DeepSeek；严格校验引用证据编号与合规禁词
        boolean aiAllowedToday = allowAi && aiClientService != null
                && (UsOvernightDTO.STAGE_MANUAL_REFRESH.equals(stage) || !repository.hasAiBriefingOnDate(targetATradeDate));
        boolean aiGenerated = false;
        String summaryMd = null;
        if (aiAllowedToday && !usClosed) {
            try {
                String reply = aiClientService.chat(
                        List.of(
                                new AiMessage("system", UsOvernightEngine.buildAiSystemPrompt()),
                                new AiMessage("user", UsOvernightEngine.buildAiUserPrompt(targetATradeDate, latestUsDate, computed))),
                        0.25, 1300, 35_000);
                if (!AiClientService.isErrorReply(reply)
                        && UsOvernightEngine.isValidAiMarkdown(reply, computed.evidences())) {
                    aiGenerated = true;
                    summaryMd = reply.trim();
                } else {
                    log.info("美股隔夜 AI 输出未通过证据编号或合规校验，自动回退确定性规则版");
                }
            } catch (Exception e) {
                log.warn("DeepSeek 生成美股隔夜复盘失败，已降级规则版：{}", e.getMessage());
            }
        }
        if (summaryMd == null) {
            summaryMd = UsOvernightEngine.buildRuleSummaryMarkdown(targetATradeDate, latestUsDate, computed);
        }

        // 7. 不可变版本落库（追加 version_no，不覆写此前冻结记录）
        int ver = repository.nextVersionNo(targetATradeDate);
        StoredRankingsPayload rankPayload = new StoredRankingsPayload(
                computed.benchmarks(),
                computed.sectorTopUp(), computed.sectorTopDown(), computed.allSectors(),
                computed.thematicTopUp(), computed.thematicTopDown(), computed.allThematics(),
                computed.controls());
        StoredObservationsPayload obsPayload = new StoredObservationsPayload(
                computed.opportunityCards(), computed.avoidCards(), computed.waitCards());

        BriefingRow toSave = new BriefingRow(
                null,
                targetATradeDate,
                ver,
                stage == null ? UsOvernightDTO.STAGE_MANUAL_REFRESH : stage,
                latestUsDate,
                writeJson(expectedUsDates.stream().map(LocalDate::toString).toList()),
                usClosed,
                closedReason,
                now,
                UsOvernightDTO.RULE_VERSION,
                computed.headlineSummary(),
                writeJson(holidayWindow),
                writeJson(rankPayload),
                writeJson(computed.afterHoursAlerts()),
                writeJson(computed.evidences()),
                writeJson(obsPayload),
                summaryMd,
                aiGenerated,
                null,
                null,
                now);
        long briefingId = repository.insertBriefing(toSave);

        // 8. 写入多对多归因表 + 初始化全映射池与基准宽基唯一结果事实表（含无信号日）
        persistAttributionsAndOutcomeSeeds(briefingId, targetATradeDate, computed);

        // 9. 若当前已在 A 股盘中或收盘后触发手动生成，立即补采一次真实盘中/收盘核验态（绝不覆写左侧冻结判断）
        if (targetATradeDate.equals(today) && ChinaTradingCalendar.isTradingDay(today)
                && !now.toLocalTime().isBefore(LocalTime.of(9, 26))) {
            try {
                refreshOutcomesNow(targetATradeDate);
            } catch (Exception e) {
                log.debug("生成后补采当日开盘/盘中核验跳过：{}", e.getMessage());
            }
        }

        BriefingRow saved = repository.findLatestByTargetDate(targetATradeDate).orElse(toSave);
        return toView(saved, listHistorySlots(), getVerificationLedger(30));
    }

    // =========================================================================
    // 4. 独立 A 股采样（09:26:30 竞价 / 10:00:15 分时 / 15:40 & 17:35 正式日线结算）
    // =========================================================================

    public OutcomeRefreshResponse captureAuctionOpen(@Nullable LocalDate targetDate) {
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDate tradeDate = targetDate != null ? targetDate : now.toLocalDate();
        ensureOutcomeSeedsExist(tradeDate);

        List<MappedEtfSpec> tracked = UsOvernightEngine.allTrackedAShareEtfs();
        List<String> syms = tracked.stream().map(MappedEtfSpec::tencentSymbol).toList();
        Map<String, RawQuote> quotes = marketClient.fetchAShareBatchQuotes(syms);

        int updated = 0;
        for (MappedEtfSpec spec : tracked) {
            RawQuote q = quotes.get(spec.tencentSymbol());
            if (q == null || q.quoteTime() == null || !tradeDate.equals(q.quoteTime().toLocalDate())) {
                continue;
            }
            // 严格仅采真实 openPrice（竞价无成交则留空，严禁拿 price 冒充开盘价）
            BigDecimal prevClose = q.prevClose();
            BigDecimal openPrice = (q.openPrice() != null && q.openPrice().signum() > 0) ? q.openPrice() : null;
            BigDecimal gap = UsOvernightEngine.pctChange(prevClose, openPrice);
            repository.updateAuctionOpen(tradeDate, spec.code(), prevClose, openPrice,
                    openPrice != null ? "AUCTION_0926" : null, now, gap, q.premiumRatePct());
            if (openPrice != null) updated++;
        }
        String summary = String.format("09:26 映射全池竞价采样完成（%s）：采到真实开盘价 %d/%d 只。",
                tradeDate, updated, tracked.size());
        return new OutcomeRefreshResponse(tradeDate.toString(), "AUCTION_0926", now.format(DT_FMT),
                updated, tracked.size(), summary);
    }

    public OutcomeRefreshResponse captureTenAmSnapshot(@Nullable LocalDate targetDate, boolean allowMinutePatch) {
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDate tradeDate = targetDate != null ? targetDate : now.toLocalDate();
        ensureOutcomeSeedsExist(tradeDate);

        Map<String, OutcomeRow> existing = repository.findOutcomesByDate(tradeDate);
        List<MappedEtfSpec> tracked = UsOvernightEngine.allTrackedAShareEtfs();
        List<String> syms = tracked.stream().map(MappedEtfSpec::tencentSymbol).toList();
        Map<String, RawQuote> quotes = marketClient.fetchAShareBatchQuotes(syms);

        int updated = 0;
        int minutePatched = 0;
        for (MappedEtfSpec spec : tracked) {
            OutcomeRow row = existing.get(spec.code());
            RawQuote q = quotes.get(spec.tencentSymbol());
            BigDecimal openPx = row != null && row.openPrice() != null ? row.openPrice()
                    : (q != null && q.quoteTime() != null && tradeDate.equals(q.quoteTime().toLocalDate())
                    && q.openPrice() != null && q.openPrice().signum() > 0 ? q.openPrice() : null);

            if (row != null && row.openPrice() == null && openPx != null && q != null) {
                repository.updateAuctionOpen(tradeDate, spec.code(), q.prevClose(), openPx,
                        "FIRST_TRADE_PATCH", now, UsOvernightEngine.pctChange(q.prevClose(), openPx), q.premiumRatePct());
            }

            boolean alreadyHas1000 = row != null && row.price1000() != null;
            if (!alreadyHas1000) {
                // 仅在 09:59–10:05 窗口内用批量报价记为 BATCH_1000；若过时补采则走限频分时 1000 点
                LocalTime lt = now.toLocalTime();
                boolean inBatchWindow = !lt.isBefore(LocalTime.of(9, 59)) && !lt.isAfter(LocalTime.of(10, 5));
                if (inBatchWindow && q != null && q.price() != null && q.quoteTime() != null
                        && tradeDate.equals(q.quoteTime().toLocalDate())) {
                    BigDecimal ret10 = UsOvernightEngine.pctChange(openPx, q.price());
                    repository.updateTenAmPoint(tradeDate, spec.code(), q.price(),
                            q.quoteTime().toLocalTime().toString(), "BATCH_1000", ret10, q.amountYuan());
                    updated++;
                } else if (allowMinutePatch && !lt.isBefore(LocalTime.of(10, 1)) && minutePatched < 12) {
                    MinutePoint mp = marketClient.fetchTencentMinutePoint(spec.tencentSymbol(), tradeDate, "1000");
                    if (mp != null && mp.price() != null) {
                        BigDecimal ret10 = UsOvernightEngine.pctChange(openPx, mp.price());
                        repository.updateTenAmPoint(tradeDate, spec.code(), mp.price(),
                                "10:00", "MINUTE_1000_PATCH", ret10, mp.cumulativeTurnoverYuan());
                        updated++;
                        minutePatched++;
                    }
                }
            }
            if (q != null && q.price() != null && q.quoteTime() != null && tradeDate.equals(q.quoteTime().toLocalDate())) {
                repository.updateLatestIntraday(tradeDate, spec.code(), q.prevClose(), openPx,
                        q.price(), q.quoteTime().format(HM_FMT), true);
            }
        }
        String summary = String.format("约 10:00 延续核验完成（%s）：新增 10:00 点位 %d 只（分时补缺 %d 只）。",
                tradeDate, updated, minutePatched);
        return new OutcomeRefreshResponse(tradeDate.toString(), "TEN_AM", now.format(DT_FMT),
                updated, tracked.size(), summary);
    }

    /** 盘中/盘后按需刷新当日核验快照（先尝试正式日线结算，未收盘则写盘中快照，绝不覆写 08:15 盘前判断）。 */
    public OutcomeRefreshResponse refreshOutcomesNow(@Nullable LocalDate targetDate) {
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDate tradeDate = targetDate != null ? targetDate : now.toLocalDate();
        ensureOutcomeSeedsExist(tradeDate);

        if (now.toLocalTime().isAfter(LocalTime.of(15, 10)) || tradeDate.isBefore(now.toLocalDate())) {
            OutcomeRefreshResponse settled = settleCloseOutcomes(tradeDate);
            if (settled.pendingCloseCount() == 0) {
                return settled;
            }
        }
        return captureTenAmSnapshot(tradeDate, true);
    }

    /**
     * 15:40 / 17:35 零外呼盘后正式日线结算：严格校验 {@code bar.tradeDate() == target_a_trade_date}，
     * 日线未到齐保持 {@code PENDING}，严禁拿昨日收盘顶替。
     */
    public OutcomeRefreshResponse settleCloseOutcomes(@Nullable LocalDate onlyDate) {
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDate today = now.toLocalDate();
        LocalDate from = onlyDate != null ? onlyDate : today.minusDays(14);
        LocalDate to = onlyDate != null ? onlyDate : today;
        List<OutcomeRow> pending = repository.findPendingOutcomes(from, to);
        if (pending.isEmpty() || klineRepository == null) {
            return new OutcomeRefreshResponse(to.toString(), "SETTLE_CLOSE", now.format(DT_FMT),
                    0, pending.size(), "当前无待结算的美股隔夜验证记录。");
        }

        Map<String, MappedEtfSpec> specByCode = new LinkedHashMap<>();
        for (MappedEtfSpec s : UsOvernightEngine.allTrackedAShareEtfs()) specByCode.put(s.code(), s);

        Set<String> symbols = new LinkedHashSet<>();
        for (OutcomeRow r : pending) {
            MappedEtfSpec s = specByCode.get(r.etfCode());
            if (s != null) symbols.add(s.tencentSymbol());
        }
        Map<String, List<DailyBarRow>> barsBySym = klineRepository.findBetweenBatchAsc(symbols, from.minusDays(10), to);

        int settled = 0;
        int stillPending = 0;
        for (OutcomeRow r : pending) {
            MappedEtfSpec s = specByCode.get(r.etfCode());
            if (s == null) continue;
            List<DailyBarRow> bars = barsBySym.get(s.tencentSymbol().toLowerCase());
            if (bars == null || bars.isEmpty()) {
                stillPending++;
                continue;
            }
            int idx = -1;
            for (int i = 0; i < bars.size(); i++) {
                if (r.targetATradeDate().equals(bars.get(i).tradeDate())) {
                    idx = i;
                    break;
                }
            }
            // 严格日期匹配：今日正式日线未入库时绝不借用昨日收盘
            if (idx < 0) {
                stillPending++;
                continue;
            }
            DailyBarRow bar = bars.get(idx);
            BigDecimal prevClose = r.prevClose() != null && r.prevClose().signum() > 0
                    ? r.prevClose()
                    : (idx > 0 ? bars.get(idx - 1).closePrice() : null);
            BigDecimal open = r.openPrice() != null ? r.openPrice() : bar.openPrice();
            BigDecimal close = bar.closePrice();
            BigDecimal openGap = UsOvernightEngine.pctChange(prevClose, open);
            BigDecimal intraday = UsOvernightEngine.pctChange(open, close);
            BigDecimal fullDay = UsOvernightEngine.pctChange(prevClose, close);

            EtfTimelineCheck tmp = UsOvernightEngine.evaluateEtfTimeline(
                    r.dedupBucket(),
                    new EtfTimelineCheck(r.etfCode(), r.etfName(), prevClose, open, r.openSource(),
                            null, openGap, r.openPremiumPct(), r.price1000(), r.price1000Time(), r.price1000Source(),
                            r.ret1000VsOpenPct(), r.turnover1000Yuan(), close, "15:00 收盘", false,
                            close, UsOvernightDTO.CLOSE_SETTLED, intraday, fullDay, null,
                            null, null, null),
                    null);

            repository.settleOfficialClose(
                    r.targetATradeDate(), r.etfCode(), prevClose, bar.openPrice(), close,
                    openGap, intraday, fullDay, now, tmp.validationStatus(), tmp.validationNote());
            settled++;
        }
        String summary = String.format("正式日线收盘结算完成：已结算 %d 笔，待日线到齐 %d 笔。", settled, stillPending);
        return new OutcomeRefreshResponse(to.toString(), "SETTLE_CLOSE", now.format(DT_FMT),
                settled, stillPending, summary);
    }

    // =========================================================================
    // 5. 手动一键推送（严守企微 4096 字节；不新增凌晨自动推送）
    // =========================================================================

    public PushResponse pushNow(Long userId, @Nullable LocalDate targetDate) {
        LocalDate tradeDate = targetDate != null
                ? targetDate
                : ChinaTradingCalendar.nextOrSameTradingDay(LocalDate.now(clock));
        UsOvernightBriefingView view = getBriefing(tradeDate, null, false);
        if (!view.available()) {
            view = generateBriefing(tradeDate, UsOvernightDTO.STAGE_MANUAL_REFRESH, true);
        }
        if (pushChannelService == null || pushDispatcher == null) {
            throw new IllegalStateException("推送分发服务未初始化");
        }
        List<PushChannel> channels = resolveChannelsForUser(userId);
        if (channels.isEmpty()) {
            throw new IllegalArgumentException("您尚未配置或启用任何推送渠道，请先前往「推送渠道」配置");
        }
        String title = UsOvernightEngine.buildPushTitle(view);
        String md = UsOvernightEngine.formatCompactPushMarkdown(view);
        LocalDateTime now = LocalDateTime.now(clock);
        Report r = new Report();
        r.setId(0L);
        r.setEdition("us_overnight_briefing");
        r.setReportDate(tradeDate);
        r.setDisplayTime(now.toLocalTime().withSecond(0).withNano(0));
        r.setTitle(title);
        r.setSummary(view.headlineSummary());
        r.setContent(md);
        r.setCreatedAt(now);

        int sent = 0, failed = 0;
        for (PushChannel ch : channels) {
            try {
                pushDispatcher.sendOne(ch, r);
                sent++;
            } catch (Exception e) {
                failed++;
                log.warn("手动推送美股隔夜复盘失败 user={} ch={}: {}", userId, ch.getId(), e.getMessage());
            }
        }
        if (sent > 0 && view.briefingId() != null) {
            PreMarketUsOvernightExcerpt excerpt = UsOvernightEngine.buildPreMarketExcerpt(view);
            repository.recordPushTrace(view.briefingId(), now,
                    excerpt == null ? view.headlineSummary() : String.join("\n", excerpt.summaryLines()));
        }
        return new PushResponse(sent, failed, title, view.headlineSummary(), md);
    }

    // =========================================================================
    // 内部数据拼装与演示视图（含 12-30/12-31 真实验证样例结构）
    // =========================================================================

    private void persistSessionSnapshot(
            LocalDate usDate, Map<String, RawUsQuote> rawQuotes, List<String> notes, LocalDateTime now) {
        try {
            Map<String, RawUsQuote> idx = new LinkedHashMap<>();
            Map<String, RawUsQuote> sec = new LinkedHashMap<>();
            Map<String, RawUsQuote> th = new LinkedHashMap<>();
            Map<String, RawUsQuote> ctl = new LinkedHashMap<>();
            Map<String, RawUsQuote> ah = new LinkedHashMap<>();
            for (UsWatchSpec sp : UsOvernightEngine.US_WATCH_CATALOG) {
                RawUsQuote q = rawQuotes.get(sp.ticker());
                if (q == null) continue;
                switch (sp.bucket()) {
                    case UsOvernightDTO.BUCKET_INDEX -> idx.put(sp.ticker(), q);
                    case UsOvernightDTO.BUCKET_SECTOR_SPDR -> sec.put(sp.ticker(), q);
                    case UsOvernightDTO.BUCKET_THEMATIC -> th.put(sp.ticker(), q);
                    default -> ctl.put(sp.ticker(), q);
                }
                if (q.afterHoursPrice() != null && q.afterHoursTimeEt() != null) {
                    ah.put(sp.ticker(), q);
                }
            }
            repository.upsertSession(new SessionRow(
                    usDate,
                    UsTradingCalendar.isEarlyCloseDay(usDate),
                    writeJson(idx), writeJson(sec), writeJson(th), writeJson(ctl), writeJson(ah),
                    notes.isEmpty() ? "OK" : String.join("；", notes),
                    now));
        } catch (Exception e) {
            log.debug("持久化美股常规盘快照跳过 usDate={}: {}", usDate, e.getMessage());
        }
    }

    private void populateDailyPctFromSeries(
            String ticker, Map<LocalDate, BigDecimal> closes,
            List<LocalDate> targetDates, Map<String, Map<LocalDate, BigDecimal>> out) {
        if (closes == null || closes.size() < 2 || targetDates == null) return;
        List<LocalDate> sorted = new ArrayList<>(closes.keySet());
        Map<LocalDate, BigDecimal> pctMap = out.computeIfAbsent(ticker, k -> new LinkedHashMap<>());
        for (LocalDate d : targetDates) {
            int idx = sorted.indexOf(d);
            if (idx > 0) {
                BigDecimal prev = closes.get(sorted.get(idx - 1));
                BigDecimal cur = closes.get(d);
                BigDecimal pct = UsOvernightEngine.pctChange(prev, cur);
                // 过滤单日 >35% 未复权拆股污染，不纳入区间连乘
                if (pct != null && pct.abs().doubleValue() <= 35.0) {
                    pctMap.put(d, pct);
                }
            }
        }
    }

    private List<RawOvernightNews> collectOvernightNewsCandidates(
            LocalDateTime from, LocalDateTime cutoff, List<String> notes) {
        List<RawOvernightNews> all = new ArrayList<>();
        // 1. 隔夜专用美股直采源（华尔街见闻美股 + 新浪美股滚动 + 可选隔离 CNBC RSS）
        try {
            all.addAll(marketClient.fetchDedicatedOvernightNews(cutoff, notes));
        } catch (Exception e) {
            log.debug("隔夜专用美股新闻直采跳过：{}", e.getMessage());
        }
        // 2. 复用已持久化 6 源新闻库（严守 <= cutoff，防止未来信息污染历史归档）
        if (newsRadarRepository != null) {
            try {
                List<StoredNewsRow> stored = newsRadarRepository.queryPublishedBetween(from, cutoff, 160);
                if (stored != null) {
                    for (StoredNewsRow row : stored) {
                        AnalyzedNews n = row.news();
                        if (n == null || n.title() == null) continue;
                        String cls = UsOvernightMarketClient.classifyEvidenceClass(n.title(), n.content(), n.source());
                        all.add(new RawOvernightNews(
                                n.title(), n.content(), n.source(), cls, n.url(),
                                null, null, n.publishedAt(), row.crawledAt()));
                    }
                }
            } catch (Exception e) {
                log.debug("读取持久化新闻雷达跳过：{}", e.getMessage());
            }
        }
        return all;
    }

    private Map<String, BigDecimal> loadYesterdayASharePct(LocalDate targetATradeDate) {
        if (klineRepository == null) return Map.of();
        try {
            LocalDate prev = ChinaTradingCalendar.previousTradingDay(targetATradeDate);
            List<MappedEtfSpec> tracked = UsOvernightEngine.allTrackedAShareEtfs();
            List<String> syms = tracked.stream().map(MappedEtfSpec::tencentSymbol).toList();
            Map<String, List<DailyBarRow>> bars = klineRepository.findBetweenBatchAsc(syms, prev.minusDays(5), prev);
            Map<String, BigDecimal> out = new LinkedHashMap<>();
            for (MappedEtfSpec s : tracked) {
                List<DailyBarRow> list = bars.get(s.tencentSymbol().toLowerCase());
                if (list != null && !list.isEmpty()) {
                    DailyBarRow last = list.get(list.size() - 1);
                    if (last.pctChange() != null) {
                        out.put(s.code(), last.pctChange());
                    } else if (list.size() >= 2) {
                        out.put(s.code(), UsOvernightEngine.pctChange(
                                list.get(list.size() - 2).closePrice(), last.closePrice()));
                    }
                }
            }
            return out;
        } catch (Exception e) {
            return Map.of();
        }
    }

    private void persistAttributionsAndOutcomeSeeds(
            long briefingId, LocalDate targetATradeDate, ComputedBriefing computed) {
        List<AttributionRow> attrs = new ArrayList<>();
        List<ThemeObservationCard> allCards = new ArrayList<>();
        allCards.addAll(computed.opportunityCards());
        allCards.addAll(computed.avoidCards());
        allCards.addAll(computed.waitCards());

        for (ThemeObservationCard c : allCards) {
            for (EtfTimelineCheck e : c.etfChecks()) {
                attrs.add(new AttributionRow(
                        briefingId, targetATradeDate, e.etfCode(), e.etfName(),
                        c.themeKey(), c.themeName(), c.tier(), c.direction(),
                        c.couplingStrength(), c.purityNote(), c.overseasSummary(), writeJson(c.evidenceIds())));
            }
        }
        try {
            repository.insertAttributions(attrs);
        } catch (Exception e) {
            log.debug("写入多对多主题归因跳过：{}", e.getMessage());
        }

        Map<String, DedupAttributionSummary> dedup = UsOvernightEngine.deduplicateEtfAttributions(
                computed.opportunityCards(), computed.avoidCards(), computed.waitCards());
        Map<String, BigDecimal> prevCloses = loadYesterdayCloses(targetATradeDate);

        for (MappedEtfSpec spec : UsOvernightEngine.allTrackedAShareEtfs()) {
            DedupAttributionSummary d = dedup.get(spec.code());
            try {
                repository.upsertPreOpenOutcomeSeed(
                        targetATradeDate, spec.code(), spec.name(), spec.benchmark(),
                        briefingId,
                        d == null ? UsOvernightDTO.DEDUP_NO_SIGNAL : d.dedupBucket(),
                        d == null ? "NEUTRAL" : d.dedupDirection(),
                        d == null ? 0 : d.themeCount(),
                        prevCloses.get(spec.code()));
            } catch (Exception e) {
                log.debug("初始化结果事实行跳过 code={}: {}", spec.code(), e.getMessage());
            }
        }
    }

    private void ensureOutcomeSeedsExist(LocalDate targetATradeDate) {
        Map<String, OutcomeRow> existing = repository.findOutcomesByDate(targetATradeDate);
        if (existing.size() >= UsOvernightEngine.allTrackedAShareEtfs().size()) return;
        Long briefingId = repository.findLatestByTargetDate(targetATradeDate).map(BriefingRow::briefingId).orElse(null);
        Map<String, BigDecimal> prevCloses = loadYesterdayCloses(targetATradeDate);
        for (MappedEtfSpec spec : UsOvernightEngine.allTrackedAShareEtfs()) {
            if (!existing.containsKey(spec.code())) {
                repository.upsertPreOpenOutcomeSeed(
                        targetATradeDate, spec.code(), spec.name(), spec.benchmark(),
                        briefingId, UsOvernightDTO.DEDUP_NO_SIGNAL, "NEUTRAL", 0, prevCloses.get(spec.code()));
            }
        }
    }

    private Map<String, BigDecimal> loadYesterdayCloses(LocalDate targetATradeDate) {
        if (klineRepository == null) return Map.of();
        try {
            LocalDate prev = ChinaTradingCalendar.previousTradingDay(targetATradeDate);
            List<MappedEtfSpec> tracked = UsOvernightEngine.allTrackedAShareEtfs();
            List<String> syms = tracked.stream().map(MappedEtfSpec::tencentSymbol).toList();
            Map<String, List<DailyBarRow>> bars = klineRepository.findBetweenBatchAsc(syms, prev.minusDays(7), prev);
            Map<String, BigDecimal> out = new LinkedHashMap<>();
            for (MappedEtfSpec s : tracked) {
                List<DailyBarRow> list = bars.get(s.tencentSymbol().toLowerCase());
                if (list != null && !list.isEmpty()) {
                    out.put(s.code(), list.get(list.size() - 1).closePrice());
                }
            }
            return out;
        } catch (Exception e) {
            return Map.of();
        }
    }

    private List<HistorySlot> listHistorySlots() {
        try {
            return repository.listRecentLatestPerDay(180).stream().map(r -> {
                StoredObservationsPayload obs = readJson(r.observationsJson(), new TypeReference<>() {}, null);
                int opp = obs == null || obs.opportunityCards() == null ? 0 : obs.opportunityCards().size();
                int av = obs == null || obs.avoidCards() == null ? 0 : obs.avoidCards().size();
                int wt = obs == null || obs.waitCards() == null ? 0 : obs.waitCards().size();
                return new HistorySlot(
                        r.targetATradeDate().toString(),
                        r.latestUsTradeDate() == null ? null : r.latestUsTradeDate().toString(),
                        r.versionNo(),
                        r.usMarketClosed(),
                        r.aiGenerated(),
                        opp, av, wt,
                        r.generatedAt() == null ? null : r.generatedAt().format(DT_FMT));
            }).toList();
        } catch (Exception e) {
            return List.of();
        }
    }

    private UsOvernightBriefingView toView(
            BriefingRow r, List<HistorySlot> history, @Nullable VerificationLedgerView ledger) {
        List<String> sourceDates = readJson(r.sourceUsDatesJson(), new TypeReference<>() {}, List.of());
        HolidayWindowSummary holiday = readJson(r.holidayWindowJson(), new TypeReference<>() {}, null);
        StoredRankingsPayload ranks = readJson(r.rankingsJson(), new TypeReference<>() {}, null);
        List<AfterHoursAlertItem> ahAlerts = readJson(r.afterHoursAlertsJson(), new TypeReference<>() {}, List.of());
        List<NewsEvidenceItem> evs = readJson(r.evidenceSnapshotJson(), new TypeReference<>() {}, List.of());
        StoredObservationsPayload obs = readJson(r.observationsJson(), new TypeReference<>() {}, null);

        // 实时叠加该交易日唯一的客观结果事实表（绝不改写左侧 08:15 冻结判断）
        Map<String, OutcomeRow> outcomeRows = Map.of();
        try {
            outcomeRows = repository.findOutcomesByDate(r.targetATradeDate());
        } catch (Exception ignored) {
            // optional
        }
        OutcomeRow csi300 = outcomeRows.get("510300");
        BigDecimal benchPct = null;
        if (csi300 != null) {
            benchPct = UsOvernightDTO.CLOSE_SETTLED.equals(csi300.closeStatus())
                    ? csi300.fullDayRetPct()
                    : UsOvernightEngine.pctChange(csi300.prevClose(), csi300.latestPrice());
        }
        Map<String, EtfTimelineCheck> checksByCode = new LinkedHashMap<>();
        String latestVerifyAt = null;
        boolean latestVerifyIsIntraday = false;
        for (OutcomeRow o : outcomeRows.values()) {
            checksByCode.put(o.etfCode(), UsOvernightRepository.toTimelineCheck(o, benchPct));
            if (o.latestTime() != null && latestVerifyAt == null) {
                latestVerifyAt = o.latestTime();
                latestVerifyIsIntraday = o.latestIsIntraday();
            }
        }

        BigDecimal finalBench = benchPct;
        List<ThemeObservationCard> oppCards = enrichCards(
                obs == null ? List.of() : obs.opportunityCards(), checksByCode, finalBench);
        List<ThemeObservationCard> avCards = enrichCards(
                obs == null ? List.of() : obs.avoidCards(), checksByCode, finalBench);
        List<ThemeObservationCard> wtCards = enrichCards(
                obs == null ? List.of() : obs.waitCards(), checksByCode, finalBench);

        return new UsOvernightBriefingView(
                true,
                r.briefingId(),
                r.versionNo(),
                r.stage(),
                r.targetATradeDate().toString(),
                r.latestUsTradeDate() == null ? null : r.latestUsTradeDate().toString(),
                sourceDates,
                r.usMarketClosed(),
                r.usClosedReason(),
                r.infoCutoffAt() == null ? null : r.infoCutoffAt().format(DT_FMT),
                latestVerifyAt,
                latestVerifyIsIntraday,
                r.ruleVersion(),
                r.headlineSummary(),
                holiday,
                ranks == null || ranks.benchmarks() == null ? List.of() : ranks.benchmarks(),
                ranks == null || ranks.sectorTopUp() == null ? List.of() : ranks.sectorTopUp(),
                ranks == null || ranks.sectorTopDown() == null ? List.of() : ranks.sectorTopDown(),
                ranks == null || ranks.allSectors() == null ? List.of() : ranks.allSectors(),
                ranks == null || ranks.thematicTopUp() == null ? List.of() : ranks.thematicTopUp(),
                ranks == null || ranks.thematicTopDown() == null ? List.of() : ranks.thematicTopDown(),
                ranks == null || ranks.allThematics() == null ? List.of() : ranks.allThematics(),
                ranks == null || ranks.controls() == null ? List.of() : ranks.controls(),
                ahAlerts,
                evs,
                oppCards,
                avCards,
                wtCards,
                r.summaryMarkdown(),
                r.aiGenerated(),
                r.pushedAt() == null ? null : r.pushedAt().format(DT_FMT),
                r.pushedExcerptText(),
                r.generatedAt() == null ? null : r.generatedAt().format(DT_FMT),
                history,
                ledger,
                UsOvernightDTO.DISCLAIMER);
    }

    private static List<ThemeObservationCard> enrichCards(
            List<ThemeObservationCard> cards, Map<String, EtfTimelineCheck> byCode, BigDecimal benchPct) {
        if (cards == null || cards.isEmpty()) return List.of();
        return cards.stream().map(c -> UsOvernightEngine.attachOutcomesToCard(c, byCode, benchPct)).toList();
    }

    private UsOvernightBriefingView emptyView(
            LocalDate targetATradeDate, List<HistorySlot> history, VerificationLedgerView ledger) {
        return new UsOvernightBriefingView(
                false, null, 0, null,
                targetATradeDate.toString(), null, List.of(),
                false, null, null, null, false, UsOvernightDTO.RULE_VERSION,
                null, null,
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), List.of(), List.of(), List.of(),
                null, false, null, null, null,
                history, ledger, UsOvernightDTO.DISCLAIMER);
    }

    /** 公开 Demo 演示视图（无真实归档时展示 12-30/12-31 真实软件延续与半导体低开反转四栏结构）。 */
    private UsOvernightBriefingView buildDemoBriefing(List<HistorySlot> history, VerificationLedgerView ledger) {
        LocalDate usDate = LocalDate.of(2026, 12, 30);
        LocalDate aDate = LocalDate.of(2026, 12, 31);
        LocalDateTime cutoff = LocalDateTime.of(2026, 12, 31, 8, 15);

        Map<String, RawUsQuote> quotes = new LinkedHashMap<>();
        quotes.put("SPX", new RawUsQuote("SPX", "usINX", new BigDecimal("7331.44"), new BigDecimal("7393.54"),
                new BigDecimal("-0.84"), usDate, "2026-12-30 16:00:01", "tencent", null, null, null, null, null));
        quotes.put("IXIC", new RawUsQuote("IXIC", "usIXIC", new BigDecimal("24729.82"), new BigDecimal("24936.80"),
                new BigDecimal("-0.83"), usDate, "2026-12-30 16:00:01", "tencent", null, null, null, null, null));
        quotes.put("BUG", new RawUsQuote("BUG", "usBUG", new BigDecimal("65.88"), new BigDecimal("62.95"),
                new BigDecimal("4.66"), usDate, "2026-12-30 16:00:01", "tencent",
                new BigDecimal("66.69"), new BigDecimal("1.24"), usDate, "Dec 30 07:15PM EST", "2026-12-31 08:15"));
        quotes.put("CIBR", new RawUsQuote("CIBR", "usCIBR", new BigDecimal("124.30"), new BigDecimal("120.64"),
                new BigDecimal("3.03"), usDate, "2026-12-30 16:00:01", "tencent", null, null, null, null, null));
        quotes.put("IGV", new RawUsQuote("IGV", "usIGV", new BigDecimal("105.59"), new BigDecimal("104.66"),
                new BigDecimal("0.89"), usDate, "2026-12-30 16:00:01", "tencent", null, null, null, null, null));
        quotes.put("SOXX", new RawUsQuote("SOXX", "usSOXX", new BigDecimal("137.82"), new BigDecimal("139.98"),
                new BigDecimal("-1.54"), usDate, "2026-12-30 16:00:01", "tencent", null, null, null, null, null));
        quotes.put("SOX", new RawUsQuote("SOX", "gb_sox", new BigDecimal("9491.35"), new BigDecimal("9634.80"),
                new BigDecimal("-1.49"), usDate, "2026 Dec 30 05:15PM EST", "sina", null, null, null, null, null));
        quotes.put("NVDA", new RawUsQuote("NVDA", "usNVDA", new BigDecimal("136.67"), new BigDecimal("140.12"),
                new BigDecimal("-2.46"), usDate, "2026-12-30 16:00:01", "tencent", null, null, null, null, null));

        List<RawOvernightNews> news = List.of(
                new RawOvernightNews("Google 披露测试环境 AI 模型代码未授权外泄安全事件",
                        "Google 官方博客 12 月 29 日披露安全事件。", "Google Official Blog",
                        UsOvernightDTO.EVIDENCE_OFFICIAL,
                        "https://blog.google/innovation-and-ai/technology/safety-security/unauthorized-exfiltration-testing-environment/",
                        LocalDateTime.of(2026, 12, 29, 22, 0), LocalDateTime.of(2026, 12, 29, 23, 0),
                        LocalDateTime.of(2026, 12, 30, 6, 0), LocalDateTime.of(2026, 12, 31, 6, 15)),
                new RawOvernightNews("美联社收市报道：网络安全股受 AI 模型安全事件推动逆势大涨",
                        "CrowdStrike、Palo Alto、Zscaler 集体收涨逾 3%，标普500连跌。", "Associated Press",
                        UsOvernightDTO.EVIDENCE_MEDIA,
                        "https://apnews.com/article/0251181728131a5f5d53b2f2fbecf9ad",
                        null, null, LocalDateTime.of(2026, 12, 31, 5, 30), LocalDateTime.of(2026, 12, 31, 6, 15))
        );

        Map<String, VolatilityShadowResult> vol = Map.of(
                "SOXX", new VolatilityShadowResult(UsOvernightDTO.VOL_SUSPENDED, null, null, null,
                        "2026-11-05", new BigDecimal("-70.72"),
                        "检测到 2026-11-05 单日未复权异常跳变 -70.72%（疑似拆股），已停用 60 日波动率，不影响当晚行情")
        );

        ComputedBriefing c = UsOvernightEngine.compute(new EngineInput(
                aDate, usDate, List.of(usDate), false, null, cutoff, quotes, vol, null, news, Map.of()));
        BigDecimal benchPct = new BigDecimal("0.74");
        Map<String, EtfTimelineCheck> demoChecks = Map.of(
                "159852", new EtfTimelineCheck("159852", "软件ETF嘉实", new BigDecimal("0.620"),
                        new BigDecimal("0.621"), "AUCTION_0926", "09:26", new BigDecimal("0.16"), null,
                        new BigDecimal("0.640"), "10:00", "BATCH_1000", new BigDecimal("3.06"), null,
                        new BigDecimal("0.657"), "14:11 盘中快照", true,
                        null, UsOvernightDTO.CLOSE_PENDING, null, null, benchPct, null, null, null),
                "515230", new EtfTimelineCheck("515230", "软件ETF国泰", new BigDecimal("0.656"),
                        new BigDecimal("0.658"), "AUCTION_0926", "09:26", new BigDecimal("0.30"), null,
                        new BigDecimal("0.679"), "10:00", "BATCH_1000", new BigDecimal("3.19"), null,
                        new BigDecimal("0.700"), "14:11 盘中快照", true,
                        null, UsOvernightDTO.CLOSE_PENDING, null, null, benchPct, null, null, null),
                "512480", new EtfTimelineCheck("512480", "半导体ETF", new BigDecimal("0.725"),
                        new BigDecimal("0.721"), "AUCTION_0926", "09:26", new BigDecimal("-0.55"), null,
                        new BigDecimal("0.718"), "10:00", "BATCH_1000", new BigDecimal("-0.42"), null,
                        new BigDecimal("0.735"), "14:11 盘中快照", true,
                        null, UsOvernightDTO.CLOSE_PENDING, null, null, benchPct, null, null, null),
                "588200", new EtfTimelineCheck("588200", "科创芯片ETF", new BigDecimal("0.812"),
                        new BigDecimal("0.809"), "AUCTION_0926", "09:26", new BigDecimal("-0.37"), null,
                        new BigDecimal("0.807"), "10:00", "BATCH_1000", new BigDecimal("-0.25"), null,
                        new BigDecimal("0.824"), "14:11 盘中快照", true,
                        null, UsOvernightDTO.CLOSE_PENDING, null, null, benchPct, null, null, null)
        );
        return new UsOvernightBriefingView(
                true, 0L, 1, UsOvernightDTO.STAGE_PRE_OPEN_0815,
                aDate.toString(), usDate.toString(), List.of(usDate.toString()),
                false, null, cutoff.format(DT_FMT), "14:11 盘中快照", true,
                UsOvernightDTO.RULE_VERSION, c.headlineSummary(), null,
                c.benchmarks(), c.sectorTopUp(), c.sectorTopDown(), c.allSectors(),
                c.thematicTopUp(), c.thematicTopDown(), c.allThematics(), c.controls(),
                c.afterHoursAlerts(), c.evidences(),
                enrichCards(c.opportunityCards(), demoChecks, benchPct),
                enrichCards(c.avoidCards(), demoChecks, benchPct),
                enrichCards(c.waitCards(), demoChecks, benchPct),
                UsOvernightEngine.buildRuleSummaryMarkdown(aDate, usDate, c),
                false, null, null, cutoff.format(DT_FMT),
                history, ledger, UsOvernightDTO.DISCLAIMER);
    }

    private List<PushChannel> resolveChannelsForUser(Long userId) {
        if (pushChannelService == null || userId == null) return List.of();
        List<PushChannel> enabled = pushChannelService.listEnabledByUser(userId);
        if (enabled == null || enabled.isEmpty()) return List.of();
        if (portfolioRepository != null) {
            AccountRow acc = portfolioRepository.findAccount(userId).orElse(null);
            if (acc != null && acc.pushChannelIdsJson() != null && !acc.pushChannelIdsJson().isBlank()) {
                List<Long> bound = readJson(acc.pushChannelIdsJson(), new TypeReference<>() {}, List.of());
                if (!bound.isEmpty()) {
                    Set<Long> set = new LinkedHashSet<>(bound);
                    List<PushChannel> filtered = enabled.stream().filter(c -> set.contains(c.getId())).toList();
                    if (!filtered.isEmpty()) return filtered;
                }
            }
        }
        return enabled;
    }

    private static String writeJson(Object obj) {
        try {
            return MAPPER.writeValueAsString(obj);
        } catch (Exception e) {
            return "[]";
        }
    }

    private static <T> T readJson(String json, TypeReference<T> type, T fallback) {
        if (json == null || json.isBlank()) return fallback;
        try {
            T v = MAPPER.readValue(json, type);
            return v == null ? fallback : v;
        } catch (Exception e) {
            return fallback;
        }
    }
}

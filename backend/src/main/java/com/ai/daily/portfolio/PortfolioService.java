package com.ai.daily.portfolio;

import com.ai.daily.entity.EtfPriceHistory;
import com.ai.daily.entity.MarketValuationHistory;
import com.ai.daily.entity.PushChannel;
import com.ai.daily.entity.Report;
import com.ai.daily.portfolio.PortfolioDTO.AccountSettingsView;
import com.ai.daily.portfolio.PortfolioDTO.BackfillHistoryResponse;
import com.ai.daily.portfolio.PortfolioDTO.HoldingView;
import com.ai.daily.portfolio.PortfolioDTO.ImportCodeCandidate;
import com.ai.daily.portfolio.PortfolioDTO.ImportConfirmRequest;
import com.ai.daily.portfolio.PortfolioDTO.ImportConfirmResponse;
import com.ai.daily.portfolio.PortfolioDTO.ImportConfirmRow;
import com.ai.daily.portfolio.PortfolioDTO.ImportPreviewResponse;
import com.ai.daily.portfolio.PortfolioDTO.ImportPreviewRow;
import com.ai.daily.portfolio.PortfolioDTO.PortfolioAiDiagnosisResponse;
import com.ai.daily.portfolio.PortfolioDTO.PortfolioAlertView;
import com.ai.daily.portfolio.PortfolioDTO.PortfolioOverviewView;
import com.ai.daily.portfolio.PortfolioDTO.PushReportResponse;
import com.ai.daily.portfolio.PortfolioDTO.ReclassifyResponse;
import com.ai.daily.portfolio.PortfolioDTO.StyleExposureView;
import com.ai.daily.portfolio.PortfolioDTO.SyncLogView;
import com.ai.daily.portfolio.PortfolioDTO.UpdateSettingsRequest;
import com.ai.daily.portfolio.PortfolioDTO.UpsertHoldingRequest;
import com.ai.daily.screener.AltQuoteSource;
import com.ai.daily.screener.CodeLookupService;
import com.ai.daily.screener.EtfPriceSeriesSelector;
import com.ai.daily.screener.GlobalBenchmarkKlineRepository;
import com.ai.daily.screener.IndexFundPool;
import com.ai.daily.screener.KlinePeValuationResolver;
import com.ai.daily.screener.MarketDataClient;
import com.ai.daily.screener.MarketPulseDTO;
import com.ai.daily.screener.MarketPulseService;
import com.ai.daily.screener.MarketQuotesEtfCatalog;
import com.ai.daily.screener.MarketQuotesKlineRepository;
import com.ai.daily.screener.PricePosition;
import com.ai.daily.screener.PricePositionCalculator;
import com.ai.daily.screener.ScreenerPrefetchService;
import com.ai.daily.screener.StockRow;
import com.ai.daily.screener.v2.EtfLiveKlineService;
import com.ai.daily.screener.v2.OnDemandSyncService;
import com.ai.daily.screener.v2.TechnicalCalculator;
import com.ai.daily.screener.v2.ValuationMath;
import com.ai.daily.service.AiClientService;
import com.ai.daily.service.EtfPriceHistoryService;
import com.ai.daily.service.MarketValuationHistoryService;
import com.ai.daily.service.PushChannelService;
import com.ai.daily.service.push.PushDispatcher;
import com.ai.daily.warehouse.InstrumentCode;
import com.ai.daily.warehouse.InstrumentResolver;
import com.ai.daily.warehouse.WarehouseRepository;
import com.ai.daily.warehouse.WarehouseRows;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 个人实盘持仓云端同步、同花顺导入、零外呼本地诊断与自动体检推送编排服务（ADR-024）。
 */
@Slf4j
@Service
public class PortfolioService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final long INTRADAY_QUOTE_TTL_SECONDS = 45;
    private static final long OFFHOURS_QUOTE_TTL_SECONDS = 600;
    private static final int MAX_HOLDINGS_PER_USER = 100;
    private static final int MAX_BACKFILL_PER_CALL = 20;
    private static final String VALUATION_SOURCE_EASTMONEY = CodeLookupService.SOURCE_VALUEANALYSIS;

    private final PortfolioRepository portfolioRepository;
    private final InstrumentResolver instrumentResolver;
    private final IndexFundPool indexFundPool;
    private final AltQuoteSource altQuoteSource;
    private final WarehouseRepository warehouseRepository;
    private final MarketValuationHistoryService valuationHistoryService;
    private final EtfPriceHistoryService etfPriceHistoryService;
    @Nullable
    private final ScreenerPrefetchService prefetchService;
    @Nullable
    private final MarketPulseService marketPulseService;
    private final PortfolioVisionOcrClient visionOcrClient;
    private final PushChannelService pushChannelService;
    private final PushDispatcher pushDispatcher;
    @Nullable
    private final EtfLiveKlineService etfLiveKlineService;
    @Nullable
    private final OnDemandSyncService onDemandSyncService;
    @Nullable
    private final AiClientService aiClientService;
    @Nullable
    private final PortfolioAnalyticsRepository analyticsRepository;
    @Nullable
    private final MarketQuotesKlineRepository marketQuotesKlineRepository;
    @Nullable
    private final KlinePeValuationResolver klinePeValuationResolver;
    private final Clock clock;

    private record QuoteCacheEntry(Map<String, MarketDataClient.EtfQuote> quotes, LocalDateTime fetchedAt) {}
    private final Map<String, QuoteCacheEntry> quoteCache = new ConcurrentHashMap<>();

    @Autowired
    public PortfolioService(
            PortfolioRepository portfolioRepository,
            InstrumentResolver instrumentResolver,
            IndexFundPool indexFundPool,
            AltQuoteSource altQuoteSource,
            WarehouseRepository warehouseRepository,
            MarketValuationHistoryService valuationHistoryService,
            EtfPriceHistoryService etfPriceHistoryService,
            @Nullable ScreenerPrefetchService prefetchService,
            @Nullable MarketPulseService marketPulseService,
            PortfolioVisionOcrClient visionOcrClient,
            PushChannelService pushChannelService,
            PushDispatcher pushDispatcher,
            @Nullable EtfLiveKlineService etfLiveKlineService,
            @Nullable OnDemandSyncService onDemandSyncService,
            @Nullable AiClientService aiClientService,
            @Nullable PortfolioAnalyticsRepository analyticsRepository,
            @Nullable MarketQuotesKlineRepository marketQuotesKlineRepository,
            @Nullable KlinePeValuationResolver klinePeValuationResolver) {
        this(portfolioRepository, instrumentResolver, indexFundPool, altQuoteSource,
                warehouseRepository, valuationHistoryService, etfPriceHistoryService,
                prefetchService, marketPulseService, visionOcrClient,
                pushChannelService, pushDispatcher, etfLiveKlineService,
                onDemandSyncService, aiClientService, analyticsRepository,
                marketQuotesKlineRepository, klinePeValuationResolver, Clock.system(SHANGHAI));
    }

    PortfolioService(
            PortfolioRepository portfolioRepository,
            InstrumentResolver instrumentResolver,
            IndexFundPool indexFundPool,
            AltQuoteSource altQuoteSource,
            WarehouseRepository warehouseRepository,
            MarketValuationHistoryService valuationHistoryService,
            EtfPriceHistoryService etfPriceHistoryService,
            @Nullable ScreenerPrefetchService prefetchService,
            @Nullable MarketPulseService marketPulseService,
            PortfolioVisionOcrClient visionOcrClient,
            PushChannelService pushChannelService,
            PushDispatcher pushDispatcher,
            Clock clock) {
        this(portfolioRepository, instrumentResolver, indexFundPool, altQuoteSource,
                warehouseRepository, valuationHistoryService, etfPriceHistoryService,
                prefetchService, marketPulseService, visionOcrClient,
                pushChannelService, pushDispatcher, null, null, null, null, null, null, clock);
    }

    PortfolioService(
            PortfolioRepository portfolioRepository,
            InstrumentResolver instrumentResolver,
            IndexFundPool indexFundPool,
            AltQuoteSource altQuoteSource,
            WarehouseRepository warehouseRepository,
            MarketValuationHistoryService valuationHistoryService,
            EtfPriceHistoryService etfPriceHistoryService,
            @Nullable ScreenerPrefetchService prefetchService,
            @Nullable MarketPulseService marketPulseService,
            PortfolioVisionOcrClient visionOcrClient,
            PushChannelService pushChannelService,
            PushDispatcher pushDispatcher,
            @Nullable EtfLiveKlineService etfLiveKlineService,
            @Nullable OnDemandSyncService onDemandSyncService,
            @Nullable AiClientService aiClientService,
            @Nullable PortfolioAnalyticsRepository analyticsRepository,
            Clock clock) {
        this(portfolioRepository, instrumentResolver, indexFundPool, altQuoteSource,
                warehouseRepository, valuationHistoryService, etfPriceHistoryService,
                prefetchService, marketPulseService, visionOcrClient,
                pushChannelService, pushDispatcher, etfLiveKlineService,
                onDemandSyncService, aiClientService, analyticsRepository, null, null, clock);
    }

    PortfolioService(
            PortfolioRepository portfolioRepository,
            InstrumentResolver instrumentResolver,
            IndexFundPool indexFundPool,
            AltQuoteSource altQuoteSource,
            WarehouseRepository warehouseRepository,
            MarketValuationHistoryService valuationHistoryService,
            EtfPriceHistoryService etfPriceHistoryService,
            @Nullable ScreenerPrefetchService prefetchService,
            @Nullable MarketPulseService marketPulseService,
            PortfolioVisionOcrClient visionOcrClient,
            PushChannelService pushChannelService,
            PushDispatcher pushDispatcher,
            @Nullable EtfLiveKlineService etfLiveKlineService,
            @Nullable OnDemandSyncService onDemandSyncService,
            @Nullable AiClientService aiClientService,
            @Nullable PortfolioAnalyticsRepository analyticsRepository,
            @Nullable MarketQuotesKlineRepository marketQuotesKlineRepository,
            @Nullable KlinePeValuationResolver klinePeValuationResolver,
            Clock clock) {
        this.portfolioRepository = portfolioRepository;
        this.instrumentResolver = instrumentResolver;
        this.indexFundPool = indexFundPool;
        this.altQuoteSource = altQuoteSource;
        this.warehouseRepository = warehouseRepository;
        this.valuationHistoryService = valuationHistoryService;
        this.etfPriceHistoryService = etfPriceHistoryService;
        this.prefetchService = prefetchService;
        this.marketPulseService = marketPulseService;
        this.visionOcrClient = visionOcrClient;
        this.pushChannelService = pushChannelService;
        this.pushDispatcher = pushDispatcher;
        this.etfLiveKlineService = etfLiveKlineService;
        this.onDemandSyncService = onDemandSyncService;
        this.aiClientService = aiClientService;
        this.analyticsRepository = analyticsRepository;
        this.marketQuotesKlineRepository = marketQuotesKlineRepository;
        this.klinePeValuationResolver = klinePeValuationResolver;
        this.clock = clock;
    }

    // ------------------------------------------------------------------
    // 总览与实时诊断
    // ------------------------------------------------------------------

    public PortfolioOverviewView overview(Long userId) {
        PortfolioRepository.AccountRow account = loadOrDefaultAccount(userId);
        List<PortfolioRepository.HoldingRow> holdings = portfolioRepository.listHoldings(userId);
        List<SyncLogView> logs = listSyncLogs(userId, 10);

        LocalDateTime now = LocalDateTime.now(clock);
        Map<String, MarketDataClient.EtfQuote> quotes = fetchBatchQuotesCached(holdings, now);
        Map<String, PortfolioRules.HoldingLocalContext> contexts = buildLocalContexts(holdings, quotes, now.toLocalDate());

        String quoteSource = quotes.isEmpty() ? "本地参考" : "腾讯实时行情（含 ETF IOPV）";
        // 取所有有效行情中的最新时点（避免单只停牌股的历史时间戳拉低整个账户，仍保持真实行情时间而非缓存命中时间）。
        String quoteAsOf = quotes.values().stream()
                .map(MarketDataClient.EtfQuote::quoteTime)
                .filter(Objects::nonNull)
                .max(LocalDateTime::compareTo)
                .map(TIME_FMT::format)
                .orElse(null);

        return PortfolioRules.evaluate(
                false,
                false,
                toAccountView(account),
                holdings,
                contexts,
                logs,
                quoteSource,
                quoteAsOf,
                visionOcrClient.capability());
    }

    public PortfolioOverviewView demoOverview() {
        return DemoPortfolioFixtures.build(LocalDateTime.now(clock), visionOcrClient.capability());
    }

    // ------------------------------------------------------------------
    // 账户设置与单条持仓维护
    // ------------------------------------------------------------------

    public AccountSettingsView updateSettings(Long userId, UpdateSettingsRequest req) {
        if (req == null) throw new IllegalArgumentException("配置内容不能为空");
        PortfolioRepository.AccountRow current = loadOrDefaultAccount(userId);

        String brokerName = (req.brokerName() == null || req.brokerName().isBlank())
                ? current.brokerName() : req.brokerName().trim();
        if (brokerName.length() > 60) brokerName = brokerName.substring(0, 60);

        BigDecimal cash = req.cashBalance() == null ? current.cashBalance() : req.cashBalance();
        if (cash.signum() < 0) throw new IllegalArgumentException("可用现金余额不能为负数");

        BigDecimal maxSingle = clampPct(req.maxSingleWeightPct(), current.maxSingleWeightPct(), 5, 100);
        BigDecimal maxGroup = clampPct(req.maxGroupWeightPct(), current.maxGroupWeightPct(), 10, 100);
        BigDecimal premWarn = clampPct(req.premiumWarnPct(), current.premiumWarnPct(), 0.2, 15);
        BigDecimal stopLoss = clampPct(req.stopLossWarnPct(), current.stopLossWarnPct(), -80, -1);
        BigDecimal takeProfit = clampPct(req.takeProfitWarnPct(), current.takeProfitWarnPct(), 5, 500);
        boolean pushEnabled = req.pushEnabled() == null ? current.pushEnabled() : req.pushEnabled();

        String targetJson = current.targetAllocationsJson();
        if (req.targetAllocations() != null) {
            BigDecimal sum = BigDecimal.ZERO;
            Map<String, BigDecimal> cleaned = new LinkedHashMap<>();
            for (Map.Entry<String, BigDecimal> entry : req.targetAllocations().entrySet()) {
                BigDecimal v = entry.getValue();
                if (v == null || v.signum() <= 0) continue;
                if (v.compareTo(BigDecimal.valueOf(100)) > 0) {
                    throw new IllegalArgumentException("单项资产目标比例不能超过 100%");
                }
                sum = sum.add(v);
                cleaned.put(entry.getKey(), v.setScale(2, RoundingMode.HALF_UP));
            }
            if (sum.compareTo(new BigDecimal("100.01")) > 0) {
                throw new IllegalArgumentException("各项资产目标配比之和不能超过 100%（当前 " + sum + "%）");
            }
            targetJson = writeJson(cleaned);
        }

        String channelIdsJson = req.pushChannelIds() == null
                ? current.pushChannelIdsJson()
                : writeJson(req.pushChannelIds());

        boolean quietEnabled = req.quietHoursEnabled() == null
                ? current.quietHoursEnabled() : req.quietHoursEnabled();
        int quietStart = req.quietStartHour() == null
                ? current.quietStartHour() : Math.max(0, Math.min(23, req.quietStartHour()));
        int quietEnd = req.quietEndHour() == null
                ? current.quietEndHour() : Math.max(0, Math.min(23, req.quietEndHour()));

        PortfolioRepository.AccountRow next = new PortfolioRepository.AccountRow(
                current.id(), userId, brokerName, cash.setScale(2, RoundingMode.HALF_UP),
                targetJson, maxSingle, maxGroup, premWarn, stopLoss, takeProfit,
                pushEnabled, channelIdsJson, current.syncSource(),
                current.lastSyncAt(), current.lastHealthPushDate(),
                quietEnabled, quietStart, quietEnd);
        portfolioRepository.upsertAccount(next);
        return toAccountView(next);
    }

    @Transactional
    public void upsertHolding(Long userId, UpsertHoldingRequest req) {
        if (req == null || req.code() == null || req.code().isBlank()) {
            throw new IllegalArgumentException("请输入 6 位证券代码");
        }
        String rawCode = req.code().trim().replaceAll("(?i)^(SH|SZ|BJ)", "");
        if (!rawCode.matches("^[01345689]\\d{5}$")) {
            throw new IllegalArgumentException("证券代码格式无效，请输入 6 位沪深/北交所股票或 ETF 代码");
        }
        if (req.shares() == null || req.shares() <= 0 || req.shares() > 1_000_000_000L) {
            throw new IllegalArgumentException("持股/持仓份额必须为正整数");
        }

        BigDecimal avgCost = req.avgCost();
        BigDecimal totalCost = req.totalCost();
        if (avgCost == null && totalCost != null && totalCost.signum() > 0) {
            avgCost = totalCost.divide(BigDecimal.valueOf(req.shares()), 4, RoundingMode.HALF_UP);
        }
        if (avgCost == null || avgCost.signum() <= 0) {
            throw new IllegalArgumentException("请输入有效的正数成本价");
        }
        if (totalCost == null || totalCost.signum() <= 0) {
            totalCost = avgCost.multiply(BigDecimal.valueOf(req.shares())).setScale(2, RoundingMode.HALF_UP);
        }

        InstrumentCode resolved = resolveTradeable(rawCode);
        String name = req.name() == null ? "" : req.name().trim();
        if (name.isEmpty()) {
            name = buildLocalNameLookup().findByCode(rawCode)
                    .map(TonghuashunHoldingsParser.DictEntry::name)
                    .orElse(rawCode);
        }
        String group = normalizeAssetGroup(req.assetGroup(), resolved.assetType(), rawCode, name);
        LocalDateTime now = LocalDateTime.now(clock);

        List<PortfolioRepository.HoldingRow> beforeManual = portfolioRepository.listHoldings(userId);
        PortfolioRepository.HoldingRow row = new PortfolioRepository.HoldingRow(
                null, userId, resolved.key(), rawCode, resolved.assetType(), resolved.market(),
                name, group, req.shares(), req.availableShares(),
                avgCost.setScale(4, RoundingMode.HALF_UP),
                totalCost.setScale(2, RoundingMode.HALF_UP),
                null, "MANUAL", trimNote(req.note()), now);
        portfolioRepository.upsertHolding(row);
        if (!Boolean.TRUE.equals(req.skipTradeLog())) {
            recordAutoTradeDiffsQuietly(userId, now.toLocalDate(), beforeManual, portfolioRepository.listHoldings(userId), "MANUAL");
        }

        PortfolioRepository.AccountRow acc = loadOrDefaultAccount(userId);
        portfolioRepository.upsertAccount(new PortfolioRepository.AccountRow(
                acc.id(), userId, acc.brokerName(), acc.cashBalance(), acc.targetAllocationsJson(),
                acc.maxSingleWeightPct(), acc.maxGroupWeightPct(), acc.premiumWarnPct(),
                acc.stopLossWarnPct(), acc.takeProfitWarnPct(), acc.pushEnabled(), acc.pushChannelIdsJson(),
                "MANUAL", now, acc.lastHealthPushDate(),
                acc.quietHoursEnabled(), acc.quietStartHour(), acc.quietEndHour()));
    }

    @Transactional
    public void deleteHolding(Long userId, String rawCode) {
        if (rawCode == null || rawCode.isBlank()) {
            throw new IllegalArgumentException("代码不能为空");
        }
        List<PortfolioRepository.HoldingRow> beforeDel = portfolioRepository.listHoldings(userId);
        int deleted = portfolioRepository.deleteHoldingByRawCode(userId, rawCode.trim());
        if (deleted == 0) {
            throw new IllegalArgumentException("未找到该持仓记录：" + rawCode);
        }
        recordAutoTradeDiffsQuietly(userId, LocalDate.now(clock), beforeDel, portfolioRepository.listHoldings(userId), "MANUAL");
    }

    // ------------------------------------------------------------------
    // 同花顺多格式预览、截图 OCR 与确认入库
    // ------------------------------------------------------------------

    public ImportPreviewResponse previewImportFile(byte[] bytes, String filename) {
        TonghuashunHoldingsParser.NameLookup lookup = buildLocalNameLookup();
        ImportPreviewResponse raw = TonghuashunHoldingsParser.parseFile(bytes, filename, instrumentResolver, lookup);
        return enrichAndDisambiguatePreview(raw, lookup);
    }

    public ImportPreviewResponse previewImportText(String text, String source) {
        String safeSource = (source == null || source.isBlank()) ? "THS_TEXT" : source.trim().toUpperCase(Locale.ROOT);
        TonghuashunHoldingsParser.NameLookup lookup = buildLocalNameLookup();
        ImportPreviewResponse raw = TonghuashunHoldingsParser.parseText(text, safeSource, null, instrumentResolver, lookup);
        return enrichAndDisambiguatePreview(raw, lookup);
    }

    public ImportPreviewResponse previewImportScreenshot(byte[] imageBytes, String contentType, String filename) {
        TonghuashunHoldingsParser.NameLookup lookup = buildLocalNameLookup();
        ImportPreviewResponse raw = visionOcrClient.parseScreenshot(imageBytes, contentType, filename, instrumentResolver, lookup);
        return enrichAndDisambiguatePreview(raw, lookup);
    }

    @Transactional
    public ImportConfirmResponse confirmImport(Long userId, ImportConfirmRequest req) {
        if (req == null || req.rows() == null || req.rows().isEmpty()) {
            throw new IllegalArgumentException("请至少保留一条有效持仓记录再确认导入");
        }
        if (req.rows().size() > MAX_HOLDINGS_PER_USER) {
            throw new IllegalArgumentException("单次导入最多支持 " + MAX_HOLDINGS_PER_USER + " 只持仓标的");
        }
        String syncMode = "MERGE".equalsIgnoreCase(req.syncMode()) ? "MERGE" : "REPLACE";
        String source = normalizeSyncSource(req.source());
        LocalDateTime now = LocalDateTime.now(clock);
        TonghuashunHoldingsParser.NameLookup lookup = buildLocalNameLookup();

        // 合并同代码行（避免导出文件存在分账户/重复行导致覆盖丢份数）
        Map<String, PortfolioRepository.HoldingRow> deduped = new LinkedHashMap<>();
        BigDecimal totalBrokerMv = BigDecimal.ZERO;
        boolean hasBrokerMv = false;

        for (ImportConfirmRow r : req.rows()) {
            if (r == null || r.rawCode() == null || r.rawCode().isBlank()) {
                throw new IllegalArgumentException("存在缺少 6 位证券代码的持仓行，请在预览表补全或取消勾选");
            }
            String rawCode = r.rawCode().trim().replaceAll("(?i)^(SH|SZ|BJ)", "");
            if (!rawCode.matches("^[0135689]\\d{5}$")) {
                throw new IllegalArgumentException("证券代码无效：" + r.rawCode());
            }
            if (r.shares() == null || r.shares() <= 0) {
                throw new IllegalArgumentException("标的 " + rawCode + " 的持仓份额必须为正整数");
            }
            BigDecimal avgCost = r.avgCost();
            BigDecimal totalCost = r.totalCost();
            if (avgCost == null && totalCost != null && totalCost.signum() > 0) {
                avgCost = totalCost.divide(BigDecimal.valueOf(r.shares()), 4, RoundingMode.HALF_UP);
            }
            if (avgCost == null || avgCost.signum() <= 0) {
                throw new IllegalArgumentException("标的 " + rawCode + " 缺少有效正数成本价");
            }
            if (totalCost == null || totalCost.signum() <= 0) {
                totalCost = avgCost.multiply(BigDecimal.valueOf(r.shares())).setScale(2, RoundingMode.HALF_UP);
            }
            InstrumentCode resolved = resolveTradeable(rawCode);
            String name = (r.name() == null || r.name().isBlank())
                    ? lookup.findByCode(rawCode).map(TonghuashunHoldingsParser.DictEntry::name).orElse(rawCode)
                    : r.name().trim();
            String group = normalizeAssetGroup(r.assetGroup(), resolved.assetType(), rawCode, name);

            if (r.brokerMarketValue() != null && r.brokerMarketValue().signum() > 0) {
                totalBrokerMv = totalBrokerMv.add(r.brokerMarketValue());
                hasBrokerMv = true;
            }

            PortfolioRepository.HoldingRow existing = deduped.get(resolved.key());
            if (existing != null) {
                long mergedShares = existing.shares() + r.shares();
                BigDecimal mergedCost = existing.totalCost().add(totalCost).setScale(2, RoundingMode.HALF_UP);
                BigDecimal mergedAvg = mergedCost.divide(BigDecimal.valueOf(mergedShares), 4, RoundingMode.HALF_UP);
                Long mergedAvail = (existing.availableShares() != null && r.availableShares() != null)
                        ? existing.availableShares() + r.availableShares() : existing.availableShares();
                BigDecimal mergedMv = (existing.brokerMarketValue() != null && r.brokerMarketValue() != null)
                        ? existing.brokerMarketValue().add(r.brokerMarketValue()) : existing.brokerMarketValue();
                deduped.put(resolved.key(), new PortfolioRepository.HoldingRow(
                        null, userId, resolved.key(), rawCode, resolved.assetType(), resolved.market(),
                        name, group, mergedShares, mergedAvail, mergedAvg, mergedCost, mergedMv,
                        source, trimNote(r.note()), now));
            } else {
                deduped.put(resolved.key(), new PortfolioRepository.HoldingRow(
                        null, userId, resolved.key(), rawCode, resolved.assetType(), resolved.market(),
                        name, group, r.shares(), r.availableShares(),
                        avgCost.setScale(4, RoundingMode.HALF_UP),
                        totalCost.setScale(2, RoundingMode.HALF_UP),
                        r.brokerMarketValue(), source, trimNote(r.note()), now));
            }
        }

        List<PortfolioRepository.HoldingRow> beforeImport = portfolioRepository.listHoldings(userId);
        if ("REPLACE".equals(syncMode)) {
            portfolioRepository.deleteAllHoldings(userId);
        }
        for (PortfolioRepository.HoldingRow row : deduped.values()) {
            portfolioRepository.upsertHolding(row);
        }

        PortfolioRepository.AccountRow acc = loadOrDefaultAccount(userId);
        BigDecimal nextCash = Boolean.TRUE.equals(req.updateCashBalance()) && req.cashBalance() != null
                && req.cashBalance().signum() >= 0
                ? req.cashBalance().setScale(2, RoundingMode.HALF_UP)
                : acc.cashBalance();
        portfolioRepository.upsertAccount(new PortfolioRepository.AccountRow(
                acc.id(), userId, acc.brokerName(), nextCash, acc.targetAllocationsJson(),
                acc.maxSingleWeightPct(), acc.maxGroupWeightPct(), acc.premiumWarnPct(),
                acc.stopLossWarnPct(), acc.takeProfitWarnPct(), acc.pushEnabled(), acc.pushChannelIdsJson(),
                source, now, acc.lastHealthPushDate(),
                acc.quietHoursEnabled(), acc.quietStartHour(), acc.quietEndHour()));

        List<PortfolioRepository.HoldingRow> afterAll = portfolioRepository.listHoldings(userId);
        boolean skipTradeLog = Boolean.TRUE.equals(req.skipTradeLog());
        if (!skipTradeLog) {
            recordAutoTradeDiffsQuietly(userId, now.toLocalDate(), beforeImport, afterAll, source);
        }
        BigDecimal afterTotalCost = afterAll.stream()
                .map(PortfolioRepository.HoldingRow::totalCost)
                .reduce(BigDecimal.ZERO, BigDecimal::add)
                .setScale(2, RoundingMode.HALF_UP);

        String modeLabel = "REPLACE".equals(syncMode) ? "全量覆盖对齐" : "增量合并更新";
        String summary = String.format("%s：导入 %d 只标的，当前共持有 %d 只（总成本 %,.2f 元）%s",
                modeLabel, deduped.size(), afterAll.size(), afterTotalCost.doubleValue(),
                skipTradeLog ? "（仅校准持仓，未计入自动交易流水）" : "");
        Long logId = portfolioRepository.insertSyncLog(new PortfolioRepository.SyncLogRow(
                null, userId, source, syncMode, afterAll.size(), afterTotalCost,
                hasBrokerMv ? totalBrokerMv.setScale(2, RoundingMode.HALF_UP) : null, summary, now));

        return new ImportConfirmResponse(logId, deduped.size(), afterAll.size(), afterTotalCost, summary);
    }

    private void recordAutoTradeDiffsQuietly(
            Long userId, LocalDate tradeDate,
            List<PortfolioRepository.HoldingRow> before,
            List<PortfolioRepository.HoldingRow> after,
            String source) {
        if (analyticsRepository == null) return;
        try {
            Map<String, BigDecimal> refPrices = buildDiffReferencePrices(before, after);
            for (PortfolioAnalyticsRepository.TradeLogRow diff :
                    PortfolioAnalyticsService.computeTradeDiffs(userId, tradeDate, before, after, source, refPrices)) {
                analyticsRepository.insertTradeLog(diff);
            }
        } catch (Exception e) {
            log.debug("自动识别交易变动流水跳过 userId={}: {}", userId, e.getMessage());
        }
    }

    private Map<String, BigDecimal> buildDiffReferencePrices(
            List<PortfolioRepository.HoldingRow> before,
            List<PortfolioRepository.HoldingRow> after) {
        Map<String, BigDecimal> out = new LinkedHashMap<>();
        List<PortfolioRepository.HoldingRow> combined = new ArrayList<>();
        if (before != null) combined.addAll(before);
        if (after != null) combined.addAll(after);
        if (combined.isEmpty()) return out;
        try {
            Map<String, MarketDataClient.EtfQuote> cached = fetchBatchQuotesCached(combined, LocalDateTime.now(clock));
            for (Map.Entry<String, MarketDataClient.EtfQuote> e : cached.entrySet()) {
                if (e.getValue() != null && e.getValue().price() != null && e.getValue().price().signum() > 0) {
                    out.put(e.getKey(), e.getValue().price());
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    public List<SyncLogView> listSyncLogs(Long userId, int limit) {
        return portfolioRepository.listRecentSyncLogs(userId, limit).stream()
                .map(r -> new SyncLogView(
                        r.id(), r.syncSource(), r.syncMode(), r.holdingsCount(),
                        r.totalCost(), r.totalMarketValue(), r.summary(),
                        r.createdAt() == null ? null : r.createdAt().format(TIME_FMT)))
                .toList();
    }

    // ------------------------------------------------------------------
    // 手动与定时持仓体检推送
    // ------------------------------------------------------------------

    public PushReportResponse pushHealthReportNow(Long userId) {
        PortfolioOverviewView view = overview(userId);
        if (view.totalCount() == 0) {
            throw new IllegalArgumentException("当前尚无云端持仓记录，请先导入同花顺持仓后再发送体检报告");
        }
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDate today = now.toLocalDate();
        String title = PortfolioRules.buildPushTitle(view, today);
        String markdown = PortfolioRules.formatHealthReportMarkdown(view, today);
        String summary = view.health().checklist().isEmpty() ? title : view.health().checklist().get(0);

        List<PushChannel> targets = resolveTargetChannels(userId, view.account().pushChannelIds());
        if (targets.isEmpty()) {
            throw new IllegalArgumentException("您尚未配置或启用任何推送渠道，请先前往「推送渠道」配置企业微信、飞书、钉钉或邮箱");
        }

        Report virtualReport = buildVirtualReport(today, now, title, summary, markdown);
        int sent = 0;
        int failed = 0;
        for (PushChannel ch : targets) {
            try {
                pushDispatcher.sendOne(ch, virtualReport);
                sent++;
            } catch (Exception e) {
                failed++;
                log.warn("手动推送个人持仓体检失败 user={} channel={}: {}", userId, ch.getId(), e.getMessage());
            }
        }
        if (sent > 0) {
            portfolioRepository.markHealthPushed(userId, today);
        }
        return new PushReportResponse(sent, failed, title, summary, markdown);
    }

    // ------------------------------------------------------------------
    // 一键智能校准行业分类、补齐缺失历史日线、近 60 日相关性矩阵与 DeepSeek 深度诊断
    // ------------------------------------------------------------------

    @Transactional
    public ReclassifyResponse reclassifyHoldings(Long userId) {
        List<PortfolioRepository.HoldingRow> holdings = portfolioRepository.listHoldings(userId);
        List<String> details = new ArrayList<>();
        int updated = 0;
        for (PortfolioRepository.HoldingRow h : holdings) {
            String nextGroup = TonghuashunHoldingsParser.inferAssetGroup(h.assetType(), h.rawCode(), h.name());
            if (!nextGroup.equals(h.assetGroup())) {
                portfolioRepository.updateHoldingAssetGroup(userId, h.instrumentCode(), nextGroup);
                updated++;
                details.add(h.name() + "（" + h.rawCode() + "）："
                        + PortfolioDTO.labelOfGroup(h.assetGroup()) + " → " + PortfolioDTO.labelOfGroup(nextGroup));
            }
        }
        return new ReclassifyResponse(updated, details, overview(userId));
    }

    public BackfillHistoryResponse backfillMissingHistory(Long userId) {
        List<PortfolioRepository.HoldingRow> holdings = portfolioRepository.listHoldings(userId);
        if (holdings.isEmpty()) {
            return new BackfillHistoryResponse(0, 0, 0, 0,
                    List.of("当前尚无持仓记录，请先导入持仓。"), overview(userId));
        }

        LocalDate today = LocalDate.now(clock);
        Map<String, List<PricePositionCalculator.Bar>> localSeries = loadLocalCloseSeries(holdings, today.minusDays(420), today);

        List<String> details = new ArrayList<>();
        int alreadyReady = 0;
        int backfilled = 0;
        int skippedOrFailed = 0;
        int attempted = 0;

        for (PortfolioRepository.HoldingRow h : holdings) {
            List<PricePositionCalculator.Bar> existing = localSeries.getOrDefault(h.rawCode(), List.of());
            LocalDate lastDate = existing.isEmpty() ? null : existing.get(existing.size() - 1).date();
            boolean needPrice = existing.size() < 60
                    || lastDate == null
                    || lastDate.isBefore(today.minusDays(14));
            boolean needStockVal = false;
            boolean needEtfPeWarmup = false;
            if (InstrumentCode.STOCK.equals(h.assetType())) {
                try {
                    long vc = warehouseRepository.countValuations(h.instrumentCode(), VALUATION_SOURCE_EASTMONEY);
                    needStockVal = vc < 120;
                } catch (Exception ignored) {
                    // ignore
                }
            } else if (InstrumentCode.ETF.equals(h.assetType()) && klinePeValuationResolver != null) {
                MarketQuotesEtfCatalog.Entry cat = MarketQuotesEtfCatalog.byCode(h.rawCode());
                if (cat != null && (MarketQuotesEtfCatalog.PE_CSINDEX.equals(cat.peSource())
                        || MarketQuotesEtfCatalog.PE_DANJUAN.equals(cat.peSource())
                        || MarketQuotesEtfCatalog.PE_CNINDEX.equals(cat.peSource())
                        || MarketQuotesEtfCatalog.PE_NIKKEI.equals(cat.peSource()))) {
                    needEtfPeWarmup = klinePeValuationResolver.resolveEtfFastLocal(h.rawCode(), today).isEmpty();
                }
            }

            if (!needPrice && !needStockVal && !needEtfPeWarmup) {
                alreadyReady++;
                continue;
            }
            if (attempted >= MAX_BACKFILL_PER_CALL) {
                skippedOrFailed++;
                details.add("已达单次温和补齐上限（" + MAX_BACKFILL_PER_CALL + " 只），其余标的请稍后再点一次继续补齐。");
                break;
            }
            attempted++;
            if (attempted > 1) {
                try {
                    Thread.sleep(200L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }

            String market = (h.market() == null || h.market().isBlank())
                    ? InstrumentCode.guessMarket(h.rawCode()) : h.market();
            try {
                if (InstrumentCode.ETF.equals(h.assetType())) {
                    boolean didAny = false;
                    if (needPrice) {
                        if (etfLiveKlineService == null) {
                            details.add(h.name() + "（" + h.rawCode() + "）：日线补齐服务未启用");
                        } else {
                            List<WarehouseRows.PriceBar> fetched = etfLiveKlineService.fetchAndStore(
                                    InstrumentCode.etf(h.rawCode(), market), h.name(), false);
                            if (fetched.size() >= 20) {
                                didAny = true;
                                details.add(h.name() + "（" + h.rawCode() + "）：已补齐 " + fetched.size() + " 根腾讯前复权日线");
                            } else if (!fetched.isEmpty()) {
                                didAny = true;
                                details.add(h.name() + "（" + h.rawCode() + "）：仅获取到 " + fetched.size() + " 根日线（可能上市时间较短，暂不足计算 1 年分位）");
                            } else {
                                details.add(h.name() + "（" + h.rawCode() + "）：暂未取到可用日线（可能处于限流冷却或新上市）");
                            }
                        }
                    }
                    if (needEtfPeWarmup && klinePeValuationResolver != null) {
                        if (klinePeValuationResolver.warmUpEtfPe(h.rawCode())) {
                            didAny = true;
                            details.add(h.name() + "（" + h.rawCode() + "）：已同步跟踪指数 PE 历史分位");
                        }
                    }
                    if (didAny) backfilled++;
                    else skippedOrFailed++;
                } else {
                    if (onDemandSyncService == null) {
                        skippedOrFailed++;
                        details.add(h.name() + "（" + h.rawCode() + "）：个股补齐服务未启用");
                        continue;
                    }
                    OnDemandSyncService.SyncReport sr = onDemandSyncService.sync(
                            InstrumentCode.stock(h.rawCode(), market), h.name());
                    if (sr != null && sr.fetchedFromSource()) {
                        backfilled++;
                        details.add(h.name() + "（" + h.rawCode() + "）：已同步最新日线/估值历史");
                    } else {
                        skippedOrFailed++;
                        details.add(h.name() + "（" + h.rawCode() + "）：本地已复用缓存或数据源冷却中");
                    }
                }
            } catch (Exception e) {
                skippedOrFailed++;
                log.warn("补齐持仓历史数据失败 code={}: {}", h.rawCode(), e.getMessage());
                details.add(h.name() + "（" + h.rawCode() + "）：补齐失败（" + e.getMessage() + "）");
            }
        }

        return new BackfillHistoryResponse(
                holdings.size(), backfilled, alreadyReady, skippedOrFailed, details, overview(userId));
    }

    public PortfolioAiDiagnosisResponse deepAiDiagnosis(Long userId, boolean demoMode) {
        LocalDateTime now = LocalDateTime.now(clock);
        PortfolioOverviewView view = demoMode ? demoOverview() : overview(userId);
        if (view.totalCount() == 0) {
            throw new IllegalArgumentException("当前尚无持仓记录，请先导入同花顺持仓后再执行深度诊断");
        }

        StyleExposureView style = PortfolioDeepDiagnosis.computeStyleExposure(view);
        PortfolioDeepDiagnosis.CorrelationMatrixResult corrResult;
        if (demoMode) {
            corrResult = new PortfolioDeepDiagnosis.CorrelationMatrixResult(
                    List.of(), List.of(), List.of(), List.of());
        } else {
            List<PortfolioRepository.HoldingRow> rawRows = portfolioRepository.listHoldings(userId);
            Map<String, List<PricePositionCalculator.Bar>> series = loadLocalCloseSeries(
                    rawRows, now.toLocalDate().minusDays(160), now.toLocalDate());
            corrResult = PortfolioDeepDiagnosis.computeCorrelations(view.holdings(), series, 60);
        }

        boolean aiGenerated = false;
        String markdown = null;
        String fallbackNote = null;

        if (!demoMode && aiClientService != null) {
            try {
                List<AiClientService.AiMessage> msgs = List.of(
                        new AiClientService.AiMessage("system", PortfolioDeepDiagnosis.buildAiSystemPrompt()),
                        new AiClientService.AiMessage("user",
                                PortfolioDeepDiagnosis.buildAiUserFactsPrompt(view, style, corrResult.pairs())));
                String aiReply = aiClientService.chat(msgs, 0.35, 1600, 40_000);
                if (isUsableAiReply(aiReply)) {
                    aiGenerated = true;
                    markdown = aiReply.trim();
                } else {
                    fallbackNote = "DeepSeek 返回降级提示（" + (aiReply == null ? "空响应" : aiReply.trim())
                            + "），已自动展示纯规则量化体检报告。";
                }
            } catch (Exception e) {
                log.warn("调用 DeepSeek 持仓深度诊断失败，回退规则报告: {}", e.getMessage());
                fallbackNote = "DeepSeek 诊断超时或暂不可用，已自动展示纯规则量化体检报告。";
            }
        } else if (demoMode) {
            fallbackNote = "公开演示模式展示纯规则深度体检报告；登录正式账号后可一键调用 DeepSeek 生成个性化诊断。";
        }

        if (markdown == null) {
            markdown = PortfolioDeepDiagnosis.buildRuleFallbackMarkdown(view, style, corrResult.pairs());
        }

        return new PortfolioAiDiagnosisResponse(
                aiGenerated,
                now.format(TIME_FMT),
                style,
                corrResult.pairs(),
                corrResult.codes(),
                corrResult.names(),
                corrResult.matrix(),
                markdown,
                fallbackNote,
                PortfolioDTO.DISCLAIMER);
    }

    private Map<String, List<PricePositionCalculator.Bar>> loadLocalCloseSeries(
            List<PortfolioRepository.HoldingRow> holdings, LocalDate from, LocalDate today) {
        Map<String, List<PricePositionCalculator.Bar>> out = new LinkedHashMap<>();
        if (holdings == null || holdings.isEmpty()) return out;

        Map<String, List<WarehouseRows.PriceBar>> bestBarsByCode = loadFreshestLocalBarsBatch(holdings, from);
        for (PortfolioRepository.HoldingRow h : holdings) {
            List<WarehouseRows.PriceBar> bars = bestBarsByCode.getOrDefault(h.rawCode(), List.of());
            if (!bars.isEmpty()) {
                List<PricePositionCalculator.Bar> mapped = bars.stream()
                        .filter(b -> b.tradeDate() != null && b.closePrice() != null && b.closePrice().signum() > 0)
                        .map(b -> new PricePositionCalculator.Bar(b.tradeDate(), b.closePrice()))
                        .toList();
                if (!mapped.isEmpty()) {
                    out.put(h.rawCode(), mapped);
                }
            }
        }
        return out;
    }

    /**
     * 批量对比本地三路前复权日线（{@code md_price_daily}、{@code etf_price_history}、{@code market_quotes_kline_daily}），
     * 按 {@link EtfPriceSeriesSelector#preferCandidate} 严格单源选出最新且最完整的一条序列（绝不混源、零外呼）。
     */
    private Map<String, List<WarehouseRows.PriceBar>> loadFreshestLocalBarsBatch(
            List<PortfolioRepository.HoldingRow> holdings, LocalDate from) {
        Map<String, List<WarehouseRows.PriceBar>> out = new LinkedHashMap<>();
        if (holdings == null || holdings.isEmpty()) return out;

        List<String> allKeys = new ArrayList<>(holdings.size());
        List<String> etfRawCodes = new ArrayList<>();
        List<String> tencentSymbols = new ArrayList<>(holdings.size());
        for (PortfolioRepository.HoldingRow h : holdings) {
            allKeys.add(h.instrumentCode());
            if (InstrumentCode.ETF.equals(h.assetType())) {
                etfRawCodes.add(h.rawCode());
            }
            String sym = toTencentSymbol(h.rawCode(), h.market());
            if (sym != null) tencentSymbols.add(sym);
        }

        // 1. 批量读 md_price_daily
        Map<String, List<WarehouseRows.PriceBar>> warehouseByKey = new HashMap<>();
        try {
            for (WarehouseRows.PriceBar bar : warehouseRepository.pricesFromBatch(allKeys, "QFQ", from)) {
                warehouseByKey.computeIfAbsent(bar.instrumentCode(), k -> new ArrayList<>()).add(bar);
            }
        } catch (Exception e) {
            log.debug("批量读取 md_price_daily 降级: {}", e.getMessage());
        }

        // 2. 批量读 etf_price_history（仅 ETF）
        Map<String, List<EtfPriceHistory>> etfHistByCode = new HashMap<>();
        if (!etfRawCodes.isEmpty() && etfPriceHistoryService != null) {
            try {
                List<EtfPriceHistory> batchHist = etfPriceHistoryService.latestBatch(
                        etfRawCodes, from, EtfPriceHistoryService.QFQ);
                if (batchHist != null) {
                    for (EtfPriceHistory row : batchHist) {
                        if (row != null && row.getFundCode() != null) {
                            etfHistByCode.computeIfAbsent(row.getFundCode(), k -> new ArrayList<>()).add(row);
                        }
                    }
                }
            } catch (Exception e) {
                log.debug("批量读取 etf_price_history 降级: {}", e.getMessage());
            }
        }

        // 3. 批量读 market_quotes_kline_daily（全行业 134 旗舰 ETF + 全部持仓收盘自动持久化）
        Map<String, List<GlobalBenchmarkKlineRepository.DailyBarRow>> persistedBySym = Map.of();
        if (marketQuotesKlineRepository != null && !tencentSymbols.isEmpty()) {
            try {
                persistedBySym = marketQuotesKlineRepository.findFromBatchAsc(tencentSymbols, from);
            } catch (Exception e) {
                log.debug("批量读取 market_quotes_kline_daily 降级: {}", e.getMessage());
            }
        }

        for (PortfolioRepository.HoldingRow h : holdings) {
            List<WarehouseRows.PriceBar> whSeries = selectSameSourcePriceBars(
                    warehouseByKey.getOrDefault(h.instrumentCode(), List.of()));
            List<WarehouseRows.PriceBar> etfSeries = InstrumentCode.ETF.equals(h.assetType())
                    ? toSelectedEtfPriceBars(h.instrumentCode(), etfHistByCode.getOrDefault(h.rawCode(), List.of()))
                    : List.of();
            String sym = toTencentSymbol(h.rawCode(), h.market());
            List<WarehouseRows.PriceBar> klineSeries = sym == null
                    ? List.of()
                    : toMarketQuotePriceBars(h.instrumentCode(), persistedBySym.getOrDefault(sym, List.of()));

            List<WarehouseRows.PriceBar> chosen = pickBestSingleSourceBars(whSeries, etfSeries, klineSeries);
            if (!chosen.isEmpty()) {
                out.put(h.rawCode(), chosen);
            }
        }
        return out;
    }

    static List<WarehouseRows.PriceBar> pickBestSingleSourceBars(
            List<WarehouseRows.PriceBar> warehouseBars,
            List<WarehouseRows.PriceBar> etfHistBars,
            List<WarehouseRows.PriceBar> marketQuotesBars) {
        List<WarehouseRows.PriceBar> best = warehouseBars == null ? List.of() : warehouseBars;
        if (preferBarsOver(etfHistBars, best)) {
            best = etfHistBars;
        }
        if (preferBarsOver(marketQuotesBars, best)) {
            best = marketQuotesBars;
        }
        return best;
    }

    private static boolean preferBarsOver(
            List<WarehouseRows.PriceBar> candidate, List<WarehouseRows.PriceBar> current) {
        if (candidate == null || candidate.isEmpty()) return false;
        LocalDate candLast = candidate.get(candidate.size() - 1).tradeDate();
        LocalDate currLast = (current == null || current.isEmpty())
                ? null : current.get(current.size() - 1).tradeDate();
        int currSize = current == null ? 0 : current.size();
        return EtfPriceSeriesSelector.preferCandidate(candLast, candidate.size(), currLast, currSize);
    }

    private static List<WarehouseRows.PriceBar> selectSameSourcePriceBars(List<WarehouseRows.PriceBar> rows) {
        if (rows == null || rows.isEmpty()) return List.of();
        List<WarehouseRows.PriceBar> valid = rows.stream()
                .filter(b -> b != null && b.tradeDate() != null && b.closePrice() != null && b.closePrice().signum() > 0)
                .toList();
        if (valid.isEmpty()) return List.of();
        if (valid.stream().map(WarehouseRows.PriceBar::source).distinct().count() <= 1) {
            return valid;
        }
        List<EtfPriceSeriesSelector.Point> pts = valid.stream()
                .map(b -> new EtfPriceSeriesSelector.Point(b.tradeDate(), b.closePrice(), b.source(), b.adjType()))
                .toList();
        List<EtfPriceSeriesSelector.Point> chosen = EtfPriceSeriesSelector.selectPoints(pts, 1000);
        if (chosen.isEmpty()) return List.of();
        String source = chosen.get(0).source();
        return valid.stream()
                .filter(b -> b.source() != null && source.equals(b.source().trim()))
                .toList();
    }

    private static List<WarehouseRows.PriceBar> toSelectedEtfPriceBars(
            String instrumentCode, List<EtfPriceHistory> hist) {
        if (hist == null || hist.isEmpty()) return List.of();
        List<EtfPriceSeriesSelector.Point> pts = hist.stream()
                .filter(p -> p != null && p.getTradeDate() != null && p.getClose() != null && p.getClose().signum() > 0)
                .map(p -> new EtfPriceSeriesSelector.Point(
                        p.getTradeDate(), p.getClose(), p.getSource(), p.getAdjustmentType()))
                .toList();
        List<EtfPriceSeriesSelector.Point> chosen = EtfPriceSeriesSelector.selectPoints(pts, 1000);
        if (chosen.isEmpty()) return List.of();
        String source = chosen.get(0).source();
        Map<LocalDate, EtfPriceHistory> byDate = new HashMap<>();
        for (EtfPriceHistory row : hist) {
            if (row != null && row.getTradeDate() != null && row.getSource() != null
                    && source.equals(row.getSource().trim())) {
                byDate.put(row.getTradeDate(), row);
            }
        }
        List<WarehouseRows.PriceBar> out = new ArrayList<>(chosen.size());
        for (EtfPriceSeriesSelector.Point pt : chosen) {
            EtfPriceHistory row = byDate.get(pt.date());
            if (row == null) continue;
            out.add(new WarehouseRows.PriceBar(
                    instrumentCode, row.getTradeDate(), EtfPriceHistoryService.QFQ,
                    row.getOpen(), row.getHigh(), row.getLow(), row.getClose(),
                    null, null, null, null, row.getSource(), row.getFetchedAt()));
        }
        return out;
    }

    private static List<WarehouseRows.PriceBar> toMarketQuotePriceBars(
            String instrumentCode, List<GlobalBenchmarkKlineRepository.DailyBarRow> rows) {
        if (rows == null || rows.isEmpty()) return List.of();
        List<WarehouseRows.PriceBar> out = new ArrayList<>(rows.size());
        for (GlobalBenchmarkKlineRepository.DailyBarRow r : rows) {
            if (r == null || r.tradeDate() == null || r.closePrice() == null || r.closePrice().signum() <= 0) {
                continue;
            }
            out.add(new WarehouseRows.PriceBar(
                    instrumentCode, r.tradeDate(), EtfPriceHistoryService.QFQ,
                    r.openPrice(), r.highPrice(), r.lowPrice(), r.closePrice(),
                    r.volume(), null, r.pctChange(), null, r.source(), r.fetchedAt()));
        }
        return out;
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

    /** 工作日盘后自动为开启定时推送的用户发送持仓体检（按用户+渠道+日期幂等防重）。 */
    public int dispatchScheduledDailyReports() {
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDate today = now.toLocalDate();
        List<PortfolioRepository.AccountRow> enabled = portfolioRepository.findPushEnabledAccounts();
        int dispatchedUsers = 0;
        for (PortfolioRepository.AccountRow acc : enabled) {
            try {
                if (today.equals(acc.lastHealthPushDate())) continue;
                PortfolioOverviewView view = overview(acc.userId());
                if (view.totalCount() == 0) continue;

                List<PushChannel> targets = resolveTargetChannels(acc.userId(), parseLongList(acc.pushChannelIdsJson()));
                if (targets.isEmpty()) continue;

                String title = PortfolioRules.buildPushTitle(view, today);
                String markdown = PortfolioRules.formatHealthReportMarkdown(view, today);
                String summary = view.health().checklist().isEmpty() ? title : view.health().checklist().get(0);
                Report report = buildVirtualReport(today, now, title, summary, markdown);

                Map<Long, Report> byChannel = new LinkedHashMap<>();
                for (PushChannel ch : targets) byChannel.put(ch.getId(), report);

                PushDispatcher.DispatchResult res = pushDispatcher.dispatchScheduledByChannel(
                        acc.userId(), byChannel, "portfolio_daily_health", today);
                if (res.ok() > 0) {
                    portfolioRepository.markHealthPushed(acc.userId(), today);
                    dispatchedUsers++;
                }
            } catch (Exception e) {
                log.warn("定时推送持仓收盘体检异常 user={}: {}", acc.userId(), e.getMessage());
            }
        }
        return dispatchedUsers;
    }

    /** 工作日盘中高门槛风控巡检：仅当持仓出现 HIGH 级高溢价(>=3%)或单日剧烈波动(>=5%)时发一次幂等提醒。 */
    public int dispatchIntradayHighRiskAlerts() {
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDate today = now.toLocalDate();
        List<PortfolioRepository.AccountRow> enabled = portfolioRepository.findPushEnabledAccounts();
        int alerted = 0;
        for (PortfolioRepository.AccountRow acc : enabled) {
            try {
                PortfolioOverviewView view = overview(acc.userId());
                if (view.totalCount() == 0) continue;

                List<PortfolioAlertView> highRisks = view.alerts().stream()
                        .filter(a -> "HIGH".equals(a.severity()) && ("PREMIUM".equals(a.category()) || "DRAWDOWN".equals(a.category())))
                        .toList();
                List<HoldingView> bigMoves = view.holdings().stream()
                        .filter(h -> h.pctChange() != null && h.pctChange().abs().compareTo(new BigDecimal("5.0")) >= 0)
                        .toList();
                if (highRisks.isEmpty() && bigMoves.isEmpty()) continue;

                List<PushChannel> targets = resolveTargetChannels(acc.userId(), parseLongList(acc.pushChannelIdsJson()));
                if (targets.isEmpty()) continue;

                StringBuilder md = new StringBuilder();
                md.append("### ⚡ 个人持仓盘中风控异动提醒（").append(now.format(TIME_FMT)).append("）\n\n");
                for (PortfolioAlertView a : highRisks) {
                    md.append("- 🔴 **").append(a.title()).append("**：").append(a.suggestion()).append("\n");
                }
                for (HoldingView h : bigMoves) {
                    md.append("- ⚡ **").append(h.name()).append("（").append(h.rawCode()).append("）盘中剧烈波动 ")
                            .append(PortfolioRules.signedPct(h.pctChange())).append("**（当前占比 ")
                            .append(h.weightPct()).append("%，累计浮盈 ")
                            .append(h.pnlPct() == null ? "--" : PortfolioRules.signedPct(h.pnlPct())).append("）\n");
                }
                md.append("\n> ").append(PortfolioDTO.DISCLAIMER);

                String title = "⚡【持仓盘中异动】" + (highRisks.size() + bigMoves.size()) + " 项高优风控提醒";
                Report report = buildVirtualReport(today, now, title, title, md.toString());
                Map<Long, Report> byChannel = new LinkedHashMap<>();
                for (PushChannel ch : targets) byChannel.put(ch.getId(), report);

                PushDispatcher.DispatchResult res = pushDispatcher.dispatchScheduledByChannel(
                        acc.userId(), byChannel, "portfolio_intraday_alert", today);
                if (res.ok() > 0) alerted++;
            } catch (Exception e) {
                log.warn("盘中持仓风控巡检异常 user={}: {}", acc.userId(), e.getMessage());
            }
        }
        return alerted;
    }

    // ------------------------------------------------------------------
    // 零外呼本地数仓融合 + 单次腾讯批量行情（带缓存）
    // ------------------------------------------------------------------

    private Map<String, MarketDataClient.EtfQuote> fetchBatchQuotesCached(
            List<PortfolioRepository.HoldingRow> holdings, LocalDateTime now) {
        if (holdings == null || holdings.isEmpty()) return Map.of();
        List<String> symbols = new ArrayList<>();
        for (PortfolioRepository.HoldingRow h : holdings) {
            String sym = toTencentSymbol(h.rawCode(), h.market());
            if (sym != null) symbols.add(sym);
        }
        if (symbols.isEmpty()) return Map.of();

        List<String> sorted = symbols.stream().distinct().sorted().toList();
        String key = String.join(",", sorted);
        long ttl = isTradingHours(now) ? INTRADAY_QUOTE_TTL_SECONDS : OFFHOURS_QUOTE_TTL_SECONDS;
        QuoteCacheEntry hit = quoteCache.get(key);
        if (hit != null && Duration.between(hit.fetchedAt(), now).getSeconds() < ttl) {
            return hit.quotes();
        }
        try {
            Map<String, MarketDataClient.EtfQuote> fetched = altQuoteSource.fetchTencentQuotesBySymbols(sorted);
            if (!fetched.isEmpty()) {
                if (quoteCache.size() >= 32) quoteCache.clear();
                quoteCache.put(key, new QuoteCacheEntry(fetched, now));
                return fetched;
            }
            return hit != null ? hit.quotes() : Map.of();
        } catch (Exception e) {
            log.warn("拉取持仓批量腾讯行情失败，降级使用缓存/本地参考: {}", e.getMessage());
            return hit != null ? hit.quotes() : Map.of();
        }
    }

    private Map<String, PortfolioRules.HoldingLocalContext> buildLocalContexts(
            List<PortfolioRepository.HoldingRow> holdings,
            Map<String, MarketDataClient.EtfQuote> quotes,
            LocalDate today) {
        if (holdings == null || holdings.isEmpty()) return Map.of();

        List<String> allKeys = new ArrayList<>();
        List<String> stockKeys = new ArrayList<>();
        List<MarketValuationHistoryService.Key> indexValKeys = new ArrayList<>();
        Map<String, String> etfToIndexCode = new HashMap<>();

        for (PortfolioRepository.HoldingRow h : holdings) {
            allKeys.add(h.instrumentCode());
            if (InstrumentCode.STOCK.equals(h.assetType())) {
                stockKeys.add(h.instrumentCode());
            } else if (InstrumentCode.ETF.equals(h.assetType())) {
                IndexFundPool.Fund fund = indexFundPool.byEtfCode(h.rawCode());
                if (fund == null) {
                    MarketQuotesEtfCatalog.Entry cat = MarketQuotesEtfCatalog.byCode(h.rawCode());
                    if (cat != null && MarketQuotesEtfCatalog.PE_POOL.equals(cat.peSource()) && cat.peIndexCode() != null) {
                        fund = indexFundPool.byIndexCode(cat.peIndexCode());
                    }
                }
                if (fund != null && fund.indexCode() != null && fund.percentileMethod() != null) {
                    etfToIndexCode.put(h.rawCode(), fund.indexCode());
                    indexValKeys.add(new MarketValuationHistoryService.Key(fund.indexCode(), fund.percentileMethod()));
                }
            }
        }

        // 1. 批量读本地三路前复权日线并按新鲜度优先严格单源挑选（md_price_daily / etf_price_history / market_quotes_kline_daily，零外呼）
        Map<String, List<WarehouseRows.PriceBar>> barsByRawCode = loadFreshestLocalBarsBatch(
                holdings, today.minusDays(420));

        // 2. 批量读个股本地估值历史（东财估值分析 5 年窗口，零外呼）
        Map<String, List<WarehouseRows.ValuationPoint>> valByStock = new HashMap<>();
        if (!stockKeys.isEmpty()) {
            try {
                List<WarehouseRows.ValuationPoint> batchVal = warehouseRepository.valuationSeriesBatch(
                        stockKeys, VALUATION_SOURCE_EASTMONEY, today.minusYears(5));
                for (WarehouseRows.ValuationPoint pt : batchVal) {
                    valByStock.computeIfAbsent(pt.instrumentCode(), k -> new ArrayList<>()).add(pt);
                }
            } catch (Exception e) {
                log.debug("批量读取本地个股估值降级: {}", e.getMessage());
            }
        }

        // 3. 批量读 ETF 对应指数 PE 分位（零外呼）
        Map<String, MarketValuationHistory> indexValMap = Map.of();
        if (!indexValKeys.isEmpty()) {
            try {
                indexValMap = valuationHistoryService.latestForIndices(indexValKeys);
            } catch (Exception e) {
                log.debug("批量读取指数估值降级: {}", e.getMessage());
            }
        }

        // 4. 读最新全市场预取快照补充个股行业与 PE（零外呼）
        Map<String, StockRow> prefetchByCode = new HashMap<>();
        if (prefetchService != null && !stockKeys.isEmpty()) {
            try {
                prefetchService.latestSnapshotUpTo(today, 30).ifPresent(snap -> {
                    for (StockRow r : snap.rows()) {
                        if (r.getCode() != null) prefetchByCode.put(r.getCode(), r);
                    }
                });
            } catch (Exception ignored) {
                // optional enrichment
            }
        }

        // 5. 读市场观察内存缓存补充 ETF 四象限（严格零外呼）
        Map<String, MarketPulseDTO.ValuationQuadrantView> pulseByEtf = new HashMap<>();
        if (marketPulseService != null) {
            marketPulseService.peekCachedSnapshot().ifPresent(snap -> {
                if (snap.etfs() != null) {
                    for (MarketPulseDTO.EtfPulseCard card : snap.etfs()) {
                        if (card.code() != null && card.quadrant() != null
                                && !"UNAVAILABLE".equals(card.quadrant().quadrantCode())) {
                            pulseByEtf.put(card.code(), card.quadrant());
                        }
                    }
                }
            });
        }

        Map<String, PortfolioRules.HoldingLocalContext> out = new LinkedHashMap<>();
        for (PortfolioRepository.HoldingRow h : holdings) {
            MarketDataClient.EtfQuote q = quotes.get(h.rawCode());
            List<WarehouseRows.PriceBar> bars = barsByRawCode.getOrDefault(h.rawCode(), List.of());

            BigDecimal pricePct = null;
            BigDecimal ma20 = null;
            BigDecimal ma60 = null;
            if (bars.size() >= 20) {
                TechnicalCalculator.TechnicalSummary tech = TechnicalCalculator.compute(bars);
                ma20 = tech.ma20();
                ma60 = tech.ma60();
                pricePct = tech.pricePercentile1y();
                if (pricePct == null) {
                    List<PricePositionCalculator.Bar> kBars = bars.stream()
                            .filter(b -> b.closePrice() != null && b.closePrice().signum() > 0)
                            .map(b -> new PricePositionCalculator.Bar(b.tradeDate(), b.closePrice()))
                            .toList();
                    PricePosition pp = PricePositionCalculator.compute(kBars);
                    if (pp != null && pp.isAvailable()) {
                        pricePct = pp.getPricePercentile();
                    }
                    if (ma20 == null && kBars.size() >= 20) ma20 = avgClose(kBars, 20);
                    if (ma60 == null && kBars.size() >= 60) ma60 = avgClose(kBars, 60);
                }
            }

            BigDecimal peTtm = q != null ? q.peTtm() : null;
            BigDecimal pePct = null;
            String industry = null;
            if (InstrumentCode.STOCK.equals(h.assetType())) {
                StockRow sr = prefetchByCode.get(h.rawCode());
                if (sr != null) {
                    industry = sr.getIndustry();
                    if (peTtm == null) peTtm = sr.getPeTtm();
                }
                List<WarehouseRows.ValuationPoint> vPts = valByStock.getOrDefault(h.instrumentCode(), List.of());
                if (vPts.size() >= 120) {
                    ValuationMath.Percentiles pcts = ValuationMath.compute(vPts);
                    WarehouseRows.ValuationPoint lastPt = vPts.get(vPts.size() - 1);
                    pePct = ValuationMath.latestPePercentile(pcts, lastPt.tradeDate());
                    if (peTtm == null) peTtm = lastPt.peTtm();
                }
            } else if (InstrumentCode.ETF.equals(h.assetType())) {
                String idxCode = etfToIndexCode.get(h.rawCode());
                if (idxCode != null) {
                    MarketValuationHistory mv = indexValMap.get(idxCode);
                    if (mv != null) {
                        peTtm = mv.getPeTtm();
                        pePct = mv.getPePercentile();
                    }
                }
                if (pePct == null && klinePeValuationResolver != null) {
                    try {
                        Optional<KlinePeValuationResolver.LocalEtfPe> fastPe =
                                klinePeValuationResolver.resolveEtfFastLocal(h.rawCode(), today);
                        if (fastPe.isPresent()) {
                            peTtm = fastPe.get().peTtm();
                            pePct = fastPe.get().pePercentile();
                        }
                    } catch (Exception ignored) {
                        // optional local/cache PE enrichment
                    }
                }
            }

            MarketPulseDTO.ValuationQuadrantView quad = pulseByEtf.get(h.rawCode());
            out.put(h.rawCode(), new PortfolioRules.HoldingLocalContext(
                    q, peTtm, pePct, pricePct, ma20, ma60, industry,
                    quad == null ? null : quad.quadrantCode(),
                    quad == null ? null : quad.quadrantLabel()));
        }
        return out;
    }

    // ------------------------------------------------------------------
    // 本地名称反查字典 + 现价交叉消歧（彻底解决同花顺无代码截图同名 ETF 错配）
    // ------------------------------------------------------------------

    private static final int MAX_CANDIDATES_PER_ROW = 15;
    private static final int MAX_CANDIDATE_QUOTES_TOTAL = 120;
    private static final int QUOTE_BATCH_SIZE = 50;
    private static final BigDecimal PRICE_LOCK_TOLERANCE_PCT = new BigDecimal("3.00");
    private static final BigDecimal PRICE_WARN_TOLERANCE_PCT = new BigDecimal("8.00");
    private static final BigDecimal EXPLICIT_CODE_WARN_TOLERANCE_PCT = new BigDecimal("15.00");

    /** 常见公募基金公司简称后缀（按长度降序，便于将「房地产ETF南方」归一化为「房地产ETF」做同名兄弟全召回）。 */
    private static final List<String> FUND_HOUSE_SUFFIXES = List.of(
            "华泰柏瑞", "景顺长城", "前海开源", "国投瑞银", "民生加银", "西藏东财", "兴证全球",
            "国寿安保", "中信建投", "华泰紫金",
            "易方达", "汇添富", "国联安", "海富通", "东方红", "申万菱",
            "华夏", "南方", "广发", "嘉实", "博时", "国泰", "华宝", "天弘", "富国", "银华",
            "鹏华", "招商", "工银", "平安", "永赢", "摩根", "大成", "景顺", "华安", "万家",
            "兴业", "建信", "中银", "东财", "浦银", "申万", "东证", "浙商", "方正", "中金",
            "财通", "华富", "泰康", "农银", "交银", "长城", "光大", "兴银", "融通", "诺安",
            "中欧", "国联", "中融", "华商", "创金", "鑫元", "鹏扬", "国金", "银河", "西部");

    /** 手机同花顺常见历史简称/缩写与全市场标准简称的等价扩展表。 */
    private static final Map<String, List<String>> MOBILE_NAME_ALIASES = buildMobileNameAliases();

    private static Map<String, List<String>> buildMobileNameAliases() {
        Map<String, List<String>> map = new LinkedHashMap<>();
        map.put("地产ETF", List.of("房地产ETF", "地产ETF", "房地产"));
        map.put("房地产ETF", List.of("房地产ETF", "地产ETF"));
        map.put("地产", List.of("房地产ETF", "地产ETF"));
        map.put("恒指科技", List.of("恒生科技ETF", "恒指科技ETF", "恒生科技"));
        map.put("恒生科技", List.of("恒生科技ETF", "恒指科技ETF"));
        map.put("恒科", List.of("恒生科技ETF"));
        map.put("中概互联", List.of("中概互联网ETF", "中概互联ETF", "中概互联50"));
        map.put("中概互联网", List.of("中概互联网ETF", "中概互联ETF"));
        map.put("300ETF", List.of("沪深300ETF", "300ETF"));
        map.put("500ETF", List.of("中证500ETF", "500ETF"));
        map.put("1000ETF", List.of("中证1000ETF", "1000ETF"));
        map.put("A500", List.of("中证A500ETF", "A500ETF"));
        map.put("A500ETF", List.of("中证A500ETF", "A500ETF"));
        map.put("基建50", List.of("基建ETF", "基建50ETF", "基建工程ETF"));
        map.put("基建ETF", List.of("基建ETF", "基建50ETF", "基建工程ETF"));
        map.put("日经ETF", List.of("日经ETF", "日经225ETF"));
        map.put("日经225", List.of("日经225ETF", "日经ETF"));
        map.put("消费ETF", List.of("消费ETF", "主要消费ETF", "消费50ETF", "可选消费ETF"));
        map.put("科创50", List.of("科创50ETF", "科创ETF"));
        map.put("科创100", List.of("科创100ETF"));
        map.put("创业板", List.of("创业板ETF"));
        map.put("科创半导体", List.of("科创半导体ETF", "科创半导体设备ETF", "科创芯片ETF"));
        map.put("纳指ETF", List.of("纳指ETF", "纳斯达克ETF", "纳指100ETF"));
        map.put("纳指100", List.of("纳指100ETF", "纳指ETF", "纳斯达克ETF"));
        map.put("标普500", List.of("标普500ETF", "标普ETF"));
        map.put("养殖ETF", List.of("养殖ETF", "畜牧ETF"));
        map.put("卫星ETF", List.of("卫星ETF", "卫星产业ETF"));
        map.put("黄金ETF", List.of("黄金ETF", "上海金ETF"));
        map.put("红利ETF", List.of("红利ETF", "红利低波ETF"));
        return Collections.unmodifiableMap(map);
    }

    private record IndexedDictEntry(
            TonghuashunHoldingsParser.DictEntry entry,
            String normFull,
            String normStripped,
            int sourcePriority
    ) {}

    TonghuashunHoldingsParser.NameLookup buildLocalNameLookup() {
        Map<String, TonghuashunHoldingsParser.DictEntry> byCode = new LinkedHashMap<>();
        List<IndexedDictEntry> allIndexed = new ArrayList<>();
        Set<String> seenCodes = new LinkedHashSet<>();

        // 1. 47 只核心指数 ETF 池（高优先序，但绝不丢弃同名的其他 ETF）
        for (IndexFundPool.Fund f : indexFundPool.funds()) {
            if (f.etfCode() == null || f.etfCode().isBlank()) continue;
            String code = f.etfCode().trim();
            String primaryName = (f.etfName() != null && !f.etfName().isBlank()) ? f.etfName().trim() : f.indexName();
            TonghuashunHoldingsParser.DictEntry entry = new TonghuashunHoldingsParser.DictEntry(
                    code, primaryName, InstrumentCode.ETF, InstrumentCode.guessMarket(code));
            byCode.putIfAbsent(code, entry);
            if (seenCodes.add(code)) {
                allIndexed.add(indexEntry(entry, 0));
            }
        }

        // 2. 数仓母表 md_instrument（含全市场 1,700+ ETF 与 5,500+ A 股，全量保留所有同名兄弟 ETF）
        for (TonghuashunHoldingsParser.DictEntry e : portfolioRepository.loadWarehouseInstrumentsForLookup()) {
            if (e.rawCode() == null || e.rawCode().isBlank()) continue;
            String code = e.rawCode().trim();
            byCode.putIfAbsent(code, e);
            if (seenCodes.add(code)) {
                allIndexed.add(indexEntry(e, 1));
            }
        }

        // 3. 预取快照 5000+ A 股（含最新简称）
        if (prefetchService != null) {
            try {
                prefetchService.latestSnapshotUpTo(LocalDate.now(clock), 60).ifPresent(snap -> {
                    for (StockRow r : snap.rows()) {
                        if (r.getCode() == null || r.getName() == null) continue;
                        String code = r.getCode().trim();
                        String assetType = r.isEtf() ? InstrumentCode.ETF : InstrumentCode.STOCK;
                        String market = r.getMarket() == 1 ? "SH" : InstrumentCode.guessMarket(code);
                        TonghuashunHoldingsParser.DictEntry entry = new TonghuashunHoldingsParser.DictEntry(
                                code, r.getName().trim(), assetType, market);
                        byCode.putIfAbsent(code, entry);
                        if (seenCodes.add(code)) {
                            allIndexed.add(indexEntry(entry, 2));
                        }
                    }
                });
            } catch (Exception ignored) {
                // optional
            }
        }

        return new TonghuashunHoldingsParser.NameLookup() {
            @Override
            public Optional<TonghuashunHoldingsParser.DictEntry> findByCode(String rawCode) {
                if (rawCode == null) return Optional.empty();
                return Optional.ofNullable(byCode.get(rawCode.trim()));
            }

            @Override
            public Optional<TonghuashunHoldingsParser.DictEntry> findByName(String rawName) {
                List<TonghuashunHoldingsParser.DictEntry> cands = findCandidatesByName(rawName);
                return cands.isEmpty() ? Optional.empty() : Optional.of(cands.get(0));
            }

            @Override
            public List<TonghuashunHoldingsParser.DictEntry> findCandidatesByName(String rawName) {
                return resolveNameCandidates(rawName, allIndexed);
            }
        };
    }

    private static IndexedDictEntry indexEntry(TonghuashunHoldingsParser.DictEntry entry, int priority) {
        String normFull = normalizeLookupName(entry.name());
        String normStripped = stripFundHouseSuffix(normFull);
        return new IndexedDictEntry(entry, normFull, normStripped, priority);
    }

    static List<TonghuashunHoldingsParser.DictEntry> resolveNameCandidates(
            String rawName, List<IndexedDictEntry> allIndexed) {
        String norm = normalizeLookupName(rawName);
        if (norm.length() < 2 || allIndexed.isEmpty()) return List.of();

        List<String> queries = expandNameQueries(norm);
        boolean etfHint = looksLikeEtfQuery(norm, queries);

        // 先检查是否精确命中唯一普通个股（如「贵州茅台」），避免混入不相关 ETF
        List<TonghuashunHoldingsParser.DictEntry> exactStocks = new ArrayList<>();
        if (!etfHint) {
            for (IndexedDictEntry idx : allIndexed) {
                if (InstrumentCode.STOCK.equals(idx.entry().assetType()) && idx.normFull().equals(norm)) {
                    exactStocks.add(idx.entry());
                }
            }
            if (exactStocks.size() == 1) {
                return exactStocks;
            }
        }

        Map<String, TonghuashunHoldingsParser.DictEntry> tier1 = new LinkedHashMap<>();
        Map<String, TonghuashunHoldingsParser.DictEntry> tier2 = new LinkedHashMap<>();
        Map<String, TonghuashunHoldingsParser.DictEntry> tier3 = new LinkedHashMap<>();

        for (String q : queries) {
            if (q.length() < 2) continue;
            for (IndexedDictEntry idx : allIndexed) {
                if (etfHint && !InstrumentCode.ETF.equals(idx.entry().assetType())) {
                    continue;
                }
                String code = idx.entry().rawCode();
                if (tier1.containsKey(code)) continue;
                String full = idx.normFull();
                String stripped = idx.normStripped();

                if (full.equals(q) || stripped.equals(q)) {
                    tier1.put(code, idx.entry());
                } else if (full.startsWith(q) || stripped.startsWith(q)
                        || (q.length() >= 4 && q.startsWith(stripped) && stripped.length() >= 4)) {
                    tier2.putIfAbsent(code, idx.entry());
                } else if (q.length() >= 3 && (full.contains(q) || stripped.contains(q))) {
                    tier3.putIfAbsent(code, idx.entry());
                }
            }
        }

        LinkedHashMap<String, TonghuashunHoldingsParser.DictEntry> merged = new LinkedHashMap<>();
        merged.putAll(tier1);
        merged.putAll(tier2);
        // 当精确/前缀召回不足，或属于容易被简称截断的 ETF 查询时，补充包含匹配（如 300ETF -> 沪深300ETF）
        if (merged.size() < 6 || etfHint) {
            for (Map.Entry<String, TonghuashunHoldingsParser.DictEntry> e : tier3.entrySet()) {
                merged.putIfAbsent(e.getKey(), e.getValue());
                if (merged.size() >= MAX_CANDIDATES_PER_ROW) break;
            }
        }

        List<TonghuashunHoldingsParser.DictEntry> out = new ArrayList<>();
        for (TonghuashunHoldingsParser.DictEntry e : merged.values()) {
            out.add(e);
            if (out.size() >= MAX_CANDIDATES_PER_ROW) break;
        }
        return out;
    }

    private static List<String> expandNameQueries(String norm) {
        Set<String> out = new LinkedHashSet<>();
        out.add(norm);

        // 手机同花顺 4 字截断兼容（如「机器人E」「半导体E」「红利低波ET」）
        if (norm.length() >= 3 && (norm.endsWith("ET") || (norm.endsWith("E") && !norm.endsWith("ETF")))) {
            String stem = norm.endsWith("ET") ? norm.substring(0, norm.length() - 2) : norm.substring(0, norm.length() - 1);
            if (!stem.isEmpty()) {
                out.add(stem + "ETF");
            }
        }

        String stripped = stripFundHouseSuffix(norm);
        if (stripped.length() >= 2) {
            out.add(stripped);
        }

        List<String> aliases = MOBILE_NAME_ALIASES.get(norm);
        if (aliases != null) {
            for (String a : aliases) {
                String na = normalizeLookupName(a);
                if (na.length() >= 2) out.add(na);
            }
        }
        if (!stripped.equals(norm)) {
            List<String> strippedAliases = MOBILE_NAME_ALIASES.get(stripped);
            if (strippedAliases != null) {
                for (String a : strippedAliases) {
                    String na = normalizeLookupName(a);
                    if (na.length() >= 2) out.add(na);
                }
            }
        }

        // 常见指数/板块简称若未带 ETF 后缀，补一条带 ETF 后缀的查询（如「科创50」->「科创50ETF」）
        if (!norm.contains("ETF") && !norm.contains("LOF") && norm.length() >= 2) {
            out.add(norm + "ETF");
        }
        return new ArrayList<>(out);
    }

    private static boolean looksLikeEtfQuery(String norm, List<String> expanded) {
        if (norm.contains("ETF") || norm.contains("LOF") || norm.endsWith("E") || norm.endsWith("ET")) {
            return true;
        }
        if (MOBILE_NAME_ALIASES.containsKey(norm)) {
            return true;
        }
        for (String q : expanded) {
            if (q.contains("ETF") && !q.equals(norm + "ETF")) {
                return true;
            }
        }
        return false;
    }

    private static String stripFundHouseSuffix(String norm) {
        if (norm == null || norm.length() <= 3) return norm == null ? "" : norm;
        for (String suffix : FUND_HOUSE_SUFFIXES) {
            if (norm.endsWith(suffix) && norm.length() - suffix.length() >= 3) {
                return norm.substring(0, norm.length() - suffix.length());
            }
        }
        return norm;
    }

    /**
     * 对导入预览结果执行「多候选现价交叉核验与代码消歧」：
     * <ul>
     *   <li>收集全部同名/近名候选代码，一次性批量拉取腾讯实时价（休市为最新收盘价，缺失回退本地数仓）；</li>
     *   <li>将每个候选代码的现价与截图/文件中的「现价」或「参考市值 / 持仓份额」比对，自动锁定现价最贴合的 6 位代码；</li>
     *   <li>若多只同名标的现价相近（均在 3% 内）或最优匹配仍偏差 > 8%，标为 WARNING 并返回候选列表供前端一键切换。</li>
     * </ul>
     */
    ImportPreviewResponse enrichAndDisambiguatePreview(
            ImportPreviewResponse raw, TonghuashunHoldingsParser.NameLookup lookup) {
        if (raw == null || raw.rows() == null || raw.rows().isEmpty()) {
            return raw;
        }
        TonghuashunHoldingsParser.NameLookup safeLookup = lookup != null ? lookup : TonghuashunHoldingsParser.EMPTY_LOOKUP;

        // 1. 为每一行收集候选代码列表
        List<List<TonghuashunHoldingsParser.DictEntry>> rowCandidates = new ArrayList<>(raw.rows().size());
        Map<String, String> codeToMarket = new LinkedHashMap<>();

        for (ImportPreviewRow r : raw.rows()) {
            Map<String, TonghuashunHoldingsParser.DictEntry> cands = new LinkedHashMap<>();
            if (r.nameResolvedByDict() || r.rawCode() == null || r.rawCode().isBlank()) {
                for (TonghuashunHoldingsParser.DictEntry e : safeLookup.findCandidatesByName(r.name())) {
                    cands.putIfAbsent(e.rawCode(), e);
                }
                if (r.rawCode() != null && !r.rawCode().isBlank() && !cands.containsKey(r.rawCode())) {
                    TonghuashunHoldingsParser.DictEntry fallback = safeLookup.findByCode(r.rawCode())
                            .orElse(new TonghuashunHoldingsParser.DictEntry(
                                    r.rawCode(), r.name(),
                                    r.assetType() != null ? r.assetType() : InstrumentCode.ETF,
                                    r.market() != null ? r.market() : InstrumentCode.guessMarket(r.rawCode())));
                    cands.put(r.rawCode(), fallback);
                }
            } else {
                TonghuashunHoldingsParser.DictEntry exact = safeLookup.findByCode(r.rawCode())
                        .orElse(new TonghuashunHoldingsParser.DictEntry(
                                r.rawCode(), r.name(),
                                r.assetType() != null ? r.assetType() : InstrumentCode.ETF,
                                r.market() != null ? r.market() : InstrumentCode.guessMarket(r.rawCode())));
                cands.put(r.rawCode(), exact);
            }
            List<TonghuashunHoldingsParser.DictEntry> list = new ArrayList<>(cands.values());
            rowCandidates.add(list);
        }
        // 两轮公平配额：第一轮先为每行保留主候选，第二轮再轮询每行前 6 个候选直至达到全局上限，避免前几行热门简称吃光配额
        int maxPerRow = 6;
        for (int rank = 0; rank < maxPerRow && codeToMarket.size() < MAX_CANDIDATE_QUOTES_TOTAL; rank++) {
            for (List<TonghuashunHoldingsParser.DictEntry> list : rowCandidates) {
                if (rank >= list.size()) continue;
                TonghuashunHoldingsParser.DictEntry e = list.get(rank);
                if (codeToMarket.size() >= MAX_CANDIDATE_QUOTES_TOTAL) break;
                String m = (e.market() == null || e.market().isBlank())
                        ? InstrumentCode.guessMarket(e.rawCode()) : e.market();
                codeToMarket.putIfAbsent(e.rawCode(), m);
            }
        }

        // 2. 一次性批量获取候选代码实时/最新收盘价
        Map<String, BigDecimal> candidatePrices = fetchCandidateLatestPrices(codeToMarket);

        // 3. 逐行按现价贴近度重排消歧并生成核验提示
        List<ImportPreviewRow> enrichedRows = new ArrayList<>(raw.rows().size());
        int priceVerifiedCount = 0;
        int mismatchWarnCount = 0;

        for (int i = 0; i < raw.rows().size(); i++) {
            ImportPreviewRow r = raw.rows().get(i);
            List<TonghuashunHoldingsParser.DictEntry> cands = rowCandidates.get(i);
            BigDecimal refPrice = r.screenshotPrice();
            if (refPrice == null && r.brokerMarketValue() != null && r.brokerMarketValue().signum() > 0
                    && r.shares() != null && r.shares() > 0) {
                refPrice = r.brokerMarketValue().divide(BigDecimal.valueOf(r.shares()), 4, RoundingMode.HALF_UP);
            }

            if (cands.isEmpty()) {
                enrichedRows.add(r);
                continue;
            }

            record ScoredCandidate(
                    TonghuashunHoldingsParser.DictEntry entry,
                    BigDecimal livePrice,
                    BigDecimal signedDiffPct,
                    BigDecimal absDiffPct,
                    int originalRank
            ) {}

            List<ScoredCandidate> scored = new ArrayList<>(cands.size());
            for (int idx = 0; idx < cands.size(); idx++) {
                TonghuashunHoldingsParser.DictEntry e = cands.get(idx);
                BigDecimal lp = candidatePrices.get(e.rawCode());
                BigDecimal signedDiff = null;
                BigDecimal absDiff = null;
                if (refPrice != null && refPrice.signum() > 0 && lp != null && lp.signum() > 0) {
                    signedDiff = lp.subtract(refPrice)
                            .multiply(BigDecimal.valueOf(100))
                            .divide(refPrice, 2, RoundingMode.HALF_UP);
                    absDiff = signedDiff.abs();
                }
                scored.add(new ScoredCandidate(e, lp, signedDiff, absDiff, idx));
            }

            boolean needDisambiguate = r.nameResolvedByDict() || r.rawCode() == null || r.rawCode().isBlank();
            if (needDisambiguate && refPrice != null && refPrice.signum() > 0) {
                scored.sort((a, b) -> {
                    boolean aHas = a.absDiffPct() != null;
                    boolean bHas = b.absDiffPct() != null;
                    if (aHas != bHas) return aHas ? -1 : 1;
                    if (aHas) {
                        int cmp = a.absDiffPct().compareTo(b.absDiffPct());
                        if (cmp != 0) return cmp;
                    }
                    return Integer.compare(a.originalRank(), b.originalRank());
                });
            }

            ScoredCandidate best = scored.get(0);
            List<ImportCodeCandidate> candidateViews = scored.stream()
                    .limit(6)
                    .map(sc -> new ImportCodeCandidate(
                            sc.entry().rawCode(),
                            sc.entry().name(),
                            sc.entry().assetType(),
                            sc.entry().market(),
                            sc.livePrice() == null ? null : sc.livePrice().setScale(4, RoundingMode.HALF_UP),
                            sc.signedDiffPct()))
                    .toList();

            String finalCode = needDisambiguate ? best.entry().rawCode() : r.rawCode();
            String finalName = needDisambiguate ? best.entry().name() : r.name();
            String finalInstrumentCode = r.instrumentCode();
            String finalAssetType = r.assetType();
            String finalMarket = r.market();
            String finalGroup = r.assetGroup();

            if (needDisambiguate && finalCode != null && !finalCode.isBlank()) {
                InstrumentCode resolved = resolveTradeable(finalCode);
                finalInstrumentCode = resolved.key();
                finalAssetType = resolved.assetType();
                finalMarket = resolved.market();
                finalGroup = TonghuashunHoldingsParser.inferAssetGroup(finalAssetType, finalCode, finalName);
            }

            String finalStatus = r.status();
            String finalMsg = r.message();

            if (!"ERROR".equals(finalStatus)) {
                if (needDisambiguate) {
                    if (refPrice != null && best.livePrice() != null && best.absDiffPct() != null) {
                        long otherCloseCount = scored.stream()
                                .skip(1)
                                .filter(sc -> sc.absDiffPct() != null
                                        && sc.absDiffPct().compareTo(PRICE_LOCK_TOLERANCE_PCT) <= 0)
                                .count();
                        String refStr = refPrice.setScale(3, RoundingMode.HALF_UP).toPlainString();
                        String liveStr = best.livePrice().setScale(3, RoundingMode.HALF_UP).toPlainString();
                        String diffStr = formatSignedPct(best.signedDiffPct());

                        if (best.absDiffPct().compareTo(PRICE_LOCK_TOLERANCE_PCT) <= 0) {
                            priceVerifiedCount++;
                            if (otherCloseCount == 0) {
                                finalStatus = "READY";
                                finalMsg = "已按名称与现价交叉核验锁定（截图 " + refStr + " / 实时 " + liveStr + "，偏差 " + diffStr + "）";
                            } else {
                                finalStatus = "WARNING";
                                finalMsg = "已按现价优选最贴近标的（截图 " + refStr + " / 实时 " + liveStr + "），另有 "
                                        + otherCloseCount + " 只近价同名标的，可在下拉框核对切换";
                            }
                        } else if (best.absDiffPct().compareTo(PRICE_WARN_TOLERANCE_PCT) <= 0) {
                            priceVerifiedCount++;
                            finalStatus = "WARNING";
                            finalMsg = "已按现价匹配（截图 " + refStr + " / 实时 " + liveStr + "，偏差 " + diffStr + "），请核对代码无误后确认";
                        } else {
                            mismatchWarnCount++;
                            finalStatus = "WARNING";
                            finalMsg = "⚠️ 现价偏差过大（截图 " + refStr + " vs 实时 " + liveStr + "，偏差 " + diffStr
                                    + "），疑似同名代码错配，请从下拉框切换或手动填 6 位代码";
                        }
                    } else if (scored.size() > 1) {
                        mismatchWarnCount++;
                        finalStatus = "WARNING";
                        finalMsg = "存在 " + scored.size() + " 只同名/近名标的且缺少现价核验，请在下拉框确认正确的 6 位代码";
                    }
                } else if (refPrice != null && best.livePrice() != null && best.absDiffPct() != null
                        && best.absDiffPct().compareTo(EXPLICIT_CODE_WARN_TOLERANCE_PCT) > 0) {
                    mismatchWarnCount++;
                    finalStatus = "WARNING";
                    finalMsg = "⚠️ 实时价 " + best.livePrice().setScale(3, RoundingMode.HALF_UP)
                            + " 与导入现价 " + refPrice.setScale(3, RoundingMode.HALF_UP)
                            + " 偏差 " + formatSignedPct(best.signedDiffPct()) + "，请核对 6 位代码是否无误";
                }
            }

            enrichedRows.add(new ImportPreviewRow(
                    r.rowNo(),
                    finalCode,
                    finalInstrumentCode,
                    finalAssetType,
                    finalMarket,
                    finalName,
                    finalGroup,
                    r.shares(),
                    r.availableShares(),
                    r.avgCost(),
                    r.totalCost(),
                    r.brokerMarketValue(),
                    finalStatus,
                    finalMsg,
                    r.nameResolvedByDict(),
                    refPrice == null ? null : refPrice.setScale(4, RoundingMode.HALF_UP),
                    best.livePrice() == null ? null : best.livePrice().setScale(4, RoundingMode.HALF_UP),
                    best.signedDiffPct(),
                    candidateViews));
        }

        int ready = 0;
        int warn = 0;
        int err = 0;
        for (ImportPreviewRow r : enrichedRows) {
            if ("READY".equals(r.status())) ready++;
            else if ("WARNING".equals(r.status())) warn++;
            else err++;
        }

        List<String> notices = new ArrayList<>(raw.notices() == null ? List.of() : raw.notices());
        if (priceVerifiedCount > 0) {
            notices.add("已结合截图现价与腾讯实时行情完成 " + priceVerifiedCount + " 只标的的同名代码自动消歧核验。");
        }
        if (mismatchWarnCount > 0) {
            notices.add("有 " + mismatchWarnCount + " 只标的现价偏差较大或存在多个同名候选，请优先在预览表的代码下拉框核对后再确认导入。");
        }

        return new ImportPreviewResponse(
                raw.source(),
                raw.detectedFormat(),
                raw.detectedCashBalance(),
                ready,
                warn,
                err,
                raw.skippedZeroCount(),
                notices,
                enrichedRows);
    }

    private Map<String, BigDecimal> fetchCandidateLatestPrices(Map<String, String> codeToMarket) {
        Map<String, BigDecimal> prices = new LinkedHashMap<>();
        if (codeToMarket.isEmpty()) return prices;

        // 1. 优先批量查腾讯实时/最新收盘价（每批 50 个，通常 1 次请求完成）
        if (altQuoteSource != null) {
            List<String> symbols = new ArrayList<>(codeToMarket.size());
            for (Map.Entry<String, String> entry : codeToMarket.entrySet()) {
                String sym = toTencentSymbol(entry.getKey(), entry.getValue());
                if (sym != null) symbols.add(sym);
            }
            for (int start = 0; start < symbols.size(); start += QUOTE_BATCH_SIZE) {
                List<String> batch = symbols.subList(start, Math.min(start + QUOTE_BATCH_SIZE, symbols.size()));
                try {
                    Map<String, MarketDataClient.EtfQuote> fetched = altQuoteSource.fetchTencentQuotesBySymbols(batch);
                    if (fetched != null) {
                        for (Map.Entry<String, MarketDataClient.EtfQuote> q : fetched.entrySet()) {
                            if (q.getValue() != null && q.getValue().price() != null && q.getValue().price().signum() > 0) {
                                prices.put(q.getKey(), q.getValue().price());
                            }
                        }
                    }
                } catch (Exception e) {
                    log.debug("导入预览批量拉取候选实时价降级: {}", e.getMessage());
                }
            }
        }

        // 2. 对未命中的候选回退本地数仓近 14 天最新收盘价（零外呼）
        if (warehouseRepository != null && prices.size() < codeToMarket.size()) {
            List<String> missingKeys = new ArrayList<>();
            Map<String, String> keyToRaw = new HashMap<>();
            for (String code : codeToMarket.keySet()) {
                if (prices.containsKey(code)) continue;
                InstrumentCode ic = resolveTradeable(code);
                missingKeys.add(ic.key());
                keyToRaw.put(ic.key(), code);
            }
            if (!missingKeys.isEmpty()) {
                try {
                    LocalDate from = LocalDate.now(clock).minusDays(14);
                    Map<String, WarehouseRows.PriceBar> latestByRaw = new HashMap<>();
                    for (WarehouseRows.PriceBar bar : warehouseRepository.pricesFromBatch(missingKeys, "QFQ", from)) {
                        if (bar.closePrice() == null || bar.closePrice().signum() <= 0) continue;
                        String rawCode = keyToRaw.get(bar.instrumentCode());
                        if (rawCode == null) continue;
                        WarehouseRows.PriceBar prev = latestByRaw.get(rawCode);
                        if (prev == null || (bar.tradeDate() != null && (prev.tradeDate() == null || bar.tradeDate().isAfter(prev.tradeDate())))) {
                            latestByRaw.put(rawCode, bar);
                        }
                    }
                    for (Map.Entry<String, WarehouseRows.PriceBar> e : latestByRaw.entrySet()) {
                        prices.putIfAbsent(e.getKey(), e.getValue().closePrice());
                    }
                } catch (Exception ignored) {
                    // optional fallback
                }
            }
        }
        return prices;
    }

    private static String formatSignedPct(BigDecimal pct) {
        if (pct == null) return "--";
        String prefix = pct.signum() > 0 ? "+" : "";
        return prefix + pct.setScale(2, RoundingMode.HALF_UP) + "%";
    }

    private static String normalizeLookupName(String raw) {
        if (raw == null) return "";
        return raw.replaceAll("[\\s\\u3000()（）·\\-_/]", "")
                .toUpperCase(Locale.ROOT);
    }

    // ------------------------------------------------------------------
    // 内部工具
    // ------------------------------------------------------------------

    private PortfolioRepository.AccountRow loadOrDefaultAccount(Long userId) {
        return portfolioRepository.findAccount(userId).orElseGet(() -> new PortfolioRepository.AccountRow(
                null,
                userId,
                "中国银河证券（同花顺）",
                BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP),
                null,
                new BigDecimal("25.00"),
                new BigDecimal("40.00"),
                new BigDecimal("1.50"),
                new BigDecimal("-12.00"),
                new BigDecimal("25.00"),
                false,
                null,
                "MANUAL",
                null,
                null));
    }

    private AccountSettingsView toAccountView(PortfolioRepository.AccountRow r) {
        return new AccountSettingsView(
                r.brokerName(),
                r.cashBalance(),
                parseAllocationMap(r.targetAllocationsJson()),
                r.maxSingleWeightPct(),
                r.maxGroupWeightPct(),
                r.premiumWarnPct(),
                r.stopLossWarnPct(),
                r.takeProfitWarnPct(),
                r.pushEnabled(),
                parseLongList(r.pushChannelIdsJson()),
                r.syncSource(),
                r.lastSyncAt() == null ? null : r.lastSyncAt().format(TIME_FMT),
                r.lastHealthPushDate() == null ? null : r.lastHealthPushDate().toString(),
                r.quietHoursEnabled(),
                r.quietStartHour(),
                r.quietEndHour());
    }

    private InstrumentCode resolveTradeable(String rawCode) {
        InstrumentCode resolved = instrumentResolver.resolve(rawCode);
        if (resolved.isIndex()) {
            return InstrumentCode.stock(rawCode, InstrumentCode.guessMarket(rawCode));
        }
        return resolved;
    }

    private List<PushChannel> resolveTargetChannels(Long userId, List<Long> boundIds) {
        List<PushChannel> enabled = pushChannelService.listEnabledByUser(userId);
        if (enabled == null || enabled.isEmpty()) return List.of();
        if (boundIds == null || boundIds.isEmpty()) return enabled;
        Set<Long> set = new LinkedHashSet<>(boundIds);
        List<PushChannel> filtered = enabled.stream().filter(c -> set.contains(c.getId())).toList();
        return filtered.isEmpty() ? enabled : filtered;
    }

    private static Report buildVirtualReport(LocalDate today, LocalDateTime now,
                                             String title, String summary, String markdown) {
        Report r = new Report();
        r.setId(0L);
        r.setEdition("portfolio_health");
        r.setReportDate(today);
        r.setDisplayTime(now.toLocalTime().withSecond(0).withNano(0));
        r.setTitle(title);
        r.setSummary(summary);
        r.setContent(markdown);
        r.setCreatedAt(now);
        return r;
    }

    private static String toTencentSymbol(String rawCode, String market) {
        if (rawCode == null || !rawCode.matches("^\\d{6}$")) return null;
        String m = (market == null || market.isBlank()) ? InstrumentCode.guessMarket(rawCode) : market;
        if (m == null) return null;
        return m.toLowerCase(Locale.ROOT) + rawCode;
    }

    private static boolean isTradingHours(LocalDateTime now) {
        DayOfWeek dow = now.getDayOfWeek();
        if (dow == DayOfWeek.SATURDAY || dow == DayOfWeek.SUNDAY) return false;
        LocalTime t = now.toLocalTime();
        return !t.isBefore(LocalTime.of(9, 15)) && !t.isAfter(LocalTime.of(15, 10));
    }

    private static BigDecimal avgClose(List<PricePositionCalculator.Bar> bars, int n) {
        if (bars.size() < n) return null;
        BigDecimal sum = BigDecimal.ZERO;
        for (int i = bars.size() - n; i < bars.size(); i++) {
            sum = sum.add(bars.get(i).close());
        }
        return sum.divide(BigDecimal.valueOf(n), 4, RoundingMode.HALF_UP);
    }

    private static String normalizeAssetGroup(String requested, String assetType, String rawCode, String name) {
        if (requested != null && !requested.isBlank()) {
            String trimmed = requested.trim();
            for (PortfolioDTO.AssetGroupMeta meta : PortfolioDTO.ASSET_GROUPS) {
                if (meta.key().equals(trimmed)) return trimmed;
            }
        }
        return TonghuashunHoldingsParser.inferAssetGroup(assetType, rawCode, name);
    }

    private static String normalizeSyncSource(String source) {
        if (source == null || source.isBlank()) return "THS_CSV";
        String up = source.trim().toUpperCase(Locale.ROOT);
        return switch (up) {
            case "THS_CSV", "THS_TEXT", "SCREENSHOT_OCR", "MANUAL", "LOCAL_MIGRATE", "MINIQMT" -> up;
            default -> "THS_CSV";
        };
    }

    private static String trimNote(String note) {
        if (note == null || note.isBlank()) return null;
        String s = note.trim();
        return s.length() > 240 ? s.substring(0, 240) : s;
    }

    private static BigDecimal clampPct(BigDecimal input, BigDecimal fallback, double min, double max) {
        BigDecimal v = input == null ? fallback : input;
        if (v == null) return BigDecimal.valueOf(min);
        if (v.doubleValue() < min) return BigDecimal.valueOf(min).setScale(2, RoundingMode.HALF_UP);
        if (v.doubleValue() > max) return BigDecimal.valueOf(max).setScale(2, RoundingMode.HALF_UP);
        return v.setScale(2, RoundingMode.HALF_UP);
    }

    private static Map<String, BigDecimal> parseAllocationMap(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            Map<String, BigDecimal> map = MAPPER.readValue(json, new TypeReference<>() {});
            return map == null ? Map.of() : map;
        } catch (Exception ignored) {
            return Map.of();
        }
    }

    private static List<Long> parseLongList(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            List<Long> list = MAPPER.readValue(json, new TypeReference<>() {});
            return list == null ? List.of() : list;
        } catch (Exception ignored) {
            return List.of();
        }
    }

    private static String writeJson(Object obj) {
        try {
            return MAPPER.writeValueAsString(obj);
        } catch (Exception e) {
            throw new IllegalArgumentException("序列化配置失败");
        }
    }
}

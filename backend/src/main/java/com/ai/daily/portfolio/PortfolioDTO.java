package com.ai.daily.portfolio;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * 「我的持仓监控中心（/portfolio）」前后端数据契约（ADR-024）。
 *
 * <p>严格遵守投研合规口径：所有诊断文案仅基于持仓仓位、本地估值分位、实时 IOPV 溢价与消息面事实做客观体检，
 * 不含任何确定性收益承诺或代客交易指令。
 */
public final class PortfolioDTO {

    public static final String DISCLAIMER =
            "免责声明：本页基于您主动导入的持仓记录与公开行情/本地数仓数据生成客观仓位体检与风险提示，"
                    + "仅作投资复盘与纪律辅助，不构成任何证券投资建议，也不涉及自动下单。市场有风险，决策须谨慎。";

    private PortfolioDTO() {}

    public record AssetGroupMeta(String key, String label) {}

    public static final List<AssetGroupMeta> ASSET_GROUPS = List.of(
            new AssetGroupMeta("csi300", "宽基指数"),
            new AssetGroupMeta("dividend", "红利价值"),
            new AssetGroupMeta("technology", "科技/半导体"),
            new AssetGroupMeta("chinext", "创业/科创宽基"),
            new AssetGroupMeta("overseas", "海外/港股"),
            new AssetGroupMeta("consumer", "消费/医药/农业"),
            new AssetGroupMeta("manufacturing", "制造/军工/新能源"),
            new AssetGroupMeta("cycle", "周期/地产/金融"),
            new AssetGroupMeta("gold", "黄金/商品"),
            new AssetGroupMeta("bond", "债券/固收"),
            new AssetGroupMeta("stock_core", "A股个股")
    );

    public static String labelOfGroup(String key) {
        if (key == null) return "A股个股";
        for (AssetGroupMeta meta : ASSET_GROUPS) {
            if (meta.key().equals(key)) return meta.label();
        }
        return "cash".equals(key) ? "可用现金" : "A股个股";
    }

    public record AccountSettingsView(
            String brokerName,
            BigDecimal cashBalance,
            Map<String, BigDecimal> targetAllocations,
            BigDecimal maxSingleWeightPct,
            BigDecimal maxGroupWeightPct,
            BigDecimal premiumWarnPct,
            BigDecimal stopLossWarnPct,
            BigDecimal takeProfitWarnPct,
            boolean pushEnabled,
            List<Long> pushChannelIds,
            String syncSource,
            String lastSyncAt,
            String lastHealthPushDate,
            boolean quietHoursEnabled,
            int quietStartHour,
            int quietEndHour
    ) {
        public AccountSettingsView(
                String brokerName, BigDecimal cashBalance, Map<String, BigDecimal> targetAllocations,
                BigDecimal maxSingleWeightPct, BigDecimal maxGroupWeightPct, BigDecimal premiumWarnPct,
                BigDecimal stopLossWarnPct, BigDecimal takeProfitWarnPct, boolean pushEnabled,
                List<Long> pushChannelIds, String syncSource, String lastSyncAt, String lastHealthPushDate) {
            this(brokerName, cashBalance, targetAllocations, maxSingleWeightPct, maxGroupWeightPct,
                    premiumWarnPct, stopLossWarnPct, takeProfitWarnPct, pushEnabled, pushChannelIds,
                    syncSource, lastSyncAt, lastHealthPushDate, true, 22, 7);
        }
    }

    public record UpdateSettingsRequest(
            String brokerName,
            BigDecimal cashBalance,
            Map<String, BigDecimal> targetAllocations,
            BigDecimal maxSingleWeightPct,
            BigDecimal maxGroupWeightPct,
            BigDecimal premiumWarnPct,
            BigDecimal stopLossWarnPct,
            BigDecimal takeProfitWarnPct,
            Boolean pushEnabled,
            List<Long> pushChannelIds,
            Boolean quietHoursEnabled,
            Integer quietStartHour,
            Integer quietEndHour
    ) {
        public UpdateSettingsRequest(
                String brokerName, BigDecimal cashBalance, Map<String, BigDecimal> targetAllocations,
                BigDecimal maxSingleWeightPct, BigDecimal maxGroupWeightPct, BigDecimal premiumWarnPct,
                BigDecimal stopLossWarnPct, BigDecimal takeProfitWarnPct, Boolean pushEnabled,
                List<Long> pushChannelIds) {
            this(brokerName, cashBalance, targetAllocations, maxSingleWeightPct, maxGroupWeightPct,
                    premiumWarnPct, stopLossWarnPct, takeProfitWarnPct, pushEnabled, pushChannelIds,
                    null, null, null);
        }
    }

    public record HoldingDiagnosisView(
            String positionKey,       // LOW / NEUTRAL / HIGH / UNKNOWN
            String positionLabel,
            String trendKey,          // UP / SIDEWAYS / DOWN / UNKNOWN
            String trendLabel,
            BigDecimal peTtm,
            BigDecimal pePercentile,
            BigDecimal pricePercentile,
            String industry,
            String pulseQuadrantCode,
            String pulseQuadrantLabel,
            List<String> riskTags,
            String observationHint
    ) {}

    public record HoldingView(
            Long id,
            String instrumentCode,
            String rawCode,
            String assetType,
            String market,
            String name,
            String assetGroup,
            String assetGroupLabel,
            long shares,
            Long availableShares,
            BigDecimal avgCost,
            BigDecimal totalCost,
            BigDecimal livePrice,
            BigDecimal prevClose,
            BigDecimal pctChange,
            BigDecimal iopv,
            BigDecimal premiumRatePct,
            BigDecimal marketValue,
            BigDecimal pnl,
            BigDecimal pnlPct,
            BigDecimal todayPnl,
            BigDecimal weightPct,
            String source,
            String note,
            String syncedAt,
            HoldingDiagnosisView diagnosis
    ) {}

    public record UpsertHoldingRequest(
            String code,
            String name,
            String assetGroup,
            Long shares,
            Long availableShares,
            BigDecimal avgCost,
            BigDecimal totalCost,
            String note,
            Boolean skipTradeLog
    ) {
        public UpsertHoldingRequest(
                String code,
                String name,
                String assetGroup,
                Long shares,
                Long availableShares,
                BigDecimal avgCost,
                BigDecimal totalCost,
                String note) {
            this(code, name, assetGroup, shares, availableShares, avgCost, totalCost, note, Boolean.FALSE);
        }
    }

    public record ImportCodeCandidate(
            String rawCode,
            String name,
            String assetType,
            String market,
            BigDecimal livePrice,
            BigDecimal priceDiffPct
    ) {}

    public record ImportPreviewRow(
            int rowNo,
            String rawCode,
            String instrumentCode,
            String assetType,
            String market,
            String name,
            String assetGroup,
            Long shares,
            Long availableShares,
            BigDecimal avgCost,
            BigDecimal totalCost,
            BigDecimal brokerMarketValue,
            String status,           // READY / WARNING / ERROR
            String message,
            boolean nameResolvedByDict,
            BigDecimal screenshotPrice,
            BigDecimal matchedLivePrice,
            BigDecimal priceDiffPct,
            List<ImportCodeCandidate> candidates
    ) {
        public ImportPreviewRow(
                int rowNo,
                String rawCode,
                String instrumentCode,
                String assetType,
                String market,
                String name,
                String assetGroup,
                Long shares,
                Long availableShares,
                BigDecimal avgCost,
                BigDecimal totalCost,
                BigDecimal brokerMarketValue,
                String status,
                String message,
                boolean nameResolvedByDict) {
            this(rowNo, rawCode, instrumentCode, assetType, market, name, assetGroup, shares,
                    availableShares, avgCost, totalCost, brokerMarketValue, status, message,
                    nameResolvedByDict, null, null, null, List.of());
        }
    }

    public record ImportPreviewResponse(
            String source,
            String detectedFormat,
            BigDecimal detectedCashBalance,
            int readyCount,
            int warningCount,
            int errorCount,
            int skippedZeroCount,
            List<String> notices,
            List<ImportPreviewRow> rows
    ) {}

    public record ImportTextRequest(
            String text,
            String source
    ) {}

    public record ImportConfirmRow(
            String rawCode,
            String name,
            String assetGroup,
            Long shares,
            Long availableShares,
            BigDecimal avgCost,
            BigDecimal totalCost,
            BigDecimal brokerMarketValue,
            String note
    ) {}

    public record ImportConfirmRequest(
            String source,
            String syncMode,          // REPLACE / MERGE
            Boolean updateCashBalance,
            BigDecimal cashBalance,
            List<ImportConfirmRow> rows,
            Boolean skipTradeLog
    ) {
        public ImportConfirmRequest(
                String source,
                String syncMode,
                Boolean updateCashBalance,
                BigDecimal cashBalance,
                List<ImportConfirmRow> rows) {
            this(source, syncMode, updateCashBalance, cashBalance, rows, Boolean.FALSE);
        }
    }

    public record ImportConfirmResponse(
            Long syncLogId,
            int importedCount,
            int totalHoldings,
            BigDecimal totalCost,
            String summary
    ) {}

    public record PortfolioAlertView(
            String id,
            String severity,          // HIGH / WARN / INFO
            String category,          // CONCENTRATION / PREMIUM / VALUATION / DRAWDOWN / PROFIT / PULSE / CASH
            String rawCode,
            String name,
            String title,
            String detail,
            String suggestion
    ) {}

    public record AllocationSliceView(
            String groupKey,
            String groupLabel,
            BigDecimal marketValue,
            BigDecimal actualPct,
            BigDecimal targetPct,
            BigDecimal diffPct,
            BigDecimal suggestedDeltaAmount
    ) {}

    public record PortfolioHealthView(
            int score,
            String gradeLabel,
            int diversificationScore,
            int positionDisciplineScore,
            int valuationMarginScore,
            int riskControlScore,
            List<String> checklist
    ) {}

    public record SyncLogView(
            Long id,
            String syncSource,
            String syncMode,
            int holdingsCount,
            BigDecimal totalCost,
            BigDecimal totalMarketValue,
            String summary,
            String createdAt
    ) {}

    public record ScreenshotOcrCapabilityView(
            boolean visionApiConfigured,
            boolean localOcrAvailable,
            String activeMode,        // VISION_API / LOCAL_OCR / TEXT_PASTE_ONLY
            String tip
    ) {}

    public record PortfolioOverviewView(
            boolean demoMode,
            boolean readOnly,
            AccountSettingsView account,
            BigDecimal totalAssets,
            BigDecimal totalMarketValue,
            BigDecimal totalCost,
            BigDecimal cashBalance,
            BigDecimal positionRatioPct,
            BigDecimal totalPnl,
            BigDecimal totalPnlPct,
            BigDecimal todayPnl,
            BigDecimal todayPnlPct,
            int pricedCount,
            int totalCount,
            String quoteSource,
            String quoteAsOf,
            PortfolioHealthView health,
            List<PortfolioAlertView> alerts,
            List<AllocationSliceView> allocations,
            List<HoldingView> holdings,
            List<SyncLogView> syncLogs,
            List<AssetGroupMeta> assetGroups,
            ScreenshotOcrCapabilityView ocrCapability,
            String disclaimer
    ) {}

    public record PushReportResponse(
            int sentChannels,
            int failedChannels,
            String title,
            String summary,
            String markdownPreview
    ) {}

    public record ReclassifyResponse(
            int updatedCount,
            List<String> details,
            PortfolioOverviewView overview
    ) {}

    public record BackfillHistoryResponse(
            int totalChecked,
            int backfilledCount,
            int alreadyReadyCount,
            int skippedOrFailedCount,
            List<String> details,
            PortfolioOverviewView overview
    ) {}

    public record CorrelationPairView(
            String codeA,
            String nameA,
            String codeB,
            String nameB,
            BigDecimal correlation,
            int overlapDays,
            String riskLevel      // HIGH (>=0.75) / MEDIUM (0.55~0.75) / LOW
    ) {}

    public record StyleExposureView(
            BigDecimal growthPct,
            BigDecimal defensePct,
            BigDecimal balancedPct,
            String styleLabel
    ) {}

    public record PortfolioAiDiagnosisResponse(
            boolean aiGenerated,
            String generatedAt,
            StyleExposureView styleExposure,
            List<CorrelationPairView> highCorrelationPairs,
            List<String> matrixCodes,
            List<String> matrixNames,
            List<List<BigDecimal>> correlationMatrix,
            String markdownReport,
            String fallbackNote,
            String disclaimer
    ) {}
}

package com.ai.daily.backtest;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * 「策略回测实验室（/strategy-lab）」前后端传输契约。
 */
public final class StrategyBacktestDTO {

    private StrategyBacktestDTO() {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record FeeConfig(
            Double commissionRate,
            Double slippageRate,
            Double minCommission,
            Boolean tPlusOne,
            Integer lotSize
    ) {
        public static FeeConfig defaults() {
            return new FeeConfig(0.0001, 0.0005, 0.0, true, 100);
        }

        public FeeConfig normalized() {
            double comm = commissionRate == null ? 0.0001 : Math.max(0.0, Math.min(0.02, commissionRate));
            double slip = slippageRate == null ? 0.0005 : Math.max(0.0, Math.min(0.05, slippageRate));
            double minComm = minCommission == null ? 0.0 : Math.max(0.0, Math.min(100.0, minCommission));
            boolean t1 = tPlusOne == null || tPlusOne;
            int lot = lotSize == null ? 100 : Math.max(1, Math.min(10_000, lotSize));
            return new FeeConfig(comm, slip, minComm, t1, lot);
        }
    }

    public record TemplateItem(
            String key,
            String name,
            String category,
            String description,
            List<String> symbols,
            String benchmark,
            Map<String, Object> params,
            String code
    ) {}

    public record EtfOption(
            String code,
            String name,
            String category,
            String indexCode,
            String indexName,
            boolean hasValuation
    ) {}

    public record BootstrapView(
            List<TemplateItem> templates,
            String aiPromptSpec,
            List<EtfOption> recommendedEtfs,
            boolean canExecute,
            boolean demoReadOnly,
            boolean aiAvailable,
            FeeConfig defaultFeeConfig,
            RunDetail demoSampleRun
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ValidateRequest(String code) {}

    public record ValidateResult(
            boolean valid,
            Map<String, Object> meta,
            boolean hasInit,
            int onBarArity,
            List<String> warnings,
            String error,
            Integer line
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record SaveStrategyRequest(
            Long id,
            String name,
            String description,
            String code,
            List<String> symbols,
            String benchmark,
            Map<String, Object> params,
            FeeConfig feeConfig,
            Boolean paperTradingEnabled
    ) {}

    public record StrategySummary(
            Long id,
            String name,
            String description,
            List<String> symbols,
            String benchmark,
            Map<String, Object> params,
            FeeConfig feeConfig,
            String status,
            boolean paperTradingEnabled,
            Long latestRunId,
            Map<String, Object> latestMetrics,
            String lastSignalDate,
            Map<String, Object> paperState,
            String updatedAt
    ) {}

    public record StrategyDetail(
            Long id,
            String name,
            String description,
            String code,
            String codeSha256,
            List<String> symbols,
            String benchmark,
            Map<String, Object> params,
            FeeConfig feeConfig,
            String status,
            boolean paperTradingEnabled,
            Long latestRunId,
            Map<String, Object> latestMetrics,
            String lastSignalDate,
            Map<String, Object> paperState,
            String createdAt,
            String updatedAt
    ) {}

    public record PortfolioEtfItem(
            String code,
            String name,
            String assetGroup,
            long shares,
            double weightPct
    ) {}

    public record PaperPositionItem(
            String code,
            String name,
            double weightPct,
            long shares,
            double marketValue,
            double unrealizedPnlPct
    ) {}

    public record PaperSignalAction(
            String code,
            String name,
            String action,
            String targetInfo,
            String reason,
            String signalDate
    ) {}

    public record PaperTradingStateView(
            Long strategyId,
            String strategyName,
            boolean enabled,
            String lastSignalDate,
            String runAt,
            double nav,
            double periodReturnPct,
            double maxDrawdownPct,
            boolean hasActionSignal,
            String signalHeadline,
            List<PaperPositionItem> targetPositions,
            List<PaperSignalAction> recentSignals,
            boolean pushed,
            int pushedChannels,
            String errorMessage
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RunBacktestRequest(
            Long strategyId,
            String strategyName,
            String code,
            List<String> symbols,
            String benchmark,
            String startDate,
            String endDate,
            BigDecimal initialCapital,
            String executionMode,
            Map<String, Object> params,
            FeeConfig feeConfig
    ) {}

    public record RunSummary(
            Long id,
            Long strategyId,
            String strategyName,
            String codeSha256,
            List<String> symbols,
            String benchmark,
            String startDate,
            String endDate,
            BigDecimal initialCapital,
            String executionMode,
            String status,
            Map<String, Object> metrics,
            String errorMessage,
            int durationMs,
            String createdAt
    ) {}

    public record RunDetail(
            Long id,
            Long strategyId,
            String strategyName,
            String codeSnapshot,
            String codeSha256,
            List<String> symbols,
            String benchmark,
            Map<String, Object> paramsSnapshot,
            FeeConfig feeConfig,
            String startDate,
            String endDate,
            BigDecimal initialCapital,
            String executionMode,
            String status,
            Map<String, Object> metrics,
            Map<String, Object> report,
            List<String> dataNotes,
            String errorMessage,
            int durationMs,
            String createdAt
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record AiGenerateRequest(
            String prompt,
            String currentCode,
            List<String> symbols
    ) {}

    public record AiGenerateResponse(
            String code,
            String explanation,
            Map<String, Object> meta,
            boolean valid,
            String validationWarning
    ) {}
}

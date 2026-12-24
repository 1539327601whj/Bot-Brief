package com.ai.daily.portfolio;

import com.ai.daily.portfolio.PortfolioDTO.AccountSettingsView;
import com.ai.daily.portfolio.PortfolioDTO.AllocationSliceView;
import com.ai.daily.portfolio.PortfolioDTO.HoldingDiagnosisView;
import com.ai.daily.portfolio.PortfolioDTO.HoldingView;
import com.ai.daily.portfolio.PortfolioDTO.PortfolioAlertView;
import com.ai.daily.portfolio.PortfolioDTO.PortfolioHealthView;
import com.ai.daily.portfolio.PortfolioDTO.PortfolioOverviewView;
import com.ai.daily.portfolio.PortfolioDTO.ScreenshotOcrCapabilityView;
import com.ai.daily.portfolio.PortfolioDTO.SyncLogView;
import com.ai.daily.screener.MarketDataClient;
import com.ai.daily.screener.MarketPulseDTO;
import com.ai.daily.warehouse.InstrumentCode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 个人持仓监控与体检纯函数规则引擎（零 I/O、100% 确定性可单测）。
 *
 * <p>严格遵守投研合规措辞：全篇仅做仓位集中度、溢价风险、估值/价格分位、浮盈浮亏复核与目标偏离度核算，
 * 绝不使用确定性涨跌承诺或直接买卖下单指令。
 */
public final class PortfolioRules {

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final BigDecimal HIGH_PREMIUM_DANGER = new BigDecimal("3.0");
    private static final BigDecimal DEFAULT_TRANCHE_YUAN = new BigDecimal("2000");
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private static boolean isBroadIndexGroup(String assetGroup) {
        return "csi300".equals(assetGroup) || "chinext".equals(assetGroup) || "dividend".equals(assetGroup);
    }

    private static boolean isNarrowThemeGroup(String assetGroup) {
        return "technology".equals(assetGroup)
                || "manufacturing".equals(assetGroup)
                || "cycle".equals(assetGroup)
                || "consumer".equals(assetGroup)
                || "stock_core".equals(assetGroup);
    }

    private PortfolioRules() {}

    /** 单只标的本地零外呼基础上下文（行情 + 估值/价格分位 + 消息面象限）。 */
    public record HoldingLocalContext(
            MarketDataClient.EtfQuote quote,
            BigDecimal peTtm,
            BigDecimal pePercentile,
            BigDecimal pricePercentile,
            BigDecimal ma20,
            BigDecimal ma60,
            String industry,
            String pulseQuadrantCode,
            String pulseQuadrantLabel
    ) {}

    public static PortfolioOverviewView evaluate(
            boolean demoMode,
            boolean readOnly,
            AccountSettingsView account,
            List<PortfolioRepository.HoldingRow> rawHoldings,
            Map<String, HoldingLocalContext> contexts,
            List<SyncLogView> syncLogs,
            String quoteSource,
            String quoteAsOf,
            ScreenshotOcrCapabilityView ocrCapability) {

        BigDecimal cash = account.cashBalance() == null ? BigDecimal.ZERO : account.cashBalance().max(BigDecimal.ZERO);
        BigDecimal totalCost = BigDecimal.ZERO;
        BigDecimal totalMarketValue = BigDecimal.ZERO;
        BigDecimal totalTodayPnl = BigDecimal.ZERO;
        BigDecimal totalPrevValue = BigDecimal.ZERO;
        int pricedCount = 0;

        // 第 1 遍：计算单只市值与总资产基数
        record Provisional(
                PortfolioRepository.HoldingRow row,
                HoldingLocalContext ctx,
                BigDecimal livePrice,
                BigDecimal prevClose,
                BigDecimal pctChange,
                BigDecimal iopv,
                BigDecimal premiumPct,
                BigDecimal marketValue,
                BigDecimal pnl,
                BigDecimal pnlPct,
                BigDecimal todayPnl
        ) {}

        List<Provisional> items = new ArrayList<>(rawHoldings.size());
        for (PortfolioRepository.HoldingRow h : rawHoldings) {
            HoldingLocalContext ctx = contexts == null ? null : contexts.get(h.rawCode());
            MarketDataClient.EtfQuote q = ctx == null ? null : ctx.quote();
            BigDecimal livePrice = q != null && q.price() != null && q.price().signum() > 0 ? q.price() : null;
            BigDecimal pctChange = q != null ? q.pctChange() : null;
            BigDecimal prevClose = derivePrevClose(livePrice, pctChange);
            BigDecimal iopv = q != null ? q.iopv() : null;
            BigDecimal premiumPct = q != null ? q.premiumRatePct() : null;

            BigDecimal cost = h.totalCost() != null ? h.totalCost()
                    : h.avgCost().multiply(BigDecimal.valueOf(h.shares())).setScale(2, RoundingMode.HALF_UP);
            totalCost = totalCost.add(cost);

            BigDecimal mv;
            BigDecimal pnl = null;
            BigDecimal pnlPct = null;
            BigDecimal todayPnl = null;
            if (livePrice != null) {
                pricedCount++;
                mv = livePrice.multiply(BigDecimal.valueOf(h.shares())).setScale(2, RoundingMode.HALF_UP);
                pnl = mv.subtract(cost).setScale(2, RoundingMode.HALF_UP);
                if (cost.signum() > 0) {
                    pnlPct = pnl.multiply(HUNDRED).divide(cost, 2, RoundingMode.HALF_UP);
                }
                if (prevClose != null && prevClose.signum() > 0) {
                    BigDecimal prevVal = prevClose.multiply(BigDecimal.valueOf(h.shares()));
                    todayPnl = mv.subtract(prevVal).setScale(2, RoundingMode.HALF_UP);
                    totalTodayPnl = totalTodayPnl.add(todayPnl);
                    totalPrevValue = totalPrevValue.add(prevVal);
                }
            } else if (h.brokerMarketValue() != null && h.brokerMarketValue().signum() > 0) {
                mv = h.brokerMarketValue().setScale(2, RoundingMode.HALF_UP);
                pnl = mv.subtract(cost).setScale(2, RoundingMode.HALF_UP);
                if (cost.signum() > 0) {
                    pnlPct = pnl.multiply(HUNDRED).divide(cost, 2, RoundingMode.HALF_UP);
                }
            } else {
                mv = cost;
            }
            totalMarketValue = totalMarketValue.add(mv);
            items.add(new Provisional(h, ctx, livePrice, prevClose, pctChange, iopv, premiumPct, mv, pnl, pnlPct, todayPnl));
        }

        BigDecimal totalAssets = totalMarketValue.add(cash).setScale(2, RoundingMode.HALF_UP);
        BigDecimal positionRatioPct = totalAssets.signum() > 0
                ? totalMarketValue.multiply(HUNDRED).divide(totalAssets, 2, RoundingMode.HALF_UP)
                : BigDecimal.ZERO;
        BigDecimal totalPnl = totalMarketValue.subtract(totalCost).setScale(2, RoundingMode.HALF_UP);
        BigDecimal totalPnlPct = totalCost.signum() > 0
                ? totalPnl.multiply(HUNDRED).divide(totalCost, 2, RoundingMode.HALF_UP)
                : null;
        BigDecimal todayPnlOut = totalPrevValue.signum() > 0 ? totalTodayPnl.setScale(2, RoundingMode.HALF_UP) : null;
        BigDecimal todayPnlPct = totalPrevValue.signum() > 0
                ? totalTodayPnl.multiply(HUNDRED).divide(totalPrevValue, 2, RoundingMode.HALF_UP)
                : null;

        // 第 2 遍：单标的占比、诊断标签、预警与分组统计
        BigDecimal maxSingle = nonNullOr(account.maxSingleWeightPct(), new BigDecimal("25.00"));
        BigDecimal maxGroup = nonNullOr(account.maxGroupWeightPct(), new BigDecimal("40.00"));
        BigDecimal premiumWarn = nonNullOr(account.premiumWarnPct(), new BigDecimal("1.50"));
        BigDecimal stopLossWarn = nonNullOr(account.stopLossWarnPct(), new BigDecimal("-12.00"));
        BigDecimal takeProfitWarn = nonNullOr(account.takeProfitWarnPct(), new BigDecimal("25.00"));

        List<HoldingView> holdingViews = new ArrayList<>(items.size());
        List<PortfolioAlertView> alerts = new ArrayList<>();
        Map<String, BigDecimal> groupMarketValues = new LinkedHashMap<>();

        int highPosCount = 0;
        int lowPosCount = 0;
        int knownPosCount = 0;
        int premiumAlertCount = 0;
        int drawdownAlertCount = 0;
        int singleOverweightCount = 0;

        for (Provisional item : items) {
            PortfolioRepository.HoldingRow h = item.row();
            BigDecimal weightPct = totalAssets.signum() > 0
                    ? item.marketValue().multiply(HUNDRED).divide(totalAssets, 2, RoundingMode.HALF_UP)
                    : BigDecimal.ZERO;

            groupMarketValues.merge(h.assetGroup(), item.marketValue(), BigDecimal::add);

            BigDecimal holdingCost = h.totalCost() != null ? h.totalCost()
                    : h.avgCost().multiply(BigDecimal.valueOf(h.shares())).setScale(2, RoundingMode.HALF_UP);
            BigDecimal brokerUnitPrice = null;
            BigDecimal brokerPnlPct = null;
            BigDecimal priceGapPct = null;
            boolean suspectedCodeMismatch = false;
            if (h.brokerMarketValue() != null && h.brokerMarketValue().signum() > 0 && h.shares() > 0) {
                brokerUnitPrice = h.brokerMarketValue().divide(BigDecimal.valueOf(h.shares()), 4, RoundingMode.HALF_UP);
                if (holdingCost.signum() > 0) {
                    brokerPnlPct = h.brokerMarketValue().subtract(holdingCost)
                            .multiply(HUNDRED).divide(holdingCost, 2, RoundingMode.HALF_UP);
                }
                if (item.livePrice() != null && brokerUnitPrice.signum() > 0) {
                    priceGapPct = item.livePrice().subtract(brokerUnitPrice).abs()
                            .multiply(HUNDRED).divide(brokerUnitPrice, 2, RoundingMode.HALF_UP);
                    boolean fromNameMatchSource = "SCREENSHOT_OCR".equalsIgnoreCase(h.source())
                            || "THS_TEXT".equalsIgnoreCase(h.source());
                    // 实时价与导入时券商隐含单价偏差 >= 22%，且超出正常短期行情波动（或导入时券商口径并未触发大幅浮亏）时，
                    // 高度疑似手机截图按名称反查到了同名不同代码 ETF，必须直接标出代码错配而非误报假暴跌。
                    if (priceGapPct.compareTo(new BigDecimal("22.00")) >= 0
                            && (fromNameMatchSource
                                    || (item.pnlPct() != null && item.pnlPct().compareTo(stopLossWarn) <= 0
                                            && brokerPnlPct != null && brokerPnlPct.compareTo(stopLossWarn) > 0))) {
                        suspectedCodeMismatch = true;
                    }
                }
            }

            HoldingDiagnosisView diag = buildDiagnosis(
                    h, item.ctx(), item.livePrice(), item.premiumPct(), item.pnlPct(),
                    weightPct, maxSingle, premiumWarn, stopLossWarn, takeProfitWarn, suspectedCodeMismatch);

            if ("HIGH".equals(diag.positionKey())) {
                highPosCount++;
                knownPosCount++;
            } else if ("LOW".equals(diag.positionKey())) {
                lowPosCount++;
                knownPosCount++;
            } else if ("NEUTRAL".equals(diag.positionKey())) {
                knownPosCount++;
            }

            // 单标的超配预警
            if (weightPct.compareTo(maxSingle) > 0 && items.size() >= 2) {
                singleOverweightCount++;
                alerts.add(new PortfolioAlertView(
                        "OVERWEIGHT:" + h.rawCode(),
                        weightPct.compareTo(maxSingle.add(BigDecimal.TEN)) > 0 ? "HIGH" : "WARN",
                        "CONCENTRATION",
                        h.rawCode(),
                        h.name(),
                        h.name() + " 单标的仓位偏高（" + weightPct + "%）",
                        "当前占总资产 " + weightPct + "%，高于您设定的单标的上限 " + maxSingle + "%。",
                        "若该标的并非核心宽基压舱石，可评估单标的风险暴露是否超出承受范围。"));
            }

            // ETF 实时 IOPV 溢价风控
            if (InstrumentCode.ETF.equals(h.assetType()) && item.premiumPct() != null) {
                if (item.premiumPct().compareTo(HIGH_PREMIUM_DANGER) >= 0) {
                    premiumAlertCount++;
                    alerts.add(new PortfolioAlertView(
                            "PREMIUM_HIGH:" + h.rawCode(),
                            "HIGH",
                            "PREMIUM",
                            h.rawCode(),
                            h.name(),
                            h.name() + " 场内高溢价风险（+" + item.premiumPct() + "%）",
                            "相对实时参考净值（IOPV）溢价达 +" + item.premiumPct() + "%，超过 3.0% 高危线。",
                            "高溢价往往伴随套利回落风险，请谨防在溢价高位继续追高，可复核是否需锁定溢价或观察场外联接。"));
                } else if (item.premiumPct().compareTo(premiumWarn) >= 0) {
                    premiumAlertCount++;
                    alerts.add(new PortfolioAlertView(
                            "PREMIUM_WARN:" + h.rawCode(),
                            "WARN",
                            "PREMIUM",
                            h.rawCode(),
                            h.name(),
                            h.name() + " 场内溢价偏高（+" + item.premiumPct() + "%）",
                            "相对实时 IOPV 溢价 +" + item.premiumPct() + "%，高于预警线 " + premiumWarn + "%。",
                            "近期暂不宜在场内高溢价区追加仓位，可持续跟踪溢价收敛情况。"));
                }
            }

            // 代码错配保护 vs 真实浮亏复核
            if (suspectedCodeMismatch) {
                drawdownAlertCount++;
                String brokerPnlHint = brokerPnlPct == null ? "" : "（导入时券商口径盈亏 " + signedPct(brokerPnlPct) + "）";
                alerts.add(new PortfolioAlertView(
                        "CODE_MISMATCH:" + h.rawCode(),
                        "HIGH",
                        "CODE_MISMATCH",
                        h.rawCode(),
                        h.name(),
                        h.name() + "（" + h.rawCode() + "）疑似同名代码错配（偏差 " + priceGapPct + "%）",
                        "导入时券商市值折算单价为 " + brokerUnitPrice.setScale(3, RoundingMode.HALF_UP) + " 元" + brokerPnlHint
                                + "，但当前代码 " + h.rawCode() + " 实时价为 " + item.livePrice().setScale(3, RoundingMode.HALF_UP)
                                + " 元，导致浮亏失真（" + (item.pnlPct() == null ? "--" : item.pnlPct() + "%") + "）。",
                        "请点击「同花顺导入」重新上传截图（已支持按现价精准消歧），或在下方持仓明细点「编辑」修正为正确的 6 位代码。"));
            } else if (item.pnlPct() != null && item.pnlPct().compareTo(stopLossWarn) <= 0) {
                drawdownAlertCount++;
                String ddSuggestion;
                if (isBroadIndexGroup(h.assetGroup())) {
                    ddSuggestion = "宽基标的触及复核线，建议对照历史估值分位并拉大后续分批观察间距（如每回撤 10%–15% 复核一次），避免过早消耗现金。";
                } else if (isNarrowThemeGroup(h.assetGroup())) {
                    ddSuggestion = "高波动行业/主题触及复核线，请点进「代码查询」复核行业景气、均线趋势与单标的仓位上限，谨慎在弱势破位阶段频繁摊平。";
                } else {
                    ddSuggestion = "点击进入「代码查询」复核最新基本面、估值位置与原定持有逻辑是否发生变化。";
                }
                alerts.add(new PortfolioAlertView(
                        "DRAWDOWN:" + h.rawCode(),
                        "HIGH",
                        "DRAWDOWN",
                        h.rawCode(),
                        h.name(),
                        h.name() + " 浮亏触及复核线（" + item.pnlPct() + "%）",
                        "当前浮动盈亏 " + signedMoney(item.pnl()) + "（" + item.pnlPct() + "%），已触及您设置的 " + stopLossWarn + "% 复核阈值。",
                        ddSuggestion));
            }

            // 浮盈达到提醒阈值且处于高位区（若已判定疑似代码错配则不误报假浮盈）
            if (!suspectedCodeMismatch && item.pnlPct() != null && item.pnlPct().compareTo(takeProfitWarn) >= 0) {
                boolean isHigh = "HIGH".equals(diag.positionKey());
                alerts.add(new PortfolioAlertView(
                        "PROFIT:" + h.rawCode(),
                        isHigh ? "WARN" : "INFO",
                        "PROFIT",
                        h.rawCode(),
                        h.name(),
                        h.name() + " 浮盈达 +" + item.pnlPct() + "%" + (isHigh ? " 且处相对高位" : ""),
                        "当前浮动盈利 " + signedMoney(item.pnl()) + "，达到 +" + takeProfitWarn + "% 阶段复核线。",
                        isHigh
                                ? "估值或价格位置偏高，可按原定纪律评估是否分批兑现部分浮盈或上移移动止盈保护。"
                                : "浮盈较厚，建议对照目标配比核对是否因上涨导致权重被动超配。"));
            }

            // 联动市场观察消息面四象限
            if (item.ctx() != null && item.ctx().pulseQuadrantCode() != null) {
                String qCode = item.ctx().pulseQuadrantCode();
                if ("HIGH_HARVEST".equals(qCode) || "HIGH_DEFEND".equals(qCode)) {
                    alerts.add(new PortfolioAlertView(
                            "PULSE:" + h.rawCode(),
                            "WARN",
                            "PULSE",
                            h.rawCode(),
                            h.name(),
                            h.name() + " 触发市场观察【" + item.ctx().pulseQuadrantLabel() + "】",
                            "当前处于高位区间并叠加对应消息面信号。",
                            "关注高位波段兑现与波动放大风险，避免情绪化追涨。"));
                } else if ("LOW_BULLISH".equals(qCode)) {
                    alerts.add(new PortfolioAlertView(
                            "PULSE:" + h.rawCode(),
                            "INFO",
                            "PULSE",
                            h.rawCode(),
                            h.name(),
                            h.name() + " 触发市场观察【" + item.ctx().pulseQuadrantLabel() + "】",
                            "当前估值/价格位于相对低位且伴随偏暖催化信号。",
                            "可结合自身目标配比与计划节奏继续跟踪观察。"));
                }
            }

            holdingViews.add(new HoldingView(
                    h.id(),
                    h.instrumentCode(),
                    h.rawCode(),
                    h.assetType(),
                    h.market(),
                    h.name(),
                    h.assetGroup(),
                    PortfolioDTO.labelOfGroup(h.assetGroup()),
                    h.shares(),
                    h.availableShares(),
                    h.avgCost(),
                    h.totalCost(),
                    item.livePrice(),
                    item.prevClose(),
                    item.pctChange(),
                    item.iopv(),
                    item.premiumPct(),
                    item.marketValue(),
                    item.pnl(),
                    item.pnlPct(),
                    item.todayPnl(),
                    weightPct,
                    h.source(),
                    h.note(),
                    h.syncedAt() == null ? null : h.syncedAt().format(TIME_FMT),
                    diag));
        }

        // 按最新市值降序排列
        holdingViews.sort(Comparator.comparing(HoldingView::marketValue, Comparator.nullsLast(Comparator.reverseOrder())));

        // 资产类别分布与目标再平衡核算
        Map<String, BigDecimal> targets = account.targetAllocations() == null ? Map.of() : account.targetAllocations();
        List<AllocationSliceView> allocations = new ArrayList<>();
        int groupOverweightCount = 0;

        for (PortfolioDTO.AssetGroupMeta meta : PortfolioDTO.ASSET_GROUPS) {
            BigDecimal mv = groupMarketValues.getOrDefault(meta.key(), BigDecimal.ZERO);
            BigDecimal targetPct = targets.getOrDefault(meta.key(), BigDecimal.ZERO);
            if (mv.signum() == 0 && targetPct.signum() == 0) continue;
            BigDecimal actualPct = totalAssets.signum() > 0
                    ? mv.multiply(HUNDRED).divide(totalAssets, 2, RoundingMode.HALF_UP)
                    : BigDecimal.ZERO;
            BigDecimal diffPct = actualPct.subtract(targetPct).setScale(2, RoundingMode.HALF_UP);
            BigDecimal deltaAmt = targetPct.signum() > 0 && totalAssets.signum() > 0
                    ? totalAssets.multiply(targetPct.subtract(actualPct)).divide(HUNDRED, 2, RoundingMode.HALF_UP)
                    : BigDecimal.ZERO;
            allocations.add(new AllocationSliceView(
                    meta.key(), meta.label(), mv.setScale(2, RoundingMode.HALF_UP),
                    actualPct, targetPct, diffPct, deltaAmt));

            if (actualPct.compareTo(maxGroup) > 0 && !"bond".equals(meta.key())) {
                groupOverweightCount++;
                alerts.add(new PortfolioAlertView(
                        "GROUP_CONC:" + meta.key(),
                        "WARN",
                        "CONCENTRATION",
                        null,
                        meta.label(),
                        "「" + meta.label() + "」赛道集中度偏高（" + actualPct + "%）",
                        "该类别合计市值 " + formatMoney(mv) + "，占总资产 " + actualPct + "%，高于设定上限 " + maxGroup + "%。",
                        "同赛道多个标的往往同涨同跌，建议复核跨资产相关性与分散配置比例。"));
            }
        }
        // 可用现金分片
        BigDecimal cashTarget = targets.getOrDefault("cash", BigDecimal.ZERO);
        if (cash.signum() > 0 || cashTarget.signum() > 0) {
            BigDecimal cashActual = totalAssets.signum() > 0
                    ? cash.multiply(HUNDRED).divide(totalAssets, 2, RoundingMode.HALF_UP)
                    : BigDecimal.ZERO;
            BigDecimal diff = cashActual.subtract(cashTarget).setScale(2, RoundingMode.HALF_UP);
            BigDecimal deltaAmt = cashTarget.signum() > 0 && totalAssets.signum() > 0
                    ? totalAssets.multiply(cashTarget.subtract(cashActual)).divide(HUNDRED, 2, RoundingMode.HALF_UP)
                    : BigDecimal.ZERO;
            allocations.add(new AllocationSliceView(
                    "cash", "可用现金", cash.setScale(2, RoundingMode.HALF_UP),
                    cashActual, cashTarget, diff, deltaAmt));
        }

        // 高仓位且现金弹药缓冲区偏薄提醒（按仓位水位分级：>=98% 且多只持仓升为 HIGH，>=95% 升为 WARN）
        if (!rawHoldings.isEmpty() && totalAssets.signum() > 0
                && positionRatioPct.compareTo(new BigDecimal("95.00")) >= 0) {
            boolean criticalCash = positionRatioPct.compareTo(new BigDecimal("98.00")) >= 0
                    && rawHoldings.size() >= 5;
            String cashSeverity = criticalCash ? "HIGH" : "WARN";
            int tranchesLeft = cash.signum() > 0
                    ? cash.divide(DEFAULT_TRANCHE_YUAN, 0, RoundingMode.DOWN).intValue()
                    : 0;
            BigDecimal cashRatioPct = HUNDRED.subtract(positionRatioPct).max(BigDecimal.ZERO)
                    .setScale(2, RoundingMode.HALF_UP);
            alerts.add(new PortfolioAlertView(
                    "CASH_LOW",
                    cashSeverity,
                    "CASH",
                    null,
                    "现金弹药水位",
                    criticalCash
                            ? "高仓位且现金弹药不足（仓位 " + positionRatioPct + "%）"
                            : "当前仓位水位达 " + positionRatioPct + "%，可用现金缓冲偏薄",
                    "可用现金 " + formatMoney(cash) + "（占总资产 " + cashRatioPct + "%），按单笔 2,000 元分批计划测算仅够补仓约 "
                            + tranchesLeft + " 次。",
                    "现金缓冲过薄会压缩大幅回调时的分批再平衡空间，请结合场外备用金情况审慎控制加仓节奏。"));
        }

        // 预警按严重度排序：HIGH > WARN > INFO
        alerts.sort(Comparator.comparingInt(a -> severityRank(a.severity())));

        // 计算组合健康分（0-100）
        PortfolioHealthView health = computeHealthScore(
                holdingViews.size(),
                singleOverweightCount,
                groupOverweightCount,
                positionRatioPct,
                knownPosCount,
                highPosCount,
                lowPosCount,
                premiumAlertCount,
                drawdownAlertCount,
                alerts);

        return new PortfolioOverviewView(
                demoMode,
                readOnly,
                account,
                totalAssets,
                totalMarketValue.setScale(2, RoundingMode.HALF_UP),
                totalCost.setScale(2, RoundingMode.HALF_UP),
                cash.setScale(2, RoundingMode.HALF_UP),
                positionRatioPct,
                totalPnl,
                totalPnlPct,
                todayPnlOut,
                todayPnlPct,
                pricedCount,
                holdingViews.size(),
                quoteSource,
                quoteAsOf,
                health,
                alerts,
                allocations,
                holdingViews,
                syncLogs,
                PortfolioDTO.ASSET_GROUPS,
                ocrCapability,
                PortfolioDTO.DISCLAIMER);
    }

    private static HoldingDiagnosisView buildDiagnosis(
            PortfolioRepository.HoldingRow h,
            HoldingLocalContext ctx,
            BigDecimal livePrice,
            BigDecimal premiumPct,
            BigDecimal pnlPct,
            BigDecimal weightPct,
            BigDecimal maxSingle,
            BigDecimal premiumWarn,
            BigDecimal stopLossWarn,
            BigDecimal takeProfitWarn,
            boolean suspectedCodeMismatch) {
        BigDecimal pePct = ctx == null ? null : ctx.pePercentile();
        BigDecimal pricePct = ctx == null ? null : ctx.pricePercentile();
        BigDecimal peTtm = ctx == null ? null : ctx.peTtm();
        BigDecimal ma20 = ctx == null ? null : ctx.ma20();
        BigDecimal ma60 = ctx == null ? null : ctx.ma60();

        // 位置判定（估值分位 + 1 年价格分位综合，严格解耦趋势）
        int posVotes = 0;
        int posAxes = 0;
        if (pePct != null) {
            posAxes++;
            if (pePct.compareTo(new BigDecimal("30")) <= 0) posVotes += 1;
            else if (pePct.compareTo(new BigDecimal("75")) >= 0) posVotes -= 1;
        }
        if (pricePct != null) {
            posAxes++;
            if (pricePct.compareTo(new BigDecimal("25")) <= 0) posVotes += 1;
            else if (pricePct.compareTo(new BigDecimal("80")) >= 0) posVotes -= 1;
        }
        String positionKey;
        String positionLabel;
        if (posAxes == 0) {
            positionKey = "UNKNOWN";
            positionLabel = "待补历史分位";
        } else if (posVotes >= 1) {
            positionKey = "LOW";
            positionLabel = "相对低位";
        } else if (posVotes <= -1) {
            positionKey = "HIGH";
            positionLabel = "相对高位";
        } else {
            positionKey = "NEUTRAL";
            positionLabel = "合理中位";
        }

        // 趋势判定（现价 vs MA20 / MA60）
        String trendKey = "UNKNOWN";
        String trendLabel = "趋势待定";
        if (livePrice != null && ma20 != null && ma60 != null) {
            if (livePrice.compareTo(ma20) >= 0 && ma20.compareTo(ma60) >= 0) {
                trendKey = "UP";
                trendLabel = "多头偏强";
            } else if (livePrice.compareTo(ma20) < 0 && ma20.compareTo(ma60) < 0) {
                trendKey = "DOWN";
                trendLabel = "均线承压";
            } else {
                trendKey = "SIDEWAYS";
                trendLabel = "区间震荡";
            }
        }

        List<String> tags = new ArrayList<>();
        if (weightPct.compareTo(maxSingle) > 0) tags.add("单标的超配");
        if (InstrumentCode.ETF.equals(h.assetType()) && premiumPct != null) {
            if (premiumPct.compareTo(HIGH_PREMIUM_DANGER) >= 0) tags.add("高溢价风险");
            else if (premiumPct.compareTo(premiumWarn) >= 0) tags.add("溢价偏高");
        }
        if (suspectedCodeMismatch) {
            tags.add("疑似代码错配");
        } else if (pnlPct != null && pnlPct.compareTo(stopLossWarn) <= 0) {
            tags.add("触及浮亏复核");
        }
        if (!suspectedCodeMismatch && pnlPct != null && pnlPct.compareTo(takeProfitWarn) >= 0) tags.add("浮盈较厚");
        if ("HIGH".equals(positionKey)) tags.add("分位偏高");
        else if ("LOW".equals(positionKey)) tags.add("低位观察");
        if (!suspectedCodeMismatch && isNarrowThemeGroup(h.assetGroup()) && "DOWN".equals(trendKey)
                && pnlPct != null && pnlPct.compareTo(new BigDecimal("-6.00")) <= 0) {
            tags.add("窄基均线承压");
        }

        String hint;
        if (suspectedCodeMismatch) {
            hint = "实时价与导入券商市值折算单价偏差过大，高度疑似匹配到同名不同代码标的，请优先核对 6 位代码。";
        } else if (tags.contains("高溢价风险")) {
            hint = "场内溢价超过 3%，谨防溢价收敛带来净值外回撤。";
        } else if (tags.contains("触及浮亏复核")) {
            hint = isBroadIndexGroup(h.assetGroup())
                    ? "宽基回撤触及复核线，建议对照历史分位并拉大分批观察间距，不急于密集加码。"
                    : "回撤达到预设复核线，建议点进「代码查询」重审基本面、趋势状态与单标的仓位上限。";
        } else if ("HIGH".equals(positionKey) && tags.contains("浮盈较厚")) {
            hint = "处于相对高位且浮盈较厚，可复核是否按纪律分批锁定部分收益。";
        } else if ("HIGH".equals(positionKey)) {
            hint = "历史估值或价格分位偏高，注意波动放大与回撤控制。";
        } else if ("LOW".equals(positionKey) && "UP".equals(trendKey)) {
            hint = "处于相对低位且短期均线走稳，可继续按计划耐心持有跟踪。";
        } else if ("LOW".equals(positionKey) && "DOWN".equals(trendKey)) {
            if (isBroadIndexGroup(h.assetGroup())) {
                hint = "宽基处于相对低位但短期均线承压，宜保持耐心并拉大分批观察间距（如每跌 10%–15% 复核）。";
            } else if (isNarrowThemeGroup(h.assetGroup())) {
                hint = "窄基主题处于相对低位但均线承压，左侧仍有惯性波动风险，宜优先观察缩量止跌或重新站回 MA20 信号。";
            } else {
                hint = "处于相对低位区域但短期均线承压，可保持耐心按纪律观察企稳信号。";
            }
        } else if ("LOW".equals(positionKey)) {
            hint = "处于相对低位区域，若基本面无恶化，可保持耐心按纪律观察。";
        } else if (tags.contains("窄基均线承压")) {
            hint = "窄基回撤且运行于均线下方，建议先核对单标的上限与景气逻辑，等待右侧企稳信号再评估。";
        } else {
            hint = "当前位置与仓位表现平稳，按原定资产配比定期跟踪即可。";
        }

        return new HoldingDiagnosisView(
                positionKey,
                positionLabel,
                trendKey,
                trendLabel,
                peTtm,
                pePct,
                pricePct,
                ctx == null ? null : ctx.industry(),
                ctx == null ? null : ctx.pulseQuadrantCode(),
                ctx == null ? null : ctx.pulseQuadrantLabel(),
                tags,
                hint);
    }

    private static PortfolioHealthView computeHealthScore(
            int holdingCount,
            int singleOverweight,
            int groupOverweight,
            BigDecimal positionRatioPct,
            int knownPosCount,
            int highPosCount,
            int lowPosCount,
            int premiumAlerts,
            int drawdownAlerts,
            List<PortfolioAlertView> alerts) {
        if (holdingCount == 0) {
            return new PortfolioHealthView(0, "尚未导入持仓", 0, 0, 0, 0,
                    List.of("点击右上角「同花顺导入」上传 CSV/XLS 或粘贴手机持仓文字，即可自动开启体检与预警。"));
        }

        // 1. 分散度（0-25）
        int div = 25;
        if (holdingCount == 1) div -= 12;
        else if (holdingCount == 2) div -= 6;
        div -= singleOverweight * 6;
        div -= groupOverweight * 5;
        div = Math.max(0, div);

        // 2. 仓位纪律（0-25）
        int pos = 25;
        if (positionRatioPct.compareTo(new BigDecimal("98")) >= 0) pos -= 6;
        else if (positionRatioPct.compareTo(new BigDecimal("95")) >= 0) pos -= 3;
        pos -= singleOverweight * 3;
        pos = Math.max(0, pos);

        // 3. 估值安全边际（0-25）
        int val = 20;
        if (knownPosCount > 0) {
            double highRatio = (double) highPosCount / knownPosCount;
            double lowRatio = (double) lowPosCount / knownPosCount;
            val = (int) Math.round(20 + lowRatio * 5 - highRatio * 12);
        }
        val = Math.max(0, Math.min(25, val));

        // 4. 风险控制（溢价 & 深度浮亏）（0-25）
        int risk = 25 - premiumAlerts * 7 - drawdownAlerts * 6;
        risk = Math.max(0, risk);

        int total = Math.max(0, Math.min(100, div + pos + val + risk));
        String grade = total >= 85 ? "结构稳健"
                : total >= 70 ? "总体良好"
                : total >= 55 ? "存在偏离"
                : "风险偏高";

        List<String> checklist = new ArrayList<>();
        long highCount = alerts.stream().filter(a -> "HIGH".equals(a.severity())).count();
        long warnCount = alerts.stream().filter(a -> "WARN".equals(a.severity())).count();
        if (highCount > 0) {
            checklist.add("当前有 " + highCount + " 项高优风控预警（如高溢价、严重超配或触及浮亏复核线），请优先核查。");
        }
        if (warnCount > 0) {
            checklist.add("当前有 " + warnCount + " 项关注提示（赛道集中度、高位浮盈或消息面提醒），可在收盘后复盘对照。");
        }
        if (highCount == 0 && warnCount == 0) {
            checklist.add("当前各标的仓位分散度、ETF 溢价与回撤均在预设阈值内，继续坚持既有纪律即可。");
        }
        return new PortfolioHealthView(total, grade, div, pos, val, risk, checklist);
    }

    /** 生成企业微信 / 飞书 / 钉钉 / 邮箱通用的 Markdown 持仓体检报告。 */
    public static String formatHealthReportMarkdown(PortfolioOverviewView view, LocalDate tradeDate) {
        StringBuilder md = new StringBuilder();
        md.append("### 个人实盘持仓体检报告（").append(tradeDate).append("）\n\n");
        md.append("- **账户**：").append(view.account().brokerName()).append("（持仓 ").append(view.totalCount()).append(" 只）\n");
        md.append("- **总资产 / 仓位**：").append(formatMoney(view.totalAssets()))
                .append("（持仓 ").append(formatMoney(view.totalMarketValue()))
                .append(" · 仓位 ").append(view.positionRatioPct()).append("% · 现金 ")
                .append(formatMoney(view.cashBalance())).append("）\n");
        md.append("- **累计浮盈**：").append(signedMoney(view.totalPnl()));
        if (view.totalPnlPct() != null) {
            md.append("（").append(signedPct(view.totalPnlPct())).append("）");
        }
        md.append("\n");
        if (view.todayPnl() != null) {
            md.append("- **今日预估**：").append(signedMoney(view.todayPnl()));
            if (view.todayPnlPct() != null) {
                md.append("（").append(signedPct(view.todayPnlPct())).append("）");
            }
            md.append("\n");
        }
        md.append("- **组合健康分**：**").append(view.health().score()).append(" / 100**（")
                .append(view.health().gradeLabel()).append("）\n\n");

        if (!view.alerts().isEmpty()) {
            md.append("#### 重点监控预警\n");
            int limit = Math.min(view.alerts().size(), 6);
            for (int i = 0; i < limit; i++) {
                PortfolioAlertView a = view.alerts().get(i);
                String badge = "HIGH".equals(a.severity()) ? "🔴" : "WARN".equals(a.severity()) ? "🟡" : "🔵";
                md.append("- ").append(badge).append(" **").append(a.title()).append("**：").append(a.suggestion()).append("\n");
            }
            md.append("\n");
        } else {
            md.append("#### 重点监控预警\n- 🟢 当前无超配、高溢价或深度回撤预警。\n\n");
        }

        md.append("#### 持仓快照（按市值前 10）\n");
        int hLimit = Math.min(view.holdings().size(), 10);
        for (int i = 0; i < hLimit; i++) {
            HoldingView h = view.holdings().get(i);
            md.append("- **").append(h.name()).append("**（").append(h.rawCode()).append("）：")
                    .append("占比 ").append(h.weightPct()).append("%");
            if (h.pnlPct() != null) {
                md.append(" · 浮盈 ").append(signedPct(h.pnlPct()));
            }
            if (h.pctChange() != null) {
                md.append(" · 今日 ").append(signedPct(h.pctChange()));
            }
            if (h.premiumRatePct() != null && h.premiumRatePct().compareTo(new BigDecimal("1.0")) >= 0) {
                md.append(" · 溢价 +").append(h.premiumRatePct()).append("%");
            }
            if (h.diagnosis() != null) {
                md.append(" · ").append(h.diagnosis().positionLabel());
            }
            md.append("\n");
        }

        md.append("\n> ").append(PortfolioDTO.DISCLAIMER);
        return md.toString();
    }

    public static String buildPushTitle(PortfolioOverviewView view, LocalDate tradeDate) {
        long highAlerts = view.alerts().stream().filter(a -> "HIGH".equals(a.severity())).count();
        String prefix = highAlerts > 0 ? "⚠️【持仓高优预警】" : "📊【收盘持仓体检】";
        String pnlPart = view.todayPnlPct() != null ? "今日 " + signedPct(view.todayPnlPct()) : "健康分 " + view.health().score();
        return prefix + tradeDate + " · " + pnlPart
                + (highAlerts > 0 ? "（" + highAlerts + "项预警）" : "（" + view.health().gradeLabel() + "）");
    }

    private static BigDecimal derivePrevClose(BigDecimal livePrice, BigDecimal pctChange) {
        if (livePrice == null || pctChange == null) return null;
        BigDecimal factor = BigDecimal.ONE.add(pctChange.divide(HUNDRED, 6, RoundingMode.HALF_UP));
        if (factor.signum() <= 0) return null;
        return livePrice.divide(factor, 4, RoundingMode.HALF_UP);
    }

    private static int severityRank(String s) {
        if ("HIGH".equals(s)) return 0;
        if ("WARN".equals(s)) return 1;
        return 2;
    }

    private static BigDecimal nonNullOr(BigDecimal v, BigDecimal fallback) {
        return v == null ? fallback : v;
    }

    static String formatMoney(BigDecimal v) {
        if (v == null) return "--";
        return String.format("%,.2f 元", v.doubleValue());
    }

    static String signedMoney(BigDecimal v) {
        if (v == null) return "--";
        String prefix = v.signum() > 0 ? "+" : "";
        return prefix + String.format("%,.2f 元", v.doubleValue());
    }

    static String signedPct(BigDecimal v) {
        if (v == null) return "--";
        String prefix = v.signum() > 0 ? "+" : "";
        return prefix + v.setScale(2, RoundingMode.HALF_UP) + "%";
    }

    /**
     * 判断当前时刻是否处于用户配置的夜间免打扰窗口（支持跨午夜如 22:00–07:00，ADR-034）。
     *
     * <p>命中免打扰时，非交易时段突发直推自动静音，改由次日 08:40 盘前早报统一汇总。
     */
    public static boolean isWithinQuietHours(
            java.time.LocalDateTime now,
            boolean quietHoursEnabled,
            int quietStartHour,
            int quietEndHour) {
        if (!quietHoursEnabled || now == null) return false;
        int start = Math.max(0, Math.min(23, quietStartHour));
        int end = Math.max(0, Math.min(23, quietEndHour));
        if (start == end) return false;
        int h = now.getHour();
        if (start > end) {
            // 跨午夜，如 22..7：22, 23, 0, 1, 2, 3, 4, 5, 6 属于免打扰
            return h >= start || h < end;
        }
        return h >= start && h < end;
    }
}

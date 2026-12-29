package com.ai.daily.screener.v2.analysis;

import com.ai.daily.screener.EtfResearch;
import com.ai.daily.screener.SectorMoneyFlowRules;
import com.ai.daily.screener.v2.CodeLookupV2DTO.ResearchLayerMetric;
import com.ai.daily.screener.v2.CodeLookupV2DTO.ResearchLayerSection;
import com.ai.daily.screener.v2.CodeLookupV2DTO.TechnicalView;
import com.ai.daily.screener.v2.CodeLookupV2DTO.ThreeLayerResearchView;
import com.ai.daily.screener.v2.CodeLookupV2DTO.ValuationView;
import com.ai.daily.screener.v2.FactsSnapshot;
import com.ai.daily.warehouse.WarehouseRows;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 阶段三（真低估 vs 价值陷阱）个股与 ETF 通用三层研究证据装配器（纯函数、零 I/O）。
 *
 * <p>严格复用 {@link AnalysisResult}（既有六维打分与决策）、{@link FactsSnapshot}（财报/估值/事件/资金流）
 * 与 {@link EtfResearch.View}，不修改任何现有评分阈值，缺失字段一律显式列示在 {@code dataGaps}，绝不补 0。
 */
public final class ThreeLayerResearchBuilder {

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final BigDecimal YI = BigDecimal.valueOf(100_000_000L);

    private ThreeLayerResearchBuilder() {
    }

    public static ThreeLayerResearchView build(
            FactsSnapshot facts,
            AnalysisResult analysis,
            ValuationView valuation,
            TechnicalView technical,
            SectorMoneyFlowRules.EtfFlowSummary etfFlow) {
        if (facts == null || analysis == null) return null;

        Decision decision = analysis.decision();
        Decision.LongTerm lt = decision == null ? null : decision.longTerm();
        boolean isStock = facts.instrument() != null && facts.instrument().isStock();
        boolean isEtf = facts.instrument() != null && facts.instrument().isEtf();
        boolean isGold = facts.etfResearch() != null && facts.etfResearch().gold() != null;

        Set<String> gaps = new LinkedHashSet<>();

        // ============ 1. 长期质量层 ============
        ResearchLayerSection longTermSection = isStock
                ? buildStockLongTermLayer(facts, lt, gaps)
                : buildEtfOrIndexLongTermLayer(facts, lt, isGold, gaps);

        // ============ 2. 当前估值层 ============
        ResearchLayerSection valuationSection = buildValuationLayer(valuation, technical, isGold, gaps);

        // ============ 3. 短期催化与资金层 ============
        ResearchLayerSection catalystSection = buildCatalystLayer(facts, technical, etfFlow, isEtf, gaps);

        // ============ 综合诊断标签（严格基于三层事实与既有结论，零禁止词） ============
        boolean lowVal = "good".equals(valuationSection.tone())
                && ("PE_LOW".equals(valuationSection.badge()) || valuationSection.badge().contains("PE 低位") || valuationSection.badge().contains("PB 低位"));
        boolean priceOnlyLow = valuationSection.badge().contains("仅价格低位");
        boolean highVal = "warn".equals(valuationSection.tone()) || "bad".equals(valuationSection.tone());
        boolean qualityGood = "good".equals(longTermSection.tone());
        boolean qualityBad = "bad".equals(longTermSection.tone());
        boolean qualityMissing = "muted".equals(longTermSection.tone());
        boolean catalystStrong = "good".equals(catalystSection.tone());

        String diagCode;
        String diagLabel;
        String diagTone;
        if (qualityBad && (lowVal || priceOnlyLow)) {
            diagCode = "UNDERVALUED_DETERIORATING";
            diagLabel = "低位但基本面走弱 · 防价值陷阱";
            diagTone = "bad";
        } else if (qualityBad) {
            diagCode = "LONG_TERM_DETERIORATING";
            diagLabel = "基本面或长期趋势走弱 · 谨慎防风险";
            diagTone = "bad";
        } else if (highVal) {
            diagCode = "GROWTH_EXPENSIVE";
            diagLabel = (qualityGood || catalystStrong) ? "成长/催化偏强但估值偏高" : "估值处于历史偏高区间";
            diagTone = "warn";
        } else if (priceOnlyLow) {
            diagCode = "PRICE_LOW_NO_PE";
            diagLabel = "价格低位 · 估值证据不足（缺PE分位）";
            diagTone = "warn";
        } else if (lowVal && qualityGood) {
            diagCode = "UNDERVALUED_IMPROVING";
            diagLabel = "低估且基本面有支撑";
            diagTone = "good";
        } else if (lowVal && qualityMissing) {
            diagCode = "LONG_TERM_UNVERIFIED";
            diagLabel = "估值偏低 · 长期基本面待验证";
            diagTone = "muted";
        } else if (qualityMissing) {
            diagCode = "LONG_TERM_UNVERIFIED";
            diagLabel = "长期成长逻辑待数据验证";
            diagTone = "muted";
        } else {
            diagCode = "NEUTRAL_OBSERVE";
            diagLabel = qualityGood ? "基本面稳健 · 估值居中观察" : "中性区间 · 持续跟踪观察";
            diagTone = "ok";
        }

        return new ThreeLayerResearchView(
                diagCode,
                diagLabel,
                diagTone,
                longTermSection,
                valuationSection,
                catalystSection,
                List.copyOf(gaps)
        );
    }

    private static ResearchLayerSection buildStockLongTermLayer(
            FactsSnapshot facts, Decision.LongTerm lt, Set<String> gaps) {
        List<ResearchLayerMetric> metrics = new ArrayList<>();
        List<WarehouseRows.FinancialReport> reports = facts.financials() == null || facts.financials().data() == null
                ? List.of() : facts.financials().data();
        WarehouseRows.FinancialReport latest = reports.stream()
                .filter(r -> r != null && r.reportDate() != null)
                .max(Comparator.comparing(WarehouseRows.FinancialReport::reportDate))
                .orElse(null);

        boolean hasProfitability = false;
        int positiveSignals = 0;
        int negativeSignals = 0;

        if (latest != null) {
            if (latest.revenueYoy() != null) {
                hasProfitability = true;
                String t = latest.revenueYoy().compareTo(new BigDecimal("8")) >= 0 ? "good"
                        : (latest.revenueYoy().signum() < 0 ? "bad" : "ok");
                if ("good".equals(t)) positiveSignals++;
                if ("bad".equals(t)) negativeSignals++;
                metrics.add(new ResearchLayerMetric("营收同比", fmtSignedPct(latest.revenueYoy()), t));
            }
            if (latest.netProfitYoy() != null) {
                hasProfitability = true;
                String t = latest.netProfitYoy().compareTo(new BigDecimal("10")) >= 0 ? "good"
                        : (latest.netProfitYoy().signum() < 0 ? "bad" : "ok");
                if ("good".equals(t)) positiveSignals++;
                if ("bad".equals(t)) negativeSignals++;
                metrics.add(new ResearchLayerMetric("净利同比", fmtSignedPct(latest.netProfitYoy()), t));
            }
            if (latest.roe() != null) {
                hasProfitability = true;
                String t = latest.roe().compareTo(new BigDecimal("12")) >= 0 ? "good"
                        : (latest.roe().compareTo(new BigDecimal("5")) < 0 ? "bad" : "ok");
                if ("good".equals(t)) positiveSignals++;
                if ("bad".equals(t)) negativeSignals++;
                metrics.add(new ResearchLayerMetric("ROE", scale1(latest.roe()) + "%", t));
            }
            if (latest.netProfit() != null && latest.netProfit().signum() < 0) {
                negativeSignals += 2;
                metrics.add(new ResearchLayerMetric("盈利状态", "当期亏损", "bad"));
            }
            if (latest.ocf() != null) {
                String t = latest.ocf().signum() > 0 ? "good" : "bad";
                if ("bad".equals(t)) negativeSignals++;
                metrics.add(new ResearchLayerMetric("经营现金流", fmtYi(latest.ocf()), t));
            }
            if (latest.totalAssets() != null && latest.totalAssets().signum() > 0 && latest.totalLiabilities() != null) {
                BigDecimal debtPct = latest.totalLiabilities().multiply(HUNDRED)
                        .divide(latest.totalAssets(), 1, RoundingMode.HALF_UP);
                String t = debtPct.compareTo(new BigDecimal("70")) >= 0 ? "warn"
                        : (debtPct.compareTo(new BigDecimal("50")) <= 0 ? "good" : "ok");
                metrics.add(new ResearchLayerMetric("资产负债率", debtPct + "%", t));
            }
        } else {
            gaps.add("财务报表数据暂缺，盈利能力与负债风险待同步补齐");
        }

        appendLongTermPriceMetrics(lt, metrics, gaps);

        boolean ltDown = lt != null && "FLAT_OR_DOWN".equals(lt.key());
        boolean ltUp = lt != null && "UP".equals(lt.key());
        String tone;
        String badge;
        if (!hasProfitability && (lt == null || "INSUFFICIENT".equals(lt.key()))) {
            tone = "muted";
            badge = "证据不足";
        } else if (negativeSignals >= 2 || (ltDown && positiveSignals == 0)) {
            tone = "bad";
            badge = "基本面承压";
        } else if (positiveSignals >= 2 || (positiveSignals >= 1 && ltUp && negativeSignals == 0)) {
            tone = "good";
            badge = "基本面改善/稳健";
        } else {
            tone = "ok";
            badge = "质量中性";
        }

        StringBuilder summary = new StringBuilder();
        if (latest != null) {
            summary.append("最新财报期 ").append(latest.reportDate());
            if (latest.revenueYoy() != null || latest.netProfitYoy() != null) {
                summary.append("：营收").append(fmtSignedPct(latest.revenueYoy()))
                        .append("、净利").append(fmtSignedPct(latest.netProfitYoy()));
            }
            if (latest.roe() != null) {
                summary.append("、ROE ").append(scale1(latest.roe())).append("%");
            }
        } else {
            summary.append("财务指标暂缺");
        }
        if (lt != null && !"INSUFFICIENT".equals(lt.key())) {
            summary.append("；长期走势：").append(lt.label());
        }
        return new ResearchLayerSection("longTerm", "① 长期质量", tone, badge, summary.toString(), List.copyOf(metrics));
    }

    private static ResearchLayerSection buildEtfOrIndexLongTermLayer(
            FactsSnapshot facts, Decision.LongTerm lt, boolean isGold, Set<String> gaps) {
        List<ResearchLayerMetric> metrics = new ArrayList<>();
        EtfResearch.Earnings earnings = facts.etfResearch() != null ? facts.etfResearch().earnings()
                : (facts.indexContext() != null ? facts.indexContext().earnings() : null);

        boolean overseas = facts.identity() != null && facts.identity().trackingIndexCode() != null
                && Set.of("NDX", "SP500", "GDAXI", "N225", "HSTECH", "HKHSTECH", "HKHSCEI", "CSIH30533", "HSI")
                .contains(facts.identity().trackingIndexCode().toUpperCase());

        if (isGold) {
            gaps.add("黄金/商品类 ETF 无上市公司财报口径，长期质量主要参考长周期趋势与宏观利率/美元对照");
        } else if (overseas) {
            gaps.add("海外/跨境指数不适用 A 股成分股财报口径，长期质量以长周期年化与回撤修复为主");
        } else if (earnings != null && !"UNCONFIRMED".equals(earnings.state())) {
            metrics.add(new ResearchLayerMetric("成分股盈利",
                    earnings.supported() ? "有盈利支撑" : "分化走弱",
                    earnings.supported() ? "good" : "bad"));
            if (earnings.revenueYoy() != null) {
                metrics.add(new ResearchLayerMetric("成分营收同比", fmtSignedPct(earnings.revenueYoy()),
                        earnings.revenueYoy().signum() >= 0 ? "good" : "bad"));
            }
            if (earnings.profitYoy() != null) {
                metrics.add(new ResearchLayerMetric("成分净利同比", fmtSignedPct(earnings.profitYoy()),
                        earnings.profitYoy().signum() >= 0 ? "good" : "bad"));
            }
            if (earnings.weightedRoe() != null) {
                metrics.add(new ResearchLayerMetric("加权ROE", scale1(earnings.weightedRoe()) + "%",
                        earnings.weightedRoe().compareTo(new BigDecimal("10")) >= 0 ? "good" : "ok"));
            }
            if (earnings.knownWeight() != null) {
                metrics.add(new ResearchLayerMetric("样本覆盖权重", scale1(earnings.knownWeight()) + "%", "ok"));
            }
        } else {
            gaps.add(earnings != null && earnings.note() != null && !earnings.note().isBlank()
                    ? earnings.note()
                    : "成分股可比财报样本不足，暂未确认盈利支撑");
        }

        appendLongTermPriceMetrics(lt, metrics, gaps);

        boolean contraction = earnings != null && earnings.sustainedContraction();
        boolean supported = earnings != null && earnings.supported() && !contraction;
        boolean weak = !overseas && !isGold && earnings != null && "WEAK_OR_MIXED".equals(earnings.state());
        boolean ltUp = lt != null && "UP".equals(lt.key());
        boolean ltDown = lt != null && "FLAT_OR_DOWN".equals(lt.key());

        String tone;
        String badge;
        if (contraction || (ltDown && !supported) || (weak && !ltUp)) {
            tone = "bad";
            badge = "长期走弱/防陷阱";
        } else if (ltDown && supported) {
            tone = "ok";
            badge = "底部拐点观察";
        } else if (supported || ((overseas || isGold) && ltUp)) {
            tone = "good";
            badge = overseas ? "长周期趋势稳健" : "基本面有支撑";
        } else if ((earnings == null || "UNCONFIRMED".equals(earnings.state())) && (lt == null || "INSUFFICIENT".equals(lt.key()))) {
            tone = "muted";
            badge = "证据不足";
        } else {
            tone = "ok";
            badge = "长期均衡观察";
        }

        String summary = (lt != null && lt.summary() != null && !lt.summary().isBlank())
                ? lt.summary()
                : "长周期日线与成分股盈利数据待补齐";
        return new ResearchLayerSection("longTerm", "① 长期质量", tone, badge, summary, List.copyOf(metrics));
    }

    private static void appendLongTermPriceMetrics(
            Decision.LongTerm lt, List<ResearchLayerMetric> metrics, Set<String> gaps) {
        if (lt == null || "INSUFFICIENT".equals(lt.key())) {
            gaps.add("本地日线不足 3 年，3/5 年年化与回撤修复暂留空");
            return;
        }
        if (lt.threeYearCagrPct() != null) {
            metrics.add(new ResearchLayerMetric("3年年化", fmtSignedPct(lt.threeYearCagrPct()),
                    lt.threeYearCagrPct().compareTo(new BigDecimal("5")) >= 0 ? "good"
                            : (lt.threeYearCagrPct().signum() < 0 ? "bad" : "ok")));
        }
        if (lt.fiveYearCagrPct() != null) {
            metrics.add(new ResearchLayerMetric("5年年化", fmtSignedPct(lt.fiveYearCagrPct()),
                    lt.fiveYearCagrPct().compareTo(new BigDecimal("5")) >= 0 ? "good"
                            : (lt.fiveYearCagrPct().signum() < 0 ? "bad" : "ok")));
        } else {
            gaps.add("本地日线不足 5 年，5 年年化暂留空");
        }
        if (lt.threeYearMaxDrawdownPct() != null) {
            String rec = Boolean.TRUE.equals(lt.drawdownRecovered()) ? "（已修复）"
                    : (Boolean.FALSE.equals(lt.drawdownRecovered()) ? "（未修复）" : "");
            metrics.add(new ResearchLayerMetric("3年最大回撤", scale1(lt.threeYearMaxDrawdownPct()) + "%" + rec,
                    Boolean.TRUE.equals(lt.drawdownRecovered()) ? "ok" : "warn"));
        }
    }

    private static ResearchLayerSection buildValuationLayer(
            ValuationView valuation, TechnicalView technical, boolean isGold, Set<String> gaps) {
        List<ResearchLayerMetric> metrics = new ArrayList<>();
        BigDecimal pePct = valuation == null ? null : valuation.pePercentile();
        BigDecimal pbPct = valuation == null ? null : valuation.pbPercentile();
        BigDecimal pricePct = technical == null ? null : technical.pricePercentile1y();

        if (valuation != null && valuation.peTtm() != null) {
            metrics.add(new ResearchLayerMetric("PE(TTM)", scale1(valuation.peTtm()), "ok"));
        }
        if (pePct != null) {
            String t = pePct.compareTo(new BigDecimal("35")) <= 0 ? "good"
                    : (pePct.compareTo(new BigDecimal("75")) >= 0 ? "warn" : "ok");
            metrics.add(new ResearchLayerMetric("PE历史分位", scale1(pePct) + "%", t));
        }
        if (pbPct != null) {
            String t = pbPct.compareTo(new BigDecimal("30")) <= 0 ? "good"
                    : (pbPct.compareTo(new BigDecimal("75")) >= 0 ? "warn" : "ok");
            metrics.add(new ResearchLayerMetric("PB历史分位", scale1(pbPct) + "%", t));
        }
        if (pricePct != null) {
            metrics.add(new ResearchLayerMetric("1年价格分位", scale1(pricePct) + "%",
                    pricePct.compareTo(new BigDecimal("30")) <= 0 ? "ok"
                            : (pricePct.compareTo(new BigDecimal("80")) >= 0 ? "warn" : "ok")));
        }

        if (isGold) {
            String badge = pricePct == null ? "无PE口径" : ("价格分位 " + scale1(pricePct) + "%");
            String summary = pricePct != null
                    ? "非权益资产无 PE 估值，近 1 年价格分位 " + scale1(pricePct) + "%"
                    : "非权益资产无 PE 估值，价格历史位置待补齐";
            return new ResearchLayerSection("valuation", "② 当前估值", "muted", badge, summary, List.copyOf(metrics));
        }

        if (pePct != null) {
            boolean low = pePct.compareTo(new BigDecimal("35")) <= 0;
            boolean high = pePct.compareTo(new BigDecimal("75")) >= 0;
            String tone = low ? "good" : (high ? "warn" : "ok");
            String badge = low ? "PE 低位" : (high ? "PE 偏高" : "PE 中性");
            String src = valuation.sourceLabel() != null ? "（" + valuation.sourceLabel() + "）" : "";
            String summary = "PE 历史分位 " + scale1(pePct) + "%" + src
                    + (pricePct != null ? "，近 1 年价格分位 " + scale1(pricePct) + "%" : "");
            return new ResearchLayerSection("valuation", "② 当前估值", tone, badge, summary, List.copyOf(metrics));
        }
        if (pbPct != null) {
            boolean low = pbPct.compareTo(new BigDecimal("30")) <= 0;
            boolean high = pbPct.compareTo(new BigDecimal("75")) >= 0;
            String tone = low ? "good" : (high ? "warn" : "ok");
            String badge = low ? "PB 低位" : (high ? "PB 偏高" : "PB 中性");
            gaps.add("缺 PE 历史分位（亏损或源未覆盖），改以 PB 历史分位辅助参考");
            return new ResearchLayerSection("valuation", "② 当前估值", tone, badge,
                    "缺 PE 历史分位，PB 历史分位 " + scale1(pbPct) + "%", List.copyOf(metrics));
        }
        gaps.add("缺同口径历史 PE/PB 估值分位，不可仅凭价格下跌直接等同于估值便宜");
        if (pricePct != null) {
            boolean low = pricePct.compareTo(new BigDecimal("30")) <= 0;
            boolean high = pricePct.compareTo(new BigDecimal("80")) >= 0;
            String tone = high ? "warn" : "muted";
            String badge = low ? "仅价格低位·缺PE" : (high ? "仅价格高位·缺PE" : "仅价格中性·缺PE");
            return new ResearchLayerSection("valuation", "② 当前估值", tone, badge,
                    "无 PE/PB 历史分位，仅近 1 年价格分位 " + scale1(pricePct) + "%（非估值口径）", List.copyOf(metrics));
        }
        return new ResearchLayerSection("valuation", "② 当前估值", "muted", "估值缺失",
                "历史估值分位与近 1 年价格分位均暂缺", List.copyOf(metrics));
    }

    private static ResearchLayerSection buildCatalystLayer(
            FactsSnapshot facts,
            TechnicalView technical,
            SectorMoneyFlowRules.EtfFlowSummary etfFlow,
            boolean isEtf,
            Set<String> gaps) {
        List<ResearchLayerMetric> metrics = new ArrayList<>();
        int bullScore = 0;
        int bearScore = 0;

        if (isEtf && etfFlow != null && etfFlow.validDays() > 0) {
            if (etfFlow.netFlow5dYi() != null) {
                String t = etfFlow.netFlow5dYi().compareTo(new BigDecimal("0.50")) >= 0 ? "good"
                        : (etfFlow.netFlow5dYi().compareTo(new BigDecimal("-0.50")) <= 0 ? "bad" : "ok");
                if ("good".equals(t)) bullScore++;
                if ("bad".equals(t)) bearScore++;
                metrics.add(new ResearchLayerMetric("ETF近5日净申赎", fmtSignedYi(etfFlow.netFlow5dYi()), t));
            }
            if (Math.abs(etfFlow.streakDays()) >= 2) {
                metrics.add(new ResearchLayerMetric("份额连续流向",
                        etfFlow.streakDays() > 0 ? ("连申 " + etfFlow.streakDays() + " 日") : ("连赎 " + Math.abs(etfFlow.streakDays()) + " 日"),
                        etfFlow.streakDays() > 0 ? "good" : "bad"));
            }
        } else if (isEtf) {
            gaps.add("交易所官方 ETF 近 5 日份额净申赎暂缺");
        } else if (facts.moneyflow() != null && facts.moneyflow().data() != null && !facts.moneyflow().data().isEmpty()) {
            List<WarehouseRows.MoneyFlow> mf = facts.moneyflow().data().stream()
                    .filter(m -> m != null && m.tradeDate() != null && m.mainNet() != null)
                    .sorted(Comparator.comparing(WarehouseRows.MoneyFlow::tradeDate))
                    .toList();
            if (!mf.isEmpty()) {
                int start = Math.max(0, mf.size() - 5);
                BigDecimal sum5 = BigDecimal.ZERO;
                for (int i = start; i < mf.size(); i++) {
                    sum5 = sum5.add(mf.get(i).mainNet());
                }
                BigDecimal sum5Yi = sum5.divide(YI, 2, RoundingMode.HALF_UP);
                String t = sum5Yi.signum() > 0 ? "good" : (sum5Yi.signum() < 0 ? "bad" : "ok");
                if ("good".equals(t)) bullScore++;
                if ("bad".equals(t)) bearScore++;
                metrics.add(new ResearchLayerMetric("近5日主力净流", fmtSignedYi(sum5Yi), t));
            }
        }

        if (isEtf && facts.quote() != null && facts.quote().data() != null
                && facts.quote().data().premiumRatePct() != null) {
            BigDecimal prem = facts.quote().data().premiumRatePct();
            String t = prem.compareTo(new BigDecimal("1.5")) >= 0 ? "warn"
                    : (prem.compareTo(new BigDecimal("-0.5")) <= 0 ? "good" : "ok");
            metrics.add(new ResearchLayerMetric("场内折溢价", fmtSignedPct(prem), t));
        }

        if (technical != null && technical.momentum20d() != null) {
            String t = technical.momentum20d().compareTo(new BigDecimal("5")) >= 0 ? "good"
                    : (technical.momentum20d().compareTo(new BigDecimal("-5")) <= 0 ? "bad" : "ok");
            if ("good".equals(t)) bullScore++;
            if ("bad".equals(t)) bearScore++;
            metrics.add(new ResearchLayerMetric("20日动量", fmtSignedPct(technical.momentum20d()), t));
        }

        List<WarehouseRows.Event> evs = facts.events() == null || facts.events().data() == null
                ? List.of() : facts.events().data();
        if (!evs.isEmpty()) {
            long pos = evs.stream().filter(e -> "POSITIVE".equalsIgnoreCase(e.polarity()) || "BULLISH".equalsIgnoreCase(e.polarity())).count();
            long neg = evs.stream().filter(e -> "NEGATIVE".equalsIgnoreCase(e.polarity()) || "BEARISH".equalsIgnoreCase(e.polarity())).count();
            if (pos > neg) bullScore++;
            else if (neg > pos) bearScore++;
            metrics.add(new ResearchLayerMetric("近期事件", evs.size() + "条（偏暖" + pos + "/偏空" + neg + "）",
                    pos > neg ? "good" : (neg > pos ? "bad" : "ok")));
        }

        String tone;
        String badge;
        if (metrics.isEmpty()) {
            tone = "muted";
            badge = "催化信号有限";
        } else if (bullScore > bearScore && bullScore >= 1) {
            tone = "good";
            badge = "短期偏暖/有承接";
        } else if (bearScore > bullScore && bearScore >= 1) {
            tone = "bad";
            badge = "短期偏冷/资金流出";
        } else {
            tone = "ok";
            badge = "短期催化中性";
        }

        String summary = metrics.isEmpty()
                ? "近期事件与多日资金流暂缺，短期催化待观察"
                : metrics.stream().map(m -> m.label() + " " + m.value()).reduce((a, b) -> a + " · " + b).orElse("");
        return new ResearchLayerSection("catalyst", "③ 短期催化与资金", tone, badge, summary, List.copyOf(metrics));
    }

    private static String scale1(BigDecimal v) {
        return v == null ? "--" : v.setScale(1, RoundingMode.HALF_UP).toPlainString();
    }

    private static String fmtSignedPct(BigDecimal v) {
        if (v == null) return "--";
        BigDecimal s = v.setScale(1, RoundingMode.HALF_UP);
        return (s.signum() > 0 ? "+" : "") + s.toPlainString() + "%";
    }

    private static String fmtSignedYi(BigDecimal v) {
        if (v == null) return "--";
        BigDecimal s = v.setScale(2, RoundingMode.HALF_UP);
        return (s.signum() > 0 ? "+" : "") + s.toPlainString() + "亿";
    }

    private static String fmtYi(BigDecimal yuan) {
        if (yuan == null) return "--";
        BigDecimal yi = yuan.divide(YI, 2, RoundingMode.HALF_UP);
        return (yi.signum() > 0 ? "+" : "") + yi.toPlainString() + "亿";
    }
}

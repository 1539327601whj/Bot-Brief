package com.ai.daily.screener;

import com.ai.daily.screener.MarketPulseDTO.EtfPulseCard;
import com.ai.daily.screener.MarketPulseDTO.FlowPersistenceView;
import com.ai.daily.screener.MarketPulseDTO.ResearchEvidenceView;
import com.ai.daily.screener.MarketPulseDTO.ValuationQuadrantView;
import com.ai.daily.screener.SectorMoneyFlowDTO.SectorFlowItem;
import com.ai.daily.screener.SectorMoneyFlowRules.EtfFlowSummary;
import com.ai.daily.screener.SectorMoneyFlowRules.LeaderSyncTag;
import com.ai.daily.screener.SectorMoneyFlowRules.PersistenceTag;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 阶段三（真低估 vs 价值陷阱三层研究证据）与阶段四前半段（多日资金持续性 × 代表股同步）纯函数装配器。
 *
 * <p>严格遵守三项约束：
 * <ol>
 *   <li>直接复用 {@link EtfScreeningRules#assess(EtfScreeningRules.Input)} 既有六态与阈值，不造第三套独立分类；</li>
 *   <li>缺失数据显式归入 {@code dataGaps}，绝不补 0 或臆测基本面；</li>
 *   <li>严守投研合规规范（零禁止词）。</li>
 * </ol>
 */
public final class MarketPulseResearchAssembler {

    public static final String DIAG_UNDERVALUED_IMPROVING = "UNDERVALUED_IMPROVING";
    public static final String DIAG_UNDERVALUED_DETERIORATING = "UNDERVALUED_DETERIORATING";
    public static final String DIAG_TURNAROUND_WATCH = "TURNAROUND_WATCH";
    public static final String DIAG_GROWTH_EXPENSIVE = "GROWTH_EXPENSIVE";
    public static final String DIAG_PRICE_LOW_NO_PE = "PRICE_LOW_NO_PE";
    public static final String DIAG_LONG_TERM_UNVERIFIED = "LONG_TERM_UNVERIFIED";
    public static final String DIAG_NEUTRAL_OBSERVE = "NEUTRAL_OBSERVE";

    public static final String ALIGN_RESONANCE_BULL = "RESONANCE_BULL";
    public static final String ALIGN_SHORT_HOT_LONG_HIGH = "SHORT_HOT_LONG_HIGH";
    public static final String ALIGN_LONG_LOW_SHORT_COLD = "LONG_LOW_SHORT_COLD";
    public static final String ALIGN_TRAP_ALERT = "TRAP_ALERT";
    public static final String ALIGN_MIXED = "MIXED";

    private MarketPulseResearchAssembler() {
    }

    /**
     * 组装单只 ETF 的多日资金持续性 + 关联行业代表股同步性视图（纯计算、零 I/O）。
     */
    public static FlowPersistenceView buildFlowPersistence(
            EtfPulseCard card,
            SectorFlowItem sectorItem,
            EtfFlowSummary etfFlow) {
        if (card == null) return null;
        boolean hasSector = sectorItem != null;
        boolean hasEtfFlow = etfFlow != null && etfFlow.validDays() > 0;
        if (!hasSector && !hasEtfFlow) {
            return null;
        }

        String leaderCode = hasSector ? stripMarketPrefix(sectorItem.leaderSymbol()) : null;
        String leaderName = hasSector ? sectorItem.leaderName() : null;
        BigDecimal leaderPct = hasSector ? sectorItem.leaderPctChange() : null;
        LeaderSyncTag sync = hasSector
                ? SectorMoneyFlowRules.classifyLeaderSync(leaderPct, card.pctChange())
                : new LeaderSyncTag("UNAVAILABLE", "无对应行业代表股");

        PersistenceTag persistence = SectorMoneyFlowRules.classifyPersistence(
                hasSector ? sectorItem.net3dYi() : null,
                hasSector ? sectorItem.net5dYi() : null,
                hasSector ? sectorItem.streakDays() : 0,
                hasEtfFlow ? etfFlow.netFlow5dYi() : null,
                hasEtfFlow ? etfFlow.streakDays() : null
        );

        List<String> parts = new ArrayList<>();
        if (hasSector) {
            StringBuilder sb = new StringBuilder(sectorItem.sectorName()).append("板块");
            if (sectorItem.net5dYi() != null) {
                sb.append("近5日").append(fmtSignedYi(sectorItem.net5dYi()));
            } else if (sectorItem.net3dYi() != null) {
                sb.append("近3日").append(fmtSignedYi(sectorItem.net3dYi()));
            }
            if (sectorItem.streakDays() >= 2) {
                sb.append("（连入").append(sectorItem.streakDays()).append("日）");
            } else if (sectorItem.streakDays() <= -2) {
                sb.append("（连出").append(Math.abs(sectorItem.streakDays())).append("日）");
            }
            parts.add(sb.toString());
        }
        if (hasEtfFlow) {
            StringBuilder sb = new StringBuilder("ETF官方份额");
            if (etfFlow.netFlow5dYi() != null) {
                sb.append("近5日").append(fmtSignedYi(etfFlow.netFlow5dYi()));
            } else if (etfFlow.netFlow3dYi() != null) {
                sb.append("近3日").append(fmtSignedYi(etfFlow.netFlow3dYi()));
            }
            if (etfFlow.streakDays() >= 2) {
                sb.append("（连申").append(etfFlow.streakDays()).append("日）");
            } else if (etfFlow.streakDays() <= -2) {
                sb.append("（连赎").append(Math.abs(etfFlow.streakDays())).append("日）");
            }
            parts.add(sb.toString());
        } else {
            parts.add("交易所ETF近5日份额净申赎待补齐");
        }
        if (hasSector && leaderName != null && !"UNAVAILABLE".equals(sync.code())) {
            parts.add("代表股" + leaderName + "：" + sync.label());
        }

        return new FlowPersistenceView(
                hasSector ? sectorItem.sectorCode() : null,
                hasSector ? sectorItem.sectorName() : null,
                hasSector ? sectorItem.net3dYi() : null,
                hasSector ? sectorItem.net5dYi() : null,
                hasSector ? sectorItem.net10dYi() : null,
                hasSector ? sectorItem.streakDays() : null,
                hasEtfFlow ? etfFlow.netFlow3dYi() : null,
                hasEtfFlow ? etfFlow.netFlow5dYi() : null,
                hasEtfFlow ? etfFlow.netFlow10dYi() : null,
                hasEtfFlow ? etfFlow.streakDays() : null,
                hasEtfFlow ? etfFlow.asOfDate() : null,
                leaderCode,
                leaderName,
                leaderPct,
                sync.code(),
                sync.label(),
                persistence.code(),
                persistence.label(),
                String.join("；", parts)
        );
    }

    /**
     * 组装单只 ETF 的三层研究证据视图（长期质量 × 当前估值 × 短期催化），直接复用 {@link EtfScreeningRules#assess}。
     */
    public static ResearchEvidenceView buildQualityEvidence(
            EtfPulseCard card,
            IndexFundPool.Fund poolFund,
            PricePosition position,
            EtfResearch.Earnings earnings,
            FlowPersistenceView flowPersistence) {
        if (card == null) return null;

        ValuationQuadrantView q = card.quadrant();
        BigDecimal peTtm = q == null ? null : q.peTtm();
        BigDecimal pePct = q == null ? null : q.pePercentile();
        BigDecimal pricePct = q != null && q.pricePercentile1Y() != null
                ? q.pricePercentile1Y()
                : (position != null && position.isAvailable() ? position.getPricePercentile() : null);

        BigDecimal drawdownFromHigh = position != null && position.isAvailable() ? position.getDrawdownFromHigh() : null;
        BigDecimal vsMa250 = position != null && position.isAvailable() ? position.getVsMa250() : null;
        BigDecimal cagr3 = position != null && position.isAvailable() ? position.getThreeYearCagr() : null;
        BigDecimal cagr5 = position != null && position.isAvailable() ? position.getFiveYearCagr() : null;
        BigDecimal maxDd3 = position != null && position.isAvailable() ? position.getMaxDrawdownThreeYear() : null;
        Boolean recovered = position != null && position.isAvailable() ? position.getThreeYearDrawdownRecovered() : null;

        boolean isCommodity = "518880".equals(card.code())
                || (MarketQuotesEtfCatalog.byCode(card.code()) != null
                && MarketQuotesEtfCatalog.PE_NON_EQUITY.equals(MarketQuotesEtfCatalog.byCode(card.code()).peSource()));
        String indexCode = poolFund != null ? poolFund.indexCode() : card.code();
        String indexName = poolFund != null ? poolFund.indexName() : card.name();
        String poolCategory = resolveScreeningCategory(card, poolFund);

        EtfScreeningRules.EtfAssessment assessment = EtfScreeningRules.assess(new EtfScreeningRules.Input(
                indexCode,
                indexName,
                poolCategory,
                true,
                peTtm,
                pePct,
                pricePct,
                drawdownFromHigh,
                vsMa250,
                cagr3,
                cagr5,
                maxDd3,
                recovered,
                card.scaleYi(),
                card.amountYi(),
                earnings
        ));

        Set<String> gaps = new LinkedHashSet<>();
        if (isCommodity) {
            gaps.add("商品/固收类 ETF 不适用股票 PE 估值与 A 股成分股财报口径");
        } else {
            if (pePct == null) {
                gaps.add("缺同口径历史 PE 分位（当前仅可参考价格历史位置，不等同于估值便宜）");
            }
            if (card.qdii() || "OVERSEAS_CORE".equals(assessment.role())) {
                gaps.add("海外/跨境指数不适用 A 股成分股财报，长期质量依据长周期价格年化、回撤修复与折溢价核验");
            } else if (earnings == null || "UNCONFIRMED".equals(earnings.state())) {
                gaps.add(earnings != null && earnings.note() != null && !earnings.note().isBlank()
                        ? earnings.note()
                        : "成分股可比财报覆盖不足，盈利趋势尚未确认");
            }
        }
        if (cagr3 == null) {
            gaps.add("本地长周期日线不足 3 年，3 年年化与回撤修复暂留空");
        } else if (cagr5 == null) {
            gaps.add("本地长周期日线不足 5 年，5 年年化暂留空");
        }
        if (flowPersistence == null || flowPersistence.etfNetFlow5dYi() == null) {
            gaps.add("交易所官方近 5 日 ETF 份额净申赎样本尚不完整");
        }

        String metricBasis = q == null || q.metricBasis() == null
                ? (pePct != null ? MarketPulseDTO.METRIC_BASIS_PE
                        : (pricePct != null ? MarketPulseDTO.METRIC_BASIS_PRICE_1Y : MarketPulseDTO.METRIC_BASIS_NONE))
                : q.metricBasis();
        boolean isPriceOnlyLow = MarketPulseDTO.METRIC_BASIS_PRICE_1Y.equals(metricBasis)
                && q != null && "LOW".equals(q.priceZone());
        boolean isPeLow = MarketPulseDTO.METRIC_BASIS_PE.equals(metricBasis)
                && q != null && "UNDERVALUED".equals(q.valuationZone());
        boolean isHighValuation = (q != null && ("OVERVALUED".equals(q.valuationZone()) || "HIGH".equals(q.priceZone())))
                || EtfScreeningRules.Stage.HIGH_TRIM.key().equals(assessment.stage());
        boolean isSunsetOrWeak = EtfScreeningRules.Stage.CAUTION_SUNSET.key().equals(assessment.stage())
                || assessment.sunsetFlag();
        boolean earningsSupported = earnings != null && earnings.supported() && !earnings.sustainedContraction();
        boolean earningsWeak = earnings != null && ("WEAK_OR_MIXED".equals(earnings.state()) || earnings.sustainedContraction());
        boolean overseas = card.qdii() || "OVERSEAS_CORE".equals(assessment.role());

        String diagnosisCode;
        String diagnosisLabel;
        if (EtfScreeningRules.Stage.TURNAROUND_WATCH.key().equals(assessment.stage())) {
            diagnosisCode = DIAG_TURNAROUND_WATCH;
            diagnosisLabel = "底部拐点观察（成长主线盈利已现支撑）";
        } else if (isSunsetOrWeak || (isPeLow && earningsWeak)) {
            diagnosisCode = DIAG_UNDERVALUED_DETERIORATING;
            diagnosisLabel = (isPeLow || isPriceOnlyLow) ? "低位但基本面走弱 · 防价值陷阱" : "长期走弱 / 盈利收缩警示";
        } else if (isHighValuation) {
            diagnosisCode = DIAG_GROWTH_EXPENSIVE;
            diagnosisLabel = MarketPulseDTO.SIGNAL_BULLISH.equals(card.signal())
                    ? "短期催化/成长较强但估值偏高"
                    : "估值或价格处于历史高位区";
        } else if (isPriceOnlyLow) {
            diagnosisCode = DIAG_PRICE_LOW_NO_PE;
            diagnosisLabel = "价格低位 · 估值证据不足（缺PE）";
        } else if (EtfScreeningRules.Stage.LOW_PICK.key().equals(assessment.stage())
                || (isPeLow && (earningsSupported || overseas))) {
            diagnosisCode = DIAG_UNDERVALUED_IMPROVING;
            diagnosisLabel = overseas ? "估值低位 · 长期趋势稳健（海外口径）" : "低估且基本面有支撑";
        } else if (isPeLow && !overseas && (earnings == null || "UNCONFIRMED".equals(earnings.state()))) {
            diagnosisCode = DIAG_LONG_TERM_UNVERIFIED;
            diagnosisLabel = "估值偏低 · 成分股盈利待核验";
        } else if (EtfScreeningRules.Stage.INSUFFICIENT.key().equals(assessment.stage()) || cagr3 == null) {
            diagnosisCode = DIAG_LONG_TERM_UNVERIFIED;
            diagnosisLabel = "长期成长逻辑待数据验证";
        } else {
            diagnosisCode = DIAG_NEUTRAL_OBSERVE;
            diagnosisLabel = "中性区间 · 长期均衡观察";
        }

        String alignmentCode;
        String alignmentLabel;
        boolean shortBull = MarketPulseDTO.SIGNAL_BULLISH.equals(card.signal())
                || (flowPersistence != null && SectorMoneyFlowDTO.PERSISTENCE_STRONG_SUSTAINED.equals(flowPersistence.persistenceCode()));
        boolean shortBear = MarketPulseDTO.SIGNAL_BEARISH.equals(card.signal())
                || (flowPersistence != null && SectorMoneyFlowDTO.PERSISTENCE_SUSTAINED_OUTFLOW.equals(flowPersistence.persistenceCode()));

        if (DIAG_UNDERVALUED_DETERIORATING.equals(diagnosisCode)) {
            alignmentCode = ALIGN_TRAP_ALERT;
            alignmentLabel = "防价值陷阱警示";
        } else if ((DIAG_UNDERVALUED_IMPROVING.equals(diagnosisCode) || DIAG_TURNAROUND_WATCH.equals(diagnosisCode)) && shortBull) {
            alignmentCode = ALIGN_RESONANCE_BULL;
            alignmentLabel = "长短共振（长期质量+短期催化）";
        } else if (DIAG_GROWTH_EXPENSIVE.equals(diagnosisCode) && shortBull) {
            alignmentCode = ALIGN_SHORT_HOT_LONG_HIGH;
            alignmentLabel = "短期催化强 · 但长线估值偏高";
        } else if (DIAG_UNDERVALUED_IMPROVING.equals(diagnosisCode) && shortBear) {
            alignmentCode = ALIGN_LONG_LOW_SHORT_COLD;
            alignmentLabel = "长线低估 · 短期情绪/资金偏冷";
        } else {
            alignmentCode = ALIGN_MIXED;
            alignmentLabel = "长短信号均衡 / 待进一步验证";
        }

        String longTermSummary = buildLongTermSummary(assessment, earnings, cagr3, cagr5, maxDd3, recovered, overseas, isCommodity);
        String valuationSummary = buildValuationSummary(q, metricBasis, peTtm, pePct, pricePct, isCommodity);
        String catalystSummary = buildCatalystSummary(card, flowPersistence);

        String earningsState = isCommodity
                ? "NOT_APPLICABLE_COMMODITY"
                : (overseas ? "NOT_APPLICABLE_OVERSEAS"
                        : (earnings == null ? "UNCONFIRMED" : earnings.state()));

        return new ResearchEvidenceView(
                assessment.stage(),
                assessment.stageLabel(),
                assessment.role(),
                assessment.roleLabel(),
                diagnosisCode,
                diagnosisLabel,
                alignmentCode,
                alignmentLabel,
                longTermSummary,
                valuationSummary,
                catalystSummary,
                earningsState,
                earnings == null ? null : scale1(earnings.revenueYoy()),
                earnings == null ? null : scale1(earnings.profitYoy()),
                earnings == null ? null : scale1(earnings.weightedRoe()),
                earnings == null ? null : scale1(earnings.knownWeight()),
                scale1(cagr3),
                scale1(cagr5),
                scale1(maxDd3),
                recovered,
                assessment.highlights(),
                assessment.risks(),
                List.copyOf(gaps)
        );
    }

    private static String resolveScreeningCategory(EtfPulseCard card, IndexFundPool.Fund poolFund) {
        if (poolFund != null && poolFund.category() != null && !poolFund.category().isBlank()) {
            return poolFund.category();
        }
        if (card.qdii() || MarketPulseRuleEngine.CAT_OVERSEAS_GOLD.equals(card.category())) {
            return "overseas";
        }
        if (MarketPulseRuleEngine.CAT_DIVIDEND.equals(card.category())) {
            return "strategy";
        }
        if (MarketPulseRuleEngine.CAT_TECH.equals(card.category())) {
            return "theme";
        }
        if (MarketPulseRuleEngine.CAT_BROAD.equals(card.category())) {
            return "broad";
        }
        return "sector";
    }

    private static String buildLongTermSummary(
            EtfScreeningRules.EtfAssessment assessment,
            EtfResearch.Earnings earnings,
            BigDecimal cagr3,
            BigDecimal cagr5,
            BigDecimal maxDd3,
            Boolean recovered,
            boolean overseas,
            boolean isCommodity) {
        List<String> parts = new ArrayList<>();
        parts.add("六态定位：" + assessment.stageLabel());
        if (cagr3 != null) {
            StringBuilder sb = new StringBuilder("近3年年化 ").append(fmtSignedPct(cagr3));
            if (cagr5 != null) sb.append(" / 近5年 ").append(fmtSignedPct(cagr5));
            if (maxDd3 != null) {
                sb.append("，最大回撤 ").append(scale1(maxDd3)).append("%");
                if (Boolean.TRUE.equals(recovered)) sb.append("（已修复）");
                else if (Boolean.FALSE.equals(recovered)) sb.append("（未完全修复）");
            }
            parts.add(sb.toString());
        } else {
            parts.add("长周期日线不足3年");
        }
        if (!isCommodity && !overseas) {
            if (earnings != null && !"UNCONFIRMED".equals(earnings.state())) {
                StringBuilder eb = new StringBuilder("成分股盈利");
                eb.append(earnings.supported() ? "有支撑" : "分化走弱");
                if (earnings.revenueYoy() != null) eb.append("（营收").append(fmtSignedPct(earnings.revenueYoy()));
                if (earnings.profitYoy() != null) eb.append(" / 净利").append(fmtSignedPct(earnings.profitYoy()));
                if (earnings.weightedRoe() != null) eb.append(" / ROE ").append(scale1(earnings.weightedRoe())).append("%");
                if (earnings.revenueYoy() != null || earnings.profitYoy() != null || earnings.weightedRoe() != null) eb.append("）");
                parts.add(eb.toString());
            } else {
                parts.add("成分股可比财报待补齐");
            }
        }
        return String.join(" · ", parts);
    }

    private static String buildValuationSummary(
            ValuationQuadrantView q,
            String metricBasis,
            BigDecimal peTtm,
            BigDecimal pePct,
            BigDecimal pricePct,
            boolean isCommodity) {
        if (isCommodity) {
            return pricePct != null
                    ? "非权益资产无PE口径，近1年价格分位 " + scale1(pricePct) + "%"
                    : "非权益资产无PE口径，近1年价格位置待补齐";
        }
        if (MarketPulseDTO.METRIC_BASIS_PE.equals(metricBasis) && pePct != null) {
            StringBuilder sb = new StringBuilder("PE历史分位 ").append(scale1(pePct)).append("%");
            if (peTtm != null) sb.append("（PE ").append(peTtm.setScale(1, RoundingMode.HALF_UP)).append("）");
            if (q != null && q.valuationSource() != null && !q.valuationSource().isBlank()) {
                sb.append(" · ").append(q.valuationSource());
            }
            if (pricePct != null) sb.append("；近1年价格分位 ").append(scale1(pricePct)).append("%");
            return sb.toString();
        }
        if (pricePct != null) {
            return "缺同口径PE分位，仅近1年价格分位 " + scale1(pricePct) + "%（价格低位不等同于估值便宜）";
        }
        return "PE估值分位与近1年价格分位均暂缺";
    }

    private static String buildCatalystSummary(EtfPulseCard card, FlowPersistenceView flow) {
        List<String> parts = new ArrayList<>();
        parts.add("当日消息面：" + card.signalLabel() + "（" + (card.news() == null ? 0 : card.news().size()) + "条关联）");
        if (flow != null) {
            if (flow.persistenceLabel() != null && !flow.persistenceLabel().isBlank()) {
                parts.add("资金持续性：" + flow.persistenceLabel());
            }
            if (flow.leaderName() != null && flow.leaderSyncLabel() != null && !"UNAVAILABLE".equals(flow.leaderSyncCode())) {
                parts.add(flow.leaderName() + "（" + flow.leaderSyncLabel() + "）");
            }
        }
        return String.join(" · ", parts);
    }

    private static String stripMarketPrefix(String sym) {
        if (sym == null || sym.isBlank()) return null;
        String clean = sym.trim().toLowerCase();
        if (clean.matches("^(sh|sz|bj)[0-9]{6}$")) {
            return clean.substring(2);
        }
        return clean.matches("^[0-9]{6}$") ? clean : null;
    }

    private static BigDecimal scale1(BigDecimal v) {
        return v == null ? null : v.setScale(1, RoundingMode.HALF_UP);
    }

    private static String fmtSignedPct(BigDecimal v) {
        if (v == null) return "--";
        BigDecimal s = v.setScale(1, RoundingMode.HALF_UP);
        return (s.signum() > 0 ? "+" : "") + s.toPlainString() + "%";
    }

    private static String fmtSignedYi(BigDecimal v) {
        if (v == null) return "--";
        BigDecimal s = v.setScale(1, RoundingMode.HALF_UP);
        return (s.signum() > 0 ? "+" : "") + s.toPlainString() + "亿";
    }
}

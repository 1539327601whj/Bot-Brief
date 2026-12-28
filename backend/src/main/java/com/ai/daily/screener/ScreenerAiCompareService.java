package com.ai.daily.screener;

import com.ai.daily.newsradar.NewsRadarRepository;
import com.ai.daily.newsradar.NewsRadarRepository.StoredNewsRow;
import com.ai.daily.newsradar.NewsRadarRuleEngine;
import com.ai.daily.service.AiClientService;
import com.ai.daily.service.AiClientService.AiMessage;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 「低估精选」一键 DeepSeek 前 8 只候选横向排雷对比服务（ADR-029）。
 *
 * <p>零外部行情外呼：直接融合页面已算出的多期财报质量指标（3年CAGR、现金流净利比、商誉/应收占比、估值分位）
 * 与本地 {@code market_news_item} 近 7 天实时多源新闻库，输出客观的优缺点对照与排雷清单；
 * Demo 账号或 DeepSeek 不可用时自动降级为确定性规则版横向排雷报告。
 */
@Slf4j
@Service
public class ScreenerAiCompareService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final int MAX_CANDIDATES = 8;

    public static final String DISCLAIMER =
            "免责声明：本横向排雷对比基于当前筛选快照的公开历史财务指标与本地多源快讯客观归纳，仅供投研复核参考，不构成任何证券买卖建议或收益承诺。";

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CompareCandidate(
            String code,
            String name,
            String industry,
            String bucket,
            Double price,
            Double peTtm,
            Double pb,
            Double pePercentile,
            Double pricePercentile,
            Double roe,
            Double revenueGrowth,
            Double profitGrowth,
            Double debtRatio,
            Double dividendYield,
            Double prospectScore,
            String prospectLabel,
            Double revenueCagr3y,
            Double profitCagr3y,
            Double ocfToNetProfit,
            Double goodwillRatio,
            Double receivableRatio,
            List<String> highlights,
            List<String> warnings,
            String assetType,
            Double scaleYi,
            Double amountYi,
            Double threeYearCagr,
            Double drawdownFromHigh,
            String roleLabel,
            String stageLabel
    ) {
        /** 兼容既有 23 参构造器（历史单测零修改）。 */
        public CompareCandidate(
                String code, String name, String industry, String bucket,
                Double price, Double peTtm, Double pb, Double pePercentile, Double pricePercentile,
                Double roe, Double revenueGrowth, Double profitGrowth, Double debtRatio, Double dividendYield,
                Double prospectScore, String prospectLabel, Double revenueCagr3y, Double profitCagr3y,
                Double ocfToNetProfit, Double goodwillRatio, Double receivableRatio,
                List<String> highlights, List<String> warnings) {
            this(code, name, industry, bucket, price, peTtm, pb, pePercentile, pricePercentile,
                    roe, revenueGrowth, profitGrowth, debtRatio, dividendYield, prospectScore, prospectLabel,
                    revenueCagr3y, profitCagr3y, ocfToNetProfit, goodwillRatio, receivableRatio,
                    highlights, warnings, null, null, null, null, null, null, null);
        }

        public boolean isEtf() {
            return "ETF".equalsIgnoreCase(assetType) || "ETF".equalsIgnoreCase(bucket);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CompareRequest(
            String scopeLabel,
            List<CompareCandidate> candidates
    ) {}

    public record CandidateBrief(
            String code,
            String name,
            String industry,
            String bucketLabel,
            String valuationTag,
            String growthTag,
            String qualityTag,
            int recentNewsCount,
            String recentNewsHeadline,
            List<String> redFlags
    ) {}

    public record CompareResponse(
            String scopeLabel,
            int candidateCount,
            boolean aiGenerated,
            int newsMatchedCount,
            List<CandidateBrief> briefs,
            String markdown,
            String generatedAt,
            String disclaimer
    ) {}

    @Nullable
    private final AiClientService aiClientService;
    @Nullable
    private final NewsRadarRepository newsRadarRepository;
    private final int aiTimeoutMs;

    @Autowired
    public ScreenerAiCompareService(
            @Nullable AiClientService aiClientService,
            @Nullable NewsRadarRepository newsRadarRepository,
            @Value("${screener.ai-compare.timeout-ms:45000}") int aiTimeoutMs) {
        this.aiClientService = aiClientService;
        this.newsRadarRepository = newsRadarRepository;
        this.aiTimeoutMs = Math.max(8_000, aiTimeoutMs);
    }

    public CompareResponse compareTopCandidates(CompareRequest request, boolean demoReadOnly) {
        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        LocalDate today = now.toLocalDate();
        if (request == null || request.candidates() == null || request.candidates().isEmpty()) {
            throw new IllegalArgumentException("请先运行筛选获得候选个股，再发起横向排雷对比");
        }
        String scope = (request.scopeLabel() == null || request.scopeLabel().isBlank())
                ? "低估精选前 " + Math.min(MAX_CANDIDATES, request.candidates().size()) + " 只候选"
                : request.scopeLabel().trim();

        List<CompareCandidate> top = request.candidates().stream()
                .filter(c -> c != null && c.code() != null && !c.code().isBlank())
                .limit(MAX_CANDIDATES)
                .toList();
        if (top.isEmpty()) {
            throw new IllegalArgumentException("候选个股列表为空，无法执行对比");
        }

        // 1. 零外呼融合近 7 天本地多源新闻 + 生成结构化横向速览行
        List<CandidateBrief> briefs = new ArrayList<>(top.size());
        List<List<StoredNewsRow>> newsByCandidate = new ArrayList<>(top.size());
        int totalNewsHits = 0;

        for (CompareCandidate c : top) {
            List<StoredNewsRow> recentNews = loadRecentNews(c, today.minusDays(7));
            newsByCandidate.add(recentNews);
            totalNewsHits += recentNews.size();
            briefs.add(buildBrief(c, recentNews));
        }

        boolean etfMode = top.stream().allMatch(CompareCandidate::isEtf);

        // 2. 非 Demo 账号且配置了 DeepSeek 时调用大模型做深度横向排雷拆解
        if (!demoReadOnly && aiClientService != null) {
            try {
                String sysPrompt = etfMode
                        ? "你是 BriefMind 资深指数 ETF 策略与风险核查助手。请严格基于用户提供的候选 ETF 估值分位、3 年长期趋势、成分股盈利、规模流动性与近 7 天真实多源快讯，输出客观、锐利、可直接辅助复核的中文 Markdown 横向对比报告（约 650–1000 字）。\n"
                        + "硬性要求：\n"
                        + "1. 只引用输入中真实存在的 ETF 名称、代码、数值与新闻事实，严禁编造任何数据或公告，也不跨估值口径直接比较不同指数的原始 PE 绝对值；\n"
                        + "2. 严禁出现「必涨、稳赚、保证收益、目标价、建议满仓、立即买入、推荐股票、上涨概率、下跌概率、翻倍」等违规投资承诺用语；\n"
                        + "3. 请不要使用 Markdown 管道表格（前端已内置对比表），严格按以下三节用清晰的列表输出：\n"
                        + "   ### 一、前 " + top.size() + " 只 ETF 估值位置与趋势强弱横向对照\n"
                        + "   ### 二、成分股盈利、流动性/溢价与近 7 日消息面重点排雷清单\n"
                        + "   ### 三、分层观察与人工核查优先级（区分底仓积累、成长波段观察与暂避/待验证标的）"
                        : "你是 BriefMind 资深基本面排雷与财务质量研究助手。请严格基于用户提供的候选 A 股多期财报指标与近 7 天真实多源快讯，输出客观、锐利、可直接辅助复核的中文 Markdown 报告（约 650–1000 字）。\n"
                        + "硬性要求：\n"
                        + "1. 只引用输入中真实存在的公司名称、代码、财务数值与新闻事实，严禁编造任何数据或公告；\n"
                        + "2. 严禁出现「必涨、稳赚、保证收益、目标价、建议满仓、立即买入、推荐股票、上涨概率、下跌概率、翻倍」等违规投资承诺用语；\n"
                        + "3. 请不要使用 Markdown 管道表格（前端已内置对比表），严格按以下三节用清晰的列表输出：\n"
                        + "   ### 一、前 " + top.size() + " 只候选核心优势与核心分歧速览\n"
                        + "   ### 二、财报质量与近 7 日消息面重点排雷清单（逐一指出低现金流、高商誉/应收、业绩放缓或近期利空新闻）\n"
                        + "   ### 三、分层深度跟踪与人工核实优先级建议（区分稳健质量优先、成长弹性观察与需先核实财报附注的标的）";

                String facts = buildFactsPrompt(scope, top, briefs, newsByCandidate);
                String reply = aiClientService.chat(
                        List.of(new AiMessage("system", sysPrompt), new AiMessage("user", facts)),
                        0.2, 1900, aiTimeoutMs);
                if (reply != null && reply.length() >= 100
                        && !AiClientService.isErrorReply(reply)
                        && !NewsRadarRuleEngine.containsBannedAdviceWord(reply)) {
                    return new CompareResponse(
                            scope, top.size(), true, totalNewsHits,
                            briefs, reply.trim(), TS_FMT.format(now), DISCLAIMER);
                }
            } catch (Exception e) {
                log.warn("低估精选横向 AI 排雷降级纯规则版：{}", e.getMessage());
            }
        }

        String fallbackMd = buildDeterministicFallbackMarkdown(scope, top, briefs, newsByCandidate);
        return new CompareResponse(
                scope, top.size(), false, totalNewsHits,
                briefs, fallbackMd, TS_FMT.format(now), DISCLAIMER);
    }

    private List<StoredNewsRow> loadRecentNews(CompareCandidate c, LocalDate fromDate) {
        if (newsRadarRepository == null || c == null || c.code() == null) return List.of();
        String code = c.code().trim();
        try {
            String canon = c.isEtf() ? NewsRadarRuleEngine.canonicalTargetCode(code, c.name()) : null;
            return newsRadarRepository.queryRecentForCode(canon, code, fromDate, 3);
        } catch (Exception e) {
            log.debug("读取标的 {} 近 7 天资讯跳过：{}", code, e.getMessage());
            return List.of();
        }
    }

    static CandidateBrief buildBrief(CompareCandidate c, List<StoredNewsRow> news) {
        String name = c.name() != null && !c.name().isBlank() ? c.name().trim() : c.code();
        String industry = c.industry() != null && !c.industry().isBlank() ? c.industry().trim() : (c.isEtf() ? "指数ETF" : "行业待核");
        String bucketLabel = c.isEtf()
                ? (c.roleLabel() != null && !c.roleLabel().isBlank() ? c.roleLabel() : "ETF策略")
                : ("GROWTH".equalsIgnoreCase(c.bucket()) ? "低估成长" : "稳健低估");

        String valTag = c.isEtf()
                ? String.format(Locale.ROOT, "PE分位 %s / 1年价位 %s",
                        c.pePercentile() != null ? Math.round(c.pePercentile()) + "%" : "—",
                        c.pricePercentile() != null ? Math.round(c.pricePercentile()) + "%" : "—")
                : String.format(Locale.ROOT, "PE %s%s",
                        fmtNum(c.peTtm(), 1),
                        c.pePercentile() != null ? "（" + Math.round(c.pePercentile()) + "%分位）" : "");
        String growthTag = c.isEtf()
                ? String.format(Locale.ROOT, "3年年化 %s · 规模 %s亿",
                        fmtSignedPct(c.threeYearCagr()),
                        c.scaleYi() != null ? fmtNum(c.scaleYi(), 1) : "—")
                : String.format(Locale.ROOT, "营收 %s / 净利 %s",
                        fmtSignedPct(c.revenueGrowth()), fmtSignedPct(c.profitGrowth()));

        List<String> flags = new ArrayList<>();
        if (c.isEtf()) {
            if (c.scaleYi() != null && c.scaleYi() < 2.0) {
                flags.add("规模偏小(" + fmtNum(c.scaleYi(), 1) + "亿)");
            }
            if (c.amountYi() != null && c.amountYi() < 0.1) {
                flags.add("日成交清淡(" + fmtNum(c.amountYi(), 2) + "亿)");
            }
            if (c.threeYearCagr() != null && c.threeYearCagr() < -5.0) {
                flags.add("3年年化走弱(" + fmtSignedPct(c.threeYearCagr()) + ")");
            }
        } else {
            if (c.ocfToNetProfit() != null && c.ocfToNetProfit() < 0.7) {
                flags.add("现金流偏弱(OCF/净利 " + fmtNum(c.ocfToNetProfit(), 2) + ")");
            }
            if (c.goodwillRatio() != null && c.goodwillRatio() >= 15.0) {
                flags.add("商誉占净资产偏高(" + fmtNum(c.goodwillRatio(), 1) + "%)");
            }
            if (c.receivableRatio() != null && c.receivableRatio() >= 25.0) {
                flags.add("应收占比偏高(" + fmtNum(c.receivableRatio(), 1) + "%)");
            }
            if (c.debtRatio() != null && c.debtRatio() >= 60.0) {
                flags.add("资产负债率偏高(" + fmtNum(c.debtRatio(), 1) + "%)");
            }
            if (c.profitCagr3y() != null && c.profitCagr3y() < 0) {
                flags.add("3年净利CAGR为负(" + fmtNum(c.profitCagr3y(), 1) + "%)");
            }
        }
        if (c.warnings() != null) {
            for (String w : c.warnings()) {
                if (w != null && !w.isBlank() && flags.size() < 4) {
                    flags.add(w.length() > 28 ? w.substring(0, 28) + "…" : w);
                }
            }
        }
        boolean hasBearishNews = news != null && news.stream()
                .anyMatch(r -> r.news() != null && "BEARISH".equals(r.news().polarity()));
        if (hasBearishNews) {
            flags.add("近7日命中偏空快讯");
        }

        String qualityTag = flags.isEmpty()
                ? (c.isEtf() ? "规则排雷较健康" : "财报指标较健康")
                : ("需核查 " + flags.size() + " 项风险");

        String headline = (news != null && !news.isEmpty() && news.get(0).news() != null)
                ? ("[" + news.get(0).news().polarityLabel() + "] " + news.get(0).news().title())
                : (c.isEtf() ? "近7日无直接赛道快讯" : "近7日无直接个股快讯");

        return new CandidateBrief(
                c.code(), name, industry, bucketLabel,
                valTag, growthTag, qualityTag,
                news == null ? 0 : news.size(),
                headline, flags);
    }

    private static String buildFactsPrompt(
            String scope,
            List<CompareCandidate> top,
            List<CandidateBrief> briefs,
            List<List<StoredNewsRow>> newsByCandidate) {
        StringBuilder sb = new StringBuilder();
        sb.append("【对比范围】").append(scope).append("（共 ").append(top.size()).append(" 只）\n\n");
        for (int i = 0; i < top.size(); i++) {
            CompareCandidate c = top.get(i);
            CandidateBrief b = briefs.get(i);
            List<StoredNewsRow> news = newsByCandidate.get(i);
            sb.append(i + 1).append(". ").append(b.name()).append("（").append(c.code()).append(" · ")
                    .append(b.industry()).append(" · ").append(b.bucketLabel()).append("）\n");
            sb.append("   - 估值与位置：股价 ").append(fmtNum(c.price(), 2))
                    .append("，PE(TTM) ").append(fmtNum(c.peTtm(), 1))
                    .append("，PB ").append(fmtNum(c.pb(), 2))
                    .append("，PE历史分位 ").append(c.pePercentile() != null ? fmtNum(c.pePercentile(), 0) + "%" : "缺失")
                    .append("，年价格分位 ").append(c.pricePercentile() != null ? fmtNum(c.pricePercentile(), 0) + "%" : "缺失")
                    .append("，股息率 ").append(c.dividendYield() != null ? fmtNum(c.dividendYield(), 2) + "%" : "缺失").append("\n");
            sb.append("   - 盈利与成长：ROE ").append(fmtNum(c.roe(), 1)).append("%")
                    .append("，营收同比 ").append(fmtSignedPct(c.revenueGrowth()))
                    .append("，净利同比 ").append(fmtSignedPct(c.profitGrowth()))
                    .append("，3年营收CAGR ").append(fmtSignedPct(c.revenueCagr3y()))
                    .append("，3年净利CAGR ").append(fmtSignedPct(c.profitCagr3y())).append("\n");
            sb.append("   - 财务质量：资产负债率 ").append(c.debtRatio() != null ? fmtNum(c.debtRatio(), 1) + "%" : "缺失")
                    .append("，OCF/净利 ").append(fmtNum(c.ocfToNetProfit(), 2))
                    .append("，商誉/净资产 ").append(c.goodwillRatio() != null ? fmtNum(c.goodwillRatio(), 1) + "%" : "缺失")
                    .append("，应收占比 ").append(c.receivableRatio() != null ? fmtNum(c.receivableRatio(), 1) + "%" : "缺失")
                    .append("，前景评估 ").append(c.prospectLabel() != null ? c.prospectLabel() : "未评估")
                    .append(c.prospectScore() != null ? "(" + fmtNum(c.prospectScore(), 0) + "分)" : "").append("\n");
            if (!b.redFlags().isEmpty()) {
                sb.append("   - 规则预警：").append(String.join("；", b.redFlags())).append("\n");
            }
            if (c.highlights() != null && !c.highlights().isEmpty()) {
                sb.append("   - 亮点：").append(String.join("；", c.highlights().stream().limit(2).toList())).append("\n");
            }
            if (!news.isEmpty()) {
                sb.append("   - 近 7 天实时多源新闻（").append(news.size()).append(" 条）：");
                for (StoredNewsRow r : news) {
                    if (r.news() == null) continue;
                    sb.append("[").append(r.news().publishDate()).append(" ").append(r.news().polarityLabel())
                            .append("] ").append(r.news().title()).append("；");
                }
                sb.append("\n");
            } else {
                sb.append("   - 近 7 天实时多源新闻：暂无直接提及该股的快讯\n");
            }
        }
        return sb.toString();
    }

    static String buildDeterministicFallbackMarkdown(
            String scope,
            List<CompareCandidate> top,
            List<CandidateBrief> briefs,
            List<List<StoredNewsRow>> newsByCandidate) {
        StringBuilder md = new StringBuilder();
        md.append("### 一、").append(scope).append("核心亮点与特征速览\n\n");
        for (int i = 0; i < top.size(); i++) {
            CompareCandidate c = top.get(i);
            CandidateBrief b = briefs.get(i);
            md.append("- **").append(b.name()).append("（").append(c.code()).append(" · ").append(b.industry()).append("）**：")
                    .append(b.bucketLabel()).append("，").append(b.valuationTag()).append("，").append(b.growthTag());
            if (c.roe() != null) {
                md.append("，ROE ").append(fmtNum(c.roe(), 1)).append("%");
            }
            if (c.prospectLabel() != null) {
                md.append("，前景标签「").append(c.prospectLabel()).append("」");
            }
            md.append("。\n");
        }

        md.append("\n### 二、财报质量与近 7 日消息面排雷风险点\n\n");
        int flagged = 0;
        for (int i = 0; i < briefs.size(); i++) {
            CandidateBrief b = briefs.get(i);
            if (!b.redFlags().isEmpty() || b.recentNewsCount() > 0) {
                flagged++;
                md.append("- **").append(b.name()).append("（").append(b.code()).append("）**：");
                if (!b.redFlags().isEmpty()) {
                    md.append("风险点——").append(String.join("；", b.redFlags())).append("。");
                } else {
                    md.append("财务质量硬规则未触发红旗。");
                }
                if (b.recentNewsCount() > 0) {
                    md.append(" 近 7 日命中 ").append(b.recentNewsCount()).append(" 条快讯，代表条：")
                            .append(b.recentNewsHeadline()).append("。");
                }
                md.append("\n");
            }
        }
        if (flagged == 0) {
            md.append("- 本批候选在现金流、商誉/应收、负债率及近 7 日快讯维度均未触发显著硬红旗，仍建议人工核查最新财报附注与行业景气度。\n");
        }

        md.append("\n### 三、分层深度跟踪与人工核实优先级建议\n\n");
        List<String> cleanNames = briefs.stream()
                .filter(b -> b.redFlags().isEmpty())
                .map(b -> b.name() + "(" + b.code() + ")")
                .toList();
        List<String> verifyNames = briefs.stream()
                .filter(b -> !b.redFlags().isEmpty())
                .map(b -> b.name() + "(" + b.code() + ")")
                .toList();
        if (!cleanNames.isEmpty()) {
            md.append("- **优先深入调研（财务红旗较少）**：").append(String.join("、", cleanNames))
                    .append("，建议结合「代码查询」核查近 3 年盈利增速持续性与估值所处历史区间。\n");
        }
        if (!verifyNames.isEmpty()) {
            md.append("- **先核查财报附注与新闻（存在待验证风险项）**：").append(String.join("、", verifyNames))
                    .append("，请重点核验应收账款回款周期、商誉减值测试及近 7 日相关公告。\n");
        }
        return md.toString();
    }

    private static String fmtNum(Double v, int digits) {
        if (v == null || v.isNaN() || v.isInfinite()) return "—";
        return String.format(Locale.ROOT, "%." + digits + "f", v);
    }

    private static String fmtSignedPct(Double v) {
        if (v == null || v.isNaN() || v.isInfinite()) return "—";
        return (v >= 0 ? "+" : "") + String.format(Locale.ROOT, "%.1f%%", v);
    }
}

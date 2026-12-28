package com.ai.daily.newsradar;

import com.ai.daily.newsradar.NewsRadarDTO.AiRefineResponse;
import com.ai.daily.newsradar.NewsRadarDTO.ImpactTarget;
import com.ai.daily.newsradar.NewsRadarRepository.StoredNewsRow;
import com.ai.daily.newsradar.NewsRadarRuleEngine.AnalyzedNews;
import com.ai.daily.newsradar.NewsRadarRuleEngine.TargetSpec;
import com.ai.daily.service.AiClientService;
import com.ai.daily.service.AiClientService.AiMessage;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * L1 / 标红重磅新闻 DeepSeek 批量语义精标服务（ADR-027）。
 *
 * <p>只对每日最核心的 L1 / 标红重磅新闻调用 DeepSeek（每日硬上限 40 条，单次最多批量 6 条，费用极低），
 * 解决纯关键词在「预期落地利好出尽」「跨板块一正一反」「复杂政策传导」场景下的局限，并将结构化精标写回
 * {@code market_news_item}（{@code ai_refined = 1}）。
 */
@Slf4j
@Service
public class NewsRadarAiRefiner {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final NewsRadarRepository repository;
    @Nullable
    private final AiClientService aiClientService;
    private final int dailyLimit;
    private final int timeoutMs;
    private final Clock clock;

    private volatile LocalDate quotaDay = LocalDate.now(SHANGHAI);
    private final AtomicInteger usedToday = new AtomicInteger(0);
    private final Object refineLock = new Object();

    @Autowired
    public NewsRadarAiRefiner(
            NewsRadarRepository repository,
            @Nullable AiClientService aiClientService,
            @Value("${news.radar.ai-refine-daily-limit:40}") int dailyLimit,
            @Value("${news.radar.ai-timeout-ms:25000}") int timeoutMs) {
        this.repository = repository;
        this.aiClientService = aiClientService;
        this.dailyLimit = Math.max(5, dailyLimit);
        this.timeoutMs = Math.max(5000, timeoutMs);
        this.clock = Clock.system(SHANGHAI);
    }

    public int dailyLimit() {
        return dailyLimit;
    }

    public int usedTodayCount() {
        resetQuotaIfNewDay();
        int dbUsed = safeCountDbUsed(LocalDate.now(clock));
        return Math.max(usedToday.get(), dbUsed);
    }

    public int remainingQuota() {
        return Math.max(0, dailyLimit - usedTodayCount());
    }

    private int safeCountDbUsed(LocalDate today) {
        try {
            return repository.countAiRefinedOnDate(today);
        } catch (Exception e) {
            return 0;
        }
    }

    /** 批量对最近 24 小时内尚未 AI 精标的重磅新闻执行一次 DeepSeek 精标。 */
    public AiRefineResponse refinePendingBatch(int maxBatch) {
        resetQuotaIfNewDay();
        if (aiClientService == null) {
            return new AiRefineResponse(0, 0, remainingQuota(), "未配置 DeepSeek AI 客户端，继续使用规则引擎");
        }
        synchronized (refineLock) {
            resetQuotaIfNewDay();
            int avail = remainingQuota();
            if (avail <= 0) {
                return new AiRefineResponse(0, 0, 0, "今日 AI 精标配额已用完（明日自动重置）");
            }
            int batchSize = Math.min(Math.max(1, Math.min(6, maxBatch)), avail);
            LocalDateTime now = LocalDateTime.now(clock);
            List<StoredNewsRow> candidates = repository.findUnrefinedHighPriority(now.minusHours(36), batchSize);
            if (candidates.isEmpty()) {
                return new AiRefineResponse(0, 0, remainingQuota(), "近期重磅新闻已全部完成 AI 精标");
            }

            try {
                String reply = aiClientService.chat(
                        List.of(
                                new AiMessage("system", buildSystemPrompt()),
                                new AiMessage("user", buildUserPayload(candidates))),
                        0.15, 1800, timeoutMs);

                if (AiClientService.isErrorReply(reply)) {
                    return new AiRefineResponse(candidates.size(), 0, remainingQuota(),
                            "DeepSeek 暂不可用，保持规则引擎结论（未消耗精标配额）");
                }

                Map<Long, RefinedItem> parsed = parseAiJson(reply);
                int refined = 0;
                for (StoredNewsRow row : candidates) {
                    RefinedItem ref = parsed.get(row.id());
                    if (ref == null || NewsRadarRuleEngine.containsBannedAdviceWord(ref.note())) {
                        // 标记为 ai_refined=2（已尝试跳过），避免每 3 分钟反复重复送审烧额度
                        repository.markAiRefineAttempted(row.id());
                        usedToday.incrementAndGet();
                        continue;
                    }
                    AnalyzedNews orig = row.news();

                    // 当 DeepSeek 显式给出 impacts 数组（含空数组 [] 纠偏规则误贴）时尊重 AI 判定，仅缺字段时回退原规则
                    List<ImpactTarget> finalImpacts = ref.impactsExplicit() ? ref.impacts() : orig.impacts();
                    String pol = normalizePolarity(ref.polarity(), finalImpacts, orig.polarity());
                    String polLabel = polarityLabel(pol);
                    int validHours = normalizeValidityHours(ref.validityHours(), orig.validityHours());
                    LocalDateTime validUntil = orig.publishedAt().plusHours(validHours);
                    String validLabel = validityLabel(validHours);
                    int boostedScore = finalImpacts.isEmpty()
                            ? Math.min(orig.importanceScore(), 62)
                            : Math.min(100, Math.max(orig.importanceScore(), 68) + 6);

                    repository.applyAiRefinement(
                            row.id(), pol, polLabel, ref.note(),
                            validHours, validUntil, validLabel,
                            finalImpacts, boostedScore);
                    refined++;
                    usedToday.incrementAndGet();
                }

                return new AiRefineResponse(
                        candidates.size(),
                        refined,
                        remainingQuota(),
                        refined > 0
                                ? String.format("DeepSeek 已完成 %d 条重磅新闻的精准利好/利空语义精标", refined)
                                : "本批候选无需修正或未通过合规过滤，已标记跳过并保留规则引擎结论");
            } catch (Exception e) {
                log.warn("L1 新闻 DeepSeek 语义精标跳过：{}", e.getMessage());
                return new AiRefineResponse(candidates.size(), 0, remainingQuota(),
                        "AI 精标暂时不可用（" + e.getMessage() + "），保留规则引擎结论");
            }
        }
    }

    private record RefinedItem(
            Long id,
            String polarity,
            int validityHours,
            String note,
            List<ImpactTarget> impacts,
            boolean impactsExplicit
    ) {}

    static Map<Long, RefinedItem> parseAiJson(String rawReply) {
        if (rawReply == null || rawReply.isBlank()) return Map.of();
        int start = rawReply.indexOf('{');
        int end = rawReply.lastIndexOf('}');
        if (start < 0 || end <= start) return Map.of();
        try {
            JsonNode root = MAPPER.readTree(rawReply.substring(start, end + 1));
            JsonNode items = root.path("items");
            if (!items.isArray()) return Map.of();
            Map<Long, RefinedItem> out = new LinkedHashMap<>();
            for (JsonNode n : items) {
                long id = n.path("id").asLong(-1L);
                if (id <= 0) continue;
                String polarity = n.path("polarity").asText("NEUTRAL").trim().toUpperCase(Locale.ROOT);
                int validHours = n.path("validityHours").asInt(24);
                String note = n.path("note").asText("").trim();
                if (note.length() > 240) note = note.substring(0, 239) + "…";

                List<ImpactTarget> impacts = new ArrayList<>();
                JsonNode impArr = n.path("impacts");
                boolean impactsExplicit = impArr.isArray();
                if (impactsExplicit) {
                    for (JsonNode imp : impArr) {
                        String code = imp.path("code").asText("").trim();
                        TargetSpec spec = NewsRadarRuleEngine.findTarget(code);
                        if (spec == null) continue;
                        String dir = imp.path("direction").asText("NEUTRAL").trim().toUpperCase(Locale.ROOT);
                        if (!dir.equals("BULLISH") && !dir.equals("BEARISH")) dir = "NEUTRAL";
                        String dirLabel = "BULLISH".equals(dir) ? "利好" : ("BEARISH".equals(dir) ? "利空" : "相关");
                        String reason = imp.path("reason").asText("").trim();
                        if (reason.isEmpty() || NewsRadarRuleEngine.containsBannedAdviceWord(reason)) {
                            reason = "DeepSeek 识别为对" + spec.name() + "构成" + dirLabel + "影响";
                        }
                        impacts.add(new ImpactTarget(spec.code(), spec.name(), spec.groupLabel(), dir, dirLabel, reason, 95));
                        if (impacts.size() >= 5) break;
                    }
                }
                out.put(id, new RefinedItem(id, polarity, validHours, note, impacts, impactsExplicit));
            }
            return out;
        } catch (Exception e) {
            return Map.of();
        }
    }

    private static String buildSystemPrompt() {
        StringBuilder catalogStr = new StringBuilder();
        for (TargetSpec s : NewsRadarRuleEngine.TARGET_CATALOG) {
            catalogStr.append(s.code()).append("=").append(s.name()).append(", ");
        }
        return "你是资深金融投研新闻分析师。请逐条阅读输入的新闻，精准判断它对哪些中国核心 ETF 构成实质性利好或利空（同一条新闻可以同时利好 A、利空 B，若与A股/海外ETF无实质关系则 impacts 为空数组）。\n"
                + "只输出严格合法 JSON，不要输出 Markdown 代码块或额外解释。\n"
                + "可选 ETF 代码字典（只能从以下 6 位代码中选择）：" + catalogStr + "\n"
                + "输出格式：\n"
                + "{\"items\":[{\"id\":123,\"polarity\":\"BULLISH|BEARISH|MIXED|NEUTRAL\",\"validityHours\":12|24|48|72|168,\"note\":\"一句话客观传导逻辑（25~65字）\",\"impacts\":[{\"code\":\"510300\",\"direction\":\"BULLISH|BEARISH|NEUTRAL\",\"reason\":\"具体传导理由（15~40字）\"}]}]}\n"
                + "纪律：严禁编造事实；严禁出现目标价、必涨、稳赚、保证收益、建议满仓、立即买入、翻倍等违规词汇。";
    }

    private static String buildUserPayload(List<StoredNewsRow> rows) {
        StringBuilder sb = new StringBuilder("待精标重磅新闻列表：\n");
        for (StoredNewsRow r : rows) {
            AnalyzedNews n = r.news();
            String body = n.content().length() > 260 ? n.content().substring(0, 260) + "…" : n.content();
            sb.append("- id=").append(r.id()).append(" | 时间=").append(n.publishedAt())
                    .append(" | 标题=").append(n.title()).append(" | 摘要=").append(body).append("\n");
        }
        return sb.toString();
    }

    private void resetQuotaIfNewDay() {
        LocalDate today = LocalDate.now(clock);
        if (!today.equals(quotaDay)) {
            quotaDay = today;
            usedToday.set(0);
        }
    }

    private static String normalizePolarity(String aiPol, List<ImpactTarget> impacts, String fallback) {
        long bull = impacts.stream().filter(i -> "BULLISH".equals(i.direction())).count();
        long bear = impacts.stream().filter(i -> "BEARISH".equals(i.direction())).count();
        if (bull > 0 && bear > 0) return NewsRadarDTO.POLARITY_MIXED;
        if (bull > 0) return NewsRadarDTO.POLARITY_BULLISH;
        if (bear > 0) return NewsRadarDTO.POLARITY_BEARISH;
        if ("BULLISH".equals(aiPol) || "BEARISH".equals(aiPol) || "MIXED".equals(aiPol) || "NEUTRAL".equals(aiPol)) {
            return aiPol;
        }
        return fallback;
    }

    private static String polarityLabel(String pol) {
        return switch (pol) {
            case NewsRadarDTO.POLARITY_BULLISH -> "利好";
            case NewsRadarDTO.POLARITY_BEARISH -> "利空";
            case NewsRadarDTO.POLARITY_MIXED -> "多空交织";
            default -> "中性";
        };
    }

    private static int normalizeValidityHours(int h, int fallback) {
        if (h == 12 || h == 24 || h == 48 || h == 72 || h == 168) return h;
        if (h >= 120) return 168;
        if (h >= 60) return 72;
        if (h >= 36) return 48;
        if (h >= 18) return 24;
        return fallback > 0 ? fallback : 24;
    }

    private static String validityLabel(int hours) {
        return switch (hours) {
            case 168 -> "AI 判定：政策中期有效（7天）";
            case 72 -> "AI 判定：宏观重磅有效（3天）";
            case 48 -> "AI 判定：数据/行业有效（48h）";
            case 12 -> "AI 判定：短时效快讯（12h）";
            default -> "AI 判定：热点催化有效（24h）";
        };
    }
}

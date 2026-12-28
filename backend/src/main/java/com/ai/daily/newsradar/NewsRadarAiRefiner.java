package com.ai.daily.newsradar;

import com.ai.daily.newsradar.NewsRadarDTO.AiRefineResponse;
import com.ai.daily.newsradar.NewsRadarDTO.ImpactTarget;
import com.ai.daily.newsradar.NewsRadarRepository.StoredNewsRow;
import com.ai.daily.newsradar.NewsRadarRuleEngine.AnalyzedNews;
import com.ai.daily.newsradar.NewsRadarRuleEngine.TargetSpec;
import com.ai.daily.portfolio.PortfolioRepository;
import com.ai.daily.service.AiClientService;
import com.ai.daily.service.AiClientService.AiMessage;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.lang.Nullable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 重磅与持仓新闻 DeepSeek 批量语义精标服务（ADR-027 / 准确率专项升级）。
 *
 * <p>核心升级：
 * <ol>
 *   <li>将每日精标上限提升至 200 条（单批最多 8 条、max_tokens=4096、正文放宽至 650 字），
 *       配合独立 2 分钟定时消费与持仓优先队列，力争让核心精选与持仓相关新闻接近 100% 完成 AI 精标；</li>
 *   <li>Prompt 显式注入 30 只 ETF 的市场底仓属性（A股国产替代 vs 美股海外链 vs 港股 vs 黄金避险）
 *       以及 6 条防反转审校纪律（双重否定/自动生效、预期已计价 Price-in、多事件汇总逐句对齐、分清主次、置信度约束）；</li>
 *   <li>引入 confidence（0~100）硬门槛：低于 65 分的方向判定自动降级为 NEUTRAL（相关），杜绝模棱两可的错标；</li>
 *   <li>用 0→3→4→2 重试状态机替代「一次失败即永久跳过」，API 故障或 JSON 截断不白扣配额；</li>
 *   <li>提供 {@link #refineSpecificRows(List)} 供突发推送哨兵在发消息前对未精标 L1 新闻强制即时精标。</li>
 * </ol>
 */
@Slf4j
@Service
public class NewsRadarAiRefiner {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final ObjectMapper MAPPER = new ObjectMapper();
    static final int MAX_BATCH_SIZE = 8;
    static final int MAX_CONTENT_CHARS = 650;
    static final int AI_MAX_TOKENS = 4096;
    static final int MIN_DIRECTION_CONFIDENCE = 65;

    /** 为易混淆 ETF 显式标注底仓与市场属性，防止国产替代链与海外算力链方向搞反。 */
    private static final Map<String, String> ETF_MARKET_HINTS = Map.ofEntries(
            Map.entry("510300", "A股大盘蓝筹"),
            Map.entry("510050", "A股超大盘央国企权重"),
            Map.entry("510500", "A股中盘制造与成长"),
            Map.entry("512100", "A股中小微盘"),
            Map.entry("159915", "A股创业板成长(新能源/算力/券商)"),
            Map.entry("588000", "A股科创板硬科技/国产替代"),
            Map.entry("512480", "A股国产半导体芯片与设备"),
            Map.entry("562500", "A股人形与工业机器人产业链"),
            Map.entry("515070", "A股人工智能与算力应用"),
            Map.entry("159994", "A股通信光模块与运营商"),
            Map.entry("515030", "A股新能源车与动力电池"),
            Map.entry("512660", "A股国防军工"),
            Map.entry("159206", "A股卫星互联网与商业航天"),
            Map.entry("159672", "A股白酒食品家电等内需消费"),
            Map.entry("159847", "A股医药医疗与创新药"),
            Map.entry("159865", "A股生猪养殖与农业"),
            Map.entry("512000", "A股证券与资本市场"),
            Map.entry("159253", "A股银行与息差"),
            Map.entry("512200", "A股房地产与楼市政策"),
            Map.entry("512890", "A股高股息红利低波防守"),
            Map.entry("515220", "A股煤炭能源"),
            Map.entry("159981", "原油天然气与能源化工"),
            Map.entry("159944", "铜铝稀土锂矿等有色工业金属"),
            Map.entry("512580", "A股光伏风电储能与双碳"),
            Map.entry("159869", "A股游戏版号与网游"),
            Map.entry("512980", "A股传媒影视文旅"),
            Map.entry("518880", "国际现货金价与避险资产"),
            Map.entry("513180", "港股恒生科技互联网(腾讯阿里小米美团)"),
            Map.entry("513050", "美港股中概互联网"),
            Map.entry("513100", "美股纳斯达克科技(英伟达/苹果/微软等海外链)"),
            Map.entry("513500", "美股标普500大盘")
    );

    private final NewsRadarRepository repository;
    @Nullable
    private final AiClientService aiClientService;
    @Nullable
    private final PortfolioRepository portfolioRepository;
    private final int dailyLimit;
    private final int timeoutMs;
    private final boolean schedulerEnabled;
    private final Clock clock;

    private volatile LocalDate quotaDay = LocalDate.now(SHANGHAI);
    private final AtomicInteger usedToday = new AtomicInteger(0);
    private final Object refineLock = new Object();

    @Autowired
    public NewsRadarAiRefiner(
            NewsRadarRepository repository,
            @Nullable AiClientService aiClientService,
            @Nullable PortfolioRepository portfolioRepository,
            @Value("${news.radar.ai-refine-daily-limit:200}") int dailyLimit,
            @Value("${news.radar.ai-timeout-ms:40000}") int timeoutMs,
            @Value("${news.radar.ai-refine-scheduler-enabled:true}") boolean schedulerEnabled) {
        this(repository, aiClientService, portfolioRepository, dailyLimit, timeoutMs,
                schedulerEnabled, Clock.system(SHANGHAI));
    }

    /** 兼容单测与旧构造签名。 */
    NewsRadarAiRefiner(
            NewsRadarRepository repository,
            @Nullable AiClientService aiClientService,
            int dailyLimit,
            int timeoutMs) {
        this(repository, aiClientService, null, dailyLimit, timeoutMs, false, Clock.system(SHANGHAI));
    }

    NewsRadarAiRefiner(
            NewsRadarRepository repository,
            @Nullable AiClientService aiClientService,
            @Nullable PortfolioRepository portfolioRepository,
            int dailyLimit,
            int timeoutMs,
            boolean schedulerEnabled,
            Clock clock) {
        this.repository = repository;
        this.aiClientService = aiClientService;
        this.portfolioRepository = portfolioRepository;
        this.dailyLimit = Math.max(10, dailyLimit);
        this.timeoutMs = Math.max(5000, timeoutMs);
        this.schedulerEnabled = schedulerEnabled;
        this.clock = clock == null ? Clock.system(SHANGHAI) : clock;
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

    /**
     * 独立高频消化待精标队列：白天/夜盘每 2 分钟执行，凌晨 00:00-06:59 自动降频每 10 分钟执行，
     * 保证核心精选与用户持仓命中的高权重资讯尽快达到接近 100% AI 精标覆盖。
     */
    @Scheduled(cron = "${news.radar.ai-refine-cron:45 */2 * * * *}", zone = "Asia/Shanghai")
    public void scheduledDrainPendingQueue() {
        if (!schedulerEnabled || aiClientService == null) return;
        LocalDateTime now = LocalDateTime.now(clock);
        if (now.getHour() < 7 && (now.getMinute() % 10 != 0)) {
            return;
        }
        if (remainingQuota() <= 0) return;
        try {
            AiRefineResponse res = refinePendingBatch(MAX_BATCH_SIZE);
            if (res.refinedCount() > 0) {
                log.info("实时资讯定时 AI 精标队列消费完成：候选 {} 条，精标 {} 条，今日剩余配额 {}",
                        res.candidateCount(), res.refinedCount(), res.remainingDailyQuota());
            }
        } catch (Exception e) {
            log.debug("实时资讯定时 AI 精标消费跳过：{}", e.getMessage());
        }
    }

    /** 批量对最近 36 小时内尚未 AI 精标的高优先级新闻（持仓优先 > 监控词 > L1 > 核心精选）执行 DeepSeek 精标。 */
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
            int batchSize = Math.min(Math.max(1, Math.min(MAX_BATCH_SIZE, maxBatch)), avail);
            LocalDateTime now = LocalDateTime.now(clock);
            Set<String> priorityCodes = loadPriorityHoldingCodes();
            List<StoredNewsRow> candidates = repository.findUnrefinedHighPriority(
                    now.minusHours(36), batchSize, priorityCodes, now.minusMinutes(3));
            if (candidates.isEmpty()) {
                return new AiRefineResponse(0, 0, remainingQuota(), "近期重磅新闻已全部完成 AI 精标");
            }
            return executeRefineOnRows(candidates);
        }
    }

    /**
     * 对指定新闻列表立即执行同步 AI 精标（专供突发推送哨兵在发消息前对未精标 L1 持仓重磅新闻强校验）。
     */
    public AiRefineResponse refineSpecificRows(List<StoredNewsRow> rows) {
        resetQuotaIfNewDay();
        if (aiClientService == null || rows == null || rows.isEmpty()) {
            return new AiRefineResponse(0, 0, remainingQuota(), "无需或无法执行即时精标");
        }
        List<StoredNewsRow> unrefined = rows.stream()
                .filter(r -> r != null && r.id() != null && r.news() != null && !r.news().aiRefined())
                .limit(MAX_BATCH_SIZE)
                .toList();
        if (unrefined.isEmpty()) {
            return new AiRefineResponse(0, 0, remainingQuota(), "目标新闻均已完成 AI 精标");
        }
        synchronized (refineLock) {
            resetQuotaIfNewDay();
            int avail = remainingQuota();
            if (avail <= 0) {
                return new AiRefineResponse(unrefined.size(), 0, 0, "今日 AI 精标配额已用完");
            }
            List<StoredNewsRow> slice = unrefined.size() > avail ? unrefined.subList(0, avail) : unrefined;
            return executeRefineOnRows(slice);
        }
    }

    private AiRefineResponse executeRefineOnRows(List<StoredNewsRow> candidates) {
        try {
            String reply = aiClientService.chat(
                    List.of(
                            new AiMessage("system", buildSystemPrompt()),
                            new AiMessage("user", buildUserPayload(candidates))),
                    0.1, AI_MAX_TOKENS, timeoutMs);

            if (AiClientService.isErrorReply(reply)) {
                return new AiRefineResponse(candidates.size(), 0, remainingQuota(),
                        "DeepSeek 暂不可用，保持规则引擎结论（未消耗精标配额，下轮自动重试）");
            }

            Map<Long, RefinedItem> parsed = parseAiJson(reply);
            if (parsed.isEmpty()) {
                // 整批返回无法解析为合法 JSON（如偶发截断或格式异常）：不白扣配额，仅推进队首 1 条重试态防毒数据卡死队列
                log.warn("AI 精标本批返回无法解析为有效 JSON（候选 {} 条），稍后自动重试", candidates.size());
                repository.markAiRefineRetryOrGiveUp(candidates.get(0).id(), false);
                return new AiRefineResponse(candidates.size(), 0, remainingQuota(),
                        "AI 精标输出格式异常，未消耗配额，将在下一轮自动重试");
            }

            int refined = 0;
            for (StoredNewsRow row : candidates) {
                RefinedItem ref = parsed.get(row.id());
                if (ref == null) {
                    // 单条漏返（可能是输出偏长导致）：走 0->3->4->2 冷却重试，不一次判死刑也不白扣配额
                    repository.markAiRefineRetryOrGiveUp(row.id(), false);
                    continue;
                }
                if (NewsRadarRuleEngine.containsBannedAdviceWord(ref.note())) {
                    repository.markAiRefineRetryOrGiveUp(row.id(), false);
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
                boolean roundup = NewsRadarRuleEngine.isRoundupDigest(orig.title(), orig.content());
                int boostedScore;
                if (finalImpacts.isEmpty()) {
                    boostedScore = Math.min(orig.importanceScore(), 60);
                } else if (roundup) {
                    boostedScore = Math.min(68, Math.max(orig.importanceScore(), 62));
                } else {
                    boostedScore = Math.min(100, Math.max(orig.importanceScore(), 68) + 6);
                }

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
                            : "本批候选未通过校验或漏返，已进入冷却重试队列");
        } catch (Exception e) {
            log.warn("重磅新闻 DeepSeek 语义精标跳过：{}", e.getMessage());
            return new AiRefineResponse(candidates.size(), 0, remainingQuota(),
                    "AI 精标暂时不可用（" + e.getMessage() + "），保留规则引擎结论");
        }
    }

    private Set<String> loadPriorityHoldingCodes() {
        if (portfolioRepository == null) return Set.of();
        try {
            Map<String, String> active = portfolioRepository.findAllActiveHoldingCodeToName();
            if (active == null || active.isEmpty()) return Set.of();
            Set<String> codes = new LinkedHashSet<>();
            for (Map.Entry<String, String> e : active.entrySet()) {
                codes.add(e.getKey());
                String canon = NewsRadarRuleEngine.canonicalTargetCode(e.getKey(), e.getValue());
                if (canon != null && !canon.isBlank()) {
                    codes.add(canon);
                }
            }
            return codes;
        } catch (Exception e) {
            return Set.of();
        }
    }

    record RefinedItem(
            Long id,
            String polarity,
            int validityHours,
            String note,
            List<ImpactTarget> impacts,
            boolean impactsExplicit
    ) {}

    static Map<Long, RefinedItem> parseAiJson(String rawReply) {
        if (rawReply == null || rawReply.isBlank()) return Map.of();
        String cleaned = rawReply.trim()
                .replaceAll("(?s)^```(?:json)?\\s*", "")
                .replaceAll("(?s)\\s*```$", "");
        int start = cleaned.indexOf('{');
        int end = cleaned.lastIndexOf('}');
        if (start < 0 || end <= start) return Map.of();
        try {
            JsonNode root = MAPPER.readTree(cleaned.substring(start, end + 1));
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
                Set<String> seenCodes = new LinkedHashSet<>();
                JsonNode impArr = n.path("impacts");
                boolean impactsExplicit = impArr.isArray();
                if (impactsExplicit) {
                    for (JsonNode imp : impArr) {
                        String code = imp.path("code").asText("").trim();
                        TargetSpec spec = NewsRadarRuleEngine.findTarget(code);
                        if (spec == null || !seenCodes.add(spec.code())) continue;

                        String dir = imp.path("direction").asText("NEUTRAL").trim().toUpperCase(Locale.ROOT);
                        if (!dir.equals("BULLISH") && !dir.equals("BEARISH")) dir = "NEUTRAL";

                        // 置信度硬门槛：模型未传 confidence 时默认 80（兼容旧格式）；低于 65 分强制降级为 NEUTRAL 防错标反方向
                        int confidence = imp.has("confidence") ? imp.path("confidence").asInt(80) : 80;
                        confidence = Math.max(0, Math.min(100, confidence));
                        boolean downgraded = false;
                        if (confidence < MIN_DIRECTION_CONFIDENCE && !"NEUTRAL".equals(dir)) {
                            dir = "NEUTRAL";
                            downgraded = true;
                        }

                        String dirLabel = "BULLISH".equals(dir) ? "利好" : ("BEARISH".equals(dir) ? "利空" : "相关");
                        String reason = imp.path("reason").asText("").trim();
                        if (reason.isEmpty() || NewsRadarRuleEngine.containsBannedAdviceWord(reason)) {
                            reason = "DeepSeek 识别为对" + spec.name() + "构成" + dirLabel + "影响";
                        } else if (downgraded && !reason.contains("置信度") && !reason.contains("观察")) {
                            reason = reason + "（多空不确定性较高，暂作中性观察）";
                        }

                        int relScore;
                        if ("BULLISH".equals(dir) || "BEARISH".equals(dir)) {
                            relScore = Math.max(82, Math.min(98, confidence));
                        } else {
                            relScore = downgraded ? 74 : (confidence >= 70 ? 80 : 74);
                        }
                        impacts.add(new ImpactTarget(spec.code(), spec.name(), spec.groupLabel(), dir, dirLabel, reason, relScore));
                        if (impacts.size() >= 6) break;
                    }
                }
                out.put(id, new RefinedItem(id, polarity, validHours, note, impacts, impactsExplicit));
            }
            return out;
        } catch (Exception e) {
            return Map.of();
        }
    }

    static String buildSystemPrompt() {
        StringBuilder catalogStr = new StringBuilder();
        for (TargetSpec s : NewsRadarRuleEngine.TARGET_CATALOG) {
            String hint = ETF_MARKET_HINTS.get(s.code());
            catalogStr.append(s.code()).append("=").append(s.name());
            if (hint != null) catalogStr.append("(").append(hint).append(")");
            catalogStr.append("; ");
        }
        return "你是资深金融投研新闻分析师。请逐条阅读输入的新闻，精准判断它对哪些中国核心 ETF 构成实质性利好（BULLISH）、利空（BEARISH）或中性相关（NEUTRAL）。同一条新闻可以同时利好 A、利空 B；若与列出的 ETF 无实质关联，impacts 必须返回空数组 []。\n"
                + "只输出严格合法 JSON，不要输出 Markdown 代码块或任何额外解释。\n"
                + "可选 ETF 代码与市场底仓字典（只能从以下 6 位代码中选择）：" + catalogStr + "\n"
                + "【六条防判反铁律】\n"
                + "1. 严审双重否定与法律生效机制：看清否定词（不签署/拒绝/暂缓/取消）以及后半句转折（但/不过/允许自动生效/继续推进）。例如「拒绝签署涉华芯片管制法案但允许其自动生效」实质仍是法案自动生效而非管制取消！对美股海外算力链(513100)与A股国产半导体设备链(512480/588000)的影响须分别判断：若短期供应链情绪承压与国产替代催化相互拉锯，给 NEUTRAL 或低 confidence，严禁盲目单边判反。\n"
                + "2. 严审预期差与利空/利好出尽（Price-in）：若研报或快讯称「已充分计量/计价明年加息」「等待加息落地走出右侧」「走势平稳整理」，绝不能因为正文出现「加息」二字就判利空黄金(518880)或美股(513100/513500)！\n"
                + "3. 多事件汇总/早晚报（如早间要闻汇总、华尔街见闻早餐）必须逐句精准对齐标的：涨的板块标 BULLISH，跌的板块标 BEARISH（例如「恒生科技指数跌2.5%、小米跌近5%」必须给 513180 标 BEARISH，绝不可套用全篇利好！），整体 polarity 标 MIXED。\n"
                + "4. 分清主角与顺带背景：例如标题聚焦铝价逼近目标位，正文仅用海外假日/宏观背景铺垫的，重点映射主角(159944)，不要乱贴无关宽基/海外ETF。\n"
                + "5. 置信度约束与宁缺毋滥：每个 impact 必须给出 confidence（0~100整数）：明确单边实质催化或实盘涨跌给 80~98；间接传导给 65~79；多空抵消、传闻未实锤或把握度不足的给 <65 且 direction 必须设为 NEUTRAL。判中性远好于判反！\n"
                + "6. 严守合规：严禁编造事实；严禁出现目标价、必涨、稳赚、保证收益、建议满仓、立即买入、推荐股票、上涨概率、下跌概率、翻倍、梭哈等违规词。\n"
                + "输出格式：\n"
                + "{\"items\":[{\"id\":123,\"polarity\":\"BULLISH|BEARISH|MIXED|NEUTRAL\",\"validityHours\":12|24|48|72|168,\"note\":\"一句话客观传导逻辑（25~70字）\",\"impacts\":[{\"code\":\"510300\",\"direction\":\"BULLISH|BEARISH|NEUTRAL\",\"confidence\":88,\"reason\":\"具体传导理由（15~40字）\"}]}]}";
    }

    static String buildUserPayload(List<StoredNewsRow> rows) {
        StringBuilder sb = new StringBuilder("待精标重磅新闻列表：\n");
        for (StoredNewsRow r : rows) {
            AnalyzedNews n = r.news();
            String content = n.content() == null ? "" : n.content();
            String body = content.length() > MAX_CONTENT_CHARS
                    ? content.substring(0, MAX_CONTENT_CHARS) + "…" : content;
            boolean roundup = NewsRadarRuleEngine.isRoundupDigest(n.title(), content);
            sb.append("- id=").append(r.id())
                    .append(" | 时间=").append(n.publishedAt())
                    .append(roundup ? " | 类型=多事件汇总(须逐标的拆解)" : "")
                    .append(" | 标题=").append(n.title())
                    .append(" | 正文=").append(body).append("\n");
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
        // 若所有标的方向均因低置信度降级为 NEUTRAL 或无单边标的，整体应回归 NEUTRAL（避免上标红绿箭、下标全灰「相关」自相矛盾）
        if (!impacts.isEmpty()) {
            return NewsRadarDTO.POLARITY_NEUTRAL;
        }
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

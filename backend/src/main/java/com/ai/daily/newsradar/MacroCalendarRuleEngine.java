package com.ai.daily.newsradar;

import com.ai.daily.newsradar.MacroCalendarRepository.StoredCalendarRow;
import com.ai.daily.newsradar.NewsRadarDTO.ImpactTarget;
import com.ai.daily.newsradar.NewsRadarDTO.OccurredCalendarEvent;
import com.ai.daily.newsradar.NewsRadarDTO.RelatedEventNews;
import com.ai.daily.newsradar.NewsRadarDTO.TargetHeatItem;
import com.ai.daily.newsradar.NewsRadarRepository.StoredNewsRow;
import com.ai.daily.newsradar.NewsRadarRuleEngine.AnalyzedNews;
import com.ai.daily.newsradar.NewsRadarRuleEngine.TargetSpec;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 重磅财经日历「事后监督与利好/利空 ETF 研判」纯函数规则引擎（ADR-032）。
 *
 * <p>零网络、零数据库依赖，100% 确定性可单测：
 * <ol>
 *   <li>经济数据（{@code FD}）按实际公布值 vs 预期/前值的宏观传导方向（美通胀/美利率/初请失业金、中国社融/M2/CPI/PPI/PMI/进出口/LPR/外储）判定股市整体利好/利空及具体利好/利空 ETF；</li>
 *   <li>重大事件/会议/财报（{@code FE}）基于已入库三源快讯与落地权威报道提取客观结果，结合 {@link NewsRadarRuleEngine} 跨资产传导规则产出逐只 ETF 利好/利空清单；</li>
 *   <li>若尚未捕获公布值或权威落地佐证，诚实标记 {@code PENDING_RESULT}（持续监督中），严禁凭事前前瞻猜测事件结果。</li>
 * </ol>
 */
public final class MacroCalendarRuleEngine {

    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final DateTimeFormatter HM_FMT = DateTimeFormatter.ofPattern("HH:mm");
    private static final Pattern NUMBER_PATTERN = Pattern.compile("([+-]?\\d+(?:\\.\\d+)?)");

    /** 高度区分性的核心实体词（命中 1 个即具备强相关性）。 */
    private static final List<String> STRONG_ENTITIES = List.of(
            "政治局会议", "中央经济工作会议", "经济工作会议", "国常会", "国务院常务会议",
            "美联储", "FOMC", "沃什", "鲍威尔", "拉加德", "欧央行", "欧洲央行", "日本央行", "英国央行",
            "博通", "英伟达", "黄仁勋", "台积电", "甲骨文", "特斯拉", "苹果", "微软", "谷歌", "亚马逊",
            "Meta", "小米", "百度", "阿里", "腾讯", "华为", "宁德时代", "比亚迪",
            "G20", "二十国集团", "OPEC", "欧佩克", "恒生科技", "恒生指数", "航展",
            "非农", "初请失业", "失业救济", "外汇储备", "社会融资", "社融", "新增人民币贷款",
            "LPR", "MLF", "降准", "政府拨款", "停摆", "关税", "固态锂电池", "固态电池", "AIDC", "液冷",
            "光伏行业", "世贸组织", "IMF", "美联储主席", "国防授权法案", "听证会", "库克"
    );

    /** 明确体现“已发生/已公布/已生效”的权威事实线索词。 */
    private static final List<String> POST_EVENT_CUES = List.of(
            "据新华社", "报道，", "报道称", "召开会议", "会议强调", "会议提出", "会议指出", "会议决定",
            "已于", "正式生效", "开盘生效", "通过", "投票通过", "签署", "启动隔夜", "正式启动",
            "公布", "发布", "显示", "出炉", "创历史新高", "超出预期", "超预期", "不及预期", "低于预期"
    );

    /** 明确体现“纯事前预告”的未来时态词。 */
    private static final List<String> PRE_EVENT_ONLY_CUES = List.of(
            "预计将于", "将于", "拟于", "即将召开", "尚未公布", "若如期", "若到期前", "被市场广泛预期", "是主要看点"
    );

    public record EvidenceNews(
            String title,
            String content,
            String source,
            LocalDateTime publishedAt,
            String url,
            String polarityLabel
    ) {}

    public record EvaluatedOutcome(
            String monitorStatus,
            String resultSummary,
            String resultSource,
            String resultUrl,
            List<RelatedEventNews> relatedNews,
            String stockPolarity,
            String stockPolarityLabel,
            String stockImpactReason,
            List<ImpactTarget> etfImpacts
    ) {}

    private MacroCalendarRuleEngine() {}

    public static String buildEventKey(String wscnId, LocalDateTime eventTime, String title) {
        if (wscnId != null && !wscnId.isBlank()) {
            return "wscn:" + wscnId.trim();
        }
        String raw = (eventTime == null ? "" : eventTime.toLocalDate().toString()) + "|" + (title == null ? "" : title.trim());
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] dig = md.digest(raw.getBytes(StandardCharsets.UTF_8));
            return "evt:" + HexFormat.of().formatHex(dig).substring(0, 20);
        } catch (Exception e) {
            return "evt:" + Integer.toHexString(raw.hashCode());
        }
    }

    public static Double parseNumeric(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String cleaned = raw.replace(",", "").replace("，", "").trim();
        Matcher m = NUMBER_PATTERN.matcher(cleaned);
        if (!m.find()) return null;
        try {
            return Double.parseDouble(m.group(1));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public static String computeSurpriseLabel(String actual, String forecast, String previous) {
        Double act = parseNumeric(actual);
        if (act == null) return null;
        Double fc = parseNumeric(forecast);
        if (fc != null) {
            double diff = act - fc;
            if (Math.abs(diff) <= 1e-6) return "符合预期";
            return diff > 0 ? "高于预期" : "低于预期";
        }
        Double prev = parseNumeric(previous);
        if (prev != null) {
            double diff = act - prev;
            if (Math.abs(diff) <= 1e-6) return "持平前值";
            return diff > 0 ? "高于前值" : "低于前值";
        }
        return "已公布";
    }

    public static boolean isChina(String countryCode, String country) {
        String cid = countryCode == null ? "" : countryCode.trim().toUpperCase(Locale.ROOT);
        String c = country == null ? "" : country;
        return "CN".equals(cid) || "CH".equals(cid) || c.contains("中国");
    }

    public static boolean isUs(String countryCode, String country, String title) {
        String cid = countryCode == null ? "" : countryCode.trim().toUpperCase(Locale.ROOT);
        String c = country == null ? "" : country;
        String t = title == null ? "" : title;
        return "US".equals(cid) || c.contains("美国") || t.contains("美联储") || t.toUpperCase(Locale.ROOT).contains("FOMC");
    }

    /** 事前/事后通用的核心受影响 ETF 代码映射（修正中国 CH 编码并补全科技/军工/新能源/消费等行业日程）。 */
    public static List<String> inferAffectedEtfs(String countryId, String country, String title) {
        Set<String> codes = new LinkedHashSet<>();
        String t = title == null ? "" : title;
        String combined = ((country == null ? "" : country) + " " + t).toUpperCase(Locale.ROOT);
        boolean cn = isChina(countryId, country);
        boolean us = isUs(countryId, country, t);

        if (containsAny(combined, "英伟达", "黄仁勋", "博通", "台积电", "芯片", "半导体", "光刻", "IEDM", "纳米")) {
            codes.addAll(List.of("512480", "515070", "513100", "588000"));
        }
        if (containsAny(combined, "AI", "人工智能", "大模型", "算力", "AIDC", "液冷", "甲骨文")) {
            codes.addAll(List.of("515070", "513100", "159994"));
        }
        if (containsAny(combined, "恒生科技", "恒生指数", "港股", "腾讯", "阿里", "百度", "小米")) {
            codes.addAll(List.of("513180", "513050"));
        }
        if (containsAny(combined, "航展", "国防", "军工", "航天", "卫星")) {
            codes.addAll(List.of("512660", "159206"));
        }
        if (containsAny(combined, "固态", "锂电池", "新能源车", "特斯拉", "比亚迪", "自动驾驶", "CYBERCAB")) {
            codes.add("515030");
        }
        if (containsAny(combined, "光伏", "碳中和", "新能源", "绿电", "风电")) {
            codes.add("512580");
        }
        if (containsAny(combined, "医药", "医疗", "医保", "集采", "创新药")) {
            codes.add("159847");
        }

        if (us && containsAny(combined, "CPI", "PCE", "非农", "利率", "美联储", "FOMC", "失业", "通胀", "拨款", "停摆")) {
            codes.addAll(List.of("518880", "513100", "513500", "513180", "513050"));
        } else if (us) {
            codes.addAll(List.of("513100", "513500", "518880"));
        }

        if (cn) {
            codes.add("510300");
            if (containsAny(combined, "LPR", "降准", "降息", "社融", "社会融资", "M2", "人民币贷款", "政治局", "经济工作会议")) {
                codes.addAll(List.of("512000", "159253", "512200", "159915"));
            }
            if (containsAny(combined, "消费", "零售", "社零", "CPI", "内需")) {
                codes.add("159672");
            }
            if (containsAny(combined, "PMI", "工业", "PPI", "出口", "进口")) {
                codes.add("510500");
            }
            if (containsAny(combined, "地产", "房地产", "房价", "楼市")) {
                codes.add("512200");
            }
            if (containsAny(combined, "外汇储备", "黄金储备", "购金")) {
                codes.add("518880");
            }
        }

        if (containsAny(combined, "峰会", "G20", "关税", "贸易", "制裁", "中东", "冲突", "欧洲央行", "拉加德")) {
            codes.addAll(List.of("510300", "513050", "513180", "518880"));
        }
        if (containsAny(combined, "原油", "OPEC", "欧佩克", "石油")) {
            codes.add("159981");
        }
        if (codes.isEmpty()) {
            codes.add("510300");
            codes.add("518880");
        }
        return codes.stream().limit(5).toList();
    }

    /** 为事件构建用于检索关联新闻的精准关键词组（兼顾本地快讯匹配与外源文章检索）。 */
    public static List<String> extractMatchTerms(String country, String title) {
        Set<String> terms = new LinkedHashSet<>();
        String t = title == null ? "" : title.trim();
        String upper = t.toUpperCase(Locale.ROOT);

        for (String ent : STRONG_ENTITIES) {
            if (upper.contains(ent.toUpperCase(Locale.ROOT))) {
                terms.add(ent);
            }
        }
        // 常见指标简称补充
        for (String ind : List.of("CPI", "PPI", "PCE", "GDP", "PMI", "M2", "利率决议", "利率决策", "政策利率", "出口", "进口", "财报", "销售额", "发布会")) {
            if (upper.contains(ind.toUpperCase(Locale.ROOT))) {
                terms.add(ind);
            }
        }
        if (country != null && !country.isBlank() && !country.equals("全球")) {
            if (country.contains("中国") && !country.contains("香港") && !country.contains("台湾")) {
                terms.add("中国");
            } else if (country.contains("美国")) {
                terms.add("美国");
            } else if (country.contains("欧元区")) {
                terms.add("欧元区");
            } else if (country.contains("日本")) {
                terms.add("日本");
            } else if (country.contains("香港")) {
                terms.add("香港");
            }
        }
        return List.copyOf(terms);
    }

    /** 生成简洁的 2~3 词查询串供华尔街见闻文章检索使用。 */
    public static String buildSearchQuery(String country, String title) {
        List<String> terms = extractMatchTerms(country, title);
        List<String> picked = new ArrayList<>();
        // 优先挑选强实体与关键指标，避免泛国家名排在最前导致噪声
        for (String term : terms) {
            if (List.of("中国", "美国", "欧元区", "日本", "香港").contains(term)) continue;
            picked.add(term);
            if (picked.size() >= 3) break;
        }
        if (picked.size() < 2) {
            for (String term : terms) {
                if (!picked.contains(term)) {
                    picked.add(term);
                    if (picked.size() >= 2) break;
                }
            }
        }
        if (!picked.isEmpty()) {
            return String.join(" ", picked);
        }
        String clean = (title == null ? "" : title)
                .replaceAll("[（(][^）)]*[）)]", " ")
                .replaceAll("\\d+月\\d+日[:：]?", " ")
                .replaceAll("\\s+", " ")
                .trim();
        return clean.length() > 18 ? clean.substring(0, 18) : clean;
    }

    /** 从本地三源快讯库中匹配与该日历事件高度相关的落地佐证快讯（时间窗口 [T-6h, T+48h]）。 */
    public static List<EvidenceNews> matchLocalNews(StoredCalendarRow event, List<StoredNewsRow> candidates) {
        if (event == null || candidates == null || candidates.isEmpty()) return List.of();
        LocalDateTime winStart = event.eventTime().minusHours(6);
        LocalDateTime winEnd = event.eventTime().plusHours(48);
        List<String> terms = extractMatchTerms(event.country(), event.title());
        if (terms.isEmpty()) return List.of();

        Set<String> strongHitsPool = new LinkedHashSet<>();
        for (String s : STRONG_ENTITIES) {
            if (event.title().toUpperCase(Locale.ROOT).contains(s.toUpperCase(Locale.ROOT))) {
                strongHitsPool.add(s.toUpperCase(Locale.ROOT));
            }
        }
        boolean isCnEvent = isChina(event.countryCode(), event.country());
        boolean isUsEvent = isUs(event.countryCode(), event.country(), event.title());

        record Scored(EvidenceNews ev, int score) {}
        List<Scored> matched = new ArrayList<>();

        for (StoredNewsRow row : candidates) {
            AnalyzedNews n = row.news();
            if (n == null || n.publishedAt() == null) continue;
            if (n.publishedAt().isBefore(winStart) || n.publishedAt().isAfter(winEnd)) continue;

            String hayTitle = (n.title() == null ? "" : n.title()).toUpperCase(Locale.ROOT);
            String hayFull = (hayTitle + " " + (n.content() == null ? "" : n.content()).toUpperCase(Locale.ROOT));

            // 国家防串台：美国 CPI 不要错配中国 CPI，反之亦然
            if (event.title().toUpperCase(Locale.ROOT).contains("CPI") || event.title().toUpperCase(Locale.ROOT).contains("PPI")) {
                if (isUsEvent && !hayFull.contains("美国") && !hayFull.contains("美劳工") && !hayFull.contains("美联储")) {
                    continue;
                }
                if (isCnEvent && hayTitle.contains("美国") && !hayTitle.contains("中国")) {
                    continue;
                }
            }

            int score = 0;
            int strongCount = 0;
            int nonCountryHits = 0;
            for (String term : terms) {
                String up = term.toUpperCase(Locale.ROOT);
                boolean inTitle = hayTitle.contains(up);
                boolean inBody = !inTitle && hayFull.contains(up);
                if (!inTitle && !inBody) continue;
                boolean isCountryWord = List.of("中国", "美国", "欧元区", "日本", "香港").contains(term);
                if (!isCountryWord) {
                    nonCountryHits++;
                    score += inTitle ? 25 : 12;
                    if (strongHitsPool.contains(up)) {
                        strongCount++;
                        score += inTitle ? 20 : 10;
                    }
                } else {
                    score += inTitle ? 8 : 4;
                }
            }

            // 至少命中 1 个高区分实体且在标题中，或者命中 >= 2 个非国家主题词
            boolean qualified = (strongCount >= 1 && score >= 40) || (nonCountryHits >= 2 && score >= 38);
            if (!qualified) continue;

            if (n.sourceImportant() || NewsRadarDTO.TIER_L1.equals(n.tier())) score += 8;
            if (!n.publishedAt().isBefore(event.eventTime().minusMinutes(15))) score += 6;

            matched.add(new Scored(new EvidenceNews(
                    n.title(), n.content(), n.source(), n.publishedAt(), n.url(), n.polarityLabel()), score));
        }

        matched.sort(Comparator.comparingInt(Scored::score).reversed()
                .thenComparing(s -> s.ev().publishedAt(), Comparator.reverseOrder()));

        List<EvidenceNews> out = new ArrayList<>();
        Set<String> seenTitles = new LinkedHashSet<>();
        for (Scored s : matched) {
            String key = s.ev().title() == null ? "" : s.ev().title().trim();
            if (seenTitles.add(key)) {
                out.add(s.ev());
                if (out.size() >= 3) break;
            }
        }
        return out;
    }

    /** 判断华尔街见闻日历自带的 foresight 是否已包含事后权威通稿/生效事实（而非纯事前预告）。 */
    public static boolean hasPostEventForesight(String foresight, LocalDateTime eventTime, LocalDateTime now) {
        if (foresight == null || foresight.isBlank() || eventTime == null || now == null) return false;
        if (eventTime.isAfter(now)) return false;
        String clean = stripForesightPrefix(foresight);
        if (clean.length() < 16) return false;

        boolean hasPostCue = false;
        for (String cue : POST_EVENT_CUES) {
            if (clean.contains(cue)) {
                hasPostCue = true;
                break;
            }
        }
        boolean looksPreOnly = false;
        for (String cue : PRE_EVENT_ONLY_CUES) {
            if (clean.contains(cue)) {
                looksPreOnly = true;
                break;
            }
        }
        if (hasPostCue && !looksPreOnly) return true;
        // 明确制度/指数生效日事件（已过生效时点 2 小时以上且文案陈述了已核准实施内容）
        return hasPostCue && (clean.contains("生效") || clean.contains("连续交易") || clean.contains("据新华社"))
                && eventTime.plusHours(2).isBefore(now);
    }

    /** 纯函数执行单条已发生重大事件的「结果提取 + 股市方向 + 具体利好/利空 ETF」综合研判。 */
    public static EvaluatedOutcome evaluateOccurredEvent(
            StoredCalendarRow row,
            List<EvidenceNews> matchedEvidence,
            LocalDateTime now) {
        List<EvidenceNews> evidence = matchedEvidence == null ? List.of() : matchedEvidence;
        List<RelatedEventNews> relatedNews = evidence.stream()
                .limit(3)
                .map(e -> new RelatedEventNews(
                        e.title(),
                        e.source(),
                        e.publishedAt() == null ? "" : e.publishedAt().format(DT_FMT),
                        e.url(),
                        e.polarityLabel() == null ? "中性" : e.polarityLabel()))
                .toList();
        String topUrl = evidence.stream()
                .map(EvidenceNews::url)
                .filter(u -> u != null && !u.isBlank())
                .findFirst()
                .orElse(row.resultUrl());

        boolean hasActual = row.actual() != null && !row.actual().isBlank();
        boolean hasPostForesight = hasPostEventForesight(row.foresight(), row.eventTime(), now);

        // 1. 财经数据（FD）且已拿到实际公布值：优先走高精度宏观指标数值传导规则
        if (hasActual) {
            EvaluatedOutcome macroOutcome = evaluateNumericMacroData(row, evidence, relatedNews, topUrl);
            if (macroOutcome != null) {
                return macroOutcome;
            }
        }

        // 2. 重磅事件（FE）或已有落地佐证快讯/事后通稿
        if (!evidence.isEmpty() || hasPostForesight) {
            return evaluateEventFromEvidence(row, evidence, relatedNews, topUrl, hasPostForesight);
        }

        // 3. 已过预定时间但既无 actual 又无落地佐证：诚实标记持续监督中，不瞎猜！
        String pendingSummary = "FD".equalsIgnoreCase(row.calendarType())
                ? "已过预定公布时间，暂未监测到官方实际公布值或快讯通报，系统将持续自动复核更新。"
                : "已过预定日程时间，暂未监测到权威落地结果报道，系统将持续结合 7×24 快讯自动追踪。";
        return new EvaluatedOutcome(
                MacroCalendarRepository.STATUS_PENDING_RESULT,
                pendingSummary,
                "持续监督中",
                topUrl,
                List.of(),
                NewsRadarDTO.POLARITY_NEUTRAL,
                "待出结果",
                "事件结果尚未正式落地，待捕获实际数据或官方公告后自动更新利好/利空判定。",
                List.of());
    }

    private static EvaluatedOutcome evaluateNumericMacroData(
            StoredCalendarRow row,
            List<EvidenceNews> evidence,
            List<RelatedEventNews> relatedNews,
            String topUrl) {
        Double act = parseNumeric(row.actual());
        Double fc = parseNumeric(row.forecast());
        Double prev = parseNumeric(row.previous());
        String unit = row.unit() == null ? "" : row.unit();
        String surprise = computeSurpriseLabel(row.actual(), row.forecast(), row.previous());

        StringBuilder summary = new StringBuilder();
        summary.append(row.country()).append("「").append(row.title()).append("」实际公布 ")
                .append(row.actual()).append(unit);
        List<String> cmpParts = new ArrayList<>();
        if (row.forecast() != null && !row.forecast().isBlank()) cmpParts.add("预期 " + row.forecast() + unit);
        if (row.previous() != null && !row.previous().isBlank()) cmpParts.add("前值 " + row.previous() + unit);
        if (!cmpParts.isEmpty()) {
            summary.append("（").append(String.join("，", cmpParts));
            if (surprise != null) summary.append("，").append(surprise);
            summary.append("）");
        }
        summary.append("。");
        if (!evidence.isEmpty()) {
            summary.append("关联快讯：").append(evidence.get(0).title());
        }

        String sourceLabel = evidence.isEmpty() ? "华尔街见闻宏观数据" : "华尔街见闻宏观数据 + 多源快讯印证";
        String upper = (row.country() + " " + row.title()).toUpperCase(Locale.ROOT);
        boolean cn = isChina(row.countryCode(), row.country());
        boolean us = isUs(row.countryCode(), row.country(), row.title());

        // 计算相对基准（优先对比预期，无预期则对比前值）
        Double ref = fc != null ? fc : prev;
        double delta = (act != null && ref != null) ? (act - ref) : 0.0;
        boolean aboveRef = act != null && ref != null && delta > 1e-6;
        boolean belowRef = act != null && ref != null && delta < -1e-6;
        boolean abovePrev = act != null && prev != null && (act - prev) > 1e-6;
        boolean belowPrev = act != null && prev != null && (act - prev) < -1e-6;

        List<ImpactTarget> impacts = new ArrayList<>();
        String pol = NewsRadarDTO.POLARITY_NEUTRAL;
        String reason;

        // —— 规则 1：美联储 / 欧美澳等海外央行利率决策 ——
        if (!cn && containsAny(upper, "利率决策", "利率决议", "政策利率", "FOMC")) {
            if (aboveRef || abovePrev) {
                pol = NewsRadarDTO.POLARITY_BEARISH;
                reason = abovePrev
                        ? "政策利率较前值上调（加息/收紧流动性），抬升无风险贴现率，对高估值科技股与海外权益构成压制。"
                        : "利率结果高于市场预期，偏鹰派信号压制全球风险偏好与权益估值。";
                addImpact(impacts, "513100", "BEARISH", "加息/偏紧利率抬升美债收益率，直接压制纳斯达克科技股估值分母端");
                addImpact(impacts, "513500", "BEARISH", "融资与贴现成本上行，对美股大盘盈利与估值形成压力");
                addImpact(impacts, "513180", "BEARISH", "海外流动性收紧对离岸港股科技资产外资流入偏不利");
                addImpact(impacts, "513050", "BEARISH", "美元利率走高往往压制海外中概成长股估值弹性");
                addImpact(impacts, "518880", "BEARISH", "实际利率预期上行增加黄金无息资产持有机会成本，短线承压");
            } else if (belowRef || belowPrev) {
                pol = NewsRadarDTO.POLARITY_BULLISH;
                reason = belowPrev
                        ? "政策利率较前值下调（降息释放流动性），降低无风险利率与融资成本，提振全球权益与黄金资产。"
                        : "利率低于预期释放偏鸽宽松信号，利好成长股估值修复与外资回流。";
                addImpact(impacts, "518880", "BULLISH", "利率下行压低实际利率预期，直接利好无息避险资产黄金");
                addImpact(impacts, "513100", "BULLISH", "降息改善流动性并抬升美股成长科技估值中枢");
                addImpact(impacts, "513500", "BULLISH", "融资成本回落提振美股整体风险偏好");
                addImpact(impacts, "513180", "BULLISH", "海外流动性宽松缓解港股科技离岸资金压力");
                addImpact(impacts, "513050", "BULLISH", "美元利率回落有助于海外中概资产估值修复");
            } else {
                // 利率按兵不动且符合预期：尝试结合关联快讯中的鹰/鸽表态
                EvaluatedOutcome newsTilt = tryNewsOverlay(row, evidence);
                if (newsTilt != null && !NewsRadarDTO.POLARITY_NEUTRAL.equals(newsTilt.stockPolarity())) {
                    return new EvaluatedOutcome(
                            MacroCalendarRepository.STATUS_SETTLED,
                            summary.toString(),
                            sourceLabel,
                            topUrl,
                            relatedNews,
                            newsTilt.stockPolarity(),
                            stockPolarityLabel(newsTilt.stockPolarity()),
                            "利率按兵不动符合预期，但关联快讯/发布会基调偏向" + stockPolarityLabel(newsTilt.stockPolarity()) + "：" + newsTilt.stockImpactReason(),
                            newsTilt.etfImpacts());
                }
                reason = "利率维持前值且完全符合市场预期，市场已提前计价，对股市整体偏中性。";
                addDefaultNeutralImpacts(impacts, row);
            }
            return settled(summary.toString(), sourceLabel, topUrl, relatedNews, pol, reason, impacts);
        }

        // —— 规则 2：美国通胀数据（CPI / 核心CPI / PCE / PPI） ——
        if (us && containsAny(upper, "CPI", "PCE", "PPI", "通胀")) {
            if (aboveRef || (fc != null && !belowRef && abovePrev)) {
                pol = NewsRadarDTO.POLARITY_BEARISH;
                reason = "美国通胀读数偏高/超预期，削弱美联储宽松空间并推升美债收益率，利空海外科技与成长股。";
                addImpact(impacts, "513100", "BEARISH", "通胀粘性压制降息预期，对高久期纳斯达克科技股估值偏利空");
                addImpact(impacts, "513500", "BEARISH", "高利率维持更久担忧增加美股估值承压风险");
                addImpact(impacts, "513180", "BEARISH", "美元与美债利率走强往往压制港股离岸流动性");
                addImpact(impacts, "518880", "BEARISH", "鹰派加息/暂缓降息预期推升美元与实际利率，短线压制金价");
            } else if (belowRef || (fc != null && !aboveRef && belowPrev)) {
                pol = NewsRadarDTO.POLARITY_BULLISH;
                reason = "美国通胀低于预期/较前值降温，提振美联储政策转鸽预期，利好黄金与全球科技成长股。";
                addImpact(impacts, "518880", "BULLISH", "通胀回落推动美债实际利率下行预期，利好黄金走势");
                addImpact(impacts, "513100", "BULLISH", "利率压力缓和直接提振纳指高成长科技板块估值");
                addImpact(impacts, "513500", "BULLISH", "通胀降温缓解紧缩担忧，利好美股大盘风险偏好");
                addImpact(impacts, "513180", "BULLISH", "外围流动性预期改善利好港股科技与外资偏好资产");
                addImpact(impacts, "513050", "BULLISH", "美元压力缓解有助于中概互联资产企稳反弹");
            } else {
                // 如美国11月CPI 3.7% 符合预期（且无 prev 或持平）
                EvaluatedOutcome newsTilt = tryNewsOverlay(row, evidence);
                if (newsTilt != null && !NewsRadarDTO.POLARITY_NEUTRAL.equals(newsTilt.stockPolarity())) {
                    return new EvaluatedOutcome(
                            MacroCalendarRepository.STATUS_SETTLED,
                            summary.toString(),
                            sourceLabel,
                            topUrl,
                            relatedNews,
                            newsTilt.stockPolarity(),
                            stockPolarityLabel(newsTilt.stockPolarity()),
                            newsTilt.stockImpactReason(),
                            newsTilt.etfImpacts());
                }
                reason = "美国通胀公布值与市场预期一致，未引发额外政策紧缩冲击，对股市短期影响偏中性。";
                addDefaultNeutralImpacts(impacts, row);
            }
            return settled(summary.toString(), sourceLabel, topUrl, relatedNews, pol, reason, impacts);
        }

        // —— 规则 3：美国初请失业金 / 失业率 / 非农 ——
        if (us && containsAny(upper, "失业", "非农")) {
            boolean isJoblessMetric = containsAny(upper, "初请", "失业救济", "失业率");
            if (isJoblessMetric) {
                if (aboveRef || abovePrev) {
                    pol = NewsRadarDTO.POLARITY_MIXED;
                    reason = "美国失业数据高于预期/前值，一方面边际缓解通胀与紧缩担忧（利好黄金与美债），另一方面引发就业降温关注。";
                    addImpact(impacts, "518880", "BULLISH", "就业边际降温推升鸽派与避险需求，利好黄金资产");
                    addImpact(impacts, "513100", "BULLISH", "利率上行压力缓和，对纳指科技估值分母端有一定托底");
                    addImpact(impacts, "513500", "BEARISH", "就业走弱提示美国经济增长动能放缓，对顺周期盈利预期略有扰动");
                } else if (belowRef || belowPrev) {
                    pol = NewsRadarDTO.POLARITY_MIXED;
                    reason = "美国就业韧性强于预期，印证经济基本面稳健（支撑美股大盘），但压制降息预期对黄金构成短线压制。";
                    addImpact(impacts, "513500", "BULLISH", "劳动力市场韧性支撑美国企业盈利与宏观软着陆预期");
                    addImpact(impacts, "518880", "BEARISH", "强劲就业削弱降息紧迫性，美元与美债收益率偏强压制金价");
                } else {
                    reason = "美国就业数据基本符合市场预期，对权益市场整体影响中性。";
                    addDefaultNeutralImpacts(impacts, row);
                }
            } else {
                // 非农就业人数
                if (aboveRef) {
                    pol = NewsRadarDTO.POLARITY_MIXED;
                    reason = "非农新增就业强于预期，体现经济韧性但推迟宽松预期，美股与黄金出现多空分化。";
                    addImpact(impacts, "513500", "BULLISH", "强劲就业巩固美国经济基本面预期");
                    addImpact(impacts, "518880", "BEARISH", "降息预期降温推升美债利率，短线利空黄金");
                    addImpact(impacts, "513180", "BEARISH", "美元偏强对离岸港股流动性略有压制");
                } else if (belowRef) {
                    pol = NewsRadarDTO.POLARITY_BULLISH;
                    reason = "非农就业温和低于预期，强化美联储宽松预期，利好黄金与全球科技成长资产。";
                    addImpact(impacts, "518880", "BULLISH", "宽松预期升温叠加美债利率下行，利好黄金");
                    addImpact(impacts, "513100", "BULLISH", "贴现率压力缓解利好纳斯达克成长科技股");
                    addImpact(impacts, "513180", "BULLISH", "美元走弱改善港股科技外资环境");
                } else {
                    reason = "非农就业符合市场预期，市场维持平稳消化。";
                    addDefaultNeutralImpacts(impacts, row);
                }
            }
            return settled(summary.toString(), sourceLabel, topUrl, relatedNews, pol, reason, impacts);
        }

        // —— 规则 4：中国 LPR / MLF / 政策利率 ——
        if (cn && containsAny(upper, "LPR", "MLF", "利率", "降息", "降准")) {
            if (belowPrev || belowRef) {
                pol = NewsRadarDTO.POLARITY_BULLISH;
                reason = "国内利率下调降低实体与房贷融资成本，直接提振 A 股流动性与顺周期风险偏好，但对银行净息差短期略有压制。";
                addImpact(impacts, "510300", "BULLISH", "流动性宽松与融资成本下降整体提振 A 股核心蓝筹估值");
                addImpact(impacts, "512000", "BULLISH", "降息催化市场交投活跃度提升，直接利好券商板块");
                addImpact(impacts, "512200", "BULLISH", "房贷与融资利率下行缓解地产需求与资金面压力");
                addImpact(impacts, "159915", "BULLISH", "无风险利率下行提升成长股估值弹性");
                addImpact(impacts, "159253", "BEARISH", "LPR 调降短期可能进一步收窄商业银行净息差空间");
            } else if (abovePrev || aboveRef) {
                pol = NewsRadarDTO.POLARITY_BEARISH;
                reason = "国内利率高于预期/前值，偏紧流动性预期对权益估值与地产链构成压制。";
                addImpact(impacts, "510300", "BEARISH", "利率偏紧压制大盘风险偏好");
                addImpact(impacts, "512200", "BEARISH", "融资成本未降对地产基本面修复不利");
                addImpact(impacts, "159915", "BEARISH", "估值敏感型成长股承压");
            } else {
                reason = "国内利率报价维持前值且符合预期，政策保持定力，对股市整体偏中性。";
                addDefaultNeutralImpacts(impacts, row);
            }
            return settled(summary.toString(), sourceLabel, topUrl, relatedNews, pol, reason, impacts);
        }

        // —— 规则 5：中国通胀（CPI / PPI） ——
        if (cn && containsAny(upper, "CPI", "PPI")) {
            boolean isPpi = upper.contains("PPI");
            if (aboveRef || (fc == null && abovePrev)) {
                pol = NewsRadarDTO.POLARITY_BULLISH;
                reason = isPpi
                        ? "中国 PPI 强于预期，工业品价格与企业盈利周期出现回暖信号，利好顺周期与中盘制造。"
                        : "中国 CPI 表现强于预期，居民消费需求温和修复，缓解通缩担忧并提振内需板块。";
                addImpact(impacts, "510300", "BULLISH", "物价回暖印证宏观内需企稳，利好 A 股大盘盈利预期");
                addImpact(impacts, isPpi ? "510500" : "159672", "BULLISH",
                        isPpi ? "工业品价格企稳改善中游制造与周期企业毛利" : "消费物价回升反映终端消费需求边际改善");
                if (isPpi) {
                    addImpact(impacts, "159944", "BULLISH", "工业价格景气度抬升利好上游有色材料板块");
                }
            } else if (belowRef || (fc != null && !aboveRef && belowPrev)) {
                pol = NewsRadarDTO.POLARITY_MIXED;
                reason = "中国物价读数偏弱/较前值回落，反映内需修复仍偏温和（压制顺周期消费），但也打开后续政策宽松空间并凸显红利防守价值。";
                addImpact(impacts, isPpi ? "510500" : "159672", "BEARISH",
                        isPpi ? "工业品价格承压压制中游制造盈利弹性" : "物价走弱反映居民消费需求偏温和，消费板块承压");
                addImpact(impacts, "510300", "BEARISH", "内需偏弱短线压制大盘顺周期盈利预期");
                addImpact(impacts, "512890", "BULLISH", "低通胀与宽松预期环境下，高股息红利低波资产相对受益");
            } else {
                reason = "中国物价数据基本符合预期，对股市整体影响偏中性。";
                addDefaultNeutralImpacts(impacts, row);
            }
            return settled(summary.toString(), sourceLabel, topUrl, relatedNews, pol, reason, impacts);
        }

        // —— 规则 6：中国增长/贸易/金融/外储类经济指标（PMI/GDP/进出口/社融/M2/贷款/社零/外储） ——
        if (cn) {
            boolean positiveGrowth = aboveRef || (fc == null && abovePrev);
            boolean negativeGrowth = belowRef || (fc == null && belowPrev);
            if (positiveGrowth) {
                pol = NewsRadarDTO.POLARITY_BULLISH;
                reason = "中国宏观数据高于预期/前值，释放经济景气与资金面回暖信号，利好 A 股核心资产及相关顺周期板块。";
                addChinaMacroImpacts(impacts, upper, "BULLISH", true);
            } else if (negativeGrowth) {
                pol = NewsRadarDTO.POLARITY_MIXED;
                reason = "中国宏观数据低于预期/较前值回落，短线压制顺周期与大盘盈利预期，避险防守型红利/黄金资产相对抗跌。";
                addChinaMacroImpacts(impacts, upper, "BEARISH", false);
                addImpact(impacts, "512890", "BULLISH", "基本面走弱阶段资金往往向高股息红利低波板块防御轮动");
            } else {
                reason = "中国宏观数据与预期基本一致，市场按既定节奏运行。";
                addDefaultNeutralImpacts(impacts, row);
            }
            return settled(summary.toString(), sourceLabel, topUrl, relatedNews, pol, reason, impacts);
        }

        // —— 规则 7：其他主要经济体经济数据兜底 ——
        if (aboveRef) {
            pol = NewsRadarDTO.POLARITY_BULLISH;
            reason = row.country() + "核心经济数据高于预期，对全球风险偏好构成一定支撑。";
        } else if (belowRef) {
            pol = NewsRadarDTO.POLARITY_BEARISH;
            reason = row.country() + "核心经济数据低于预期，引发外围需求放缓担忧，短线偏利空风险资产。";
        } else {
            reason = row.country() + "数据公布值基本符合预期，对股市整体偏中性。";
        }
        String dir = NewsRadarDTO.POLARITY_NEUTRAL.equals(pol) ? "NEUTRAL" : pol;
        for (String code : inferAffectedEtfs(row.countryCode(), row.country(), row.title()).stream().limit(3).toList()) {
            addImpact(impacts, code, dir, "该宏观数据" + (surprise == null ? "公布" : surprise) + "，传导至关联跨市场 ETF");
        }
        return settled(summary.toString(), sourceLabel, topUrl, relatedNews, pol, reason, impacts);
    }

    private static void addChinaMacroImpacts(List<ImpactTarget> impacts, String upper, String dir, boolean bull) {
        addImpact(impacts, "510300", dir, bull ? "宏观数据走强提振 A 股核心蓝筹盈利与风险偏好" : "宏观增速放缓短线压制核心蓝筹盈利预期");
        if (containsAny(upper, "外汇储备", "黄金储备")) {
            addImpact(impacts, "518880", bull ? "BULLISH" : "NEUTRAL",
                    bull ? "外储稳步增长与央行购金趋势对黄金资产形成中长期支撑" : "外汇储备规模波动引发避险关注");
        }
        if (containsAny(upper, "社融", "社会融资", "M2", "人民币贷款", "信贷")) {
            addImpact(impacts, "512000", dir, bull ? "社融/流动性扩张提振市场成交与券商景气度" : "信用扩张偏慢对券商交易活跃度形成压制");
            addImpact(impacts, "159253", dir, bull ? "信贷投放景气回升利好银行业务放量" : "信贷需求偏弱对银行资产扩张形成压力");
            addImpact(impacts, "512200", dir, bull ? "融资环境改善利好地产链资金修复" : "居民与企业中长期贷款偏弱压制地产修复节奏");
        }
        if (containsAny(upper, "出口", "进口", "贸易", "PMI", "工业")) {
            addImpact(impacts, "510500", dir, bull ? "外贸与制造业景气改善直接利好中证 500 制造链" : "制造与外需增速放缓压制中盘顺周期业绩");
            addImpact(impacts, "159915", dir, bull ? "出口与先进制造景气回升利好创业板高端制造权重" : "外贸走弱对出口链成长股形成压制");
        }
        if (containsAny(upper, "社零", "消费", "零售")) {
            addImpact(impacts, "159672", dir, bull ? "社会消费品零售走强直接利好主要消费龙头" : "终端零售偏弱压制消费板块业绩预期");
        }
    }

    private static EvaluatedOutcome evaluateEventFromEvidence(
            StoredCalendarRow row,
            List<EvidenceNews> evidence,
            List<RelatedEventNews> relatedNews,
            String topUrl,
            boolean hasPostForesight) {
        StringBuilder combinedBody = new StringBuilder();
        String resultSummary;
        String resultSource;

        if (!evidence.isEmpty()) {
            EvidenceNews top = evidence.get(0);
            String cleanSnippet = trimSnippet(top.content(), 140);
            if (cleanSnippet.isEmpty() || cleanSnippet.equals(top.title())) {
                resultSummary = top.title();
            } else {
                resultSummary = top.title() + "。" + cleanSnippet;
            }
            if (hasPostForesight) {
                String fore = stripForesightPrefix(row.foresight());
                if (fore.length() > resultSummary.length() && fore.contains("据新华社")) {
                    resultSummary = trimSnippet(fore, 180);
                }
            }
            resultSource = evidence.stream().anyMatch(e -> e.source().contains("报道") || e.source().contains("搜索"))
                    ? "华尔街见闻报道核验"
                    : "多源7×24快讯印证";
            for (EvidenceNews ev : evidence) {
                combinedBody.append(ev.title()).append("。").append(ev.content() == null ? "" : ev.content()).append("\n");
            }
        } else {
            String fore = stripForesightPrefix(row.foresight());
            resultSummary = trimSnippet(fore, 180);
            resultSource = "华尔街见闻官方通稿摘要";
            combinedBody.append(fore);
        }

        if (hasPostForesight && !evidence.isEmpty()) {
            combinedBody.append("\n").append(stripForesightPrefix(row.foresight()));
        }

        AnalyzedNews analyzed = NewsRadarRuleEngine.analyzeSingle(
                row.eventKey(),
                row.title(),
                combinedBody.toString(),
                resultSource,
                topUrl,
                row.eventTime(),
                List.of(row.country()),
                row.importance() >= 4,
                List.of());

        String pol = analyzed.polarity();
        List<ImpactTarget> impacts = new ArrayList<>(analyzed.impacts());
        String reason = analyzed.polarityReason();

        // 针对标志性重磅事件做补充增强，确保“利好/利空股市 + 具体利好/利空 ETF”足够清晰
        String fullText = (row.title() + " " + combinedBody).toUpperCase(Locale.ROOT);
        if (containsAny(fullText, "政治局会议", "中央经济工作会议")
                && containsAny(fullText, "更加积极", "适度宽松", "扩大内需", "稳市场", "稳股市", "促消费", "稳住房地产")) {
            pol = NewsRadarDTO.POLARITY_BULLISH;
            reason = "顶层经济会议定调更加积极的财政政策与适度宽松货币政策，聚焦扩大内需与稳市场，显著提振 A 股风险偏好。";
            impacts.clear();
            addImpact(impacts, "510300", "BULLISH", "宏观政策全面发力稳预期，直接利好 A 股核心宽基蓝筹");
            addImpact(impacts, "159672", "BULLISH", "会议把扩大内需与促消费摆在突出位置，直接利好消费板块");
            addImpact(impacts, "512000", "BULLISH", "稳市场、稳预期定调提振资本市场风险偏好与券商交投");
            addImpact(impacts, "512200", "BULLISH", "政策强调推动房地产发展新模式并努力稳住房地产市场");
            addImpact(impacts, "513180", "BULLISH", "中国宏观政策加码同步改善外资对港股科技资产的盈利预期");
        } else if (containsAny(fullText, "恒生科技") && containsAny(fullText, "增至50", "扩容", "纳入")) {
            pol = NewsRadarDTO.POLARITY_BULLISH;
            reason = "恒生科技指数成份股扩容并引入硬科技龙头，被动指数资金调仓提升板块流动性与代表性。";
            impacts.clear();
            addImpact(impacts, "513180", "BULLISH", "成份股扩容纳入高景气科技龙头，提升指数成长代表性与资金关注度");
            addImpact(impacts, "513050", "BULLISH", "港股与中概科技生态联动受益于资金关注升温");
        } else if (containsAny(fullText, "23小时", "通宵交易")) {
            pol = NewsRadarDTO.POLARITY_BULLISH;
            reason = "美股启动每周 5 天每天 23 小时连续交易，扩大亚洲时段流动性覆盖并提升美股定价效率。";
            impacts.clear();
            addImpact(impacts, "513100", "BULLISH", "隔夜连续交易提升纳斯达克科技股全球流动性与跨时区交易便利度");
            addImpact(impacts, "513500", "BULLISH", "美股核心宽基流动性深度进一步增强");
        }

        // 若规则引擎判出明确利好/利空，但尚未映射出对应方向的 ETF，用事件行业映射补齐
        boolean hasDirectedEtf = impacts.stream().anyMatch(i -> "BULLISH".equals(i.direction()) || "BEARISH".equals(i.direction()));
        if (!hasDirectedEtf) {
            String dir = NewsRadarDTO.POLARITY_BULLISH.equals(pol) ? "BULLISH"
                    : (NewsRadarDTO.POLARITY_BEARISH.equals(pol) ? "BEARISH" : "NEUTRAL");
            List<String> fallbackCodes = inferAffectedEtfs(row.countryCode(), row.country(), row.title());
            for (String code : fallbackCodes.stream().limit(4).toList()) {
                String dirText = "BULLISH".equals(dir) ? "构成利好催化" : ("BEARISH".equals(dir) ? "构成利空压制" : "存在事件关联波动");
                addImpact(impacts, code, dir, "该重大事件结果落地，对对应核心板块" + dirText);
            }
        }

        // 根据最终 ETF 方向分布校准整体股市方向（避免出现全部利好 ETF 却标中性，或一正一反未标多空交织）
        long bullCnt = impacts.stream().filter(i -> "BULLISH".equals(i.direction())).count();
        long bearCnt = impacts.stream().filter(i -> "BEARISH".equals(i.direction())).count();
        if (bullCnt > 0 && bearCnt > 0) {
            pol = NewsRadarDTO.POLARITY_MIXED;
        } else if (bullCnt > 0 && NewsRadarDTO.POLARITY_NEUTRAL.equals(pol)) {
            pol = NewsRadarDTO.POLARITY_BULLISH;
        } else if (bearCnt > 0 && NewsRadarDTO.POLARITY_NEUTRAL.equals(pol)) {
            pol = NewsRadarDTO.POLARITY_BEARISH;
        }

        if (reason == null || reason.isBlank()) {
            reason = switch (pol) {
                case NewsRadarDTO.POLARITY_BULLISH -> "事件落地结果偏积极，对相关权益板块构成利好催化。";
                case NewsRadarDTO.POLARITY_BEARISH -> "事件落地结果偏承压，对相关权益板块构成利空扰动。";
                case NewsRadarDTO.POLARITY_MIXED -> "事件结果引发跨资产与跨行业分化，不同板块呈现一利好一利空。";
                default -> "事件结果整体符合预期或偏中性，建议结合后续盘面量价观察。";
            };
        }

        return settled(resultSummary, resultSource, topUrl, relatedNews, pol, reason, impacts);
    }

    private static EvaluatedOutcome tryNewsOverlay(StoredCalendarRow row, List<EvidenceNews> evidence) {
        if (evidence == null || evidence.isEmpty()) return null;
        StringBuilder sb = new StringBuilder();
        for (EvidenceNews e : evidence) {
            sb.append(e.title()).append("。").append(e.content() == null ? "" : e.content()).append("\n");
        }
        AnalyzedNews analyzed = NewsRadarRuleEngine.analyzeSingle(
                row.eventKey(),
                row.title(),
                sb.toString(),
                "多源快讯",
                null,
                row.eventTime(),
                List.of(),
                true,
                List.of());
        return new EvaluatedOutcome(
                MacroCalendarRepository.STATUS_SETTLED,
                "", "", null, List.of(),
                analyzed.polarity(),
                stockPolarityLabel(analyzed.polarity()),
                analyzed.polarityReason(),
                analyzed.impacts());
    }

    private static EvaluatedOutcome settled(
            String summary,
            String source,
            String url,
            List<RelatedEventNews> relatedNews,
            String stockPolarity,
            String reason,
            List<ImpactTarget> impacts) {
        return new EvaluatedOutcome(
                MacroCalendarRepository.STATUS_SETTLED,
                summary,
                source,
                url,
                relatedNews,
                stockPolarity,
                stockPolarityLabel(stockPolarity),
                reason,
                dedupImpacts(impacts));
    }

    /** 将持久化记录转换为前端展示 DTO（清晰拆出 bullishEtfs / bearishEtfs / neutralEtfs 与用户持仓命中）。 */
    public static OccurredCalendarEvent toOccurredView(
            StoredCalendarRow row,
            LocalDateTime now,
            Map<String, String> userHoldings) {
        List<ImpactTarget> bullish = new ArrayList<>();
        List<ImpactTarget> bearish = new ArrayList<>();
        List<ImpactTarget> neutral = new ArrayList<>();
        for (ImpactTarget it : row.etfImpacts()) {
            if ("BULLISH".equals(it.direction())) bullish.add(it);
            else if ("BEARISH".equals(it.direction())) bearish.add(it);
            else neutral.add(it);
        }
        // 待出结果事件若暂无事后 ETF 拆解，则用事前预估受影响 ETF 补全关联观察清单，确保按 ETF 筛选时可命中
        if (bullish.isEmpty() && bearish.isEmpty() && neutral.isEmpty() && row.affectedCodes() != null) {
            for (String code : row.affectedCodes()) {
                TargetSpec spec = NewsRadarRuleEngine.findTarget(code);
                if (spec != null) {
                    neutral.add(new ImpactTarget(
                            spec.code(), spec.name(), spec.groupLabel(), "NEUTRAL", "相关",
                            "事前预估受影响标的，待结果公布后自动更新利好/利空方向", 70));
                }
            }
        }

        Set<String> heldCanonical = new LinkedHashSet<>();
        Map<String, String> canonToHoldingName = new LinkedHashMap<>();
        if (userHoldings != null) {
            for (Map.Entry<String, String> e : userHoldings.entrySet()) {
                heldCanonical.add(e.getKey());
                canonToHoldingName.putIfAbsent(e.getKey(), e.getValue());
                String canon = NewsRadarRuleEngine.canonicalTargetCode(e.getKey(), e.getValue());
                if (canon != null) {
                    heldCanonical.add(canon);
                    canonToHoldingName.putIfAbsent(canon, e.getValue());
                }
            }
        }

        List<String> matchedNames = new ArrayList<>();
        Set<String> eventCodes = new LinkedHashSet<>();
        for (ImpactTarget it : row.etfImpacts()) eventCodes.add(it.code());
        if (row.affectedCodes() != null) eventCodes.addAll(row.affectedCodes());
        for (String code : eventCodes) {
            if (heldCanonical.contains(code)) {
                String hn = canonToHoldingName.get(code);
                if (hn != null && !matchedNames.contains(hn)) matchedNames.add(hn);
            }
        }

        boolean isSettled = MacroCalendarRepository.STATUS_SETTLED.equals(row.monitorStatus());
        String statusLabel = isSettled ? "已出结果" : "持续监督中";
        String typeLabel = "FD".equalsIgnoreCase(row.calendarType()) ? "财经数据" : "重磅事件";
        String polLabel = isSettled ? stockPolarityLabel(row.stockPolarity()) : "待出结果";

        return new OccurredCalendarEvent(
                row.id(),
                row.eventKey(),
                row.calendarType(),
                typeLabel,
                row.eventTime().format(DT_FMT),
                row.eventDate().toString(),
                formatElapsed(row.eventTime(), now),
                row.country(),
                row.countryCode(),
                row.title(),
                row.importance(),
                row.actual(),
                row.forecast(),
                row.previous(),
                row.unit(),
                computeSurpriseLabel(row.actual(), row.forecast(), row.previous()),
                isSettled ? MacroCalendarRepository.STATUS_SETTLED : MacroCalendarRepository.STATUS_PENDING_RESULT,
                statusLabel,
                row.resultSummary(),
                row.resultSource(),
                row.resultUrl(),
                row.stockPolarity(),
                polLabel,
                row.stockImpactReason(),
                bullish,
                bearish,
                neutral,
                row.relatedNews(),
                row.aiAnalyzed(),
                !matchedNames.isEmpty(),
                matchedNames,
                row.monitoredAt() == null ? null : row.monitoredAt().format(DT_FMT));
    }

    /** 将前端传入的 ETF 代码（含用户姐妹 ETF 持仓代码）解析为标准主题 ETF 代码集合。 */
    public static Set<String> resolveSelectedCanonicalCodes(
            List<String> targetCodes,
            Map<String, String> userHoldings) {
        Set<String> codes = new LinkedHashSet<>();
        if (targetCodes == null || targetCodes.isEmpty()) return codes;
        for (String raw : targetCodes) {
            if (raw == null || raw.isBlank()) continue;
            String t = raw.trim();
            String holdingName = userHoldings == null ? null : userHoldings.get(t);
            String canon = NewsRadarRuleEngine.canonicalTargetCode(t, holdingName);
            codes.add(canon != null && !canon.isBlank() ? canon : t);
        }
        return codes;
    }

    /** 判断某条已发生事件是否命中指定 ETF 集合（检查利好 ETF、利空 ETF 与关联观察 ETF）。 */
    public static boolean matchesTargets(OccurredCalendarEvent ev, Set<String> selectedCanonicalCodes) {
        if (selectedCanonicalCodes == null || selectedCanonicalCodes.isEmpty()) return true;
        for (ImpactTarget it : ev.bullishEtfs()) {
            if (selectedCanonicalCodes.contains(it.code())) return true;
        }
        for (ImpactTarget it : ev.bearishEtfs()) {
            if (selectedCanonicalCodes.contains(it.code())) return true;
        }
        for (ImpactTarget it : ev.neutralEtfs()) {
            if (selectedCanonicalCodes.contains(it.code())) return true;
        }
        return false;
    }

    /** 判断事件针对当前所选 ETF 的有效方向（选定特定 ETF 时优先按该 ETF 自身的利好/利空判定，更符合交易直觉）。 */
    public static String effectivePolarityForTargets(OccurredCalendarEvent ev, Set<String> selectedCanonicalCodes) {
        if (!MacroCalendarRepository.STATUS_SETTLED.equals(ev.monitorStatus())) {
            return "PENDING";
        }
        if (selectedCanonicalCodes == null || selectedCanonicalCodes.isEmpty()) {
            return ev.stockPolarity() == null ? NewsRadarDTO.POLARITY_NEUTRAL : ev.stockPolarity();
        }
        boolean hasBull = ev.bullishEtfs().stream().anyMatch(i -> selectedCanonicalCodes.contains(i.code()));
        boolean hasBear = ev.bearishEtfs().stream().anyMatch(i -> selectedCanonicalCodes.contains(i.code()));
        if (hasBull && hasBear) return NewsRadarDTO.POLARITY_MIXED;
        if (hasBull) return NewsRadarDTO.POLARITY_BULLISH;
        if (hasBear) return NewsRadarDTO.POLARITY_BEARISH;
        return NewsRadarDTO.POLARITY_NEUTRAL;
    }

    /** 按关键词匹配已发生事件（覆盖标题、结果摘要、国家地区、关联 ETF 名称与代码）。 */
    public static boolean matchesKeyword(OccurredCalendarEvent ev, String keyword) {
        if (keyword == null || keyword.isBlank()) return true;
        String kw = keyword.trim().toLowerCase(Locale.ROOT);
        if (ev.title() != null && ev.title().toLowerCase(Locale.ROOT).contains(kw)) return true;
        if (ev.resultSummary() != null && ev.resultSummary().toLowerCase(Locale.ROOT).contains(kw)) return true;
        if (ev.country() != null && ev.country().toLowerCase(Locale.ROOT).contains(kw)) return true;
        if (ev.stockImpactReason() != null && ev.stockImpactReason().toLowerCase(Locale.ROOT).contains(kw)) return true;
        for (ImpactTarget it : ev.bullishEtfs()) {
            if (matchesImpactKeyword(it, kw)) return true;
        }
        for (ImpactTarget it : ev.bearishEtfs()) {
            if (matchesImpactKeyword(it, kw)) return true;
        }
        for (ImpactTarget it : ev.neutralEtfs()) {
            if (matchesImpactKeyword(it, kw)) return true;
        }
        return false;
    }

    private static boolean matchesImpactKeyword(ImpactTarget it, String kwLower) {
        return (it.code() != null && it.code().contains(kwLower))
                || (it.name() != null && it.name().toLowerCase(Locale.ROOT).contains(kwLower))
                || (it.reason() != null && it.reason().toLowerCase(Locale.ROOT).contains(kwLower));
    }

    /** 汇总当前时间/条件下所有被命中的 ETF 选项及多空次数（供已发生事件弹窗快捷筛选胶囊展示）。 */
    public static List<TargetHeatItem> computeEtfOptions(
            List<OccurredCalendarEvent> events,
            Map<String, String> userHoldings) {
        Set<String> heldCanonical = new LinkedHashSet<>();
        if (userHoldings != null) {
            for (Map.Entry<String, String> e : userHoldings.entrySet()) {
                heldCanonical.add(e.getKey());
                String canon = NewsRadarRuleEngine.canonicalTargetCode(e.getKey(), e.getValue());
                if (canon != null) heldCanonical.add(canon);
            }
        }

        class Acc {
            final String code;
            final String name;
            final String sector;
            int total;
            int bull;
            int bear;
            int neu;

            Acc(String code, String name, String sector) {
                this.code = code;
                this.name = name;
                this.sector = sector;
            }
        }

        Map<String, Acc> map = new LinkedHashMap<>();
        for (OccurredCalendarEvent ev : events) {
            Set<String> countedInEvent = new LinkedHashSet<>();
            for (ImpactTarget it : ev.bullishEtfs()) {
                if (countedInEvent.add(it.code())) {
                    Acc a = map.computeIfAbsent(it.code(), k -> new Acc(it.code(), it.name(), it.sector()));
                    a.total++;
                    a.bull++;
                }
            }
            for (ImpactTarget it : ev.bearishEtfs()) {
                if (countedInEvent.add(it.code())) {
                    Acc a = map.computeIfAbsent(it.code(), k -> new Acc(it.code(), it.name(), it.sector()));
                    a.total++;
                    a.bear++;
                }
            }
            for (ImpactTarget it : ev.neutralEtfs()) {
                if (countedInEvent.add(it.code())) {
                    Acc a = map.computeIfAbsent(it.code(), k -> new Acc(it.code(), it.name(), it.sector()));
                    a.total++;
                    a.neu++;
                }
            }
        }

        return map.values().stream()
                .map(a -> new TargetHeatItem(
                        a.code, a.name, a.sector, a.total, a.bull, a.bear, a.neu,
                        heldCanonical.contains(a.code)))
                .sorted(Comparator.comparing(TargetHeatItem::inUserPortfolio).reversed()
                        .thenComparing(Comparator.comparingInt(TargetHeatItem::totalCount).reversed())
                        .thenComparing(TargetHeatItem::code))
                .toList();
    }

    public static String stockPolarityLabel(String polarity) {
        if (polarity == null) return "中性影响";
        return switch (polarity.toUpperCase(Locale.ROOT)) {
            case NewsRadarDTO.POLARITY_BULLISH -> "利好股市";
            case NewsRadarDTO.POLARITY_BEARISH -> "利空股市";
            case NewsRadarDTO.POLARITY_MIXED -> "多空交织";
            default -> "中性影响";
        };
    }

    public static String formatElapsed(LocalDateTime eventTime, LocalDateTime now) {
        if (eventTime == null || now == null) return "";
        if (eventTime.isAfter(now)) return "刚刚提前公布";
        Duration d = Duration.between(eventTime, now);
        long mins = d.toMinutes();
        if (mins < 10) return "刚刚发生";
        if (mins < 60) return mins + " 分钟前";
        long hours = d.toHours();
        if (hours < 24 && eventTime.toLocalDate().equals(now.toLocalDate())) {
            return hours + " 小时前";
        }
        LocalDate today = now.toLocalDate();
        LocalDate evDay = eventTime.toLocalDate();
        long dayDiff = ChronoUnit.DAYS.between(evDay, today);
        if (dayDiff == 1) return "昨天 " + eventTime.format(HM_FMT);
        if (dayDiff == 2) return "前天 " + eventTime.format(HM_FMT);
        if (dayDiff > 0) return dayDiff + " 天前";
        return eventTime.format(DT_FMT);
    }

    private static void addImpact(List<ImpactTarget> list, String code, String direction, String reason) {
        TargetSpec spec = NewsRadarRuleEngine.findTarget(code);
        if (spec == null) return;
        for (ImpactTarget ex : list) {
            if (ex.code().equals(spec.code())) return;
        }
        String dir = direction == null ? "NEUTRAL" : direction.toUpperCase(Locale.ROOT);
        String dirLabel = "BULLISH".equals(dir) ? "利好" : ("BEARISH".equals(dir) ? "利空" : "相关");
        list.add(new ImpactTarget(spec.code(), spec.name(), spec.groupLabel(), dir, dirLabel, reason, 90));
    }

    private static void addDefaultNeutralImpacts(List<ImpactTarget> impacts, StoredCalendarRow row) {
        for (String code : inferAffectedEtfs(row.countryCode(), row.country(), row.title()).stream().limit(3).toList()) {
            addImpact(impacts, code, "NEUTRAL", "公布结果基本符合预期，列为关联跟踪观察标的");
        }
    }

    private static List<ImpactTarget> dedupImpacts(List<ImpactTarget> raw) {
        Map<String, ImpactTarget> byCode = new LinkedHashMap<>();
        for (ImpactTarget it : raw) {
            if (it == null || it.code() == null) continue;
            byCode.putIfAbsent(it.code(), it);
            if (byCode.size() >= 6) break;
        }
        return List.copyOf(byCode.values());
    }

    private static String stripForesightPrefix(String raw) {
        if (raw == null) return "";
        String s = raw.replaceAll("<[^>]*>", "").replaceAll("\\s+", " ").trim();
        return s.replaceFirst("^前瞻\\s*[|｜:：]\\s*", "").trim();
    }

    private static String trimSnippet(String raw, int maxLen) {
        if (raw == null || raw.isBlank()) return "";
        String s = raw.replaceAll("<[^>]*>", "").replaceAll("\\s+", " ").trim();
        return s.length() <= maxLen ? s : s.substring(0, maxLen - 1) + "…";
    }

    private static boolean containsAny(String haystack, String... needles) {
        for (String n : needles) {
            if (haystack.contains(n.toUpperCase(Locale.ROOT))) return true;
        }
        return false;
    }
}

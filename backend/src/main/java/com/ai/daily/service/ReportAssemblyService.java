package com.ai.daily.service;

import com.ai.daily.dto.SubscriptionDTO;
import com.ai.daily.entity.Report;
import com.ai.daily.entity.TopicSection;
import com.ai.daily.util.MarkdownUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@Slf4j
@Service
@RequiredArgsConstructor
public class ReportAssemblyService {

    private final TopicSectionService topicSectionService;
    private final ReportService reportService;

    /**
     * 按渠道拼装结果：显式区分已就绪主题与缺失主题，防止部分主题未就绪时提前发出并占掉渠道幂等锁。
     */
    public record ChannelAssemblyResult(
            Report report,
            List<String> expectedTopics,
            List<String> readyTopics,
            List<String> missingTopics
    ) {
        public boolean hasContent() {
            return report != null && !readyTopics.isEmpty();
        }

        public boolean isComplete() {
            return report != null && !expectedTopics.isEmpty() && missingTopics.isEmpty();
        }
    }

    public Report assembleAndPersist(Long userId, LocalDate date, LocalTime displayTime, List<String> topics) {
        return assembleAndPersistFocuses(userId, date, displayTime, TopicFocus.fromTopics(topics));
    }

    public Report assembleAndPersistItems(
            Long userId, LocalDate date, LocalTime displayTime, List<SubscriptionDTO.TopicScheduleItemDTO> items) {
        return assembleAndPersistFocuses(userId, date, displayTime, TopicFocus.fromItems(items));
    }

    public Report assembleAndPersistFocuses(
            Long userId, LocalDate date, LocalTime displayTime, List<TopicFocus> focuses) {
        if (userId == null || date == null || displayTime == null) {
            log.debug("拼装跳过：入参不完整 user={} date={} time={}", userId, date, displayTime);
            return null;
        }
        if (focuses == null || focuses.isEmpty()) {
            log.debug("拼装跳过：主题为空 user={} date={} time={}", userId, date, displayTime);
            return null;
        }
        LocalTime minute = displayTime.withSecond(0).withNano(0);
        Report existing = reportService.getByUserEditionDateAndTime(userId, Report.PERSONAL, date, minute);
        Assembled assembled = assemble(date, minute, focuses, false);
        if (assembled == null) {
            // 已有网页简报时保留原记录，不因某次查无段落清空已发布网页
            return existing;
        }

        if (existing != null) {
            if (Objects.equals(existing.getTitle(), assembled.title())
                    && Objects.equals(existing.getContent(), assembled.content())) {
                log.debug("个人简报内容未变化，跳过更新 user={} date={} time={} reportId={}",
                        userId, date, minute, existing.getId());
                return existing;
            }
            Report updated = reportService.updateUserReport(
                    existing, assembled.title(), assembled.content(), assembled.summary());
            Report result = updated != null ? updated : existing;
            log.info("个人简报已按最新就绪主题补全 user={} date={} time={} ready={}/{} reportId={}",
                    userId, date, minute, assembled.readyTopics().size(), assembled.expectedTopics().size(), result.getId());
            return result;
        }

        Report saved = reportService.saveUserReport(
                userId, date, minute, assembled.title(), assembled.content(), assembled.summary());
        log.info("个人简报已拼装入库 user={} date={} time={} ready={}/{} reportId={}",
                userId, date, minute, assembled.readyTopics().size(), assembled.expectedTopics().size(),
                saved != null ? saved.getId() : null);
        return saved;
    }

    public Report assembleEphemeral(Long reportId, LocalDate date, LocalTime displayTime, List<String> topics) {
        return assembleEphemeralFocuses(reportId, date, displayTime, TopicFocus.fromTopics(topics));
    }

    public Report assembleEphemeralItems(
            Long reportId, LocalDate date, LocalTime displayTime, List<SubscriptionDTO.TopicScheduleItemDTO> items) {
        return assembleEphemeralFocuses(reportId, date, displayTime, TopicFocus.fromItems(items));
    }

    public Report assembleEphemeralFocuses(
            Long reportId, LocalDate date, LocalTime displayTime, List<TopicFocus> focuses) {
        return assembleChannelFocuses(reportId, date, displayTime, focuses, false).report();
    }

    public ChannelAssemblyResult assembleChannelItems(
            Long reportId,
            LocalDate date,
            LocalTime displayTime,
            List<SubscriptionDTO.TopicScheduleItemDTO> items,
            boolean includeMissingNotice) {
        return assembleChannelFocuses(reportId, date, displayTime, TopicFocus.fromItems(items), includeMissingNotice);
    }

    public ChannelAssemblyResult assembleChannelFocuses(
            Long reportId,
            LocalDate date,
            LocalTime displayTime,
            List<TopicFocus> focuses,
            boolean includeMissingNotice) {
        List<String> expected = uniqueExpectedTopics(focuses);
        if (date == null || displayTime == null || focuses == null || focuses.isEmpty() || expected.isEmpty()) {
            log.debug("渠道简报拼装跳过：入参不完整 reportId={} date={} time={}", reportId, date, displayTime);
            return new ChannelAssemblyResult(null, expected, List.of(), expected);
        }
        LocalTime minute = displayTime.withSecond(0).withNano(0);
        Assembled assembled = assemble(date, minute, focuses, includeMissingNotice);
        if (assembled == null) {
            return new ChannelAssemblyResult(null, expected, List.of(), expected);
        }
        Report report = new Report();
        report.setId(reportId);
        report.setEdition(Report.PERSONAL);
        report.setReportDate(date);
        report.setDisplayTime(minute);
        report.setTitle(assembled.title());
        report.setContent(assembled.content());
        report.setSummary(assembled.summary());
        return new ChannelAssemblyResult(report, assembled.expectedTopics(), assembled.readyTopics(), assembled.missingTopics());
    }

    public Report assembleForWebIfReady(Long userId, LocalDate date, LocalTime displayTime, List<String> topics) {
        return assembleForWebIfReadyFocuses(userId, date, displayTime, TopicFocus.fromTopics(topics));
    }

    public Report assembleForWebIfReadyItems(
            Long userId, LocalDate date, LocalTime displayTime, List<SubscriptionDTO.TopicScheduleItemDTO> items) {
        return assembleForWebIfReadyFocuses(userId, date, displayTime, TopicFocus.fromItems(items));
    }

    public Report assembleForWebIfReadyFocuses(
            Long userId, LocalDate date, LocalTime displayTime, List<TopicFocus> focuses) {
        if (userId == null || date == null || displayTime == null) {
            log.debug("网页预拼装跳过：入参不完整 user={} date={} time={}", userId, date, displayTime);
            return null;
        }
        return assembleAndPersistFocuses(userId, date, displayTime.withSecond(0).withNano(0), focuses);
    }

    private Assembled assemble(LocalDate date, LocalTime minute, List<TopicFocus> focuses, boolean includeMissingNotice) {
        List<String> expectedTopics = uniqueExpectedTopics(focuses);
        ResolvedSections resolved = resolveSections(date, minute, focuses, expectedTopics);
        if (resolved.sections().isEmpty()) {
            log.debug("拼装跳过：无可拼装段落 date={} time={} topics={}", date, minute, expectedTopics.size());
            return null;
        }
        List<TopicSection> sections = resolved.sections();
        List<String> readyTopics = resolved.readyTopics();
        List<String> missingTopics = resolved.missingTopics();

        boolean onlyDigest = focuses.stream().allMatch(TopicFocus::usePublicDigest);
        String title;
        String content;
        List<String> titleTopics = readyTopics.isEmpty() ? expectedTopics : readyTopics;
        if (onlyDigest && sections.size() == 1 && missingTopics.isEmpty()) {
            TopicSection digest = sections.get(0);
            title = digest.getTitle() != null && !digest.getTitle().isBlank()
                    ? digest.getTitle()
                    : titleFor(date, minute, titleTopics);
            content = digest.getContent();
        } else {
            title = titleFor(date, minute, titleTopics);
            if (includeMissingNotice && !missingTopics.isEmpty()) {
                title = title + "（部分主题未就绪）";
            }
            content = render(date, minute, sections, titleTopics, includeMissingNotice ? missingTopics : List.of());
        }
        return new Assembled(title, content, MarkdownUtils.stripToPlainText(content, 100),
                expectedTopics, readyTopics, missingTopics);
    }

    private ResolvedSections resolveSections(
            LocalDate date, LocalTime minute, List<TopicFocus> focuses, List<String> expectedTopics) {
        Map<String, TopicSection> byKey = new LinkedHashMap<>();
        List<String> regular = focuses.stream()
                .filter(focus -> !focus.usePublicDigest())
                .map(TopicFocus::topic)
                .filter(topic -> topic != null && !topic.isBlank())
                .distinct()
                .toList();

        for (TopicFocus focus : focuses) {
            if (!focus.usePublicDigest()) continue;
            String edition = DigestTopics.publicEditionFor(focus.topic(), minute);
            if (edition == null) continue;
            Report digest = reportService.getLatestByEditionForDate(edition, date);
            if (digest != null && digest.getContent() != null && !digest.getContent().isBlank()) {
                TopicSection section = new TopicSection();
                section.setTopicKey(focus.topic());
                section.setTitle(digest.getTitle());
                section.setContent(digest.getContent());
                byKey.putIfAbsent(normalizeKey(focus.topic()), section);
            }
        }
        List<TopicSection> extraWithoutKey = new ArrayList<>();
        if (!regular.isEmpty()) {
            List<TopicSection> found = topicSectionService.findFor(date, ReportWindows.of(minute), regular);
            if (found != null) {
                for (TopicSection section : found) {
                    if (section == null || section.getContent() == null || section.getContent().isBlank()) continue;
                    String key = normalizeKey(section.getTopicKey());
                    if (key.isEmpty()) {
                        extraWithoutKey.add(section);
                    } else {
                        byKey.putIfAbsent(key, section);
                    }
                }
            }
        }

        List<TopicSection> orderedSections = new ArrayList<>();
        List<String> readyTopics = new ArrayList<>();
        List<String> missingTopics = new ArrayList<>();
        for (String topic : expectedTopics) {
            TopicSection matched = byKey.get(normalizeKey(topic));
            if (matched != null) {
                orderedSections.add(matched);
                readyTopics.add(topic);
            } else {
                missingTopics.add(topic);
            }
        }
        if (orderedSections.isEmpty() && !extraWithoutKey.isEmpty()) {
            orderedSections.addAll(extraWithoutKey);
        }
        return new ResolvedSections(List.copyOf(orderedSections), List.copyOf(readyTopics), List.copyOf(missingTopics));
    }

    private static List<String> uniqueExpectedTopics(List<TopicFocus> focuses) {
        if (focuses == null || focuses.isEmpty()) return List.of();
        Set<String> seen = new LinkedHashSet<>();
        List<String> names = new ArrayList<>();
        for (TopicFocus focus : focuses) {
            if (focus == null || focus.topic() == null || focus.topic().isBlank()) continue;
            String trimmed = focus.topic().trim();
            if (seen.add(normalizeKey(trimmed))) {
                names.add(trimmed);
            }
        }
        return List.copyOf(names);
    }

    private static String normalizeKey(String topic) {
        return topic == null ? "" : topic.trim().toLowerCase(Locale.ROOT);
    }

    static String topicHeadline(List<String> topics) {
        List<String> names = new ArrayList<>();
        if (topics != null) {
            for (String topic : topics) {
                if (topic == null || topic.isBlank()) continue;
                String name = topic.trim();
                if (!names.contains(name)) names.add(name);
            }
        }
        if (names.isEmpty()) return "订阅日报";
        if (names.size() == 1) return names.get(0) + "日报";
        if (names.size() == 2) return names.get(0) + "与" + names.get(1);
        return names.get(0) + "、" + names.get(1) + "等";
    }

    static String titleFor(LocalDate date, LocalTime time, List<String> topics) {
        return "【" + ReportWindows.format(time) + "】" + topicHeadline(topics) + " " + date;
    }

    private record ResolvedSections(
            List<TopicSection> sections,
            List<String> readyTopics,
            List<String> missingTopics
    ) {
    }

    private record Assembled(
            String title,
            String content,
            String summary,
            List<String> expectedTopics,
            List<String> readyTopics,
            List<String> missingTopics
    ) {
    }

    static String render(LocalDate date, LocalTime time, List<TopicSection> sections, List<String> topics) {
        return render(date, time, sections, topics, List.of());
    }

    static String render(
            LocalDate date,
            LocalTime time,
            List<TopicSection> sections,
            List<String> topics,
            List<String> missingTopics) {
        StringBuilder content = new StringBuilder();
        content.append("# ").append(topicHeadline(topics)).append(" · ")
                .append(ReportWindows.format(time)).append(" · ").append(date).append("\n\n");
        if (missingTopics != null && !missingTopics.isEmpty()) {
            content.append("> ⚠️ 本次定时简报已达等待上限，以下订阅主题暂未就绪：")
                    .append(String.join("、", missingTopics))
                    .append("（后续生成完成后网页端简报将自动补全）。\n\n");
        }
        content.append("---\n\n");
        for (int i = 0; i < sections.size(); i++) {
            if (i > 0) content.append("\n\n");
            content.append(sections.get(i).getContent().strip());
        }
        if (!content.isEmpty() && content.charAt(content.length() - 1) != '\n') {
            content.append('\n');
        }
        return content.toString();
    }
}

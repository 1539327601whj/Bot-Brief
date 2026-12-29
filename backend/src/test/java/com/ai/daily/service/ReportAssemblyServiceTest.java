package com.ai.daily.service;

import com.ai.daily.entity.Report;
import com.ai.daily.entity.TopicSection;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ReportAssemblyServiceTest {

    @Test
    void persistsAssembledReportFromMatchingSectionsInTopicOrder() {
        TopicSectionService sections = mock(TopicSectionService.class);
        ReportService reports = mock(ReportService.class);
        ReportAssemblyService service = new ReportAssemblyService(sections, reports);
        LocalDate date = LocalDate.of(2026, 8, 28);
        LocalTime time = LocalTime.of(8, 15);
        TopicSection database = section("数据库", "## 数据库\n\nPostgreSQL 发布更新。");
        TopicSection security = section("安全", "## 安全\n\n披露新的鉴权漏洞。");
        when(reports.getByUserEditionDateAndTime(7L, Report.PERSONAL, date, time)).thenReturn(null);
        when(sections.findFor(date, ReportWindows.W06_12, List.of("安全", "数据库"))).thenReturn(List.of(security, database));
        Report saved = new Report();
        saved.setId(99L);
        when(reports.saveUserReport(eq(7L), eq(date), eq(time), any(), any(), any())).thenReturn(saved);

        Report result = service.assembleAndPersist(7L, date, time, List.of("安全", "数据库"));

        assertThat(result).isSameAs(saved);
        verify(reports).saveUserReport(
                eq(7L),
                eq(date),
                eq(time),
                eq("【08:15】安全与数据库 2026-08-28"),
                eq("# 安全与数据库 · 08:15 · 2026-08-28\n\n---\n\n## 安全\n\n披露新的鉴权漏洞。\n\n## 数据库\n\nPostgreSQL 发布更新。\n"),
                any());
    }

    @Test
    void skipsWriteWhenExistingUserReportContentIsAlreadyUpToDate() {
        TopicSectionService sections = mock(TopicSectionService.class);
        ReportService reports = mock(ReportService.class);
        ReportAssemblyService service = new ReportAssemblyService(sections, reports);
        LocalDate date = LocalDate.of(2026, 8, 28);
        LocalTime time = LocalTime.of(20, 15);
        TopicSection security = section("安全", "## 安全\n\n披露新的鉴权漏洞。");
        when(sections.findFor(date, ReportWindows.W18_24, List.of("安全"))).thenReturn(List.of(security));

        Report existing = new Report();
        existing.setId(3L);
        existing.setTitle("【20:15】安全日报 2026-08-28");
        existing.setContent("# 安全日报 · 20:15 · 2026-08-28\n\n---\n\n## 安全\n\n披露新的鉴权漏洞。\n");
        when(reports.getByUserEditionDateAndTime(7L, Report.PERSONAL, date, time)).thenReturn(existing);

        assertThat(service.assembleAndPersist(7L, date, time, List.of("安全"))).isSameAs(existing);
        verify(reports, never()).saveUserReport(any(), any(), any(), any(), any(), any());
        verify(reports, never()).updateUserReport(any(), any(), any(), any());
    }

    @Test
    void updatesExistingWebReportWhenLateTopicsArrive() {
        TopicSectionService sections = mock(TopicSectionService.class);
        ReportService reports = mock(ReportService.class);
        ReportAssemblyService service = new ReportAssemblyService(sections, reports);
        LocalDate date = LocalDate.of(2026, 8, 28);
        LocalTime time = LocalTime.of(8, 0);
        TopicSection ai = section("AI科技", "## AI科技\n\n大模型进展。");
        TopicSection stock = section("股票资讯", "## 股票资讯\n\n成交放量。");
        when(sections.findFor(date, ReportWindows.W06_12, List.of("股票资讯"))).thenReturn(List.of(stock));
        Report digest = new Report();
        digest.setTitle("【早间版】AI 每日简报 2026-08-28");
        digest.setContent("## AI科技\n\n大模型进展。");
        when(reports.getLatestByEditionForDate("morning", date)).thenReturn(digest);

        Report existing = new Report();
        existing.setId(33L);
        existing.setTitle("【早间版】AI 每日简报 2026-08-28");
        existing.setContent("## AI科技\n\n大模型进展。");
        when(reports.getByUserEditionDateAndTime(7L, Report.PERSONAL, date, time)).thenReturn(existing);
        when(reports.updateUserReport(eq(existing), any(), any(), any())).thenAnswer(inv -> {
            existing.setTitle(inv.getArgument(1));
            existing.setContent(inv.getArgument(2));
            existing.setSummary(inv.getArgument(3));
            return existing;
        });

        Report updated = service.assembleAndPersist(7L, date, time, List.of("AI科技", "股票资讯"));

        assertThat(updated).isSameAs(existing);
        assertThat(updated.getTitle()).isEqualTo("【08:00】AI科技与股票资讯 2026-08-28");
        assertThat(updated.getContent()).contains("大模型进展").contains("成交放量");
        verify(reports).updateUserReport(eq(existing), any(), any(), any());
        verify(reports, never()).saveUserReport(any(), any(), any(), any(), any(), any());
    }

    @Test
    void assembleChannelReportsReadyAndMissingTopicsAndAppendsNoticeOnTimeout() {
        TopicSectionService sections = mock(TopicSectionService.class);
        ReportService reports = mock(ReportService.class);
        ReportAssemblyService service = new ReportAssemblyService(sections, reports);
        LocalDate date = LocalDate.of(2026, 8, 28);
        LocalTime time = LocalTime.of(8, 0);
        TopicSection ai = section("AI动态", "## AI动态\n\n新模型发布。");
        when(sections.findFor(date, ReportWindows.W06_12, List.of("AI动态", "股票资讯", "国际新闻")))
                .thenReturn(List.of(ai));

        var waiting = service.assembleChannelFocuses(
                10L, date, time, TopicFocus.fromTopics(List.of("AI动态", "股票资讯", "国际新闻")), false);
        assertThat(waiting.hasContent()).isTrue();
        assertThat(waiting.isComplete()).isFalse();
        assertThat(waiting.readyTopics()).containsExactly("AI动态");
        assertThat(waiting.missingTopics()).containsExactly("股票资讯", "国际新闻");
        assertThat(waiting.report().getContent()).doesNotContain("暂未就绪");

        var timedOut = service.assembleChannelFocuses(
                10L, date, time, TopicFocus.fromTopics(List.of("AI动态", "股票资讯", "国际新闻")), true);
        assertThat(timedOut.hasContent()).isTrue();
        assertThat(timedOut.isComplete()).isFalse();
        assertThat(timedOut.report().getTitle()).contains("部分主题未就绪");
        assertThat(timedOut.report().getContent()).contains("股票资讯、国际新闻").contains("新模型发布");
    }

    @Test
    void returnsNullWhenNoSectionsMatchSoUsersDoNotGetSharedReport() {
        TopicSectionService sections = mock(TopicSectionService.class);
        ReportService reports = mock(ReportService.class);
        ReportAssemblyService service = new ReportAssemblyService(sections, reports);
        LocalDate date = LocalDate.of(2026, 8, 28);
        LocalTime time = LocalTime.of(8, 15);
        when(reports.getByUserEditionDateAndTime(7L, Report.PERSONAL, date, time)).thenReturn(null);
        when(sections.findFor(date, ReportWindows.W06_12, List.of("区块链"))).thenReturn(List.of());

        assertThat(service.assembleAndPersist(7L, date, time, List.of("区块链"))).isNull();
        verify(reports, never()).saveUserReport(any(), any(), any(), any(), any(), any());
    }

    @Test
    void techDigestUsesPublicMorningReportInsteadOfTopicSection() {
        TopicSectionService sections = mock(TopicSectionService.class);
        ReportService reports = mock(ReportService.class);
        ReportAssemblyService service = new ReportAssemblyService(sections, reports);
        LocalDate date = LocalDate.of(2026, 8, 31);
        LocalTime time = LocalTime.of(8, 0);
        Report digest = new Report();
        digest.setTitle("【早间版】AI 每日简报 2026-08-31");
        digest.setContent("# 🤖 AI 每日高价值简报\n\n正文");
        when(reports.getByUserEditionDateAndTime(7L, Report.PERSONAL, date, time)).thenReturn(null);
        when(reports.getLatestByEditionForDate("morning", date)).thenReturn(digest);
        Report saved = new Report();
        saved.setId(12L);
        when(reports.saveUserReport(eq(7L), eq(date), eq(time), any(), any(), any())).thenReturn(saved);

        Report result = service.assembleAndPersist(7L, date, time, List.of("AI科技"));

        assertThat(result).isSameAs(saved);
        verify(reports).saveUserReport(
                eq(7L),
                eq(date),
                eq(time),
                eq("【早间版】AI 每日简报 2026-08-31"),
                eq("# 🤖 AI 每日高价值简报\n\n正文"),
                any());
        verify(sections, never()).findFor(any(), any(), any());
    }

    @Test
    void techDigestAtEveningUsesPublicEveningReport() {
        TopicSectionService sections = mock(TopicSectionService.class);
        ReportService reports = mock(ReportService.class);
        ReportAssemblyService service = new ReportAssemblyService(sections, reports);
        LocalDate date = LocalDate.of(2026, 8, 31);
        LocalTime time = LocalTime.of(20, 0);
        Report digest = new Report();
        digest.setTitle("【晚间版】AI 每日简报 2026-08-31");
        digest.setContent("晚间正文");
        when(reports.getLatestByEditionForDate("evening", date)).thenReturn(digest);

        Report result = service.assembleEphemeral(9L, date, time, List.of("AI科技"));

        assertThat(result.getTitle()).isEqualTo("【晚间版】AI 每日简报 2026-08-31");
        assertThat(result.getContent()).isEqualTo("晚间正文");
        verify(sections, never()).findFor(any(), any(), any());
    }

    @Test
    void etfDigestUsesPublicMarketWatchReport() {
        TopicSectionService sections = mock(TopicSectionService.class);
        ReportService reports = mock(ReportService.class);
        ReportAssemblyService service = new ReportAssemblyService(sections, reports);
        LocalDate date = LocalDate.of(2026, 8, 31);
        LocalTime time = LocalTime.of(18, 0);
        Report digest = new Report();
        digest.setTitle("【ETF市场数据简报】沪深300ETF / 纳指100ETF / 标普500ETF 2026-08-31");
        digest.setContent("ETF 正文");
        when(reports.getLatestByEditionForDate("market_watch_evening", date)).thenReturn(digest);

        Report result = service.assembleEphemeral(4L, date, time, List.of("纳指标普沪深300ETF"));

        assertThat(result.getTitle()).contains("ETF市场数据简报");
        assertThat(result.getContent()).isEqualTo("ETF 正文");
        verify(sections, never()).findFor(any(), any(), any());
    }

    @Test
    void techDigestWithIntentUsesTopicSectionInsteadOfPublicReport() {
        TopicSectionService sections = mock(TopicSectionService.class);
        ReportService reports = mock(ReportService.class);
        ReportAssemblyService service = new ReportAssemblyService(sections, reports);
        LocalDate date = LocalDate.of(2026, 8, 31);
        LocalTime time = LocalTime.of(8, 0);
        TopicSection focused = section("AI科技", "## AI科技\n\n只要芯片相关。");
        when(sections.findFor(date, ReportWindows.W06_12, List.of("AI科技"))).thenReturn(List.of(focused));
        when(reports.getByUserEditionDateAndTime(7L, Report.PERSONAL, date, time)).thenReturn(null);
        Report saved = new Report();
        saved.setId(21L);
        when(reports.saveUserReport(eq(7L), eq(date), eq(time), any(), any(), any())).thenReturn(saved);

        var item = new com.ai.daily.dto.SubscriptionDTO.TopicScheduleItemDTO();
        item.setTopic("AI科技");
        item.setIntent("只要芯片和航天");
        Report result = service.assembleAndPersistItems(7L, date, time, List.of(item));

        assertThat(result).isSameAs(saved);
        verify(reports, never()).getLatestByEditionForDate(any(), any());
        verify(reports).saveUserReport(
                eq(7L), eq(date), eq(time), eq("【08:00】AI科技日报 2026-08-31"),
                eq("# AI科技日报 · 08:00 · 2026-08-31\n\n---\n\n## AI科技\n\n只要芯片相关。\n"),
                any());
    }

    @Test
    void topicHeadlineUsesSubscriptionNames() {
        assertThat(ReportAssemblyService.topicHeadline(List.of("马斯克"))).isEqualTo("马斯克日报");
        assertThat(ReportAssemblyService.topicHeadline(List.of("安全", "数据库"))).isEqualTo("安全与数据库");
        assertThat(ReportAssemblyService.topicHeadline(List.of("安全", "数据库", "区块链"))).isEqualTo("安全、数据库等");
    }

    private TopicSection section(String topic, String content) {
        TopicSection section = new TopicSection();
        section.setTopicKey(topic);
        section.setContent(content);
        return section;
    }
}

package com.ai.daily.task;

import com.ai.daily.dto.SubscriptionDTO;
import com.ai.daily.entity.PushChannel;
import com.ai.daily.entity.Report;
import com.ai.daily.entity.Subscription;
import com.ai.daily.entity.User;
import com.ai.daily.mapper.UserMapper;
import com.ai.daily.service.PushChannelService;
import com.ai.daily.service.ReportAssemblyService;
import com.ai.daily.service.SubscriptionPreferences;
import com.ai.daily.service.SubscriptionService;
import com.ai.daily.service.push.PushDispatcher;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ScheduledPushTaskTest {

    @Test
    void assemblesSeparatelyForEachEligibleUser() {
        SubscriptionService subscriptions = mock(SubscriptionService.class);
        SubscriptionPreferences preferences = mock(SubscriptionPreferences.class);
        ReportAssemblyService assembly = mock(ReportAssemblyService.class);
        PushDispatcher dispatcher = mock(PushDispatcher.class);
        PushChannelService channels = mock(PushChannelService.class);
        UserMapper users = mock(UserMapper.class);
        ScheduledPushTask task = task(subscriptions, preferences, channels, assembly, dispatcher, users);

        Subscription first = subscription(1L);
        Subscription second = subscription(2L);
        LocalTime now = LocalTime.of(8, 15);
        LocalDate date = LocalDate.of(2026, 7, 24);
        when(subscriptions.findDueThrough(eq(now), eq(date), isNull())).thenReturn(List.of(first, second));
        when(users.selectBatchIds(any())).thenReturn(List.of(user(1L), user(2L)));
        when(preferences.dueDisplayTimes(eq(first), eq(now), isNull(), eq(date))).thenReturn(List.of(now));
        when(preferences.dueDisplayTimes(eq(second), eq(now), isNull(), eq(date))).thenReturn(List.of(now));
        when(preferences.enabledTopicItemsAt(first, now, date)).thenReturn(List.of(topic("数据库", List.of(11L))));
        when(preferences.enabledTopicItemsAt(second, now, date)).thenReturn(List.of(topic("移动端", List.of(12L))));
        when(channels.listEnabledByUser(1L)).thenReturn(List.of(channel(11L)));
        when(channels.listEnabledByUser(2L)).thenReturn(List.of(channel(12L)));
        Report databaseReport = report("数据库内容");
        Report mobileReport = report("移动端内容");
        when(assembly.assembleAndPersistItems(eq(1L), eq(date), eq(now), any())).thenReturn(databaseReport);
        when(assembly.assembleAndPersistItems(eq(2L), eq(date), eq(now), any())).thenReturn(mobileReport);
        when(assembly.assembleEphemeralItems(eq(10L), eq(date), eq(now), any())).thenReturn(databaseReport);
        when(assembly.assembleEphemeralItems(eq(10L), eq(date), eq(now), any())).thenReturn(mobileReport);
        when(dispatcher.dispatchScheduledByChannel(any(), any(), any(), any()))
                .thenReturn(new PushDispatcher.DispatchResult(1, 1, 0));

        task.dispatchDue(now, date);

        verify(dispatcher).dispatchScheduledByChannel(eq(1L), any(), eq("08:15"), eq(date));
        verify(dispatcher).dispatchScheduledByChannel(eq(2L), any(), eq("08:15"), eq(date));
    }

    @Test
    void routesDifferentTopicsToTheirAssignedChannels() {
        SubscriptionService subscriptions = mock(SubscriptionService.class);
        SubscriptionPreferences preferences = mock(SubscriptionPreferences.class);
        ReportAssemblyService assembly = mock(ReportAssemblyService.class);
        PushDispatcher dispatcher = mock(PushDispatcher.class);
        PushChannelService channels = mock(PushChannelService.class);
        UserMapper users = mock(UserMapper.class);
        ScheduledPushTask task = task(subscriptions, preferences, channels, assembly, dispatcher, users);

        Subscription subscription = subscription(1L);
        LocalDate date = LocalDate.of(2026, 7, 24);
        LocalTime now = LocalTime.of(8, 15);
        Report persisted = report("拼装简报");
        Report databaseReport = report("数据库内容");
        Report mobileReport = report("移动端内容");
        when(subscriptions.findDueThrough(eq(now), eq(date), isNull())).thenReturn(List.of(subscription));
        when(users.selectBatchIds(any())).thenReturn(List.of(user(1L)));
        when(channels.listEnabledByUser(1L)).thenReturn(List.of(channel(11L), channel(12L)));
        when(preferences.dueDisplayTimes(eq(subscription), eq(now), isNull(), eq(date))).thenReturn(List.of(now));
        when(preferences.enabledTopicItemsAt(subscription, now, date)).thenReturn(List.of(
                topic("数据库", List.of(11L)), topic("移动端", List.of(12L))));
        when(assembly.assembleAndPersistItems(eq(1L), eq(date), eq(now), any())).thenReturn(persisted);
        when(assembly.assembleEphemeralItems(eq(10L), eq(date), eq(now), any()))
                .thenReturn(databaseReport, mobileReport);
        when(dispatcher.dispatchScheduledByChannel(any(), any(), any(), any()))
                .thenReturn(new PushDispatcher.DispatchResult(2, 2, 0));

        task.dispatchDue(now, date);

        ArgumentCaptor<Map<Long, Report>> reportsByChannel = ArgumentCaptor.forClass(Map.class);
        verify(dispatcher).dispatchScheduledByChannel(eq(1L), reportsByChannel.capture(), eq("08:15"), eq(date));
        assertThat(reportsByChannel.getValue()).containsEntry(11L, databaseReport).containsEntry(12L, mobileReport);
    }

    @Test
    void skipsDemoAndDisabledUsersAndDoesNotAssemble() {
        SubscriptionService subscriptions = mock(SubscriptionService.class);
        SubscriptionPreferences preferences = mock(SubscriptionPreferences.class);
        ReportAssemblyService assembly = mock(ReportAssemblyService.class);
        PushDispatcher dispatcher = mock(PushDispatcher.class);
        PushChannelService channels = mock(PushChannelService.class);
        UserMapper users = mock(UserMapper.class);
        ScheduledPushTask task = task(subscriptions, preferences, channels, assembly, dispatcher, users);

        Subscription demo = subscription(1L);
        Subscription disabled = subscription(2L);
        when(subscriptions.findDueThrough(any(), any(), nullable(java.time.Duration.class))).thenReturn(List.of(demo, disabled));
        User demoUser = user(1L);
        demoUser.setAccountType(User.ACCOUNT_DEMO);
        User disabledUser = user(2L);
        disabledUser.setEnabled(false);
        when(users.selectBatchIds(any())).thenReturn(List.of(demoUser, disabledUser));

        task.dispatchDue(LocalTime.of(20, 15), LocalDate.of(2026, 7, 24));

        verify(assembly, never()).assembleAndPersistItems(any(), any(), any(), any());
        verify(dispatcher, never()).dispatchScheduledByChannel(any(), any(), any(), any());
    }

    @Test
    void keepsWebOnlyWhenSlotDidNotPickChannels() {
        SubscriptionService subscriptions = mock(SubscriptionService.class);
        SubscriptionPreferences preferences = mock(SubscriptionPreferences.class);
        ReportAssemblyService assembly = mock(ReportAssemblyService.class);
        PushDispatcher dispatcher = mock(PushDispatcher.class);
        PushChannelService channels = mock(PushChannelService.class);
        UserMapper users = mock(UserMapper.class);
        ScheduledPushTask task = task(subscriptions, preferences, channels, assembly, dispatcher, users);

        Subscription subscription = subscription(1L);
        LocalDate date = LocalDate.of(2026, 8, 25);
        LocalTime now = LocalTime.of(8, 20);
        Report persisted = report("网页简报");
        when(subscriptions.findDueThrough(eq(now), eq(date), isNull())).thenReturn(List.of(subscription));
        when(users.selectBatchIds(any())).thenReturn(List.of(user(1L)));
        when(preferences.dueDisplayTimes(eq(subscription), eq(now), isNull(), eq(date))).thenReturn(List.of(now));
        when(preferences.enabledTopicItemsAt(subscription, now, date)).thenReturn(List.of(topic("数据库", List.of())));
        when(assembly.assembleAndPersistItems(eq(1L), eq(date), eq(now), any())).thenReturn(persisted);
        when(channels.listEnabledByUser(1L)).thenReturn(List.of(channel(11L)));

        task.dispatchDue(now, date);

        verify(assembly).assembleAndPersistItems(eq(1L), eq(date), eq(now), any());
        verify(dispatcher, never()).dispatchScheduledByChannel(any(), any(), any(), any());
    }

    @Test
    void doesNotInheritChannelsFromOtherTopicsWhenSlotHasNone() {
        SubscriptionService subscriptions = mock(SubscriptionService.class);
        SubscriptionPreferences preferences = mock(SubscriptionPreferences.class);
        ReportAssemblyService assembly = mock(ReportAssemblyService.class);
        PushDispatcher dispatcher = mock(PushDispatcher.class);
        PushChannelService channels = mock(PushChannelService.class);
        UserMapper users = mock(UserMapper.class);
        ScheduledPushTask task = task(subscriptions, preferences, channels, assembly, dispatcher, users);

        Subscription subscription = subscription(1L);
        LocalDate date = LocalDate.of(2026, 9, 3);
        LocalTime now = LocalTime.of(8, 0);
        Report persisted = report("科技日报");
        when(subscriptions.findDueThrough(eq(now), eq(date), isNull())).thenReturn(List.of(subscription));
        when(users.selectBatchIds(any())).thenReturn(List.of(user(1L)));
        when(preferences.dueDisplayTimes(eq(subscription), eq(now), isNull(), eq(date))).thenReturn(List.of(now));
        when(preferences.enabledTopicItemsAt(subscription, now, date)).thenReturn(List.of(topic("AI科技", List.of())));
        when(assembly.assembleAndPersistItems(eq(1L), eq(date), eq(now), any())).thenReturn(persisted);
        when(channels.listEnabledByUser(1L)).thenReturn(List.of(channel(11L), channel(12L)));

        task.dispatchDue(now, date);

        verify(assembly).assembleAndPersistItems(eq(1L), eq(date), eq(now), any());
        verify(dispatcher, never()).dispatchScheduledByChannel(any(), any(), any(), any());
    }

    @Test
    void pushesPersistedReportWhenEphemeralAssembleMisses() {
        SubscriptionService subscriptions = mock(SubscriptionService.class);
        SubscriptionPreferences preferences = mock(SubscriptionPreferences.class);
        ReportAssemblyService assembly = mock(ReportAssemblyService.class);
        PushDispatcher dispatcher = mock(PushDispatcher.class);
        PushChannelService channels = mock(PushChannelService.class);
        UserMapper users = mock(UserMapper.class);
        ScheduledPushTask task = task(subscriptions, preferences, channels, assembly, dispatcher, users);

        Subscription subscription = subscription(1L);
        LocalDate date = LocalDate.of(2026, 9, 2);
        LocalTime now = LocalTime.of(15, 10);
        Report persisted = report("网页简报");
        when(subscriptions.findDueThrough(eq(now), eq(date), isNull())).thenReturn(List.of(subscription));
        when(users.selectBatchIds(any())).thenReturn(List.of(user(1L)));
        when(preferences.dueDisplayTimes(eq(subscription), eq(now), isNull(), eq(date))).thenReturn(List.of(now));
        when(preferences.enabledTopicItemsAt(subscription, now, date)).thenReturn(List.of(topic("马斯克", List.of(11L))));
        when(assembly.assembleAndPersistItems(eq(1L), eq(date), eq(now), any())).thenReturn(persisted);
        when(assembly.assembleEphemeralItems(eq(10L), eq(date), eq(now), any())).thenReturn(null);
        when(channels.listEnabledByUser(1L)).thenReturn(List.of(channel(11L)));
        when(dispatcher.dispatchScheduledByChannel(any(), any(), any(), any()))
                .thenReturn(new PushDispatcher.DispatchResult(1, 1, 0));

        task.dispatchDue(now, date);

        ArgumentCaptor<Map<Long, Report>> reportsByChannel = ArgumentCaptor.forClass(Map.class);
        verify(dispatcher).dispatchScheduledByChannel(eq(1L), reportsByChannel.capture(), eq("15:10"), eq(date));
        assertThat(reportsByChannel.getValue()).containsEntry(11L, persisted);
    }

    @Test
    void neverLeaksOtherChannelTopicsWhenChannelContentNotReady() {
        SubscriptionService subscriptions = mock(SubscriptionService.class);
        SubscriptionPreferences preferences = mock(SubscriptionPreferences.class);
        com.ai.daily.service.TopicSectionService sections = mock(com.ai.daily.service.TopicSectionService.class);
        com.ai.daily.service.ReportService reports = mock(com.ai.daily.service.ReportService.class);
        ReportAssemblyService realAssembly = new ReportAssemblyService(sections, reports);
        PushDispatcher dispatcher = mock(PushDispatcher.class);
        PushChannelService channels = mock(PushChannelService.class);
        UserMapper users = mock(UserMapper.class);
        ScheduledPushTask task = task(subscriptions, preferences, channels, realAssembly, dispatcher, users);

        Subscription subscription = subscription(1L);
        LocalDate date = LocalDate.of(2026, 9, 2);
        LocalTime slot = LocalTime.of(8, 0);
        // 渠道 11 订股票（未就绪），渠道 12 订数据库（已就绪）
        var stockItem = topic("股票资讯", List.of(11L));
        var dbItem = topic("数据库", List.of(12L));
        com.ai.daily.entity.TopicSection dbSection = new com.ai.daily.entity.TopicSection();
        dbSection.setTopicKey("数据库");
        dbSection.setContent("## 数据库\n\nPostgreSQL 新版发布。");

        when(subscriptions.findDueThrough(eq(LocalTime.of(8, 15)), eq(date), isNull())).thenReturn(List.of(subscription));
        when(users.selectBatchIds(any())).thenReturn(List.of(user(1L)));
        when(preferences.dueDisplayTimes(eq(subscription), eq(LocalTime.of(8, 15)), isNull(), eq(date))).thenReturn(List.of(slot));
        when(preferences.enabledTopicItemsAt(subscription, slot, date)).thenReturn(List.of(stockItem, dbItem));
        when(channels.listEnabledByUser(1L)).thenReturn(List.of(channel(11L), channel(12L)));
        when(sections.findFor(eq(date), eq(com.ai.daily.service.ReportWindows.W06_12), any()))
                .thenAnswer(inv -> {
                    List<String> req = inv.getArgument(2);
                    return req.contains("数据库") ? List.of(dbSection) : List.of();
                });
        when(reports.getByUserEditionDateAndTime(1L, Report.PERSONAL, date, slot)).thenReturn(null);
        when(reports.saveUserReport(eq(1L), eq(date), eq(slot), any(), any(), any())).thenAnswer(inv -> {
            Report r = report(inv.getArgument(4));
            r.setTitle(inv.getArgument(3));
            return r;
        });
        when(dispatcher.dispatchScheduledByChannel(any(), any(), any(), any()))
                .thenReturn(new PushDispatcher.DispatchResult(1, 1, 0));

        // 即使已经过了 10 分钟等待窗，股票渠道仍 0 段落，严禁串发数据库内容
        task.dispatchDue(LocalTime.of(8, 15), date);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<Long, Report>> captor = ArgumentCaptor.forClass(Map.class);
        verify(dispatcher).dispatchScheduledByChannel(eq(1L), captor.capture(), eq("08:00"), eq(date));
        assertThat(captor.getValue()).containsOnlyKeys(12L);
        assertThat(captor.getValue().get(12L).getContent()).contains("PostgreSQL");
    }

    @Test
    void waitsForLateTopicsOnSameChannelWithoutBlockingAlreadyReadyChannelAndUpdatesWebReport() {
        SubscriptionService subscriptions = mock(SubscriptionService.class);
        SubscriptionPreferences preferences = mock(SubscriptionPreferences.class);
        com.ai.daily.service.TopicSectionService sections = mock(com.ai.daily.service.TopicSectionService.class);
        com.ai.daily.service.ReportService reports = mock(com.ai.daily.service.ReportService.class);
        ReportAssemblyService realAssembly = new ReportAssemblyService(sections, reports);
        PushDispatcher dispatcher = mock(PushDispatcher.class);
        PushChannelService channels = mock(PushChannelService.class);
        UserMapper users = mock(UserMapper.class);
        ScheduledPushTask task = task(subscriptions, preferences, channels, realAssembly, dispatcher, users);

        Subscription subscription = subscription(1L);
        LocalDate date = LocalDate.of(2026, 9, 2);
        LocalTime slot = LocalTime.of(8, 0);
        // 渠道 11 订 3 个主题，渠道 12 只订 1 个已就绪主题
        var items = List.of(
                topic("AI动态", List.of(11L, 12L)),
                topic("股票资讯", List.of(11L)),
                topic("国际新闻", List.of(11L)));

        com.ai.daily.entity.TopicSection aiSec = section("AI动态", "## AI动态\n\n算力更新。");
        com.ai.daily.entity.TopicSection stockSec = section("股票资讯", "## 股票资讯\n\nETF 净申购。");
        com.ai.daily.entity.TopicSection worldSec = section("国际新闻", "## 国际新闻\n\n央行会议。");

        java.util.concurrent.atomic.AtomicReference<List<com.ai.daily.entity.TopicSection>> readyPool =
                new java.util.concurrent.atomic.AtomicReference<>(List.of(aiSec));
        java.util.concurrent.atomic.AtomicReference<Report> storedWeb = new java.util.concurrent.atomic.AtomicReference<>();

        when(subscriptions.findDueThrough(any(), eq(date), isNull())).thenReturn(List.of(subscription));
        when(users.selectBatchIds(any())).thenReturn(List.of(user(1L)));
        when(preferences.dueDisplayTimes(eq(subscription), any(), isNull(), eq(date))).thenReturn(List.of(slot));
        when(preferences.enabledTopicItemsAt(subscription, slot, date)).thenReturn(items);
        when(channels.listEnabledByUser(1L)).thenReturn(List.of(channel(11L), channel(12L)));
        when(sections.findFor(eq(date), eq(com.ai.daily.service.ReportWindows.W06_12), any()))
                .thenAnswer(inv -> {
                    List<String> req = inv.getArgument(2);
                    return readyPool.get().stream().filter(s -> req.contains(s.getTopicKey())).toList();
                });
        when(reports.getByUserEditionDateAndTime(1L, Report.PERSONAL, date, slot)).thenAnswer(inv -> storedWeb.get());
        when(reports.saveUserReport(eq(1L), eq(date), eq(slot), any(), any(), any())).thenAnswer(inv -> {
            Report r = report(inv.getArgument(4));
            r.setTitle(inv.getArgument(3));
            r.setSummary(inv.getArgument(5));
            storedWeb.set(r);
            return r;
        });
        when(reports.updateUserReport(any(), any(), any(), any())).thenAnswer(inv -> {
            Report existing = inv.getArgument(0);
            existing.setTitle(inv.getArgument(1));
            existing.setContent(inv.getArgument(2));
            existing.setSummary(inv.getArgument(3));
            return existing;
        });
        when(dispatcher.dispatchScheduledByChannel(any(), any(), any(), any()))
                .thenReturn(new PushDispatcher.DispatchResult(1, 1, 0));

        // 08:00：仅 AI动态 就绪 -> 渠道 12 立即发出，渠道 11 暂缓不占幂等锁，网页先出 1 篇
        task.dispatchDue(LocalTime.of(8, 0), date);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<Long, Report>> firstCap = ArgumentCaptor.forClass(Map.class);
        verify(dispatcher).dispatchScheduledByChannel(eq(1L), firstCap.capture(), eq("08:00"), eq(date));
        assertThat(firstCap.getValue()).containsOnlyKeys(12L);
        assertThat(storedWeb.get().getContent()).contains("算力更新").doesNotContain("ETF 净申购");

        // 08:03：迟到的股票资讯与国际新闻到达 -> 网页原地补齐全部 3 篇，渠道 11 收到完整 3 篇
        readyPool.set(List.of(aiSec, stockSec, worldSec));
        org.mockito.Mockito.clearInvocations(dispatcher);
        task.dispatchDue(LocalTime.of(8, 3), date);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<Long, Report>> secondCap = ArgumentCaptor.forClass(Map.class);
        verify(dispatcher).dispatchScheduledByChannel(eq(1L), secondCap.capture(), eq("08:00"), eq(date));
        assertThat(secondCap.getValue()).containsKeys(11L, 12L);
        assertThat(secondCap.getValue().get(11L).getContent())
                .contains("算力更新").contains("ETF 净申购").contains("央行会议");
        assertThat(storedWeb.get().getContent())
                .contains("算力更新").contains("ETF 净申购").contains("央行会议");
    }

    @Test
    void flushesPartialChannelWithMissingNoticeAfterGraceTimeout() {
        SubscriptionService subscriptions = mock(SubscriptionService.class);
        SubscriptionPreferences preferences = mock(SubscriptionPreferences.class);
        com.ai.daily.service.TopicSectionService sections = mock(com.ai.daily.service.TopicSectionService.class);
        com.ai.daily.service.ReportService reports = mock(com.ai.daily.service.ReportService.class);
        ReportAssemblyService realAssembly = new ReportAssemblyService(sections, reports);
        PushDispatcher dispatcher = mock(PushDispatcher.class);
        PushChannelService channels = mock(PushChannelService.class);
        UserMapper users = mock(UserMapper.class);
        ScheduledPushTask task = task(subscriptions, preferences, channels, realAssembly, dispatcher, users);

        Subscription subscription = subscription(1L);
        LocalDate date = LocalDate.of(2026, 9, 2);
        LocalTime slot = LocalTime.of(8, 0);
        var items = List.of(topic("AI动态", List.of(11L)), topic("股票资讯", List.of(11L)));
        com.ai.daily.entity.TopicSection aiSec = section("AI动态", "## AI动态\n\n算力更新。");

        when(subscriptions.findDueThrough(any(), eq(date), isNull())).thenReturn(List.of(subscription));
        when(users.selectBatchIds(any())).thenReturn(List.of(user(1L)));
        when(preferences.dueDisplayTimes(eq(subscription), any(), isNull(), eq(date))).thenReturn(List.of(slot));
        when(preferences.enabledTopicItemsAt(subscription, slot, date)).thenReturn(items);
        when(channels.listEnabledByUser(1L)).thenReturn(List.of(channel(11L)));
        when(sections.findFor(eq(date), eq(com.ai.daily.service.ReportWindows.W06_12), any())).thenReturn(List.of(aiSec));
        when(reports.getByUserEditionDateAndTime(1L, Report.PERSONAL, date, slot)).thenReturn(null);
        when(reports.saveUserReport(eq(1L), eq(date), eq(slot), any(), any(), any())).thenReturn(report("网页"));
        when(dispatcher.dispatchScheduledByChannel(any(), any(), any(), any()))
                .thenReturn(new PushDispatcher.DispatchResult(1, 1, 0));

        // 08:09 仍在 10 分钟等待窗内，不发送
        task.dispatchDue(LocalTime.of(8, 9), date);
        verify(dispatcher, never()).dispatchScheduledByChannel(any(), any(), any(), any());

        // 08:10 达到超时上限，发出已有内容并显式标注缺失主题
        task.dispatchDue(LocalTime.of(8, 10), date);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<Long, Report>> captor = ArgumentCaptor.forClass(Map.class);
        verify(dispatcher).dispatchScheduledByChannel(eq(1L), captor.capture(), eq("08:00"), eq(date));
        assertThat(captor.getValue().get(11L).getTitle()).contains("部分主题未就绪");
        assertThat(captor.getValue().get(11L).getContent()).contains("以下订阅主题暂未就绪：股票资讯");
    }

    @Test
    void concurrentAndRepeatedScansNeverDoubleSendSameChannelSlotAndAllowNewlyBoundChannel() throws Exception {
        SubscriptionService subscriptions = mock(SubscriptionService.class);
        SubscriptionPreferences preferences = mock(SubscriptionPreferences.class);
        com.ai.daily.service.TopicSectionService sections = mock(com.ai.daily.service.TopicSectionService.class);
        com.ai.daily.service.ReportService reports = mock(com.ai.daily.service.ReportService.class);
        ReportAssemblyService realAssembly = new ReportAssemblyService(sections, reports);
        PushChannelService channels = mock(PushChannelService.class);
        UserMapper users = mock(UserMapper.class);

        // 使用真实 PushDispatcher + 原子 CAS PushLogService 验证重复扫描、并发补发与修改订阅新增渠道
        java.util.Set<String> claimedKeys = java.util.concurrent.ConcurrentHashMap.newKeySet();
        java.util.concurrent.atomic.AtomicLong logSeq = new java.util.concurrent.atomic.AtomicLong(1);
        com.ai.daily.service.PushLogService pushLogs = mock(com.ai.daily.service.PushLogService.class);
        when(pushLogs.claimScheduled(any(), any(), any(), any(), any())).thenAnswer(inv -> {
            String key = inv.getArgument(4);
            return claimedKeys.add(key) ? logSeq.getAndIncrement() : null;
        });
        java.util.List<Long> sentChannels = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        com.ai.daily.service.push.ChannelSender sender = new com.ai.daily.service.push.ChannelSender() {
            @Override public String type() { return "wecom"; }
            @Override public void send(PushChannel ch, Report report) { sentChannels.add(ch.getId()); }
        };
        PushDispatcher realDispatcher = new PushDispatcher(List.of(sender), channels, pushLogs);
        java.time.Clock fixedClock = java.time.Clock.fixed(
                java.time.LocalDateTime.of(2026, 9, 2, 8, 5).atZone(java.time.ZoneId.of("Asia/Shanghai")).toInstant(),
                java.time.ZoneId.of("Asia/Shanghai"));
        ScheduledPushTask task = new ScheduledPushTask(
                subscriptions, preferences, channels, realAssembly, realDispatcher, users, Runnable::run, 10, fixedClock);

        Subscription subscription = subscription(1L);
        LocalDate date = LocalDate.of(2026, 9, 2);
        LocalTime slot = LocalTime.of(8, 0);
        PushChannel ch11 = channel(11L); ch11.setChannelType("wecom");
        PushChannel ch12 = channel(12L); ch12.setChannelType("wecom");

        java.util.concurrent.atomic.AtomicReference<List<SubscriptionDTO.TopicScheduleItemDTO>> subItems =
                new java.util.concurrent.atomic.AtomicReference<>(List.of(topic("AI动态", List.of(11L))));
        com.ai.daily.entity.TopicSection aiSec = section("AI动态", "## AI动态\n\n最新进展。");

        when(subscriptions.findDueThrough(any(), eq(date), isNull())).thenReturn(List.of(subscription));
        when(users.selectBatchIds(any())).thenReturn(List.of(user(1L)));
        when(users.selectById(1L)).thenReturn(user(1L));
        when(preferences.dueDisplayTimes(eq(subscription), any(), isNull(), eq(date))).thenReturn(List.of(slot));
        when(preferences.enabledTopicItemsAt(subscription, slot, date)).thenAnswer(inv -> subItems.get());
        when(channels.listEnabledByUser(1L)).thenReturn(List.of(ch11, ch12));
        when(sections.findFor(eq(date), eq(com.ai.daily.service.ReportWindows.W06_12), any())).thenReturn(List.of(aiSec));
        when(reports.getByUserEditionDateAndTime(1L, Report.PERSONAL, date, slot)).thenReturn(null);
        when(reports.saveUserReport(eq(1L), eq(date), eq(slot), any(), any(), any())).thenReturn(report("网页"));

        // 并发执行定时扫描与用户补发 + 再次重复扫描
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var f1 = pool.submit(() -> task.dispatchDue(LocalTime.of(8, 5), date));
            var f2 = pool.submit(() -> task.catchUpUser(subscription, date, slot));
            f1.get();
            f2.get();
        } finally {
            pool.shutdownNow();
        }
        task.dispatchDue(LocalTime.of(8, 6), date);
        assertThat(sentChannels).containsExactly(11L);

        // 用户修改订阅，把同一主题追加绑定到新渠道 12 -> 渠道 11 不重复推，新渠道 12 正常补发一次
        subItems.set(List.of(topic("AI动态", List.of(11L, 12L))));
        task.dispatchDue(LocalTime.of(8, 7), date);
        assertThat(sentChannels).containsExactly(11L, 12L);
    }

    @Test
    void waitTimeoutClampsAtMidnightWithoutWrapping() {
        ScheduledPushTask task = task(
                mock(SubscriptionService.class), mock(SubscriptionPreferences.class),
                mock(PushChannelService.class), mock(ReportAssemblyService.class),
                mock(PushDispatcher.class), mock(UserMapper.class));
        LocalDate date = LocalDate.of(2026, 9, 2);
        assertThat(task.isChannelWaitTimedOut(date, LocalTime.of(23, 55), LocalTime.of(23, 58))).isFalse();
        assertThat(task.isChannelWaitTimedOut(date, LocalTime.of(23, 55), LocalTime.of(23, 59))).isTrue();
    }

    private com.ai.daily.entity.TopicSection section(String topic, String content) {
        com.ai.daily.entity.TopicSection s = new com.ai.daily.entity.TopicSection();
        s.setTopicKey(topic);
        s.setContent(content);
        return s;
    }

    @Test
    void catchUpUserDoesNotPushBeforeDisplayTime() {
        SubscriptionService subscriptions = mock(SubscriptionService.class);
        SubscriptionPreferences preferences = mock(SubscriptionPreferences.class);
        ReportAssemblyService assembly = mock(ReportAssemblyService.class);
        PushDispatcher dispatcher = mock(PushDispatcher.class);
        PushChannelService channels = mock(PushChannelService.class);
        UserMapper users = mock(UserMapper.class);
        ScheduledPushTask task = task(subscriptions, preferences, channels, assembly, dispatcher, users);

        LocalTime now = LocalTime.now(java.time.ZoneId.of("Asia/Shanghai")).withSecond(0).withNano(0);
        LocalTime future = now.plusMinutes(15);
        if (future.isBefore(now)) {
            return;
        }
        when(users.selectById(1L)).thenReturn(user(1L));

        task.catchUpUser(subscription(1L), LocalDate.of(2026, 9, 2), future);

        verify(assembly, never()).assembleAndPersistItems(any(), any(), any(), any());
        verify(dispatcher, never()).dispatchScheduledByChannel(any(), any(), any(), any());
    }

    private ScheduledPushTask task(
            SubscriptionService subscriptions,
            SubscriptionPreferences preferences,
            PushChannelService channels,
            ReportAssemblyService assembly,
            PushDispatcher dispatcher,
            UserMapper users) {
        return new ScheduledPushTask(subscriptions, preferences, channels, assembly, dispatcher, users, Runnable::run);
    }

    private SubscriptionDTO.TopicScheduleItemDTO topic(String name, List<Long> channelIds) {
        SubscriptionDTO.TopicScheduleItemDTO item = new SubscriptionDTO.TopicScheduleItemDTO();
        item.setTopic(name);
        item.setEnabled(true);
        item.setTime("08:15");
        item.setChannelIds(channelIds);
        return item;
    }

    private PushChannel channel(long id) {
        PushChannel channel = new PushChannel();
        channel.setId(id);
        channel.setEnabled(true);
        return channel;
    }

    private Subscription subscription(long userId) {
        Subscription subscription = new Subscription();
        subscription.setUserId(userId);
        return subscription;
    }

    private User user(long id) {
        User user = new User();
        user.setId(id);
        user.setEnabled(true);
        user.setAccountType(User.ACCOUNT_NORMAL);
        return user;
    }

    private Report report(String content) {
        Report report = new Report();
        report.setId(10L);
        report.setEdition(Report.PERSONAL);
        report.setContent(content);
        return report;
    }
}

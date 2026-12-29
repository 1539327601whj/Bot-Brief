package com.ai.daily.task;

import com.ai.daily.dto.SubscriptionDTO;
import com.ai.daily.entity.PushChannel;
import com.ai.daily.entity.Report;
import com.ai.daily.entity.Subscription;
import com.ai.daily.entity.User;
import com.ai.daily.mapper.UserMapper;
import com.ai.daily.service.ChannelIds;
import com.ai.daily.service.PushChannelService;
import com.ai.daily.service.ReportAssemblyService;
import com.ai.daily.service.ReportWindows;
import com.ai.daily.service.SubscriptionPreferences;
import com.ai.daily.service.SubscriptionService;
import com.ai.daily.service.push.PushDispatcher;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 每分钟扫描订阅，按用户选定的时刻拼装并推送。
 * <ul>
 *   <li>各渠道独立判定自身绑定主题的就绪状态，已完整就绪渠道立即发送，不被其他渠道阻塞；</li>
 *   <li>渠道主题未就绪时严禁回退包含其他主题的网页简报（杜绝跨渠道串发）；</li>
 *   <li>同一渠道绑定多主题且仅部分就绪时，在宽限等待窗（默认 10 分钟）内暂缓占用幂等锁，待迟到主题就绪后合发；
 *       超过宽限期仍缺主题则发已有内容并显式标注缺失主题；</li>
 *   <li>幂等键仍按「日期 + 展示时刻 + 用户 + 渠道」去重，不重复骚扰用户；Demo/停用账号严格跳过。</li>
 * </ul>
 */
@Slf4j
@Component
public class ScheduledPushTask {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    public static final int DEFAULT_CHANNEL_WAIT_TIMEOUT_MINUTES = 10;

    private final SubscriptionService subscriptionService;
    private final SubscriptionPreferences subscriptionPreferences;
    private final PushChannelService pushChannelService;
    private final ReportAssemblyService reportAssemblyService;
    private final PushDispatcher pushDispatcher;
    private final UserMapper userMapper;
    private final Executor pushDispatchExecutor;
    private final int channelWaitTimeoutMinutes;
    private final Clock clock;

    public ScheduledPushTask(SubscriptionService subscriptionService,
                             SubscriptionPreferences subscriptionPreferences,
                             PushChannelService pushChannelService,
                             ReportAssemblyService reportAssemblyService,
                             PushDispatcher pushDispatcher,
                             UserMapper userMapper,
                             Executor pushDispatchExecutor) {
        this(subscriptionService, subscriptionPreferences, pushChannelService, reportAssemblyService,
                pushDispatcher, userMapper, pushDispatchExecutor,
                DEFAULT_CHANNEL_WAIT_TIMEOUT_MINUTES, Clock.system(ZONE));
    }

    @Autowired
    public ScheduledPushTask(SubscriptionService subscriptionService,
                             SubscriptionPreferences subscriptionPreferences,
                             PushChannelService pushChannelService,
                             ReportAssemblyService reportAssemblyService,
                             PushDispatcher pushDispatcher,
                             UserMapper userMapper,
                             @Qualifier("pushDispatchExecutor") Executor pushDispatchExecutor,
                             @Value("${push.channel-wait-timeout-minutes:10}") int channelWaitTimeoutMinutes) {
        this(subscriptionService, subscriptionPreferences, pushChannelService, reportAssemblyService,
                pushDispatcher, userMapper, pushDispatchExecutor, channelWaitTimeoutMinutes, Clock.system(ZONE));
    }

    ScheduledPushTask(SubscriptionService subscriptionService,
                      SubscriptionPreferences subscriptionPreferences,
                      PushChannelService pushChannelService,
                      ReportAssemblyService reportAssemblyService,
                      PushDispatcher pushDispatcher,
                      UserMapper userMapper,
                      Executor pushDispatchExecutor,
                      int channelWaitTimeoutMinutes,
                      Clock clock) {
        this.subscriptionService = subscriptionService;
        this.subscriptionPreferences = subscriptionPreferences;
        this.pushChannelService = pushChannelService;
        this.reportAssemblyService = reportAssemblyService;
        this.pushDispatcher = pushDispatcher;
        this.userMapper = userMapper;
        this.pushDispatchExecutor = pushDispatchExecutor != null ? pushDispatchExecutor : Runnable::run;
        this.channelWaitTimeoutMinutes = Math.max(0, channelWaitTimeoutMinutes);
        this.clock = clock != null ? clock : Clock.system(ZONE);
    }

    @Scheduled(cron = "0 * * * * *", zone = "Asia/Shanghai")
    public void tick() {
        ZonedDateTime now = ZonedDateTime.now(clock).withZoneSameInstant(ZONE);
        dispatchDue(now.toLocalTime().withSecond(0).withNano(0), now.toLocalDate(), null);
    }

    public void catchUpToday(LocalDate date) {
        ZonedDateTime now = ZonedDateTime.now(clock).withZoneSameInstant(ZONE);
        LocalDate targetDate = date != null ? date : now.toLocalDate();
        if (!targetDate.equals(now.toLocalDate())) return;
        dispatchDue(now.toLocalTime().withSecond(0).withNano(0), targetDate, null);
    }

    void dispatchDue(LocalTime now, LocalDate date) {
        dispatchDue(now, date, null);
    }

    public void catchUpUser(Subscription subscription, LocalDate date, LocalTime displayTime) {
        if (subscription == null || date == null || displayTime == null) return;
        ZonedDateTime current = ZonedDateTime.now(clock).withZoneSameInstant(ZONE);
        LocalDate today = current.toLocalDate();
        LocalTime nowMinute = current.toLocalTime().withSecond(0).withNano(0);
        LocalTime slotMinute = displayTime.withSecond(0).withNano(0);
        if (date.isAfter(today) || (date.equals(today) && slotMinute.isAfter(nowMinute))) {
            log.debug("补发跳过：展示时刻还没到 user={} date={} time={}",
                    subscription.getUserId(), date, displayTime);
            return;
        }
        User user = userMapper.selectById(subscription.getUserId());
        if (user == null
                || !Boolean.TRUE.equals(user.getEnabled())
                || User.ACCOUNT_DEMO.equals(user.getAccountType())) {
            log.debug("补发跳过：用户不存在/已停用/Demo user={} date={} time={}",
                    subscription.getUserId(), date, displayTime);
            return;
        }
        LocalTime effectiveNow = date.isBefore(today) ? LocalTime.of(23, 59) : nowMinute;
        dispatchAt(subscription, date, slotMinute, effectiveNow);
    }

    void dispatchDue(LocalTime now, LocalDate date, Duration maxLateness) {
        List<Subscription> due = subscriptionService.findDueThrough(now, date, maxLateness);
        if (due.isEmpty()) {
            log.debug("本轮无到期订阅 now={} date={}", now, date);
            return;
        }

        Map<Long, User> users = userMapper.selectBatchIds(
                        due.stream().map(Subscription::getUserId).collect(Collectors.toSet()))
                .stream()
                .collect(Collectors.toMap(User::getId, Function.identity()));
        due = due.stream()
                .filter(s -> {
                    User user = users.get(s.getUserId());
                    return user != null
                            && Boolean.TRUE.equals(user.getEnabled())
                            && !User.ACCOUNT_DEMO.equals(user.getAccountType());
                })
                .toList();
        if (due.isEmpty()) {
            log.debug("到期订阅的用户全部不可用（不存在/已停用/Demo），跳过 now={} date={}", now, date);
            return;
        }

        for (Subscription subscription : due) {
            for (LocalTime displayTime : subscriptionPreferences.dueDisplayTimes(subscription, now, maxLateness, date)) {
                dispatchAt(subscription, date, displayTime, now);
            }
        }
    }

    private void dispatchAt(Subscription subscription, LocalDate date, LocalTime displayTime, LocalTime now) {
        String slot = ReportWindows.format(displayTime);
        try {
            List<SubscriptionDTO.TopicScheduleItemDTO> items =
                    subscriptionPreferences.enabledTopicItemsAt(subscription, displayTime, date);
            if (items.isEmpty()) {
                log.info("[{}] user={} 该时刻没有主题，跳过", slot, subscription.getUserId());
                return;
            }
            List<String> allTopics = items.stream().map(SubscriptionDTO.TopicScheduleItemDTO::getTopic).toList();
            Report persisted = reportAssemblyService.assembleAndPersistItems(
                    subscription.getUserId(), date, displayTime, items);
            if (persisted == null) {
                log.warn("[{}] user={} 勾选了 {} 个主题但暂无可拼装段落", slot, subscription.getUserId(), allTopics.size());
                return;
            }

            List<PushChannel> channels = pushChannelService.listEnabledByUser(subscription.getUserId());
            Map<Long, List<SubscriptionDTO.TopicScheduleItemDTO>> itemsByChannel = new LinkedHashMap<>();
            List<Long> boundIds = new ArrayList<>();
            for (SubscriptionDTO.TopicScheduleItemDTO item : items) {
                List<Long> channelIds = ChannelIds.coerceAll(item.getChannelIds());
                boundIds.addAll(channelIds);
                for (Long channelId : channelIds) {
                    PushChannel matched = ChannelIds.find(channels, channelId);
                    if (matched != null) {
                        itemsByChannel.computeIfAbsent(matched.getId(), ignored -> new ArrayList<>()).add(item);
                    }
                }
            }
            if (itemsByChannel.isEmpty()) {
                if (!boundIds.isEmpty()) {
                    log.warn("[{}] user={} 已入库网页简报，绑定渠道 {} 与已启用渠道不匹配",
                            slot, subscription.getUserId(), boundIds);
                } else {
                    log.info("[{}] user={} 已入库网页简报，未绑定渠道，仅网页", slot, subscription.getUserId());
                }
                return;
            }

            boolean waitTimedOut = isChannelWaitTimedOut(date, displayTime, now);
            Map<Long, Report> reportsByChannel = new LinkedHashMap<>();
            for (Map.Entry<Long, List<SubscriptionDTO.TopicScheduleItemDTO>> entry : itemsByChannel.entrySet()) {
                Long channelId = entry.getKey();
                List<SubscriptionDTO.TopicScheduleItemDTO> channelItems = entry.getValue();
                Report readyReport = resolveChannelReport(
                        subscription.getUserId(), slot, channelId, persisted, date, displayTime,
                        items, channelItems, waitTimedOut);
                if (readyReport != null) {
                    reportsByChannel.put(channelId, readyReport);
                }
            }

            if (reportsByChannel.isEmpty()) {
                log.info("[{}] user={} 本轮无满足发送条件的渠道（等待缺失主题就绪）", slot, subscription.getUserId());
                return;
            }

            final Map<Long, Report> outbound = Map.copyOf(reportsByChannel);
            pushDispatchExecutor.execute(() -> {
                try {
                    PushDispatcher.DispatchResult result = pushDispatcher.dispatchScheduledByChannel(
                            subscription.getUserId(), outbound, slot, date);
                    log.info("[{}] user={} interests={} channels={} 分发结果 total={} ok={} fail={} skipped={}",
                            slot, subscription.getUserId(), items.size(), outbound.size(),
                            result.total(), result.ok(), result.fail(), result.skipped());
                } catch (Exception e) {
                    log.error("[{}] user={} 异步分发异常", slot, subscription.getUserId(), e);
                }
            });
        } catch (Exception e) {
            log.error("[{}] user={} 分发异常", slot, subscription.getUserId(), e);
        }
    }

    private Report resolveChannelReport(
            Long userId,
            String slot,
            Long channelId,
            Report persisted,
            LocalDate date,
            LocalTime displayTime,
            List<SubscriptionDTO.TopicScheduleItemDTO> allSlotItems,
            List<SubscriptionDTO.TopicScheduleItemDTO> channelItems,
            boolean waitTimedOut) {
        ReportAssemblyService.ChannelAssemblyResult assembled = reportAssemblyService.assembleChannelItems(
                persisted.getId(), date, displayTime, channelItems, waitTimedOut);
        if (assembled != null) {
            if (assembled.isComplete()) {
                return assembled.report();
            }
            if (!assembled.hasContent()) {
                log.warn("[{}] user={} channel={} 绑定主题 {} 均未就绪，跳过推送并禁止回退整份网页简报",
                        slot, userId, channelId, assembled.missingTopics());
                return null;
            }
            if (waitTimedOut) {
                log.warn("[{}] user={} channel={} 超过宽限等待 {} 分钟，按部分就绪发送（已就绪={} 缺失={}）",
                        slot, userId, channelId, channelWaitTimeoutMinutes,
                        assembled.readyTopics(), assembled.missingTopics());
                return assembled.report();
            }
            log.info("[{}] user={} channel={} 部分就绪（{}/{}，缺失={}），等待迟到主题后合发",
                    slot, userId, channelId, assembled.readyTopics().size(),
                    assembled.expectedTopics().size(), assembled.missingTopics());
            return null;
        }

        // 仅用于兼容未 stub assembleChannelItems 的旧式 mock 调用方：依然严禁跨主题回退整份网页简报
        Report personalized = reportAssemblyService.assembleEphemeralItems(
                persisted.getId(), date, displayTime, channelItems);
        if (personalized != null) {
            return personalized;
        }
        if (sameTopicScope(allSlotItems, channelItems)) {
            return persisted;
        }
        log.warn("[{}] user={} channel={} 渠道专属拼装为空且主题范围与网页简报不一致，拒绝回退以防串发",
                slot, userId, channelId);
        return null;
    }

    boolean isChannelWaitTimedOut(LocalDate date, LocalTime displayTime, LocalTime now) {
        if (channelWaitTimeoutMinutes <= 0) return true;
        if (date == null || displayTime == null || now == null) return false;
        LocalDateTime scheduledAt = LocalDateTime.of(date, displayTime.withSecond(0).withNano(0));
        LocalDateTime currentAt = LocalDateTime.of(date, now.withSecond(0).withNano(0));
        LocalDateTime deadline = scheduledAt.plusMinutes(channelWaitTimeoutMinutes);
        LocalDateTime dayEnd = LocalDateTime.of(date, LocalTime.of(23, 59));
        if (deadline.isAfter(dayEnd)) {
            deadline = dayEnd;
        }
        return !currentAt.isBefore(deadline);
    }

    static boolean sameTopicScope(
            List<SubscriptionDTO.TopicScheduleItemDTO> slotItems,
            List<SubscriptionDTO.TopicScheduleItemDTO> channelItems) {
        Set<String> slotTopics = normalizedTopicSet(slotItems);
        Set<String> channelTopics = normalizedTopicSet(channelItems);
        return !slotTopics.isEmpty() && slotTopics.equals(channelTopics);
    }

    private static Set<String> normalizedTopicSet(List<SubscriptionDTO.TopicScheduleItemDTO> items) {
        Set<String> set = new LinkedHashSet<>();
        if (items == null) return set;
        for (SubscriptionDTO.TopicScheduleItemDTO item : items) {
            if (item == null || item.getTopic() == null || item.getTopic().isBlank()) continue;
            set.add(item.getTopic().trim().toLowerCase(Locale.ROOT));
        }
        return set;
    }
}

package com.ai.daily.service.impl;

import com.ai.daily.entity.PushLog;
import com.ai.daily.mapper.PushLogMapper;
import com.ai.daily.service.PushLogService;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;

@Slf4j
@Service
public class PushLogServiceImpl extends ServiceImpl<PushLogMapper, PushLog> implements PushLogService {

    private static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");
    private static final int ERROR_MAX_LENGTH = 1000;

    @Override
    public List<PushLog> recentByUser(Long userId, int limit) {
        LambdaQueryWrapper<PushLog> w = new LambdaQueryWrapper<>();
        w.eq(PushLog::getUserId, userId)
                .orderByDesc(PushLog::getPushedAt)
                .last("LIMIT " + Math.max(1, Math.min(limit, 500)));
        return this.list(w);
    }

    @Override
    public void record(Long userId, Long reportId, Long channelId, String channelType,
                       boolean success, String errorMessage) {
        record(userId, reportId, channelId, channelType, success, errorMessage, null);
    }

    @Override
    public void record(Long userId, Long reportId, Long channelId, String channelType,
                       boolean success, String errorMessage, String dispatchKey) {
        log.debug("推送记录写入 user={} report_id={} channel_id={} channel_type={} success={}",
                userId, reportId, channelId, channelType, success);
        PushLog log = newLog(userId, reportId, channelId, channelType);
        log.setStatus(success ? "success" : "failed");
        log.setErrorMessage(sanitizeError(errorMessage));
        if (dispatchKey != null && !dispatchKey.isBlank()) {
            log.setDispatchKey(dispatchKey);
        }
        this.save(log);
    }

    @Override
    public Long claimScheduled(Long userId, Long reportId, Long channelId, String channelType, String dispatchKey) {
        if (dispatchKey == null || dispatchKey.isBlank()) return null;
        PushLog existing = getOne(new LambdaQueryWrapper<PushLog>()
                .eq(PushLog::getDispatchKey, dispatchKey)
                .last("LIMIT 1"));
        if (existing != null) {
            if (!canRetry(existing)) {
                log.info("幂等命中跳过 dispatch_key={} channel_id={}", dispatchKey, channelId);
                return null;
            }
            return tryClaimRetry(existing, reportId, dispatchKey, "重试");
        }
        log.debug("认领推送记录，新建 sending dispatch_key={} channel_id={}", dispatchKey, channelId);
        PushLog log = newLog(userId, reportId, channelId, channelType);
        log.setStatus("sending");
        log.setDispatchKey(dispatchKey);
        try {
            return baseMapper.insert(log) == 1 ? log.getId() : null;
        } catch (DuplicateKeyException e) {
            PushLog raced = getOne(new LambdaQueryWrapper<PushLog>()
                    .eq(PushLog::getDispatchKey, dispatchKey)
                    .last("LIMIT 1"));
            if (raced == null || !canRetry(raced)) return null;
            return tryClaimRetry(raced, reportId, dispatchKey, "并发冲突重试");
        }
    }

    private Long tryClaimRetry(PushLog target, Long reportId, String dispatchKey, String reason) {
        LocalDateTime now = LocalDateTime.now(BEIJING);
        LocalDateTime staleCutoff = now.minusMinutes(2);
        UpdateWrapper<PushLog> cas = new UpdateWrapper<PushLog>()
                .eq("id", target.getId())
                .and(w -> w.eq("status", "failed")
                        .or(s -> s.eq("status", "sending")
                                .and(t -> t.isNull("pushed_at")
                                        .or().lt("pushed_at", staleCutoff))))
                .set("report_id", reportId)
                .set("status", "sending")
                .set("error_message", null)
                .set("pushed_at", now);
        log.debug("推送记录 CAS 置为 sending（{}） dispatch_key={} log_id={}", reason, dispatchKey, target.getId());
        return update(cas) ? target.getId() : null;
    }

    private static boolean canRetry(PushLog existing) {
        if (existing == null || "success".equals(existing.getStatus())) return false;
        if ("failed".equals(existing.getStatus())) return true;
        LocalDateTime pushedAt = existing.getPushedAt();
        return pushedAt == null
                || pushedAt.isBefore(LocalDateTime.now(BEIJING).minusMinutes(2));
    }

    @Override
    public void markSuccess(Long logId) {
        PushLog update = new PushLog();
        update.setId(logId);
        update.setStatus("success");
        update.setErrorMessage(null);
        updateById(update);
    }

    @Override
    public void markFailed(Long logId, String errorMessage) {
        PushLog update = new PushLog();
        update.setId(logId);
        update.setStatus("failed");
        update.setErrorMessage(sanitizeError(errorMessage));
        updateById(update);
    }

    private PushLog newLog(Long userId, Long reportId, Long channelId, String channelType) {
        PushLog log = new PushLog();
        log.setUserId(userId);
        log.setReportId(reportId);
        log.setChannelId(channelId);
        log.setChannelType(channelType);
        log.setPushedAt(LocalDateTime.now(BEIJING));
        return log;
    }

    private String sanitizeError(String errorMessage) {
        if (errorMessage == null || errorMessage.isBlank()) return null;
        String sanitized = errorMessage.replaceAll("[\\r\\n\\t]+", " ").trim();
        return sanitized.length() > ERROR_MAX_LENGTH
                ? sanitized.substring(0, ERROR_MAX_LENGTH)
                : sanitized;
    }
}

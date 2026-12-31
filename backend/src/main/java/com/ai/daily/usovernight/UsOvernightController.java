package com.ai.daily.usovernight;

import com.ai.daily.dto.Result;
import com.ai.daily.security.SecurityUtils;
import com.ai.daily.usovernight.UsOvernightDTO.OutcomeRefreshResponse;
import com.ai.daily.usovernight.UsOvernightDTO.PushResponse;
import com.ai.daily.usovernight.UsOvernightDTO.UsOvernightBriefingView;
import com.ai.daily.usovernight.UsOvernightDTO.VerificationLedgerView;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;

/**
 * 「美股隔夜复盘与 A 股开盘观察」REST 接口（权限沿用盘前模块，ADR-043）。
 */
@Slf4j
@RestController
@RequestMapping("/api/us-overnight")
@RequiredArgsConstructor
public class UsOvernightController {

    private final UsOvernightService usOvernightService;

    @GetMapping("/latest")
    public Result<UsOvernightBriefingView> latest(
            @RequestParam(name = "date", required = false) String date,
            @RequestParam(name = "usDate", required = false) String usDate) {
        if (!SecurityUtils.canReadPublicDigest()) {
            return Result.error(403, "美股隔夜复盘仅管理员和公开 Demo 可见");
        }
        try {
            boolean demo = SecurityUtils.isDemo() && !SecurityUtils.isAdmin();
            return Result.ok(usOvernightService.getBriefing(parseDate(date), parseDate(usDate), demo));
        } catch (IllegalArgumentException e) {
            return Result.error(400, "日期格式不正确，请使用 YYYY-MM-DD");
        } catch (RuntimeException e) {
            log.error("读取美股隔夜复盘失败", e);
            return Result.error(500, "读取美股隔夜复盘失败：" + e.getMessage());
        }
    }

    @PostMapping("/generate")
    public Result<UsOvernightBriefingView> generate(@RequestParam(name = "date", required = false) String date) {
        if (!SecurityUtils.isAdmin()) {
            return Result.error(403, "仅管理员可触发美股隔夜复盘重算");
        }
        try {
            return Result.ok(usOvernightService.generateBriefing(
                    parseDate(date), UsOvernightDTO.STAGE_MANUAL_REFRESH, true));
        } catch (IllegalArgumentException e) {
            return Result.error(400, "日期格式不正确，请使用 YYYY-MM-DD");
        } catch (RuntimeException e) {
            log.error("生成美股隔夜复盘失败", e);
            return Result.error(500, "生成美股隔夜复盘失败：" + e.getMessage());
        }
    }

    @PostMapping("/refresh-outcomes")
    public Result<OutcomeRefreshResponse> refreshOutcomes(@RequestParam(name = "date", required = false) String date) {
        if (!SecurityUtils.isAdmin()) {
            return Result.error(403, "仅管理员可触发开盘/10:00/收盘核验刷新");
        }
        try {
            return Result.ok(usOvernightService.refreshOutcomesNow(parseDate(date)));
        } catch (IllegalArgumentException e) {
            return Result.error(400, "日期格式不正确，请使用 YYYY-MM-DD");
        } catch (RuntimeException e) {
            log.error("刷新美股隔夜盘中核验失败", e);
            return Result.error(500, "刷新核验失败：" + e.getMessage());
        }
    }

    @PostMapping("/push")
    public Result<PushResponse> push(@RequestParam(name = "date", required = false) String date) {
        if (SecurityUtils.isDemo() && !SecurityUtils.isAdmin()) {
            return Result.error(403, "公开演示账号不支持触发消息推送");
        }
        if (!SecurityUtils.isAdmin()) {
            return Result.error(403, "仅管理员可手动推送美股隔夜复盘");
        }
        try {
            return Result.ok(usOvernightService.pushNow(SecurityUtils.requireUserId(), parseDate(date)));
        } catch (IllegalArgumentException e) {
            return Result.error(400, e.getMessage());
        } catch (RuntimeException e) {
            log.error("手动推送美股隔夜复盘失败", e);
            return Result.error(500, "手动推送失败：" + e.getMessage());
        }
    }

    @GetMapping("/verification")
    public Result<VerificationLedgerView> verification(@RequestParam(name = "days", defaultValue = "30") int days) {
        if (!SecurityUtils.canReadPublicDigest()) {
            return Result.error(403, "跨市场传导验证账本仅管理员和公开 Demo 可见");
        }
        return Result.ok(usOvernightService.getVerificationLedger(days));
    }

    private static LocalDate parseDate(String raw) {
        if (raw == null || raw.isBlank()) return null;
        return LocalDate.parse(raw.trim());
    }
}

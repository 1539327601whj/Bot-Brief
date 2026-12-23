package com.ai.daily.intraday;

import com.ai.daily.dto.Result;
import com.ai.daily.intraday.IntradayBriefingDTO.IntradayBriefingView;
import com.ai.daily.intraday.IntradayBriefingDTO.IntradayPushResponse;
import com.ai.daily.security.SecurityUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;

/**
 * 交易日「盘中实时 ETF 作战简报（09:00 → 15:00）」REST 控制器（ADR-041）。
 */
@Slf4j
@RestController
@RequestMapping("/api/intraday-briefing")
@RequiredArgsConstructor
public class IntradayBriefingController {

    private final IntradayBriefingService intradayBriefingService;

    @GetMapping("/latest")
    public Result<IntradayBriefingView> latest(@RequestParam(name = "date", required = false) String date) {
        if (!SecurityUtils.canReadPublicDigest()) {
            return Result.error(403, "盘中实时作战简报仅管理员和公开 Demo 可见");
        }
        try {
            boolean demo = SecurityUtils.isDemo() && !SecurityUtils.isAdmin();
            Long userId = demo ? null : SecurityUtils.currentUserId();
            LocalDate parsed = parseDate(date);
            return Result.ok(intradayBriefingService.getBriefing(userId, parsed, demo));
        } catch (IllegalArgumentException e) {
            return Result.error(400, "日期格式不正确，请使用 YYYY-MM-DD");
        } catch (RuntimeException e) {
            log.error("读取盘中实时作战简报失败", e);
            return Result.error(500, "读取盘中实时作战简报失败：" + e.getMessage());
        }
    }

    @PostMapping("/generate")
    public Result<IntradayBriefingView> generate(@RequestParam(name = "date", required = false) String date) {
        if (!SecurityUtils.isAdmin()) {
            return Result.error(403, "仅管理员可手动触发盘中实时抓取与 DeepSeek 总结");
        }
        try {
            LocalDate parsed = parseDate(date);
            return Result.ok(intradayBriefingService.generate(
                    SecurityUtils.currentUserId(), parsed, true, "MANUAL", true));
        } catch (IllegalArgumentException e) {
            return Result.error(400, "日期格式不正确，请使用 YYYY-MM-DD");
        } catch (RuntimeException e) {
            log.error("生成盘中实时作战简报失败", e);
            return Result.error(500, "生成盘中实时作战简报失败：" + e.getMessage());
        }
    }

    @PostMapping("/push")
    public Result<IntradayPushResponse> push(@RequestParam(name = "date", required = false) String date) {
        if (SecurityUtils.isDemo() && !SecurityUtils.isAdmin()) {
            return Result.error(403, "公开演示账号不支持触发消息推送");
        }
        if (!SecurityUtils.isAdmin()) {
            return Result.error(403, "仅管理员可推送盘中实时作战简报");
        }
        try {
            LocalDate parsed = parseDate(date);
            return Result.ok(intradayBriefingService.pushNow(SecurityUtils.requireUserId(), parsed));
        } catch (IllegalArgumentException e) {
            return Result.error(400, e.getMessage());
        } catch (RuntimeException e) {
            log.error("推送盘中实时作战简报失败", e);
            return Result.error(500, "推送盘中实时作战简报失败：" + e.getMessage());
        }
    }

    private static LocalDate parseDate(String raw) {
        if (raw == null || raw.isBlank()) return null;
        return LocalDate.parse(raw.trim());
    }
}

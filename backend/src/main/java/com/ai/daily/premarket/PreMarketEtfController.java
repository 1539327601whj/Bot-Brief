package com.ai.daily.premarket;

import com.ai.daily.dto.Result;
import com.ai.daily.premarket.PreMarketEtfDTO.AuctionCheckResponse;
import com.ai.daily.premarket.PreMarketEtfDTO.PreMarketBriefingView;
import com.ai.daily.premarket.PreMarketEtfDTO.PreMarketPushResponse;
import com.ai.daily.premarket.PreMarketEtfDTO.PreMarketTrackStats;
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
 * 交易日「盘前 ETF 作战简报」REST 控制器（ADR-038）。
 *
 * <ul>
 *   <li>{@code GET /api/pre-market/latest}：零外呼读取已归档盘前简报（管理员与公开 Demo 可读，自动叠加个人持仓/自选标识）；</li>
 *   <li>{@code POST /api/pre-market/generate}：立即重新生成并归档盘前简报（仅管理员，拦截 Demo）；</li>
 *   <li>{@code POST /api/pre-market/auction-check}：触发 09:26 集合竞价防追高校验（仅管理员，拦截 Demo）；</li>
 *   <li>{@code POST /api/pre-market/push}：手动将紧凑版盘前简报推送到已启用渠道（正式登录账号，拦截 Demo）；</li>
 *   <li>{@code GET /api/pre-market/track-stats}：读取近 30 天盘前建议 T+0/T+3/T+5 真实兑现统计。</li>
 * </ul>
 */
@Slf4j
@RestController
@RequestMapping("/api/pre-market")
@RequiredArgsConstructor
public class PreMarketEtfController {

    private final PreMarketEtfService preMarketEtfService;

    @GetMapping("/latest")
    public Result<PreMarketBriefingView> latest(@RequestParam(name = "date", required = false) String date) {
        if (!SecurityUtils.canReadPublicDigest()) {
            return Result.error(403, "盘前 ETF 作战简报仅管理员和公开 Demo 可见");
        }
        try {
            boolean demo = SecurityUtils.isDemo() && !SecurityUtils.isAdmin();
            Long userId = demo ? null : SecurityUtils.currentUserId();
            LocalDate parsed = parseDate(date);
            return Result.ok(preMarketEtfService.getBriefing(userId, parsed, demo));
        } catch (IllegalArgumentException e) {
            return Result.error(400, "日期格式不正确，请使用 YYYY-MM-DD");
        } catch (RuntimeException e) {
            log.error("读取盘前 ETF 作战简报失败", e);
            return Result.error(500, "读取盘前 ETF 作战简报失败：" + e.getMessage());
        }
    }

    @PostMapping("/generate")
    public Result<PreMarketBriefingView> generate(@RequestParam(name = "date", required = false) String date) {
        if (!SecurityUtils.isAdmin()) {
            return Result.error(403, "仅管理员可触发全市场盘前 ETF 简报实时重算与 AI 总结");
        }
        try {
            LocalDate parsed = parseDate(date);
            return Result.ok(preMarketEtfService.generate(SecurityUtils.currentUserId(), parsed, true));
        } catch (IllegalArgumentException e) {
            return Result.error(400, "日期格式不正确，请使用 YYYY-MM-DD");
        } catch (RuntimeException e) {
            log.error("生成盘前 ETF 作战简报失败", e);
            return Result.error(500, "生成盘前 ETF 作战简报失败：" + e.getMessage());
        }
    }

    @PostMapping("/auction-check")
    public Result<AuctionCheckResponse> auctionCheck(@RequestParam(name = "date", required = false) String date) {
        if (!SecurityUtils.isAdmin()) {
            return Result.error(403, "仅管理员可触发 09:26 集合竞价防追高校验");
        }
        try {
            LocalDate parsed = parseDate(date);
            return Result.ok(preMarketEtfService.runAuctionCheck(parsed, false));
        } catch (IllegalArgumentException e) {
            return Result.error(400, "日期格式不正确，请使用 YYYY-MM-DD");
        } catch (RuntimeException e) {
            log.error("执行集合竞价防追高校验失败", e);
            return Result.error(500, "执行集合竞价核验失败：" + e.getMessage());
        }
    }

    @PostMapping("/push")
    public Result<PreMarketPushResponse> push(@RequestParam(name = "date", required = false) String date) {
        if (SecurityUtils.isDemo() && !SecurityUtils.isAdmin()) {
            return Result.error(403, "公开演示账号不支持触发消息推送");
        }
        if (!SecurityUtils.isAdmin()) {
            return Result.error(403, "仅管理员可推送全市场盘前 ETF 作战简报");
        }
        try {
            LocalDate parsed = parseDate(date);
            return Result.ok(preMarketEtfService.pushNow(SecurityUtils.requireUserId(), parsed));
        } catch (IllegalArgumentException e) {
            return Result.error(400, e.getMessage());
        } catch (RuntimeException e) {
            log.error("推送盘前 ETF 作战简报失败", e);
            return Result.error(500, "推送盘前 ETF 作战简报失败：" + e.getMessage());
        }
    }

    @GetMapping("/track-stats")
    public Result<PreMarketTrackStats> trackStats(
            @RequestParam(name = "days", defaultValue = "30") int days) {
        if (!SecurityUtils.canReadPublicDigest()) {
            return Result.error(403, "盘前验证账本仅管理员和公开 Demo 可见");
        }
        return Result.ok(preMarketEtfService.getTrackStats(days));
    }

    private static LocalDate parseDate(String raw) {
        if (raw == null || raw.isBlank()) return null;
        return LocalDate.parse(raw.trim());
    }
}

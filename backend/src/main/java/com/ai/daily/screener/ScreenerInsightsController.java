package com.ai.daily.screener;

import com.ai.daily.dto.Result;
import com.ai.daily.security.SecurityUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Optional;

/**
 * 「低估精选」扩展只读分析端点：行业经营截面汇总、核心池阈值观察与历史快照事后复盘回看。
 *
 * <p>全部端点 **100% 零外部网络请求**（只读本地预取库与数仓），对管理员与公开 Demo 安全开放，
 * 独立成类以保持 {@link StockScreenerController} 原有构造器契约完全稳定。
 */
@Slf4j
@RestController
@RequestMapping("/api/stock-screener")
@RequiredArgsConstructor
public class ScreenerInsightsController {

    private final IndustryMomentumService industryMomentumService;
    private final ScreenerHistoryReviewService historyReviewService;

    @GetMapping("/industry-momentum")
    public Result<IndustryMomentumRules.RadarView> industryMomentum() {
        if (!SecurityUtils.canReadPublicDigest()) {
            return Result.error(403, "行业截面观察仅管理员和 Demo 可见");
        }
        try {
            return Result.ok(industryMomentumService.industryRadar());
        } catch (RuntimeException e) {
            log.error("读取行业经营截面失败", e);
            return Result.error(500, "读取行业经营截面失败：" + e.getMessage());
        }
    }

    @GetMapping("/threshold-radar")
    public Result<IndustryMomentumService.ThresholdRadarView> thresholdRadar() {
        if (!SecurityUtils.canReadPublicDigest()) {
            return Result.error(403, "核心池阈值观察仅管理员和 Demo 可见");
        }
        try {
            return Result.ok(industryMomentumService.thresholdRadar());
        } catch (RuntimeException e) {
            log.error("读取核心池阈值观察失败", e);
            return Result.error(500, "读取核心池阈值观察失败：" + e.getMessage());
        }
    }

    @GetMapping("/history/{id}/review")
    public Result<ScreenerHistoryReviewService.ReviewView> reviewHistory(@PathVariable long id) {
        if (!SecurityUtils.canReadPublicDigest()) {
            return Result.error(403, "筛选历史回看仅管理员和 Demo 可见");
        }
        try {
            Optional<ScreenerHistoryReviewService.ReviewView> view = historyReviewService.review(id);
            if (view.isEmpty()) {
                return Result.error(404, "该次筛选历史不存在");
            }
            return Result.ok(view.get());
        } catch (RuntimeException e) {
            log.error("复盘低估精选历史失败 id={}", id, e);
            return Result.error(500, "复盘该次筛选历史失败：" + e.getMessage());
        }
    }
}

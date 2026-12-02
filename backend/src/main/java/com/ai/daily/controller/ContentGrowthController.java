package com.ai.daily.controller;

import com.ai.daily.dto.ContentGrowthDTO;
import com.ai.daily.dto.Result;
import com.ai.daily.entity.CompetitorAccount;
import com.ai.daily.entity.ContentAccount;
import com.ai.daily.entity.ContentWork;
import com.ai.daily.security.SecurityUtils;
import com.ai.daily.service.ContentAccountBindRules;
import com.ai.daily.service.ContentGrowthService;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Set;

@Slf4j
@RestController
@RequestMapping("/api/content-growth")
@RequiredArgsConstructor
public class ContentGrowthController {

    private static final Set<String> SUPPORTED_PLATFORMS = Set.of("douyin", "xiaohongshu", "kuaishou", "bilibili");

    private final ContentGrowthService contentGrowthService;

    @GetMapping("/accounts")
    public Result<List<ContentAccount>> listAccounts() {
        Long userId = currentUserId();
        if (userId == null) return Result.error(401, "未登录");
        return Result.ok(contentGrowthService.listAccounts(userId));
    }

    @PostMapping("/accounts")
    public Result<ContentAccount> createAccount(@RequestBody ContentGrowthDTO.AccountRequest request) {
        Long userId = currentUserId();
        if (userId == null) return Result.error(401, "未登录");
        String error = validateAccount(request);
        if (error != null) return Result.error(400, error);
        ContentAccount created = contentGrowthService.createAccount(userId, request);
        log.info("创建内容账号 user={} accountId={}", userId, created.getId());
        return Result.ok(created);
    }

    @PutMapping("/accounts/{id}")
    public Result<ContentAccount> updateAccount(@PathVariable Long id, @RequestBody ContentGrowthDTO.AccountRequest request) {
        Long userId = currentUserId();
        if (userId == null) return Result.error(401, "未登录");
        String error = validateAccount(request);
        if (error != null) return Result.error(400, error);
        try {
            return Result.ok(contentGrowthService.updateAccount(userId, id, request));
        } catch (IllegalArgumentException e) {
            return Result.error(404, e.getMessage());
        }
    }

    @DeleteMapping("/accounts/{id}")
    public Result<String> deleteAccount(@PathVariable Long id) {
        Long userId = currentUserId();
        if (userId == null) return Result.error(401, "未登录");
        try {
            contentGrowthService.deleteAccount(userId, id);
            return Result.ok("账号已删除", null);
        } catch (IllegalArgumentException e) {
            return Result.error(404, e.getMessage());
        }
    }

    @GetMapping("/works")
    public Result<Page<ContentGrowthDTO.WorkItem>> listWorks(
            @RequestParam(required = false) Long accountId,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "10") int size) {
        Long userId = currentUserId();
        if (userId == null) return Result.error(401, "未登录");
        return Result.ok(contentGrowthService.listWorks(userId, accountId, Math.max(1, page), Math.max(1, size)));
    }

    @PostMapping("/works")
    public Result<ContentWork> createWork(@RequestBody ContentGrowthDTO.WorkRequest request) {
        Long userId = currentUserId();
        if (userId == null) return Result.error(401, "未登录");
        String error = validateWork(request);
        if (error != null) return Result.error(400, error);
        try {
            return Result.ok(contentGrowthService.createWork(userId, request));
        } catch (IllegalArgumentException e) {
            return Result.error(404, e.getMessage());
        }
    }

    @PutMapping("/works/{id}")
    public Result<ContentWork> updateWork(@PathVariable Long id, @RequestBody ContentGrowthDTO.WorkRequest request) {
        Long userId = currentUserId();
        if (userId == null) return Result.error(401, "未登录");
        String error = validateWork(request);
        if (error != null) return Result.error(400, error);
        try {
            return Result.ok(contentGrowthService.updateWork(userId, id, request));
        } catch (IllegalArgumentException e) {
            return Result.error(404, e.getMessage());
        }
    }

    @DeleteMapping("/works/{id}")
    public Result<String> deleteWork(@PathVariable Long id) {
        Long userId = currentUserId();
        if (userId == null) return Result.error(401, "未登录");
        try {
            contentGrowthService.deleteWork(userId, id);
            return Result.ok("作品已删除", null);
        } catch (IllegalArgumentException e) {
            return Result.error(404, e.getMessage());
        }
    }

    @PostMapping("/works/import")
    public Result<ContentGrowthDTO.WorkImportResult> importWorks(@RequestBody ContentGrowthDTO.WorkImportRequest request) {
        Long userId = currentUserId();
        if (userId == null) return Result.error(401, "未登录");
        if (request == null || request.getAccountId() == null) return Result.error(400, "目标账号不能为空");
        if (request.getRows() == null || request.getRows().isEmpty()) return Result.error(400, "导入数据不能为空");
        if (request.getRows().size() > 500) return Result.error(400, "单次最多导入 500 条作品");
        String strategy = request.getConflictStrategy();
        if (strategy != null && !strategy.isBlank()
                && !"UPDATE".equalsIgnoreCase(strategy) && !"SKIP".equalsIgnoreCase(strategy)) {
            return Result.error(400, "重复处理策略只允许 UPDATE 或 SKIP");
        }
        try {
            ContentGrowthDTO.WorkImportResult result = contentGrowthService.importWorks(userId, request);
            log.info("作品批量导入完成 user={} accountId={} created={} updated={} skipped={}",
                    userId, request.getAccountId(), result.getCreated(), result.getUpdated(), result.getSkipped());
            return Result.ok(result);
        } catch (IllegalArgumentException e) {
            return Result.error(404, e.getMessage());
        }
    }

    @GetMapping("/overview")
    public Result<ContentGrowthDTO.Overview> overview(@RequestParam(required = false) Long accountId) {
        Long userId = currentUserId();
        if (userId == null) return Result.error(401, "未登录");
        try {
            return Result.ok(contentGrowthService.getOverview(userId, accountId));
        } catch (IllegalArgumentException e) {
            return Result.error(404, e.getMessage());
        }
    }

    @PostMapping("/ai/hot-analysis")
    public Result<ContentGrowthDTO.AiTextResponse> hotAnalysis(@RequestBody(required = false) ContentGrowthDTO.HotAnalysisRequest request) {
        Long userId = currentUserId();
        if (userId == null) return Result.error(401, "未登录");
        log.info("AI 内容增长接口调用 user={} endpoint={}", userId, "hot-analysis");
        try {
            return Result.ok(contentGrowthService.analyzeHotWork(userId, request));
        } catch (IllegalArgumentException e) {
            return Result.error(404, e.getMessage());
        }
    }

    @PostMapping("/ai/topic-recommendations")
    public Result<ContentGrowthDTO.AiTextResponse> topicRecommendations(@RequestBody(required = false) ContentGrowthDTO.TopicRequest request) {
        Long userId = currentUserId();
        if (userId == null) return Result.error(401, "未登录");
        log.info("AI 内容增长接口调用 user={} endpoint={}", userId, "topic-recommendations");
        try {
            return Result.ok(contentGrowthService.recommendTopics(userId, request));
        } catch (IllegalArgumentException e) {
            return Result.error(404, e.getMessage());
        }
    }

    @PostMapping("/ai/rewrite-advice")
    public Result<ContentGrowthDTO.AiTextResponse> rewriteAdvice(@RequestBody ContentGrowthDTO.RewriteRequest request) {
        Long userId = currentUserId();
        if (userId == null) return Result.error(401, "未登录");
        log.info("AI 内容增长接口调用 user={} endpoint={}", userId, "rewrite-advice");
        try {
            return Result.ok(contentGrowthService.rewriteAdvice(userId, request));
        } catch (IllegalArgumentException e) {
            return Result.error(404, e.getMessage());
        }
    }

    @GetMapping("/competitors")
    public Result<List<CompetitorAccount>> listCompetitors() {
        Long userId = currentUserId();
        if (userId == null) return Result.error(401, "未登录");
        return Result.ok(contentGrowthService.listCompetitors(userId));
    }

    @PostMapping("/competitors")
    public Result<CompetitorAccount> createCompetitor(@RequestBody ContentGrowthDTO.CompetitorRequest request) {
        Long userId = currentUserId();
        if (userId == null) return Result.error(401, "未登录");
        String error = validateCompetitor(request);
        if (error != null) return Result.error(400, error);
        return Result.ok(contentGrowthService.createCompetitor(userId, request));
    }

    @DeleteMapping("/competitors/{id}")
    public Result<String> deleteCompetitor(@PathVariable Long id) {
        Long userId = currentUserId();
        if (userId == null) return Result.error(401, "未登录");
        try {
            contentGrowthService.deleteCompetitor(userId, id);
            return Result.ok("竞品账号已删除", null);
        } catch (IllegalArgumentException e) {
            return Result.error(404, e.getMessage());
        }
    }

    private Long currentUserId() {
        return SecurityUtils.currentUserId();
    }

    private String validateAccount(ContentGrowthDTO.AccountRequest request) {
        if (request == null) return "请求不能为空";
        if (blank(request.getPlatform())) return "平台不能为空";
        if (!SUPPORTED_PLATFORMS.contains(request.getPlatform().trim())) return "不支持的内容平台";
        if (blank(request.getAccountName())) return "账号名不能为空";
        if (request.getAccountName().trim().length() > 120) return "账号名不能超过 120 个字符";
        String homepageError = ContentAccountBindRules.validateHomepage(request.getPlatform(), request.getHomepageUrl());
        if (homepageError != null) return homepageError;
        if (tooLong(request.getAvatarUrl(), 1000)) return "链接不能超过 1000 个字符";
        if (!isSafeOptionalHttpUrl(request.getAvatarUrl())) return "头像链接仅支持 http:// 或 https://";
        if (tooLong(request.getAccountPositioning(), 500)) return "账号定位不能超过 500 个字符";
        if (request.getFollowerCount() != null && request.getFollowerCount() < 0) return "粉丝数不能为负数";
        return null;
    }

    private String validateWork(ContentGrowthDTO.WorkRequest request) {
        if (request == null) return "请求不能为空";
        if (request.getAccountId() == null) return "账号不能为空";
        if (blank(request.getPlatform())) return "平台不能为空";
        if (!SUPPORTED_PLATFORMS.contains(request.getPlatform().trim())) return "不支持的内容平台";
        if (blank(request.getTitle())) return "作品标题不能为空";
        if (request.getTitle().trim().length() > 500) return "作品标题不能超过 500 个字符";
        if (tooLong(request.getWorkUrl(), 1000) || tooLong(request.getCoverUrl(), 1000)) return "链接不能超过 1000 个字符";
        if (!isSafeOptionalHttpUrl(request.getWorkUrl()) || !isSafeOptionalHttpUrl(request.getCoverUrl())) {
            return "作品与封面链接仅支持 http:// 或 https://";
        }
        if (tooLong(request.getContentType(), 40)) return "内容类型不能超过 40 个字符";
        if (hasNegative(request.getPlayCount(), request.getLikeCount(), request.getCommentCount(), request.getCollectCount(),
                request.getShareCount(), request.getFollowerGain())) return "数据指标不能为负数";
        return null;
    }

    private String validateCompetitor(ContentGrowthDTO.CompetitorRequest request) {
        if (request == null || blank(request.getPlatform()) || blank(request.getAccountName())) {
            return "平台和账号名不能为空";
        }
        if (!SUPPORTED_PLATFORMS.contains(request.getPlatform().trim())) return "不支持的内容平台";
        if (request.getAccountName().trim().length() > 120) return "账号名不能超过 120 个字符";
        if (tooLong(request.getHomepageUrl(), 1000)) return "主页链接不能超过 1000 个字符";
        if (!isSafeOptionalHttpUrl(request.getHomepageUrl())) return "主页链接仅支持 http:// 或 https://";
        if (tooLong(request.getNote(), 500)) return "备注不能超过 500 个字符";
        return null;
    }

    private boolean isSafeOptionalHttpUrl(String value) {
        if (value == null || value.isBlank()) return true;
        try {
            java.net.URI uri = java.net.URI.create(value.trim());
            String scheme = uri.getScheme();
            return scheme != null && ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                    && uri.getHost() != null && !uri.getHost().isBlank();
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private boolean tooLong(String value, int max) {
        return value != null && value.length() > max;
    }

    private boolean hasNegative(Long... values) {
        for (Long value : values) {
            if (value != null && value < 0) return true;
        }
        return false;
    }

    private boolean blank(String value) {
        return value == null || value.isBlank();
    }
}

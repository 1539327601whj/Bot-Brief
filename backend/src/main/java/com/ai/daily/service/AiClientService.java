package com.ai.daily.service;

import java.util.List;

public interface AiClientService {

    /**
     * 既有调用点用的默认读超时。**刻意留成 {@code int} 常量而不是改那条方法**：
     * 对话与内容生成原来跑在「Apache 默认 = 无限超时」上，把它们的超时一并收紧要单独评估，
     * 不该搭着「代码查询要个超时」这趟车一起改。
     */
    int DEFAULT_TIMEOUT_MS = 120_000;

    String chat(String prompt);

    /**
     * 带读超时的调用。**代码查询的深度解读走这条**：那个端点前面还有四路新闻外呼，
     * 大模型这一段无超时的话，一次卡住会把整页拖到浏览器先超时——
     * 而页面上连「是哪一段慢」都看不出来。
     *
     * @param timeoutMs 连接与读取的超时上限，毫秒
     */
    String chat(List<AiMessage> messages, double temperature, int maxTokens, int timeoutMs);

    /** 不带超时的重载走 {@link #DEFAULT_TIMEOUT_MS}，既有行为不变。 */
    default String chat(List<AiMessage> messages, double temperature, int maxTokens) {
        return chat(messages, temperature, maxTokens, DEFAULT_TIMEOUT_MS);
    }

    /** 带显式业务模块标签的调用重载（便于精准按模块统计用量与成本）。 */
    default String chat(String module, List<AiMessage> messages, double temperature, int maxTokens, int timeoutMs) {
        return chat(messages, temperature, maxTokens, timeoutMs);
    }

    /**
     * 统一识别 {@link com.ai.daily.service.impl.AiClientServiceImpl} 在未配置/超时/截断/异常时返回的降级提示文本，
     * 防止调用方仅按长度判非空把错误原文当成正常 AI 策略落库或外发推送。
     */
    static boolean isErrorReply(String reply) {
        if (reply == null || reply.isBlank()) return true;
        String trimmed = reply.trim();
        return trimmed.startsWith("AI 服务暂未配置")
                || trimmed.startsWith("AI 调用失败")
                || trimmed.startsWith("AI 返回里没有 choices")
                || trimmed.startsWith("AI 输出被 max_tokens")
                || trimmed.startsWith("AI 只返回了思考过程")
                || trimmed.startsWith("AI 暂未返回内容")
                || trimmed.startsWith("AI 未返回内容");
    }

    /** 将错误提示文本归类为低基数安全原因码（便于日志与统计，不含敏感原文）。 */
    static String classifyErrorReason(String reply) {
        if (reply == null || reply.isBlank()) return "empty_reply";
        String trimmed = reply.trim();
        if (trimmed.startsWith("AI 服务暂未配置")) return "not_configured";
        if (trimmed.startsWith("AI 返回里没有 choices")) return "missing_choices";
        if (trimmed.startsWith("AI 输出被 max_tokens")) return "max_tokens_truncated";
        if (trimmed.startsWith("AI 只返回了思考过程")) return "reasoning_only";
        if (trimmed.startsWith("AI 暂未返回内容") || trimmed.startsWith("AI 未返回内容")) return "empty_reply";
        if (trimmed.startsWith("AI 调用失败")) {
            String lower = trimmed.toLowerCase(java.util.Locale.ROOT);
            if (lower.contains("timeout") || lower.contains("timed out") || lower.contains("超时")) {
                return "timeout";
            }
            return "call_failed";
        }
        return "none";
    }

    record AiMessage(String role, String content) {
    }
}

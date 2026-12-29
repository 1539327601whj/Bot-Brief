package com.ai.daily.dto;

import lombok.Data;

import java.util.List;

/**
 * 对话响应 DTO
 */
@Data
public class ChatResponseDTO {

    private String answer;

    private List<SourceItem> sources;

    /** 是否发生 AI 降级/调用失败（前端应按错误态展示且不得拼入后续对话上下文）。 */
    private Boolean degraded;

    /** 降级/失败原因文案（脱敏后的安全提示）。 */
    private String errorMessage;

    @Data
    public static class SourceItem {
        private Long id;
        private String title;
        private String edition;
        private String createdAt;
        /** 可选：命中本地投研数仓事实快照时携带标的代码，前端点击可直达 /code-lookup?code=... */
        private String lookupCode;
    }
}

package com.ai.daily.service.impl;

import com.ai.daily.dto.ContentGrowthDTO;
import com.ai.daily.entity.ContentAccount;
import com.ai.daily.entity.ContentWork;
import com.ai.daily.mapper.CompetitorAccountMapper;
import com.ai.daily.mapper.ContentAccountMapper;
import com.ai.daily.mapper.ContentGrowthAnalysisMapper;
import com.ai.daily.mapper.ContentWorkMapper;
import com.ai.daily.service.AiClientService;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ContentGrowthAiFallbackTest {

    @Test
    void doesNotPersistErrorRepliesToAnalysisTableAcrossAllAiEndpoints() {
        ContentAccountMapper accounts = mock(ContentAccountMapper.class);
        ContentWorkMapper works = mock(ContentWorkMapper.class);
        ContentGrowthAnalysisMapper analyses = mock(ContentGrowthAnalysisMapper.class);
        CompetitorAccountMapper competitors = mock(CompetitorAccountMapper.class);
        AiClientService ai = mock(AiClientService.class);
        ContentGrowthServiceImpl service = new ContentGrowthServiceImpl(accounts, works, analyses, competitors, ai);

        ContentAccount account = new ContentAccount();
        account.setId(10L);
        account.setUserId(1L);
        account.setPlatform("douyin");
        account.setAccountName("测试号");
        ContentWork work = new ContentWork();
        work.setId(20L);
        work.setUserId(1L);
        work.setAccountId(10L);
        work.setTitle("高播放作品");
        work.setPlayCount(50000L);

        when(accounts.selectById(10L)).thenReturn(account);
        when(accounts.selectOne(any())).thenReturn(account);
        when(works.selectList(any())).thenReturn(List.of(work));
        when(ai.chat(anyString())).thenReturn(
                "AI 只返回了思考过程、没有正文（推理占满了 max_tokens 2048 的预算），把上限调大后重试。",
                "AI 调用失败：Read timed out",
                "AI 返回里没有 choices（模型名 deepseek-v4-flash 可能不对）：{}"
        );

        var hot = service.analyzeHotWork(1L, new ContentGrowthDTO.HotAnalysisRequest());
        var topic = service.recommendTopics(1L, new ContentGrowthDTO.TopicRequest());
        ContentGrowthDTO.RewriteRequest rewriteReq = new ContentGrowthDTO.RewriteRequest();
        rewriteReq.setDraftTitle("标题草稿");
        var rewrite = service.rewriteAdvice(1L, rewriteReq);

        assertThat(hot.getFallback()).isTrue();
        assertThat(topic.getFallback()).isTrue();
        assertThat(rewrite.getFallback()).isTrue();
        verify(analyses, never()).insert(any());
    }

    @Test
    void persistsValidAiReplyAndClassifiesErrorReasonsAccurately() {
        ContentAccountMapper accounts = mock(ContentAccountMapper.class);
        ContentWorkMapper works = mock(ContentWorkMapper.class);
        ContentGrowthAnalysisMapper analyses = mock(ContentGrowthAnalysisMapper.class);
        CompetitorAccountMapper competitors = mock(CompetitorAccountMapper.class);
        AiClientService ai = mock(AiClientService.class);
        ContentGrowthServiceImpl service = new ContentGrowthServiceImpl(accounts, works, analyses, competitors, ai);

        ContentAccount account = new ContentAccount();
        account.setId(10L);
        account.setUserId(1L);
        account.setPlatform("douyin");
        account.setAccountName("测试号");
        when(accounts.selectById(10L)).thenReturn(account);
        when(accounts.selectOne(any())).thenReturn(account);
        when(works.selectList(any())).thenReturn(List.of());
        when(ai.chat(anyString())).thenReturn("1. 标题优化建议：突出核心痛点与反差。");

        ContentGrowthDTO.RewriteRequest req = new ContentGrowthDTO.RewriteRequest();
        req.setDraftTitle("普通标题");
        var res = service.rewriteAdvice(1L, req);

        assertThat(res.getFallback()).isFalse();
        verify(analyses).insert(any());

        assertThat(AiClientService.isErrorReply("AI 行业迎来大模型新周期")).isFalse();
        assertThat(AiClientService.classifyErrorReason("AI 服务暂未配置，请先配置 DEEPSEEK_API_KEY。")).isEqualTo("not_configured");
        assertThat(AiClientService.classifyErrorReason("AI 调用失败：Read timed out")).isEqualTo("timeout");
        assertThat(AiClientService.classifyErrorReason("AI 输出被 max_tokens 截断了")).isEqualTo("max_tokens_truncated");
        assertThat(AiClientService.classifyErrorReason("AI 只返回了思考过程、没有正文")).isEqualTo("reasoning_only");
    }
}

package com.ai.daily.service.push;

import com.ai.daily.entity.PushChannel;
import com.ai.daily.entity.Report;
import com.ai.daily.service.PushChannelValidator;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestTemplate;

import java.net.URI;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DingTalkChannelSenderTest {

    @Test
    void signedWebhookPassesEncodedUriWithoutDoubleEncoding() throws Exception {
        RestTemplate restTemplate = mock(RestTemplate.class);
        PushChannelValidator validator = mock(PushChannelValidator.class);
        ProviderResponseValidator responseValidator = mock(ProviderResponseValidator.class);
        when(restTemplate.postForEntity(any(URI.class), any(), eq(String.class)))
                .thenReturn(ResponseEntity.ok("{\"errcode\":0,\"errmsg\":\"ok\"}"));

        DingTalkChannelSender sender = new DingTalkChannelSender(restTemplate, validator, responseValidator);
        PushChannel channel = new PushChannel();
        channel.setId(1L);
        channel.setChannelType("dingtalk");
        channel.setTarget("https://oapi.dingtalk.com/robot/send?access_token=abc123");
        channel.setSecret("SECtestsecretkey1234567890");
        Report report = new Report();
        report.setId(9L);
        report.setTitle("测试日报");
        report.setContent("内容");

        sender.send(channel, report);

        ArgumentCaptor<URI> uriCaptor = ArgumentCaptor.forClass(URI.class);
        verify(restTemplate).postForEntity(uriCaptor.capture(), any(), eq(String.class));
        String rawQuery = uriCaptor.getValue().getRawQuery();
        assertThat(rawQuery).contains("access_token=abc123").contains("&timestamp=").contains("&sign=");
        // Base64 HMAC-SHA256 末尾必有 '='，正确编码应为 %3D 而不是二次编码后的 %253D
        assertThat(rawQuery).contains("%3D").doesNotContain("%25");
    }
}

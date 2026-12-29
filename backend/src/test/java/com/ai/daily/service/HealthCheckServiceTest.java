package com.ai.daily.service;

import com.ai.daily.entity.OpsHeartbeat;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class HealthCheckServiceTest {

    private static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");

    @Test
    void missingEncryptionKeyMarksServiceDegradedWhileCriticalRemainsOk() {
        HealthCheckService service = readyService(false, true, null);

        Map<String, Object> body = service.snapshot();

        assertThat(body.get("status")).isEqualTo("DEGRADED");
        assertThat(body.get("criticalOk")).isEqualTo(true);
        assertThat(body.get("degradedReasons"))
                .asInstanceOf(InstanceOfAssertFactories.list(String.class))
                .contains("push_encryption_missing");
        assertThat(((Map<?, ?>) ((Map<?, ?>) body.get("checks")).get("pushChannelEncryption")).get("ok"))
                .isEqualTo(false);
    }

    @Test
    void configuredEncryptionAndFreshJsonHeartbeatKeepServiceUp() {
        String nowIso = LocalDateTime.now(BEIJING).minusMinutes(1).withNano(0).toString();
        String jsonDetail = "{\"state\":\"idle\",\"loop\":42,\"lastLoopOk\":\"" + nowIso
                + "\",\"lastTask\":\"daily_report\",\"lastDataDate\":\"2026-12-29\",\"errCnt\":0}";
        OpsHeartbeat beat = new OpsHeartbeat();
        beat.setLastSeen(LocalDateTime.now(BEIJING));
        beat.setDetail(jsonDetail);

        HealthCheckService service = readyService(true, true, beat);

        Map<String, Object> body = service.snapshot();

        assertThat(body.get("status")).isEqualTo("UP");
        assertThat(body.get("criticalOk")).isEqualTo(true);
        assertThat((List<?>) body.get("degradedReasons")).isEmpty();
        Map<?, ?> poller = (Map<?, ?>) ((Map<?, ?>) body.get("checks")).get("poller");
        assertThat(poller.get("ok")).isEqualTo(true);
        assertThat(poller.get("processAlive")).isEqualTo(true);
        assertThat(poller.get("loopHealthy")).isEqualTo(true);
        assertThat(poller.get("stalled")).isEqualTo(false);
        assertThat(poller.get("loopCount")).isEqualTo(42L);
        assertThat(poller.get("lastSuccessTask")).isEqualTo("daily_report");
        assertThat(poller.get("lastDataDate")).isEqualTo("2026-12-29");
    }

    @Test
    void aliveProcessWithStalledMainLoopIsDetectedSeparatelyFromHeartbeat() {
        String staleIso = LocalDateTime.now(BEIJING).minusMinutes(35).withNano(0).toString();
        String jsonDetail = "{\"state\":\"running\",\"loop\":18,\"lastLoopOk\":\"" + staleIso
                + "\",\"lastTask\":\"daily_report\",\"errCnt\":2,\"lastErr\":\"daily_report:Timeout\"}";
        OpsHeartbeat beat = new OpsHeartbeat();
        beat.setLastSeen(LocalDateTime.now(BEIJING));
        beat.setDetail(jsonDetail);

        HealthCheckService service = readyService(true, true, beat);

        Map<String, Object> body = service.snapshot();

        assertThat(body.get("status")).isEqualTo("DEGRADED");
        assertThat(body.get("criticalOk")).isEqualTo(true);
        assertThat(body.get("degradedReasons"))
                .asInstanceOf(InstanceOfAssertFactories.list(String.class))
                .contains("poller_loop_stalled");
        Map<?, ?> poller = (Map<?, ?>) ((Map<?, ?>) body.get("checks")).get("poller");
        assertThat(poller.get("processAlive")).isEqualTo(true);
        assertThat(poller.get("loopHealthy")).isEqualTo(false);
        assertThat(poller.get("stalled")).isEqualTo(true);
        assertThat(poller.get("ok")).isEqualTo(false);
        assertThat(poller.get("consecutiveErrors")).isEqualTo(2);
        assertThat(poller.get("lastError")).isEqualTo("daily_report:Timeout");
    }

    @Test
    void consecutiveErrorsAtOrAboveFiveMarkLoopUnhealthy() {
        String nowIso = LocalDateTime.now(BEIJING).withNano(0).toString();
        assertThat(HealthCheckService.evaluateLoopHealthy(true, "idle", nowIso, 5)).isFalse();
        assertThat(HealthCheckService.evaluateLoopHealthy(true, "starting", null, 0)).isTrue();
        assertThat(HealthCheckService.evaluateLoopHealthy(true, "idle", null, 0)).isFalse();
    }

    private static HealthCheckService readyService(boolean encryptionOk, boolean pollerOk, OpsHeartbeat beat) {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(eq("SELECT 1"), eq(Integer.class))).thenReturn(1);
        OpsHeartbeatService heartbeat = mock(OpsHeartbeatService.class);
        when(heartbeat.find(any())).thenReturn(beat);
        when(heartbeat.isFresh(any())).thenReturn(pollerOk);
        PushChannelCrypto crypto = mock(PushChannelCrypto.class);
        when(crypto.isAvailable()).thenReturn(encryptionOk);
        HealthCheckService service = new HealthCheckService(jdbc, heartbeat, crypto);
        ReflectionTestUtils.setField(service, "jwtSecret", "x".repeat(32));
        ReflectionTestUtils.setField(service, "ingestToken", "ingest-token");
        ReflectionTestUtils.setField(service, "mailHost", "smtp.example.com");
        ReflectionTestUtils.setField(service, "mailUsername", "ops@example.com");
        return service;
    }
}

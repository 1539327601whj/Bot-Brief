package com.ai.daily.service;

import com.ai.daily.entity.OpsHeartbeat;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Slf4j
@Service
@RequiredArgsConstructor
public class HealthCheckService {

    private static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");
    private static final Duration LOOP_STALE_AFTER = Duration.ofMinutes(20);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final JdbcTemplate jdbcTemplate;
    private final OpsHeartbeatService heartbeatService;
    private final PushChannelCrypto pushChannelCrypto;

    @Value("${jwt.secret:}")
    private String jwtSecret;

    @Value("${report.ingest-token:}")
    private String ingestToken;

    @Value("${spring.mail.username:}")
    private String mailUsername;

    @Value("${spring.mail.host:}")
    private String mailHost;

    public Map<String, Object> snapshot() {
        Map<String, Object> checks = new LinkedHashMap<>();
        boolean database = pingDatabase();
        boolean jwt = jwtSecret != null
                && !com.ai.daily.security.JwtService.DEFAULT_DEV_SECRET.equals(jwtSecret)
                && jwtSecret.getBytes(java.nio.charset.StandardCharsets.UTF_8).length >= 32;
        boolean ingest = ingestToken != null && !ingestToken.isBlank();
        boolean mail = mailHost != null && !mailHost.isBlank() && mailUsername != null && !mailUsername.isBlank();
        boolean encryption = pushChannelCrypto != null && pushChannelCrypto.isAvailable();

        Map<String, Object> poller = pollerCheck();
        boolean pollerOk = Boolean.TRUE.equals(poller.get("ok"));

        checks.put("database", Map.of("ok", database));
        checks.put("jwt", Map.of("ok", jwt));
        checks.put("ingestToken", Map.of("configured", ingest));
        checks.put("mail", Map.of("configured", mail));
        checks.put("pushChannelEncryption", Map.of("ok", encryption));
        checks.put("poller", poller);
        checks.put("dataFreshness", database ? dataFreshnessCheck() : Map.of("available", false));

        List<String> degradedReasons = new ArrayList<>();
        if (!jwt) degradedReasons.add("jwt_invalid");
        if (!ingest) degradedReasons.add("ingest_token_missing");
        if (!encryption) degradedReasons.add("push_encryption_missing");
        if (!pollerOk) {
            boolean stalled = Boolean.TRUE.equals(poller.get("stalled"));
            degradedReasons.add(stalled ? "poller_loop_stalled" : "poller_heartbeat_stale");
        }

        boolean criticalOk = database && jwt && ingest;
        String status = "UP";
        int http = 200;
        if (!database) {
            status = "DOWN";
            http = 503;
        } else if (!degradedReasons.isEmpty()) {
            status = "DEGRADED";
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", status);
        body.put("criticalOk", criticalOk);
        body.put("degradedReasons", List.copyOf(degradedReasons));
        body.put("httpStatus", http);
        body.put("service", "ai-daily-backend");
        body.put("checks", checks);
        return body;
    }

    private boolean pingDatabase() {
        try {
            Integer one = jdbcTemplate.queryForObject("SELECT 1", Integer.class);
            return one != null && one == 1;
        } catch (Exception e) {
            log.warn("健康检查：数据库探测失败", e);
            return false;
        }
    }

    private Map<String, Object> pollerCheck() {
        OpsHeartbeat beat = heartbeatService.find(OpsHeartbeatService.POLLER);
        Map<String, Object> poller = new LinkedHashMap<>();
        boolean processAlive = heartbeatService.isFresh(beat);
        String rawDetail = beat != null ? beat.getDetail() : null;

        boolean loopHealthy = processAlive;
        String loopState = null;
        Long loopCount = null;
        String lastLoopOk = null;
        String lastSuccessTask = null;
        String lastDataDate = null;
        Integer consecutiveErrors = null;
        String lastError = null;

        if (rawDetail != null && rawDetail.trim().startsWith("{")) {
            try {
                JsonNode node = MAPPER.readTree(rawDetail);
                if (node.isObject()) {
                    loopState = textOrNull(node, "state");
                    if (node.has("loop") && node.path("loop").isNumber()) {
                        loopCount = node.path("loop").asLong();
                    }
                    lastLoopOk = textOrNull(node, "lastLoopOk");
                    lastSuccessTask = textOrNull(node, "lastTask");
                    lastDataDate = textOrNull(node, "lastDataDate");
                    if (node.has("errCnt") && node.path("errCnt").isNumber()) {
                        consecutiveErrors = node.path("errCnt").asInt();
                    }
                    lastError = textOrNull(node, "lastErr");
                    loopHealthy = evaluateLoopHealthy(processAlive, loopState, lastLoopOk, consecutiveErrors);
                }
            } catch (Exception ignored) {
                // 非法 JSON 回退为纯文本心跳兼容模式
            }
        }

        boolean ok = processAlive && loopHealthy;
        boolean stalled = processAlive && !loopHealthy;

        poller.put("ok", ok);
        poller.put("processAlive", processAlive);
        poller.put("loopHealthy", loopHealthy);
        poller.put("stalled", stalled);
        poller.put("lastSeen", beat != null && beat.getLastSeen() != null ? beat.getLastSeen().toString() : null);
        poller.put("loopState", loopState);
        poller.put("loopCount", loopCount);
        poller.put("lastLoopOk", lastLoopOk);
        poller.put("lastSuccessTask", lastSuccessTask);
        poller.put("lastDataDate", lastDataDate);
        poller.put("consecutiveErrors", consecutiveErrors);
        poller.put("lastError", lastError);
        poller.put("detail", rawDetail);
        return poller;
    }

    static boolean evaluateLoopHealthy(
            boolean processAlive, String loopState, String lastLoopOk, Integer consecutiveErrors) {
        if (!processAlive) return false;
        if (consecutiveErrors != null && consecutiveErrors >= 5) return false;
        if (lastLoopOk == null || lastLoopOk.isBlank()) {
            // 进程刚启动首轮尚在执行时给予宽容，非 starting 状态却长期无完成记录视作异常
            return "starting".equalsIgnoreCase(loopState);
        }
        try {
            LocalDateTime parsed = LocalDateTime.parse(lastLoopOk.trim());
            LocalDateTime cutoff = LocalDateTime.now(BEIJING).minus(LOOP_STALE_AFTER);
            return !parsed.isBefore(cutoff);
        } catch (DateTimeParseException e) {
            return false;
        }
    }

    private Map<String, Object> dataFreshnessCheck() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("available", true);
        out.put("latestEtfPriceDate", querySingleString("SELECT MAX(trade_date) FROM etf_price_history WHERE adjustment_type = 'QFQ'"));
        out.put("latestSnapshotDate", querySingleString("SELECT MAX(trade_date) FROM screener_universe_snapshot"));
        out.put("latestNewsCrawledAt", querySingleString("SELECT DATE_FORMAT(MAX(crawled_at), '%Y-%m-%d %H:%i:%s') FROM market_news_item"));
        return out;
    }

    private String querySingleString(String sql) {
        try {
            return jdbcTemplate.queryForObject(sql, String.class);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode child = node.path(field);
        if (child.isMissingNode() || child.isNull()) return null;
        String txt = child.asText("").trim();
        return txt.isEmpty() ? null : txt;
    }
}

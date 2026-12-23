package com.aicall.bridge;

import com.aicall.common.BizException;
import com.aicall.module.admin.service.SystemConfigService;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/**
 * HTTP Webhook endpoint for receiving Chitu 6.0.x pushed call events, CDR records,
 * and outbound campaign state callbacks.
 *
 * Authentication: requires a matching token configured in sys_config("cti").webhookToken
 * or application property {@code aicall.chitu.webhook-token} (env {@code AICALL_CHITU_WEBHOOK_TOKEN}),
 * supplied via {@code Authorization: Bearer <token>}, {@code X-Chitu-Token}, {@code X-Webhook-Token},
 * or query parameter {@code ?token=<token>}.
 */
@RestController
public class ChituWebhookController {
    private static final Logger log = LoggerFactory.getLogger(ChituWebhookController.class);
    private static final int MAX_BATCH_ITEMS = 100;

    private final ChituNativeCtiWsClient nativeCtiWsClient;
    private final SystemConfigService configService;
    private final String defaultWebhookToken;

    public ChituWebhookController(
            ChituNativeCtiWsClient nativeCtiWsClient,
            SystemConfigService configService,
            @Value("${aicall.chitu.webhook-token:}") String defaultWebhookToken
    ) {
        this.nativeCtiWsClient = nativeCtiWsClient;
        this.configService = configService;
        this.defaultWebhookToken = defaultWebhookToken == null ? "" : defaultWebhookToken.trim();
    }

    @PostMapping("/api/v1/webhook/chitu/events")
    public Map<String, Object> receiveEvents(
            @RequestBody(required = false) Object body,
            HttpServletRequest request
    ) {
        verifyWebhookToken(request);

        List<Map<String, Object>> items = extractItems(body);
        int dispatched = 0;
        for (Map<String, Object> item : items) {
            if (nativeCtiWsClient.ingestWebhookPayload(item)) {
                dispatched++;
                log.info("Chitu HTTP webhook event accepted: messageId={} callId={} ext={} other={} hangupCause={} "
                                + "fileName={} sipCode={} ituCode={} hangupDisposition={}",
                        firstNonBlank(item, "messageId", "messageID"),
                        firstNonBlank(item, "callID", "callId", "call_id", "ctiCallId", "uuid"),
                        firstNonBlank(item, "extension", "monitorExtension", "thisDN", "agentDN", "agent"),
                        firstNonBlank(item, "otherDN", "DNIS", "dnis", "desinationNumber", "destinationNumber",
                                "originalDnis", "ANI", "ani", "callerIdNumber"),
                        firstNonBlank(item, "hangupCause"),
                        firstNonBlank(item, "fileName", "filename", "recordFile", "record_file"),
                        firstNonBlank(item, "sipCode"),
                        firstNonBlank(item, "ituCode"),
                        firstNonBlank(item, "hangupDisposition"));
            } else if (item.containsKey("outboundId") && item.containsKey("state")) {
                log.info("Chitu HTTP webhook campaign callback: tenantId={} outboundId={} state={} stateText={}",
                        item.get("tenantId"), item.get("outboundId"), item.get("state"), item.get("stateText"));
                dispatched++;
            } else {
                log.info("Chitu HTTP webhook unrecognized payload keys={} messageId={} typeCode={} typeText={} "
                                + "sipCode={} hangupCause={} hangupDisposition={}",
                        item.keySet(),
                        firstNonBlank(item, "messageId", "messageID"),
                        firstNonBlank(item, "typeCode"),
                        firstNonBlank(item, "typeText"),
                        firstNonBlank(item, "sipCode"),
                        firstNonBlank(item, "hangupCause"),
                        firstNonBlank(item, "hangupDisposition"));
            }
        }

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("code", 200);
        resp.put("message", "success");
        resp.put("data", Map.of("received", items.size(), "dispatched", dispatched));
        return resp;
    }

    private void verifyWebhookToken(HttpServletRequest request) {
        String expected = resolveExpectedToken();
        if (expected.isEmpty()) {
            throw new BizException(403, "未配置赤兔事件回调令牌 (AICALL_CHITU_WEBHOOK_TOKEN)");
        }
        String provided = extractProvidedToken(request);
        if (provided.isEmpty() || !MessageDigest.isEqual(
                provided.getBytes(StandardCharsets.UTF_8),
                expected.getBytes(StandardCharsets.UTF_8))) {
            throw new BizException(401, "赤兔事件回调令牌无效");
        }
    }

    private String resolveExpectedToken() {
        try {
            Map<String, Object> cfg = configService.getDecryptedSection("cti");
            if (cfg != null && cfg.get("webhookToken") != null) {
                String dbToken = String.valueOf(cfg.get("webhookToken")).trim();
                if (!dbToken.isEmpty()) return dbToken;
            }
        } catch (Exception ignored) {
        }
        return defaultWebhookToken;
    }

    private String extractProvidedToken(HttpServletRequest request) {
        String auth = request.getHeader("Authorization");
        if (auth != null) {
            String trimmed = auth.trim();
            if (trimmed.regionMatches(true, 0, "Bearer ", 0, 7)) {
                return trimmed.substring(7).trim();
            }
        }
        String h1 = request.getHeader("X-Chitu-Token");
        if (h1 != null && !h1.isBlank()) return h1.trim();
        String h2 = request.getHeader("X-Webhook-Token");
        if (h2 != null && !h2.isBlank()) return h2.trim();
        String q = request.getParameter("token");
        return q == null ? "" : q.trim();
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> extractItems(Object body) {
        if (body == null) return List.of();
        List<Map<String, Object>> out = new ArrayList<>();
        if (body instanceof List<?> list) {
            for (Object el : list) {
                if (out.size() >= MAX_BATCH_ITEMS) break;
                if (el instanceof Map<?, ?> m) {
                    out.add(toStringKeyMap(m));
                }
            }
            return out;
        }
        if (body instanceof Map<?, ?> rawMap) {
            Map<String, Object> map = toStringKeyMap(rawMap);
            Object data = map.get("data");
            if (data instanceof List<?> list && !map.containsKey("messageId") && !map.containsKey("messageID")) {
                for (Object el : list) {
                    if (out.size() >= MAX_BATCH_ITEMS) break;
                    if (el instanceof Map<?, ?> m) {
                        out.add(toStringKeyMap(m));
                    }
                }
                return out;
            }
            if (data instanceof Map<?, ?> inner && !map.containsKey("messageId") && !map.containsKey("messageID")) {
                out.add(toStringKeyMap(inner));
                return out;
            }
            out.add(map);
        }
        return out;
    }

    private Map<String, Object> toStringKeyMap(Map<?, ?> raw) {
        Map<String, Object> out = new LinkedHashMap<>();
        raw.forEach((k, v) -> {
            if (k != null) out.put(String.valueOf(k), v);
        });
        return out;
    }

    private static String firstNonBlank(Map<String, Object> map, String... keys) {
        for (String k : keys) {
            Object v = map.get(k);
            if (v != null) {
                String s = String.valueOf(v).trim();
                if (!s.isEmpty()) return s;
            }
        }
        Object attach = map.get("attachDatas");
        if (attach instanceof Map<?, ?> am) {
            for (String k : keys) {
                Object v = am.get(k);
                if (v != null) {
                    String s = String.valueOf(v).trim();
                    if (!s.isEmpty()) return s;
                }
            }
        }
        return "";
    }
}

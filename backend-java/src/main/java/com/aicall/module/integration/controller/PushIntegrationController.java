package com.aicall.module.integration.controller;

import com.aicall.common.R;
import com.aicall.module.integration.entity.PushDeliveryLog;
import com.aicall.module.integration.service.PushIntegrationService;
import com.aicall.security.AuthContext;
import com.aicall.security.AuthUser;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
public class PushIntegrationController {
    private final PushIntegrationService service;

    public PushIntegrationController(PushIntegrationService service) {
        this.service = service;
    }

    @GetMapping("/api/v1/integrations")
    public R<Map<String, Object>> getAll(HttpServletRequest req) {
        AuthUser user = AuthContext.get(req);
        return R.ok(service.getAllConfigs(user));
    }

    @PutMapping("/api/v1/integrations/{section}")
    public R<Map<String, Object>> updateSection(
            @PathVariable String section,
            @RequestBody Map<String, Object> body,
            HttpServletRequest req
    ) {
        AuthUser user = AuthContext.get(req);
        return R.ok(service.updateSection(user, section, body));
    }

    @GetMapping("/api/v1/integrations/subordinates")
    public R<List<Map<String, Object>>> subordinates(HttpServletRequest req) {
        AuthUser user = AuthContext.get(req);
        return R.ok(service.listAssignableUsers(user));
    }

    @PostMapping("/api/v1/integrations/valid-phone-token/rotate")
    public R<Map<String, Object>> rotateToken(HttpServletRequest req) {
        AuthUser user = AuthContext.get(req);
        String token = service.rotateValidPhoneToken(user);
        return R.ok(Map.of("validPhoneToken", token));
    }

    @PostMapping("/api/v1/integrations/test-webhook")
    public R<PushDeliveryLog> testWebhook(
            @RequestBody Map<String, Object> body,
            HttpServletRequest req
    ) {
        AuthUser user = AuthContext.get(req);
        String targetType = body == null || body.get("targetType") == null ? "" : String.valueOf(body.get("targetType"));
        String url = body == null || body.get("url") == null ? null : String.valueOf(body.get("url"));
        String signingSecret = body == null || body.get("signingSecret") == null ? null : String.valueOf(body.get("signingSecret"));
        return R.ok(service.testWebhook(user, targetType, url, signingSecret));
    }

    @PostMapping("/api/v1/integrations/test-wecom")
    public R<PushDeliveryLog> testWecom(
            @RequestBody(required = false) Map<String, Object> body,
            HttpServletRequest req
    ) {
        AuthUser user = AuthContext.get(req);
        return R.ok(service.testWecom(user, body));
    }

    @GetMapping("/api/v1/integrations/logs")
    public R<List<PushDeliveryLog>> listLogs(
            @RequestParam(defaultValue = "20") int limit,
            HttpServletRequest req
    ) {
        AuthUser user = AuthContext.get(req);
        return R.ok(service.listLogs(user, limit));
    }

    @DeleteMapping("/api/v1/integrations/logs")
    public R<Map<String, Object>> clearLogs(HttpServletRequest req) {
        AuthUser user = AuthContext.get(req);
        service.clearLogs(user);
        return R.ok(Map.of("cleared", true));
    }

    /**
     * Public token-authenticated reverse callback for third-party CRM to mark a phone/call as valid.
     */
    @PostMapping("/api/v1/open/valid-phone/{token}")
    public Map<String, Object> markValidPhone(
            @PathVariable String token,
            @RequestBody(required = false) Map<String, Object> body
    ) {
        return service.handleInboundValidPhone(token, body);
    }
}

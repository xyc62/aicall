package com.aicall.module.admin.controller;

import com.aicall.bridge.ChituCtiClient;
import com.aicall.bridge.ChituNativeCtiWsClient;
import com.aicall.bridge.InfraSyncService;
import com.aicall.bridge.VoiceRuntimeClient;
import com.aicall.common.BizException;
import com.aicall.common.R;
import com.aicall.common.SecretCryptoService;
import com.aicall.module.admin.service.AuditLogService;
import com.aicall.module.admin.service.DialogueKeywordService;
import com.aicall.module.admin.service.SystemConfigService;
import com.aicall.security.AuthContext;
import com.aicall.security.RequireSuperAdmin;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.util.*;

@RestController
@RequestMapping("/api/v1/admin")
@RequireSuperAdmin
public class AdminConfigController {
    private static final Set<String> VALID_HEALTH_TARGETS = Set.of("asr", "tts", "llm", "bge", "clone", "cti");
    private static final Set<String> URL_FIELDS = Set.of(
            "baseUrl", "url", "sensevoiceUrl", "fireredUrl", "breezeUrl", "aliyunNlsUrl", "qianwenBaseUrl", "nativeWsUrl"
    );
    private static final Set<String> WS_ALLOWED_URL_FIELDS = Set.of("aliyunNlsUrl", "qianwenBaseUrl", "nativeWsUrl");

    private final SystemConfigService configService;
    private final SecretCryptoService crypto;
    private final InfraSyncService infraSyncService;
    private final VoiceRuntimeClient runtimeClient;
    private final ChituCtiClient chituCtiClient;
    private final ChituNativeCtiWsClient nativeCtiWsClient;
    private final AuditLogService auditLogService;

    public AdminConfigController(
            SystemConfigService configService,
            SecretCryptoService crypto,
            InfraSyncService infraSyncService,
            VoiceRuntimeClient runtimeClient,
            ChituCtiClient chituCtiClient,
            ChituNativeCtiWsClient nativeCtiWsClient,
            AuditLogService auditLogService
    ) {
        this.configService = configService;
        this.crypto = crypto;
        this.infraSyncService = infraSyncService;
        this.runtimeClient = runtimeClient;
        this.chituCtiClient = chituCtiClient;
        this.nativeCtiWsClient = nativeCtiWsClient;
        this.auditLogService = auditLogService;
    }

    @GetMapping("/configs")
    public R<Map<String, Object>> getAll() {
        return R.ok(configService.getAllMaskedSections());
    }

    @GetMapping("/configs/{section}")
    public R<Map<String, Object>> getSection(@PathVariable String section) {
        return R.ok(configService.getMaskedSection(section));
    }

    @PutMapping("/configs/{section}")
    public R<Map<String, Object>> updateSection(
            @PathVariable String section,
            @RequestBody Map<String, Object> body,
            HttpServletRequest httpReq
    ) {
        if (DialogueKeywordService.SECTION.equals(section)) {
            // The lists have rules of their own (length, count); the generic merge would save around them
            throw new BizException(422, "系统关键词有单独的校验，请通过「对话策略 · 系统关键词」维护");
        }
        if (body != null) {
            for (String urlKey : URL_FIELDS) {
                if (body.containsKey(urlKey)) {
                    String u = normalizeUrl(body.get(urlKey));
                    if (!u.isEmpty()) validateSafeProbeUrl(urlKey, u);
                }
            }
        }
        String operator = AuthContext.get(httpReq).username();
        Map<String, Object> saved = configService.updateSection(section, body, operator);
        if ("cti".equals(section)) {
            nativeCtiWsClient.refreshFromConfig();
        }
        Map<String, Object> sync = infraSyncService.syncAll();
        auditLogService.record(operator, "CONFIG_UPDATE", "config", section, "更新系统配置分节 " + section);
        Map<String, Object> out = new LinkedHashMap<>(saved);
        out.put("runtimeSync", sync);
        if ("cti".equals(section)) {
            out.put("nativeStatus", nativeCtiWsClient.statusSnapshot());
        }
        return R.ok(out);
    }

    @GetMapping("/cti/status")
    public R<Map<String, Object>> getCtiNativeStatus() {
        return R.ok(nativeCtiWsClient.statusSnapshot());
    }

    @PostMapping("/health/{target}")
    public R<Map<String, Object>> healthProbe(
            @PathVariable String target,
            @RequestBody(required = false) Map<String, Object> overrideBody
    ) {
        String t = target.trim().toLowerCase(Locale.ROOT);
        if (!VALID_HEALTH_TARGETS.contains(t)) {
            throw new BizException(422, "不支持的体检目标: " + target);
        }
        String section = t.equals("clone") ? "tts" : t;
        Map<String, Object> storedPlain = configService.getDecryptedSection(section);
        Map<String, Object> effective = new LinkedHashMap<>(storedPlain);

        // P0 Security Guard: if overrideBody changes a URL away from stored URL, NEVER forward stored secrets
        // belonging to that service (note: nativeWsUrl uses no stored OpenAPI secrets, so changing it must not block OpenAPI masks).
        boolean secretBearingUrlChanged = false;
        if (overrideBody != null) {
            for (String urlKey : URL_FIELDS) {
                if (overrideBody.containsKey(urlKey)) {
                    String incomingUrl = normalizeUrl(overrideBody.get(urlKey));
                    String storedUrl = normalizeUrl(storedPlain.get(urlKey));
                    if (!incomingUrl.isEmpty()) {
                        validateSafeProbeUrl(urlKey, incomingUrl);
                    }
                    if (!incomingUrl.equals(storedUrl) && !"nativeWsUrl".equals(urlKey)) {
                        secretBearingUrlChanged = true;
                    }
                }
            }
            if (secretBearingUrlChanged) {
                for (String key : new ArrayList<>(effective.keySet())) {
                    if (crypto.isSecretField(key)) {
                        effective.put(key, "");
                    }
                }
            }
            for (Map.Entry<String, Object> entry : overrideBody.entrySet()) {
                String k = entry.getKey();
                Object v = entry.getValue();
                if (v == null) continue;
                String s = String.valueOf(v);
                if (SecretCryptoService.MASK.equals(s)) {
                    if (secretBearingUrlChanged && crypto.isSecretField(k)) {
                        throw new BizException(422, "修改服务地址后禁止复用已存掩码密钥，请重新填写密钥后再体检或先保存");
                    }
                    continue;
                }
                effective.put(k, v);
            }
        }
        // Always validate all effective non-empty URL fields (prevents {} overrideBody bypass)
        for (String urlKey : URL_FIELDS) {
            String u = normalizeUrl(effective.get(urlKey));
            if (!u.isEmpty()) validateSafeProbeUrl(urlKey, u);
        }
        if ("cti".equals(t)) {
            return R.ok(chituCtiClient.probeConfig(effective));
        }
        return R.ok(runtimeClient.probeHealth(t, effective));
    }

    private String normalizeUrl(Object val) {
        if (val == null) return "";
        return String.valueOf(val).trim().replaceAll("/+$", "");
    }

    private void validateSafeProbeUrl(String urlKey, String rawUrl) {
        if ("nativeWsUrl".equals(urlKey)) {
            String err = ChituNativeCtiWsClient.validateNativeWsUrl(rawUrl);
            if (err != null) throw new BizException(422, err);
            return;
        }
        String err = ChituCtiClient.validateSafeUrl(rawUrl, WS_ALLOWED_URL_FIELDS.contains(urlKey));
        if (err != null) {
            throw new BizException(422, err);
        }
    }
}

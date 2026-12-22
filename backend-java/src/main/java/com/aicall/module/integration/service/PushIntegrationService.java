package com.aicall.module.integration.service;

import com.aicall.common.BizException;
import com.aicall.common.SecretCryptoService;
import com.aicall.module.admin.entity.SysUser;
import com.aicall.module.admin.mapper.SysUserMapper;
import com.aicall.module.admin.service.AuditLogService;
import com.aicall.module.admin.service.TenantService;
import com.aicall.module.integration.entity.PushDeliveryLog;
import com.aicall.module.integration.entity.UserPushConfig;
import com.aicall.module.integration.mapper.PushDeliveryLogMapper;
import com.aicall.module.integration.mapper.UserPushConfigMapper;
import com.aicall.security.AuthUser;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

@Service
public class PushIntegrationService {
    private static final Logger log = LoggerFactory.getLogger(PushIntegrationService.class);
    public static final Set<String> VALID_SECTIONS = Set.of("push", "wecom", "webhook", "more");
    public static final List<String> INTENT_GRADES = List.of(
            "A类(较强)", "B类(一般)", "C类(很少)", "D类(需筛选)",
            "E类(需再次跟进)", "F类", "G类", "H类", "I类"
    );
    public static final List<String> LLM_GRADES = List.of(
            "A", "B", "C", "D", "E", "F", "高", "中", "低", "无"
    );

    private static final int MAX_LOG_PREVIEW = 900;
    private static final int MAX_RESPONSE_BYTES = 64 * 1024;
    // Roles whose reverse-callback token may mark any call of the tenant; everybody else only their own calls
    private static final Set<String> CALLBACK_ADMIN_ROLES = Set.of("SUPER_ADMIN", "TENANT_ADMIN", "ADMIN");
    private static final Pattern DANGEROUS_REGEX = Pattern.compile(
            "(\\\\[1-9])|(\\(\\?[<=!])|(\\([^)]*[+*][^)]*\\)[+*{])|(\\{\\d{3,})"
    );

    private final SecureRandom secureRandom = new SecureRandom();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    private final ExecutorService asyncPushPool = new ThreadPoolExecutor(
            2, 4, 60L, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(200),
            r -> {
                Thread t = new Thread(r, "aicall-push-worker");
                t.setDaemon(true);
                return t;
            },
            new ThreadPoolExecutor.DiscardOldestPolicy() {
                @Override
                public void rejectedExecution(Runnable r, ThreadPoolExecutor e) {
                    log.warn("Async push queue full ({}), dropping oldest pending push task", e.getQueue().size());
                    super.rejectedExecution(r, e);
                }
            }
    );

    @PreDestroy
    public void shutdownPushPool() {
        asyncPushPool.shutdownNow();
    }

    private final UserPushConfigMapper configMapper;
    private final PushDeliveryLogMapper logMapper;
    private final SysUserMapper userMapper;
    private final SecretCryptoService crypto;
    private final AuditLogService auditLogService;
    private final ObjectMapper objectMapper;
    private final JdbcTemplate jdbcTemplate;
    private final TenantService tenantService;

    public PushIntegrationService(
            UserPushConfigMapper configMapper,
            PushDeliveryLogMapper logMapper,
            SysUserMapper userMapper,
            SecretCryptoService crypto,
            AuditLogService auditLogService,
            ObjectMapper objectMapper,
            JdbcTemplate jdbcTemplate,
            TenantService tenantService
    ) {
        this.configMapper = configMapper;
        this.logMapper = logMapper;
        this.userMapper = userMapper;
        this.crypto = crypto;
        this.auditLogService = auditLogService;
        this.objectMapper = objectMapper;
        this.jdbcTemplate = jdbcTemplate;
        this.tenantService = tenantService;
    }

    @Transactional
    public Map<String, Object> getAllConfigs(AuthUser user) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("push", getSectionMasked(user, "push"));
        result.put("wecom", getSectionMasked(user, "wecom"));
        result.put("webhook", getSectionMasked(user, "webhook"));
        result.put("more", getSectionMasked(user, "more"));
        result.put("validPhoneToken", ensureValidPhoneToken(user));
        return result;
    }

    public Map<String, Object> getSectionMasked(AuthUser user, String section) {
        validateSection(section);
        UserPushConfig row = findRow(user.id(), section);
        Map<String, Object> merged = new LinkedHashMap<>(defaultPayload(section));
        if (row != null) {
            merged.putAll(parseMap(row.getPayloadJson()));
        }
        List<String> configured = new ArrayList<>();
        Map<String, Object> masked = crypto.maskForDisplay(merged, configured);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("section", section);
        out.put("values", masked);
        out.put("configuredSecrets", configured);
        out.put("updatedAt", row == null ? null : row.getUpdatedAt());
        return out;
    }

    @Transactional
    public Map<String, Object> updateSection(AuthUser user, String section, Map<String, Object> incoming) {
        validateSection(section);
        if (incoming == null) {
            throw new BizException(422, "配置内容不能为空");
        }
        UserPushConfig existingRow = findRow(user.id(), section);
        Map<String, Object> existing = new LinkedHashMap<>(defaultPayload(section));
        if (existingRow != null) {
            existing.putAll(parseMap(existingRow.getPayloadJson()));
        }

        Map<String, Object> sanitized = sanitizeAndValidate(user, section, existing, incoming);
        Map<String, Object> mergedEncrypted = crypto.mergeAndEncrypt(existing, sanitized);
        String json = toJson(mergedEncrypted);

        if (existingRow == null) {
            UserPushConfig row = new UserPushConfig();
            row.setTenantId(user.tenantId());
            row.setUserId(user.id());
            row.setSection(section);
            row.setPayloadJson(json);
            row.setValidPhoneToken("webhook".equals(section) ? generateToken() : null);
            row.setUpdatedAt(LocalDateTime.now());
            try {
                configMapper.insert(row);
            } catch (DataIntegrityViolationException race) {
                UserPushConfig retry = findRow(user.id(), section);
                if (retry == null) throw race;
                retry.setPayloadJson(json);
                if ("webhook".equals(section) && (retry.getValidPhoneToken() == null || retry.getValidPhoneToken().isBlank())) {
                    retry.setValidPhoneToken(generateToken());
                }
                retry.setUpdatedAt(LocalDateTime.now());
                configMapper.updateById(retry);
            }
        } else {
            existingRow.setPayloadJson(json);
            if ("webhook".equals(section) && (existingRow.getValidPhoneToken() == null || existingRow.getValidPhoneToken().isBlank())) {
                existingRow.setValidPhoneToken(generateToken());
            }
            existingRow.setUpdatedAt(LocalDateTime.now());
            configMapper.updateById(existingRow);
        }

        auditLogService.record(user.tenantId(), user.username(), "PUSH_CONFIG_UPDATE", "push_config", section,
                "更新对接与推送配置分节 " + section);
        Map<String, Object> out = getSectionMasked(user, section);
        if ("webhook".equals(section)) {
            out.put("validPhoneToken", ensureValidPhoneToken(user));
        }
        return out;
    }

    @Transactional
    public String rotateValidPhoneToken(AuthUser user) {
        UserPushConfig row = findRow(user.id(), "webhook");
        String newToken = generateToken();
        if (row == null) {
            row = new UserPushConfig();
            row.setTenantId(user.tenantId());
            row.setUserId(user.id());
            row.setSection("webhook");
            row.setPayloadJson(toJson(defaultPayload("webhook")));
            row.setValidPhoneToken(newToken);
            row.setUpdatedAt(LocalDateTime.now());
            try {
                configMapper.insert(row);
            } catch (DataIntegrityViolationException race) {
                UserPushConfig retry = findRow(user.id(), "webhook");
                if (retry == null) throw race;
                retry.setValidPhoneToken(newToken);
                retry.setUpdatedAt(LocalDateTime.now());
                configMapper.updateById(retry);
            }
        } else {
            row.setValidPhoneToken(newToken);
            row.setUpdatedAt(LocalDateTime.now());
            configMapper.updateById(row);
        }
        auditLogService.record(user.tenantId(), user.username(), "VALID_PHONE_TOKEN_ROTATE", "push_config", "webhook",
                "重置设为有效客户反向回调 Token");
        return newToken;
    }

    public List<Map<String, Object>> listAssignableUsers(AuthUser user) {
        LambdaQueryWrapper<SysUser> qw = new LambdaQueryWrapper<SysUser>()
                .eq(SysUser::getTenantId, user.tenantId())
                .eq(SysUser::getEnabled, 1)
                .orderByAsc(SysUser::getId);
        if (!user.isAdmin()) {
            qw.eq(SysUser::getRole, "EMPLOYEE");
        }
        List<SysUser> users = userMapper.selectList(qw);
        List<Map<String, Object>> out = new ArrayList<>();
        for (SysUser u : users) {
            if (Objects.equals(u.getId(), user.id())) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", u.getId());
            m.put("username", u.getUsername());
            m.put("displayName", u.getDisplayName());
            m.put("seatNumber", u.getSeatNumber());
            out.add(m);
        }
        return out;
    }

    public List<PushDeliveryLog> listLogs(AuthUser user, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 50));
        return logMapper.selectList(new LambdaQueryWrapper<PushDeliveryLog>()
                .eq(PushDeliveryLog::getUserId, user.id())
                .orderByDesc(PushDeliveryLog::getId)
                .last("LIMIT " + safeLimit));
    }

    public void clearLogs(AuthUser user) {
        logMapper.delete(new LambdaQueryWrapper<PushDeliveryLog>()
                .eq(PushDeliveryLog::getUserId, user.id()));
    }

    public PushDeliveryLog testWebhook(AuthUser user, String targetType, String urlOverride, String secretOverride) {
        String normType = targetType == null ? "" : targetType.trim().toLowerCase(Locale.ROOT);
        if (!normType.equals("call_finish") && !normType.equals("crm_move")) {
            throw new BizException(422, "仅支持测试 call_finish 或 crm_move 回调地址");
        }
        Map<String, Object> storedPlain = getDecryptedSection(user.id(), "webhook");
        String storedUrl = normType.equals("call_finish")
                ? str(storedPlain.get("callFinishUrl"))
                : str(storedPlain.get("crmMoveUrl"));
        String effectiveUrl = (urlOverride != null && !urlOverride.isBlank()) ? urlOverride.trim() : storedUrl;
        if (effectiveUrl.isEmpty()) {
            throw new BizException(422, "请先填写回调地址后再执行测试推送");
        }
        // Strict DNS resolution before outbound HTTP call
        validateExternalHttpUrl(effectiveUrl, true);

        boolean urlChanged = !effectiveUrl.equals(storedUrl);
        String effectiveSecret = "";
        if (secretOverride != null && !secretOverride.isBlank()) {
            if (SecretCryptoService.MASK.equals(secretOverride.trim())) {
                if (urlChanged) {
                    throw new BizException(422, "修改回调地址后禁止复用已存掩码签名密钥，请先保存或重新输入密钥");
                }
                effectiveSecret = str(storedPlain.get("signingSecret"));
            } else {
                effectiveSecret = secretOverride.trim();
            }
        } else if (!urlChanged) {
            effectiveSecret = str(storedPlain.get("signingSecret"));
        }

        String eventAction = normType.equals("call_finish") ? "USER_PHONE_FINISH_NOTIFY" : "CRM_MOVE_NOTIFY";
        String channel = normType.equals("call_finish") ? "webhook_call_finish" : "webhook_crm_move";
        Map<String, Object> payload = buildSampleWebhookPayload(user, normType);
        String bodyJson = toJson(payload);

        long startMs = System.currentTimeMillis();
        int status = 0;
        boolean ok = false;
        String respPreview;
        try {
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(effectiveUrl))
                    .timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/json; charset=utf-8")
                    .header("User-Agent", "AICall-Webhook/1.0")
                    .header("X-AiCall-Event", eventAction);
            if (!effectiveSecret.isEmpty()) {
                String ts = String.valueOf(Instant.now().getEpochSecond());
                String sig = hmacSha256Hex(effectiveSecret, ts + "." + bodyJson);
                reqBuilder.header("X-AiCall-Timestamp", ts);
                reqBuilder.header("X-AiCall-Signature", "sha256=" + sig);
            }
            HttpResponse<InputStream> resp = httpClient.send(
                    reqBuilder.POST(HttpRequest.BodyPublishers.ofString(bodyJson, StandardCharsets.UTF_8)).build(),
                    HttpResponse.BodyHandlers.ofInputStream()
            );
            status = resp.statusCode();
            ok = status >= 200 && status < 300;
            respPreview = truncate(readBoundedUtf8(resp.body(), MAX_RESPONSE_BYTES), MAX_LOG_PREVIEW);
        } catch (Exception e) {
            respPreview = truncate("请求失败: " + scrubSecrets(e.getMessage()), MAX_LOG_PREVIEW);
        }
        int latency = (int) Math.min(Integer.MAX_VALUE, System.currentTimeMillis() - startMs);
        return saveDeliveryLog(user.tenantId(), user.id(), channel, eventAction, effectiveUrl,
                status, ok, latency, truncate(bodyJson, 3000), respPreview);
    }

    public PushDeliveryLog testWecom(AuthUser user, Map<String, Object> overrideBody) {
        Map<String, Object> storedPlain = getDecryptedSection(user.id(), "wecom");
        String storedCorpId = str(storedPlain.get("corpId"));
        String corpId = overrideBody != null && overrideBody.containsKey("corpId")
                ? str(overrideBody.get("corpId")) : storedCorpId;
        String agentId = overrideBody != null && overrideBody.containsKey("agentId")
                ? str(overrideBody.get("agentId")) : str(storedPlain.get("agentId"));

        boolean corpChanged = !corpId.equals(storedCorpId);
        String corpSecret;
        if (overrideBody != null && overrideBody.containsKey("corpSecret")) {
            String rawSec = str(overrideBody.get("corpSecret"));
            if (SecretCryptoService.MASK.equals(rawSec)) {
                if (corpChanged) {
                    throw new BizException(422, "修改 CorpId 后请重新填写 CorpSecret 再测试发送");
                }
                corpSecret = str(storedPlain.get("corpSecret"));
            } else {
                corpSecret = rawSec;
            }
        } else {
            corpSecret = corpChanged ? "" : str(storedPlain.get("corpSecret"));
        }

        if (corpId.isEmpty() || corpSecret.isEmpty()) {
            throw new BizException(422, "请先填写 CorpId 和 CorpSecret 后再测试发送");
        }

        String tokenUrl = "https://qyapi.weixin.qq.com/cgi-bin/gettoken?corpid="
                + URLEncoder.encode(corpId, StandardCharsets.UTF_8)
                + "&corpsecret=" + URLEncoder.encode(corpSecret, StandardCharsets.UTF_8);
        String maskedUrl = "https://qyapi.weixin.qq.com/cgi-bin/gettoken?corpid=" + corpId + "&corpsecret=***";

        long startMs = System.currentTimeMillis();
        int status = 0;
        boolean ok = false;
        String respPreview;
        try {
            HttpResponse<InputStream> resp = httpClient.send(
                    HttpRequest.newBuilder()
                            .uri(URI.create(tokenUrl))
                            .timeout(Duration.ofSeconds(5))
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofInputStream()
            );
            status = resp.statusCode();
            String rawBody = readBoundedUtf8(resp.body(), MAX_RESPONSE_BYTES);
            Map<String, Object> bodyMap = parseMap(rawBody);
            int errCode = toInt(bodyMap.get("errcode"), -1);
            if (status == 200 && errCode == 0) {
                ok = true;
                respPreview = "凭证校验通过 (errcode=0, agentId=" + (agentId.isEmpty() ? "未填" : agentId) + ")";
            } else {
                respPreview = truncate("企微校验失败: errcode=" + errCode + ", errmsg=" + str(bodyMap.get("errmsg")), MAX_LOG_PREVIEW);
            }
        } catch (Exception e) {
            respPreview = truncate("连接企业微信接口失败: " + scrubSecrets(e.getMessage()), MAX_LOG_PREVIEW);
        }
        int latency = (int) Math.min(Integer.MAX_VALUE, System.currentTimeMillis() - startMs);
        Map<String, Object> reqInfo = Map.of("corpId", corpId, "agentId", agentId, "action", "WECOM_TEST_VERIFY");
        return saveDeliveryLog(user.tenantId(), user.id(), "wecom", "WECOM_TEST_VERIFY", maskedUrl,
                status, ok, latency, toJson(reqInfo), respPreview);
    }

    @Transactional
    public Map<String, Object> handleInboundValidPhone(String token, Map<String, Object> body) {
        if (token == null || !token.matches("^[a-f0-9]{32}$")) {
            throw new BizException(401, "无效的回调令牌");
        }
        UserPushConfig cfg = configMapper.selectOne(new LambdaQueryWrapper<UserPushConfig>()
                .eq(UserPushConfig::getSection, "webhook")
                .eq(UserPushConfig::getValidPhoneToken, token));
        if (cfg == null) {
            throw new BizException(401, "无效的回调令牌");
        }
        // P0 Guard: Verify owner account still exists and is enabled
        SysUser owner = userMapper.selectById(cfg.getUserId());
        if (owner == null || owner.getEnabled() == null || owner.getEnabled() == 0) {
            throw new BizException(401, "关联账号已禁用，回调令牌已失效");
        }
        // This path has no session, so the interceptor's tenant check never runs: an enterprise that is suspended or
        // past its expiry loses its callbacks together with its logins
        if (!tenantService.isTenantActive(tenantService.findByIdCached(cfg.getTenantId()))) {
            throw new BizException(401, "所属企业已停用或到期，回调令牌已失效");
        }

        String rawPhone = body == null ? "" : str(body.get("phone"));
        String phone = rawPhone.replaceAll("[^0-9+]", "");
        String callUuid = body == null ? "" : str(body.get("callUuid"));
        if (phone.isEmpty() && callUuid.isEmpty()) {
            throw new BizException(422, "phone 与 callUuid 不能同时为空");
        }

        // P0 Guard: Scope UPDATE strictly to owner_user_id (non-admin cannot modify other users' records)
        int updated;
        String ownerRole = owner.getRole() == null ? "" : owner.getRole().trim().toUpperCase(Locale.ROOT);
        if (CALLBACK_ADMIN_ROLES.contains(ownerRole)) {
            if (!callUuid.isEmpty()) {
                updated = jdbcTemplate.update(
                        "UPDATE call_record SET marked_valid = 1 WHERE tenant_id = ? AND call_uuid = ?",
                        cfg.getTenantId(), callUuid
                );
            } else {
                updated = jdbcTemplate.update(
                        "UPDATE call_record SET marked_valid = 1 WHERE tenant_id = ? AND phone = ?",
                        cfg.getTenantId(), phone
                );
            }
        } else {
            if (!callUuid.isEmpty()) {
                updated = jdbcTemplate.update(
                        "UPDATE call_record SET marked_valid = 1 WHERE tenant_id = ? AND owner_user_id = ? AND call_uuid = ?",
                        cfg.getTenantId(), cfg.getUserId(), callUuid
                );
            } else {
                updated = jdbcTemplate.update(
                        "UPDATE call_record SET marked_valid = 1 WHERE tenant_id = ? AND owner_user_id = ? AND phone = ?",
                        cfg.getTenantId(), cfg.getUserId(), phone
                );
            }
        }

        saveDeliveryLog(cfg.getTenantId(), cfg.getUserId(), "valid_phone_inbound", "SET_VALID_PHONE",
                "/api/v1/open/valid-phone/***", 200, true, 1,
                truncate(toJson(body == null ? Collections.emptyMap() : body), 2000),
                "matchedCount=" + updated);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("errorCode", 0);
        out.put("description", "操作成功");
        out.put("matchedCount", updated);
        return out;
    }

    /**
     * S4 Post-Call Hook: asynchronously trigger Webhook (USER_PHONE_FINISH_NOTIFY) and WeCom notification
     * based on the call owner's configured rules in /set/apiandpush, persisting every delivery attempt to push_delivery_log.
     */
    public void dispatchPostCallAsync(
            Long tenantId,
            Long ownerUserId,
            Map<String, Object> callPayload,
            boolean connected,
            String grade
    ) {
        if (tenantId == null || ownerUserId == null || callPayload == null) return;
        SysUser owner = userMapper.selectById(ownerUserId);
        if (owner == null || !Objects.equals(owner.getTenantId(), tenantId)) {
            log.warn("Skipped post-call push: owner user {} does not belong to tenant {}", ownerUserId, tenantId);
            return;
        }
        Map<String, Object> safePayload = new LinkedHashMap<>(callPayload);
        asyncPushPool.execute(() -> {
            try {
                dispatchPostCallWebhook(tenantId, ownerUserId, safePayload, connected, grade);
            } catch (Exception e) {
                log.warn("Post-call webhook failed for user {}: {}", ownerUserId, e.getMessage());
            }
            try {
                dispatchPostCallWecom(tenantId, ownerUserId, safePayload, grade);
            } catch (Exception e) {
                log.warn("Post-call wecom failed for user {}: {}", ownerUserId, e.getMessage());
            }
        });
    }

    /**
     * S4 CRM Move Hook: asynchronously trigger Webhook (CRM_MOVE_NOTIFY) when a customer is claimed from or released to sea.
     */
    public void dispatchCrmMoveAsync(Long tenantId, Long ownerUserId, Map<String, Object> crmPayload) {
        if (tenantId == null || ownerUserId == null || crmPayload == null) return;
        SysUser owner = userMapper.selectById(ownerUserId);
        if (owner == null || !Objects.equals(owner.getTenantId(), tenantId)) {
            log.warn("Skipped CRM move push: owner user {} does not belong to tenant {}", ownerUserId, tenantId);
            return;
        }
        Map<String, Object> safePayload = new LinkedHashMap<>(crmPayload);
        asyncPushPool.execute(() -> {
            try {
                Map<String, Object> cfg = getDecryptedSection(ownerUserId, "webhook");
                String url = str(cfg.get("crmMoveUrl"));
                if (url.isEmpty()) return;
                String secret = str(cfg.get("signingSecret"));
                deliverSignedWebhook(tenantId, ownerUserId, "webhook_crm_move", "CRM_MOVE_NOTIFY", url, secret, safePayload);
            } catch (Exception e) {
                log.warn("CRM move webhook failed for user {}: {}", ownerUserId, e.getMessage());
            }
        });
    }

    private void dispatchPostCallWebhook(
            Long tenantId, Long ownerUserId, Map<String, Object> payload, boolean connected, String grade
    ) {
        Map<String, Object> cfg = getDecryptedSection(ownerUserId, "webhook");
        String url = str(cfg.get("callFinishUrl"));
        if (url.isEmpty()) return;

        String scope = str(cfg.get("pushScope"));
        if (scope.isEmpty()) scope = "connected";
        if ("connected".equals(scope) && !connected) {
            return;
        }
        List<String> intentGrades = asStringList(cfg.get("intentGrades"));
        if (intentGrades.isEmpty()) {
            Map<String, Object> pushCfg = getDecryptedSection(ownerUserId, "push");
            intentGrades = asStringList(pushCfg.get("intentGrades"));
        }
        if (!intentGrades.isEmpty() && !matchesGradeList(intentGrades, grade)) {
            return;
        }

        String secret = str(cfg.get("signingSecret"));
        deliverSignedWebhook(tenantId, ownerUserId, "webhook_call_finish", "USER_PHONE_FINISH_NOTIFY", url, secret, payload);
    }

    private void dispatchPostCallWecom(
            Long tenantId, Long ownerUserId, Map<String, Object> payload, String grade
    ) {
        Map<String, Object> cfg = getDecryptedSection(ownerUserId, "wecom");
        if (!toBool(cfg.get("enabled"))) return;
        String corpId = str(cfg.get("corpId"));
        String corpSecret = str(cfg.get("corpSecret"));
        String agentId = str(cfg.get("agentId"));
        if (corpId.isEmpty() || corpSecret.isEmpty()) return;
        List<String> wecomGrades = asStringList(cfg.get("intentGrades"));
        if (wecomGrades.isEmpty()) {
            Map<String, Object> pushCfg = getDecryptedSection(ownerUserId, "push");
            wecomGrades = asStringList(pushCfg.get("intentGrades"));
        }
        if (!matchesGradeList(wecomGrades, grade)) return;
        if (agentId.isEmpty()) {
            // WeCom is switched on and can be saved like this (with at least two members), but no app message
            // leaves without the app id: leave the reason in the delivery log instead of a silence
            saveDeliveryLog(tenantId, ownerUserId, "wecom", "WECOM_INTENT_PUSH",
                    "https://qyapi.weixin.qq.com/cgi-bin/message/send", 0, false, 0,
                    truncate(toJson(payload), 2500),
                    "未配置企业微信应用 ID (agentId)，无法发送应用消息");
            return;
        }

        long startMs = System.currentTimeMillis();
        int status = 0;
        boolean ok = false;
        String respPreview;
        String maskedUrl = "https://qyapi.weixin.qq.com/cgi-bin/message/send?agentid=" + agentId;
        try {
            String tokenUrl = "https://qyapi.weixin.qq.com/cgi-bin/gettoken?corpid="
                    + URLEncoder.encode(corpId, StandardCharsets.UTF_8)
                    + "&corpsecret=" + URLEncoder.encode(corpSecret, StandardCharsets.UTF_8);
            HttpResponse<InputStream> tokResp = httpClient.send(
                    HttpRequest.newBuilder().uri(URI.create(tokenUrl)).timeout(Duration.ofSeconds(5)).GET().build(),
                    HttpResponse.BodyHandlers.ofInputStream()
            );
            Map<String, Object> tokMap = parseMap(readBoundedUtf8(tokResp.body(), MAX_RESPONSE_BYTES));
            String accessToken = str(tokMap.get("access_token"));
            if (tokResp.statusCode() != 200 || accessToken.isEmpty()) {
                status = tokResp.statusCode();
                respPreview = truncate("获取企微 Token 失败: " + str(tokMap.get("errmsg")), MAX_LOG_PREVIEW);
            } else {
                List<String> memberIds = extractWecomMemberIds(cfg.get("selectedMembers"));
                String toUser = memberIds.isEmpty() ? "@all" : String.join("|", memberIds);
                String content = "【AI外呼高意向提醒】\n客户：" + str(payload.get("customerName"))
                        + "（" + str(payload.get("phone")) + "）\n意向等级：" + str(grade)
                        + "\n通话时长：" + payload.getOrDefault("durationSec", 0) + "秒"
                        + "\n结束原因：" + str(payload.get("endReason"));
                Map<String, Object> sendBody = new LinkedHashMap<>();
                sendBody.put("touser", toUser);
                sendBody.put("msgtype", "text");
                sendBody.put("agentid", toInt(agentId, 0));
                sendBody.put("text", Map.of("content", content));
                String sendUrl = "https://qyapi.weixin.qq.com/cgi-bin/message/send?access_token="
                        + URLEncoder.encode(accessToken, StandardCharsets.UTF_8);
                HttpResponse<InputStream> sendResp = httpClient.send(
                        HttpRequest.newBuilder()
                                .uri(URI.create(sendUrl))
                                .timeout(Duration.ofSeconds(5))
                                .header("Content-Type", "application/json; charset=utf-8")
                                .POST(HttpRequest.BodyPublishers.ofString(toJson(sendBody), StandardCharsets.UTF_8))
                                .build(),
                        HttpResponse.BodyHandlers.ofInputStream()
                );
                status = sendResp.statusCode();
                String raw = readBoundedUtf8(sendResp.body(), MAX_RESPONSE_BYTES);
                Map<String, Object> rm = parseMap(raw);
                ok = status == 200 && toInt(rm.get("errcode"), -1) == 0;
                respPreview = truncate(raw, MAX_LOG_PREVIEW);
            }
        } catch (Exception e) {
            respPreview = truncate("企微自动推送失败: " + scrubSecrets(e.getMessage()), MAX_LOG_PREVIEW);
        }
        int latency = (int) Math.min(Integer.MAX_VALUE, System.currentTimeMillis() - startMs);
        saveDeliveryLog(tenantId, ownerUserId, "wecom", "WECOM_INTENT_PUSH", maskedUrl,
                status, ok, latency, truncate(toJson(payload), 2500), respPreview);
    }

    private List<String> extractWecomMemberIds(Object raw) {
        List<String> ids = new ArrayList<>();
        if (raw instanceof Collection<?> col) {
            for (Object item : col) {
                String uid = "";
                if (item instanceof Map<?, ?> m) {
                    uid = str(m.get("userId"));
                    if (uid.isEmpty()) uid = str(m.get("userid"));
                } else if (item != null) {
                    uid = str(item);
                }
                if (!uid.isEmpty() && !ids.contains(uid)) {
                    ids.add(uid);
                }
            }
        }
        return ids;
    }

    private void deliverSignedWebhook(
            Long tenantId, Long ownerUserId, String channel, String eventAction,
            String url, String secret, Map<String, Object> payload
    ) {
        long startMs = System.currentTimeMillis();
        int status = 0;
        boolean ok = false;
        String respPreview;
        String bodyJson = toJson(payload);
        try {
            validateExternalHttpUrl(url, true);
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/json; charset=utf-8")
                    .header("User-Agent", "AICall-Webhook/1.0")
                    .header("X-AiCall-Event", eventAction);
            if (secret != null && !secret.isEmpty()) {
                String ts = String.valueOf(Instant.now().getEpochSecond());
                String sig = hmacSha256Hex(secret, ts + "." + bodyJson);
                reqBuilder.header("X-AiCall-Timestamp", ts);
                reqBuilder.header("X-AiCall-Signature", "sha256=" + sig);
            }
            HttpResponse<InputStream> resp = httpClient.send(
                    reqBuilder.POST(HttpRequest.BodyPublishers.ofString(bodyJson, StandardCharsets.UTF_8)).build(),
                    HttpResponse.BodyHandlers.ofInputStream()
            );
            status = resp.statusCode();
            ok = status >= 200 && status < 300;
            respPreview = truncate(readBoundedUtf8(resp.body(), MAX_RESPONSE_BYTES), MAX_LOG_PREVIEW);
        } catch (Exception e) {
            respPreview = truncate("自动回调推送失败: " + scrubSecrets(e.getMessage()), MAX_LOG_PREVIEW);
        }
        int latency = (int) Math.min(Integer.MAX_VALUE, System.currentTimeMillis() - startMs);
        saveDeliveryLog(tenantId, ownerUserId, channel, eventAction, url,
                status, ok, latency, truncate(bodyJson, 3000), respPreview);
    }

    private boolean matchesGradeList(List<String> allowedGrades, String actualGrade) {
        if (allowedGrades == null || allowedGrades.isEmpty() || actualGrade == null || actualGrade.isBlank()) {
            return false;
        }
        String norm = actualGrade.trim().toUpperCase(Locale.ROOT);
        String actualLetter = norm.substring(0, 1);
        for (String g : allowedGrades) {
            if (g == null || g.isBlank()) continue;
            String gNorm = g.trim().toUpperCase(Locale.ROOT);
            if (norm.equals(gNorm) || actualLetter.equals(gNorm.substring(0, 1))) {
                return true;
            }
        }
        return false;
    }

    private Map<String, Object> sanitizeAndValidate(
            AuthUser user, String section, Map<String, Object> existing, Map<String, Object> incoming
    ) {
        Map<String, Object> clean = new LinkedHashMap<>();
        switch (section) {
            case "push" -> {
                clean.put("intentGrades", filterAllowedStrings(incoming.get("intentGrades"), INTENT_GRADES,
                        asStringList(existing.get("intentGrades"))));
                clean.put("llmGrades", filterAllowedStrings(incoming.get("llmGrades"), LLM_GRADES,
                        asStringList(existing.get("llmGrades"))));
                String llmRule = incoming.containsKey("llmCustomRule") ? str(incoming.get("llmCustomRule")) : str(existing.get("llmCustomRule"));
                validateCustomRule(llmRule);
                clean.put("llmCustomRule", llmRule);

                boolean assignEnabled = incoming.containsKey("assignEnabled") ? toBool(incoming.get("assignEnabled")) : toBool(existing.get("assignEnabled"));
                clean.put("assignEnabled", assignEnabled);

                List<Long> assignUserIds = incoming.containsKey("assignUserIds")
                        ? validateTenantUserIds(user, incoming.get("assignUserIds"))
                        : asLongList(existing.get("assignUserIds"));
                clean.put("assignUserIds", assignUserIds);

                String target = incoming.containsKey("assignTarget") ? str(incoming.get("assignTarget")) : str(existing.get("assignTarget"));
                if (!target.equals("call_only") && !target.equals("call_and_crm")) {
                    target = "call_only";
                }
                clean.put("assignTarget", target);

                clean.put("assignIntentGrades", filterAllowedStrings(incoming.get("assignIntentGrades"), INTENT_GRADES,
                        asStringList(existing.get("assignIntentGrades"))));
                clean.put("assignLlmGrades", filterAllowedStrings(incoming.get("assignLlmGrades"), LLM_GRADES,
                        asStringList(existing.get("assignLlmGrades"))));
                String assignLlmRule = incoming.containsKey("assignLlmCustomRule")
                        ? str(incoming.get("assignLlmCustomRule")) : str(existing.get("assignLlmCustomRule"));
                validateCustomRule(assignLlmRule);
                clean.put("assignLlmCustomRule", assignLlmRule);

                boolean onlineOnly = incoming.containsKey("assignOnlineOnly") ? toBool(incoming.get("assignOnlineOnly")) : toBool(existing.get("assignOnlineOnly"));
                clean.put("assignOnlineOnly", onlineOnly);
                clean.put("assignUnreadStop", onlineOnly && (incoming.containsKey("assignUnreadStop")
                        ? toBool(incoming.get("assignUnreadStop")) : toBool(existing.get("assignUnreadStop"))));
                int unreadLimit = incoming.containsKey("assignUnreadLimit")
                        ? toInt(incoming.get("assignUnreadLimit"), 50) : toInt(existing.get("assignUnreadLimit"), 50);
                if (unreadLimit < 1 || unreadLimit > 5000) {
                    throw new BizException(422, "未读跳过阈值必须在 1~5000 之间");
                }
                clean.put("assignUnreadLimit", unreadLimit);

                clean.put("assignForceConcurrent", onlineOnly && (incoming.containsKey("assignForceConcurrent")
                        ? toBool(incoming.get("assignForceConcurrent")) : toBool(existing.get("assignForceConcurrent"))));
                int forcePer = incoming.containsKey("assignForceConcurrentPer")
                        ? toInt(incoming.get("assignForceConcurrentPer"), 20) : toInt(existing.get("assignForceConcurrentPer"), 20);
                if (forcePer < 1 || forcePer > 500) {
                    throw new BizException(422, "单人并发数必须在 1~500 之间");
                }
                clean.put("assignForceConcurrentPer", forcePer);
            }
            case "wecom" -> {
                boolean enabled = incoming.containsKey("enabled") ? toBool(incoming.get("enabled")) : toBool(existing.get("enabled"));
                String storedCorpId = str(existing.get("corpId"));
                String corpId = incoming.containsKey("corpId") ? str(incoming.get("corpId")) : storedCorpId;
                boolean hasStoredSecret = !str(existing.get("corpSecret")).isEmpty();
                String corpSecret = incoming.containsKey("corpSecret")
                        ? str(incoming.get("corpSecret"))
                        : (hasStoredSecret ? SecretCryptoService.MASK : "");
                String agentId = incoming.containsKey("agentId") ? str(incoming.get("agentId")) : str(existing.get("agentId"));
                String llmRule = incoming.containsKey("llmCustomRule") ? str(incoming.get("llmCustomRule")) : str(existing.get("llmCustomRule"));
                validateCustomRule(llmRule);
                List<Map<String, String>> members = incoming.containsKey("selectedMembers")
                        ? sanitizeMembers(incoming.get("selectedMembers"))
                        : sanitizeMembers(existing.get("selectedMembers"));

                // P1 Guard: Changing CorpId while reusing masked stored CorpSecret is forbidden
                boolean corpChanged = !storedCorpId.isEmpty() && !corpId.isEmpty() && !corpId.equals(storedCorpId);
                if (corpChanged && hasStoredSecret && SecretCryptoService.MASK.equals(corpSecret)) {
                    throw new BizException(422, "修改 CorpId 后禁止复用已存掩码 CorpSecret，请重新填写密钥");
                }

                boolean secretReady = (!corpSecret.isEmpty() && !SecretCryptoService.MASK.equals(corpSecret))
                        || (SecretCryptoService.MASK.equals(corpSecret) && hasStoredSecret);
                if (enabled) {
                    if (corpId.isEmpty() || !secretReady) {
                        throw new BizException(422, "启用企业微信推送时，CorpId 与 CorpSecret 不能为空");
                    }
                    if (agentId.isEmpty() && members.size() < 2) {
                        throw new BizException(422, "未填写应用ID (agentId) 时，最少需配置 2 个推送成员");
                    }
                }
                clean.put("enabled", enabled);
                clean.put("corpId", corpId);
                clean.put("corpSecret", corpSecret);
                clean.put("agentId", agentId);
                clean.put("intentGrades", filterAllowedStrings(incoming.get("intentGrades"), INTENT_GRADES,
                        asStringList(existing.get("intentGrades"))));
                clean.put("llmGrades", filterAllowedStrings(incoming.get("llmGrades"), LLM_GRADES,
                        asStringList(existing.get("llmGrades"))));
                clean.put("llmCustomRule", llmRule);
                clean.put("selectedMembers", members);
            }
            case "webhook" -> {
                String scope = incoming.containsKey("pushScope") ? str(incoming.get("pushScope")) : str(existing.get("pushScope"));
                if (!scope.equals("all") && !scope.equals("connected")) {
                    scope = "connected";
                }
                String llmRule = incoming.containsKey("llmCustomRule") ? str(incoming.get("llmCustomRule")) : str(existing.get("llmCustomRule"));
                validateCustomRule(llmRule);

                String storedCallUrl = str(existing.get("callFinishUrl"));
                String storedCrmUrl = str(existing.get("crmMoveUrl"));
                String callFinishUrl = incoming.containsKey("callFinishUrl") ? str(incoming.get("callFinishUrl")) : storedCallUrl;
                String crmMoveUrl = incoming.containsKey("crmMoveUrl") ? str(incoming.get("crmMoveUrl")) : storedCrmUrl;
                if (!callFinishUrl.isEmpty()) validateExternalHttpUrl(callFinishUrl, false);
                if (!crmMoveUrl.isEmpty()) validateExternalHttpUrl(crmMoveUrl, false);

                boolean hasStoredSecret = !str(existing.get("signingSecret")).isEmpty();
                String signingSecret = incoming.containsKey("signingSecret")
                        ? str(incoming.get("signingSecret"))
                        : (hasStoredSecret ? SecretCryptoService.MASK : "");

                // P1 Guard: Changing either webhook URL to a new non-empty target cannot reuse stored masked signingSecret
                boolean callUrlChanged = !callFinishUrl.isEmpty() && !callFinishUrl.equals(storedCallUrl);
                boolean crmUrlChanged = !crmMoveUrl.isEmpty() && !crmMoveUrl.equals(storedCrmUrl);
                if ((callUrlChanged || crmUrlChanged) && hasStoredSecret && SecretCryptoService.MASK.equals(signingSecret)) {
                    throw new BizException(422, "修改回调地址后禁止复用已存签名密钥，请重新填写或清空签名密钥");
                }

                clean.put("pushScope", scope);
                clean.put("intentGrades", filterAllowedStrings(incoming.get("intentGrades"), INTENT_GRADES,
                        asStringList(existing.get("intentGrades"))));
                clean.put("llmGrades", filterAllowedStrings(incoming.get("llmGrades"), LLM_GRADES,
                        asStringList(existing.get("llmGrades"))));
                clean.put("llmCustomRule", llmRule);
                clean.put("callFinishUrl", callFinishUrl);
                clean.put("crmMoveUrl", crmMoveUrl);
                clean.put("signingSecret", signingSecret);
            }
            case "more" -> {
                int interval = incoming.containsKey("dialIntervalSec")
                        ? toInt(incoming.get("dialIntervalSec"), 0) : toInt(existing.get("dialIntervalSec"), 0);
                if (interval < 0 || interval > 3600) {
                    throw new BizException(422, "拨打间隔秒数必须在 0~3600 之间");
                }
                List<Integer> days = incoming.containsKey("cleanupDays")
                        ? sanitizeCleanupDays(incoming.get("cleanupDays"))
                        : sanitizeCleanupDays(existing.get("cleanupDays"));
                clean.put("dialIntervalSec", interval);
                clean.put("cleanupDays", days);
            }
            default -> throw new BizException(422, "不支持的配置分节: " + section);
        }
        return clean;
    }

    private void validateExternalHttpUrl(String rawUrl, boolean strictResolve) {
        if (rawUrl.length() > 500) {
            throw new BizException(422, "回调地址长度不能超过 500 字符");
        }
        URI uri;
        try {
            uri = URI.create(rawUrl);
        } catch (Exception e) {
            throw new BizException(422, "回调地址格式非法");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new BizException(422, "回调地址仅支持 http:// 或 https:// 协议");
        }
        if (uri.getUserInfo() != null) {
            throw new BizException(422, "回调地址禁止包含用户名/密码凭据 (userinfo)");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new BizException(422, "回调地址缺少有效主机名");
        }
        String normHost = host.toLowerCase(Locale.ROOT).replaceAll("\\.+$", "");
        if (normHost.equals("localhost") || normHost.endsWith(".localhost")
                || normHost.endsWith(".local") || normHost.endsWith(".internal")) {
            throw new BizException(422, "安全策略禁止将回调地址指向本机或内网域名");
        }
        try {
            InetAddress[] addrs = InetAddress.getAllByName(normHost);
            if (addrs.length == 0 && strictResolve) {
                throw new BizException(422, "无法解析回调目标域名: " + normHost);
            }
            for (InetAddress addr : addrs) {
                if (isPrivateOrLoopback(addr)) {
                    throw new BizException(422, "安全策略禁止向内网/回环/云元数据地址发起回调: " + normHost);
                }
            }
        } catch (BizException e) {
            throw e;
        } catch (Exception e) {
            if (strictResolve) {
                throw new BizException(422, "回调目标域名解析失败，已拦截出站请求: " + normHost);
            }
        }
    }

    private boolean isPrivateOrLoopback(InetAddress addr) {
        if (addr.isAnyLocalAddress() || addr.isLoopbackAddress() || addr.isLinkLocalAddress()
                || addr.isSiteLocalAddress() || addr.isMulticastAddress()) {
            return true;
        }
        byte[] b = addr.getAddress();
        if (b.length == 4) {
            int b0 = b[0] & 0xFF;
            int b1 = b[1] & 0xFF;
            // 0.0.0.0/8, 100.64.0.0/10 (CGNAT), 169.254.0.0/16 (metadata), 198.18.0.0/15, 240.0.0.0/4
            if (b0 == 0
                    || (b0 == 100 && b1 >= 64 && b1 <= 127)
                    || (b0 == 169 && b1 == 254)
                    || (b0 == 198 && (b1 == 18 || b1 == 19))
                    || b0 >= 240) {
                return true;
            }
        } else if (b.length == 16) {
            int b0 = b[0] & 0xFF;
            int b1 = b[1] & 0xFF;
            // fc00::/7 (ULA), 2002::/16 (6to4), 2001:0000::/32 (Teredo), 64:ff9b::/96 (NAT64)
            if ((b0 & 0xFE) == 0xFC) return true;
            if (b0 == 0x20 && b1 == 0x02) return true;
            if (b0 == 0x20 && b1 == 0x01 && b[2] == 0 && b[3] == 0) return true;
            if (b0 == 0x00 && b1 == 0x64 && (b[2] & 0xFF) == 0xFF && (b[3] & 0xFF) == 0x9B) return true;
        }
        return false;
    }

    private void validateCustomRule(String rule) {
        if (rule.length() > 500) {
            throw new BizException(422, "补充规则长度不能超过 500 字符");
        }
        if (rule.isEmpty()) return;
        // Split on commas outside {...} quantifiers so a{2,5} stays intact
        String[] parts = rule.split("[,，](?![^{]*})");
        if (parts.length > 20) {
            throw new BizException(422, "补充规则最多支持 20 条子规则");
        }
        for (String part : parts) {
            String token = part.trim();
            if (token.isEmpty()) continue;
            if (token.length() > 80) {
                throw new BizException(422, "单条补充规则长度不能超过 80 字符");
            }
            if (DANGEROUS_REGEX.matcher(token).find()) {
                throw new BizException(422, "补充规则包含不安全的正则语法（禁止嵌套量词/反向引用/环视）: " + token);
            }
            try {
                Pattern.compile(token);
            } catch (PatternSyntaxException e) {
                throw new BizException(422, "补充规则包含非法正则表达式: " + token);
            }
        }
    }

    private List<Long> validateTenantUserIds(AuthUser user, Object raw) {
        List<Long> ids = asLongList(raw);
        if (ids.isEmpty()) return List.of();
        LambdaQueryWrapper<SysUser> qw = new LambdaQueryWrapper<SysUser>()
                .eq(SysUser::getTenantId, user.tenantId())
                .eq(SysUser::getEnabled, 1)
                .in(SysUser::getId, ids);
        if (!user.isAdmin()) {
            qw.eq(SysUser::getRole, "EMPLOYEE");
        }
        List<SysUser> validUsers = userMapper.selectList(qw);
        Set<Long> validSet = new HashSet<>();
        for (SysUser u : validUsers) {
            if (!Objects.equals(u.getId(), user.id())) {
                validSet.add(u.getId());
            }
        }
        List<Long> filtered = new ArrayList<>();
        for (Long id : ids) {
            if (validSet.contains(id) && !filtered.contains(id)) {
                filtered.add(id);
            }
        }
        return filtered;
    }

    private List<Map<String, String>> sanitizeMembers(Object raw) {
        List<Map<String, String>> out = new ArrayList<>();
        if (!(raw instanceof Collection<?> col)) return out;
        Set<String> seen = new HashSet<>();
        for (Object item : col) {
            if (!(item instanceof Map<?, ?> map)) continue;
            String userId = str(map.get("userId"));
            if (userId.isEmpty() || !seen.add(userId)) continue;
            Map<String, String> clean = new LinkedHashMap<>();
            clean.put("userId", userId);
            clean.put("name", str(map.get("name")).isEmpty() ? userId : str(map.get("name")));
            clean.put("department", str(map.get("department")));
            out.add(clean);
            if (out.size() >= 200) break;
        }
        return out;
    }

    private List<Integer> sanitizeCleanupDays(Object raw) {
        List<Integer> out = new ArrayList<>();
        if (!(raw instanceof Collection<?> col)) return out;
        for (Object item : col) {
            int d = toInt(item, -1);
            if (d >= 1 && d <= 7 && !out.contains(d)) {
                out.add(d);
            }
        }
        Collections.sort(out);
        return out;
    }

    @Scheduled(cron = "0 30 3 * * *")
    public void cleanupExpiredDeliveryLogs() {
        try {
            int todayDow = LocalDate.now().getDayOfWeek().getValue(); // 1 (Mon) .. 7 (Sun)
            LocalDateTime cutoff = LocalDateTime.now().minusDays(30);
            List<UserPushConfig> moreRows = configMapper.selectList(new LambdaQueryWrapper<UserPushConfig>()
                    .eq(UserPushConfig::getSection, "more"));
            for (UserPushConfig row : moreRows) {
                if (row.getUserId() == null) continue;
                Map<String, Object> cfg = parseMap(row.getPayloadJson());
                List<Integer> cleanupDays = sanitizeCleanupDays(cfg.get("cleanupDays"));
                if (!cleanupDays.isEmpty() && cleanupDays.contains(todayDow)) {
                    jdbcTemplate.update("DELETE FROM push_delivery_log WHERE user_id = ? AND created_at < ?",
                            row.getUserId(), cutoff);
                }
            }
        } catch (Exception e) {
            log.warn("Scheduled cleanup of push_delivery_log failed: {}", e.getMessage());
        }
    }

    private Map<String, Object> buildSampleWebhookPayload(AuthUser user, String normType) {
        long now = System.currentTimeMillis();
        LocalDateTime nowDt = LocalDateTime.now();
        if ("crm_move".equals(normType)) {
            Map<String, Object> member = new LinkedHashMap<>();
            member.put("id", 0L);
            member.put("mobile", "13800138000");
            member.put("name", "张先生(测试)");
            member.put("grade", "A类(较强)");
            Map<String, Object> crmPayload = new LinkedHashMap<>();
            crmPayload.put("action", "CRM_MOVE_NOTIFY");
            crmPayload.put("moveType", "CLAIM_FROM_SEA");
            crmPayload.put("customerId", 0L);
            crmPayload.put("customerName", "张先生(测试)");
            crmPayload.put("phone", "13800138000");
            crmPayload.put("grade", "A类(较强)");
            crmPayload.put("member_info", member);
            crmPayload.put("operator", user.username());
            crmPayload.put("reason", "测试推送：公海客户流转事件校验");
            crmPayload.put("occurredAt", nowDt.toString());
            return crmPayload;
        }
        String sampleUuid = "test-call-" + now;
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("action", "USER_PHONE_FINISH_NOTIFY");
        payload.put("uuid", sampleUuid);
        payload.put("callUuid", sampleUuid);
        payload.put("direction", "outbound");
        payload.put("userId", user.id());
        payload.put("username", user.username());
        payload.put("phone", "13800138000");
        payload.put("name", "张先生(测试)");
        payload.put("customerName", "张先生(测试)");
        payload.put("scriptName", "春季升学规划顾问(测试)");
        payload.put("taskName", "测试外呼任务");
        payload.put("intention", 9);
        payload.put("grade", "A类(较强)");
        payload.put("dialtime", now - 65_000L);
        payload.put("connectedTime", now - 58_000L);
        payload.put("hanguptime", now - 4_000L);
        payload.put("conversationtime", 54);
        payload.put("durationSec", 54);
        payload.put("talkRoundCount", 4);
        payload.put("rounds", 4);
        payload.put("markedValid", true);
        payload.put("remark", "客户对春季升学规划有明确意向，约定今晚 19:30 回访");
        payload.put("endReason", "正常挂断");
        payload.put("hangupParty", "callee");
        payload.put("endedAt", nowDt.toString());
        payload.put("chatList", List.of(
                Map.of("role", "ai", "text", "您好，这里是智能升学规划顾问，请问高三选科资料需要发您一份吗？", "time", "19:20:02", "node", "开场白", "hasAudio", true, "isLlm", false),
                Map.of("role", "user", "text", "可以的，发我微信吧，顺便发一下收费标准。", "time", "19:20:10", "node", "", "hasAudio", false, "isLlm", false)
        ));
        return payload;
    }

    private PushDeliveryLog saveDeliveryLog(
            Long tenantId, Long userId, String channel, String action, String url,
            int status, boolean ok, int latencyMs, String reqPreview, String respPreview
    ) {
        PushDeliveryLog log = new PushDeliveryLog();
        log.setTenantId(tenantId);
        log.setUserId(userId);
        log.setChannel(channel);
        log.setEventAction(action);
        log.setTargetUrl(truncate(url, 500));
        log.setHttpStatus(status);
        log.setSuccess(ok ? 1 : 0);
        log.setLatencyMs(latencyMs);
        log.setRequestPreview(reqPreview);
        log.setResponsePreview(respPreview);
        log.setCreatedAt(LocalDateTime.now());
        logMapper.insert(log);
        return log;
    }

    private String ensureValidPhoneToken(AuthUser user) {
        UserPushConfig row = findRow(user.id(), "webhook");
        if (row != null && row.getValidPhoneToken() != null && !row.getValidPhoneToken().isBlank()) {
            return row.getValidPhoneToken();
        }
        String token = generateToken();
        if (row == null) {
            row = new UserPushConfig();
            row.setTenantId(user.tenantId());
            row.setUserId(user.id());
            row.setSection("webhook");
            row.setPayloadJson(toJson(defaultPayload("webhook")));
            row.setValidPhoneToken(token);
            row.setUpdatedAt(LocalDateTime.now());
            try {
                configMapper.insert(row);
                return token;
            } catch (DataIntegrityViolationException race) {
                UserPushConfig existing = findRow(user.id(), "webhook");
                if (existing != null && existing.getValidPhoneToken() != null && !existing.getValidPhoneToken().isBlank()) {
                    return existing.getValidPhoneToken();
                }
                throw race;
            }
        } else {
            row.setValidPhoneToken(token);
            row.setUpdatedAt(LocalDateTime.now());
            configMapper.updateById(row);
            return token;
        }
    }

    private String readBoundedUtf8(InputStream in, int maxBytes) throws Exception {
        if (in == null) return "";
        try (InputStream stream = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int total = 0;
            int n;
            while ((n = stream.read(buf)) != -1) {
                int remain = maxBytes - total;
                if (remain <= 0) break;
                int toWrite = Math.min(n, remain);
                out.write(buf, 0, toWrite);
                total += toWrite;
                if (total >= maxBytes) break;
            }
            return out.toString(StandardCharsets.UTF_8);
        }
    }

    private String scrubSecrets(String msg) {
        if (msg == null) return "";
        return msg.replaceAll("(?i)(corpsecret|secret|token|password)=[^&\\s\"']+", "$1=***");
    }

    private Map<String, Object> getDecryptedSection(Long userId, String section) {
        UserPushConfig row = findRow(userId, section);
        Map<String, Object> merged = new LinkedHashMap<>(defaultPayload(section));
        if (row != null) {
            merged.putAll(parseMap(row.getPayloadJson()));
        }
        return crypto.decryptForRuntime(merged);
    }

    private UserPushConfig findRow(Long userId, String section) {
        return configMapper.selectOne(new LambdaQueryWrapper<UserPushConfig>()
                .eq(UserPushConfig::getUserId, userId)
                .eq(UserPushConfig::getSection, section));
    }

    private Map<String, Object> defaultPayload(String section) {
        Map<String, Object> d = new LinkedHashMap<>();
        switch (section) {
            case "push" -> {
                d.put("intentGrades", List.of("A类(较强)", "B类(一般)"));
                d.put("llmGrades", List.of());
                d.put("llmCustomRule", "");
                d.put("assignEnabled", false);
                d.put("assignUserIds", List.of());
                d.put("assignTarget", "call_only");
                d.put("assignIntentGrades", List.of("A类(较强)", "B类(一般)"));
                d.put("assignLlmGrades", List.of());
                d.put("assignLlmCustomRule", "");
                d.put("assignOnlineOnly", false);
                d.put("assignUnreadStop", false);
                d.put("assignUnreadLimit", 50);
                d.put("assignForceConcurrent", false);
                d.put("assignForceConcurrentPer", 20);
            }
            case "wecom" -> {
                d.put("enabled", false);
                d.put("corpId", "");
                d.put("corpSecret", "");
                d.put("agentId", "");
                d.put("intentGrades", List.of("A类(较强)", "B类(一般)"));
                d.put("llmGrades", List.of());
                d.put("llmCustomRule", "");
                d.put("selectedMembers", List.of());
            }
            case "webhook" -> {
                d.put("pushScope", "connected");
                d.put("intentGrades", List.of("A类(较强)", "B类(一般)"));
                d.put("llmGrades", List.of());
                d.put("llmCustomRule", "");
                d.put("callFinishUrl", "");
                d.put("crmMoveUrl", "");
                d.put("signingSecret", "");
            }
            case "more" -> {
                d.put("dialIntervalSec", 0);
                d.put("cleanupDays", List.of());
            }
            default -> {}
        }
        return d;
    }

    private void validateSection(String section) {
        if (section == null || !VALID_SECTIONS.contains(section)) {
            throw new BizException(422, "不支持的对接与推送配置分节: " + section);
        }
    }

    private String generateToken() {
        byte[] bytes = new byte[16];
        secureRandom.nextBytes(bytes);
        StringBuilder sb = new StringBuilder(32);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    private String hmacSha256Hex(String secret, String data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] raw = mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder(raw.length * 2);
        for (byte b : raw) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    private List<String> filterAllowedStrings(Object raw, List<String> allowed, List<String> fallback) {
        if (raw == null) return fallback;
        if (!(raw instanceof Collection<?> col)) return fallback;
        Set<String> allowedSet = new HashSet<>(allowed);
        List<String> out = new ArrayList<>();
        for (Object item : col) {
            String s = str(item);
            if (allowedSet.contains(s) && !out.contains(s)) {
                out.add(s);
            }
        }
        return out;
    }

    private List<String> asStringList(Object raw) {
        List<String> out = new ArrayList<>();
        if (raw instanceof Collection<?> col) {
            for (Object item : col) {
                String s = str(item);
                if (!s.isEmpty()) out.add(s);
            }
        }
        return out;
    }

    private List<Long> asLongList(Object raw) {
        List<Long> out = new ArrayList<>();
        if (raw instanceof Collection<?> col) {
            for (Object item : col) {
                try {
                    long v = Long.parseLong(String.valueOf(item).trim());
                    if (v > 0 && !out.contains(v)) out.add(v);
                } catch (Exception ignored) {
                }
            }
        }
        return out;
    }

    private boolean toBool(Object v) {
        if (v instanceof Boolean b) return b;
        if (v instanceof Number n) return n.intValue() != 0;
        return "true".equalsIgnoreCase(String.valueOf(v)) || "1".equals(String.valueOf(v));
    }

    private int toInt(Object v, int def) {
        if (v instanceof Number n) return n.intValue();
        try {
            return Integer.parseInt(String.valueOf(v).trim());
        } catch (Exception e) {
            return def;
        }
    }

    private String str(Object v) {
        return v == null ? "" : String.valueOf(v).trim();
    }

    private String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }

    private Map<String, Object> parseMap(String json) {
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            throw new IllegalStateException("JSON serialize failed", e);
        }
    }
}

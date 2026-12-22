package com.aicall.module.admin.controller;

import com.aicall.bridge.ChituCtiClient;
import com.aicall.bridge.ChituNativeCtiWsClient;
import com.aicall.bridge.InfraSyncService;
import com.aicall.bridge.VoiceRuntimeClient;
import com.aicall.common.BizException;
import com.aicall.common.R;
import com.aicall.common.SecretCryptoService;
import com.aicall.module.admin.entity.SipLine;
import com.aicall.module.admin.entity.SysTenant;
import com.aicall.module.admin.entity.SysUser;
import com.aicall.module.admin.mapper.SipLineMapper;
import com.aicall.module.admin.mapper.SysUserMapper;
import com.aicall.module.admin.service.AuditLogService;
import com.aicall.module.admin.service.TenantService;
import com.aicall.security.AuthContext;
import com.aicall.security.AuthUser;
import com.aicall.security.RequireAdmin;
import com.aicall.security.RequireSuperAdmin;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.*;

@RestController
@RequestMapping("/api/v1")
public class AdminLineController {
    private static final Set<String> VALID_TRANSPORTS = Set.of("rtp", "hybrid", "ws");
    private static final Set<String> VALID_DIAL_MODES = Set.of("sim", "chitu_ws", "sip_rtp");

    private final SipLineMapper lineMapper;
    private final SysUserMapper userMapper;
    private final TenantService tenantService;
    private final SecretCryptoService crypto;
    private final InfraSyncService infraSyncService;
    private final VoiceRuntimeClient runtimeClient;
    private final ChituNativeCtiWsClient nativeCtiWsClient;
    private final AuditLogService auditLogService;
    private final ObjectMapper objectMapper;

    public AdminLineController(
            SipLineMapper lineMapper,
            SysUserMapper userMapper,
            TenantService tenantService,
            SecretCryptoService crypto,
            InfraSyncService infraSyncService,
            VoiceRuntimeClient runtimeClient,
            ChituNativeCtiWsClient nativeCtiWsClient,
            AuditLogService auditLogService,
            ObjectMapper objectMapper
    ) {
        this.lineMapper = lineMapper;
        this.userMapper = userMapper;
        this.tenantService = tenantService;
        this.crypto = crypto;
        this.infraSyncService = infraSyncService;
        this.runtimeClient = runtimeClient;
        this.nativeCtiWsClient = nativeCtiWsClient;
        this.auditLogService = auditLogService;
        this.objectMapper = objectMapper;
    }

    public record LineReq(
            Long tenantId,
            @NotBlank String name,
            Boolean enabled,
            String mediaTransport,
            String dialMode,
            String sipServer,
            Integer sipPort,
            String username,
            String password,
            Long ownerUserId,
            Long scriptId,
            String voiceCode,
            Integer concurrencyLimit,
            String wsExt,
            String ctiSeatNumber,
            String ctiDialPath
    ) {}

    public record PowerReq(boolean enabled) {}

    @GetMapping("/admin/lines")
    @RequireAdmin
    public R<List<Map<String, Object>>> list(
            @RequestParam(required = false) Long tenantId,
            HttpServletRequest httpReq
    ) {
        AuthUser actor = AuthContext.get(httpReq);
        Long filterTenantId = actor.isSuperAdmin() ? tenantId : actor.tenantId();

        LambdaQueryWrapper<SipLine> qw = new LambdaQueryWrapper<SipLine>().orderByAsc(SipLine::getId);
        if (filterTenantId != null) {
            qw.eq(SipLine::getTenantId, filterTenantId);
        }
        List<SipLine> lines = lineMapper.selectList(qw);

        Map<Long, SysUser> userMap = new HashMap<>();
        LambdaQueryWrapper<SysUser> uqw = new LambdaQueryWrapper<>();
        if (filterTenantId != null) {
            uqw.eq(SysUser::getTenantId, filterTenantId);
        }
        for (SysUser u : userMapper.selectList(uqw)) userMap.put(u.getId(), u);
        Map<Long, SysTenant> tenantMap = tenantService.mapAll();
        Map<String, Object> runtimeStatus = runtimeClient.getLinesStatusSafe();
        return R.ok(lines.stream().map(l -> toDisplay(
                l,
                userMap.get(l.getOwnerUserId()),
                tenantMap.get(l.getTenantId()),
                runtimeStatus
        )).toList());
    }

    @PostMapping("/admin/lines")
    @RequireSuperAdmin
    public R<Map<String, Object>> create(@Valid @RequestBody LineReq req, HttpServletRequest httpReq) {
        Long targetTenantId = req.tenantId() == null ? 1L : req.tenantId();
        SysTenant tenant = tenantService.findByIdCached(targetTenantId);
        if (tenant == null) {
            throw new BizException(404, "目标企业租户不存在");
        }

        String transport = validateTransport(req.mediaTransport());
        String dialMode = validateDialMode(req.dialMode());
        if ("chitu_ws".equals(dialMode)) {
            transport = "ws";
        } else if ("sip_rtp".equals(dialMode) && "ws".equals(transport)) {
            transport = "rtp";
        }
        validateOwner(req.ownerUserId(), targetTenantId);

        String normalizedUser = req.username() == null ? "" : req.username().trim();
        String normalizedWsExt = transport.equals("rtp") ? "" : (req.wsExt() == null || req.wsExt().isBlank() ? normalizedUser : req.wsExt().trim());
        if ("chitu_ws".equals(dialMode) && normalizedWsExt.isEmpty()) {
            throw new BizException(422, "赤兔 WS 实线模式必须填写赤兔分机号 (wsExt)");
        }
        validateWsExtUnique(normalizedWsExt, null);

        SipLine l = new SipLine();
        l.setTenantId(targetTenantId);
        l.setName(req.name().trim());
        l.setEnabled(req.enabled() == null || req.enabled() ? 1 : 0);
        l.setMediaTransport(transport);
        l.setDialMode(dialMode);
        l.setSipServer(req.sipServer() == null ? "" : req.sipServer().trim());
        l.setSipPort(req.sipPort() == null ? 5060 : req.sipPort());
        l.setUsername(normalizedUser);
        String pwd = req.password() == null ? "" : req.password();
        l.setPasswordEnc(pwd.isEmpty() || SecretCryptoService.MASK.equals(pwd) ? "" : crypto.encrypt(pwd));
        l.setOwnerUserId(req.ownerUserId());
        l.setScriptId(req.scriptId());
        l.setVoiceCode(req.voiceCode() == null || req.voiceCode().isBlank() ? "xiaoyun" : req.voiceCode().trim());
        l.setConcurrencyLimit(effectiveConcurrency(dialMode, req.concurrencyLimit()));
        l.setWsExt(normalizedWsExt);
        l.setExtraJson(buildExtraJson(null, req.ctiSeatNumber(), req.ctiDialPath()));
        l.setCreatedAt(LocalDateTime.now());
        l.setUpdatedAt(LocalDateTime.now());
        lineMapper.insert(l);

        infraSyncService.syncAll();
        nativeCtiWsClient.refreshFromConfig();
        auditLogService.record(targetTenantId, AuthContext.get(httpReq).username(), "LINE_CREATE", "line",
                String.valueOf(l.getId()), "新增线路 " + l.getName());
        SysUser owner = l.getOwnerUserId() != null ? userMapper.selectById(l.getOwnerUserId()) : null;
        return R.ok(toDisplay(l, owner, tenant, runtimeClient.getLinesStatusSafe()));
    }

    @PutMapping("/admin/lines/{id}")
    @RequireAdmin
    public R<Map<String, Object>> update(@PathVariable Long id, @Valid @RequestBody LineReq req, HttpServletRequest httpReq) {
        AuthUser actor = AuthContext.get(httpReq);
        SipLine l = lineMapper.selectById(id);
        if (l == null) throw new BizException(404, "线路不存在");

        if (!actor.isSuperAdmin()) {
            if (!Objects.equals(l.getTenantId(), actor.tenantId())) {
                throw new BizException(403, "无权操作其他企业的线路");
            }
            // TENANT_ADMIN may only bind/unbind owner within own tenant, adjust default script/voice & enabled state
            validateOwner(req.ownerUserId(), actor.tenantId());
            if (req.enabled() != null) l.setEnabled(req.enabled() ? 1 : 0);
            l.setOwnerUserId(req.ownerUserId());
            l.setScriptId(req.scriptId());
            if (req.voiceCode() != null && !req.voiceCode().isBlank()) {
                l.setVoiceCode(req.voiceCode().trim());
            }
            l.setUpdatedAt(LocalDateTime.now());
            lineMapper.updateById(l);

            infraSyncService.syncAll();
            nativeCtiWsClient.refreshFromConfig();
            auditLogService.record(l.getTenantId(), actor.username(), "LINE_ASSIGN", "line",
                    String.valueOf(id), "分配线路归属 " + l.getName());
            SysUser owner = l.getOwnerUserId() != null ? userMapper.selectById(l.getOwnerUserId()) : null;
            return R.ok(toDisplay(l, owner, tenantService.findByIdCached(l.getTenantId()), runtimeClient.getLinesStatusSafe()));
        }

        // SUPER_ADMIN full update (including tenant reassignment)
        Long targetTenantId = req.tenantId() != null ? req.tenantId() : (l.getTenantId() == null ? 1L : l.getTenantId());
        SysTenant tenant = tenantService.findByIdCached(targetTenantId);
        if (tenant == null) {
            throw new BizException(404, "目标企业租户不存在");
        }
        String transport = validateTransport(req.mediaTransport());
        String dialMode = validateDialMode(req.dialMode());
        if ("chitu_ws".equals(dialMode)) {
            transport = "ws";
        } else if ("sip_rtp".equals(dialMode) && "ws".equals(transport)) {
            transport = "rtp";
        }

        Long nextOwnerId = req.ownerUserId();
        if (nextOwnerId != null) {
            SysUser ownerCheck = userMapper.selectById(nextOwnerId);
            if (ownerCheck == null) {
                throw new BizException(422, "绑定的员工账号不存在: " + nextOwnerId);
            }
            if (!Objects.equals(ownerCheck.getTenantId(), targetTenantId)) {
                if (!Objects.equals(l.getTenantId(), targetTenantId)) {
                    // Auto-unbind when moving line to another tenant
                    nextOwnerId = null;
                } else {
                    throw new BizException(422, "绑定员工不属于该线路所属企业");
                }
            }
        }

        String normalizedUser = req.username() == null ? "" : req.username().trim();
        String normalizedWsExt = transport.equals("rtp") ? "" : (req.wsExt() == null || req.wsExt().isBlank() ? normalizedUser : req.wsExt().trim());
        if ("chitu_ws".equals(dialMode) && normalizedWsExt.isEmpty()) {
            throw new BizException(422, "赤兔 WS 实线模式必须填写赤兔分机号 (wsExt)");
        }
        validateWsExtUnique(normalizedWsExt, id);

        l.setTenantId(targetTenantId);
        l.setName(req.name().trim());
        if (req.enabled() != null) l.setEnabled(req.enabled() ? 1 : 0);
        l.setMediaTransport(transport);
        l.setDialMode(dialMode);
        l.setSipServer(req.sipServer() == null ? "" : req.sipServer().trim());
        l.setSipPort(req.sipPort() == null ? 5060 : req.sipPort());
        l.setUsername(normalizedUser);
        if (req.password() != null && !SecretCryptoService.MASK.equals(req.password())) {
            l.setPasswordEnc(req.password().isEmpty() ? "" : crypto.encrypt(req.password()));
        }
        l.setOwnerUserId(nextOwnerId);
        l.setScriptId(req.scriptId());
        l.setVoiceCode(req.voiceCode() == null || req.voiceCode().isBlank() ? "xiaoyun" : req.voiceCode().trim());
        Integer requestedConcurrency = req.concurrencyLimit() != null ? req.concurrencyLimit() : l.getConcurrencyLimit();
        l.setConcurrencyLimit(effectiveConcurrency(dialMode, requestedConcurrency));
        l.setWsExt(normalizedWsExt);
        l.setExtraJson(buildExtraJson(l.getExtraJson(), req.ctiSeatNumber(), req.ctiDialPath()));
        l.setUpdatedAt(LocalDateTime.now());
        lineMapper.updateById(l);

        infraSyncService.syncAll();
        nativeCtiWsClient.refreshFromConfig();
        auditLogService.record(targetTenantId, actor.username(), "LINE_UPDATE", "line",
                String.valueOf(id), "更新线路 " + l.getName());
        SysUser owner = l.getOwnerUserId() != null ? userMapper.selectById(l.getOwnerUserId()) : null;
        return R.ok(toDisplay(l, owner, tenant, runtimeClient.getLinesStatusSafe()));
    }

    @DeleteMapping("/admin/lines/{id}")
    @RequireSuperAdmin
    public R<Void> delete(@PathVariable Long id, HttpServletRequest httpReq) {
        SipLine l = lineMapper.selectById(id);
        if (l == null) throw new BizException(404, "线路不存在");
        if (lineMapper.selectCount(null) <= 1) {
            throw new BizException(422, "系统至少须保留一条线路");
        }
        lineMapper.deleteById(id);
        infraSyncService.syncAll();
        nativeCtiWsClient.refreshFromConfig();
        auditLogService.record(l.getTenantId(), AuthContext.get(httpReq).username(), "LINE_DELETE", "line",
                String.valueOf(id), "删除线路 " + l.getName());
        return R.ok();
    }

    @PostMapping("/admin/lines/{id}/restart")
    @RequireAdmin
    public R<Map<String, Object>> restart(@PathVariable Long id, HttpServletRequest httpReq) {
        AuthUser actor = AuthContext.get(httpReq);
        SipLine l = lineMapper.selectById(id);
        if (l == null) throw new BizException(404, "线路不存在");
        if (!actor.isSuperAdmin() && !Objects.equals(l.getTenantId(), actor.tenantId())) {
            throw new BizException(403, "无权操作其他企业的线路");
        }
        Map<String, Object> sync = infraSyncService.syncAll();
        Map<String, Object> sipRestart = runtimeClient.restartLineSipSafe(id);
        auditLogService.record(l.getTenantId(), actor.username(), "LINE_RESTART", "line",
                String.valueOf(id), "重新注册并同步线路 " + l.getName());
        Map<String, Object> out = new LinkedHashMap<>(sync);
        out.put("sipRestart", sipRestart);
        return R.ok(out);
    }

    /**
     * 员工可开关自己名下分机，公司管理员可开关本公司分机，平台超管可开关任意分机
     */
    @PostMapping("/lines/{id}/power")
    public R<Map<String, Object>> setPower(@PathVariable Long id, @RequestBody PowerReq req, HttpServletRequest httpReq) {
        AuthUser u = AuthContext.get(httpReq);
        SipLine l = lineMapper.selectById(id);
        if (l == null) throw new BizException(404, "线路不存在");
        if (!u.isSuperAdmin()) {
            if (!Objects.equals(l.getTenantId(), u.tenantId())) {
                throw new BizException(403, "无权操作其他企业的线路");
            }
            if (!u.isTenantAdmin() && !Objects.equals(l.getOwnerUserId(), u.id())) {
                throw new BizException(403, "无权操作未绑定到当前账号的线路");
            }
        }
        l.setEnabled(req.enabled() ? 1 : 0);
        l.setUpdatedAt(LocalDateTime.now());
        lineMapper.updateById(l);
        Map<String, Object> sync = infraSyncService.syncAll();
        nativeCtiWsClient.refreshFromConfig();
        auditLogService.record(l.getTenantId(), u.username(), req.enabled() ? "LINE_ONLINE" : "LINE_OFFLINE",
                "line", String.valueOf(id), l.getName());
        return R.ok(Map.of("id", id, "enabled", req.enabled(), "runtimeSync", sync));
    }

    private Map<String, Object> toDisplay(SipLine l, SysUser owner, SysTenant tenant, Map<String, Object> runtimeStatus) {
        boolean hasPwd = l.getPasswordEnc() != null && !l.getPasswordEnc().isEmpty();
        Map<String, Object> extra = parseExtraJson(l.getExtraJson());
        String dialMode = (l.getDialMode() == null || l.getDialMode().isBlank()) ? "sim" : l.getDialMode();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", l.getId());
        m.put("tenantId", l.getTenantId());
        m.put("tenantName", tenant == null ? "" : tenant.getName());
        m.put("name", l.getName());
        m.put("enabled", l.getEnabled() != null && l.getEnabled() == 1);
        m.put("mediaTransport", l.getMediaTransport());
        m.put("dialMode", dialMode);
        m.put("sipServer", l.getSipServer());
        m.put("sipPort", l.getSipPort());
        m.put("username", l.getUsername());
        m.put("password", hasPwd ? SecretCryptoService.MASK : "");
        m.put("passwordConfigured", hasPwd);
        m.put("ownerUserId", l.getOwnerUserId());
        m.put("ownerName", owner == null ? "" : (owner.getDisplayName().isBlank() ? owner.getUsername() : owner.getDisplayName()));
        m.put("scriptId", l.getScriptId());
        m.put("voiceCode", l.getVoiceCode());
        m.put("concurrencyLimit", "sip_rtp".equals(dialMode) ? 1 : l.getConcurrencyLimit());
        m.put("wsExt", l.getWsExt());
        m.put("ctiSeatNumber", String.valueOf(extra.getOrDefault("ctiSeatNumber", "")));
        m.put("ctiDialPath", String.valueOf(extra.getOrDefault("ctiDialPath", "")));
        m.put("updatedAt", l.getUpdatedAt());

        Object rawRt = runtimeStatus == null ? null : runtimeStatus.get(String.valueOf(l.getId()));
        if (rawRt instanceof Map<?, ?> rt) {
            m.put("sipStatus", String.valueOf(rt.get("sipStatus") == null ? "offline" : rt.get("sipStatus")));
            m.put("registered", Boolean.TRUE.equals(rt.get("registered")));
            m.put("sipError", rt.get("sipError") == null ? "" : String.valueOf(rt.get("sipError")));
            m.put("localAddr", rt.get("localAddr") == null ? "" : String.valueOf(rt.get("localAddr")));
            m.put("publicAddr", rt.get("publicAddr") == null ? "" : String.valueOf(rt.get("publicAddr")));
            m.put("registeredAt", rt.get("registeredAt") == null ? "" : String.valueOf(rt.get("registeredAt")));
        } else {
            boolean enabled = l.getEnabled() != null && l.getEnabled() == 1;
            String fallback = !enabled ? "disabled" : ("ws".equalsIgnoreCase(l.getMediaTransport()) ? "ws_only" : "runtime_offline");
            m.put("sipStatus", fallback);
            m.put("registered", false);
            m.put("sipError", "runtime_offline".equals(fallback) ? "语音执行面暂未连接" : "");
            m.put("localAddr", "");
            m.put("publicAddr", "");
            m.put("registeredAt", "");
        }
        return m;
    }

    /** A SIP registration carries a single call, so sip_rtp lines are always capped at 1. */
    private static int effectiveConcurrency(String dialMode, Integer requested) {
        if ("sip_rtp".equals(dialMode)) return 1;
        return requested == null ? 2 : Math.max(1, requested);
    }

    private String validateTransport(String t) {
        String val = (t == null || t.isBlank()) ? "rtp" : t.trim().toLowerCase(Locale.ROOT);
        if (!VALID_TRANSPORTS.contains(val)) {
            throw new BizException(422, "媒体模式仅支持 rtp / hybrid / ws");
        }
        return val;
    }

    private String validateDialMode(String m) {
        String val = (m == null || m.isBlank()) ? "sim" : m.trim().toLowerCase(Locale.ROOT);
        if (!VALID_DIAL_MODES.contains(val)) {
            throw new BizException(422, "呼叫模式仅支持 sim / chitu_ws / sip_rtp");
        }
        return val;
    }

    private String buildExtraJson(String existingJson, String ctiSeatNumber, String ctiDialPath) {
        Map<String, Object> extra = new LinkedHashMap<>(parseExtraJson(existingJson));
        String seat = ctiSeatNumber == null ? "" : ctiSeatNumber.trim();
        String path = ctiDialPath == null ? "" : ctiDialPath.trim();
        if (!path.isEmpty() && !ChituCtiClient.isSafeRelativePath(path)) {
            throw new BizException(422, "自定义赤兔外呼路径仅支持以 / 开头的安全路径（禁止 ..、// 或查询参数）");
        }
        extra.put("ctiSeatNumber", seat);
        extra.put("ctiDialPath", path);
        try {
            return objectMapper.writeValueAsString(extra);
        } catch (Exception e) {
            return "{}";
        }
    }

    private Map<String, Object> parseExtraJson(String json) {
        if (json == null || json.isBlank()) return Collections.emptyMap();
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return Collections.emptyMap();
        }
    }

    private void validateOwner(Long ownerUserId, Long expectedTenantId) {
        if (ownerUserId == null) return;
        SysUser owner = userMapper.selectById(ownerUserId);
        if (owner == null) {
            throw new BizException(422, "绑定的员工账号不存在: " + ownerUserId);
        }
        if (!Objects.equals(owner.getTenantId(), expectedTenantId)) {
            throw new BizException(422, "绑定的员工不属于当前线路所属企业");
        }
    }

    private void validateWsExtUnique(String wsExt, Long excludeLineId) {
        if (wsExt == null || wsExt.isBlank()) return;
        LambdaQueryWrapper<SipLine> qw = new LambdaQueryWrapper<SipLine>()
                .eq(SipLine::getWsExt, wsExt);
        if (excludeLineId != null) {
            qw.ne(SipLine::getId, excludeLineId);
        }
        if (lineMapper.selectCount(qw) > 0) {
            throw new BizException(409, "赤兔分机号「" + wsExt + "」已被其他线路占用");
        }
    }
}

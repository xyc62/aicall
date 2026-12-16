package com.aicall.module.admin.controller;

import com.aicall.bridge.ChituCtiClient;
import com.aicall.bridge.ChituNativeCtiWsClient;
import com.aicall.bridge.InfraSyncService;
import com.aicall.bridge.VoiceRuntimeClient;
import com.aicall.common.BizException;
import com.aicall.common.R;
import com.aicall.common.SecretCryptoService;
import com.aicall.module.admin.entity.SipLine;
import com.aicall.module.admin.entity.SysUser;
import com.aicall.module.admin.mapper.SipLineMapper;
import com.aicall.module.admin.mapper.SysUserMapper;
import com.aicall.module.admin.service.AuditLogService;
import com.aicall.security.AuthContext;
import com.aicall.security.AuthUser;
import com.aicall.security.RequireAdmin;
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
    private final SecretCryptoService crypto;
    private final InfraSyncService infraSyncService;
    private final VoiceRuntimeClient runtimeClient;
    private final ChituNativeCtiWsClient nativeCtiWsClient;
    private final AuditLogService auditLogService;
    private final ObjectMapper objectMapper;

    public AdminLineController(
            SipLineMapper lineMapper,
            SysUserMapper userMapper,
            SecretCryptoService crypto,
            InfraSyncService infraSyncService,
            VoiceRuntimeClient runtimeClient,
            ChituNativeCtiWsClient nativeCtiWsClient,
            AuditLogService auditLogService,
            ObjectMapper objectMapper
    ) {
        this.lineMapper = lineMapper;
        this.userMapper = userMapper;
        this.crypto = crypto;
        this.infraSyncService = infraSyncService;
        this.runtimeClient = runtimeClient;
        this.nativeCtiWsClient = nativeCtiWsClient;
        this.auditLogService = auditLogService;
        this.objectMapper = objectMapper;
    }

    public record LineReq(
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
    public R<List<Map<String, Object>>> list() {
        List<SipLine> lines = lineMapper.selectList(new LambdaQueryWrapper<SipLine>().orderByAsc(SipLine::getId));
        Map<Long, SysUser> userMap = new HashMap<>();
        for (SysUser u : userMapper.selectList(null)) userMap.put(u.getId(), u);
        Map<String, Object> runtimeStatus = runtimeClient.getLinesStatusSafe();
        return R.ok(lines.stream().map(l -> toDisplay(l, userMap.get(l.getOwnerUserId()), runtimeStatus)).toList());
    }

    @PostMapping("/admin/lines")
    @RequireAdmin
    public R<Map<String, Object>> create(@Valid @RequestBody LineReq req, HttpServletRequest httpReq) {
        String transport = validateTransport(req.mediaTransport());
        String dialMode = validateDialMode(req.dialMode());
        if ("chitu_ws".equals(dialMode)) {
            transport = "ws";
        } else if ("sip_rtp".equals(dialMode) && "ws".equals(transport)) {
            transport = "rtp";
        }
        validateOwner(req.ownerUserId());

        String normalizedUser = req.username() == null ? "" : req.username().trim();
        String normalizedWsExt = transport.equals("rtp") ? "" : (req.wsExt() == null || req.wsExt().isBlank() ? normalizedUser : req.wsExt().trim());
        if ("chitu_ws".equals(dialMode) && normalizedWsExt.isEmpty()) {
            throw new BizException(422, "赤兔 WS 实线模式必须填写赤兔分机号 (wsExt)");
        }

        SipLine l = new SipLine();
        l.setTenantId(1L);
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
        l.setConcurrencyLimit(req.concurrencyLimit() == null ? 2 : Math.max(1, req.concurrencyLimit()));
        l.setWsExt(normalizedWsExt);
        l.setExtraJson(buildExtraJson(null, req.ctiSeatNumber(), req.ctiDialPath()));
        l.setCreatedAt(LocalDateTime.now());
        l.setUpdatedAt(LocalDateTime.now());
        lineMapper.insert(l);

        infraSyncService.syncAll();
        nativeCtiWsClient.refreshFromConfig();
        auditLogService.record(AuthContext.get(httpReq).username(), "LINE_CREATE", "line",
                String.valueOf(l.getId()), "新增线路 " + l.getName());
        SysUser owner = l.getOwnerUserId() != null ? userMapper.selectById(l.getOwnerUserId()) : null;
        return R.ok(toDisplay(l, owner, runtimeClient.getLinesStatusSafe()));
    }

    @PutMapping("/admin/lines/{id}")
    @RequireAdmin
    public R<Map<String, Object>> update(@PathVariable Long id, @Valid @RequestBody LineReq req, HttpServletRequest httpReq) {
        SipLine l = lineMapper.selectById(id);
        if (l == null) throw new BizException(404, "线路不存在");
        String transport = validateTransport(req.mediaTransport());
        String dialMode = validateDialMode(req.dialMode());
        if ("chitu_ws".equals(dialMode)) {
            transport = "ws";
        } else if ("sip_rtp".equals(dialMode) && "ws".equals(transport)) {
            transport = "rtp";
        }
        validateOwner(req.ownerUserId());

        String normalizedUser = req.username() == null ? "" : req.username().trim();
        String normalizedWsExt = transport.equals("rtp") ? "" : (req.wsExt() == null || req.wsExt().isBlank() ? normalizedUser : req.wsExt().trim());
        if ("chitu_ws".equals(dialMode) && normalizedWsExt.isEmpty()) {
            throw new BizException(422, "赤兔 WS 实线模式必须填写赤兔分机号 (wsExt)");
        }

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
        l.setOwnerUserId(req.ownerUserId());
        l.setScriptId(req.scriptId());
        l.setVoiceCode(req.voiceCode() == null || req.voiceCode().isBlank() ? "xiaoyun" : req.voiceCode().trim());
        if (req.concurrencyLimit() != null) l.setConcurrencyLimit(Math.max(1, req.concurrencyLimit()));
        l.setWsExt(normalizedWsExt);
        l.setExtraJson(buildExtraJson(l.getExtraJson(), req.ctiSeatNumber(), req.ctiDialPath()));
        l.setUpdatedAt(LocalDateTime.now());
        lineMapper.updateById(l);

        infraSyncService.syncAll();
        nativeCtiWsClient.refreshFromConfig();
        auditLogService.record(AuthContext.get(httpReq).username(), "LINE_UPDATE", "line",
                String.valueOf(id), "更新线路 " + l.getName());
        SysUser owner = l.getOwnerUserId() != null ? userMapper.selectById(l.getOwnerUserId()) : null;
        return R.ok(toDisplay(l, owner, runtimeClient.getLinesStatusSafe()));
    }

    @DeleteMapping("/admin/lines/{id}")
    @RequireAdmin
    public R<Void> delete(@PathVariable Long id, HttpServletRequest httpReq) {
        SipLine l = lineMapper.selectById(id);
        if (l == null) throw new BizException(404, "线路不存在");
        if (lineMapper.selectCount(null) <= 1) {
            throw new BizException(422, "系统至少须保留一条线路");
        }
        lineMapper.deleteById(id);
        infraSyncService.syncAll();
        nativeCtiWsClient.refreshFromConfig();
        auditLogService.record(AuthContext.get(httpReq).username(), "LINE_DELETE", "line",
                String.valueOf(id), "删除线路 " + l.getName());
        return R.ok();
    }

    @PostMapping("/admin/lines/{id}/restart")
    @RequireAdmin
    public R<Map<String, Object>> restart(@PathVariable Long id, HttpServletRequest httpReq) {
        SipLine l = lineMapper.selectById(id);
        if (l == null) throw new BizException(404, "线路不存在");
        Map<String, Object> sync = infraSyncService.syncAll();
        Map<String, Object> sipRestart = runtimeClient.restartLineSipSafe(id);
        auditLogService.record(AuthContext.get(httpReq).username(), "LINE_RESTART", "line",
                String.valueOf(id), "重新注册并同步线路 " + l.getName());
        Map<String, Object> out = new LinkedHashMap<>(sync);
        out.put("sipRestart", sipRestart);
        return R.ok(out);
    }

    /**
     * 员工可开关自己名下分机，管理员可开关任意分机
     */
    @PostMapping("/lines/{id}/power")
    public R<Map<String, Object>> setPower(@PathVariable Long id, @RequestBody PowerReq req, HttpServletRequest httpReq) {
        AuthUser u = AuthContext.get(httpReq);
        SipLine l = lineMapper.selectById(id);
        if (l == null) throw new BizException(404, "线路不存在");
        if (!u.isAdmin() && !Objects.equals(l.getOwnerUserId(), u.id())) {
            throw new BizException(403, "无权操作未绑定到当前账号的线路");
        }
        l.setEnabled(req.enabled() ? 1 : 0);
        l.setUpdatedAt(LocalDateTime.now());
        lineMapper.updateById(l);
        Map<String, Object> sync = infraSyncService.syncAll();
        nativeCtiWsClient.refreshFromConfig();
        auditLogService.record(u.username(), req.enabled() ? "LINE_ONLINE" : "LINE_OFFLINE",
                "line", String.valueOf(id), l.getName());
        return R.ok(Map.of("id", id, "enabled", req.enabled(), "runtimeSync", sync));
    }

    private Map<String, Object> toDisplay(SipLine l, SysUser owner, Map<String, Object> runtimeStatus) {
        boolean hasPwd = l.getPasswordEnc() != null && !l.getPasswordEnc().isEmpty();
        Map<String, Object> extra = parseExtraJson(l.getExtraJson());
        String dialMode = (l.getDialMode() == null || l.getDialMode().isBlank()) ? "sim" : l.getDialMode();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", l.getId());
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
        m.put("concurrencyLimit", l.getConcurrencyLimit());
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
            m.put("registeredAt", rt.get("registeredAt") == null ? "" : String.valueOf(rt.get("registeredAt")));
        } else {
            boolean enabled = l.getEnabled() != null && l.getEnabled() == 1;
            String fallback = !enabled ? "disabled" : ("ws".equalsIgnoreCase(l.getMediaTransport()) ? "ws_only" : "runtime_offline");
            m.put("sipStatus", fallback);
            m.put("registered", false);
            m.put("sipError", "runtime_offline".equals(fallback) ? "语音执行面暂未连接" : "");
            m.put("localAddr", "");
            m.put("registeredAt", "");
        }
        return m;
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

    private void validateOwner(Long ownerUserId) {
        if (ownerUserId != null && userMapper.selectById(ownerUserId) == null) {
            throw new BizException(422, "绑定的员工账号不存在: " + ownerUserId);
        }
    }
}

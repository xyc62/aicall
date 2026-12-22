package com.aicall.module.admin.controller;

import com.aicall.bridge.VoiceRuntimeClient;
import com.aicall.common.R;
import com.aicall.module.admin.entity.SipLine;
import com.aicall.module.admin.entity.SysAuditLog;
import com.aicall.module.admin.entity.SysUser;
import com.aicall.module.admin.entity.VoiceProfile;
import com.aicall.module.admin.mapper.SipLineMapper;
import com.aicall.module.admin.mapper.SysUserMapper;
import com.aicall.module.admin.mapper.VoiceProfileMapper;
import com.aicall.module.admin.service.AuditLogService;
import com.aicall.security.AuthContext;
import com.aicall.security.AuthUser;
import com.aicall.security.RequireAdmin;
import com.aicall.security.RequireSuperAdmin;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/admin")
@RequireAdmin
public class AdminMonitorController {
    private final SysUserMapper userMapper;
    private final SipLineMapper lineMapper;
    private final VoiceProfileMapper voiceMapper;
    private final VoiceRuntimeClient runtimeClient;
    private final AuditLogService auditLogService;

    public AdminMonitorController(
            SysUserMapper userMapper,
            SipLineMapper lineMapper,
            VoiceProfileMapper voiceMapper,
            VoiceRuntimeClient runtimeClient,
            AuditLogService auditLogService
    ) {
        this.userMapper = userMapper;
        this.lineMapper = lineMapper;
        this.voiceMapper = voiceMapper;
        this.runtimeClient = runtimeClient;
        this.auditLogService = auditLogService;
    }

    @GetMapping("/monitor/overview")
    @RequireSuperAdmin
    public R<Map<String, Object>> overview() {
        long totalUsers = userMapper.selectCount(null);
        long activeUsers = userMapper.selectCount(new LambdaQueryWrapper<SysUser>().eq(SysUser::getEnabled, 1));
        long totalLines = lineMapper.selectCount(null);
        long enabledLines = lineMapper.selectCount(new LambdaQueryWrapper<SipLine>().eq(SipLine::getEnabled, 1));
        long pendingVoices = voiceMapper.selectCount(new LambdaQueryWrapper<VoiceProfile>().eq(VoiceProfile::getStatus, "pending"));
        Map<String, Object> runtimeMetrics = runtimeClient.getMetricsSafe();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("controlPlane", Map.of("status", "UP", "javaVersion", System.getProperty("java.version")));
        out.put("voiceRuntime", runtimeMetrics);
        out.put("counts", Map.of(
                "totalUsers", totalUsers,
                "activeUsers", activeUsers,
                "totalLines", totalLines,
                "enabledLines", enabledLines,
                "pendingVoices", pendingVoices
        ));
        out.put("recentAudits", auditLogService.recent(20));
        return R.ok(out);
    }

    @GetMapping("/audit-logs")
    public R<List<SysAuditLog>> auditLogs(@RequestParam(defaultValue = "50") int limit, HttpServletRequest req) {
        AuthUser actor = AuthContext.get(req);
        if (actor.isSuperAdmin()) {
            return R.ok(auditLogService.recent(limit));
        }
        return R.ok(auditLogService.recentByTenant(actor.tenantId(), limit));
    }
}

package com.aicall.module.admin.service;

import com.aicall.module.admin.entity.SysAuditLog;
import com.aicall.module.admin.mapper.SysAuditLogMapper;
import com.aicall.security.AuthContext;
import com.aicall.security.AuthUser;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.time.LocalDateTime;
import java.util.List;

@Service
public class AuditLogService {
    private final SysAuditLogMapper mapper;

    public AuditLogService(SysAuditLogMapper mapper) {
        this.mapper = mapper;
    }

    public void record(String operator, String action, String targetType, String targetId, String detail) {
        Long resolvedTenantId = 1L;
        RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
        if (attrs instanceof ServletRequestAttributes sra) {
            AuthUser current = AuthContext.get(sra.getRequest());
            if (current != null && current.tenantId() != null) {
                resolvedTenantId = current.tenantId();
            }
        }
        record(resolvedTenantId, operator, action, targetType, targetId, detail);
    }

    public void record(Long tenantId, String operator, String action, String targetType, String targetId, String detail) {
        SysAuditLog log = new SysAuditLog();
        log.setTenantId(tenantId == null ? 1L : tenantId);
        log.setOperator(operator == null ? "system" : operator);
        log.setAction(action);
        log.setTargetType(targetType == null ? "" : targetType);
        log.setTargetId(targetId == null ? "" : targetId);
        log.setDetail(detail == null ? "" : detail.substring(0, Math.min(detail.length(), 500)));
        log.setCreatedAt(LocalDateTime.now());
        mapper.insert(log);
    }

    public List<SysAuditLog> recent(int limit) {
        int safe = Math.max(1, Math.min(limit, 200));
        return mapper.selectList(new LambdaQueryWrapper<SysAuditLog>()
                .orderByDesc(SysAuditLog::getId)
                .last("LIMIT " + safe));
    }

    public List<SysAuditLog> recentByTenant(Long tenantId, int limit) {
        int safe = Math.max(1, Math.min(limit, 200));
        return mapper.selectList(new LambdaQueryWrapper<SysAuditLog>()
                .eq(SysAuditLog::getTenantId, tenantId == null ? 1L : tenantId)
                .orderByDesc(SysAuditLog::getId)
                .last("LIMIT " + safe));
    }
}

package com.aicall.module.admin.service;

import com.aicall.module.admin.entity.SysAuditLog;
import com.aicall.module.admin.mapper.SysAuditLogMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;

@Service
public class AuditLogService {
    private final SysAuditLogMapper mapper;

    public AuditLogService(SysAuditLogMapper mapper) {
        this.mapper = mapper;
    }

    public void record(String operator, String action, String targetType, String targetId, String detail) {
        SysAuditLog log = new SysAuditLog();
        log.setTenantId(1L);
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
}

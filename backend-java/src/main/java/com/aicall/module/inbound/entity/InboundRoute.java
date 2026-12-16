package com.aicall.module.inbound.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.LocalDateTime;

@TableName("inbound_route")
public class InboundRoute {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long tenantId;
    private Long lineId;
    private String calleePattern;
    private Long scriptId;
    private String transferTarget;
    private Integer enabled;
    private LocalDateTime createdAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getTenantId() { return tenantId; }
    public void setTenantId(Long tenantId) { this.tenantId = tenantId; }
    public Long getLineId() { return lineId; }
    public void setLineId(Long lineId) { this.lineId = lineId; }
    public String getCalleePattern() { return calleePattern; }
    public void setCalleePattern(String calleePattern) { this.calleePattern = calleePattern; }
    public Long getScriptId() { return scriptId; }
    public void setScriptId(Long scriptId) { this.scriptId = scriptId; }
    public String getTransferTarget() { return transferTarget; }
    public void setTransferTarget(String transferTarget) { this.transferTarget = transferTarget; }
    public Integer getEnabled() { return enabled; }
    public void setEnabled(Integer enabled) { this.enabled = enabled; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
}

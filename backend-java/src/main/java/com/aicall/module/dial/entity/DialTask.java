package com.aicall.module.dial.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.LocalDateTime;

@TableName("dial_task")
public class DialTask {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long tenantId;
    private Long ownerUserId;
    private String name;
    private Long scriptId;
    private Long lineId;
    private String status;
    private String pauseReason;
    private Integer concurrency;
    private String scheduleJson;
    private String retryJson;
    private Integer totalCount;
    private Integer doneCount;
    private Integer connectedCount;
    private Integer intentAbCount;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getTenantId() { return tenantId; }
    public void setTenantId(Long tenantId) { this.tenantId = tenantId; }
    public Long getOwnerUserId() { return ownerUserId; }
    public void setOwnerUserId(Long ownerUserId) { this.ownerUserId = ownerUserId; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public Long getScriptId() { return scriptId; }
    public void setScriptId(Long scriptId) { this.scriptId = scriptId; }
    public Long getLineId() { return lineId; }
    public void setLineId(Long lineId) { this.lineId = lineId; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getPauseReason() { return pauseReason; }
    public void setPauseReason(String pauseReason) { this.pauseReason = pauseReason; }
    public Integer getConcurrency() { return concurrency; }
    public void setConcurrency(Integer concurrency) { this.concurrency = concurrency; }
    public String getScheduleJson() { return scheduleJson; }
    public void setScheduleJson(String scheduleJson) { this.scheduleJson = scheduleJson; }
    public String getRetryJson() { return retryJson; }
    public void setRetryJson(String retryJson) { this.retryJson = retryJson; }
    public Integer getTotalCount() { return totalCount; }
    public void setTotalCount(Integer totalCount) { this.totalCount = totalCount; }
    public Integer getDoneCount() { return doneCount; }
    public void setDoneCount(Integer doneCount) { this.doneCount = doneCount; }
    public Integer getConnectedCount() { return connectedCount; }
    public void setConnectedCount(Integer connectedCount) { this.connectedCount = connectedCount; }
    public Integer getIntentAbCount() { return intentAbCount; }
    public void setIntentAbCount(Integer intentAbCount) { this.intentAbCount = intentAbCount; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}

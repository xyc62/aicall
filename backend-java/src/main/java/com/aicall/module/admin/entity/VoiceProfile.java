package com.aicall.module.admin.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.LocalDateTime;

@TableName("voice_profile")
public class VoiceProfile {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long tenantId;
    private String username;
    private String displayName;
    private Integer versionNo;
    private String status;
    private String source;
    private String providerEngine;
    private String providerVoiceId;
    private String providerStatus;
    private Double speechSeconds;
    private String refAudioPath;
    private Integer pregenTotal;
    private Integer pregenDone;
    private Integer pregenRunning;
    private String note;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getTenantId() { return tenantId; }
    public void setTenantId(Long tenantId) { this.tenantId = tenantId; }
    public String getUsername() { return username; }
    public void setUsername(String username) { this.username = username; }
    public String getDisplayName() { return displayName; }
    public void setDisplayName(String displayName) { this.displayName = displayName; }
    public Integer getVersionNo() { return versionNo; }
    public void setVersionNo(Integer versionNo) { this.versionNo = versionNo; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getSource() { return source; }
    public void setSource(String source) { this.source = source; }
    public String getProviderEngine() { return providerEngine; }
    public void setProviderEngine(String providerEngine) { this.providerEngine = providerEngine; }
    public String getProviderVoiceId() { return providerVoiceId; }
    public void setProviderVoiceId(String providerVoiceId) { this.providerVoiceId = providerVoiceId; }
    public String getProviderStatus() { return providerStatus; }
    public void setProviderStatus(String providerStatus) { this.providerStatus = providerStatus; }
    public Double getSpeechSeconds() { return speechSeconds; }
    public void setSpeechSeconds(Double speechSeconds) { this.speechSeconds = speechSeconds; }
    public String getRefAudioPath() { return refAudioPath; }
    public void setRefAudioPath(String refAudioPath) { this.refAudioPath = refAudioPath; }
    public Integer getPregenTotal() { return pregenTotal; }
    public void setPregenTotal(Integer pregenTotal) { this.pregenTotal = pregenTotal; }
    public Integer getPregenDone() { return pregenDone; }
    public void setPregenDone(Integer pregenDone) { this.pregenDone = pregenDone; }
    public Integer getPregenRunning() { return pregenRunning; }
    public void setPregenRunning(Integer pregenRunning) { this.pregenRunning = pregenRunning; }
    public String getNote() { return note; }
    public void setNote(String note) { this.note = note; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}

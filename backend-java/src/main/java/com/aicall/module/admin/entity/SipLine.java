package com.aicall.module.admin.entity;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.LocalDateTime;

@TableName("sip_line")
public class SipLine {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long tenantId;
    private String name;
    private Integer enabled;
    private String mediaTransport;
    private String dialMode;
    private String sipServer;
    private Integer sipPort;
    private String username;
    private String passwordEnc;
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private Long ownerUserId;
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private Long scriptId;
    private String voiceCode;
    private Integer concurrencyLimit;
    private String wsExt;
    private String extraJson;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getTenantId() { return tenantId; }
    public void setTenantId(Long tenantId) { this.tenantId = tenantId; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public Integer getEnabled() { return enabled; }
    public void setEnabled(Integer enabled) { this.enabled = enabled; }
    public String getMediaTransport() { return mediaTransport; }
    public void setMediaTransport(String mediaTransport) { this.mediaTransport = mediaTransport; }
    public String getDialMode() { return dialMode; }
    public void setDialMode(String dialMode) { this.dialMode = dialMode; }
    public String getSipServer() { return sipServer; }
    public void setSipServer(String sipServer) { this.sipServer = sipServer; }
    public Integer getSipPort() { return sipPort; }
    public void setSipPort(Integer sipPort) { this.sipPort = sipPort; }
    public String getUsername() { return username; }
    public void setUsername(String username) { this.username = username; }
    public String getPasswordEnc() { return passwordEnc; }
    public void setPasswordEnc(String passwordEnc) { this.passwordEnc = passwordEnc; }
    public Long getOwnerUserId() { return ownerUserId; }
    public void setOwnerUserId(Long ownerUserId) { this.ownerUserId = ownerUserId; }
    public Long getScriptId() { return scriptId; }
    public void setScriptId(Long scriptId) { this.scriptId = scriptId; }
    public String getVoiceCode() { return voiceCode; }
    public void setVoiceCode(String voiceCode) { this.voiceCode = voiceCode; }
    public Integer getConcurrencyLimit() { return concurrencyLimit; }
    public void setConcurrencyLimit(Integer concurrencyLimit) { this.concurrencyLimit = concurrencyLimit; }
    public String getWsExt() { return wsExt; }
    public void setWsExt(String wsExt) { this.wsExt = wsExt; }
    public String getExtraJson() { return extraJson; }
    public void setExtraJson(String extraJson) { this.extraJson = extraJson; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}

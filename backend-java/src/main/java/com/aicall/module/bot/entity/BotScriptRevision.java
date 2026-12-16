package com.aicall.module.bot.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.LocalDateTime;

@TableName("bot_script_revision")
public class BotScriptRevision {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long scriptId;
    private Integer versionNo;
    private String flowsJson;
    private String settingsJson;
    private String afterCallJson;
    private String compiledHash;
    private String createdBy;
    private LocalDateTime createdAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getScriptId() { return scriptId; }
    public void setScriptId(Long scriptId) { this.scriptId = scriptId; }
    public Integer getVersionNo() { return versionNo; }
    public void setVersionNo(Integer versionNo) { this.versionNo = versionNo; }
    public String getFlowsJson() { return flowsJson; }
    public void setFlowsJson(String flowsJson) { this.flowsJson = flowsJson; }
    public String getSettingsJson() { return settingsJson; }
    public void setSettingsJson(String settingsJson) { this.settingsJson = settingsJson; }
    public String getAfterCallJson() { return afterCallJson; }
    public void setAfterCallJson(String afterCallJson) { this.afterCallJson = afterCallJson; }
    public String getCompiledHash() { return compiledHash; }
    public void setCompiledHash(String compiledHash) { this.compiledHash = compiledHash; }
    public String getCreatedBy() { return createdBy; }
    public void setCreatedBy(String createdBy) { this.createdBy = createdBy; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
}

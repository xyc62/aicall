package com.aicall.module.admin.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.LocalDateTime;

@TableName("shield_rule")
public class ShieldRule {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long tenantId;
    private String ruleType;
    private String code;
    private String name;
    private String summary;
    private Integer enabled;
    private Integer joinGlobalPool;
    private Integer matchValidDays;
    private String wordsJson;
    private LocalDateTime updatedAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getTenantId() { return tenantId; }
    public void setTenantId(Long tenantId) { this.tenantId = tenantId; }
    public String getRuleType() { return ruleType; }
    public void setRuleType(String ruleType) { this.ruleType = ruleType; }
    public String getCode() { return code; }
    public void setCode(String code) { this.code = code; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getSummary() { return summary; }
    public void setSummary(String summary) { this.summary = summary; }
    public Integer getEnabled() { return enabled; }
    public void setEnabled(Integer enabled) { this.enabled = enabled; }
    public Integer getJoinGlobalPool() { return joinGlobalPool; }
    public void setJoinGlobalPool(Integer joinGlobalPool) { this.joinGlobalPool = joinGlobalPool; }
    public Integer getMatchValidDays() { return matchValidDays; }
    public void setMatchValidDays(Integer matchValidDays) { this.matchValidDays = matchValidDays; }
    public String getWordsJson() { return wordsJson; }
    public void setWordsJson(String wordsJson) { this.wordsJson = wordsJson; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}

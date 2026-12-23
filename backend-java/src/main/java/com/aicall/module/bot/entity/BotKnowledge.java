package com.aicall.module.bot.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.LocalDateTime;

@TableName("bot_knowledge")
public class BotKnowledge {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long tenantId;
    private Long scriptId;
    private String groupName;
    private String title;
    private String kbType;
    private String tag;
    @TableField("`high_priority`")
    private Integer highPriority;
    private String keysText;
    private String askText;
    private String answerType;
    private Long multiFlowId;
    private String jumpType;
    private String jumpTarget;
    private Integer followMain;
    private Integer setGrade;
    private String grade;
    private Integer joinBlack;
    private String voicesJson;
    private String extraJson;
    private LocalDateTime updatedAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getTenantId() { return tenantId; }
    public void setTenantId(Long tenantId) { this.tenantId = tenantId; }
    public Long getScriptId() { return scriptId; }
    public void setScriptId(Long scriptId) { this.scriptId = scriptId; }
    public String getGroupName() { return groupName; }
    public void setGroupName(String groupName) { this.groupName = groupName; }
    public String getTitle() { return title; }
    public void setTitle(String title) { this.title = title; }
    public String getKbType() { return kbType; }
    public void setKbType(String kbType) { this.kbType = kbType; }
    public String getTag() { return tag; }
    public void setTag(String tag) { this.tag = tag; }
    public Integer getHighPriority() { return highPriority; }
    public void setHighPriority(Integer highPriority) { this.highPriority = highPriority; }
    public String getKeysText() { return keysText; }
    public void setKeysText(String keysText) { this.keysText = keysText; }
    public String getAskText() { return askText; }
    public void setAskText(String askText) { this.askText = askText; }
    public String getAnswerType() { return answerType; }
    public void setAnswerType(String answerType) { this.answerType = answerType; }
    public Long getMultiFlowId() { return multiFlowId; }
    public void setMultiFlowId(Long multiFlowId) { this.multiFlowId = multiFlowId; }
    public String getJumpType() { return jumpType; }
    public void setJumpType(String jumpType) { this.jumpType = jumpType; }
    public String getJumpTarget() { return jumpTarget; }
    public void setJumpTarget(String jumpTarget) { this.jumpTarget = jumpTarget; }
    public Integer getFollowMain() { return followMain; }
    public void setFollowMain(Integer followMain) { this.followMain = followMain; }
    public Integer getSetGrade() { return setGrade; }
    public void setSetGrade(Integer setGrade) { this.setGrade = setGrade; }
    public String getGrade() { return grade; }
    public void setGrade(String grade) { this.grade = grade; }
    public Integer getJoinBlack() { return joinBlack; }
    public void setJoinBlack(Integer joinBlack) { this.joinBlack = joinBlack; }
    public String getVoicesJson() { return voicesJson; }
    public void setVoicesJson(String voicesJson) { this.voicesJson = voicesJson; }
    public String getExtraJson() { return extraJson; }
    public void setExtraJson(String extraJson) { this.extraJson = extraJson; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}

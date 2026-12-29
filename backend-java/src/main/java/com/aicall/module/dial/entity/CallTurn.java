package com.aicall.module.dial.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.LocalDateTime;

@TableName("call_turn")
public class CallTurn {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String callUuid;
    private Integer turnSeq;
    private Integer epochNo;
    private String role;
    private String textContent;
    private Long nodeId;
    private String nodeName;
    private String decisionTraceJson;
    /** Offset of this turn's audio in the call recording, in milliseconds from the start of the file. */
    private Integer audioStartMs;
    private Integer audioEndMs;
    private LocalDateTime createdAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getCallUuid() { return callUuid; }
    public void setCallUuid(String callUuid) { this.callUuid = callUuid; }
    public Integer getTurnSeq() { return turnSeq; }
    public void setTurnSeq(Integer turnSeq) { this.turnSeq = turnSeq; }
    public Integer getEpochNo() { return epochNo; }
    public void setEpochNo(Integer epochNo) { this.epochNo = epochNo; }
    public String getRole() { return role; }
    public void setRole(String role) { this.role = role; }
    public String getTextContent() { return textContent; }
    public void setTextContent(String textContent) { this.textContent = textContent; }
    public Long getNodeId() { return nodeId; }
    public void setNodeId(Long nodeId) { this.nodeId = nodeId; }
    public String getNodeName() { return nodeName; }
    public void setNodeName(String nodeName) { this.nodeName = nodeName; }
    public String getDecisionTraceJson() { return decisionTraceJson; }
    public void setDecisionTraceJson(String decisionTraceJson) { this.decisionTraceJson = decisionTraceJson; }
    public Integer getAudioStartMs() { return audioStartMs; }
    public void setAudioStartMs(Integer audioStartMs) { this.audioStartMs = audioStartMs; }
    public Integer getAudioEndMs() { return audioEndMs; }
    public void setAudioEndMs(Integer audioEndMs) { this.audioEndMs = audioEndMs; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
}

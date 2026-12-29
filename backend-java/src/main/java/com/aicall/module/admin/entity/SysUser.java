package com.aicall.module.admin.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.LocalDateTime;

@TableName("sys_user")
public class SysUser {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long tenantId;
    private String username;
    private String displayName;
    private String role;
    private String passwordHash;
    private Integer enabled;
    private Integer tokenVersion;
    private String seatNumber;
    private String mobile;
    private Integer pushEnabled;
    private String pushLevels;
    private LocalDateTime lastLoginAt;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
    // 默认策略（null 不参与 UPDATE SET）：避免并发的 updateById（如登录更新 lastLoginAt）把 allowed_menus 覆盖回 NULL。
    // 需要真正置 NULL 时（重置/升级为超管）由 AdminUserController 用 LambdaUpdateWrapper 显式 set null。
    private String allowedMenus;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getTenantId() { return tenantId; }
    public void setTenantId(Long tenantId) { this.tenantId = tenantId; }
    public String getUsername() { return username; }
    public void setUsername(String username) { this.username = username; }
    public String getDisplayName() { return displayName; }
    public void setDisplayName(String displayName) { this.displayName = displayName; }
    public String getRole() { return role; }
    public void setRole(String role) { this.role = role; }
    public String getPasswordHash() { return passwordHash; }
    public void setPasswordHash(String passwordHash) { this.passwordHash = passwordHash; }
    public Integer getEnabled() { return enabled; }
    public void setEnabled(Integer enabled) { this.enabled = enabled; }
    public Integer getTokenVersion() { return tokenVersion; }
    public void setTokenVersion(Integer tokenVersion) { this.tokenVersion = tokenVersion; }
    public String getSeatNumber() { return seatNumber; }
    public void setSeatNumber(String seatNumber) { this.seatNumber = seatNumber; }
    public String getMobile() { return mobile; }
    public void setMobile(String mobile) { this.mobile = mobile; }
    public Integer getPushEnabled() { return pushEnabled; }
    public void setPushEnabled(Integer pushEnabled) { this.pushEnabled = pushEnabled; }
    public String getPushLevels() { return pushLevels; }
    public void setPushLevels(String pushLevels) { this.pushLevels = pushLevels; }
    public LocalDateTime getLastLoginAt() { return lastLoginAt; }
    public void setLastLoginAt(LocalDateTime lastLoginAt) { this.lastLoginAt = lastLoginAt; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
    /** 可访问操作目录（JSON 数组字符串）；null 表示未限制。列名 allowed_menus */
    public String getAllowedMenus() { return allowedMenus; }
    public void setAllowedMenus(String allowedMenus) { this.allowedMenus = allowedMenus; }
}

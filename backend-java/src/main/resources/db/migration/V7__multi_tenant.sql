-- =====================================================================
-- V7: Multi-Tenant Support (sys_tenant + 3-tier RBAC roles + indexes)
-- Dual-compatible with H2 (MODE=MySQL) & MySQL 5.7+/8.0
-- =====================================================================

CREATE TABLE sys_tenant (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    code VARCHAR(64) NOT NULL,
    name VARCHAR(128) NOT NULL,
    contact_name VARCHAR(64) NOT NULL DEFAULT '',
    contact_phone VARCHAR(32) NOT NULL DEFAULT '',
    status VARCHAR(16) NOT NULL DEFAULT 'active',
    max_users INT NOT NULL DEFAULT 20,
    max_concurrency INT NOT NULL DEFAULT 10,
    expire_at DATETIME NULL,
    remark VARCHAR(255) NOT NULL DEFAULT '',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uk_sys_tenant_code UNIQUE (code)
);

-- Default platform tenant (id = 1) for existing data
INSERT INTO sys_tenant (id, code, name, contact_name, contact_phone, status, max_users, max_concurrency, remark)
VALUES (1, 'default', '平台默认企业', '系统管理员', '', 'active', 200, 50, '平台默认主租户');

-- Upgrade existing bootstrap admin account to SUPER_ADMIN, other legacy ADMINs to TENANT_ADMIN
UPDATE sys_user SET role = 'SUPER_ADMIN' WHERE username = 'admin' AND role = 'ADMIN';
UPDATE sys_user SET role = 'TENANT_ADMIN' WHERE role = 'ADMIN';

-- Multi-tenant query indexes
CREATE INDEX idx_sys_user_tenant_role ON sys_user (tenant_id, role);
CREATE INDEX idx_sip_line_tenant ON sip_line (tenant_id);
CREATE INDEX idx_audit_tenant_created ON sys_audit_log (tenant_id, created_at);
CREATE INDEX idx_blacklist_tenant_phone ON call_blacklist (tenant_id, phone);

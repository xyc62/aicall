-- =====================================================================
-- V11: 账号级操作目录权限（平台超管为 TENANT_ADMIN / EMPLOYEE 勾选配置）
-- NULL 表示未做限制，按角色默认目录展示；非 NULL 为 JSON 数组，如 ["/mymain/main","/admin/lines"]
-- Dual-compatible with H2 (MODE=MySQL) & MySQL 8.0
-- =====================================================================

ALTER TABLE sys_user ADD COLUMN allowed_menus TEXT NULL;

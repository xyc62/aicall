-- 用户名改为企业内唯一（tenant_id + username），允许不同企业使用相同用户名
ALTER TABLE sys_user DROP INDEX uk_sys_user_username;
ALTER TABLE sys_user ADD CONSTRAINT uk_sys_user_tenant_username UNIQUE (tenant_id, username);

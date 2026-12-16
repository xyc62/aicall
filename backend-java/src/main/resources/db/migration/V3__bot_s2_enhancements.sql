-- =====================================================================
-- V3: S2 BOT 9-Tab Lossless Persistence & Training History
-- =====================================================================

ALTER TABLE bot_knowledge ADD COLUMN extra_json MEDIUMTEXT NULL;

CREATE TABLE bot_train_history (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    tenant_id BIGINT NOT NULL DEFAULT 1,
    script_id BIGINT NOT NULL,
    batch_code VARCHAR(64) NOT NULL,
    train_type VARCHAR(32) NOT NULL DEFAULT '防乱跳批量仿真',
    status VARCHAR(32) NOT NULL DEFAULT '已完成',
    rounds INT NOT NULL DEFAULT 0,
    concurrency INT NOT NULL DEFAULT 1,
    sessions INT NOT NULL DEFAULT 1,
    total_rounds INT NOT NULL DEFAULT 0,
    passed_cases INT NOT NULL DEFAULT 0,
    total_cases INT NOT NULL DEFAULT 0,
    report_json MEDIUMTEXT NULL,
    created_by VARCHAR(64) NOT NULL DEFAULT 'system',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_bot_train_tenant_script ON bot_train_history (tenant_id, script_id, id);

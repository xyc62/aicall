-- =====================================================================
-- V2: Per-User Integration & Push Configuration + Delivery Logs
-- =====================================================================

CREATE TABLE user_push_config (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    tenant_id BIGINT NOT NULL DEFAULT 1,
    user_id BIGINT NOT NULL,
    section VARCHAR(32) NOT NULL,
    payload_json MEDIUMTEXT NOT NULL,
    valid_phone_token VARCHAR(64) NULL DEFAULT NULL,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uk_user_push_config UNIQUE (user_id, section),
    CONSTRAINT uk_user_push_token UNIQUE (valid_phone_token)
);

CREATE TABLE push_delivery_log (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    tenant_id BIGINT NOT NULL DEFAULT 1,
    user_id BIGINT NOT NULL,
    channel VARCHAR(32) NOT NULL,
    event_action VARCHAR(64) NOT NULL DEFAULT '',
    target_url VARCHAR(512) NOT NULL DEFAULT '',
    http_status INT NOT NULL DEFAULT 0,
    success TINYINT NOT NULL DEFAULT 0,
    latency_ms INT NOT NULL DEFAULT 0,
    request_preview MEDIUMTEXT NULL,
    response_preview VARCHAR(1000) NOT NULL DEFAULT '',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_push_delivery_user_id ON push_delivery_log (user_id, id);

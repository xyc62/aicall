-- =====================================================================
-- AICall Control Plane Initial Schema (18 Core Tables)
-- Dual-compatible with H2 (MODE=MySQL) & MySQL 5.7+/8.0
-- Uses DATETIME (avoids MySQL 5.7 TIMESTAMP implicit ON UPDATE / Y2038)
-- Uses MEDIUMTEXT for large JSON payloads (avoids 64KB TEXT truncation)
-- =====================================================================

-- 1. 权限与基础设施（4 表）
CREATE TABLE sys_user (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    tenant_id BIGINT NOT NULL DEFAULT 1,
    username VARCHAR(64) NOT NULL,
    display_name VARCHAR(64) NOT NULL DEFAULT '',
    role VARCHAR(16) NOT NULL DEFAULT 'EMPLOYEE',
    password_hash VARCHAR(255) NOT NULL,
    enabled TINYINT NOT NULL DEFAULT 1,
    token_version INT NOT NULL DEFAULT 1,
    seat_number VARCHAR(64) NOT NULL DEFAULT '',
    mobile VARCHAR(20) NOT NULL DEFAULT '',
    push_enabled TINYINT NOT NULL DEFAULT 0,
    push_levels VARCHAR(64) NOT NULL DEFAULT '[]',
    last_login_at DATETIME NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uk_sys_user_username UNIQUE (username)
);

CREATE TABLE sys_config (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    tenant_id BIGINT NOT NULL DEFAULT 1,
    section VARCHAR(32) NOT NULL,
    payload_json MEDIUMTEXT NOT NULL,
    updated_by VARCHAR(64) NOT NULL DEFAULT 'system',
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uk_sys_config_section UNIQUE (tenant_id, section)
);

CREATE TABLE sip_line (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    tenant_id BIGINT NOT NULL DEFAULT 1,
    name VARCHAR(64) NOT NULL,
    enabled TINYINT NOT NULL DEFAULT 1,
    media_transport VARCHAR(16) NOT NULL DEFAULT 'rtp',
    sip_server VARCHAR(128) NOT NULL DEFAULT '',
    sip_port INT NOT NULL DEFAULT 5060,
    username VARCHAR(64) NOT NULL DEFAULT '',
    password_enc VARCHAR(512) NOT NULL DEFAULT '',
    owner_user_id BIGINT NULL,
    script_id BIGINT NULL,
    voice_code VARCHAR(64) NOT NULL DEFAULT 'xiaoyun',
    concurrency_limit INT NOT NULL DEFAULT 1,
    ws_ext VARCHAR(64) NOT NULL DEFAULT '',
    extra_json MEDIUMTEXT NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_sip_line_owner ON sip_line (owner_user_id);

CREATE TABLE voice_profile (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    tenant_id BIGINT NOT NULL DEFAULT 1,
    username VARCHAR(64) NOT NULL,
    display_name VARCHAR(64) NOT NULL DEFAULT '',
    version_no INT NOT NULL DEFAULT 1,
    status VARCHAR(16) NOT NULL DEFAULT 'pending',
    source VARCHAR(32) NOT NULL DEFAULT 'upload',
    provider_engine VARCHAR(32) NOT NULL DEFAULT 'qianwen',
    provider_voice_id VARCHAR(128) NOT NULL DEFAULT '',
    provider_status VARCHAR(32) NOT NULL DEFAULT 'pending',
    speech_seconds DOUBLE NOT NULL DEFAULT 0,
    ref_audio_path VARCHAR(255) NOT NULL DEFAULT '',
    pregen_total INT NOT NULL DEFAULT 0,
    pregen_done INT NOT NULL DEFAULT 0,
    pregen_running TINYINT NOT NULL DEFAULT 0,
    note VARCHAR(255) NOT NULL DEFAULT '',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_voice_profile_user ON voice_profile (username);

-- 2. 话术与知识库（5 表）
CREATE TABLE bot_group (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    tenant_id BIGINT NOT NULL DEFAULT 1,
    name VARCHAR(64) NOT NULL,
    sort_order INT NOT NULL DEFAULT 0,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE bot_script (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    tenant_id BIGINT NOT NULL DEFAULT 1,
    group_id BIGINT NOT NULL DEFAULT 1,
    owner_user_id BIGINT NULL,
    name VARCHAR(128) NOT NULL,
    category VARCHAR(16) NOT NULL DEFAULT 'pro',
    status VARCHAR(16) NOT NULL DEFAULT 'draft',
    enabled TINYINT NOT NULL DEFAULT 1,
    industry VARCHAR(64) NOT NULL DEFAULT '',
    sub_industry VARCHAR(64) NOT NULL DEFAULT '',
    description VARCHAR(512) NOT NULL DEFAULT '',
    published_rev_id BIGINT NULL,
    needs_reload TINYINT NOT NULL DEFAULT 0,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_bot_script_group ON bot_script (group_id);

CREATE TABLE bot_script_revision (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    script_id BIGINT NOT NULL,
    version_no INT NOT NULL DEFAULT 1,
    flows_json MEDIUMTEXT NOT NULL,
    settings_json MEDIUMTEXT NOT NULL,
    after_call_json MEDIUMTEXT NOT NULL,
    compiled_hash VARCHAR(64) NOT NULL DEFAULT '',
    created_by VARCHAR(64) NOT NULL DEFAULT 'system',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_script_rev_script ON bot_script_revision (script_id, version_no);

CREATE TABLE bot_knowledge (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    tenant_id BIGINT NOT NULL DEFAULT 1,
    script_id BIGINT NOT NULL,
    group_name VARCHAR(64) NOT NULL DEFAULT '默认分组',
    title VARCHAR(128) NOT NULL,
    kb_type VARCHAR(16) NOT NULL DEFAULT '业务问题',
    tag VARCHAR(64) NOT NULL DEFAULT '',
    `high_priority` TINYINT NOT NULL DEFAULT 0,
    keys_text MEDIUMTEXT NOT NULL,
    ask_text MEDIUMTEXT NULL,
    answer_type VARCHAR(16) NOT NULL DEFAULT 'single',
    multi_flow_id BIGINT NULL,
    jump_type VARCHAR(16) NOT NULL DEFAULT 'wait',
    jump_target VARCHAR(128) NOT NULL DEFAULT '',
    follow_main TINYINT NOT NULL DEFAULT 1,
    set_grade TINYINT NOT NULL DEFAULT 0,
    grade VARCHAR(32) NOT NULL DEFAULT '',
    join_black TINYINT NOT NULL DEFAULT 0,
    voices_json MEDIUMTEXT NOT NULL,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_bot_kb_script ON bot_knowledge (script_id);

CREATE TABLE bot_semantic_label (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    tenant_id BIGINT NOT NULL DEFAULT 1,
    name VARCHAR(64) NOT NULL,
    keys_text MEDIUMTEXT NOT NULL,
    hits INT NOT NULL DEFAULT 0,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
);

-- 3. 批量外呼与天盾风控（4 表）
CREATE TABLE dial_task (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    tenant_id BIGINT NOT NULL DEFAULT 1,
    owner_user_id BIGINT NULL,
    name VARCHAR(128) NOT NULL,
    script_id BIGINT NOT NULL,
    line_id BIGINT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'paused',
    concurrency INT NOT NULL DEFAULT 2,
    schedule_json MEDIUMTEXT NULL,
    retry_json MEDIUMTEXT NULL,
    total_count INT NOT NULL DEFAULT 0,
    done_count INT NOT NULL DEFAULT 0,
    connected_count INT NOT NULL DEFAULT 0,
    intent_ab_count INT NOT NULL DEFAULT 0,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE dial_lead (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    tenant_id BIGINT NOT NULL DEFAULT 1,
    task_id BIGINT NULL,
    batch_no VARCHAR(64) NOT NULL DEFAULT '',
    phone VARCHAR(32) NOT NULL,
    customer_name VARCHAR(64) NOT NULL DEFAULT '',
    vars_json MEDIUMTEXT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'pending',
    retry_count INT NOT NULL DEFAULT 0,
    last_call_uuid VARCHAR(64) NOT NULL DEFAULT '',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_dial_lead_task ON dial_lead (task_id, status);
CREATE INDEX idx_dial_lead_phone ON dial_lead (phone);

CREATE TABLE shield_rule (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    tenant_id BIGINT NOT NULL DEFAULT 1,
    rule_type VARCHAR(16) NOT NULL DEFAULT 'system_cat',
    code VARCHAR(64) NOT NULL,
    name VARCHAR(128) NOT NULL,
    summary VARCHAR(255) NOT NULL DEFAULT '',
    enabled TINYINT NOT NULL DEFAULT 1,
    join_global_pool TINYINT NOT NULL DEFAULT 0,
    match_valid_days INT NOT NULL DEFAULT 30,
    words_json MEDIUMTEXT NOT NULL,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE call_blacklist (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    tenant_id BIGINT NOT NULL DEFAULT 1,
    phone VARCHAR(32) NOT NULL,
    source VARCHAR(32) NOT NULL DEFAULT 'manual',
    is_global TINYINT NOT NULL DEFAULT 0,
    reason VARCHAR(255) NOT NULL DEFAULT '',
    expire_at DATETIME NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_blacklist_phone ON call_blacklist (phone);

-- 4. 通话记录与决策轨迹（2 表）
CREATE TABLE call_record (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    tenant_id BIGINT NOT NULL DEFAULT 1,
    call_uuid VARCHAR(64) NOT NULL,
    task_id BIGINT NULL,
    line_id BIGINT NULL,
    owner_user_id BIGINT NULL,
    script_id BIGINT NULL,
    script_rev_id BIGINT NULL,
    direction VARCHAR(16) NOT NULL DEFAULT 'outbound',
    phone VARCHAR(32) NOT NULL,
    customer_name VARCHAR(64) NOT NULL DEFAULT '',
    status VARCHAR(24) NOT NULL DEFAULT 'ended',
    outcome VARCHAR(32) NOT NULL DEFAULT '',
    duration_sec INT NOT NULL DEFAULT 0,
    rounds INT NOT NULL DEFAULT 0,
    grade VARCHAR(32) NOT NULL DEFAULT '',
    tags_json MEDIUMTEXT NULL,
    summary_text MEDIUMTEXT NULL,
    marked_valid TINYINT NOT NULL DEFAULT 0,
    remark VARCHAR(512) NOT NULL DEFAULT '',
    audio_path VARCHAR(255) NOT NULL DEFAULT '',
    started_at DATETIME NULL,
    answered_at DATETIME NULL,
    ended_at DATETIME NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uk_call_record_uuid UNIQUE (call_uuid)
);
CREATE INDEX idx_call_record_owner ON call_record (owner_user_id, created_at);

CREATE TABLE call_turn (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    call_uuid VARCHAR(64) NOT NULL,
    turn_seq INT NOT NULL DEFAULT 0,
    epoch_no INT NOT NULL DEFAULT 0,
    role VARCHAR(16) NOT NULL,
    text_content MEDIUMTEXT NOT NULL,
    node_id BIGINT NULL,
    node_name VARCHAR(128) NOT NULL DEFAULT '',
    decision_trace_json MEDIUMTEXT NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_call_turn_uuid ON call_turn (call_uuid, turn_seq);

-- 5. CRM、呼入路由与系统审计（4 表）
CREATE TABLE crm_customer (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    tenant_id BIGINT NOT NULL DEFAULT 1,
    owner_user_id BIGINT NULL,
    name VARCHAR(64) NOT NULL DEFAULT '',
    phone VARCHAR(32) NOT NULL,
    grade VARCHAR(32) NOT NULL DEFAULT '',
    source VARCHAR(64) NOT NULL DEFAULT '',
    tags_json MEDIUMTEXT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'following',
    sea_reason VARCHAR(128) NOT NULL DEFAULT '',
    next_follow_at DATETIME NULL,
    last_call_at DATETIME NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_crm_customer_owner ON crm_customer (owner_user_id);

CREATE TABLE crm_work_reminder (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    tenant_id BIGINT NOT NULL DEFAULT 1,
    owner_user_id BIGINT NOT NULL,
    customer_id BIGINT NULL,
    call_uuid VARCHAR(64) NOT NULL DEFAULT '',
    title VARCHAR(128) NOT NULL,
    remind_at DATETIME NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'pending',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE inbound_route (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    tenant_id BIGINT NOT NULL DEFAULT 1,
    line_id BIGINT NULL,
    callee_pattern VARCHAR(64) NOT NULL DEFAULT '*',
    script_id BIGINT NULL,
    transfer_target VARCHAR(64) NOT NULL DEFAULT '',
    enabled TINYINT NOT NULL DEFAULT 1,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE sys_audit_log (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    tenant_id BIGINT NOT NULL DEFAULT 1,
    operator VARCHAR(64) NOT NULL,
    action VARCHAR(64) NOT NULL,
    target_type VARCHAR(32) NOT NULL DEFAULT '',
    target_id VARCHAR(64) NOT NULL DEFAULT '',
    detail VARCHAR(512) NOT NULL DEFAULT '',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_audit_created ON sys_audit_log (created_at);

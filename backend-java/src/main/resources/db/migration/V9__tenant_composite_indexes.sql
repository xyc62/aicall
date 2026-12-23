-- =====================================================================
-- V9: Multi-Tenant Composite Indexes for High-Frequency Business Tables
-- Dual-compatible with H2 (MODE=MySQL) & MySQL 5.7+/8.0
-- =====================================================================

CREATE INDEX idx_call_record_tenant_created ON call_record (tenant_id, created_at);
CREATE INDEX idx_dial_task_tenant_status ON dial_task (tenant_id, status);
CREATE INDEX idx_dial_lead_tenant_status ON dial_lead (tenant_id, status);
CREATE INDEX idx_bot_script_tenant_group ON bot_script (tenant_id, group_id);
CREATE INDEX idx_crm_reminder_tenant_owner_status ON crm_work_reminder (tenant_id, owner_user_id, status);

-- V6: Chitu real-line dial mode (sim / chitu_ws) & external callId correlation
ALTER TABLE sip_line ADD COLUMN dial_mode VARCHAR(16) NOT NULL DEFAULT 'sim';
ALTER TABLE call_record ADD COLUMN external_call_id VARCHAR(64) NOT NULL DEFAULT '';
CREATE INDEX idx_call_record_ext_id ON call_record (external_call_id);

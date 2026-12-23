-- V8: Outbound lead retry schedule and task pause reason for real SIP batch dialing

ALTER TABLE dial_lead ADD COLUMN next_retry_at DATETIME NULL;
ALTER TABLE dial_task ADD COLUMN pause_reason VARCHAR(255) NOT NULL DEFAULT '';

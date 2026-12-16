-- S3 column width hardening for lead blacklist status and detailed call end reasons
ALTER TABLE dial_lead MODIFY COLUMN status VARCHAR(32) NOT NULL DEFAULT 'pending';
ALTER TABLE call_record MODIFY COLUMN outcome VARCHAR(128) NOT NULL DEFAULT '';

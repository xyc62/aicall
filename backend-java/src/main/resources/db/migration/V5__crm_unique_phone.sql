-- S4 CRM customer uniqueness guard (prevents concurrent duplicate creation for same phone in a tenant)
CREATE UNIQUE INDEX uk_crm_customer_tenant_phone ON crm_customer (tenant_id, phone);

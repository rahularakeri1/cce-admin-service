-- The one table this service owns: who changed what in the admin console. People, roles and menus live in Keycloak.
-- IF NOT EXISTS throughout, so a database that already has this table (from the earlier V1-V11 set) can be re-baselined
-- onto this file without changes (docs/deployment-guide.md#databases-that-ran-the-old-migrations).
CREATE EXTENSION IF NOT EXISTS pgcrypto;

CREATE TABLE IF NOT EXISTS admin_audit_log (
    id             UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    actor_id       UUID         NOT NULL, -- Keycloak user id (the token's sub) of who made the change
    actor_username VARCHAR(100),          -- their username at the time, kept so the row reads on its own
    action         VARCHAR(50)  NOT NULL,
    entity_type    VARCHAR(50)  NOT NULL,
    entity_id      VARCHAR(255) NOT NULL,
    before         JSONB,
    after          JSONB,
    ip_address     VARCHAR(45),
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS idx_admin_audit_log_entity ON admin_audit_log (entity_type, entity_id);
CREATE INDEX IF NOT EXISTS idx_admin_audit_log_actor ON admin_audit_log (actor_id);
CREATE INDEX IF NOT EXISTS idx_admin_audit_log_created ON admin_audit_log (created_at);

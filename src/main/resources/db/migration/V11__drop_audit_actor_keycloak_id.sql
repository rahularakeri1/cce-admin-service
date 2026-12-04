-- actor_keycloak_id repeated actor_id: since V7, actor_id itself holds the Keycloak user id, so the column held the same value in
-- every row and nothing read it. actor_username stays: it is the name at that moment, which survives a rename or removal.
ALTER TABLE admin_audit_log DROP COLUMN IF EXISTS actor_keycloak_id;

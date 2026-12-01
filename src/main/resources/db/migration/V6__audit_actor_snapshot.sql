-- improve/keycloak-users phase 5: who did it, kept as a snapshot in the row (Keycloak user id + username at that moment)
-- instead of only a link to users. actor_id stays until the users table is retired (phase 6).
ALTER TABLE admin_audit_log ADD COLUMN actor_keycloak_id VARCHAR(64);
ALTER TABLE admin_audit_log ADD COLUMN actor_username VARCHAR(100);

UPDATE admin_audit_log a SET actor_username = u.username FROM users u WHERE u.id = a.actor_id;

-- improve/keycloak-users phase 6: people live in Keycloak, so an audit row's actor is no longer a row of the users table.
-- The actor is kept as the snapshot added in V6 (actor_keycloak_id, actor_username); actor_id now holds the Keycloak user id.
-- The users and user_roles tables are NOT dropped here: the one-time copy of their data into Keycloak
-- (scripts/migrate-users-to-keycloak.py) must run first, then scripts/sql/drop-users-tables.sql — a deliberate, separate step.
ALTER TABLE admin_audit_log DROP CONSTRAINT IF EXISTS admin_audit_log_actor_id_fkey;

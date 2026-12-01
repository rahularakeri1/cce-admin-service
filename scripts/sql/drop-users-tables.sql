-- improve/keycloak-users: the final, one-way step. Drops the admin service's own copy of people and their roles, because Keycloak
-- is now the only place they live (docs/design-keycloak-users.md §8).
--
-- Run it ONLY after (1) the service with Flyway V7 has started once, and (2) scripts/migrate-users-to-keycloak.py exited 0
-- (every old user found in Keycloak, facility scope and system flag copied, no role differences). It is not a Flyway migration on
-- purpose: dropping data should be a decision someone makes, not a side effect of a deploy. Take a database backup first.
--
-- Usage:  psql -v ON_ERROR_STOP=1 -f scripts/sql/drop-users-tables.sql  (against the admin service's database)
BEGIN;

DO $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM flyway_schema_history_admin WHERE version = '7' AND success) THEN
    RAISE EXCEPTION 'Flyway V7 has not been applied: start the new admin service once before dropping the old tables';
  END IF;
END $$;

DROP TABLE IF EXISTS user_roles;
DROP TABLE IF EXISTS users;

COMMIT;

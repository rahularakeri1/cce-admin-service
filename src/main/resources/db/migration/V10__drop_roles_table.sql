-- The console's roles now live in Keycloak (a Keycloak role flagged cce_console_role=true, docs/design-keycloak-menus.md,
-- phase 6). Nothing reads or writes this table any more. role_menus and user_roles, the tables that pointed at it, are gone
-- (V9, V8).
--
-- Run the previous version (the one with the startup copy, improve/keycloak-menus phase 6) at least once BEFORE this one
-- on an environment that has roles in this table: it copies them into Keycloak; this version does not.
-- Take a backup of both databases first (the app database and Keycloak's own).
-- IF EXISTS keeps this safe on a database where it was already dropped by hand.
DROP TABLE IF EXISTS roles;

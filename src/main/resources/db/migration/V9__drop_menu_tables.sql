-- Which pages a role may see now lives in Keycloak (composite roles holding the client roles menu-<key>), and the list of
-- pages is fixed in code (docs/design-keycloak-menus.md). Nothing reads or writes these two tables any more. role_menus first:
-- it points at menus (and at roles, which stays).
--
-- Run the previous version (the one with the startup copy, improve/keycloak-menus phase 3) at least once BEFORE this one
-- on an environment that still has role-to-menu settings in role_menus: it copies them into Keycloak; this version does not.
-- IF EXISTS keeps this safe on a database where they were already dropped by hand.
DROP TABLE IF EXISTS role_menus;
DROP TABLE IF EXISTS menus;

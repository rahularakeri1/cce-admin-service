-- People and their role assignments live only in Keycloak (docs/design-keycloak-users.md), so the service's old copy is
-- removed: V1 created these two tables, nothing has read or written them since V7. IF EXISTS keeps this safe on a database
-- where they were already dropped by hand. user_roles first: it points at users (and at roles, which stays).
DROP TABLE IF EXISTS user_roles;
DROP TABLE IF EXISTS users;

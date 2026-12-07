# CCE Admin Service: Data Dictionary

This page describes the database tables this service uses. There are two:

| Table | Owner | Created by | What this service does with it |
|---|---|---|---|
| [`api_permissions`](#2-api_permissions-gateway-rules) | `gateway-service` | The gateway's own migration | Reads and writes rows. Never creates or alters the table |
| [`admin_audit_log`](#3-admin_audit_log-who-changed-what) | This service | This service's migration `V1` | Appends one row for every change |

Nothing else is stored in the database. People, roles and the pages each role can see live in Keycloak, not in tables.
They are described in [design-keycloak-users.md](design-keycloak-users.md) and
[design-keycloak-menus.md](design-keycloak-menus.md).

**Where the tables live.** Database `ccedb`, schema `public`, shared with the other CCE services.

## Contents

- [1. How the two tables relate](#1-how-the-two-tables-relate)
- [2. `api_permissions`: gateway rules](#2-api_permissions-gateway-rules)
- [3. `admin_audit_log`: who changed what](#3-admin_audit_log-who-changed-what)
- [4. Audit actions](#4-audit-actions)
- [5. Migrations](#5-migrations)

---

## 1. How the two tables relate

The two tables have no link to each other and no foreign key to anything. Both point at things that live in Keycloak, by value only:

| Column | Points at | How it stays true |
|---|---|---|
| `api_permissions.permission_name` | A Keycloak role, by its name. Role names never change | Deleting a role deletes its rows in the same transaction |
| `admin_audit_log.actor_id` | The Keycloak user who made the change | Written when the change happens. The username is copied into the row too, so history stays readable after a rename or removal |
| `admin_audit_log.entity_id` | The Keycloak user or role that was changed | Same. No foreign key, so history outlives the person or role |

---

## 2. `api_permissions`: gateway rules

Each row is one rule: a role may call one HTTP method on one URL pattern. This is the hard control on access. The gateway reads the
table when it starts and then again on a timer (every 15 seconds in this setup), keeps the rules in memory, and refuses any call no
rule allows. A change made here reaches every gateway replica within that interval. No restart is needed.

**This table belongs to the gateway.** Its migration creates it. This service only reads and writes rows, so never add or rename
columns here without checking the gateway first.

| Column | Type | Null | Default | Description |
|---|---|---|---|---|
| `id` | `BIGSERIAL` | No | sequence | Primary key. A number, not a UUID, to match the gateway |
| `permission_name` | `VARCHAR(255)` | No | | Name of the role the rule belongs to, for example `PROTOCOL_MANAGER` |
| `http_method` | `VARCHAR(10)` | No | | `GET`, `POST`, `PUT`, `PATCH` or `DELETE` |
| `uri_pattern` | `VARCHAR(512)` | No | | Ant-style path pattern. This service requires it to start with `/` and to contain no spaces |
| `description` | `TEXT` | Yes | | Free text |
| `resource_category` | `VARCHAR(255)` | Yes | | Group name shown as "category" in the Permissions tab |
| `created_at` | `TIMESTAMP` | No | `now()` | Set when the row is inserted |
| `updated_at` | `TIMESTAMP` | No | `now()` | Set when the row is changed |

**Keys and indexes.** The gateway's migration defines a unique key on `(permission_name, http_method, uri_pattern)` and indexes on
`permission_name` and `resource_category`. This service also refuses a duplicate rule itself (`400`).

**How this service writes it** (`PUT /roles/:id/permissions`):
- It replaces the role's whole rule set as a difference: unchanged rules keep their row, removed rules are deleted, new rules are inserted.
- The rows and the audit row are written in one transaction. After that, the service makes sure the role exists in Keycloak. If that step
  fails, the rows stay saved, the rules still apply, and the answer is `502 KEYCLOAK_SYNC_FAILED`.
- A role that people still hold cannot be saved with no rules. A system role's rules cannot be changed.
- The service never calls the gateway.

---

## 3. `admin_audit_log`: who changed what

Every change made through this service writes exactly one row. The table is append-only: there is no update, no delete and no
`updated_at` column.

| Column | Type | Null | Default | Description |
|---|---|---|---|---|
| `id` | `UUID` | No | `gen_random_uuid()` | Primary key |
| `actor_id` | `UUID` | No | | Keycloak id of the caller (the token's `sub`) |
| `actor_username` | `VARCHAR(100)` | Yes | | The caller's username at that moment. Empty for rows written outside a request, such as by a script |
| `action` | `VARCHAR(50)` | No | | What happened, see [section 4](#4-audit-actions) |
| `entity_type` | `VARCHAR(50)` | No | | `USER` or `ROLE` |
| `entity_id` | `VARCHAR(255)` | No | | Keycloak id of the person or role that was changed |
| `before` | `JSONB` | Yes | | State before the change. `null` for a create |
| `after` | `JSONB` | Yes | | State after the change |
| `ip_address` | `VARCHAR(45)` | Yes | | Caller's IP address (wide enough for IPv6) |
| `created_at` | `TIMESTAMPTZ` | No | `now()` | When the row was written |

**Indexes**

| Index | Columns | Use |
|---|---|---|
| primary key | `id` | |
| `idx_admin_audit_log_entity` | `(entity_type, entity_id)` | What happened to this person or role |
| `idx_admin_audit_log_actor` | `actor_id` | What this administrator did |
| `idx_admin_audit_log_created` | `created_at` | Time-range queries |

There is no screen or endpoint to read the log yet. Query it with SQL.

**Rows that flag a problem.** Two actions mean "look at this person in Keycloak":
- `USER_PROVISIONING_FAILED`: Keycloak created the account but a later step failed. The service deleted the account again and wrote
  this row in its own transaction. `entity_id` is the id of the deleted account.
- `USER_SYNC_FAILED`: a Keycloak change had to be reversed and the reversal also failed, so Keycloak may differ from what was asked.

---

## 4. Audit actions

These are the values of `admin_audit_log.action`. All are written only after the change succeeded, except the two failure rows above.

| Action | Written by | Notes |
|---|---|---|
| `USER_CREATED` | `POST /users` | `after` holds the id, username, email, roles and facility scope. It adds `"inviteEmailSent": false` if the invitation could not be sent |
| `USER_PROVISIONING_FAILED` | `POST /users` | See section 3 |
| `USER_UPDATED` | `PUT /users/:id` | |
| `USER_DEACTIVATED` | `PATCH /users/:id/status` to `INACTIVE` | |
| `USER_REACTIVATED` | `PATCH /users/:id/status` to `ACTIVE` | |
| `USER_ROLES_UPDATED` | `PUT /users/:id/roles` | `before` and `after` hold the role names |
| `USER_PASSWORD_RESET` | `POST /users/:id/reset-password` | `after` holds the email. Written only when the email was sent |
| `USER_SYNC_FAILED` | `PUT /users/:id`, `PATCH /users/:id/status`, `PUT /users/:id/roles` | See section 3 |
| `ROLE_CREATED` | `POST /roles` | |
| `ROLE_UPDATED` | `PUT /roles/:id` | |
| `ROLE_DELETED` | `DELETE /roles/:id` | |
| `ROLE_MENUS_UPDATED` | `PUT /roles/:id/menus` | `before` and `after` are `{ menuKeys }` |
| `ROLE_PERMISSIONS_UPDATED` | `PUT /roles/:id/permissions` | |

---

## 5. Migrations

Flyway applies the files in `src/main/resources/db/migration` at startup and records them in the table
`flyway_schema_history_admin`. A new database runs all of them and ends with exactly the tables on this page.

| Migration | What it does |
|---|---|
| `V1__create_admin_audit_log.sql` | Creates `admin_audit_log` and its three indexes |
| `V2__seed_super_admin_permissions.sql` | Adds the `api_permissions` rows `SUPER_ADMIN` needs (below) |

The rows `V2` adds, all with `permission_name` `SUPER_ADMIN`:

| `http_method` | `uri_pattern` | `resource_category` |
|---|---|---|
| `GET` | `/admin/v1/me` | `Admin` |
| `GET`, `POST`, `PUT`, `PATCH`, `DELETE` | `/admin/v1/**` | `Admin` |
| `GET`, `POST` | `/v1/protocol/protocol-definitions/**` | `Protocol` |

Both files only add what is missing (`IF NOT EXISTS`, `WHERE NOT EXISTS`), so running them on a database that already has the
table and rows changes nothing.

**A database that ran the earlier migrations.** Earlier releases had eleven files (`V1` to `V11`) that reached the same end state.
Flyway will not start the service on such a database, because its history no longer matches the files. To move it over, once it
has reached the old `V11`: back up the database, run `DROP TABLE flyway_schema_history_admin;`, and start the service. Flyway then
records `V1` and `V2`, which find everything in place. The [deployment guide](deployment-guide.md#upgrading-a-database-that-ran-an-older-version)
covers a database that has not reached the old `V11`.

**Setup.** The schema `public` already holds other services' tables, so the service runs Flyway with `baseline-on-migrate: true` and
`baseline-version` `0` (override with `CCE_FLYWAY_BASELINE_VERSION`). `pgcrypto` must be enabled if no other service has done so.

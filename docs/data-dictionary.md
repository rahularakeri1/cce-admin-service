# CCE Admin Service: Data Dictionary

This page describes the database tables this service uses. There are two:

| Table | Owner | What this service does with it |
|---|---|---|
| [`api_permissions`](#2-api_permissions-gateway-rules) | `gateway-service` | Reads and writes rows. Never creates or alters the table |
| [`admin_audit_log`](#3-admin_audit_log-who-changed-what) | This service | Appends one row for every change |

Nothing else is stored in the database. People, roles and the pages each role can see live in Keycloak, not in tables.
They are described in [design-keycloak-users.md](design-keycloak-users.md) and
[design-keycloak-menus.md](design-keycloak-menus.md).

**Where the tables live.** Database `ccedb`, schema `public`. This is the same database and schema as every other CCE service, not a
separate `admin_service` database. This service's Flyway history is the table `flyway_schema_history_admin`.

---

## 1. How the two tables relate

```mermaid
erDiagram
    api_permissions {
        bigint id PK "owned by gateway-service"
        varchar permission_name "role name"
        varchar http_method "GET POST PUT PATCH DELETE"
        varchar uri_pattern "Ant-style path pattern"
        text description
        varchar resource_category
        timestamp created_at
        timestamp updated_at
    }

    admin_audit_log {
        uuid id PK
        uuid actor_id "Keycloak id of the caller"
        varchar actor_keycloak_id "snapshot"
        varchar actor_username "snapshot"
        varchar action "see section 4"
        varchar entity_type "USER or ROLE"
        varchar entity_id "id of the affected person or role"
        jsonb before
        jsonb after
        varchar ip_address
        timestamptz created_at
    }
```

The two tables have no link to each other and no foreign key to anything. Both point at things that live in Keycloak, by value only:

| Column | Points at | How it stays true |
|---|---|---|
| `api_permissions.permission_name` | A Keycloak role, by its name. Role names never change | Deleting a role deletes its rows in the same transaction |
| `admin_audit_log.actor_id` | The Keycloak user who made the change | Written when the change happens. The username is copied into the row too, so history stays readable after a rename or removal |
| `admin_audit_log.entity_id` | The Keycloak user or role that was changed | Same. No foreign key, so history outlives the person or role |

---

## 2. `api_permissions`: gateway rules

Each row is one rule: a role may call one HTTP method on one URL pattern. This is the hard control on access. The gateway reads the
table when it starts and then every 15 seconds (`PERMISSIONS_REFRESH_INTERVAL_MS`), keeps the rules in memory, and refuses any call
no rule allows. A change made here reaches every gateway replica within that interval. No restart is needed.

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

**Keys and indexes.** The gateway's own migration defines a unique key on `(permission_name, http_method, uri_pattern)` and indexes on
`permission_name` and `resource_category`. The local development table has only the primary key, so this service also refuses a
duplicate rule itself (`400`).

**How this service writes it** (`PUT /roles/:id/permissions`):
- It replaces the role's whole rule set as a difference: unchanged rules keep their row, removed rules are deleted, new rules are inserted.
- The rows and the audit row are written in one transaction. After that, the service makes sure the role exists in Keycloak. If that step
  fails, the rows stay saved and the answer is `502 KEYCLOAK_SYNC_FAILED`. Re-sync retries it.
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
| `actor_keycloak_id` | `VARCHAR(64)` | Yes | | Copy of the caller's Keycloak id taken when the row was written. Empty for rows written outside a request, such as by a script |
| `actor_username` | `VARCHAR(100)` | Yes | | Copy of the caller's username at that moment |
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

Older databases may also hold `MENU_CREATED`, `MENU_UPDATED`, `MENU_ORDER_UPDATED` and `MENU_DELETED` rows, and `ROLE_MENUS_UPDATED`
rows that use `{ menuIds }`. They come from an earlier design that kept menus in tables. Nothing writes them now, and the old rows stay in
the log. The values still exist in the `AuditAction` enum.

---

## 5. Migrations

Flyway applies these in order. A migration that has run is never edited, so the older files still create tables that later ones
remove. On a new database the final result is just the two tables above.

| Version | What it does |
|---|---|
| V1 | Creates `admin_audit_log`, and also the tables V8, V9 and V10 drop again. Enables `pgcrypto` for UUID defaults. Does not touch `api_permissions` |
| V2 | Seeds the first menus and the `SUPER_ADMIN` role (both later moved out of the database), and 7 `api_permissions` rows for `SUPER_ADMIN`. One of them, `GET /admin/v1/me/menus`, points at an endpoint that no longer exists and is harmless |
| V3, V4 | Changes to tables that V8 and V9 later drop |
| V5 | Adds `api_permissions` rows so `SUPER_ADMIN` can call the protocol endpoints |
| V6 | Adds `actor_keycloak_id` and `actor_username` to `admin_audit_log` |
| V7 | Removes the foreign key from `actor_id`, so the actor is a Keycloak id |
| V8 | Drops the `users` and `user_roles` tables. People live in Keycloak |
| V9 | Drops the `menus` and `role_menus` tables. Menus live in Keycloak and in code |
| V10 | Drops the `roles` table. Roles live in Keycloak |

**Order when upgrading an old database.** V9 and V10 delete data, so run the release that copies menus and roles into Keycloak before the
one that applies them. See the [deployment guide](deployment-guide.md).

**Setup notes.** The schema `public` already holds other services' tables, so Flyway cannot tell them from an untracked history of its
own. The service therefore sets `baseline-on-migrate: true` with `baseline-version` `0` (override with `CCE_FLYWAY_BASELINE_VERSION`).
`pgcrypto` must be enabled if no other service has done so.

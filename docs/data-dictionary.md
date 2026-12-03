# CCE Admin Service — Data Dictionary

Reference for the tables this service uses: `admin_audit_log` (its own — the only table it owns) and `api_permissions` (owned by
`gateway-service`; this service reads and writes its rows but does not create it). People, roles and menus are not tables: they live in
Keycloak (§1.1, §1.2, §1.3). The PRD's `roles` table was created by V1 and dropped by V10. It
describes what the migrations V1–V10 build today; the starting point was `CCE_Admin_Module_PRD.pdf` §4, §7 and
Appendix A/B, and every place this differs from the PRD is marked.

**Menus are not stored here.** Which pages a role may see is kept in Keycloak as composite roles (each page is a client role
`menu-<key>` on its console's client; a console role contains the pages it may see), and the list of pages is fixed in code
(`MenuCatalog`, `GET /menus`). The PRD's `menus` and `role_menus` tables were created by V1 and dropped by V9. See
[design-keycloak-menus.md](design-keycloak-menus.md) and §1.3 below.

**People are not stored here.** People, whether they are enabled, and which roles they hold live only in Keycloak
(realm `cce`); §1.1 and §1.5 say where each piece of a person's data is kept. The PRD's `users` and `user_roles`
tables were created by V1 and dropped by V8. See [design-keycloak-users.md](design-keycloak-users.md).

Database/schema: `ccedb`, `public` schema — the same database and schema every other CCE service's
tables already live in (`protocol_definition`, `deviation`, `facility`, …), confirmed directly against
a live dev instance, **not** a separate `admin_service` database (see
[architecture-overview.md §9.1](architecture-overview.md#91-schema-target-and-api_permissionsid-type--resolved)
for why this differs from the PRD's diagram and from `gateway-service`'s own docs). This service's
own Flyway ledger is `flyway_schema_history_admin`, matching the per-service naming convention already
used by `flyway_schema_history_protocol`, `_compliance`, `_scheduler`, etc. `pgcrypto` must be enabled
for UUID generation (B-01) if not already enabled by another service sharing this database.

> **Resolved:** `api_permissions.id` stays `BIGSERIAL`/`Long`, matching `gateway-service`'s existing,
> already-deployed entity — see
> [architecture-overview.md §9.1](architecture-overview.md#91-schema-target-and-api_permissionsid-type--resolved).
> This service's migration does not create that table; it already exists with real rows.

---

## Entity-relationship diagram

The data lives in two stores. **PostgreSQL** (`ccedb.public`) holds only `admin_audit_log` and `api_permissions`. **Keycloak** (realm `cce`) holds
the people, the roles and the menus, so those are not tables (§1.1–§1.5); they are drawn here as `kc_*` entities so the whole model reads in one place.

```mermaid
erDiagram
    kc_user }o--o{ kc_console_role : "holds (role mapping)"
    kc_console_role }o--o{ kc_menu_role : "composite contains"
    kc_console_role ||..o{ api_permissions : "permission_name = role name, no FK"
    kc_user ||..o{ admin_audit_log : "actor_id, and entity_id of USER rows"
    kc_console_role ||..o{ admin_audit_log : "entity_id of ROLE rows"

    kc_user {
        uuid id PK "Keycloak user id"
        string username "lower-case"
        string email
        string first_name
        string last_name
        boolean enabled "ACTIVE or INACTIVE"
        string facility_scope "attribute, stored but not enforced"
        string cce_system "attribute, true for the system user"
        string cce_invite_sent_at "attribute"
        string cce_reset_sent_at "attribute"
        long createdTimestamp
    }

    kc_console_role {
        uuid id PK "Keycloak role id"
        string name UK "UPPER_SNAKE_CASE, immutable"
        string cce_console_role "attribute, true marks a console role"
        string cce_display_name "attribute"
        string cce_description "attribute"
        string cce_system "attribute, true for SUPER_ADMIN"
        string cce_created_at "attribute, ISO-8601"
        string cce_updated_at "attribute, ISO-8601"
    }

    kc_menu_role {
        uuid id PK "Keycloak client role id"
        string name UK "menu-key, for example menu-dashboard"
        string client "cce-insights-ui or cce-admin-ui"
    }

    api_permissions {
        bigint id PK "owned by gateway-service"
        varchar permission_name UK "role name, part of the unique key"
        varchar http_method UK "GET POST PUT PATCH DELETE, part of the unique key"
        varchar uri_pattern UK "Ant-style pattern, part of the unique key"
        text description
        varchar resource_category
        timestamp created_at
        timestamp updated_at
    }

    admin_audit_log {
        uuid id PK
        uuid actor_id "Keycloak id of the caller, no FK"
        varchar actor_keycloak_id "snapshot"
        varchar actor_username "snapshot"
        varchar action "see section 2.2"
        varchar entity_type "USER, ROLE, MENU"
        varchar entity_id "id of the affected thing, no FK"
        jsonb before
        jsonb after
        varchar ip_address
        timestamptz created_at
    }
```

**Reading it.** A solid line is a relationship Keycloak itself keeps (role mapping, composite roles). A dotted line is a **logical link only**:
the two sides live in different stores (or, for the audit log, were deliberately left unconstrained), so there is **no foreign key**
and the database cannot enforce it. Neither Postgres table has a foreign key to anything.

| Link | Cardinality | How it is kept true |
|---|---|---|
| user ↔ console role | many to many | Keycloak role mappings; `PUT /users/:id/roles` diffs the requested set against Keycloak (§1.5) |
| console role ↔ menu role | many to many | Keycloak composite roles; `PUT /roles/:id/menus` rewrites the composite (§1.3) |
| console role → `api_permissions` | one role, many rules | `permission_name` equals the role name, which is immutable. Deleting a role deletes its rows in the same transaction (§1.2) |
| user / role → `admin_audit_log` | one, many rows | `actor_id` and `entity_id` are written when the action happens. There is no FK, so the history survives a deleted user or role (V7), and the actor's name is copied into the row (§1.7) |

`gateway-service` reads `api_permissions` over R2DBC to decide which `(method, path)` a role may call; it does not touch Keycloak's tables or `admin_audit_log`.

---

## 1. Database Tables

### 1.1 People — in Keycloak, no table

A person is a Keycloak user in realm `cce`; this service keeps no copy (the PRD's `users` table was dropped by V8).
Where each piece of a person's data lives:

| Data (PRD `users` column) | Where it lives |
|---|---|
| `id` | the Keycloak user id (UUID) — the `id` in every API response and URL |
| `username`, `email`, `first_name`, `last_name` | Keycloak's built-in user fields (username and email are lower-case; the console never looks anyone up by email). Keycloak requires only `username`; the console additionally requires `email` (the invitation and reset are emails) and treats `first_name` / `last_name` as optional — `null` when not set |
| `status` | Keycloak's `enabled` (`ACTIVE` = enabled, `INACTIVE` = disabled) — see §2.1 |
| `facility_scope` | Keycloak attribute `facility_scope` (admin-only), also the token claim `facility_scope` through the realm's `cce-profile` scope. Stored and displayed only; not enforced |
| `is_system` | Keycloak attribute `cce_system` = `"true"` (admin-only; values `true`/`false` only), set by `scripts/bootstrap-admin.sh`. Read-only in the console: cannot be edited, deactivated or have its roles changed by anyone (`409 SYSTEM_USER_IMMUTABLE`); only password reset is allowed |
| `last_login_at` | dropped — the console records no logins. Replaced by the derived `attention` field (Keycloak attributes `cce_invite_sent_at` / `cce_reset_sent_at` plus the person's credentials; see api-reference.md) |
| `created_at` | Keycloak's `createdTimestamp` |
| `updated_at` | dropped (the audit log has the history) |

The Keycloak attributes `facility_scope`, `cce_system`, `cce_invite_sent_at`, `cce_reset_sent_at` must be declared in the realm's User profile (admin-only view/edit) — `scripts/setup-realm-attributes.py`; Keycloak refuses undeclared attributes.

Deactivation is still not a delete: the account is disabled and its role mappings are kept, so re-activating restores access without re-selecting roles (B-34).

---

### 1.2 Roles — in Keycloak, no longer a table

A named grouping of access, e.g. `FACILITY_ADMIN`. `UPPER_SNAKE_CASE` by convention, enforced
client-side (F-12) **and server-side** (`^[A-Z][A-Z0-9]*(_[A-Z0-9]+)*$`, max 100 — single underscores
between words, starts with a letter) since `name` doubles as the Keycloak role name (a realm role, or a client role on `gateway-service`, per `JWT_ROLES_CLAIM_PATH`) and
`api_permissions.permission_name` (architecture-overview.md §3).

The PRD's `roles` table was created by V1 and seeded by V2. Since improve/keycloak-menus phase 6 **the console's roles are Keycloak roles**
(`RoleDirectory`); the phase-6 build copied every row into Keycloak at startup so no role was lost, and **V10 drops the table** (see §3 and the
[deployment order](deployment-guide.md#moving-the-roles-into-keycloak-improvekeycloak-menus-phase-6)). Where each old column went:

| Old column | Now | Notes |
|---|---|---|
| `id` | the Keycloak role id (`RoleRepresentation.id`) | **ids change** — a role copied from the table gets a new id; nothing outside the console stored the old one |
| `name` | the Keycloak role name | Immutable. Also `api_permissions.permission_name` |
| `display_name` | attribute `cce_display_name` | Editable. Keycloak's own *description* field is also set to it on create/update so the role reads well in Keycloak's console, but it is **never read back**: other tools (gateway-service's permission sync) write their own text there |
| `description` | attribute `cce_description` | Editable |
| `is_system` | attribute `cce_system` (`"true"`/`"false"`) | `true` for `SUPER_ADMIN`. Blocks rename/delete — `409 SYSTEM_ROLE_IMMUTABLE` (B-40) |
| `created_at`, `updated_at` | attributes `cce_created_at`, `cce_updated_at` (ISO-8601) | A role without them reads as 1970-01-01 |
| — | attribute `cce_console_role` = `"true"` | **Marks a console role.** Keycloak's own roles (`default-roles-cce`, `offline_access`, …) and roles made by hand have no flag: they are not listed and cannot be given to people from the console, but their names still count as taken |

**Constraints** (no database any more, so by the service): the name is unique in Keycloak — a duplicate is `409 DUPLICATE_ROLE_NAME` (B-40; a
role made by hand with that name also counts, and `ROLE_NAME_RESERVED` covers names `api_permissions` already uses).

**Business rule:** delete is blocked with `409 ROLE_IN_USE` when Keycloak
reports people still holding the role, or `409 SYSTEM_ROLE_IMMUTABLE` when it is a system role — both checked in the
**service layer** so the error code is precise. The Keycloak role is deleted **last**, in the same transaction as the audit row and the
role's `api_permissions` rows, so a Keycloak failure (`502`) rolls the whole delete back.

**Startup:** `RoleBootstrap` makes sure `SUPER_ADMIN` exists and is flagged as a console + system role (an older bootstrap script made it
with no flags), without overwriting anything already set on it. `scripts/bootstrap-admin.sh` creates `SUPER_ADMIN` with the flags on a new
environment.

---

### 1.3 Menus — in Keycloak and in code, no table

The PRD's `menus` table (the catalog of console screens) and `role_menus` table (which role sees which screen) were created by V1,
extended by V4 (a `console` column and the four admin console tabs) and **dropped by V9** (improve/keycloak-menus). Today:

| What | Where |
|---|---|
| The pages, their key, label, path, icon and order | fixed in code: `MenuCatalog` here (served read-only by `GET /menus`) and each console's own list |
| Which pages a role may see | Keycloak: the role is a composite containing the client roles `menu-<key>` of its pages |
| What a person sees | the menu roles in their login token, `resource_access.<client>.roles` |
| Who changed what | `admin_audit_log`, action `ROLE_MENUS_UPDATED` with `{ menuKeys }` |

The pages (key → console, label, path, icon): `dashboard`, `facilities`, `compliance`, `deviations`, `patients`, `events`,
`ingestion` (console `INSIGHTS`, `cce-insights-ui`) and `admin-users`, `admin-roles`, `admin-protocols`
(console `ADMIN`, this console's own tabs; the `admin-menus` page V4 added was retired when the console's Menus tab was removed) — the full table is in [api-reference.md → Menus](api-reference.md#menus). The
PRD's `NAV`/`DETAIL` type and `parent_id` were never kept: a flat list, no nesting.

**Business rules** (`RoleService`, not database constraints): `SUPER_ADMIN` always holds every page (a page added in a release is
given to it at startup), and the Users and Roles tabs can only be held by `SUPER_ADMIN`. Deleting a role deletes its Keycloak
role and with it its menus.

---

### 1.5 Role assignments — in Keycloak, no table

Who holds which role is recorded only in Keycloak's role mappings, in the pocket `JWT_ROLES_CLAIM_PATH` names (realm roles, or client roles on one client); the PRD's `user_roles` table was dropped by V8. `PUT /users/:id/roles` diffs the requested set against Keycloak and assigns/removes only what changed (B-35). A person's console roles are the Keycloak roles flagged `cce_console_role` (§1.2); Keycloak's own (`default-roles-cce`, `offline_access`, …) and the older permission roles (`INSIGHTS_READ`, …) are ignored and never touched. "Who holds role X" (for `ROLE_IN_USE` and the last-`SUPER_ADMIN` guard) is asked of Keycloak.

---

### 1.6 `api_permissions` — Gateway Authorization Rules

One `(HTTP method, URI pattern)` rule a role may call. Hard control (architecture-overview.md §2):
`gateway-service` reads this table directly via R2DBC **when it starts and then every 15 s** (`PERMISSIONS_REFRESH_INTERVAL_MS`), and keeps the rules in memory (a changed rule
reaches every replica within that interval; a build without the refresh timer, [gateway-service PR #1](https://github.com/rahularakeri1/gateway-service/pull/1), only after its next restart). **This service does
not own this table's shape** — `gateway-service` does, via its own migration
(`DATABASE_PERMISSIONS_MIGRATION.md`). Columns below mirror that existing contract; do not add or
rename columns here without checking against it first (PRD §5 "Fixed constraints you cannot change").

**This table already exists in `ccedb.public` — this service's migration does not create it, only
reads/writes rows into it, same as `gateway-service` does.**

| Column | Type | Nullable | Default | Description |
|---|---|---|---|---|
| `id` | `BIGSERIAL` | No | — | Matches `gateway-service`'s existing `Long id` — the one odd one out among the tables here, kept intentionally rather than migrated to UUID (architecture-overview.md §9.1) |
| `permission_name` | `VARCHAR(255)` | No | — | The role's name (architecture-overview.md §3) — the role itself is a Keycloak role, created by this service |
| `http_method` | `VARCHAR(10)` | No | — | `GET` \| `POST` \| `PUT` \| `PATCH` \| `DELETE` |
| `uri_pattern` | `VARCHAR(512)` | No | — | Ant-style path pattern gateway-service matches against. This service requires it to start with `/` and contain no spaces |
| `description` | `TEXT` | Yes | — | — |
| `resource_category` | `VARCHAR(255)` | Yes | — | Shown as "category" in the Permissions tab (F-14) |
| `created_at` | `TIMESTAMP` (no time zone) | No | `now()` | Set by Hibernate (`@CreationTimestamp`) on rows this service inserts — an explicit NULL would otherwise bypass the column default |
| `updated_at` | `TIMESTAMP` (no time zone) | No | `now()` | Set by Hibernate (`@UpdateTimestamp`) for this service's writes. Auto-updated by trigger in gateway-service's existing migration — replicate the trigger here if this service becomes a co-writer |

**Constraints:**
- `PK`: `id`
- `UNIQUE`: `(permission_name, http_method, uri_pattern)` — matches `unique_permission_method_uri` in
  `gateway-service`'s existing migration. Do not diverge from this name/shape.

**Indexes:**
| Index | Columns | Purpose |
|---|---|---|
| `idx_permission_name` | `permission_name` | Existing in gateway-service's migration — fast lookup by role |
| `idx_resource_category` | `resource_category` | Existing in gateway-service's migration — grouping |

`PUT /roles/:id/permissions` replaces the full set for a role, then makes sure the role exists in Keycloak
(this service creates it itself; `gateway-service`'s sync is no longer called — B-42, B-43). A Keycloak
failure leaves the DB change in place and returns `502 KEYCLOAK_SYNC_FAILED` — see
[architecture-overview.md §7](architecture-overview.md#7-consistency-model). `gateway-service` re-reads this
table every 15 s ([gateway-service PR #1](https://github.com/rahularakeri1/gateway-service/pull/1)), so a changed rule reaches every replica within that interval; an older build loads it only at startup and needs a restart.

---

### 1.7 `admin_audit_log` — Append-Only Mutation Record

Who acted is a **snapshot** (V6, V7): the caller's Keycloak id and username are written into the row itself, so it stays true
when the person is later renamed, deactivated or removed. Rows older than V6 had their username backfilled from the
former `users` table and keep that table's old id in `actor_id`; their `actor_username` is what identifies them.

Every mutating endpoint writes exactly one row here (B-50). Append-only — no `UPDATE`, no delete, no
`updated_at` column.

| Column | Type | Nullable | Default | Description |
|---|---|---|---|---|
| `id` | `UUID` | No | `gen_random_uuid()` | Primary key |
| `actor_id` | `UUID` | No | — | The caller's Keycloak user id (the token's `sub`, B-12). No foreign key (V7). Rows older than V7 hold the id of the former `users` table |
| `actor_keycloak_id` | `VARCHAR(64)` | Yes | — | Snapshot: the caller's Keycloak id, written when the row is written inside a request (V6). Empty for rows written outside a request (a script) and for older rows |
| `actor_username` | `VARCHAR(100)` | Yes | — | Snapshot: the caller's username at that moment (V6), so the row stays true if the person is later renamed, deactivated or removed |
| `action` | `VARCHAR(50)` | No | — | See §2.2 |
| `entity_type` | `VARCHAR(50)` | No | — | e.g. `USER`, `ROLE`, `MENU` |
| `entity_id` | `VARCHAR` | No | — | id of the affected thing: a role or menu UUID, a console name for `MENU_ORDER_UPDATED`, and for every `USER_*` row the person's **Keycloak id**. `VARCHAR` so it can hold any of these without a cross-type column. For `USER_PROVISIONING_FAILED` rows (B-32) it is the id of the half-created Keycloak account (deleted again, so it may no longer exist) — always present, never `NULL`, since this row only exists once Keycloak created the account |
| `before` | `JSONB` | Yes | — | State before the mutation; `null` on create |
| `after` | `JSONB` | Yes | — | State after the mutation; `null` on delete/deactivate-only actions |
| `ip_address` | `VARCHAR(45)` | Yes | — | Caller IP (IPv6-safe width) |
| `created_at` | `TIMESTAMPTZ` | No | `now()` | — |

**Constraints:**
- `PK`: `id`

**Indexes:**
| Index | Columns | Purpose |
|---|---|---|
| `idx_admin_audit_log_entity` | `(entity_type, entity_id)` | "What happened to this row" — the only read path this release (manual SQL; no endpoint, see architecture-overview.md §9.5) |
| `idx_admin_audit_log_actor` | `actor_id` | "What did this user do" |
| `idx_admin_audit_log_created` | `created_at` | Time-range queries |

Partial-failure reconciliation also uses this table: when the Keycloak account was created but setting its attribute or assigning its
roles failed (B-32), the account is deleted again and a dedicated `USER_PROVISIONING_FAILED` row is written in its own transaction (see §2.2)
with `after = {keycloakId, username, email, reason}`; and when a Keycloak change to an existing person had to be reversed and the reversal
itself failed, a `USER_SYNC_FAILED` row says so. Both mean "look at this person in Keycloak".

---

## 2. Enum Values

### 2.1 User status (API field, from Keycloak)

There is no `status` column: the API's `status` is derived from Keycloak's `enabled` flag.

| Value | Description |
|---|---|
| `ACTIVE` | Normal state. Keycloak account enabled |
| `INACTIVE` | Deactivated — there is **no hard delete**, but it can be undone: `PATCH /users/:id/status` back to `ACTIVE` re-enables the account (B-34). Keycloak account disabled; its role mappings are kept for re-activation |

> **Simplified from the PRD.** Appendix B also lists a `LOCKED` value (as a `403 FORBIDDEN` cause), but
> no requirement describes what sets or clears it — `PATCH /users/:id/status` (B-34) only documents
> `ACTIVE`/`INACTIVE`. As written, `LOCKED` would be a dead end: nothing could ever recover a user from
> it. Narrowed to two values for this release; account lockout (after N failed logins, presumably
> `LOCKED`'s intent) is deferred as a feature needing its own spec — trigger condition, who/what clears
> it, Keycloak-driven vs. app-driven. Flagged to the PRD owner as a heads-up, not a blocking question.

### 2.2 `admin_audit_log.action`

Values named explicitly across the requirements (B-31 through B-44); treat as the minimum set, not
exhaustive — any future mutating endpoint needs its own value here.

| Value | Written by |
|---|---|
| `USER_CREATED` | `POST /users` (B-31) — `after` = `{userId, username, email, roles[], facilityScope}`, plus `"inviteEmailSent": false` added afterwards if the automatic invite email failed to send (non-fatal; see api-reference.md). Absent when the email went out. `entity_id` = the person's Keycloak id |
| `USER_PROVISIONING_FAILED` | `POST /users`, when Keycloak's account was created but setting its attribute or assigning its roles failed (B-32): the account is deleted again and this row is written in its own transaction. `entity_id` = the (deleted) Keycloak account's id. Not written when the account-creation call itself fails — nothing exists to reconcile (or, if the failure was ambiguous, see architecture-overview.md §7) |
| `USER_UPDATED` | `PUT /users/:id` |
| `USER_DEACTIVATED` | `PATCH /users/:id/status` → `INACTIVE` (B-34) |
| `USER_REACTIVATED` | `PATCH /users/:id/status` → `ACTIVE` (B-34) |
| `USER_ROLES_UPDATED` | `PUT /users/:id/roles` (B-35) |
| `USER_PASSWORD_RESET` | `POST /users/:id/reset-password` (B-36) — `after` = `{email}`; written only when the email was actually sent |
| `USER_SYNC_FAILED` | `PUT /users/:id`, `PATCH /users/:id/status`, `PUT /users/:id/roles` — when a Keycloak change had to be reversed and **the reversal itself failed**, so Keycloak may now differ from what was asked for that person. Own transaction, `entity_id` = the person's Keycloak id, `after` = `{operation, username, reason, note}`. A clean failure (reversal succeeded) writes nothing |
| `ROLE_CREATED` | `POST /roles` |
| `ROLE_UPDATED` | `PUT /roles/:id` |
| `ROLE_DELETED` | `DELETE /roles/:id` |
| `ROLE_MENUS_UPDATED` | `PUT /roles/:id/menus` (B-41). `before` / `after` are `{ menuKeys }` since the menus moved to Keycloak (improve/keycloak-menus); older rows have `{ menuIds }` (ids of the dropped `menus` table) |
| `ROLE_PERMISSIONS_UPDATED` | `PUT /roles/:id/permissions` (B-42) |
| `MENU_UPDATED` | Written by `PUT /menus/:id` (B-44) until the page list became fixed in code (improve/keycloak-menus phase 3); no longer produced. Likewise `MENU_CREATED` / `MENU_DELETED` from earlier releases. Old rows stay in the log |
| `MENU_ORDER_UPDATED` | Written by `PUT /menus/order` until phase 3; no longer produced. `entity_id` is the console (`INSIGHTS` / `ADMIN`); `before` / `after` are `{ console, menuIds }` in the old and new order |

---

## 3. Migrations

Applied in order to `ccedb`'s `public` schema, ledger `flyway_schema_history_admin`. A migration that has run is never edited
(Flyway checks each file's checksum), so older files may mention things a later one removed — the table below is the truth.

| Version | File | Covers |
|---|---|---|
| V1 | `V1__create_admin_service_schema.sql` | The PRD's six tables: `roles`, `menus`, `role_menus`, `admin_audit_log` (§1.2–1.4, §1.7) and `users`, `user_roles` (removed again by V8). Does **not** touch `api_permissions` — that table already exists (§1.6) |
| V2 | `V2__seed.sql` | (`menus`, `role_menus` below are dropped by V9.) The **7** real `cce-insights-ui` sidebar menus (§1.3 — Dashboard, Facilities, Compliance, Deviations, Patients, Events, Ingestion, matching `Sidebar.tsx`; the PRD's 12-menu NAV/DETAIL model is not used), the `SUPER_ADMIN` system role (§1.2) linked to all 7, and 7 bootstrap `api_permissions` rows (`permission_name = 'SUPER_ADMIN'`, category `Admin`: `GET /admin/v1/me`, `GET /admin/v1/me/menus` (that endpoint no longer exists, so the row is unused and harmless), and `GET/POST/PUT/PATCH/DELETE /admin/v1/**`) — inserted as rows into the existing table, not a schema change. Idempotent (`ON CONFLICT` / `WHERE NOT EXISTS`). Seeds **no named admin account** — the first `SUPER_ADMIN` is provisioned per environment by `scripts/bootstrap-admin.sh` (see [architecture-overview.md §9.4](architecture-overview.md#94-bootstrap-sequencing--no-concrete-owner-yet)) |
| V3 | `V3__users_system_flag.sql` | Added `users.is_system`. Gone with the table (V8); a system account is now the Keycloak attribute `cce_system` (§1.1) |
| V4 | `V4__console_menus.sql` | Adds `menus.console` (`VARCHAR(20) NOT NULL DEFAULT 'INSIGHTS'`, `CHECK` in `INSIGHTS`/`ADMIN`, indexed), seeds the four `ADMIN` menu entries and links them to `SUPER_ADMIN` (§1.3). The 7 existing menus take the default. Idempotent. |
| V5 | `V5__seed_super_admin_protocol_rows.sql` | `api_permissions` rows for `SUPER_ADMIN`: `GET` and `POST /v1/protocol/protocol-definitions/**` (category `Protocol`) — inserted into gateway's existing table, idempotent. Nothing else is seeded: **no `PROTOCOL_MANAGER` role** — other roles are made by a `SUPER_ADMIN`. The gateway reloads its rules within its refresh interval (15 s by default with [gateway-service PR #1](https://github.com/rahularakeri1/gateway-service/pull/1)); an older build needs a restart. `PUT`/`PATCH`/`DELETE` are deliberately not granted (this release has no edit or delete). |
| V6 | `V6__audit_actor_snapshot.sql` | `admin_audit_log.actor_keycloak_id`, `actor_username` (§1.7); backfilled `actor_username` from `users` |
| V7 | `V7__audit_actor_no_users_link.sql` | Drops the foreign key `admin_audit_log_actor_id_fkey`, so an audit row's actor is a Keycloak id, not a row of `users` |
| V8 | `V8__drop_users_tables.sql` | Drops `user_roles` and `users` (`IF EXISTS`): people and role assignments live only in Keycloak (§1.1, §1.5). On a new database V1 creates them and V8 removes them straight away |
| V9 | `V9__drop_menu_tables.sql` | Drops `role_menus` and `menus` (`IF EXISTS`): the menus live in Keycloak and in code (§1.3). **Run the phase-3 version, which copies `role_menus` into Keycloak at startup, once before this one** — see [deployment-guide.md](deployment-guide.md#moving-the-menus-into-keycloak-improvekeycloak-menus) |
| V10 | `V10__drop_roles_table.sql` | Drops `roles` (`IF EXISTS`): the console's roles live in Keycloak (§1.2). **Run the phase-6 version, which copies `roles` into Keycloak at startup, once before this one** — see [deployment-guide.md](deployment-guide.md#moving-the-roles-into-keycloak-improvekeycloak-menus-phase-6). After this, `admin_audit_log` is the only table this service owns |


`pgcrypto` must be enabled in V1 before any `gen_random_uuid()` default is used — check first whether
another service sharing `ccedb` has already enabled it.

**Confirmed when actually booted against the real local `ccedb`:** Flyway refuses to run against
`public` by default, since the schema already has every other service's tables in it and Flyway
can't tell those apart from an untracked version of its own history. `cce-protocol-service` and
`cce-matcher-service` already hit this and fixed it the same way — `baseline-on-migrate: true` with
`baseline-version: 0` (prod profiles flip it back to `false` once their own ledger is real). This
service's `application.yml` now does the same.

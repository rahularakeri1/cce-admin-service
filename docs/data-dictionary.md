# CCE Admin Service — Data Dictionary

Reference for the **four** tables this service owns — `roles`, `menus`, `role_menus`, `admin_audit_log` — plus
`api_permissions` (owned by `gateway-service`; this service reads and writes its rows but does not create it). It
describes what the migrations V1–V8 build today; the starting point was `CCE_Admin_Module_PRD.pdf` §4, §7 and
Appendix A/B, and every place this differs from the PRD is marked.

**Menus are moving to Keycloak** ([design-keycloak-menus.md](design-keycloak-menus.md), improve/keycloak-menus
phase 3). Which pages a role holds is now kept in Keycloak as composite roles, and the page list is fixed in code
(`MenuCatalog`). `menus` and `role_menus` (§1.3, §1.4) are still here but are read only once, by the startup copy into
Keycloak; nothing writes them any more, and phase 5 drops them.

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

## 1. Database Tables

### 1.1 People — in Keycloak, no table

A person is a Keycloak user in realm `cce`; this service keeps no copy (the PRD's `users` table was dropped by V8).
Where each piece of a person's data lives:

| Data (PRD `users` column) | Where it lives |
|---|---|
| `id` | the Keycloak user id (UUID) — the `id` in every API response and URL |
| `username`, `email`, `first_name`, `last_name` | Keycloak's built-in user fields (username and email are lower-case; the console never looks anyone up by email) |
| `status` | Keycloak's `enabled` (`ACTIVE` = enabled, `INACTIVE` = disabled) — see §2.1 |
| `facility_scope` | Keycloak attribute `facility_scope` (admin-only), also the token claim `facility_scope` through the realm's `cce-profile` scope. Stored and displayed only; not enforced |
| `is_system` | Keycloak attribute `cce_system` = `"true"` (admin-only; values `true`/`false` only), set by `scripts/bootstrap-admin.sh`. Read-only in the console: cannot be edited, deactivated or have its roles changed by anyone (`409 SYSTEM_USER_IMMUTABLE`); only password reset is allowed |
| `last_login_at` | dropped — the console records no logins. Replaced by the derived `attention` field (Keycloak attributes `cce_invite_sent_at` / `cce_reset_sent_at` plus the person's credentials; see api-reference.md) |
| `created_at` | Keycloak's `createdTimestamp` |
| `updated_at` | dropped (the audit log has the history) |

The Keycloak attributes `facility_scope`, `cce_system`, `cce_invite_sent_at`, `cce_reset_sent_at` must be declared in the realm's User profile (admin-only view/edit) — `scripts/setup-realm-attributes.py`; Keycloak refuses undeclared attributes.

Deactivation is still not a delete: the account is disabled and its role mappings are kept, so re-activating restores access without re-selecting roles (B-34).

---

### 1.2 `roles` — Named Access Bundles

A named grouping of access, e.g. `FACILITY_ADMIN`. `UPPER_SNAKE_CASE` by convention, enforced
client-side (F-12) **and server-side** (`^[A-Z][A-Z0-9]*(_[A-Z0-9]+)*$`, max 100 — single underscores
between words, starts with a letter) since `name` doubles as the Keycloak role name (a realm role, or a client role on `gateway-service`, per `JWT_ROLES_CLAIM_PATH`) and
`api_permissions.permission_name` (architecture-overview.md §3).

| Column | Type | Nullable | Default | Description |
|---|---|---|---|---|
| `id` | `UUID` | No | `gen_random_uuid()` | Primary key |
| `name` | `VARCHAR(100)` | No | — | Immutable after creation. Also the Keycloak realm role name and `api_permissions.permission_name` |
| `display_name` | `VARCHAR(150)` | No | — | Editable |
| `description` | `TEXT` | Yes | — | Editable |
| `is_system` | `BOOLEAN` | No | `false` | `true` for seeded roles (`SUPER_ADMIN`). Blocks rename/delete — `409 SYSTEM_ROLE_IMMUTABLE` (B-40) |
| `created_at` | `TIMESTAMPTZ` | No | `now()` | — |
| `updated_at` | `TIMESTAMPTZ` | No | `now()` | — |

**Constraints:**
- `PK`: `id`
- `UNIQUE`: `name` — violated → `409 DUPLICATE_ROLE_NAME` (B-40)

**Business rule, not a DB constraint:** delete is blocked with `409 ROLE_IN_USE` when Keycloak
reports people still holding the role, or `409 SYSTEM_ROLE_IMMUTABLE` when `is_system = true` — both checked in the
**service layer**, not via a foreign-key violation, so the error code is precise rather than a generic
constraint-violation 500 (B-40, "checked in service layer, not via FK error").

---

### 1.3 `menus` — Console Screen Catalog

> **Milestone 7 (V4).** `menus` has a `console` column (`INSIGHTS` or `ADMIN`) so the admin console's own tabs live in the same catalog as `cce-insights-ui`'s. V4 seeded four `ADMIN` entries — Users `/users`, Roles `/roles`, Menus `/menus`, Protocols `/protocols` (`menu_key` `admin-users`, `admin-roles`, `admin-menus`, `admin-protocols`) — and linked them all to `SUPER_ADMIN`; no other role gets any. `GET /me/menus` filters by `console` (default `INSIGHTS`). The Users, Roles and Menus `ADMIN` entries may only be assigned to `SUPER_ADMIN`, and `SUPER_ADMIN` must keep all four — both rules are enforced in code by `PUT /roles/:id/menus` (`409`), not by a database constraint.

One screen of `cce-insights-ui` (or a future console) that can appear as a sidebar link. A flat
catalog — no parent/child nesting.

> **Simplified from the PRD.** The PRD's `type` (`NAV`/`DETAIL`) and `parent_id` columns are dropped.
> They modeled sidebar-vs-drill-down screens as a tree, but that distinction isn't required by this
> module's stated goal (role-based sidebar visibility, PRD §2) or any of its six scenarios — and real
> UAT evidence shows at least one of the PRD's two intended `DETAIL` entries (`Protocol Analytics`)
> isn't an independently-routable screen at all (it's a dropdown-filtered view on the same `/compliance`
> page). Flagged to the PRD owner as a deviation from B-02/B-21/B-41/F-13, not a silent change.

| Column | Type | Nullable | Default | Description |
|---|---|---|---|---|
| `id` | `UUID` | No | `gen_random_uuid()` | Primary key |
| `menu_key` | `VARCHAR(100)` | No | — | Stable identifier, unique. Rows come from migrations; the API no longer creates them |
| `label` | `VARCHAR(150)` | No | — | Display text |
| `path` | `VARCHAR(255)` | No | — | Route path in the console |
| `icon` | `VARCHAR(100)` | Yes | — | Icon identifier (console-specific, e.g. a Heroicons outline name such as `ChartBarIcon`). Stored and returned by `GET /me/menus` / `GET /menus` for any console to draw. As of Milestone 9c (the `cce-admin-ui` icons PR) `cce-admin-ui` draws a curated set of Heroicons (sidebar, Menus table and form); since Milestone 10 `cce-insights-ui` draws it in its sidebar too (an unknown name draws a blank of the same size) |
| `console` | `VARCHAR(20)` | No | `'INSIGHTS'` | Which console shows it: `INSIGHTS` (`cce-insights-ui`) or `ADMIN` (this console's own tabs). `CHECK` constraint `ck_menus_console`. Added by V4 |
| `sort_order` | `INTEGER` | No | `0` | Position among the menus **of the same `console`**, ascending. `PUT /menus/order` (the Menus screen's drag-and-drop) renumbers a console to `1..n`; Equal values fall back to `label` |
| `is_active` | `BOOLEAN` | No | `true` | Inactive menus are excluded from `GET /me/menus` (B-21) |
| `created_at` | `TIMESTAMPTZ` | No | `now()` | — |
| `updated_at` | `TIMESTAMPTZ` | No | `now()` | — |

**Constraints:**
- `PK`: `id`
- `UNIQUE`: `menu_key`
- `CHECK` `ck_menus_console`: `console IN ('INSIGHTS', 'ADMIN')` (V4)

**Indexes:**
| Index | Columns | Purpose |
|---|---|---|
| `idx_menus_active` | `is_active` | Filtering inactive rows |
| `idx_menus_console` | `console` | Per-console menu lookups (V4) |

**No longer used by the API (improve/keycloak-menus phase 3).** The page list is fixed in code (`MenuCatalog`,
`GET /menus`), and nothing edits this table any more; it is read only by the one-time startup copy into Keycloak, which
maps `menu_key` to the menu role `menu-<menu_key>`. The rest of this section describes the table as it was used before.

The catalog was **edit-only** (Milestone 9 follow-up): the API had no create or delete, so rows are added only by a
migration, together with the page they point to. Deleting a row by hand still cascades to its `role_menus` rows
(`ON DELETE CASCADE`), but that is a database operation, not an API one. **Business rules, not database constraints**
(`MenuService`): a menu's `menu_key` never changes; the four `ADMIN` entries cannot be deactivated or have their `path`
changed (`409 ADMIN_MENU_PROTECTED`) — the admin console's own sidebar is built from them. Deactivating
(`is_active = false`) keeps the `role_menus` rows.

---

### 1.4 `role_menus` — Role → Menu Assignment

Soft control (architecture-overview.md §2): which menus a role's sidebar shows.

**Replaced by Keycloak composite roles (improve/keycloak-menus phase 3).** `PUT /roles/:id/menus` now writes the role's
menus into Keycloak (the role contains the client roles `menu-<key>`), and `GET /roles/:id/menus` and `GET /me/menus` read
them from there. At startup, the first time only — while `SUPER_ADMIN` holds no menu role in Keycloak yet — the service
copies each role's rows from this table into Keycloak (`MenuRoleProvisioner`). It never writes this table and never
copies again, so a later change made in the admin console is not overwritten. Phase 5 drops the table.

| Column | Type | Nullable | Default | Description |
|---|---|---|---|---|
| `role_id` | `UUID` | No | — | FK → `roles.id`, `ON DELETE CASCADE` |
| `menu_id` | `UUID` | No | — | FK → `menus.id`, `ON DELETE CASCADE` |
| `created_at` | `TIMESTAMPTZ` | No | `now()` | — |

**Constraints:**
- `PK`: `(role_id, menu_id)` — composite, prevents duplicate assignment

---

### 1.5 Role assignments — in Keycloak, no table

Who holds which role is recorded only in Keycloak's role mappings, in the pocket `JWT_ROLES_CLAIM_PATH` names (realm roles, or client roles on one client); the PRD's `user_roles` table was dropped by V8. `PUT /users/:id/roles` diffs the requested set against Keycloak and assigns/removes only what changed (B-35). A person's console roles are the Keycloak roles whose name is a row in `roles`; Keycloak's own (`default-roles-cce`, `offline_access`, …) and the older permission roles (`INSIGHTS_READ`, …) are ignored and never touched. "Who holds role X" (for `ROLE_IN_USE` and the last-`SUPER_ADMIN` guard) is asked of Keycloak.

---

### 1.6 `api_permissions` — Gateway Authorization Rules

One `(HTTP method, URI pattern)` rule a role may call. Hard control (architecture-overview.md §2):
`gateway-service` reads this table directly via R2DBC on every proxied request. **This service does
not own this table's shape** — `gateway-service` does, via its own migration
(`DATABASE_PERMISSIONS_MIGRATION.md`). Columns below mirror that existing contract; do not add or
rename columns here without checking against it first (PRD §5 "Fixed constraints you cannot change").

**This table already exists in `ccedb.public` — this service's migration does not create it, only
reads/writes rows into it, same as `gateway-service` does.**

| Column | Type | Nullable | Default | Description |
|---|---|---|---|---|
| `id` | `BIGSERIAL` | No | — | Matches `gateway-service`'s existing `Long id` — the one odd one out among the tables here, kept intentionally rather than migrated to UUID (architecture-overview.md §9.1) |
| `permission_name` | `VARCHAR(255)` | No | — | `= roles.name` (architecture-overview.md §3). The Keycloak role of the same name is created by this service |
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
[architecture-overview.md §7](architecture-overview.md#7-consistency-model). `gateway-service` loads this
table at startup, so a changed rule reaches it after its next restart.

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
| `ROLE_MENUS_UPDATED` | `PUT /roles/:id/menus` (B-41). `before` / `after` are `{ menuKeys }` since the menus moved to Keycloak (improve/keycloak-menus phase 3); older rows have `{ menuIds }` (ids of `menus` rows) |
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
| V2 | `V2__seed.sql` | The **7** real `cce-insights-ui` sidebar menus (§1.3 — Dashboard, Facilities, Compliance, Deviations, Patients, Events, Ingestion, matching `Sidebar.tsx`; the PRD's 12-menu NAV/DETAIL model is not used), the `SUPER_ADMIN` system role (§1.2) linked to all 7, and 7 bootstrap `api_permissions` rows (`permission_name = 'SUPER_ADMIN'`, category `Admin`: `GET /admin/v1/me`, `GET /admin/v1/me/menus`, and `GET/POST/PUT/PATCH/DELETE /admin/v1/**`) — inserted as rows into the existing table, not a schema change. Idempotent (`ON CONFLICT` / `WHERE NOT EXISTS`). Seeds **no named admin account** — the first `SUPER_ADMIN` is provisioned per environment by `scripts/bootstrap-admin.sh` (see [architecture-overview.md §9.4](architecture-overview.md#94-bootstrap-sequencing--no-concrete-owner-yet)) |
| V3 | `V3__users_system_flag.sql` | Added `users.is_system`. Gone with the table (V8); a system account is now the Keycloak attribute `cce_system` (§1.1) |
| V4 | `V4__console_menus.sql` | Adds `menus.console` (`VARCHAR(20) NOT NULL DEFAULT 'INSIGHTS'`, `CHECK` in `INSIGHTS`/`ADMIN`, indexed), seeds the four `ADMIN` menu entries and links them to `SUPER_ADMIN` (§1.3). The 7 existing menus take the default. Idempotent. |
| V5 | `V5__seed_super_admin_protocol_rows.sql` | `api_permissions` rows for `SUPER_ADMIN`: `GET` and `POST /v1/protocol/protocol-definitions/**` (category `Protocol`) — inserted into gateway's existing table, idempotent. Nothing else is seeded: **no `PROTOCOL_MANAGER` role** — other roles are made by a `SUPER_ADMIN`. Restart the gateway afterwards so it reloads its rules. `PUT`/`PATCH`/`DELETE` are deliberately not granted (this release has no edit or delete). |
| V6 | `V6__audit_actor_snapshot.sql` | `admin_audit_log.actor_keycloak_id`, `actor_username` (§1.7); backfilled `actor_username` from `users` |
| V7 | `V7__audit_actor_no_users_link.sql` | Drops the foreign key `admin_audit_log_actor_id_fkey`, so an audit row's actor is a Keycloak id, not a row of `users` |
| V8 | `V8__drop_users_tables.sql` | Drops `user_roles` and `users` (`IF EXISTS`): people and role assignments live only in Keycloak (§1.1, §1.5). On a new database V1 creates them and V8 removes them straight away |

`pgcrypto` must be enabled in V1 before any `gen_random_uuid()` default is used — check first whether
another service sharing `ccedb` has already enabled it.

**Confirmed when actually booted against the real local `ccedb`:** Flyway refuses to run against
`public` by default, since the schema already has every other service's tables in it and Flyway
can't tell those apart from an untracked version of its own history. `cce-protocol-service` and
`cce-matcher-service` already hit this and fixed it the same way — `baseline-on-migrate: true` with
`baseline-version: 0` (prod profiles flip it back to `false` once their own ledger is real). This
service's `application.yml` now does the same.

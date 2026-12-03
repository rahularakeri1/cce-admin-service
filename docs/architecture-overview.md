# Architecture & Design — Admin Service

> The access-control plane: who can sign in, what they can see, and what they can call — before any
> of that is checked on the hot path.

System-wide context — why the services are split, how they coordinate — lives in the
**cce-common-util** repository's
[Architecture Overview](../../cce-common-util/docs/architecture-overview.md). This document covers
only what is specific to this service. It is derived from `CCE_Admin_Module_PRD.pdf` (29 Oct 2026);
where this document and the PRD disagree, the PRD is the source of truth for contracts and behaviour
— raise it with the team rather than picking one silently.

**Status: built** (Milestones 1–11, the Keycloak-users change, [design-keycloak-users.md](design-keycloak-users.md), and the menus-and-roles-in-Keycloak change, [design-keycloak-menus.md](design-keycloak-menus.md)). This
document, the data dictionary and the API reference describe the running service.

---

## 1. Responsibility

`cce-admin-service` owns four things:

1. **Users** — the people who can sign in to a CCE console. They live **only in Keycloak** (account, enabled flag, role assignments, a few admin-only attributes); this service reads and writes them there and keeps no copy.
2. **Roles** — named bundles of access (`FACILITY_ADMIN`, `SUPER_ADMIN`, …), immutable by name once
   created.
3. **Menus** — which screens of `cce-insights-ui` and this console each role may see. The list of screens is fixed
   in code; which role sees which is kept in Keycloak as composite roles, so it travels in the login token
   (§9.13).
4. **API permissions** — the `(HTTP method, URI pattern)` rules `gateway-service` enforces per role.

It does not decide which roles may call which APIs: `gateway-service` already validates JWTs and checks
`api_permissions` on every proxied call, and this service is what lets an administrator *configure* that
table and the Keycloak accounts behind it through a UI, instead of hand-editing SQL and the Keycloak
console. Its own management endpoints additionally require `SUPER_ADMIN` (§9.9).

```
Platform administrator ──REST (cce-admin-ui)──> Admin Service ──> api_permissions
                                                             ──> Keycloak (accounts, roles, role → menus)
                                                             ──> admin_audit_log
```

## 2. Why two independent axes

A role's relationship to menus and to permissions are deliberately **not derived from each other**:

- **Role → Menu** is a soft control. It decides what `cce-insights-ui` renders in the sidebar. Get it
  wrong and a user sees a link to a screen whose API calls still fail — cosmetic, not a security
  issue.
- **Role → Permission** is a hard control. It decides what `gateway-service` will actually proxy.
  Get it wrong and a user either can't do their job, or can reach an API nobody intended them to.

Auto-deriving one from the other (e.g. "granting the Compliance menu implies the Compliance APIs")
would collapse a cosmetic mistake and a security mistake into the same edit, which is exactly what
this design avoids. Both are configured on the same Role Detail screen in `cce-admin-ui` so neither
is forgotten, but saving one never writes the other.

## 3. One identifier, three systems

A role's name is used **unchanged** in two other places: as the Keycloak role name (a realm role, or a client
role, per `JWT_ROLES_CLAIM_PATH`), and as `api_permissions.permission_name`. That is a single string doing three jobs, which is why:

- the name is immutable after creation — renaming it would silently orphan the Keycloak role and
  the permission rows that reference the old name.
- the create-role form must warn before submit, since there's no way to undo a bad name except
  deleting the role (blocked if it's in use) and starting over.

| Responsibility | Owner |
|---|---|
| Create/delete role **definitions** in Keycloak (realm or client roles, per `JWT_ROLES_CLAIM_PATH`) | `cce-admin-service` (gateway-service's sync endpoint is no longer called) |
| Create the Keycloak **user** account | `cce-admin-service` (Keycloak Admin REST API) |
| Assign/remove roles **on a user** | `cce-admin-service` |
| Password reset / required actions | `cce-admin-service` |

`cce-admin-service` creates and deletes the role definition in Keycloak itself, and writes the `api_permissions` rows
that gateway-service reads at startup and then every 15 s (an older build only at startup, see [gateway-service PR #1](https://github.com/rahularakeri1/gateway-service/pull/1)). It does **not** call gateway-service's sync endpoint any more: that endpoint
deletes every Keycloak role without `api_permissions` rows, including the ones this service creates
(see [design-keycloak-users.md](design-keycloak-users.md)).

## 4. System context

```mermaid
flowchart LR
    subgraph Browser
        AUI["cce-admin-ui<br/>React SPA :3002"]
        IUI["cce-insights-ui<br/>React SPA :3001"]
    end
    KC["Keycloak, realm cce<br/>users, roles, menu roles, tokens"]
    GW["gateway-service<br/>JWT + api_permissions"]
    AS["cce-admin-service<br/>Spring Boot :8085"]
    PG[("PostgreSQL ccedb<br/>public schema, shared<br/>admin_audit_log, api_permissions")]

    AUI -- "1. PKCE login" --> KC
    AUI -- "2. Bearer /admin/v1/**" --> GW
    IUI -- "PKCE login (menus ride in the token)" --> KC
    GW -- "3. proxy" --> AS
    AS -- "Keycloak Admin API as a service account:<br/>users, role assignments, roles,<br/>menu roles, invite and reset emails" --> KC
    AS -- "reads and writes<br/>admin_audit_log, api_permissions" --> PG
    GW -. "R2DBC reads api_permissions<br/>(at startup, then every 15 s)" .-> PG
```

**In Postgres** this service touches two tables: `admin_audit_log` (insert only, one row per change) and `api_permissions` (read, and replace a role's rows; `gateway-service` owns the table). Nothing else.

**In Keycloak** it calls the Admin REST API with its own service account (`client_credentials`, realm `cce`), never with the caller's token:

| What | Keycloak actions | Triggered by |
|---|---|---|
| Who is calling | read the user by the token's `sub` (enabled? attributes), read their role mappings | every `/admin/v1/**` request |
| List people | search users (up to 1000), list the members of each console role (up to 1000 each), read credentials for "needs attention" | `GET /users` |
| Read one person | read the user and their role mappings | `GET /users/:id` |
| Create a person | create the user, set `facility_scope` when given, assign roles, send the invite email (`VERIFY_EMAIL` + `UPDATE_PASSWORD`, 72 h link) and stamp `cce_invite_sent_at`; on a failed step delete the half-created user | `POST /users` |
| Edit a person | update first name, last name and email, set attributes | `PUT /users/:id` |
| Activate or deactivate | enable or disable the user, end their sessions (logout) on deactivate | `PATCH /users/:id/status` |
| Change a person's roles | add and remove role mappings, only the roles that changed | `PUT /users/:id/roles` |
| Reset a password | send the password-reset email, stamp `cce_reset_sent_at` | `POST /users/:id/reset-password` |
| List or read roles | list roles and keep those flagged `cce_console_role`, read one role and its attributes, ask who holds a role | `GET /roles`, delete guard, last-`SUPER_ADMIN` guard |
| Create, edit, delete a role | create the role with its `cce_*` attributes, update it, delete it (never any other role) | `POST`, `PUT`, `DELETE /roles`, Re-sync |
| Set a role's menus | read, add and remove the `menu-<key>` client roles on `cce-insights-ui` and `cce-admin-ui` as composites of the role | `GET`, `PUT /roles/:id/menus` |
| At startup | make sure `SUPER_ADMIN` exists and is flagged, create any missing `menu-<key>` roles and give `SUPER_ADMIN` every page | `RoleBootstrap`, `MenuRoleProvisioner` |

The service account needs the `realm-management` roles `view-users`, `manage-users`, `view-realm` and `manage-clients`, plus `manage-realm` when roles are realm roles (§9.8). Calls have a 5 s connect and 20 s read timeout; a failure is a `502 KEYCLOAK_SYNC_FAILED`.

Both consoles are peer Keycloak-authenticated SPAs behind the same `gateway-service`. Neither talks
to the database or to Keycloak's admin API directly. The gateway validates the JWT, checks the
caller's role against `api_permissions`, and proxies `/admin/v1/**` to this service — which
**re-validates the JWT itself** (defense in depth) and rejects tokens whose subject is no Keycloak user
or whose user is disabled.

**Corrected after reading `gateway-service`'s actual code, not just inferring from the table name:**
`gateway-service` does **not** query `api_permissions` on every request. `AuthorizationService`
checks an **in-memory cache** (`PermissionConfig`), populated once at startup
(`ApplicationReadyEvent`). The database is only read again when `POST
/api/permissions/sync-to-keycloak` runs — that call's first step reloads the *entire* cache from the
table before its second step pushes role definitions to Keycloak. This service does **not** call that endpoint: it creates
the role in Keycloak itself, and the gateway reloads its rules by itself (every 15 s on a build with the refresh timer, [gateway-service PR #1](https://github.com/rahularakeri1/gateway-service/pull/1); otherwise on restart).

**Fixed constraint — confirmed against the real dev instance, not just documented.**
`gateway-service` already reads a table named `api_permissions` via R2DBC, and that table lives in
**`ccedb`'s `public` schema** — the same database and schema every other CCE service already shares
(`protocol_definition`, `deviation`, `facility`, `matcher_event_log`, …). It is **not** a separate
`admin_service` database, despite that being what the PRD's diagram and `gateway-service`'s own
`DATABASE_PERMISSIONS_MIGRATION.md` describe — those describe gateway-service's bundled
default/local-dev convenience config, not the real UAT/prod topology (confirmed via the kustomize
overlays, which set `POSTGRES_DB=ccedb` for every service including `gateway-service`, and verified
directly against a live dev `ccedb` instance where `api_permissions` sits alongside every other
service's tables). See §9.1.

## 5. Request lifecycle (authenticated endpoints)

```mermaid
sequenceDiagram
    participant C as Console (admin-ui / insights-ui)
    participant GW as gateway-service
    participant AS as cce-admin-service
    participant DB as PostgreSQL
    participant KC as Keycloak

    C->>GW: Bearer <JWT>, /admin/v1/...
    GW->>GW: validate JWT (JWKS, iss, aud, exp)
    GW->>GW: role in JWT allowed for (method, path)? (rules from api_permissions, loaded at startup and refreshed every 15 s)
    alt not allowed
        GW-->>C: 403 (gateway-level)
    else allowed
        GW->>AS: proxy request, Bearer forwarded
        AS->>AS: re-validate JWT (JWKS signature, iss, exp) — B-10, aud is not checked (see below)
        AS->>KC: read the user by the token's sub: enabled? roles in the pocket — B-12
        alt no such Keycloak user, or disabled
            AS-->>C: 403 FORBIDDEN
        else not SUPER_ADMIN, and not /me or /health (Milestone 7)
            AS-->>C: 403 FORBIDDEN
        else
            AS->>DB: audit row, api_permissions rows (writes only)
            AS-->>C: response
        end
    end
```

`cce-admin-service` re-validating the JWT is deliberate redundancy, not a mistake to simplify away: a
caller who reaches this service by some path other than the gateway (misconfiguration, direct network
access) must still be rejected. See §10 for the network assumption this still depends on.

> **Known gap — token audience.** The PRD (B-10) asks this service to check `aud` as well. It does not: `JWT_AUDIENCE` is read from
> configuration but no code enforces it, so only the signature, the issuer and the expiry are checked. The gateway checks `aud`.
> Closing it is a small change (an audience validator on the JWT decoder); it has not been made.

## 6. Package layout

```
controller/   HTTP shape only — request/response DTOs, status codes, no business logic
service/      Business logic, transaction boundaries
repository/   Spring Data JPA
entity/       JPA entities
security/     JWT re-validation, role/claim resolution, current-user resolution
client/       Keycloak Admin client and the per-request identity lookup — side effects live here
audit/        admin_audit_log writes — the only place that inserts into admin_audit_log
config/       Spring configuration
```

Controllers only shape HTTP; every call to Keycloak goes through
`client/`, so it can be replaced in service-layer tests without a running Keycloak
([Milestone B3 note](#8-testability), PRD §10). `audit/` is likewise the only writer of `admin_audit_log` —
no service class inserts an audit row directly — so "did this mutation get audited" is a single-place
review rather than a per-endpoint one.

## 7. Consistency model

People and their roles live in one place, Keycloak, so there is nothing to reconcile between two copies. What can still go wrong is a **multi-step change in Keycloak** failing half-way, or a Keycloak call failing at all. This service does not retry automatically. See [flow-diagrams.md](flow-diagrams.md) for the exact sequencing of each mutation:

- **Creating a person (Flow 2):** the account is created, then its `facility_scope` attribute (when given) and roles; if either of those fails, the half-created account is **deleted again**, a `USER_PROVISIONING_FAILED` row is written (own transaction, `entity_id` = the account's Keycloak id) and the answer is `502`. Only then is `USER_CREATED` audited, and the invitation email is sent last — a failed email is a warning, not a failure. A failure of the account-creation call itself leaves no audit row; if it was **ambiguous** (a timeout), Keycloak may have created the account anyway — it simply shows up in the Users list, where an admin can use or remove it. This is an accepted residual risk.
- **Editing a person, changing status or roles (Milestone 6 flows):** each Keycloak change is paired with the call that undoes it (`KeycloakChangeSet`). A failing step reverses the ones already applied and the answer is `502`. The audit row is written only **after** every step succeeded, so a failed action leaves none. Only if a reversal itself fails is a `USER_SYNC_FAILED` row written (own transaction): Keycloak may now differ from what was asked.
- **Role → permission save (Flow 4):** the `api_permissions` rows and their audit row commit first and are **kept** whether or not the next step succeeds; that step re-saves the role's definition in Keycloak (`KeycloakRoleProvisioner`, one role, never deleting any other; the role already lives there since §9.14). A Keycloak failure is `502 KEYCLOAK_SYNC_FAILED` with the rows saved, and **Re-sync** retries it. gateway-service is not called; every gateway replica re-reads `api_permissions` on its own timer (default 15 s, [gateway-service PR #1](https://github.com/rahularakeri1/gateway-service/pull/1)), and an older build picks the rows up when it restarts.
- **Role create / update / delete (§9.14):** roles are Keycloak roles, so Keycloak is the first or last step, never a best-effort one. Create: Keycloak, then the audit row (removing the Keycloak role again if the audit write fails). Delete: `api_permissions` rows and the audit row, then the Keycloak role **last**, all in one transaction, so a Keycloak failure (`502`) rolls the rest back. A role is always a Keycloak role, so there is no "role not in Keycloak yet" state any more (`ROLE_NOT_SYNCED` is gone).
- There is **no database transaction held open across Keycloak calls**: the only database writes around them are audit rows.

This is a correctness requirement, not an operational nicety — the PRD frames this as a compliance
platform, so "who gave this person access, and when" must be answerable from `admin_audit_log` even when a
Keycloak call fails partway through.

## 8. Testability

Backend: integration tests run against the real local database (permissions, audit) with **Keycloak replaced by an in-memory fake** (`testsupport/FakeRealm`, `FakeKeycloak`, `FakeIdentityDirectory`): people, roles, attributes and enabled flags really change in memory, every call is recorded, and a test can make any call fail. So no test needs a running Keycloak; the real Keycloak path is covered by the end-to-end runner (`scripts/e2e/run_e2e.py`, [e2e-report.md](e2e-report.md)). Run the tests with `DATABASE_URL` pointing at the branch's own database (the default URL is the demo `ccedb`; Flyway would migrate it — V8 to V10 drop the old users, menus and roles tables) — see [developer-setup.md](developer-setup.md). Frontend: MSW-mocked API, forms tested through user input and submit, no network in unit tests.

## 9. Open architectural decisions

These are gaps in the PRD that affect this document and the data dictionary directly. They are
flagged here rather than silently resolved one way, per the PRD's own golden rule (§1 of the PRD).

### 9.1 Schema target and `api_permissions.id` type — resolved

Two decisions, confirmed together:

**Database/schema target: `ccedb`, `public` schema — not a separate `admin_service` database.**
Verified directly against a live dev `ccedb` instance: `api_permissions` already sits there, in
`public`, alongside `protocol_definition`, `deviation`, `facility`, `matcher_event_log`, and every
other service's tables — each with its own `flyway_schema_history_<service>` ledger (e.g.
`flyway_schema_history_protocol`, `_compliance`, `_scheduler`). This service's only table
(`admin_audit_log`) follows the same convention: it
lives in `ccedb`'s `public` schema, with its own `flyway_schema_history_admin` ledger — **not** a
new database, and not a dedicated schema either, since no other service in this platform namespaces
its tables that way.

**`api_permissions.id` stays `BIGSERIAL`/`Long`.** `gateway-service`'s existing entity
(`gateway-service/src/main/java/.../model/ApiPermission.java`) declares `@Id private Long id` against
a `BIGSERIAL` column, and it already owns the R2DBC read path for this table in the real, shared
`ccedb.public.api_permissions`. The PRD's requirement B-01 describes UUID PKs across all seven
tables; this service's migration followed that for the six tables it created (five are gone now, §3 of the data dictionary), and leaves
`api_permissions`'s existing `BIGSERIAL` `id` untouched — it is the one odd one out,
called out explicitly rather than hidden. This service's migration does **not** `CREATE TABLE
api_permissions` at all — the table already exists with real rows. Any DDL this service ever needs
against that table (e.g. adding a column) must be written as an `ALTER TABLE ... IF NOT EXISTS` against
the existing table, the same way `gateway-service`'s own seed script treats it
(`CREATE TABLE IF NOT EXISTS public.api_permissions`), and should be coordinated with whoever owns
`gateway-service` first — it is a live table a second service is now also writing to.

### 9.2 Role claim path — confirm before Keycloak provisioning

> **Decided and built:** this service reads the same `JWT_ROLES_CLAIM_PATH` as gateway-service and creates/assigns roles in that pocket (realm roles locally, client roles on `gateway-service` in UAT/production). See [design-keycloak-users.md](design-keycloak-users.md).

`gateway-service`'s own default (`application.yml`) reads roles from `realm_access.roles` (a realm
role), matching the PRD's `JWT_ROLES_CLAIM_PATH` default and its whole "Role = realm role" model. The
CCE Rwanda production handover, however, documents gateway authorization as reading
`resource_access.gateway-service.roles` (a *client* role) in that deployment. Both are possible via
the `JWT_ROLES_CLAIM_PATH` env override — but it changes whether this service should be assigning
**realm** roles or a **client** role on `gateway-service` when it provisions a user in Keycloak.
Confirm the actual configured claim path for the realm this service will run against before writing
the Keycloak client in `client/` (B-11, B-20).

### 9.3 Role taxonomy coexistence — needs a migration plan

The platform already has flat, single-purpose realm roles granted directly in Keycloak today
(`INSIGHTS_READ`, `REPORT_READ`, `COLLECTOR_EVENTS_WRITE`, …). This service introduces a second,
coarser model — personas (`FACILITY_ADMIN`, …) that bundle menus and permissions. The PRD does not
say whether personas replace today's direct grants or sit alongside them. If a user today has only
`INSIGHTS_READ` granted by hand, and no persona's permission set is backfilled to cover the same API
pattern after this service goes live, that user loses dashboard access on cutover with no error
visible until they next try to use it. Worth a short migration note before go-live: enumerate today's
directly-granted roles, and decide which persona (if any) absorbs each one.

### 9.4 Bootstrap sequencing — no concrete owner yet

Two bootstrap problems are listed as risks in the PRD (§12) without an owner:

- **First `SUPER_ADMIN`.** Must exist in Keycloak (the only place people live), with `api_permissions` rows covering
  `/admin/v1/**`, before anyone can use `cce-admin-ui` at all. This can't be created through the UI
  it gates — it has to be seeded (Flyway `V2__seed.sql`, per milestone B1/B2) or provisioned by a
  one-off script per environment.
- **Every console user's `GET /admin/v1/me` permission row** (the admin console calls it for the signed-in person's roles).
  Menus need no row any more: they come from the login token (§9.13). This should be seeded alongside the `SUPER_ADMIN`
  bootstrap, not left to be discovered per environment.

**Resolved (Milestone 2):** both are handled by a split, matching `cce-insights-service`'s
`onboard-insights-user.sh` pattern.

- **Migration-seeded (`V2__seed.sql`)** — the `SUPER_ADMIN` role, (the 7 menus and their `role_menus` links — dropped again by V9;
  the menus now live in Keycloak, §9.13), and the `api_permissions` rows (including the exact `GET /admin/v1/me` and
  `GET /admin/v1/me/menus` rows; the second is no longer used). Reference data, identical in every environment, no personal data.
- **Per-environment script (`scripts/bootstrap-admin.sh [email]`)** — the first `SUPER_ADMIN`
  *account*: creates the `SUPER_ADMIN` role in Keycloak if it is missing (in the pocket `JWT_ROLES_CLAIM_PATH` names), assigns it to an
  existing Keycloak user, enables the user and sets the Keycloak attribute `cce_system=true` so the console treats it as a read-only system account (Milestone 6: otherwise any other
  admin could lock the platform's own admin out). It only talks to Keycloak — no database rows. Needs the realm attributes from `scripts/setup-realm-attributes.py`. Idempotent, so it is also the recovery tool. A named
  admin never lives in a migration.

### 9.5 Deferred for a future release

Noted so they aren't re-litigated per the PRD's explicit scope cut (§2 "Out of scope"), and because
they came up during this review:

- **Audit log viewer.** `admin_audit_log` is written but has no read endpoint or screen this release.
  "Who gave this user access, and when" is answerable only via direct SQL until one exists.
- **Read-only "Auditor" persona.** Right now the only two admin-service personas are `SUPER_ADMIN`
  (full write) and console users (no admin-service access at all) — nothing lets someone review "who
  has access to what" without being able to change it. Pairs naturally with the audit log viewer
  above; deliberately **not** added to this release's scope.
- **Facility-scoped enforcement.** The facility scope (Keycloak attribute `facility_scope`, also a token claim) is stored and displayed only; nothing
  enforces it yet.

### 9.6 Authorization is enforced at the gateway, not in this service

> **Superseded by Milestone 7 (built)** — the service now enforces roles itself (everything but `/me` and health needs `SUPER_ADMIN`, on the roles Keycloak holds for the caller); see [§9.9](#99-milestones-78--role-aware-console-and-protocol-management). What follows describes the behaviour **before** Milestone 7 and is kept for the reasoning; the gateway rows are still the first layer.

Every `/admin/v1/**` endpoint in this service requires a valid JWT and a local `ACTIVE` user — nothing
more. *Which role may call which endpoint* is enforced by `gateway-service` against `api_permissions`
(the `SUPER_ADMIN` rows seeded by `V2__seed.sql`), by design (§3). Consequences to know about:

- Locally, `cce-admin-ui`'s Vite proxy talks to this service directly (`localhost:8085`), bypassing
  the gateway, so **any `ACTIVE` local user can currently create/delete roles** in that setup.
- Behind the gateway in a real environment, a caller without the `SUPER_ADMIN` realm role is stopped
  before reaching this service.
- A service-level `SUPER_ADMIN` check would be defence in depth, but it is not specified by the PRD
  and would make this service a second source of truth for permissions. Superseded by Milestone 7.

### 9.7 gateway-service's sync endpoint is unauthenticated — verified, not assumed

> **No longer relevant to this service:** it does not call the sync; role definitions are written by this service. gateway-service's sync endpoint stays but is unused, and permission changes reach every replica within the gateway's refresh interval (default 15 s, [gateway-service PR #1](https://github.com/rahularakeri1/gateway-service/pull/1); an older build needs a restart). See [design-keycloak-users.md](design-keycloak-users.md).

`JwtValidationFilter` is attached only to the proxied `/admin/**` route in gateway's configuration;
`/api/permissions/**` is a controller on the gateway application itself and is **not** behind it.
Verified against a running gateway (Milestone 4): `POST /api/permissions/sync-to-keycloak` and
`GET /api/permissions/keycloak/test-connection` answer `200` with no `Authorization` header.

- **Consequence for this service:** `GatewaySyncClient` sends no token and no extra gateway
  permission rows are needed (an earlier plan to forward the caller's JWT and seed one was dropped).
- **Consequence for operations:** anything that can reach gateway's port can trigger a global
  Keycloak reconcile, including deleting realm roles. Keep `/api/permissions/**` off any public
  ingress (network policy or ingress rules) — that is the only protection today.
- Not changed here: `gateway-service` belongs to another team. Raise it with them.

### 9.8 How this service signs in to Keycloak's Admin API, and the email it triggers

Two modes, chosen by `KEYCLOAK_ADMIN_CLIENT_SECRET` (see `application.yml`):

- **Secret set → `client_credentials`** as a service-account client in the target realm (`cce`). Use this
  in every real environment, with a client that has only the `realm-management` roles it needs: `view-users`, `manage-users`, `view-realm`, `manage-clients`, plus **`manage-realm`** when roles are realm roles (client roles on `gateway-service` need `manage-clients` instead — see [design-keycloak-users.md §10](design-keycloak-users.md)). The client does not exist in `cce-realm.json` yet (see developer-setup.md).
- **No secret → password grant** as `KEYCLOAK_ADMIN_USERNAME` in `KEYCLOAK_ADMIN_REALM` (default
  `master`, user `admin`/`admin`). Local development only — it is the Keycloak super-admin.

HTTP timeouts are explicit (5 s connect, 20 s read): every request now reads Keycloak (the signed-in caller), so a hung Keycloak must turn into a `502`, not a stuck request.

The invitation email is sent by **Keycloak**, not this service, so the realm needs working SMTP. A realm
without it fails every send; creation still succeeds with a `warnings` entry. `scripts/setup-local-mail.sh`
wires the local realm to a Mailpit container (web UI `http://localhost:8025`) for development.

> **Milestone 7:** in the `prod` Spring profile the service **refuses to start** unless
> `KEYCLOAK_ADMIN_CLIENT_SECRET` is set — the password fallback is not allowed there, so it can never
> silently run on the default `admin`/`admin`. Local development (no `prod` profile) is unchanged. Production
> prerequisite: a service-account client in the production `cce` realm with the user and role management
> rights it needs (a Keycloak admin task). The production realm already has SMTP (see §9.10).

### 9.9 Milestones 7–8 — role-aware console and protocol management

> **Milestone 7 (decisions 4–7: console menus, service authorization, tab rules, startup check) and Milestone 8
> (decisions 1–3: the Protocols page and its gateway rows) are built.**

**Why.** Protocol definitions are loaded today with `curl` against `cce-protocol-service`; there is no
screen and no restriction beyond the gateway. Loading or retiring one changes clinical matching, so it
must be limited to the people meant to do it, and a `SUPER_ADMIN` must be able to hand that access to
others. The PRD covers users, roles, menus and permissions only — **this is a deliberate scope addition**.

**Decisions** (agreed 2026-11-25/26; this replaces an earlier draft that proxied protocols through this
service and seeded a `PROTOCOL_MANAGER` role)

1. **This service does not proxy protocols.** The admin UI calls `cce-protocol-service`'s existing API
   (`/v1/protocol/protocol-definitions`) **through the gateway**, with the user's own token. The gateway
   route `/v1/protocol/**` and its permission rows are the only gate. `cce-protocol-service` is **not
   changed**: it keeps the platform convention of trusting the gateway (no token check, no audit table).
2. **No seeded `PROTOCOL_MANAGER` role.** `SUPER_ADMIN` gets the Protocols tab and the gateway rows from
   migrations. Any other role is made by a `SUPER_ADMIN` with the existing screens (see the checklist below).
3. **v1 = list, view, upload, retire.** Not delete, not rebuild-index, not action definitions.
4. **The admin console's tabs become menu entries.** the catalog's `console` field (the `menus.console` column before V9) distinguishes `INSIGHTS` from `ADMIN`
   entries (Users, Roles, Menus, Protocols); `cce-admin-ui` builds its sidebar from
   its login token (originally from `GET /me/menus?console=ADMIN`, removed in §9.13). **This reverses the earlier F-03 decision** that the admin sidebar is
   static: a link a user can't use is no longer shown. Menus stay the *soft* control; permission rows and
   the checks below stay the *hard* one.
5. **Authorization in this service**, closing §9.6:

| Endpoints | Required |
|---|---|
| `/admin/v1/health`, Swagger | none |
| `/admin/v1/me` | any signed-in user enabled in Keycloak |
| everything else under `/admin/v1/**` (users, roles, menus, permissions) | `SUPER_ADMIN` |

   The check reads the roles **Keycloak holds for the caller** (read on every request), not the token's role claim. Two reasons:
   the sidebar uses the same roles, so what a person *sees* and what they *may do* can never
   disagree for the few minutes a token takes to refresh; and it does not depend on which claim path the
   production gateway reads (open question Q3). The gateway still checks the token and its permission rows
   in front, as a second layer. Because the check is in this service, a limited user is refused even where
   the gateway is bypassed (the local setup).
6. **Tab rules.** `SUPER_ADMIN`'s four admin tabs cannot be removed (409), so nobody can lock themselves
   out. The **Users, Roles and Menus** tabs can only belong to `SUPER_ADMIN` — the server refuses them on
   any other role (409) and the UI greys them out — because every call behind them is `SUPER_ADMIN`-only.
   The **Protocols** tab and the insights tabs can be given to any role.
7. **Startup safety.** In the `prod` profile this service refuses to start unless
   `KEYCLOAK_ADMIN_CLIENT_SECRET` is set (a service-account client in realm `cce`); the `admin`/`admin`
   password fallback is allowed only outside `prod`. See §9.8.
8. **Only a `SUPER_ADMIN` grants access:** a protocol manager never sees Users or Roles.

**How a protocol upload flows** — this service is not involved:

```mermaid
sequenceDiagram
    participant U as Admin UI (browser)
    participant G as gateway-service
    participant P as cce-protocol-service
    U->>G: POST /v1/protocol/protocol-definitions {planDefinitionJson} + token
    G->>G: token valid? a permission row for this role allows POST here? (else 401/403)
    G->>P: forward the request
    alt valid PlanDefinition, new (url, version)
        P-->>G: 201 stored definition
        G-->>U: 201
    else rejected (blank, not a PlanDefinition, already loaded)
        P-->>G: 400/422 with a reason
        G-->>U: shown inline
    else protocol service down
        G-->>U: 502/503 — shown as "unavailable, nothing was uploaded"
    end
```

**What makes a role able to manage protocols** — a `SUPER_ADMIN` does this once per role, with the existing
Roles screens:

1. Create the role (any name).
2. **Menus tab:** tick **Protocols**.
3. **Permissions tab:** add three rows —
   `GET /admin/v1/me` (without it the gateway blocks the console's profile call for that role in a gateway-fronted
   environment; the local dev server skips the gateway, so the omission only shows up in production) and `GET`, `POST /v1/protocol/protocol-definitions/**` (retire is a
   `POST`, so it is covered). Saving creates the role in Keycloak; the gateway re-reads the rows within its refresh interval (15 s by default on a build with [gateway-service PR #1](https://github.com/rahularakeri1/gateway-service/pull/1); otherwise after its next restart).
4. Map the role to users.

A role with the tab but not the protocol rows sees the tab and gets an inline "your role isn't allowed";
a role with the rows but not the tab is allowed but never sees the page. The two are independent, as the
PRD intends (menus = what you see, permission rows = what you may do).

**Local development.** Run `cce-protocol-service` on port **8091** (its default 8090 collides with the local
gateway); `scripts/run-gateway-local.sh` adds a gateway route for `/v1/protocol/**` to it; `cce-admin-ui`'s
dev server forwards `/v1/protocol` to the gateway (8090). After the V5 seed (SUPER_ADMIN's protocol rows) the gateway
reloads its rules within its refresh interval (15 s by default with [gateway-service PR #1](https://github.com/rahularakeri1/gateway-service/pull/1); an older build needs a restart).

### 9.10 Open questions (recorded, not decided, not built in Milestones 7–8)

> Q3 is answered by following `JWT_ROLES_CLAIM_PATH`; Q4 is gone because people are read from Keycloak (this service keeps no copy of them). See [design-keycloak-users.md](design-keycloak-users.md).

| # | Question | Notes |
|---|---|---|
| Q1 | **Protocol audit** — who uploaded or retired what, and where it is stored: the shared `admin_audit_log` (needs a nullable actor and a start-up-order answer), a table inside `cce-protocol-service`, or elsewhere. | Until decided, only the protocol service's application log records it. The gateway already forwards `X-User-Name` after validating the token. |
| Q2 | **Token check in the protocol service, and a network policy** so only the gateway can call it. | Today no CCE backend except the gateway and this service checks a token, and any pod in the cluster's namespace can call the protocol service directly. Platform convention for now. |
| Q3 | **Production role claim path.** The production gateway reads `resource_access.gateway-service.roles` (client roles); *Answered: this service creates and assigns roles in the pocket `JWT_ROLES_CLAIM_PATH` names.* | Confirmed by the production handover and the Kubernetes config. Resolve before go-live; Milestone 11 (End-to-End) should include a run in client-role mode. This service's own role check does not depend on it, but the gateway layer does. **Milestone 11 ran it ([e2e-report.md](e2e-report.md)):** with the deployed claim path a console-created user is refused at the gateway (403) until the same role also exists as a client role on `gateway-service` and is mapped to them; still to be checked on the real UAT/production gateway. |
| Q4 | **Existing production users.** People onboarded by `onboard-insights-user.sh` exist only in Keycloak. | **Gone:** the Users list is Keycloak, so they appear at once (creating one with the same email still answers "already in use", from Keycloak). |
| Q5 | **Kubernetes.** The deployment files have no admin-service route or ingress, and the gateway's built-in `/admin/**` route may be overwritten by the numbered route environment variables. | Checked in Milestone 11. |
| Q6 | **Can a retired protocol be un-retired?** The protocol API shows no such call. | Confirm when building the Retire button. |

*Resolved:* production email. The handover states SMTP (Office 365, sender `CCERwanda@medtroniclabs.org`) is
already configured on the `cce` realm in production and UAT, with 72-hour links — the same as this service
requests. Only the mailbox credentials need to stay valid.

### 9.11 Milestone 10 — role-aware Insights sidebar

> **Built, then changed.** The code is in the `cce-insights-ui` repository. Milestone 10 first drew the sidebar from
> `GET /admin/v1/me/menus`; since improve/keycloak-menus (§9.13) it draws it from the login token instead.

`cce-insights-ui` is a consumer of the menus, so what an admin ticks on a role's Menus tab decides what Insights shows:

1. The user signs in to Insights through Keycloak (the login already exists; it is off only in local development).
2. The access token carries the person's menu roles (`resource_access.cce-insights-ui.roles`, `menu-<key>`), because their console roles contain them (§9.13). Insights keeps no call to this service for menus.
3. The sidebar is drawn from those keys (fixed labels, icons and order in Insights' code) and a page the user has no menu for redirects to their first allowed one. This is the *soft* control: the data endpoints behind Insights are still protected by gateway permission rows.

**What this relies on, and where it can go wrong**
- The caller must be an enabled Keycloak user. People onboarded outside this console are fine: they get the menus of the console roles Keycloak gives them (none → "No access").
- A menu change reaches the sidebar at the token's next refresh (about 5 minutes with the 300 s access token, immediately when the tab regains focus or after signing in again). The gateway, which guards the data calls, uses the same token, so the sidebar and what the person may call never disagree.
- Menu paths in the fixed list are the paths Insights routes on.

### 9.12 Keycloak is the source of truth for people (improve/keycloak-users)

**Done (phases 3–6, in `demo-client`).** Phase 6 retired the local copy: `last_login_at` and the email-based lookup are gone from the code, and Flyway V8 drops the old `users` / `user_roles` tables. Phase 5 — `facility_scope` and the invite/reset send times are Keycloak attributes (the claim `facility_scope` is on the access token via a realm mapper), the Users screens get `attention` from Keycloak, and audit rows keep an actor snapshot (V6; V7 drops the link to `users`). Phase 4 — role definitions are created/removed in Keycloak by this service (`KeycloakRoleProvisioner`), roles are assigned in the pocket `JWT_ROLES_CLAIM_PATH` names, and the gateway-sync client is gone (gateway-service untouched). Phase 3 — who the caller is, whether they are enabled and their roles are read from Keycloak on every request (`IdentityDirectory`, `RolePocket`); `/me` uses those roles (`/me/menus` was removed later, §9.13).

Keycloak holds people, their enabled flag, their role assignments and a few admin-only attributes
(`facility_scope` — also on the access token —, `cce_system`, invite/reset dates). This service keeps only `api_permissions` rows and the audit log (actor stored as a snapshot); role details and menus moved
to Keycloak too (§9.13, §9.14). Every check reads
Keycloak directly on each request, so changes apply on the next click. permission changes reach every gateway replica within its refresh interval (15 s by default with [gateway-service PR #1](https://github.com/rahularakeri1/gateway-service/pull/1); an older build needs a restart). Full design, field mapping, phases and the PRD deviation:
[design-keycloak-users.md](design-keycloak-users.md).

### 9.13 Menus come from the login token (improve/keycloak-menus)

**Merged into `demo-client` on 2026-12-03 (admin-service PRs #30–#34, which also hold the phases of §9.14).** Which pages a role may see moved from the
`role_menus` / `menus` tables into Keycloak, and Flyway V9 drops both tables; full design, behaviour changes and phases:
[design-keycloak-menus.md](design-keycloak-menus.md).

- The page list is fixed in code (`MenuCatalog`: key, console, label, path, icon, order); `GET /menus` is read-only. Each console keeps its own copy of label, icon and order.
- Each page is a Keycloak client role `menu-<key>` on its console's client (`cce-insights-ui`, `cce-admin-ui`). A console role **contains** the menu roles of its pages (a composite role), so Keycloak puts them in the token of everyone holding it (`resource_access.<client>.roles`).
- `PUT /roles/:id/menus` (menu keys) adds/removes those composites, each paired with its reversal (`MenuRoles`); `GET /roles/:id/menus` reads them. There is no `GET /me/menus` any more.
- At startup `MenuRoleProvisioner` creates missing menu roles and gives `SUPER_ADMIN` every page (best effort; a failure is logged and retried at the next start). The one-time copy of `role_menus` into Keycloak was done by the phase-3 version, which must run once before V9 ([deployment-guide.md](deployment-guide.md#moving-the-menus-into-keycloak-improvekeycloak-menus)).
- The access token lifespan is meant to be 300 s (it was 12 h). New realms get 300 s from the seed (`deploy-scripts`, `cce-realm.json`) and the test clients use it; **an existing realm keeps its value until someone changes it** — the local demo realm is still at 12 h (deployment-guide, step 1). At 300 s a change reaches a token within about 5 minutes and the gateway stops trusting a removed role or disabled account just as fast; at 12 h a console still picks up a menu change when its tab regains focus (that forces a token renewal), but the gateway keeps trusting an old token until it expires.

### 9.14 Roles live in Keycloak (improve/keycloak-menus phases 6–7)

**Merged into `demo-client` on 2026-12-03 (admin-service PRs #33 and #34; branches `improve/keycloak-menus-06-roles-in-keycloak` and `…-07-drop-roles-table`).** The console's roles
moved out of the `roles` table into Keycloak itself; phase 6 copied the table at startup, phase 7 (Flyway V10) drops it. Design and decisions:
[design-keycloak-menus.md](design-keycloak-menus.md); field mapping: [data-dictionary.md §1.2](data-dictionary.md).

- A console role is a Keycloak role (in the pocket `JWT_ROLES_CLAIM_PATH` names) with the attribute `cce_console_role=true`. Its id is the Keycloak role id; the display name, long description, system flag and times are attributes (`cce_display_name`, `cce_description`, `cce_system`, `cce_created_at`, `cce_updated_at`). Keycloak's own description field is kept equal to the display name on create/update but never read back, because gateway-service's permission sync writes its own text there. Keycloak's own roles and roles made by hand carry no flag and are ignored (but their names count as taken).
- `RoleDirectory` is the only code that reads and writes them (through `KeycloakGateway.listRoles/findRole/saveRole`). There is no cache: every read asks Keycloak, like the other per-request checks, so a role changed in Keycloak shows up on the next click.
- At startup `RoleBootstrap` makes sure `SUPER_ADMIN` exists as a flagged system role (nothing already set on it is overwritten). It runs before `MenuRoleProvisioner`, which needs `SUPER_ADMIN`. Both are best effort and retried at the next start. `scripts/bootstrap-admin.sh` creates `SUPER_ADMIN` with the flags. The one-time copy of the old table into Keycloak was done by the phase-6 build, which must run once before V10 ([deployment-guide.md](deployment-guide.md#moving-the-roles-into-keycloak-improvekeycloak-menus-phase-6)).
- Cost: the role list and the per-request role checks are Keycloak calls instead of database reads — about one more call per request (one Keycloak admin call measured ~5 ms locally; the role-listing call itself and a deployed Keycloak were not measured) — and a Keycloak outage now stops role create/update/delete (`502`) as it already stopped user changes. The `api_permissions` rows stay in the database: gateway-service reads them.
- With this, only `admin_audit_log` and `api_permissions` remain as database tables.

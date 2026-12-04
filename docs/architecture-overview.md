# Architecture & Design — Admin Service

> The access-control plane: who can sign in, what they can see, and what they can call — before any
> of that is checked on the hot path.

System-wide context — why the services are split, how they coordinate — lives in the
**cce-common-util** repository's
[Architecture Overview](../../cce-common-util/docs/architecture-overview.md). This document covers
only what is specific to this service and describes the service as it runs today. For background on
the original requirements, see `CCE_Admin_Module_PRD.pdf` (29 Oct 2026); where this service deliberately
differs from it, the design docs say so ([design-keycloak-users.md §9](design-keycloak-users.md#9-deviation-from-the-prd-cce_admin_module_prdpdf)).

Related: [design-keycloak-users.md](design-keycloak-users.md) (people in Keycloak),
[design-keycloak-menus.md](design-keycloak-menus.md) (menus and roles in Keycloak),
[data-dictionary.md](data-dictionary.md) (the two database tables), [api-reference.md](api-reference.md).

**At a glance:** Spring Boot 3.3.5, Java 21, port 8085, base path `/admin/v1`, 21 operations over 14 paths
(users 7, roles 10, `/me` + `/menus` + `/dashboard` + `/health` 4).

## Contents

- [1. Responsibility](#1-responsibility)
- [2. Why two independent axes](#2-why-two-independent-axes)
- [3. One identifier, three systems](#3-one-identifier-three-systems)
- [4. System context](#4-system-context)
- [5. Request lifecycle (authenticated endpoints)](#5-request-lifecycle-authenticated-endpoints)
- [6. Package layout](#6-package-layout)
- [7. Consistency model](#7-consistency-model)
- [8. Testability](#8-testability)
- [9. Design decisions and open questions](#9-design-decisions-and-open-questions)
- [10. Network assumption](#10-network-assumption)

---

## 1. Responsibility

`cce-admin-service` owns five things:

1. **Users** — the people who can sign in to a CCE console. They live **only in Keycloak** (account, enabled flag, role assignments, a few admin-only attributes). This service reads and writes them there and keeps no copy.
2. **Roles** — named bundles of access (`FACILITY_ADMIN`, `SUPER_ADMIN`, …), immutable by name once
   created. They are Keycloak roles too (§9.14).
3. **Menus** — which screens of `cce-insights-ui` and this console each role may see. The list of screens is fixed
   in code; which role sees which is kept in Keycloak as composite roles, so it travels in the login token
   (§9.13).
4. **API permissions** — the `(HTTP method, URI pattern)` rules `gateway-service` enforces per role.
5. **Protocol management access** — who may use the Protocols tab of this console. The protocols themselves
   (upload, list, retire) belong to `cce-protocol-service`; this service does not store or proxy them. It owns
   only the access: the `admin-protocols` menu that shows the tab, and the `api_permissions` rows that let a role
   call `/v1/protocol/**` through the gateway. A role is made a protocol manager by giving it both
   (§9.9).

`gateway-service` validates JWTs and checks `api_permissions` on every proxied call. This service lets an
administrator *configure* that table and the Keycloak accounts behind it through a UI, instead of hand-editing
SQL and the Keycloak console. Its own management endpoints also require `SUPER_ADMIN` (§9.6).

```
Platform administrator ──REST (cce-admin-ui)──> Admin Service ──> api_permissions
                                                             ──> Keycloak (accounts, roles, role → menus)
                                                             ──> admin_audit_log
```

## 2. Why two independent axes

A role's menus and its permissions are deliberately **not derived from each other**:

- **Role → Menu** is a soft control. It decides what a console renders in its sidebar. Get it
  wrong and a user sees a link to a screen whose API calls still fail — cosmetic, not a security
  issue.
- **Role → Permission** is a hard control. It decides what `gateway-service` will actually proxy.
  Get it wrong and a user either can't do their job, or can reach an API nobody intended them to.

Deriving one from the other (e.g. "granting the Compliance menu implies the Compliance APIs")
would turn a cosmetic mistake and a security mistake into the same edit. Both are configured on the
same Role Detail screen in `cce-admin-ui` (Menus tab, Permissions tab) so neither is forgotten, but saving
one never writes the other.

## 3. One identifier, three systems

A role's name is used **unchanged** in two other places: as the Keycloak role name (a realm role, or a client
role, per `JWT_ROLES_CLAIM_PATH`), and as `api_permissions.permission_name`. One string does three jobs, so:

- the name is immutable after creation — renaming it would orphan the permission rows that reference the old name.
- a new role is refused if its name is already a Keycloak role (`DUPLICATE_ROLE_NAME`) or already owns
  `api_permissions` rows (`ROLE_NAME_RESERVED`), so it can never adopt rules it did not create.
- the create-role form warns before submit, since the only fix for a bad name is to delete the role
  (refused while anyone holds it) and start over.

| Responsibility | Owner |
|---|---|
| Create/delete role **definitions** in Keycloak (realm or client roles, per `JWT_ROLES_CLAIM_PATH`) | `cce-admin-service` |
| Create the Keycloak **user** account | `cce-admin-service` (Keycloak Admin REST API) |
| Assign/remove roles **on a user** | `cce-admin-service` |
| Invitation and password-reset emails | `cce-admin-service` asks Keycloak to send them |
| Write `api_permissions` rows | `cce-admin-service` |
| Own the `api_permissions` table, enforce the rules | `gateway-service` |

This service never calls `gateway-service`: it has no HTTP client for it. The gateway reloads `api_permissions`
by itself, on a timer on every replica (default every 15 s, `PERMISSIONS_REFRESH_INTERVAL_MS`, minimum 1000;
`PERMISSIONS_REFRESH_ENABLED`). It swaps in the new rules only when they changed, and keeps the last good rules
if the database fails, times out or returns an empty table. **No gateway restart is needed** after a rule change.

The gateway also has a `POST /api/permissions/sync-to-keycloak` endpoint. This service does not use it: that
endpoint deletes every Keycloak role without `api_permissions` rows, including roles this service creates
(§9.7, [design-keycloak-users.md](design-keycloak-users.md)).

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
    GW -. "R2DBC reads api_permissions<br/>(at startup, then on a timer, default 15 s)" .-> PG
```

**In Postgres** this service touches two tables: `admin_audit_log` (insert only, one row per change) and
`api_permissions` (read, and replace a role's rows; `gateway-service` owns the table). Nothing else. Columns
and audit actions: [data-dictionary.md](data-dictionary.md).

**In Keycloak** it calls the Admin REST API with its own service account (`client_credentials`, realm `cce`), never with the caller's token:

| What | Keycloak actions | Triggered by |
|---|---|---|
| Who is calling | read the user by the token's `sub` (enabled?), read their role mappings | every authenticated `/admin/v1/**` request |
| List people | list users (up to 1000, one call), list the members of each console role (up to 1000 each, one call per role), read credentials for "needs attention" only for rows on the page that could need it | `GET /users` |
| Read one person | read the user and their role mappings | `GET /users/:id` |
| Create a person | create the user, set `facility_scope` when given, assign roles; on a failed step delete the half-created user. Then send the invite email (`VERIFY_EMAIL` + `UPDATE_PASSWORD`, 72 h link) and, if it was sent, stamp `cce_invite_sent_at` | `POST /users` |
| Edit a person | check the new email is unused, update first name, last name and email, set `facility_scope`; a changed email must be verified again (a `VERIFY_EMAIL` email is sent) | `PUT /users/:id` |
| Activate or deactivate | enable or disable the user; on deactivate also end their sessions (logout) | `PATCH /users/:id/status` |
| Change a person's roles | add and remove role mappings, only the roles that changed | `PUT /users/:id/roles` |
| Reset a password | send the `VERIFY_EMAIL` + `UPDATE_PASSWORD` email, stamp `cce_reset_sent_at` (refused for a deactivated user) | `POST /users/:id/reset-password` |
| List or read roles | list the pocket's roles (up to 1000) and keep those flagged `cce_console_role`, read one role, ask who holds a role | `GET /roles`, delete guard, last-`SUPER_ADMIN` guard |
| Create, edit, delete a role | create the role with its `cce_*` attributes, update it, delete it (never any other role) | `POST`, `PUT`, `DELETE /roles` |
| Re-save a role's definition | create the role if missing, keep its Keycloak description equal to the display name | `PUT /roles/:id/permissions`, `POST /roles/:id/sync` |
| Set a role's menus | read, add and remove the `menu-<key>` client roles on `cce-insights-ui` and `cce-admin-ui` as composites of the role | `GET`, `PUT /roles/:id/menus` |
| At startup | make sure `SUPER_ADMIN` exists and is flagged, create any missing `menu-<key>` roles and give `SUPER_ADMIN` every page | `RoleBootstrap`, `MenuRoleProvisioner` |

The service account needs the `realm-management` roles `view-users`, `manage-users`, `view-realm` and `manage-clients`, plus `manage-realm` when roles are realm roles (§9.8). Calls have a 5 s connect and 20 s read timeout; a failure is a `502 KEYCLOAK_SYNC_FAILED`.

Both consoles are Keycloak-authenticated SPAs behind the same `gateway-service`. Neither talks
to the database or to Keycloak's admin API directly. The gateway validates the JWT, checks the
caller's role against `api_permissions`, and proxies `/admin/v1/**` to this service — which
**re-validates the JWT itself** (defense in depth) and rejects tokens whose subject is no Keycloak user
or whose user is disabled.

`api_permissions` lives in **`ccedb`'s `public` schema**, the database and schema every other CCE service
shares — not in a separate `admin_service` database (§9.1).

## 5. Request lifecycle (authenticated endpoints)

```mermaid
sequenceDiagram
    participant C as Console (admin-ui / insights-ui)
    participant GW as gateway-service
    participant AS as cce-admin-service
    participant DB as PostgreSQL
    participant KC as Keycloak

    C->>GW: Bearer JWT, /admin/v1/...
    GW->>GW: validate JWT (JWKS, iss, aud, exp)
    GW->>GW: role in JWT allowed for (method, path)? (rules from api_permissions, held in memory, reloaded on a timer)
    alt not allowed
        GW-->>C: 403 (gateway-level)
    else allowed
        GW->>AS: proxy request, Bearer forwarded
        AS->>AS: re-validate JWT (JWKS signature, iss, exp), aud is not checked (see below)
        AS->>KC: read the user by the token's sub: enabled? roles in the pocket
        alt Keycloak unreachable
            AS-->>C: 502 KEYCLOAK_SYNC_FAILED
        else no such Keycloak user, or disabled
            AS-->>C: 403 FORBIDDEN
        else not SUPER_ADMIN, and not /me or /health
            AS-->>C: 403 FORBIDDEN
        else
            AS->>DB: audit row, api_permissions rows (writes only)
            AS-->>C: response
        end
    end
```

Re-validating the JWT here is deliberate redundancy, not a mistake to simplify away: a
caller who reaches this service by some path other than the gateway (misconfiguration, direct network
access) must still be rejected. See §10 for the network assumption this still depends on.

The service decides on the roles **Keycloak holds for the caller now**, read on every request
(`CurrentUserAuthenticationFilter`, `SuperAdminAuthorizationManager`), not on the token's role claim. So a
deactivation or role change applies to this service on the very next call. `JWT_ROLES_CLAIM_PATH` only selects
which Keycloak roles count: realm roles or one client's roles (§9.2).

The gateway validates tokens locally. A token already issued stays valid there until it expires (12 h, §9.13),
even after the person is deactivated or loses a role.

> **Known gap — token audience.** This service does not check `aud`. `JWT_AUDIENCE` is declared in
> `application.yml` (`jwt.audience`), but no code reads it, so only the signature, the issuer and the expiry are
> checked. The gateway checks `aud`. Closing it is a small change (an audience validator on the JWT decoder).

## 6. Package layout

```
controller/   HTTP shape only — request/response DTOs, status codes, no business logic
service/      Business logic, transaction boundaries
repository/   Spring Data JPA (api_permissions, admin_audit_log)
entity/       JPA entities for the two tables, plus Role (a plain class: roles live in Keycloak)
security/     JWT re-validation, role/claim resolution, current-user resolution
client/       Keycloak Admin client and the per-request identity lookup — side effects live here
audit/        admin_audit_log writes — the only place that inserts into admin_audit_log
config/       Spring configuration
```

Controllers only shape HTTP. Every call to Keycloak goes through `client/` (`KeycloakGateway`,
`IdentityDirectory`), so it can be replaced in service-layer tests without a running Keycloak (§8).
`audit/` is likewise the only writer of `admin_audit_log` — no service class inserts an audit row directly —
so "did this mutation get audited" is a single-place review rather than a per-endpoint one.

## 7. Consistency model

People and their roles live in one place, Keycloak, so there is nothing to reconcile between two copies. What
can still go wrong is a **multi-step change in Keycloak** failing half-way, or a Keycloak call failing at all.
This service does not retry automatically. See [flow-diagrams.md](flow-diagrams.md) for the exact sequencing of each mutation:

- **Creating a person (Flow 2):** the account is created, then its `facility_scope` attribute (when given) and roles. If either of those fails, the half-created account is **deleted again**, a `USER_PROVISIONING_FAILED` row is written (own transaction, `entity_id` = the account's Keycloak id) and the answer is `502`. Only then is `USER_CREATED` audited, and the invitation email is sent last — a failed email is a warning, not a failure. A failure of the account-creation call itself leaves no audit row. If it was **ambiguous** (a timeout), Keycloak may have created the account anyway; it then shows up in the Users list, where an admin can use or remove it. This is an accepted residual risk.
- **Editing a person, changing status or roles:** each Keycloak change is paired with the call that undoes it (`KeycloakChangeSet`). A failing step reverses the ones already applied and the answer is `502`. The audit row is written only **after** every step succeeded, so a failed action leaves none. Only if a reversal itself fails is a `USER_SYNC_FAILED` row written (own transaction): Keycloak may now differ from what was asked.
- **Role → permission save (Flow 4):** the `api_permissions` rows and their audit row commit first and are **kept** whether or not the next step succeeds. That step re-saves the role's definition in Keycloak (`KeycloakRoleProvisioner`: one role, never deleting any other). A Keycloak failure is `502 KEYCLOAK_SYNC_FAILED` with the rows saved, and the rules still apply. The gateway picks up the rows on its next timed reload.
- **Role → menu save:** the audit row is written first inside a transaction, then the Keycloak composites are changed, each paired with its undo (`MenuRoles`). If Keycloak fails, its changes are reversed and the audit row rolls back.
- **Role create / update / delete:** roles are Keycloak roles, so Keycloak is the first or last step, never a best-effort one. Create: Keycloak, then the audit row (the Keycloak role is removed again if the audit write fails). Delete: `api_permissions` rows and the audit row, then the Keycloak role **last**, inside the same database transaction, so a Keycloak failure (`502`) rolls the rest back.
- User changes hold **no database transaction open across Keycloak calls**. Role create, delete and menu save do, briefly, so that a Keycloak failure also rolls back the audit row.

This is a correctness requirement, not an operational nicety: this is a compliance platform, so "who gave this
person access, and when" must be answerable from `admin_audit_log` even when a Keycloak call fails partway through.

## 8. Testability

Backend: integration tests run against a real local database (permissions, audit) with **Keycloak replaced by an
in-memory fake** (`testsupport/FakeRealm`, `FakeKeycloak`, `FakeIdentityDirectory`): people, roles, attributes and
enabled flags really change in memory, every call is recorded, and a test can make any call fail. So no test needs
a running Keycloak. The real Keycloak path is covered by the end-to-end runner (`scripts/e2e/run_e2e.py`,
[e2e-report.md](e2e-report.md)). Run the tests with `DATABASE_URL` pointing at a database of their own: the default
URL is the demo `ccedb`, and Flyway would migrate it — see [developer-setup.md](developer-setup.md). Frontend:
MSW-mocked API, forms tested through user input and submit, no network in unit tests.

## 9. Design decisions and open questions

Decisions that shape this service, and questions that are still open.

<a id="91-schema-target-and-api_permissionsid-type--resolved"></a>

### 9.1 Database, schema and `api_permissions.id`

**Database/schema: `ccedb`, `public` schema — not a separate `admin_service` database.** `api_permissions`
already sits there, alongside `protocol_definition`, `deviation`, `facility`, `matcher_event_log` and every other
service's tables, each service with its own `flyway_schema_history_<service>` ledger. This service follows the
same convention: `admin_audit_log` lives in `ccedb.public`, with the ledger `flyway_schema_history_admin`. The PRD's
diagram and `gateway-service`'s `DATABASE_PERMISSIONS_MIGRATION.md` show a separate database; that is the gateway's
local-dev default, not the deployed topology (the kustomize overlays set `POSTGRES_DB=ccedb` for every service).

**`api_permissions.id` stays `BIGSERIAL`/`Long`.** `gateway-service` owns the table and its entity declares
`@Id private Long id`. This service never creates or alters the table; it only inserts, updates and deletes rows.
Any DDL ever needed on it must be coordinated with the `gateway-service` owners, since two services write to it.

<a id="92-role-claim-path--confirm-before-keycloak-provisioning"></a>

### 9.2 Role claim path

`JWT_ROLES_CLAIM_PATH` is set to the same value on `gateway-service` and this service. It decides where roles live
in Keycloak (`RolePocket`):

- `realm_access.roles` (default, local) → realm roles.
- `resource_access.<client>.roles` → client roles on that client. The CCE Rwanda production handover documents
  `resource_access.gateway-service.roles` for the deployed gateway.

Any other value stops the service at startup. This service creates, assigns and reads roles in that pocket. See
[design-keycloak-users.md](design-keycloak-users.md) and the open question Q3 (§9.10).

### 9.3 Role taxonomy coexistence — open

The platform already has flat, single-purpose roles granted directly in Keycloak (`INSIGHTS_READ`, `REPORT_READ`,
`COLLECTOR_EVENTS_WRITE`, …). This service adds a second, coarser model: personas (`FACILITY_ADMIN`, …) that
bundle menus and permissions. Whether personas replace today's direct grants or sit alongside them is not decided.
If a user today has only `INSIGHTS_READ`, and no persona's permission set covers the same API pattern, that user
loses dashboard access on cutover with no error until they next use it. Before go-live: list today's
directly granted roles and decide which persona (if any) absorbs each one.

<a id="94-bootstrap-sequencing--no-concrete-owner-yet"></a>

### 9.4 Bootstrap: the first `SUPER_ADMIN`

The first `SUPER_ADMIN` cannot be created through the UI it gates. It is set up in three parts:

- **Migrations** seed the `SUPER_ADMIN` `api_permissions` rows: `V2__seed.sql` (`GET /admin/v1/me`, and
  `GET`/`POST`/`PUT`/`PATCH`/`DELETE /admin/v1/**`; it also seeds a `GET /admin/v1/me/menus` row that nothing
  uses now) and `V5__seed_super_admin_protocol_rows.sql` (`GET`/`POST /v1/protocol/protocol-definitions/**`).
  Reference data, identical in every environment, no personal data.
- **At startup** `RoleBootstrap` makes sure the `SUPER_ADMIN` Keycloak role exists, flagged as a console role and a
  system role (it never overwrites what is already set), and `MenuRoleProvisioner` gives it every page.
- **Per environment, `scripts/bootstrap-admin.sh [email]`** gives the first account the role: it creates
  `SUPER_ADMIN` in the pocket `JWT_ROLES_CLAIM_PATH` names if it is missing, assigns it to an existing Keycloak
  user, enables the user and sets the attribute `cce_system=true`, so the console treats that account as read-only
  and no other admin can lock it out. It talks only to Keycloak. It needs the realm attributes from
  `scripts/setup-realm-attributes.py`. Idempotent, so it is also the recovery tool. A named admin never lives in a
  migration.

Every other console role that should open the admin console needs its own `GET /admin/v1/me` permission row
(§9.9). Menus need no row: they come from the login token (§9.13).

### 9.5 Deferred for a future release

Out of scope for this release:

- **Audit log viewer.** `admin_audit_log` is written but has no read endpoint or screen.
  "Who gave this user access, and when" is answerable only via direct SQL until one exists.
- **Read-only "Auditor" persona.** Today only `SUPER_ADMIN` can use the management endpoints, with full write
  access. Nothing lets someone review "who has access to what" without being able to change it. Pairs naturally
  with the audit log viewer.
- **Facility-scoped enforcement.** The facility scope (Keycloak attribute `facility_scope`, also a token claim) is
  stored and displayed only. Nothing enforces it yet.

### 9.6 Authorization in this service

Authorization has two layers. The gateway checks the token's roles against `api_permissions`. This service then
checks again, on the roles Keycloak holds for the caller (§5):

| Endpoints | Required |
|---|---|
| `/admin/v1/health`, Swagger (`/swagger-ui/**`, `/v3/api-docs/**`) | none |
| `/admin/v1/me` | any signed-in user who exists and is enabled in Keycloak |
| everything else under `/admin/v1/**` (users, roles, menus, permissions, dashboard) | `SUPER_ADMIN` |

Why check in this service as well:

- Locally, `cce-admin-ui`'s dev server talks to this service directly (`localhost:8085`), bypassing the gateway.
  The service's own check still refuses a limited user there.
- It reads the same live roles the console uses, so it does not depend on which claim path a given gateway reads.
- The gateway rows remain the first layer in every deployed environment.

### 9.7 gateway-service's sync endpoint is unauthenticated

This service does not call it, but operators should know: in `gateway-service`, `JwtValidationFilter` is attached
only to the proxied `/admin/**` route. `/api/permissions/**` is a controller on the gateway itself and is **not**
behind it. A running gateway answers `POST /api/permissions/sync-to-keycloak` and
`GET /api/permissions/keycloak/test-connection` with `200` and no `Authorization` header.

- Anything that can reach the gateway's port can trigger a global Keycloak reconcile, including deleting realm
  roles that have no `api_permissions` rows (which includes console roles made by this service). Keep
  `/api/permissions/**` off any public ingress (network policy or ingress rules). That is the only protection today.
- `gateway-service` belongs to another team. Raise it with them.

### 9.8 How this service signs in to Keycloak's Admin API, and the email it triggers

Two modes, chosen by `KEYCLOAK_ADMIN_CLIENT_SECRET` (see `application.yml`):

- **Secret set → `client_credentials`** as a service-account client (`KEYCLOAK_ADMIN_CLIENT_ID`) in the target realm
  (`cce`). Use this in every real environment, with a client that has only the `realm-management` roles it needs:
  `view-users`, `manage-users`, `view-realm`, `manage-clients`, plus **`manage-realm`** when roles are realm roles
  ([design-keycloak-users.md §10](design-keycloak-users.md#10-keycloak-rights-the-service-account-needs)). The client is not in the realm seed `cce-realm.json` yet
  (see [developer-setup.md](developer-setup.md)).
- **No secret → password grant** as `KEYCLOAK_ADMIN_USERNAME` in `KEYCLOAK_ADMIN_REALM` (default
  `master`, user `admin`/`admin`). Local development only — it is the Keycloak super-admin.

In the `prod` Spring profile the service **refuses to start** unless `KEYCLOAK_ADMIN_CLIENT_SECRET` is set
(`ProdCredentialsGuard`), so it can never silently run on the default `admin`/`admin`. Production prerequisite: a
service-account client in the production `cce` realm with the rights above (a Keycloak admin task).

HTTP timeouts are explicit (5 s connect, 20 s read): every request reads Keycloak (the signed-in caller), so a hung
Keycloak must turn into a `502`, not a stuck request.

The invitation email is sent by **Keycloak**, not this service, so the realm needs working SMTP. A realm
without it fails every send; creation still succeeds with a `warnings` entry. `scripts/setup-local-mail.sh`
wires the local realm to a Mailpit container (web UI `http://localhost:8025`) for development. The production and
UAT `cce` realms already have SMTP (§9.10).

<a id="99-milestones-78--role-aware-console-and-protocol-management"></a>

### 9.9 Role-aware consoles and protocol management

**Why.** Loading or retiring a protocol definition changes clinical matching, so it must be limited to the people
meant to do it, and a `SUPER_ADMIN` must be able to hand that access to others. This is a deliberate addition to
the PRD's scope (users, roles, menus and permissions).

**Decisions**

1. **This service does not proxy protocols.** The admin UI calls `cce-protocol-service`'s existing API
   (`/v1/protocol/protocol-definitions`) **through the gateway**, with the user's own token. The gateway
   route `/v1/protocol/**` and its permission rows are the only gate. `cce-protocol-service` follows the
   platform convention of trusting the gateway (no token check, no audit table).
2. **No seeded `PROTOCOL_MANAGER` role.** `SUPER_ADMIN` gets the Protocols tab and the gateway rows from
   migrations and startup. Any other role is made by a `SUPER_ADMIN` with the existing screens (checklist below).
3. **Scope: list, view, upload, retire.** Not delete, not rebuild-index, not action definitions.
4. **The admin console's tabs are menu entries.** The catalog's `console` field separates `INSIGHTS` pages from
   `ADMIN` pages (Users, Roles, Protocols). `cce-admin-ui` builds its sidebar from its login token, so a tab a
   user can't use is not shown. Menus stay the *soft* control; permission rows and the checks in §9.6 stay the
   *hard* one.
5. **Authorization in this service:** see §9.6.
6. **Tab rules** (enforced by `PUT /roles/:id/menus`):
   - `SUPER_ADMIN` must keep its three admin tabs (`409 ADMIN_MENU_REQUIRED`) and every other page too
     (`409 SUPER_ADMIN_MENU_REQUIRED`), so nobody can lock themselves out or hide a page from every admin.
   - The **Users and Roles** tabs can only belong to `SUPER_ADMIN` (`409 ADMIN_MENU_SUPER_ADMIN_ONLY` on any other
     role; the UI greys them out), because every call behind them is `SUPER_ADMIN`-only.
   - The **Protocols** tab and the Insights pages can be given to any role.
7. **Startup safety.** In the `prod` profile this service refuses to start without
   `KEYCLOAK_ADMIN_CLIENT_SECRET` (§9.8).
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
   `GET /admin/v1/me` (without it the gateway blocks the console's profile call for that role; the local dev
   server skips the gateway, so the omission only shows up in a deployed environment) and `GET`,
   `POST /v1/protocol/protocol-definitions/**` (retire is a `POST`, so it is covered). The gateway picks up the
   rows on its next timed reload (default 15 s).
4. Map the role to users.

A role with the tab but not the protocol rows sees the tab and gets an inline "your role isn't allowed";
a role with the rows but not the tab is allowed but never sees the page. The two are independent by design (§2).

**Local development.** Run `cce-protocol-service` on port **8091** (its default 8090 collides with the local
gateway). `scripts/run-gateway-local.sh` adds a gateway route for `/v1/protocol/**` to it, and `cce-admin-ui`'s
dev server forwards `/v1/protocol` to the gateway (8090).

### 9.10 Open questions

| # | Question | Notes |
|---|---|---|
| Q1 | **Protocol audit** — who uploaded or retired what, and where it is stored: the shared `admin_audit_log`, a table inside `cce-protocol-service`, or elsewhere. | Until decided, only the protocol service's application log records it. The gateway forwards `X-User-Name` after validating the token. |
| Q2 | **Token check in the protocol service, and a network policy** so only the gateway can call it. | Today no CCE backend except the gateway and this service checks a token, and any pod in the namespace can call the protocol service directly. Platform convention for now. |
| Q3 | **Production role claim path.** The production gateway reads `resource_access.gateway-service.roles` (client roles). | This service follows `JWT_ROLES_CLAIM_PATH` (§9.2); its own role check does not depend on it, but the gateway layer does. The end-to-end run in client-role mode ([e2e-report.md](e2e-report.md)) found that a console-created user is refused at the gateway (403) until the same role also exists as a client role on `gateway-service` and is mapped to them. Still to be checked on the real UAT/production gateway. |
| Q4 | **Kubernetes.** The deployment files have no admin-service route or ingress, and the gateway's built-in `/admin/**` route may be overwritten by the numbered route environment variables. | See [deployment-guide.md](deployment-guide.md). |
| Q5 | **Can a retired protocol be un-retired?** The protocol API shows no such call. | Confirm when building the Retire button. |
| Q6 | **Access token lifespan.** At 12 h, the gateway keeps trusting a removed role or a deactivated account until the token expires. | §9.13, [design-keycloak-menus.md §9](design-keycloak-menus.md#9-open-questions). |

*Settled:* production email. The handover states SMTP (Office 365, sender `CCERwanda@medtroniclabs.org`) is
configured on the `cce` realm in production and UAT, with 72-hour links — the same as this service requests.
Only the mailbox credentials need to stay valid.

### 9.11 Role-aware Insights sidebar

The code is in the `cce-insights-ui` repository. What an admin ticks on a role's Menus tab decides what Insights shows:

1. The user signs in to Insights through Keycloak (sign-in is off only in local development).
2. The access token carries the person's menu roles (`resource_access.cce-insights-ui.roles`, `menu-<key>`),
   because their console roles contain them (§9.13). Insights makes no call to this service for menus.
3. The sidebar is drawn from those keys (fixed labels, icons and order in Insights' code), and a page the user has
   no menu for redirects to their first allowed one. This is the *soft* control: the data endpoints behind
   Insights are still protected by gateway permission rows.

**What this relies on, and where it can go wrong**
- The caller must be an enabled Keycloak user. People onboarded outside this console are fine: they get the menus
  of the console roles Keycloak gives them (none → "No access").
- A menu change reaches the sidebar when the token is renewed: when the tab regains focus (forced renewal, at most
  every 30 s), on sign-in, or at expiry. The gateway uses the same token for the data calls, so the sidebar and what
  the gateway lets the person call match.
- Menu paths in the fixed list are the paths Insights routes on.

### 9.12 Keycloak is the source of truth for people

Keycloak holds people, their enabled flag, their role assignments and a few admin-only attributes
(`facility_scope` — also on the access token via a realm mapper —, `cce_system`, `cce_invite_sent_at`,
`cce_reset_sent_at`). This service keeps only `api_permissions` rows and the audit log, whose actor is stored as a
snapshot (Keycloak id and username). Every check reads Keycloak directly on each request, so changes apply on the
next click. Full design, field mapping and the PRD deviation: [design-keycloak-users.md](design-keycloak-users.md).

### 9.13 Menus come from the login token

Which pages a role may see is kept in Keycloak. Full design: [design-keycloak-menus.md](design-keycloak-menus.md).

- The page list is fixed in code (`MenuCatalog`: key, console, label, path, icon, order; 10 pages, 7 Insights and
  3 admin). `GET /menus` is read-only. Each console keeps its own copy of label, icon and order.
- Each page is a Keycloak client role `menu-<key>` on its console's client (`cce-insights-ui`, `cce-admin-ui`). A
  console role **contains** the menu roles of its pages (a composite role), so Keycloak puts them in the token of
  everyone holding it (`resource_access.<client>.roles`).
- `PUT /roles/:id/menus` (menu keys) adds/removes those composites, each paired with its reversal (`MenuRoles`);
  `GET /roles/:id/menus` reads them. The admin console shows each role's menus on the Roles list (one
  `GET /roles/:id/menus` per role) and edits them on Role detail → Menus tab.
- At startup `MenuRoleProvisioner` creates missing menu roles and gives `SUPER_ADMIN` every page (best effort; a
  failure is logged and retried at the next start).
- Token lifespan: the realm's access token lives 43,200 s (12 h); the SSO session maximum is 36,000 s (10 h). Both
  consoles force a token renewal when their tab regains focus, at most every 30 s, so a menu change shows up on
  the next focus or sign-in. The gateway keeps trusting an already-issued token until it expires (Q6).

### 9.14 Roles live in Keycloak

The console's roles are Keycloak roles; there is no roles table. Design and decisions:
[design-keycloak-menus.md](design-keycloak-menus.md).

- A console role is a Keycloak role (in the pocket `JWT_ROLES_CLAIM_PATH` names) with the attribute
  `cce_console_role=true`. Its id is the Keycloak role id. The display name, long description, system flag and
  times are attributes (`cce_display_name`, `cce_description`, `cce_system`, `cce_created_at`, `cce_updated_at`).
  Keycloak's own description field is set to the display name on create/update but never read back, because
  `gateway-service`'s permission sync writes its own text there. Keycloak's own roles and roles made by hand carry
  no flag and are ignored (but their names count as taken).
- The system flag is a console rule, not a Keycloak lock: a system role cannot be edited or deleted through this
  service (`409 SYSTEM_ROLE_IMMUTABLE`), but a Keycloak admin could change the attribute by hand.
- `RoleDirectory` is the only code that reads and writes them (through `KeycloakGateway.listRoles/findRole/saveRole`).
  There is no cache: every read asks Keycloak, so a role changed in Keycloak shows up on the next click.
- At startup `RoleBootstrap` makes sure `SUPER_ADMIN` exists as a flagged system role. It runs before
  `MenuRoleProvisioner`, which needs `SUPER_ADMIN`. Both are best effort and retried at the next start.
- Cost: the role list and the per-request role checks are Keycloak calls, not database reads (one Keycloak admin
  call measured ~5 ms locally; a deployed Keycloak was not measured). A Keycloak outage stops role and user changes
  (`502`) and every authenticated request. The `api_permissions` rows stay in the database because
  `gateway-service` reads them.
- Only `admin_audit_log` and `api_permissions` remain as database tables
  ([data-dictionary.md](data-dictionary.md)).

### 9.15 Home dashboard (improve/home-dashboard)

The console opens on a **Home** page instead of the first tab. It answers "what state is the console in, what needs
attention, what changed recently". Endpoint: [api-reference.md § Home dashboard](api-reference.md#home-dashboard).

- **One read, no new store.** `GET /dashboard` puts together what this service can already read: people and their
  `attention` from Keycloak, roles and their admin tabs from Keycloak, the roles' `api_permissions` rows, the realm's
  email and brute-force settings, and the last audit rows. It keeps nothing and caches nothing; every call reads again.
- **`SUPER_ADMIN` only**, like every management endpoint (§9.6). No new gateway rule: `SUPER_ADMIN` already holds
  `GET /admin/v1/**`.
- **Home is not a menu.** It has no menu key and no Keycloak role. Every person with at least one admin tab sees it, and
  its cards follow their tabs: the people, roles, checks and activity cards need the Users tab (which only `SUPER_ADMIN` can
  hold, so only `SUPER_ADMIN` calls `GET /dashboard`); the protocols card needs the Protocols tab. A person with only the
  Protocols tab sees only the protocols card.
- **Protocols are counted by the console, not here.** This service does not store or proxy protocols (§1), so the
  console reads `cce-protocol-service` through the gateway with the person's own token, as the Protocols tab does.
- **Two checks that catch real misconfigurations:** a role that holds an admin tab but has no gateway rule for
  `GET /admin/v1/me` (its people see a tab and are then refused), matched with the gateway's own `AntPathMatcher`;
  and, in the console, a protocol URL with more than one `ACTIVE` version (both versions keep enrolling patients).
- **Failed changes are listed, not only counted.** The `USER_PROVISIONING_FAILED` and `USER_SYNC_FAILED` rows of the last
  30 days come back with the username, the operation and Keycloak's reason, and whether the person exists now. A failed
  creation has no account any more (it was deleted again), so it could never show up in a filtered Users list; listing the
  rows on Home covers both kinds. A full, searchable history is the job of a later audit screen.
- **Partial answers over failures.** The database parts and the realm settings are best effort (`DOWN` / `UNKNOWN` /
  `null`), so a database problem still shows the people and roles. Keycloak is required: without it the caller cannot
  be identified, so the call is a `502`.
- **Known limit:** the people counts come from the same 1000-user read as the Users list; `people.capped` says when
  that limit was reached.

## 10. Network assumption

The JWT re-validation in §5 protects this service from callers who skip the gateway, but `cce-protocol-service`
and `gateway-service`'s `/api/permissions/**` do not check tokens (§9.7, Q2). Deployed, only the gateway should be
reachable from outside the cluster.

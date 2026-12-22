# Architecture — Admin Service

`cce-admin-service` is the backend of the CCE admin console. Administrators use it to decide who can sign in, which
menus each user sees, and which API calls each role may make. This document describes the service as it runs today.
Read it from top to bottom: what the service does, how it fits with the other services, where its data lives, how a
request is handled, and then the details.

**At a glance:** Spring Boot 4.2.0 (Jackson 3), Java 21, built with Gradle, port 8085, base path `/admin/v1`, 20 operations over 12 paths (users 7,
roles 11, `/dashboard` and `/health`).

Related: [api-reference.md](api-reference.md) (every endpoint), [data-dictionary.md](data-dictionary.md) (the two
database tables), [flow-diagrams.md](flow-diagrams.md) (step-by-step flows), [deployment-guide.md](deployment-guide.md).

## Contents

- [1. What this service does](#1-what-this-service-does)
- [2. How it fits with the other services](#2-how-it-fits-with-the-other-services)
- [3. Where the data lives](#3-where-the-data-lives)
- [4. How a request is handled](#4-how-a-request-is-handled)
- [5. Calls to Keycloak](#5-calls-to-keycloak)
- [6. When a change fails half-way](#6-when-a-change-fails-half-way)
- [7. Protocol management](#7-protocol-management)
- [8. Setting up an environment](#8-setting-up-an-environment)
- [9. Code layout and tests](#9-code-layout-and-tests)
- [10. Design decisions](#10-design-decisions)
- [11. Observability](#11-observability)
- [12. Open items](#12-open-items)

---

## 1. What this service does

It manages five things for the CCE consoles (`cce-admin-ui` and `cce-insights-ui`):

| What | Meaning | Kept in |
|---|---|---|
| **Users** | Anyone who can sign in to a CCE console | Keycloak only ([§3.1](#31-users)) |
| **Roles** | Named bundles of access, for example `FACILITY_ADMIN` or `SUPER_ADMIN` | Keycloak ([§3.2](#32-roles)) |
| **Menus** | Which screens of each console a role sees | Keycloak, carried in the login token ([§3.3](#33-menus)) |
| **API permissions** | Which `(HTTP method, URL pattern)` calls a role may make; `gateway-service` enforces them | Table `api_permissions` ([§3.4](#34-api-permissions)) |
| **Protocol management access** | Who may use the Protocols tab. The protocols themselves belong to `cce-protocol-service` | A menu plus `api_permissions` rows ([§7](#7-protocol-management)) |

Every change is recorded in the table `admin_audit_log` ([§3.5](#35-audit-log)). Only `SUPER_ADMIN` can use the
management endpoints.

---

## 2. How it fits with the other services

```mermaid
flowchart LR
    subgraph Browser
        AUI["cce-admin-ui<br/>React app :3002"]
        IUI["cce-insights-ui<br/>React app :3001"]
    end
    KC["Keycloak, realm cce<br/>users, roles, menus, tokens"]
    GW["gateway-service<br/>checks the token and api_permissions"]
    AS["cce-admin-service<br/>Spring Boot :8085"]
    PS["cce-protocol-service<br/>:8091, protocol definitions"]
    PG[("PostgreSQL ccedb<br/>admin_audit_log, api_permissions")]

    AUI -- "1. sign in" --> KC
    AUI -- "2. calls with the token" --> GW
    IUI -- "sign in (menus are in the token)" --> KC
    GW -- "3. /admin/v1/**" --> AS
    GW -- "3. /v1/protocol/** (Protocols tab)" --> PS
    AS -- "Keycloak Admin API:<br/>users, roles, menus, emails" --> KC
    AS -- "writes" --> PG
    GW -. "reads api_permissions<br/>at startup and on a timer" .-> PG
```

1. A user signs in to a console through Keycloak and gets a login token. The token carries their roles and their
   menus.
2. The console calls the API through `gateway-service`. The gateway checks the token and allows the call only if
   `api_permissions` has a rule for one of the user's roles, that method and that path.
3. Calls to `/admin/v1/**` reach this service. It checks the token again, reads the caller from Keycloak, and then
   reads or changes Keycloak and writes the audit row. The admin console's Protocols tab calls
   `/v1/protocol/**`, which the gateway routes to `cce-protocol-service`, not to this service ([§7](#7-protocol-management)).

This service never calls `gateway-service`. Every gateway replica loads `api_permissions` at startup and again
every `PERMISSIONS_REFRESH_INTERVAL` (5 minutes by default in gateway-service `release-2.1.0`), and keeps the rules it
has if a read fails. So a rule change reaches every replica within that interval, with no gateway restart
([deployment-guide.md](deployment-guide.md#gateway-reload)). Neither console talks to the
database or to Keycloak's Admin API directly.

---

## 3. Where the data lives

Users, roles and menus are in Keycloak. The database holds only the gateway's rules and the audit log. Nothing is
copied between the two, and nothing is copied onto users: each console role has a Keycloak group that carries its
menus and its members ([§3.3](#33-menus)).

### 3.1 Users

Keycloak holds each user's account, enabled flag and role assignments, plus a few admin-only attributes:
`facility_scope` (also put on the login token), `cce_system` (a read-only system account), `cce_invite_sent_at` and
`cce_reset_sent_at`. A user holds a console role by being a member of its group ([§3.3](#33-menus)). Each one's values
and default: [data-dictionary.md §7.1](data-dictionary.md#71-on-users). A user's
id in the API is their Keycloak id. Every check reads Keycloak directly on each request, so a change applies on the next
click.

### 3.2 Roles

A console role is a Keycloak role with the attribute `cce_console_role=true`. Its id is the Keycloak role id. Its
display name, description, system flag and times are attributes (`cce_display_name`, `cce_description`,
`cce_system`, `cce_created_at`, `cce_updated_at`; see [data-dictionary.md §7.2](data-dictionary.md#72-on-roles)). Keycloak's own roles and roles made by hand have no such flag and are not listed,
but their names count as taken.

- **Realm roles or client roles.** `JWT_ROLES_CLAIM_PATH` decides where roles live: `realm_access.roles` means realm
  roles (the local default), `resource_access.<client>.roles` means the client roles of that client. The same value
  must be set on `gateway-service` ([§10.4](#104-role-claim-path)).
- **The name is permanent.** It is also the Keycloak role name and `api_permissions.permission_name`
  ([§10.2](#102-the-role-name-is-permanent)).
- **System roles.** A role with `cce_system=true` (`SUPER_ADMIN`) cannot be edited or deleted through this service
  (`409 SYSTEM_ROLE_IMMUTABLE`). This is a console rule; a Keycloak admin could still change the attribute by hand.
- **Each console role has a group of the same name** ([§3.3](#33-menus)). The group gives the role to its members and
  holds the role's menus. This service creates and deletes the pair together; the console never shows groups.
- `RoleDirectory` is the only code that reads and writes roles. There is no cache: every read asks Keycloak.

### 3.3 Menus

The list of menus is fixed in code (`MenuCatalog`: 10 menus, 7 for Insights and 3 admin tabs, each with key, label,
path, icon and order). No endpoint serves it: each console keeps its own copy, the admin console all 10 (for a role's Menus
tab) and Insights its 7. Adding or renaming a menu changes `MenuCatalog` and the console copies in the same release
([api-reference.md](api-reference.md#menu-keys)).

- **Each console role has a group.** The group has the same name as the role and is made with it. It holds three things:
  - the **role mapping**: the role itself, so every member holds the role in their token (the gateway and
    `api_permissions` still work on the role name);
  - the role's **screens**, as the group attributes `cce_insights_menus` and `cce_admin_menus` (the menus, and for the admin console
    also the Protocols actions, split by console) and `cce_data_screens` (the screens that have no menu), see
    [§3.6](#36-screens-one-tick-for-the-menu-and-its-data);
  - the **members**: the users who hold the role.
- **A user holds a console role by being in its group.** Giving a user a role adds them to the group, taking it away
  removes them. A user in several groups holds all their roles and gets the merged menus.
- **Nothing is copied.** Keycloak's standard *User Attribute* mapper has the option *Aggregate attribute values*, which
  collects an attribute from the user and from all their groups. One such mapper on each console's client puts the
  result into the token: `cce_insights_menus` on `cce-insights-ui` and `cce_admin_menus` on `cce-admin-ui`, each in that
  client's dedicated scope, so each console's token carries only its own menus
  ([§10.8](#108-menus-are-group-attributes-one-group-per-console-role)). Keycloak reads the groups when it builds the
  token, so the menus are never out of date and no job keeps them right.
- **The consoles draw their sidebar from the token.** They call no service for menus, so the sidebar works even when
  this service is down. A screen the user has no menu for redirects to their first allowed one; with no menus at all
  the console shows "No access".
- **When a change shows.** The consoles renew the token when their browser tab regains focus (at most every 30 s), at
  sign-in and at expiry, so a menu change shows at the next of these.
- `PUT /roles/:id/menus` sets a role's menus (it writes the group's attributes); `GET /roles/:id/menus` reads them. At
  startup `RoleBootstrap` makes sure `SUPER_ADMIN`, its group and every menu are in place.
- **At startup the service also repairs the pairs.** It creates a missing group for a console role, and moves a user who
  holds a console role directly (given in Keycloak's own screens) into its group, with a log line. A user who holds the
  role only directly would have the permission but no menus, so this keeps the two together. It runs once at start and
  is not a timer.
- **Edit roles and menus only in the console.** A change made to a group in Keycloak's own screens takes effect at the
  next token but is not audited; the startup repair puts back a missing group or membership, not edited attributes.

A menu decides what a console shows; the gateway's rules below decide what it lets through. Both are set by ticking a screen
([§3.6](#36-screens-one-tick-for-the-menu-and-its-data), [§10.1](#101-one-tick-sets-the-menu-and-its-data)).

### 3.4 API permissions

The table `api_permissions` belongs to `gateway-service`, which creates it and enforces it. This service only reads and
writes its rows: one row per rule, "this role may call this method on this URL pattern". A role's rules are saved
together in one database transaction with their audit row; Keycloak is not changed. Columns and keys:
[data-dictionary.md](data-dictionary.md). A role's rows are of two kinds: **generated rows**, written from the screens the role
holds (their category starts with `screen:`), and **other rules**, typed by hand or made before screens existed
([§3.6](#36-screens-one-tick-for-the-menu-and-its-data)).

### 3.5 Audit log

The table `admin_audit_log` belongs to this service. Every change writes exactly one row: who did it (Keycloak id and
username at that moment), what changed (before and after), when, and from which IP address. The log is read with SQL;
the console has no screen for it. Columns and actions: [data-dictionary.md](data-dictionary.md).

### 3.6 Screens: one tick for the menu and its data

An admin ticks **screens** on a role's Access tab, not menus and API paths. A screen is something a user can open in a console
(Dashboard, Facilities, Protocols, ...). Ticking one grants **both halves of it**: the menu (what the console shows) and the exact
API calls the screen makes (what the gateway lets through). The list of screens and the rows of each is fixed in code
(`ScreenCatalog`; [api-reference.md, Screens](api-reference.md#screens)).

- **The screens are the source.** A role's ticked screens are stored on its group: `cce_insights_menus` and `cce_admin_menus` (the
  menus, which go into the tokens as before, plus the admin console's action keys such as `admin-protocols:upload`) and
  `cce_data_screens` (the screens with no menu, which go into no token).
- **The gateway rows are generated from them.** The service writes the rows the ticked screens need to `api_permissions`, marked with
  the category `screen:<key>`. Only marked rows are ever rewritten. A role's other rules (typed by hand, or older than screens) are
  shown on the Access tab under "Other API rules" and kept until an admin removes them.
- **One save writes both**, rows first and then Keycloak, in one database transaction
  ([§6](#6-when-a-change-fails-half-way)). A menu can therefore never show without its data, and the admin never types a path.
- **Actions travel in the token.** The Protocols tab has View, Upload, Retire and Reindex; the last three are keys in the admin
  console's claim `cce_admin_menus`, so the console shows a button only to a role that holds it. The gateway still refuses a call the
  role has no rule for.
- **A release fixes every role.** When a screen starts calling a new API, the catalog gains the row; at the next start the service
  rewrites the generated rows of every role that has any, so no role is left with a screen whose data is refused. A role made before
  screens existed has no generated rows yet; its Access tab says "Save will complete data access" and its first save writes them.
- **Out of step.** A role is *out of step* when it has generated rows that do not match its screens. The Roles list shows a badge, the
  Access tab a banner with a Repair button (which saves again), and the start-up repair fixes it.

---

## 4. How a request is handled

```mermaid
sequenceDiagram
    participant C as Console
    participant GW as gateway-service
    participant AS as cce-admin-service
    participant KC as Keycloak
    participant DB as PostgreSQL

    C->>GW: call with Bearer token, /admin/v1/...
    GW->>GW: token valid? a rule in api_permissions allows this role, method and path?
    alt not allowed
        GW-->>C: 401 or 403
    else allowed
        GW->>AS: forward, token included
        AS->>AS: check the token again (signature, issuer, expiry)
        AS->>KC: read the caller: exists, enabled, which console roles
        alt Keycloak unreachable
            AS-->>C: 502 KEYCLOAK_ERROR
        else unknown or disabled user, or not SUPER_ADMIN
            AS-->>C: 403 FORBIDDEN
        else
            AS->>KC: read or change users, roles, menus
            AS->>DB: write api_permissions rows and the audit row
            AS-->>C: response
        end
    end
```

**Who may call what** in this service:

| Endpoints | Required |
|---|---|
| `/admin/v1/health`, `/actuator/health`, `/actuator/info`, `/actuator/prometheus`, `/actuator/metrics` | nothing |
| everything else under `/admin/v1/**` | a signed-in user who exists and is enabled in Keycloak, with `SUPER_ADMIN` |

The service checks the token and the caller's roles itself, even though the gateway already did:

- A caller who reaches the service without passing the gateway (a misconfiguration, direct network access) is still
  refused.
- It decides on the roles Keycloak holds for the caller **now**, read on every request, not on the roles written in the
  token. A deactivation or role change applies here on the very next call. The list of roles is read once per request and
  reused within it, and nothing is kept between requests.
- Locally, the admin console's dev server sends `/admin/v1` calls straight to this service, without the gateway; the
  service's own check still refuses a user without `SUPER_ADMIN`.

The gateway checks tokens on its own and accepts a token until it expires (12 h in the realm today), even after the
user is deactivated or loses a role ([§12](#12-open-items)).

---

## 5. Calls to Keycloak

The service calls Keycloak's Admin API with its own service account, never with the caller's token.

| What | Keycloak calls | Used by |
|---|---|---|
| Who is calling | read the user by the token's `sub` (enabled?) and their effective role mappings, which include the roles their groups give | every signed-in request |
| List users | list users (up to 1000), list the members of each console role's group (up to 1000 each), read credentials only for listed users who could need attention | `GET /users` |
| Read one user | read the user and their effective role mappings | `GET /users/:id` |
| Create a user | create the account, set `facility_scope` if given, add the user to the groups of their roles; then send the invitation email (72 h link) and stamp `cce_invite_sent_at` | `POST /users` |
| Edit a user | check the new email is unused, update names, email and `facility_scope`; a changed email must be verified again | `PUT /users/:id` |
| Activate or deactivate | enable or disable the account; deactivating also ends the user's sessions | `PATCH /users/:id/status` |
| Change a user's roles | add the user to, and remove them from, only the groups that changed | `PUT /users/:id/roles` |
| Reset a password | send the reset email and stamp `cce_reset_sent_at` | `POST /users/:id/reset-password` |
| Read roles | list roles (up to 1000) and keep the console roles, read one role, ask who is in a role's group | `GET /roles`, and the checks before delete and before removing the last `SUPER_ADMIN` |
| Create, edit, delete a role | create the role with its `cce_*` attributes and its group (the role mapped onto the group); delete the group and the role | `POST`, `PUT`, `DELETE /roles` |
| Set a role's menus | read or write the group's `cce_insights_menus` and `cce_admin_menus` attributes | `GET`, `PUT /roles/:id/menus` |
| At startup | make sure `SUPER_ADMIN` exists as a system role with its group and every menu; create a missing group; move a user who holds a console role directly into its group | `RoleBootstrap` |

**How the service signs in to Keycloak.** In every real environment it uses a service-account client
(`KEYCLOAK_ADMIN_CLIENT_ID` and `KEYCLOAK_ADMIN_CLIENT_SECRET`) in the `cce` realm, with only the `realm-management`
roles it needs: `view-users`, `manage-users` (also needed for groups), `view-realm` and `manage-clients`, plus `manage-realm` when
roles are realm roles. Without a secret it falls back to Keycloak's `admin` user, which is for local development only; in the
`prod` profile the service refuses to start without the secret. Setup steps:
[deployment-guide.md](deployment-guide.md#keycloak-realm-setup-once-per-environment).

**Timeouts.** Every call has a 5 s connect and 20 s read timeout. A failed or timed-out call answers
`502 KEYCLOAK_ERROR`, so a slow Keycloak never leaves a request hanging.

**Client library.** The service uses `keycloak-admin-client-jackson3`, the Jackson 3 build of Keycloak's admin
client, as gateway-service does. Because the service builds its own RESTEasy client (for the timeouts above), it registers
the library's `JacksonProvider3` on it; without it every Keycloak call fails to read the JSON reply.

**Emails** (invitation, password reset, email verification) are sent by Keycloak, so the realm needs working SMTP.
UAT and production have it. Locally, `scripts/setup-local-mail.sh` points the realm at Mailpit
(`http://localhost:8025`).

---

## 6. When a change fails half-way

Some changes take several Keycloak calls. If one fails, the service undoes what it already did, answers `502`, and
writes no success audit row. It does not retry by itself. Step-by-step diagrams: [flow-diagrams.md](flow-diagrams.md).

| Change | What happens on a failure |
|---|---|
| **Create a user** | The account is created first, then its `facility_scope` and roles. If either fails, the account is deleted again and a `USER_PROVISIONING_FAILED` audit row is written. A failed invitation email is only a warning: the user is created. If the account-creation call itself times out, Keycloak may have created it anyway; it then shows in the Users list, where an admin can keep or remove it |
| **Edit a user, change status or roles** | Each Keycloak change (a group membership counts as one) is paired with the call that undoes it. A failing step reverses the earlier ones. The audit row is written only after every step succeeded. If an undo also fails, a `USER_SYNC_FAILED` audit row marks the user for a check in Keycloak |
| **Save a role's permissions** | One database transaction writes the rules and the audit row. Keycloak is only read, so there is no second step to fail |
| **Save a role's menus** | The audit row is written first inside a transaction, then the group's menu attributes, one Keycloak write. If that write fails, the audit row rolls back and the answer is `502`. Nothing else is written: no user is touched |
| **Save a role's access** | One database transaction: the audit row, the role's generated rows, and then the group's three attributes in one Keycloak call. If Keycloak fails, the transaction rolls back, so rows and audit row are gone and the answer is `502`: nothing changed. If the database commit fails after Keycloak succeeded (rare), the menus are new and the rows old: the role is *out of step* (a badge, and a Repair button that saves again) and the next start repairs it. There is no distributed transaction across Keycloak and the database |
| **Create, edit, delete a role** | Keycloak is the first or last step. Create: the role, then its group and the role mapping, then the audit row; if a step fails, the steps before it are undone (the role and group are removed again). Delete: the role's `api_permissions` rows and the audit row, then the group and the Keycloak role last, in one transaction, so a Keycloak failure rolls everything back |

Why this matters: CCE is a compliance platform, so "who gave this user access, and when" must be answerable from the
audit log even when a Keycloak call fails partway through.

---

## 7. Protocol management

Loading or retiring a protocol definition changes clinical matching, so only chosen users may do it, and a
`SUPER_ADMIN` decides who.

- **This service does not handle protocols.** The admin console calls `cce-protocol-service`
  (`/v1/protocol/protocol-definitions`) through the gateway, with the user's own token. The gateway route and its
  permission rules are the only gate.
- **What a user can do:** list and view protocol definitions, and, if the role holds the action, upload, retire or reindex one.
- **`SUPER_ADMIN`** gets the Protocols tab and the protocol rules from the migrations and from startup.
- **Any other role** can be made a protocol manager by a `SUPER_ADMIN`:
  1. Create the role.
  2. On its **Access** tab, tick **Protocols**, and the actions the role needs (**Upload**, **Retire**, **Reindex**). That one
     tick gives the tab and the exact protocol rules ([api-reference.md, Screens](api-reference.md#screens)).
  3. Give the role to users.

A role can hold the tab without an action: it then sees the list and the details, and has no Upload, Retire or Reindex button. The
console shows a button only to a role that holds the action; the gateway still refuses a call the role has no rule for.

**Menu rules** enforced by `PUT /roles/:id/menus` and `PUT /roles/:id/access`:

- `SUPER_ADMIN` must keep all three admin tabs (`409 ADMIN_MENU_REQUIRED`) and every other menu
  (`409 SUPER_ADMIN_MENU_REQUIRED`), so no one can lock every admin out.
- The **Users** and **Roles** tabs belong only to `SUPER_ADMIN` (`409 ADMIN_MENU_SUPER_ADMIN_ONLY`), because every call
  behind them needs `SUPER_ADMIN`. A protocol manager never sees them.
- The **Protocols** tab and the Insights menus can go to any role.

```mermaid
sequenceDiagram
    participant U as Admin console
    participant G as gateway-service
    participant P as cce-protocol-service
    U->>G: POST /v1/protocol/protocol-definitions + token
    G->>G: token valid? a rule allows POST here for this role?
    G->>P: forward
    alt valid and new
        P-->>U: 201, stored
    else rejected (not a PlanDefinition, already loaded)
        P-->>U: 400 or 422 with the reason, shown on the form
    else protocol service down
        G-->>U: 5xx, shown as "unavailable, nothing was uploaded"
    end
```

Locally, `cce-protocol-service` runs on port 8091, and `scripts/run-gateway-local.sh` routes `/v1/protocol/**` to it.

---

## 8. Setting up an environment

**The first `SUPER_ADMIN`.** It cannot be created through the console it unlocks, so it is set up in three parts:

1. The migration `V2__seed_super_admin_permissions.sql` adds `SUPER_ADMIN`'s gateway rules: every
   method on `/admin/v1/**`, and `GET`/`POST /v1/protocol/protocol-definitions/**`.
2. At startup, `RoleBootstrap` makes sure the `SUPER_ADMIN` role and its group exist in Keycloak as a system role with every menu.
3. Once per environment, `scripts/bootstrap-admin.sh <email>` gives the role to an existing Keycloak user, enables the
   account, marks it a system account (so no other admin can lock it out). It talks only to Keycloak, is safe to
   re-run, and is also the recovery tool. No named admin is ever put in a migration.

Any other role opens the admin console with no gateway rule of its own: the sidebar and header come from the login token.
It needs rules only for the calls behind its tabs ([§7](#7-protocol-management)).

**Database.** The service uses database `ccedb`, schema `public`, shared with the other CCE services
([§10.3](#103-one-shared-database)). Flyway creates `admin_audit_log` and adds `SUPER_ADMIN`'s rules at startup.

**Network.** Only the gateway should be reachable from outside the cluster. This service checks tokens itself, but
`cce-protocol-service` does not ([§12](#12-open-items)).

Step-by-step setup: [deployment-guide.md](deployment-guide.md).

---

## 9. Code layout and tests

```
controller/   HTTP only: request and response shapes, status codes
service/      business rules and transactions
repository/   database access (api_permissions, admin_audit_log)
entity/       the two tables, plus Role (a plain class: roles live in Keycloak)
security/     token checks and reading the caller from Keycloak
client/       every call to Keycloak
audit/        the only code that writes admin_audit_log
config/       Spring configuration
```

- Every Keycloak call goes through `client/` (`KeycloakGateway`, `IdentityDirectory`), so tests can replace Keycloak.
- Only `audit/` writes audit rows, so checking that every change is audited means reviewing one place.

**Tests.** Integration tests run against a real PostgreSQL database with Keycloak replaced by an in-memory fake
(`FakeRealm`, `FakeKeycloak`, `FakeIdentityDirectory`) in which users, roles and attributes really change, every call
is recorded, and any call can be made to fail. No test needs a running Keycloak. Point `DATABASE_URL` at a database of
their own, because Flyway migrates whatever database the tests use ([developer-setup.md](developer-setup.md)).

---

## 10. Design decisions

### 10.1 One tick sets the menu and its data

A role's menus and its API rules are set together, per screen ([§3.6](#36-screens-one-tick-for-the-menu-and-its-data)).

- **What this gives:** a menu can never show a screen whose data the gateway refuses, which was the usual mistake when the two were set
  separately; an admin thinks in screens (Dashboard, Protocols) and never types an API path; a release that changes a screen's APIs
  fixes every role.
- **What it costs:** menus and rules are no longer independent. A role cannot show a menu without its data, or hold a screen's data
  without its menu (the three data-only screens are the exception). The screen list in code has to be right: a wrong row reaches every
  role at once, which the tests on the list and the "Other API rules" section (an admin can add the missing rule to one role at once)
  are there to catch. Keycloak and the database cannot be written in one transaction, so a rare double failure leaves a role *out of
  step* until it is saved again or the service restarts.
- **Earlier design:** the menus and the permissions were never derived from each other: menus a soft control, permissions a hard one,
  with a Menus tab and a Permissions tab, so that a display mistake and a security mistake were never one edit. That separation
  protected against a derived mistake but let "menu on, data refused" happen, so it was replaced.
- **What stays separate:** the gateway still enforces `api_permissions`, and this service still checks `SUPER_ADMIN` itself, so hiding a
  menu is convenience and the rows are what protect an API.

### 10.2 The role name is permanent

A role's name is used unchanged in three places: in the console, as the Keycloak role name, and as
`api_permissions.permission_name`. So:

- The name cannot be changed after creation; renaming would orphan the role's permission rows.
- A new role is refused if its name is already a Keycloak role (`DUPLICATE_ROLE_NAME`) or already has
  `api_permissions` rows (`ROLE_NAME_RESERVED`), so it can never take over rules it did not create.
- The create form warns before saving, because the only fix for a wrong name is to delete the role and start over.

### 10.3 One shared database

`admin_audit_log` and `api_permissions` live in `ccedb`, schema `public`, next to every other CCE service's tables,
each service with its own Flyway history table (here `flyway_schema_history_admin`). The deployment files set
`POSTGRES_DB=ccedb` for every service. `api_permissions.id` stays a number (`BIGSERIAL`) to match the gateway, which
owns the table; any change to its columns must be agreed with the gateway's owners.

### 10.4 Role claim path

`JWT_ROLES_CLAIM_PATH` is set to the same value here and on `gateway-service`, so a role assigned in the console is the
role the gateway checks. The local default is `realm_access.roles` (realm roles). The CCE Rwanda production handover
documents `resource_access.gateway-service.roles` (client roles on `gateway-service`). gateway-service
`release-2.1.0` defaults to `resource_access.cce-gateway.roles`, and the dev environment uses that. Any other form
stops the service at startup.

### 10.5 Keycloak is the only store of users and roles

- Keycloak alone holds users and their role assignments. There is no second copy, in a table or on the user, because a
  second copy drifts. The menus live on each role's group and reach the token through a standard mapper
  ([§10.8](#108-menus-are-group-attributes-one-group-per-console-role)).
- This service writes role definitions, as realm or client roles depending on `JWT_ROLES_CLAIM_PATH`.
- The gateway's Keycloak role sync must be off where this module runs. gateway-service `release-2.1.0` turns it on by
  default, and it deletes every client role that has no `api_permissions` rows, including a role just made in the
  console ([deployment-guide.md](deployment-guide.md#the-gateways-keycloak-role-sync)).

Reason: the CCE Rwanda UAT and production deployment uses client roles on `gateway-service` with the sync switched off.
What this keeps: one identifier across systems, access managed from the console, the same configuration on both
services, a least-privilege service account, and every change audited.

### 10.6 No Swagger

The service serves no Swagger UI or OpenAPI spec. [api-reference.md](api-reference.md) is the contract.

Reason: no other CCE service (gateway, protocol, matcher, collector, insights) serves one, a generated spec with no
annotations adds little to the API reference, and it would be one more set of paths open without a token.

### 10.7 No profile or menus endpoint

There is no `GET /me`, `GET /me/menus` or `GET /menus`. Each console reads the signed-in user (`preferred_username`,
`sub`) and their menus from the login token, and keeps the list of menus in its own code ([§3.3](#33-menus)). The
consoles make fewer calls, and their sidebar and header work when this service is down.

### 10.8 Menus are group attributes, one group per console role

A role's menus are the attributes `cce_insights_menus` and `cce_admin_menus` on the role's group, and Keycloak's standard
*User Attribute* mapper, with *Aggregate attribute values* on, puts them into the token ([§3.3](#33-menus)). Earlier
designs: each menu a client role `menu-<key>` inside the console role (a composite role); then the menus as a role
attribute `cce_menus`, copied onto every user by this service and kept right by a sync job.

- **What this gives:** no `menu-*` client roles and no associated roles; no copy on any user; no sync job, timer or
  `MENU_SYNC_INTERVAL`; menus that always match the role, because Keycloak reads the group when it builds the token. It
  uses only standard Keycloak features, so a Keycloak upgrade needs no retest and nothing is installed in Keycloak.
- **What it costs:**
  - one extra Keycloak object per console role (n roles, n groups). The console never shows groups, and the service
    creates and deletes the pair together;
  - a user who holds a console role only directly, given in Keycloak's own screens, would have the permission but no
    menus. The startup repair moves such users into the group;
  - the group's role mapping must match where roles live: a realm role mapping for realm roles, a client role mapping
    for client roles (`JWT_ROLES_CLAIM_PATH`, [§10.4](#104-role-claim-path)).
- **Why not the alternatives:**
  - *a copy on each user* needs a sync job, can be out of date until it runs, and stops at the 1000-user read limit;
  - *a custom mapper* (a jar inside Keycloak) uses an extension point Keycloak marks as internal, must be installed in
    every environment's Keycloak (a custom image or a volume, plus `kc.sh build`) and retested at each Keycloak upgrade;
  - *composite menu roles* fill Keycloak's role screens with `menu-*` roles and associated roles.
- **Rules that keep it right:** only this service writes the groups; a role and its group are created and deleted
  together; the startup repair restores a missing group or membership. Roles and menus are edited only in the console.
- **Each claim only on its console's client.** The two menus mappers sit in each client's dedicated scope, not in the
  shared `cce-profile` scope, so the Insights token does not carry the admin menus or the other way round. Another client
  that should draw a console's menus (for example a test copy of a console) needs the same mapper; the realm script adds
  it when that client is named ([deployment-guide.md](deployment-guide.md#keycloak-realm-setup-once-per-environment)).

### 10.9 The Home page reads one summary

The admin console opens on a **Home** page instead of the first tab. It answers "what state is the console in, what needs
attention, what changed recently". Endpoint: [api-reference.md § Home dashboard](api-reference.md#home-dashboard).

- **One read, no new store.** `GET /dashboard` puts together what this service can already read: users and their
  `attention` from Keycloak, the console roles and their members from Keycloak, and the last audit rows. It keeps nothing
  and caches nothing; every call reads again.
- **`SUPER_ADMIN` only**, like every management endpoint. No new gateway rule: `SUPER_ADMIN` already holds `GET /admin/v1/**`.
- **Home is not a menu.** It has no menu key and nothing to assign in Keycloak. Every user with at least one admin tab sees
  it, and its cards follow their tabs: the users, roles and activity cards need the Users tab (which only `SUPER_ADMIN` can
  hold, so only `SUPER_ADMIN` calls `GET /dashboard`); the protocols card needs the Protocols tab. A user with only the
  Protocols tab sees only the protocols card.
- **Protocols are counted by the console, not here.** This service does not store or proxy protocols, so the console reads
  `cce-protocol-service` through the gateway with the user's own token, as the Protocols tab does. The console also warns
  about a protocol URL with more than one `ACTIVE` version (both versions keep enrolling patients).
- **Failed changes are listed, not only counted.** The `USER_PROVISIONING_FAILED` and `USER_SYNC_FAILED` rows of the last
  30 days come back with the username, the operation and Keycloak's reason, and whether the user exists now. A failed
  creation has no account any more (it was deleted again), so it could never show up in a filtered Users list; listing the
  rows on Home covers both kinds. A full, searchable history is the job of a later audit screen.
- **No settings checks.** Home does not report Keycloak's email server or brute-force settings: an admin cannot act on them
  from the console, and Keycloak's own screens show them. The only check is the database, to explain a card that cannot load.
- **Partial answers over failures.** The database parts are best effort (`DOWN` / `null`), so a database problem still shows
  the users and roles. Keycloak is required: without it the caller cannot be identified, so the call is a `502`.
- **Known limit:** the user counts come from the same 1000-user read as the Users list; `people.capped` says when that limit
  was reached.

---

## 11. Observability

Spring Boot Actuator with the Prometheus registry, set up like the other CCE services. Every metric carries the tag
`application="cce-admin-service"`. This service registers no metrics of its own: what it does is answer console calls,
and the standard request, connection-pool and JVM metrics already describe that. Names below are as Prometheus shows them.

| Metric | Type | Meaning |
|---|---|---|
| `http_server_requests_seconds` | timer (`_count`, `_sum`, `_max`) | Every request, tagged `method`, `uri` (the route, for example `/admin/v1/roles/{id}`), `status` and `outcome`. Filter on `uri=~"/admin/v1/.*"` to leave out Prometheus's own scrapes |
| `http_server_requests_seconds_count{status="502"}` | counter | Requests that failed because a Keycloak call failed (`KEYCLOAK_ERROR`), including reading the caller on every request |
| `hikaricp_connections_active`, `_idle`, `_pending`, `_max` | gauge | The database connection pool |
| `jvm_memory_used_bytes`, `jvm_memory_max_bytes` | gauge | Heap and non-heap memory |
| `process_cpu_usage`, `jvm_threads_live_threads` | gauge | CPU and threads |

What to alert on:

- **502 responses above zero.** Every request reads the caller from Keycloak, so a Keycloak outage or a revoked service
  account shows here first, and the console stops working.
- **5xx share above 1 % over 5 minutes.** Anything else failing.
- **`hikaricp_connections_pending` above zero for several minutes.** The pool is exhausted; requests are waiting for the
  database.
- **`up{job="cce-admin-service"}` at 0.** Prometheus cannot reach the service.

Health indicators in `/actuator/health`: `db` (PostgreSQL), `diskSpace` and `ping`, all Spring Boot's own. Keycloak has
no health indicator; its failures show as 502 responses above.

## 12. Open items

Everything above describes what is built. These are the questions still to be decided or checked, in one place:

| # | Item | Why it matters |
|---|---|---|
| 1 | **Token lifespan.** The realm's access token lives 12 h | The gateway trusts a token until it expires, so a removed role or a deactivated user keeps gateway access for up to 12 h. A shorter lifespan (for example 300 s) closes this; the consoles already renew silently. UAT's value is not known |
| 2 | **Token audience in this service.** `jwt.audience` is configured but not checked; the signature, issuer and expiry are | The gateway checks the audience. Adding the check here is a small change |
| 3 | **Production role setup.** Production reads roles from `resource_access.gateway-service.roles` | Check on UAT that console roles are client roles on `gateway-service` there, and that the `cce-profile` scope with the two menu mappers is on both console clients |
| 4 | **Existing direct roles.** Users today may hold single-purpose roles such as `INSIGHTS_READ`, granted directly in Keycloak | Decide whether console roles replace them or sit beside them, before go-live, so no one silently loses access |
| 5 | **Protocol audit** | Uploads and retires are recorded only in the protocol service's log. Decide where the audit belongs |
| 6 | **Token check in `cce-protocol-service`**, or a network policy so only the gateway can call it | Today any pod in the namespace can call it directly |
| 7 | **Kubernetes route and monitoring for this service** | The deployment files have no admin-service route, ingress, Prometheus scrape job or Grafana dashboard yet; the job and the dashboard file are ready ([deployment-guide.md, Health checks & monitoring](deployment-guide.md#health-checks--monitoring)) |
| 8 | **Gateway role sync.** gateway-service `release-2.1.0`, which runs on dev, keeps the `cce-gateway` client roles the same as `api_permissions`: it deletes roles without rules and rewrites role descriptions | Agree with the gateway team to switch it off where the admin module runs, or to have the console save a role's rules before the gateway's next reload ([deployment-guide.md](deployment-guide.md#the-gateways-keycloak-role-sync)) |
| 9 | **Can a retired protocol be restored?** The protocol API has no such call | Confirm with the protocol service team |
| 10 | **Not built in this release:** an audit log screen, a read-only auditor role, and enforcement of `facility_scope` (stored and shown only) | Planned for a later release |

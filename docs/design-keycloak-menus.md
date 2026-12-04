# Design — menus and roles live in Keycloak

**Status: built.** Which pages a role may see is kept in Keycloak and travels in the login token; the console
roles themselves are Keycloak roles too (section 5). The database keeps only `api_permissions` and
`admin_audit_log`. Background write-up with the options that were compared:
[Insights menus: from the admin service or from the login token?](https://claude.ai/artifact/FvfCFSjfUXq1KFyGW5uPd1).

## Contents

- [1. Why](#1-why)
- [2. The design](#2-the-design)
- [3. Behaviour](#3-behaviour)
- [4. Token lifespan](#4-token-lifespan)
- [5. Tables, and roles in Keycloak](#5-tables-and-roles-in-keycloak)
- [6. Impact on other parts](#6-impact-on-other-parts)
- [7. Moving existing data (one time, before the tables are dropped)](#7-moving-existing-data-one-time-before-the-tables-are-dropped)
- [8. Delivery](#8-delivery)
- [9. Open questions](#9-open-questions)

## 1. Why

Each person's menus are **in the login token**, so the consoles read them directly:

- no menus call to the admin service; a console's sidebar works even when the admin service is down;
- the sidebar and the gateway use the same token, so what a person sees and what the gateway lets them call match;
- the role → menu mapping lives in Keycloak beside users and roles: one place for "who may do what".

## 2. The design

**Keycloak decides which pages a person may see; each console's own code decides how they look.**

| Concern | Owner (source of truth) |
|---|---|
| People, their roles | Keycloak ([design-keycloak-users.md](design-keycloak-users.md)) |
| Which pages a role may see | **Keycloak**: each console role is a *composite* role containing its menu roles |
| The list of pages a role can be given | admin service code (`MenuCatalog`: key, console, label, path, icon, sort order), served read-only by `GET /admin/v1/menus` |
| A page's label, icon, path, order in a sidebar | **each console's code** (`cce-insights-ui`, `cce-admin-ui`), a copy of the same list |
| SUPER_ADMIN-only rules for the admin tabs | admin service code (section 3) |
| API access per role | `api_permissions` (gateway-service) |
| What happened | `admin_audit_log` |

**Menu roles.** Every page is a client role on its console's Keycloak client, named after its menu key with the
prefix `menu-`. There are 10:

| Client | Menu roles |
|---|---|
| `cce-insights-ui` | `menu-dashboard`, `menu-facilities`, `menu-compliance`, `menu-deviations`, `menu-patients`, `menu-events`, `menu-ingestion` |
| `cce-admin-ui` | `menu-admin-users`, `menu-admin-roles`, `menu-admin-protocols` |

The clients are configurable (`KEYCLOAK_INSIGHTS_MENU_CLIENT_ID`, `KEYCLOAK_ADMIN_MENU_CLIENT_ID`) and must match
each console's `VITE_MENU_ROLES_CLIENT`.

The admin console's **Home** page (improve/home-dashboard) is deliberately **not** a menu: it has no key and no menu role.
Everyone who holds at least one admin tab sees it, and its cards follow the tabs they hold
([architecture-overview.md §9.15](architecture-overview.md#915-home-dashboard-improvehome-dashboard)).

A realm that ran an older version may still have the client role `menu-admin-menus` on `cce-admin-ui` (for a
Menus tab the admin console no longer has). Nothing reads it, and the consoles ignore unknown keys. It can be
deleted by hand in Keycloak; that also removes it from every role that contained it.

**Composite roles.** A console role contains its menu roles, e.g. `FACILITY_ADMIN` → `menu-dashboard`,
`menu-facilities`. People are never given menu roles directly; they get them through their console roles. In
UAT/production, where console roles are client roles on `gateway-service` (`JWT_ROLES_CLAIM_PATH`), the composite is
set on that client role — composites may contain roles of other clients.

**The token.** Keycloak adds the effective menu roles itself, through the *User Client Role* mapper already in the
realm's `roles` scope (both console clients have full scope):

```json
"realm_access":    { "roles": ["FACILITY_ADMIN"] },
"resource_access": { "cce-insights-ui": { "roles": ["menu-dashboard", "menu-facilities"] } }
```

There is no stock mapper for data stored *on* a role (checked on Keycloak 26.5.4), which is why menus are roles and
not role attributes. A dedicated *User Client Role* mapper per console client with claim name `menus` is possible
for a shorter claim, but is not needed.

**The consoles.** Each keeps a fixed list in code — menu key → label, path, icon, position — and draws only the
keys the token holds, in that order. No menu key means "No access". The route guard uses the same keys.

**Admins.** On the admin console, each role's menus show as chips on the Roles list (one
`GET /roles/:id/menus` per role, so 1 + N calls) and are edited on Role detail → Menus tab. The API speaks in menu
keys: `PUT /roles/:id/menus` with `{ "menuKeys": [...] }`. On save the admin service writes the audit row, then adds
or removes that role's menu roles in Keycloak (Keycloak's `POST` / `DELETE /roles/{role}/composites`), each change
paired with its reversal (`KeycloakChangeSet`, through `MenuRoles`). If Keycloak fails, the changes are reversed and
the audit row rolls back (`502`).

## 3. Behaviour

| Behaviour | How it works |
|---|---|
| A role's menu change reaches the sidebar | at the next token renewal: when the console tab regains focus (forced, at most every 30 s), on sign-in, or at expiry |
| Consoles call the admin service for menus | never |
| Sidebar when the admin service is down | works |
| Rename, re-icon, re-order a page | a release (the lists are in code) |
| Hide a page for everyone temporarily | not offered (a Keycloak role has no on/off switch); remove the page from roles, or release |
| `SUPER_ADMIN`'s menus | must hold every page (`409 ADMIN_MENU_REQUIRED` / `SUPER_ADMIN_MENU_REQUIRED`); at startup `MenuRoleProvisioner` creates missing menu roles and gives `SUPER_ADMIN` any page it lacks |
| Users and Roles tabs on any other role | refused (`409 ADMIN_MENU_SUPER_ADMIN_ONLY`), because every call behind them is `SUPER_ADMIN`-only. Protocols and the Insights pages can go to any role |
| Unknown menu key in a save | `404` |

## 4. Token lifespan

The realm's access token lifespan is **43,200 s (12 h)**; the SSO session maximum is 36,000 s (10 h). Both consoles
renew silently near expiry (`updateToken(70)`) and also force a renewal when their tab regains focus
(`updateToken(-1)`, at most every 30 s), so a menu change shows up as soon as the person returns to the tab.

The gateway trusts the roles in the token and validates tokens locally. So a person whose role was removed, or who
was deactivated, keeps API access **through the gateway** until their access token expires (up to 12 h). The admin
service itself refuses them on their next call, because it reads Keycloak on every request. A shorter lifespan (for
example Keycloak's default of 300 s) would close that gap; see section 9.

## 5. Tables, and roles in Keycloak

| Table | State |
|---|---|
| `admin_audit_log` | kept (this service) |
| `api_permissions` | kept (gateway-service's table; this service writes rows) |
| `role_menus`, `menus` | dropped by Flyway V9 — the mapping is Keycloak composites; labels / icons / order are in code |
| `roles` | dropped by Flyway V10 — roles are Keycloak roles (below) |

Both tables are described in [data-dictionary.md](data-dictionary.md).

**Roles in Keycloak.** A console role is a Keycloak role of the configured pocket with the attribute
`cce_console_role=true`, so Keycloak's own roles (`default-roles-cce`, `offline_access`, `INSIGHTS_READ`, …) are
ignored. Where each field lives:

| Field | In Keycloak |
|---|---|
| `id` | the Keycloak role id |
| `name` | the Keycloak role name (immutable; also `api_permissions.permission_name`) |
| `displayName` | attribute `cce_display_name` (Keycloak's own description is set to the same text but never read back, because gateway-service's sync writes its own text there) |
| `description` | attribute `cce_description` |
| `isSystem` | attribute `cce_system=true` (as for system users) |
| `createdAt`, `updatedAt` | attributes `cce_created_at`, `cce_updated_at` (kept as attributes, so the role screens can show them) |

`RoleDirectory` is the only code that reads and writes them. Consequences:

- every Roles screen and every request's role check reads Keycloak (about one more Keycloak call per request; one
  call measured ~5 ms locally, not measured on a deployed Keycloak);
- a Keycloak outage stops role create / update / delete (`502`);
- the database no longer guards against leftovers, so the service deletes a role's `api_permissions` rows itself, in
  the same transaction, with the Keycloak delete last;
- the system-role protection is an attribute a Keycloak admin could edit by hand;
- a console role always exists in Keycloak, so there is no "role not in Keycloak yet" state.

Details: [architecture-overview.md §9.14](architecture-overview.md).

End state: Keycloak holds people, roles, role assignments and role → menus; the database holds `admin_audit_log` and
`api_permissions`; the consoles hold how menus look.

## 6. Impact on other parts

| Part | Impact |
|---|---|
| gateway-service | none (reads only the token's roles and `api_permissions`) |
| other CCE services | none (no service read `roles`, `menus` or `role_menus`) |
| Keycloak realm | 10 menu roles; composites on the console roles; role attributes (`cce_*`) on every console role |
| cce-admin-service | roles read and written in Keycloak (`RoleDirectory`); role menus as composites (`MenuRoles`); page list in `MenuCatalog`; `RoleBootstrap` and `MenuRoleProvisioner` at startup; SUPER_ADMIN-only tab rules |
| cce-admin-ui | sidebar from the token; fixed tab list in code; role menus as chips on the Roles list, edited on Role detail → Menus tab |
| cce-insights-ui | menus from the token; fixed page list in code |

## 7. Moving existing data (one time, before the tables are dropped)

Same rule as for people: copy first, drop after.

1. Create the menu roles.
2. For each row of `role_menus`, add the menu role to that role's composite.
3. Verify with Keycloak's client-scope *Evaluate* (generated token per user) and the e2e runner.
4. Only then start the version whose Flyway V9 drops `role_menus` and `menus`.
5. Copy every `roles` row into Keycloak as a flagged role (never overwriting what Keycloak already holds); check the
   log and a role's *Attributes* tab; only then deploy the version whose Flyway V10 drops `roles`.

The current version no longer contains these copy steps: an environment that still has rows in those tables must
first run the earlier builds ([deployment-guide.md](deployment-guide.md)). Both databases (app and Keycloak) have
backups in production — confirm the latest before each drop; a restore has not been tested.

## 8. Delivery

Built in stacked phases on branches `improve/keycloak-menus-0N-*` and merged.

## 9. Open questions

- Is it acceptable that the gateway keeps trusting a removed role or a deactivated account for up to 12 h? If not,
  shorten the realm's access token lifespan (for example to 300 s); the consoles already renew silently.
- What is UAT's access token lifespan?
- UAT check: composites on `gateway-service` client roles that contain `cce-insights-ui` / `cce-admin-ui` menu roles.

# Design change — menus come from the login token (improve/keycloak-menus)

**Status: proposed, waiting for review (Shashank, Mehul).** Branch `improve/keycloak-menus`, created from `demo-client` on
2026-12-02. So the reviewers can try a working version, the phases are being built on stacked branches (§8) — **none is
merged**; `demo-client` and the running demo are untouched (the branch runs on its own database copy and ports). Shared write-up with the comparison of options:
[Insights menus: from the admin service or from the login token?](https://claude.ai/artifact/FvfCFSjfUXq1KFyGW5uPd1).

## 1. Why

Today `cce-insights-ui` and `cce-admin-ui` ask the admin service for the signed-in person's menus on every page load
(`GET /admin/v1/me/menus`). The admin service reads the person's roles from Keycloak and the role → menu settings from its own
tables (`role_menus`, `menus`). The proposal (Shashank, 2026-12-02) is to put each person's menus **into the login token**, so the
consoles read them directly:

- no menus call to the admin service; a console's sidebar works even when the admin service is down;
- the sidebar and the gateway use the same token, so what a person sees and what they may call never disagree;
- the role → menu mapping lives in Keycloak beside users and roles, one place for "who may do what".

## 2. The design

**Keycloak decides which pages a person may see; each console's own code decides how they look.**

| Concern | Owner (source of truth) |
|---|---|
| People, their roles | Keycloak (unchanged) |
| Which pages a role may see | **Keycloak**: each console role is a *composite* role containing its menu roles |
| A page's label, icon, path, order | **the console's code** (`cce-insights-ui`, `cce-admin-ui`) |
| SUPER_ADMIN-only rules for the admin tabs | admin service code (unchanged rules, see §5) |
| API access per role | `api_permissions` (gateway-service, unchanged) |
| What happened | `admin_audit_log` (unchanged) |

**Menu roles.** Every page becomes a client role on its console's Keycloak client; the role name is today's `menu_key`
prefixed with `menu-`:

| Client | Menu roles |
|---|---|
| `cce-insights-ui` | `menu-dashboard`, `menu-facilities`, `menu-compliance`, `menu-deviations`, `menu-patients`, `menu-events`, `menu-ingestion` |
| `cce-admin-ui` | `menu-admin-users`, `menu-admin-roles`, `menu-admin-protocols` |

> **Update 2026-12-03.** The admin console's own read-only **Menus** tab was removed: the pages are static data (fixed in code), so
> listing them added nothing. Each role's menus are shown on the console's Roles list instead and still edited on the role's Menus tab.
> The page `admin-menus` therefore left the catalog, and `menu-admin-menus` is no longer created. A role made before this change may
> still contain it: nothing reads it (the console ignores unknown keys) and it can be deleted by hand in Keycloak (client `cce-admin-ui`,
> role `menu-admin-menus`; deleting it also removes it from every role that contained it).

**Composite roles.** A console role contains its menu roles, e.g. `FACILITY_ADMIN` → `menu-dashboard`, `menu-facilities`. People
are never given menu roles directly; they get them through their console roles. In UAT/production, where console roles are client
roles on `gateway-service` (`JWT_ROLES_CLAIM_PATH`), the composite is set on that client role — composites may contain roles of
other clients.

**The token.** Keycloak adds the effective menu roles itself, through the *User Client Role* mapper already in the realm's `roles`
scope (both console clients have full scope):

```json
"realm_access":    { "roles": ["FACILITY_ADMIN"] },
"resource_access": { "cce-insights-ui": { "roles": ["menu-dashboard", "menu-facilities"] } }
```

Optional: a dedicated *User Client Role* mapper per console client with claim name `menus`, for a shorter claim. There is no stock
mapper for data stored *on* a role (checked on Keycloak 26.5.4), which is why menus are roles and not role attributes.

**The consoles.** Each keeps a fixed list in code — menu key → label, path, icon, position — and draws only the keys the token
holds, in that order. No menu key means "No access". The route guard uses the same keys.

**Admins.** Nothing changes in how they work: the admin console's Roles → Menus tab ticks menus; on save the admin service adds or
removes that role's menu roles in Keycloak (`POST` / `DELETE /roles/{role}/composites`), paired with their reversal as user changes
are today (`KeycloakChangeSet`), and writes the audit row. The API speaks in menu keys (`PUT /roles/:id/menus` with
`{ "menuKeys": [...] }`), since the menus no longer have database ids.

## 3. Behaviour that changes

| Behaviour | Today | After |
|---|---|---|
| A role's menu change reaches the sidebar | next click | next token refresh: ~5 min once the token is shortened (§4); immediately after sign-out/in |
| Insights / admin console call `/me/menus` | every page load and tab focus | never |
| Sidebar when the admin service is down | "Could not load your menus" | works |
| Rename, re-icon, re-order a page | admin console Menus screen | a console release |
| Hide a page for everyone temporarily (`is_active`) | Menus screen toggle | not offered (no on/off switch on a Keycloak role); remove the page from roles, or release |
| Menus catalog screen in the admin console | edit label / icon / path / order / active | read-only list of the pages (decided in phase 4: kept, read-only) |

Decided (Rahul, 2026-12-02): labels, icons and order are fixed in each console's code; no catalog call.

## 4. Prerequisite: shorten the access token

The realm's access token lifespan is **43,200 s (12 h)**, locally and in `deploy-scripts/k8s/seeds/cce-realm.json` (UAT to confirm).
Both consoles already renew silently (`updateToken(70)` every 60 s), so a renewal only happens near expiry — every 12 h today.

- Set it to **300 s** (Keycloak's default). Renewal then runs about every 4 minutes with no visible effect.
- This also closes an existing gap: the gateway trusts the token's roles, so today a person whose role was removed, or who was
  disabled, keeps API access through the gateway for up to 12 h. The token also outlives the SSO session (max 10 h) today.
- Optional: force a renewal when a console tab regains focus (`updateToken(-1)`), so a change shows as soon as the person returns.

## 5. Tables

| Table | After |
|---|---|
| `admin_audit_log` | kept |
| `api_permissions` | kept (gateway-service's) |
| `role_menus` | **dropped (step 1, V9)** — the mapping lives in Keycloak composites |
| `menus` | **dropped (step 1, V9)** — labels / icons / order in the consoles' code; the list of menus to tick = the menu roles in Keycloak |
| `roles` | **moved to Keycloak (step 2, phase 6) and dropped by V10 (phase 7)** — both built — see below |

**Step 2 — `roles` into Keycloak** (optional, decided separately after step 1; **built in phase 6** on the stacked branch, not merged).
Its columns became: name → the Keycloak role name; display name, long description, `is_system`
(`cce_system=true`, as for system users), created / updated → role attributes (`cce_display_name`, `cce_description`, `cce_system`, `cce_created_at`,
`cce_updated_at` — kept as attributes rather than moved to the audit log, so the role screens look the same); "this is a console role" →
attribute `cce_console_role=true`, so Keycloak's own roles (`default-roles-cce`, `offline_access`, `INSIGHTS_READ`, …) stay ignored; `id` →
the Keycloak role id (ids of copied roles change). Cost: every Roles screen reads Keycloak (about one more Keycloak call per request; one
call measured ~5 ms locally, not measured on a deployed Keycloak), a Keycloak outage now stops role create / update / delete (`502`),
the database no longer guards against leftovers (the service deletes a role's `api_permissions` rows itself, in the same transaction, with the
Keycloak delete last), and the system-role protection is an attribute a Keycloak admin could edit by hand. Gone with the table:
`ROLE_NOT_SYNCED` (a console role always exists in Keycloak). Phase 7 then drops the table (V10). Details: [data-dictionary.md §1.2](data-dictionary.md),
[architecture-overview.md §9.14](architecture-overview.md).

End state after both steps: Keycloak holds people, roles, role assignments and role → menus; the database holds `admin_audit_log` and
`api_permissions`; the consoles hold how menus look.

## 6. Impact

| Part | Impact |
|---|---|
| gateway-service | none (reads only the token's roles and `api_permissions`) |
| other CCE services | none (no service reads `roles`, `menus` or `role_menus`) |
| Keycloak realm | token lifespan 300 s; 11 menu roles; composites for the existing roles; optional `menus` mappers; step 2: role attributes (`cce_*`) on every console role |
| cce-admin-service | phase 6: roles read and written in Keycloak (`RoleDirectory`), `RoleBootstrap` copies the old table once; Menus tab save / role create / role delete keep composites in Keycloak; `/me/menus` removed; `MenuService`, `MenuUnionService`, menu entities and repositories removed; the SUPER_ADMIN-only tab rules check composites; Flyway V9 drops `role_menus`, `menus` (step 2: V10 drops `roles`); about 9 test classes rewritten |
| cce-admin-ui | sidebar from the token; fixed tab list in code; Menus catalog pages removed; role Menus tab lists menu roles from the service |
| cce-insights-ui | menus from the token; fixed page list in code (already present as `STATIC_NAV_ITEMS` / `GOVERNED_PATHS`); `useMyMenus` / `/me/menus` removed |
| docs | this page, data dictionary, architecture, API reference, flow diagrams, both consoles' docs |

## 7. Moving existing data (one time, before the tables are dropped)

1. Create the 11 menu roles.
2. For each row of `role_menus`, add the menu role to that role's composite. Today: `FACILITY_ADMIN` → dashboard, facilities;
   `PROTOCOL_MANAGER` → admin-protocols; `SUPER_ADMIN` → all 11.
3. Verify with Keycloak's client-scope *Evaluate* (generated token per user) and the e2e runner.
4. Only then start the version whose Flyway V9 drops the tables (same rule as `users`: copy first, drop after).
5. Step 2 (`roles`) follows the same rule: the phase-6 build copies every `roles` row into Keycloak at startup (`RoleBootstrap`, once in effect,
   never overwriting what Keycloak already holds); check the log and a role's *Attributes* tab; only then deploy phase 7 (V10 drops the table).
   Both databases (app and Keycloak) have backups in production — confirm the latest before each drop; a restore has not been tested.

## 8. Phases (each a branch stacked on the previous one; the system works end to end after each)

| # | Branch | What | Test |
|---|---|---|---|
| 1 | `improve/keycloak-menus` | this design, reviewed and agreed | review |
| 2 | `…-02-short-token` | **built, not merged** (deploy-scripts). Realm seed 12 h → 300 s; consoles renew on tab focus (phase 4). Local demo realm unchanged: the branch consoles use test copies of the clients with a 300 s lifespan | consoles stay signed in; a menu change shows within 5 min |
| 3 | `…-03-menu-roles` | **built, not merged.** Page list fixed in code (`MenuCatalog`); `PUT /roles/:id/menus` saves composites in Keycloak, in menu keys; `GET /menus` read-only (`PUT /menus/:id`, `/menus/order` removed); one-time startup copy of `role_menus`, SUPER_ADMIN always holds every page; `/me/menus` still answers (reads composites, `id` = menu key) | tokens carry the menu roles; Insights unchanged; the admin console's Role → Menus tab and Menus screen need phase 4 (menu keys instead of ids) |
| 4 | `…-04-consoles-read-token` | **built, not merged** (cce-insights-ui, cce-admin-ui). Both consoles draw menus from the token (`VITE_MENU_ROLES_CLIENT`), fixed label/icon/order lists in code; renew on tab focus; the admin console's Role → Menus tab uses menu keys and the Menus screen is a read-only list | role menu change shows after refresh |
| 5 | `…-05-drop-menu-tables` | **built, not merged.** `/me/menus` and the menu entities removed; Flyway V9 drops `role_menus`, `menus`; startup copy removed (phase 3 must run once before); docs; e2e runner reads the token | full test suite on a copy and on an empty database (V1–V9); e2e |
| 6 | `…-06-roles-in-keycloak` (optional) | **built, not merged.** Roles are Keycloak roles flagged `cce_console_role` (`RoleDirectory`, `KeycloakGateway.listRoles/findRole/saveRole`); `RoleBootstrap` flags SUPER_ADMIN and copies the `roles` table once at startup; create / update / delete are Keycloak-first or -last (`502` on failure); `ROLE_NOT_SYNCED` removed; bootstrap script and e2e runner updated. The `roles` table is left in place (unused) | full test suite on a copy (193 tests); e2e 73/0 against the real realm |
| 7 | `…-07-drop-roles-table` | **built, not merged.** Flyway V10 drops `roles`; the one-time copy is removed from `RoleBootstrap` (phase 6 must run once before); `ensureConsoleRole` loses its date parameters; docs (data dictionary: `admin_audit_log` is the only owned table) | full test suite on a copy of `ccedb` (190) and on an empty database with only gateway's `api_permissions` schema (189/190; the one miss needs gateway-seeded permission rows); e2e 73/0 against the real realm with the table dropped |

## 9. Open questions

- Is "a menu change shows within ~5 minutes" acceptable, or must it be instant? (If instant: keep today's flow.)
- What is UAT's access token lifespan, and can it be set to 300 s there?
- Step 2 (`roles` into Keycloak): built as phase 6 after the go-ahead from Rahul (he accepted the extra Keycloak calls); Shashank still to confirm, or keep the `roles` table and stop at phase 5.
- UAT check: composites on `gateway-service` client roles that contain `cce-insights-ui` / `cce-admin-ui` menu roles.

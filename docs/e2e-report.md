# End-to-end report

> **Snapshot, not current results.** Two recorded runs: 2026-11-27 on `demo-client`, when people, roles and menus were still in
> database tables, and 2026-12-01 after people moved into Keycloak (roles and menus still in tables). Neither run covers the current
> code, where roles and menus also live in Keycloak (Flyway V9, V10) and a role's pages come from the login token. The runner
> `scripts/e2e/run_e2e.py` has been updated for that: S1, S7, S9 and F2 now check the token's menu roles instead of
> `GET /me/menus`, which no longer exists. Re-run it for current results. Results below are kept as they were recorded; notes in
> *italics* mark what has changed since.

Run date: 2026-11-27 · Result: **55 checks passed, 0 failed, 4 informational** · Runtime: about 30 seconds.

The 2026-11-27 run covered scenarios S1–S9, the failure paths and the open question Q3, against the **real local
stack**: Keycloak, Postgres (`ccedb`), `cce-admin-service`, `gateway-service`, `cce-protocol-service` and
`cce-insights-service`. Nothing is mocked. The runner is [`scripts/e2e/run_e2e.py`](../scripts/e2e/run_e2e.py)
(how to run it: [developer-setup.md](developer-setup.md#end-to-end-run)).

## Contents

- [What was and was not covered](#what-was-and-was-not-covered)
- [Findings](#findings)
- [Results](#results)
- [Re-run after people moved into Keycloak (2026-12-01)](#re-run-after-people-moved-into-keycloak-2026-12-01)
- [How the run protects your data](#how-the-run-protects-your-data)
- [Browser click-through (manual)](#browser-click-through-manual)

## What was and was not covered

| Covered by the runner (API level) | Not covered — needs a person in a browser |
|---|---|
| Every console endpoint behind S1–S9, with real Keycloak tokens | How the screens look and read (copy, spacing, icons, dimmed and locked states) |
| Keycloak side effects (account, realm roles, disabled state) checked in Keycloak itself | The themed sign-in and sign-out redirects, the "Update password" screen |
| Audit rows counted per mutating call | Drag-and-drop ordering, the icon picker (the Menus screen; since removed), the Roles Edit/View links |
| The gateway: allow, refuse, CORS, two claim paths | Real latency, and the "No access" and error screens in `cce-insights-ui` |
| S6 by stopping the real gateway (retired since) | S7's upload of a real protocol (the runner proves the gateway allows the POST; it does not create a protocol) |

A browser click-through checklist is at the end of this page.

## Findings

1. **Q3 is confirmed, not hypothetical.** The deployed gateway reads `resource_access.gateway-service.roles`
   (`deploy-scripts/k8s/base/services/gateway-service.yaml`); the console assigns **realm** roles, and the local gateway reads
   `realm_access.roles`. With the deployed setting, a user created through the console with a working role is **refused at the
   gateway (403)**; the same user is allowed once the same role also exists as a **client role on `gateway-service`** and is mapped to
   them. Everything that reads the database (the admin console, the Insights sidebar) looks correct throughout, so the
   problem would show only as failed data calls. *Since then the service itself writes roles to the place
   `JWT_ROLES_CLAIM_PATH` names, so with the same setting on both services a console role is a client role on `gateway-service`.*
   See the Q3 row of the open-questions table in [architecture-overview.md](architecture-overview.md).
2. **The same deployed file says the permission sync is off** ("CCE does not call it"). The console's role flow depends on it:
   saving a role's permissions calls the sync (a failed sync is `502 KEYCLOAK_SYNC_FAILED`), and creating a user with a role
   refuses a role that is not yet a Keycloak realm role (`409 ROLE_NOT_SYNCED`). Locally both work because the sync is on. **Not
   verified against the real UAT or production gateway**; it must be checked there before relying on custom roles. *No longer
   applies: the service no longer calls the gateway's sync. It creates roles in Keycloak itself, and the gateway re-reads
   `api_permissions` on a timer. `ROLE_NOT_SYNCED` no longer exists.*
3. **The `/me` permission rows are what makes the sidebar load through the gateway** (F2). A role without
   `GET /admin/v1/me` and `GET /admin/v1/me/menus` is refused at the gateway, while the same calls straight to the admin
   service work — which is why the local setup (the Insights dev server bypasses the gateway) never shows it. *`/me/menus` no
   longer exists; the current runner checks only the `GET /admin/v1/me` row.*
4. **Gateway error shapes are not clean (F3).** An unknown route answers `500` with a body saying `404 NOT_FOUND`, and a request with
   no token answers `500 Invalid Authorization header`, not `401`. The UIs already treat these as failures; the status codes belong to
   gateway-service and were not changed.
5. **What held up:** every mutating call wrote exactly one audit row; a repeated identical role change wrote none; a deactivated
   user lost token access at once and kept their roles; a limited user is refused by the service itself even with the gateway
   bypassed (S8); a role with no menus gets an empty list; the same token sees a menu change straight away (S9); a failed sync
   keeps the saved rows and re-syncs after recovery (S6). *S9 and S6 have changed since: menus are in the login token, so a change
   shows after the token is renewed, and S6 is retired.*

## Results

### Setup

| Result | Check |
|---|---|
| PASS | direct-grant switch on cce-admin-ui turned on for the run |
| PASS | SUPER_ADMIN bootstrap user can call /me |
| PASS | test gateway A (realm_access.roles) up on 8190 |
| PASS | test gateway B (resource_access.gateway-service.roles) up on 8191 |

### S1 — Sidebar for a real role

| Result | Check |
|---|---|
| PASS | role with 2 insights menus and 3 permission rows saved + synced |
| PASS | user created with that role |
| PASS | GET /me/menus (service direct) returns exactly the role's 2 menus |
| PASS | same call through the gateway (realm-role path) works |
| PASS | SUPER_ADMIN's admin console sidebar has the 4 admin tabs |

### S2 — Admin onboards a user with roles

| Result | Check |
|---|---|
| PASS | POST /users returns 201 with the role |
| PASS | Keycloak account created |
| PASS | Keycloak realm role mapped |
| PASS | local users row + user_roles row exist *(tables dropped since, V8)* |
| PASS | exactly one USER_CREATED audit row |
| PASS | duplicate email refused with 409 |

### S3 — Admin creates and configures a role

| Result | Check |
|---|---|
| PASS | role created (201) |
| PASS | menus saved |
| PASS | permissions saved and gateway sync SYNCED |
| PASS | role exists in Keycloak as a realm role after the sync |
| PASS | each of the 5 mutating role calls wrote exactly one audit row |

### S4 — Admin changes a user's roles

| Result | Check |
|---|---|
| PASS | role replaced A -> B (200) |
| PASS | Keycloak: A removed, B added, other mappings untouched |
| PASS | one USER_ROLES_UPDATED audit row |
| PASS | same set again is a no-op: 200 and no new audit row |

### S5 — Admin deactivates (and reactivates) a user

| Result | Check |
|---|---|
| PASS | deactivate (200) |
| PASS | Keycloak account disabled |
| PASS | role assignments kept |
| PASS | disabled user can no longer get a token |
| PASS | one USER_DEACTIVATED audit row |
| PASS | reactivation restores access without re-selecting roles |

### S6 — Gateway sync fails, then re-sync

*Retired: the service no longer calls the gateway's sync.*

| Result | Check |
|---|---|
| PASS | gateway down: permission save answers 502 KEYCLOAK_SYNC_FAILED |
| PASS | rows stayed saved in the database despite the failed sync |
| PASS | gateway back: POST /roles/:id/sync re-syncs successfully |

### S7 — Admin grants protocol access

| Result | Check |
|---|---|
| PASS | custom role with the Protocols tab and the 4 permission rows saved + synced |
| PASS | signed-in user's admin sidebar is ONLY Protocols |
| PASS | GET protocols through the gateway is allowed |
| PASS | POST protocols is allowed by the gateway (answer is NOT 401/403; an invalid body is rejected by the protocol service itself) |

### S8 — A limited user is really limited

| Result | Check |
|---|---|
| PASS | service refuses /admin/v1/users for the limited user even with the gateway bypassed |
| PASS | gateway refuses /admin/v1/users for the limited user |
| PASS | service refuses /admin/v1/roles for the limited user even with the gateway bypassed |
| PASS | gateway refuses /admin/v1/roles for the limited user |
| PASS | service refuses /admin/v1/menus for the limited user even with the gateway bypassed |
| PASS | gateway refuses /admin/v1/menus for the limited user |

### S9 — Role-aware Insights

| Result | Check |
|---|---|
| PASS | user holding only Dashboard gets exactly [Dashboard] |
| PASS | an Insights data call through the gateway works for that role |
| PASS | after an admin ticks Events, the SAME token sees [Dashboard, Events] (database, not the login ticket) *(now: only a renewed token does)* |
| PASS | a user whose role has no menus gets an empty list (the UI shows 'No access') |

### F1 — User in Keycloak but not in the admin table (Q4)

| Result | Check |
|---|---|
| PASS | a Keycloak-only user (not in admin users table) is refused by /me (Q4) |

### F2 — Role without the /me permission rows

| Result | Check |
|---|---|
| PASS | a role WITHOUT the /me permission rows is refused at the gateway (empty sidebar in the UI) |
| PASS | the same call straight to the admin service works (why local never shows the problem) |

### F3 — Gateway answers for unknown route / no token

| Result | Check |
|---|---|
| info | unknown gateway route answers: `500 {'message': '404 NOT_FOUND "No static resource v1/does-not-exist."', 'status': 5` |
| info | no token at all answers: `500 {'message': 'Invalid Authorization header', 'status': 500}` |

### F4 — CORS

| Result | Check |
|---|---|
| PASS | a browser POST from an origin not in ALLOWED_ORIGINS is refused |
| PASS | the same POST from an allowed origin is judged on its token/permissions instead (not blocked by CORS) |

### Q3 — Production-style role claim path

| Result | Check |
|---|---|
| info | token claims of a console-created user: `{'realm_access': {'roles': ['E2E_S1_73F659', 'default-roles-cce', 'offline_access', 'uma_authorization']}, 'resource_access': ['account']}` |
| PASS | gateway A (realm roles, local default): the console-assigned role works |
| PASS | gateway B (client roles, as deployed in k8s): the SAME user is refused |
| info | after adding the client role, token has: `{'roles': ['E2E_S1_73F659']}` |
| PASS | gateway B: with the client role on gateway-service the user is allowed |

## Re-run after people moved into Keycloak (2026-12-01)

The sections above record the 2026-11-27 run on `demo-client`. On the branch where people live only in Keycloak the runner was
changed and run again (2026-12-01): **68 checks passed, 0 failed, 5 informational**, about 41 seconds, against the
branch service on port 8095 and its own database `ccedb_kc` (the old `users` / `user_roles` tables were already dropped there, so the service demonstrably
does not need them). Run it with `ADMIN=http://localhost:8095 DB_NAME=ccedb_kc GATEWAY_JAR=… python3 -I scripts/e2e/run_e2e.py` (see
[developer-setup.md](developer-setup.md#end-to-end-run)). Per scenario: setup 4, S1 5, S2 6, S3 5, S4 4, S5 6, P5 14 (attributes, token claim,
attention, audit snapshot — added in phase 5), S7 4, S8 6, S9 4, F1 3, F2 2, F4 2, Q3 3 passed; F3 (2), Q3 (2) and S6 (1) are informational.

What changed in the runner:

- **Bootstrap:** the driving `SUPER_ADMIN` is a Keycloak user holding the role — no database rows. The console's id for a person is their Keycloak id (checked in S2).
- **S2 / S5:** "local users row + user_roles row exist" and "role assignments kept" now check Keycloak (the person holds the role, and still does after deactivation).
- **F1 (was "Keycloak-only user is refused by `/me`, Q4"):** a person created directly in Keycloak with no role now gets `/me` `200` with no roles, is refused the management endpoints (`403`), and **is listed** in `GET /users` — no import step.
- **S6 retired:** it stopped the gateway and expected `502` on saving permissions because the console called the gateway sync. This version never calls it, so the scenario is now an informational note.
- **Cleanup:** it deletes the audit rows of the driving admin, the `E2E_*` roles and their rows, and **every Keycloak user the console created** (earlier runs left some behind because users created through the API were not tracked; those leftovers were removed by hand). The run ends with 0 leftover roles, permission rows and `e2e-*` Keycloak users.
- **Service account:** the run needs `cce-admin-service` to hold `manage-realm` (roles are realm roles locally); without it S1/S3 fail with `HTTP 403` creating the role. The same applies after granting it: restart the service (cached token).

The Q3 claim-path checks still pass unchanged: with the production claim path (client roles on `gateway-service`) a user holding only the realm role is refused by the gateway; the fix in this branch is that the service itself follows `JWT_ROLES_CLAIM_PATH` — shown in the phase 4 client-mode test, not by this runner, which runs the service in realm mode.

## How the run protects your data

The runner creates only `e2e-*` users, `E2E_*` roles and their permission rows, removes them (and the audit rows they caused) at the end,
turns `cce-admin-ui`'s direct-access-grants switch on for the run and puts it back to its original value, and finishes by asking
your own gateway (`GW_MAIN`, port 8090) to reload, so no test rows remain loaded. After the recorded runs the leftover counts were 0
users, 0 roles and 0 permission rows. The 2026-11-27 run's S6 stopped the gateway on port 8090 for about a minute and restarted it;
the current runner no longer does.

## Browser click-through (manual)

Use two private windows (the admin console and Insights share one sign-in session).

- [ ] `http://localhost:3002` redirects to the themed admin sign-in; sign in as a SUPER_ADMIN; the sidebar shows Users, Roles, Protocols
- [ ] Roles: each role lists its pages; custom roles show **Edit**, SUPER_ADMIN shows **View**; SUPER_ADMIN's pages are all ticked and locked
- [ ] Users: create a user with a role (the invite email step is not part of the automated run)
- [ ] `http://localhost:3001` redirects to the Insights sign-in; a role with two menus sees exactly those; a typed address for another page redirects
- [ ] Change that role's menus in the admin console, return to the Insights tab: the sidebar updates once the token is renewed (within the token lifespan), without signing in again
- [ ] A role with no menus sees "No access"; sign out returns to the app root, not a blank page
- [ ] Protocols: list, view, upload and retire a protocol as a SUPER_ADMIN and as a role holding only the Protocols tab

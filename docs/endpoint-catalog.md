# Endpoint Catalog — what each endpoint is for, who calls it, and what happens behind it

One page that answers, for every endpoint of the admin service: **why it exists, who may call it, which console and screen calls it, and what
the service does behind it** (Keycloak, the database, or nothing). Request and response shapes, error codes and edge rules stay in
[api-reference.md](api-reference.md); this page is the map that points into it.

Base path `/admin/v1`. Every endpoint except `GET /health` needs a Bearer JWT. Every endpoint except `GET /me` needs the `SUPER_ADMIN` role, which
the service reads **from Keycloak on every request** rather than trusting the token (see
[api-reference.md → Authorization](api-reference.md#authorization-milestone-7)). Deployed, calls from the consoles pass through the gateway first,
which also checks the caller's role against `api_permissions`.

**SA** below means `SUPER_ADMIN`. "Admin console" is `cce-admin-ui`.

---

## 1. The 20 endpoints at a glance

### Current user and operations

| Endpoint | Why it exists | Who may call | Called from (admin console) | What happens behind it |
|---|---|---|---|---|
| `GET /me` | Tells the console who is signed in: username, console roles, facility scope | Any signed-in user who is enabled in Keycloak; no role needed | The header "Signed in as … (roles)" on every page (`useMe` in `App.tsx`); User detail, to hide *Deactivate* on your own account | Keycloak: reads the caller by the token's `sub`, keeps only console roles. A disabled or unknown user is refused (`403`) before this runs |
| `GET /health` | Liveness check for probes and humans | Anyone, no token | Neither UI calls it | A fixed answer. No Keycloak, no database |
| `GET /menus` | The catalog of pages a role can be given (10 pages: 7 Insights, 3 admin) | SA | Roles list (labels for each role's menu chips) and Role detail → Menus tab (the checkboxes), through `useMenuCatalog` | Nothing external: the list is fixed in `MenuCatalog.java`. Each row is `menuKey, console, label, path, icon, sortOrder`; Keycloak holds only the key (as the role `menu-<key>`) and a copy of the label |

### Users

| Endpoint | Why it exists | Who may call | Called from (admin console) | What happens behind it |
|---|---|---|---|---|
| `GET /users` | List people, filtered and paged | SA | Users list | Keycloak: list roles, the members of each console role, search users (up to 1000), and credentials only for people who could need attention. Filtering, sorting and paging happen in the service. See [flow-diagrams.md Flow 7](flow-diagrams.md) |
| `POST /users` | Create a person and invite them | SA | New user page | Keycloak: create the account, set `facility_scope`, assign roles, send the invitation email. Undone if a step fails. Audit `USER_CREATED`. See Flow 2. Only `username` and `email` are required |
| `GET /users/:id` | One person, with roles and attention state | SA | User detail page (also re-read after every save) | Keycloak: the user, their role mappings, and credentials when needed |
| `PUT /users/:id` | Edit profile: name, email, facility | SA | User detail → Profile | Keycloak: update the user and the `facility_scope` attribute. A changed email is marked unverified and a `VERIFY_EMAIL` mail is sent. A blank name clears it. Audit `USER_UPDATED` |
| `PATCH /users/:id/status` | Deactivate or reactivate | SA | User detail → Status | Keycloak: set `enabled`; on deactivate also end the person's sessions. Refused for system accounts, for yourself, and for the last active SUPER_ADMIN. Audit |
| `PUT /users/:id/roles` | Replace a person's roles | SA | User detail → Roles | Keycloak: assign only the added roles and remove only the removed ones. Same guards as above. Audit `USER_ROLES_UPDATED`. See Flow 3 |
| `POST /users/:id/reset-password` | Send the invitation or a password-reset email | SA | User detail → Password & invitation; Users list "Resend invite / reset / verification" buttons | Keycloak sends one email (`VERIFY_EMAIL` + `UPDATE_PASSWORD`, link valid 72 h). The service stamps `cce_reset_sent_at` and audits. No password ever passes through the service. Refused for a deactivated person |

### Roles

| Endpoint | Why it exists | Who may call | Called from (admin console) | What happens behind it |
|---|---|---|---|---|
| `GET /roles` | List the console roles | SA | The role pickers on New user, User detail and the Users list filter; the Roles list; Role detail; the Permissions tab (`useRoles`) | Keycloak: list roles, keep those flagged `cce_console_role=true` |
| `POST /roles` | Create a console role | SA | Roles list → New role | Keycloak: checks the name is free (also against `api_permissions`), then creates the role with the console attributes. Audit `ROLE_CREATED` |
| `GET /roles/:id` | One role | SA | Role detail, Permissions tab | Keycloak: reads the role list and picks the id |
| `PUT /roles/:id` | Change a role's display name and description | SA | **No screen calls it today.** The API supports it; the role screens have no edit form | Keycloak: updates the role's attributes. System roles are refused. The name itself never changes |
| `DELETE /roles/:id` | Delete a role | SA | Roles list → Delete | Refused while anyone holds the role and for system roles. Otherwise deletes the role's `api_permissions` rows and writes the audit row, then deletes the Keycloak role last, in one transaction |
| `GET /roles/:id/menus` | The pages a role shows | SA | Roles list (a chip row, **one call per role**) and Role detail → Menus tab | Keycloak: the role's menu roles on each console client (two calls per role) |
| `PUT /roles/:id/menus` | Replace the pages a role shows | SA | Role detail → Menus → Save | Keycloak: add or remove only the menu roles that differ, each paired with its reversal. Audit `ROLE_MENUS_UPDATED`. Rules `ADMIN_MENU_REQUIRED`, `SUPER_ADMIN_MENU_REQUIRED`, `ADMIN_MENU_SUPER_ADMIN_ONLY`. People see the change at their next token renewal or sign-in |
| `GET /roles/:id/permissions` | The role's gateway rules (method + URL pattern) | SA | Role detail → Permissions tab | Database: the `api_permissions` rows where `permission_name` is the role name |
| `PUT /roles/:id/permissions` | Replace the role's gateway rules | SA | Permissions tab → Save | Database: diff the rows and write the audit row in one transaction. Then Keycloak: make sure the role exists. The gateway re-reads the rows on its own timer (default 15 s). A Keycloak failure keeps the saved rows and answers `502`. See Flow 4 |
| `POST /roles/:id/sync` | Re-save the role in Keycloak after a failed step | SA | Permissions tab → Re-sync | Keycloak: make sure the role exists with its display-name description. It no longer calls the gateway. See Flow 5 |

---

## 2. Who calls the admin service

| Caller | What it calls | Notes |
|---|---|---|
| **Admin console** (`cce-admin-ui`) | Everything above except `GET /health` | Deployed: through the gateway with the user's token. Local dev: the Vite dev server forwards `/admin/v1` straight to the service on :8085 (set `ADMIN_SERVICE_URL` to go through the gateway) |
| **Insights UI** (`cce-insights-ui`) | **Nothing.** It takes its menus from the login token | It talks to the insights service only |
| **Gateway** | Nothing | It only forwards the consoles' calls. The admin service never calls the gateway either; the gateway reads `api_permissions` itself |
| **E2E runner** (`scripts/e2e/run_e2e.py`) | All of them, against a running service and Keycloak | Test tool, not a product caller |
| **Probes and people** | `GET /health`, and Swagger at `/swagger-ui.html` | Swagger has no Authorize button yet, so only the open endpoints can be tried there |

---

## 3. Other APIs the consoles call (not served by the admin service)

**Admin console → gateway → protocol service** (the Protocols tab; the admin service is not involved). Allowed by `api_permissions` rows, not by
`SUPER_ADMIN`:

| Endpoint | Why | Screen |
|---|---|---|
| `GET /v1/protocol/protocol-definitions` | List protocols (paged, newest first) | Protocols list |
| `GET /v1/protocol/protocol-definitions/{id}` | One protocol | Protocol detail |
| `POST /v1/protocol/protocol-definitions` | Upload a protocol | Upload page |
| `POST /v1/protocol/protocol-definitions/{id}/retire` | Retire a protocol | Protocol detail |

In the demo realm `PROTOCOL_MANAGER` has rows for all four and `PROTOCOL_VIEWER` for `GET` only. Details: [api-reference.md → Protocols](api-reference.md#protocols-milestone-8).

**Insights UI → insights service** (`/v1/insights/**`, through the gateway when deployed): the dashboards, compliance, deviations, events and
ingestion data. That API is documented in `cce-insights-ui/docs/api-integration.md` §3.

---

## 4. What the admin service calls in Keycloak

Everything above reaches Keycloak through one class, `AdminClientKeycloakGateway`, using the `keycloak-admin-client` library. The service signs in
as the service account `cce-admin-service` (`client_credentials`) and sends the token on every call. Paths are relative to
`/admin/realms/cce`.

| Gateway method | Keycloak Admin REST call(s) |
|---|---|
| sign in | `POST /realms/cce/protocol/openid-connect/token` |
| `createUser` | `POST /users` → `201` + `Location` header |
| `getUser` | `GET /users/{id}` |
| `listUsers` | `GET /users?search=*&first=0&max=1000&briefRepresentation=false` |
| `findUserId` | `GET /users?username=…&exact=true` |
| `updateUser`, `setEnabled`, `setAttributes` | `GET /users/{id}`, then `PUT /users/{id}` with the full user |
| `deleteUser` (undo only) | `DELETE /users/{id}` |
| `logoutUser` | `POST /users/{id}/logout` |
| `sendActionsEmail` | `PUT /users/{id}/execute-actions-email?client_id=…&redirect_uri=…&lifespan=…` with the list of required actions |
| `passwordCreatedAt` | `GET /users/{id}/credentials` |
| `rolesOf` | `GET /users/{id}/role-mappings/realm` |
| `assignRoles`, `removeRoles` | `GET /roles/{name}` per role, then `POST` or `DELETE /users/{id}/role-mappings/realm` |
| `usersInRole` | `GET /roles/{name}/users?first=0&max=1000` |
| `listRoles` | `GET /roles?first=0&max=1000&briefRepresentation=false` (the full form, because the short one omits attributes) |
| `findRole`, `ensureRole`, `saveRole` | `GET /roles/{name}`, then `POST /roles` or `PUT /roles/{name}` |
| `deleteRole` | `DELETE /roles/{name}` |
| client lookup | `GET /clients?clientId=cce-admin-ui` (and `cce-insights-ui`), cached after the first call |
| `ensureClientRole` | `GET /clients/{uuid}/roles/{name}`, then `POST /clients/{uuid}/roles` |
| `clientRoleComposites` | `GET /roles/{name}/composites/clients/{uuid}` |
| `addClientRoleComposites`, `removeClientRoleComposites` | `GET /clients/{uuid}/roles/{name}` per menu role, then `POST` or `DELETE /roles/{name}/composites` |

Realm roles are used when `JWT_ROLES_CLAIM_PATH` is `realm_access.roles` (the default); with a `resource_access.<client>.roles` path the same
calls go to that client's roles instead. Each management request also pays for the identity check: the service reads the caller and the role list
from Keycloak before the endpoint runs.

---

## 5. Worth knowing

- **`PUT /roles/:id` has no caller.** A role's display name and description can be changed through the API but not from the console.
- **The Roles list costs `1 + N` calls.** `GET /roles` once, then `GET /roles/:id/menus` for every role (two Keycloak reads each) to draw the menu chips.
- **Menus are not asked of this service at sign-in.** Each console reads its menus from the token; `GET /menus` and `GET /roles/:id/menus` are only for the
  admins editing roles. See [design-keycloak-menus.md](design-keycloak-menus.md).
- **The gateway and the service both check the role**, independently: the gateway by `api_permissions` rows, the service by `SUPER_ADMIN`.

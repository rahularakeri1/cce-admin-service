# Endpoint Catalog: what each endpoint is for, who calls it, and what happens behind it

One page that answers, for every endpoint of the admin service: **why it exists, who may call it, which screen of the admin console calls it,
and what the service does behind it** (Keycloak, the database, or nothing). Request and response shapes, error codes and edge rules stay in
[api-reference.md](api-reference.md); this page is the map that points into it.

Base path `/admin/v1`. Every endpoint except `GET /health` needs a Bearer JWT and the `SUPER_ADMIN` role, which the service reads **from Keycloak on
every request** rather than trusting the token ([api-reference.md, Who can call what](api-reference.md#who-can-call-what)). Deployed, calls from
the admin console pass through the gateway first, which also checks the caller's role against `api_permissions`.

**SA** below means `SUPER_ADMIN`. "Admin console" is `cce-admin-ui`. Each console role has a Keycloak **group** of the same name that gives the
role and carries its menus ([architecture-overview.md §3.3](architecture-overview.md#33-menus)); the console never shows groups.

---

## 1. The 18 endpoints at a glance

### Operations

| Endpoint | Why it exists | Who may call | Called from (admin console) | What happens behind it |
|---|---|---|---|---|
| `GET /health` | Liveness check for probes and humans | Anyone, no token | Neither console calls it | `UP` when a database connection is valid within 2 seconds, otherwise `DEGRADED`. Never fails because of the database. Does not check Keycloak |
| `GET /dashboard` | One summary for the Home page: users, roles, recent and failed changes | SA | Home page (only for a user with the Users tab, so a Super Admin), through `useDashboard` | Keycloak: list roles, list users (up to 1000), the members of each console role's group (up to 1000 each), and credentials for users who could need attention. Database: the last 10 audit rows and the failures of the last 30 days. Writes nothing. See [Flow 8](flow-diagrams.md#flow-8--home-dashboard-a-read) |

### Users

| Endpoint | Why it exists | Who may call | Called from (admin console) | What happens behind it |
|---|---|---|---|---|
| `GET /users` | List users, filtered and paged | SA | Users list; the Home page's counts link to it with `attention` | Keycloak: list roles, list users (up to 1000), the members of each console role's group, and credentials only for users who could need attention. Filtering, sorting and paging happen in the service. See [Flow 6](flow-diagrams.md#flow-6--users-list-a-read) |
| `POST /users` | Create a user and invite them | SA | New user page | Keycloak: create the account, set `facility_scope`, add the user to the group of each role, send the invitation email. Undone if a step fails. Audit `USER_CREATED`. Only `username` and `email` are required. See [Flow 2](flow-diagrams.md#flow-2--user-creation) |
| `GET /users/:id` | One user, with roles and attention state | SA | User detail page (also re-read after every save) | Keycloak: the user, their effective roles (including the roles their groups give), and credentials when needed |
| `PUT /users/:id` | Edit profile: name, email, facility | SA | User detail, Profile | Keycloak: update the user and the `facility_scope` attribute. A changed email is marked unverified and a `VERIFY_EMAIL` mail is sent. A blank name clears it. Audit `USER_UPDATED` |
| `PATCH /users/:id/status` | Deactivate or reactivate | SA | User detail, Status | Keycloak: set `enabled`; on deactivate also end the user's sessions. Refused for system accounts, for yourself, and for the last active `SUPER_ADMIN`. Audit |
| `PUT /users/:id/roles` | Replace a user's roles | SA | User detail, Roles | Keycloak: add the user to the groups of the added roles and remove them from the groups of the removed roles, only those that changed. Same guards as above. Audit `USER_ROLES_UPDATED`. Menus follow with the groups. See [Flow 3](flow-diagrams.md#flow-3--role-assignment-diff) |
| `POST /users/:id/reset-password` | Send the invitation or a password-reset email | SA | User detail, Password and invitation; the Users list's resend buttons | Keycloak sends one email (`VERIFY_EMAIL` and `UPDATE_PASSWORD`, link valid 72 h). The service stamps `cce_reset_sent_at` and audits. No password is ever shown |

### Roles

| Endpoint | Why it exists | Who may call | Called from (admin console) | What happens behind it |
|---|---|---|---|---|
| `GET /roles` | List the console roles, each with its menus | SA | The role pickers (New user, User detail, the Users list filter); the Roles list, which draws its menu chips from this one call; Role detail; the Permissions tab (`useRoles`) | Keycloak: list roles and list groups with their attributes, two reads however many roles there are. Keeps the roles flagged `cce_console_role=true`. See [Flow 7](flow-diagrams.md#flow-7--roles-list-a-read) |
| `POST /roles` | Create a console role | SA | Roles list, New role | Keycloak: checks the name is free (also against `api_permissions`), creates the role with the console attributes and its group (the role mapped onto it). The role is removed again if the group fails. Audit `ROLE_CREATED` |
| `GET /roles/:id` | One role | SA | Role detail, Permissions tab | Keycloak: reads the role list and picks the id |
| `PUT /roles/:id` | Change a role's display name and description | SA | **No screen calls it today.** The API supports it; the role screens have no edit form | Keycloak: updates the role's attributes. System roles are refused. The name itself never changes |
| `DELETE /roles/:id` | Delete a role | SA | Roles list, Delete | Refused while anyone holds the role (group members or direct holders) and for system roles. Otherwise, in one transaction: the role's `api_permissions` rows and the audit row, then the group and the Keycloak role last |
| `GET /roles/:id/menus` | The menus a role shows | SA | Role detail, Menus tab | Keycloak: the group attributes `cce_insights_menus` and `cce_admin_menus`, read with the role |
| `PUT /roles/:id/menus` | Replace the menus a role shows | SA | Role detail, Menus, Save | Keycloak: one write of the group's two menu attributes, split by console. Audit `ROLE_MENUS_UPDATED`. Rules `ADMIN_MENU_REQUIRED`, `SUPER_ADMIN_MENU_REQUIRED`, `ADMIN_MENU_SUPER_ADMIN_ONLY`. No user is touched: members see the change at their next token |
| `GET /roles/:id/permissions` | The role's gateway rules (method and URL pattern) | SA | Role detail, Permissions tab | Database: the `api_permissions` rows where `permission_name` is the role name |
| `PUT /roles/:id/permissions` | Replace the role's gateway rules | SA | Permissions tab, Save | Database: diff the rows and write the audit row in one transaction. Keycloak is only read. The gateway re-reads the rows on its own timer (5 minutes by default on gateway release-2.1.0). See [Flow 4](flow-diagrams.md#flow-4--permission-replacement) |

---

## 2. Who calls the admin service

| Caller | What it calls | Notes |
|---|---|---|
| **Admin console** (`cce-admin-ui`) | Everything above except `GET /health` | Deployed: through the gateway with the user's token. Local development: the Vite dev server forwards `/admin/v1` straight to the service on :8085 (set `ADMIN_SERVICE_URL` to go through the gateway) |
| **Insights UI** (`cce-insights-ui`) | **Nothing.** It takes its menus from the login token | It talks to the insights service only |
| **Gateway** | Nothing | It only forwards the console's calls. The admin service never calls the gateway either; the gateway reads `api_permissions` itself |
| **Probes and people** | `GET /health` | The only endpoint that needs no token |

---

## 3. Other APIs the consoles call (not served by the admin service)

**Admin console, through the gateway, to the protocol service** (the Protocols tab; the admin service is not involved). Allowed by `api_permissions`
rows, not by `SUPER_ADMIN`:

| Endpoint | Why | Screen |
|---|---|---|
| `GET /v1/protocol/protocol-definitions` | List protocols (paged, newest first); also counted on the Home page | Protocols list, Home |
| `GET /v1/protocol/protocol-definitions/{id}` | One protocol | Protocol detail |
| `POST /v1/protocol/protocol-definitions` | Upload a protocol | Upload page |
| `POST /v1/protocol/protocol-definitions/{id}/retire` | Retire a protocol | Protocol detail |

Details: [api-reference.md, Protocols](api-reference.md#protocols).

**Insights UI, through the gateway, to the insights service** (`/v1/insights/**`): the dashboards, compliance, deviations, events and ingestion data.
That API is documented in `cce-insights-ui/docs/api-integration.md`.

---

## 4. What the admin service calls in Keycloak

Everything above reaches Keycloak through one class, `AdminClientKeycloakGateway`, using the `keycloak-admin-client` library. The service signs in
as the service account `cce-admin-service` (`client_credentials`) and sends the token on every call. Paths are relative to `/admin/realms/cce`.

| Gateway method | Keycloak Admin REST call(s) |
|---|---|
| sign in | `POST /realms/cce/protocol/openid-connect/token` |
| `createUser` | `POST /users`, answered with `201` and a `Location` header |
| `getUser` | `GET /users/{id}` |
| `listUsers` | `GET /users?search=*&first=0&max=1000&briefRepresentation=false` |
| `findUserId` | `GET /users?username=…&exact=true` |
| `updateUser`, `setEnabled`, `setAttributes` | `GET /users/{id}`, then `PUT /users/{id}` with the full user |
| `deleteUser` (undo only) | `DELETE /users/{id}` |
| `logoutUser` | `POST /users/{id}/logout` |
| `sendActionsEmail` | `PUT /users/{id}/execute-actions-email?client_id=…&redirect_uri=…&lifespan=…` with the list of required actions |
| `passwordCreatedAt` | `GET /users/{id}/credentials` |
| `rolesOf` (effective roles, groups included) | `GET /users/{id}/role-mappings/realm/composite`, or `…/clients/{uuid}/composite` for client roles |
| `assignRoles` | per role: `GET /groups?search={name}&exact=true`; if there is no group, `POST /groups` and `POST /groups/{gid}/role-mappings/…`; then `PUT /users/{id}/groups/{gid}` |
| `removeRoles` | `DELETE /users/{id}/groups/{gid}` per role, then `DELETE /users/{id}/role-mappings/…` for a role held directly |
| `usersInRole` | `GET /roles/{name}/users?first=0&max=1000` and `GET /groups/{gid}/members?first=0&max=1000` |
| `listRoles` | `GET /roles?first=0&max=1000&briefRepresentation=false` and `GET /groups?first=0&max=1000&briefRepresentation=false`, so each role carries its group's menus |
| `findRole` | `GET /roles/{name}` and `GET /groups?search={name}&exact=true` |
| `saveRole` | `GET /roles/{name}`, then `POST /roles` or `PUT /roles/{name}` |
| `ensureRoleGroup` | `GET /groups?search={name}&exact=true`; `POST /groups` and `POST /groups/{gid}/role-mappings/…` if missing |
| `setGroupAttributeValues` | `GET /groups/{gid}`, then `PUT /groups/{gid}` with the two menu attributes |
| `deleteRole` | `DELETE /groups/{gid}`, then `DELETE /roles/{name}` |
| client lookup (client roles only) | `GET /clients?clientId={JWT_ROLES_CLAIM_PATH client}`, cached after the first call |

Realm roles are used when `JWT_ROLES_CLAIM_PATH` is `realm_access.roles` (the default); with a `resource_access.<client>.roles` path the same
calls go to that client's roles instead. Each management request also pays for the identity check: the service reads the caller's effective roles and
the role list from Keycloak before the endpoint runs.

---

## 5. Worth knowing

- **`PUT /roles/:id` has no caller.** A role's display name and description can be changed through the API but not from the console.
- **The Roles list costs two Keycloak reads, not one per role.** The role list and the group list come back once, and each role's menus ride with it.
- **Menus are not asked of this service at sign-in.** Each console reads its menus from the token. `GET /roles/:id/menus` is only for the admins editing
  roles ([architecture-overview.md §10.8](architecture-overview.md#108-menus-are-group-attributes-one-group-per-console-role)).
- **The gateway and the service both check the role**, independently: the gateway by `api_permissions` rows, the service by `SUPER_ADMIN`.
- **There is no endpoint for groups.** The console never shows them; the service makes, fills and deletes a role's group together with the role.

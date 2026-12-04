# API Reference — Admin Service

Base path: `/admin/v1`. Content type: `application/json` on request and response.

This is the hand-written contract of the service: every endpoint, its fields, its rules and its error codes, with the reason
behind each one. The generated Swagger UI (see [Swagger / OpenAPI](#swagger--openapi)) gives the same endpoints as a live,
explorable spec.

The service has 20 operations over 13 paths: 7 on users, 10 on roles, plus `GET /me`, `GET /menus` and `GET /health`.

To see what each field becomes in Keycloak, with one full sample request per endpoint, go to
[Payload reference](#payload-reference-what-each-field-becomes-in-keycloak).

Every endpoint except `GET /health` needs a Bearer JWT. In a deployed environment a request has already passed
`gateway-service`'s permission check; this service validates the JWT again on its own and applies its own role check (see
[Authorization](#authorization) and [architecture-overview.md §5](architecture-overview.md#5-request-lifecycle-authenticated-endpoints)).

Keycloak is the only store of people, roles and menus. The service's database holds only the gateway rules
(`api_permissions`) and the audit log (`admin_audit_log`); see [data-dictionary.md](data-dictionary.md) for their columns.

## Response envelope

Success:
```json
{ "data": { }, "pagination": { "page": 0, "pageSize": 20, "total": 0 } }
```
`pagination` appears only on `GET /users`, the one paginated endpoint (default page size 20, max 100).

A `warnings` array may come with a success response when the main operation succeeded but a side effect did not (for
example the invitation email of `POST /users`). It never changes the HTTP status.

Error:
```json
{ "error": { "code": "VALIDATION_ERROR", "message": "..." } }
```

`GET /health` is the exception: it answers a bare `{ "status": ... }`.

## Error codes

| HTTP | Code | When |
|---|---|---|
| 400 | `VALIDATION_ERROR` | Body, query or path failed validation: a field rule, malformed JSON, a non-UUID `:id`, an unknown `roleId`, or the same permission rule twice |
| 401 | `UNAUTHENTICATED` | Missing, invalid or expired token |
| 403 | `FORBIDDEN` | The caller is not `SUPER_ADMIN` (management endpoints), is disabled in Keycloak, or the token's subject is no Keycloak user |
| 404 | `USER_NOT_FOUND` / `ROLE_NOT_FOUND` / `MENU_NOT_FOUND` | Unknown user id, role id or menu key |
| 405 | `METHOD_NOT_ALLOWED` | The path exists but not with that method (for example `POST /menus`) |
| 409 | `DUPLICATE_ROLE_NAME` | Keycloak already has a role of that name |
| 409 | `ROLE_NAME_RESERVED` | `api_permissions` already holds rows under that name |
| 409 | `EMAIL_IN_USE` / `USERNAME_IN_USE` | Another person already has that email or username (any letter case) |
| 409 | `ROLE_IN_USE` | People still hold the role: on delete, or when its permission set would become empty |
| 409 | `SYSTEM_ROLE_IMMUTABLE` | Update, delete or permission change of a system role (`isSystem`, for example `SUPER_ADMIN`) |
| 409 | `SYSTEM_USER_IMMUTABLE` | Profile, status or role change of a system account (`isSystem`) |
| 409 | `CANNOT_DEACTIVATE_SELF` | The caller tries to deactivate their own account |
| 409 | `LAST_SUPER_ADMIN` | The change would leave no active `SUPER_ADMIN` |
| 409 | `USER_NOT_ACTIVE` | Password reset for a deactivated person |
| 409 | `ADMIN_MENU_REQUIRED` / `SUPER_ADMIN_MENU_REQUIRED` / `ADMIN_MENU_SUPER_ADMIN_ONLY` | A role's menu set breaks the menu rules; see `PUT /roles/:id/menus` under [Roles](#roles) |
| 500 | `INTERNAL_ERROR` | Any other unexpected error |
| 502 | `KEYCLOAK_SYNC_FAILED` | A Keycloak call failed, including reading the signed-in user. Changes already made in Keycloak are reversed where possible; see [architecture-overview.md §7](architecture-overview.md#7-consistency-model) |

One exception handler (`GlobalExceptionHandler`) maps each domain exception to exactly one code above.

---

## Current user

### `GET /me`

The caller's own profile. Any signed-in person who is enabled in Keycloak may call it; no role is needed.

```json
{ "data": { "id": "...", "username": "...", "roles": ["FACILITY_ADMIN"], "facilityScope": "..." } }
```

- `id` is the caller's Keycloak user id.
- `roles` is a list of role **names**: the console roles (flagged `cce_console_role` in Keycloak, see
  [design-keycloak-menus.md](design-keycloak-menus.md)) that Keycloak holds for the caller. It is not the raw JWT claim, which
  also carries Keycloak's own roles (`default-roles-cce`, `offline_access`, `uma_authorization`).
- `facilityScope` comes from the token's `facility_scope` claim (the Keycloak user attribute `facility_scope`, mapped into the
  token by the realm's `cce-profile` scope). It is `null` when the token has no such claim.

The service looks the caller up in Keycloak by the token's `sub` on every request. A token whose subject is no Keycloak user,
or whose user is disabled, gets `403` before any endpoint runs. If Keycloak cannot be read, the answer is
`502 KEYCLOAK_SYNC_FAILED`. A person with no console role is not refused here: `/me` answers `200` with `roles: []`. Only the
management endpoints refuse them.

The service records no logins (Keycloak owns sign-ins), so there is no `lastLoginAt`. The Users list shows a
"needs attention" state instead; see [design-keycloak-users.md](design-keycloak-users.md).

### Menus are in the login token

This service has no "my menus" endpoint. Each console draws its sidebar from the person's login token: Keycloak puts the menu
roles `menu-<key>` that the person's console roles contain into `resource_access.<client>.roles` (`cce-insights-ui` for
Insights pages, `cce-admin-ui` for the admin console's tabs). Each console keeps its own fixed list of label, icon, path and
order per key, the same list `GET /menus` returns. So a sidebar still works when this service is down, and it never disagrees
with what the gateway lets the person call.

A role or menu change reaches a person at their next token renewal or sign-in. The realm's access-token lifespan is 12 hours
today; both consoles force a renewal when their browser tab regains focus, at most every 30 seconds. Which pages a role holds is
set with `PUT /roles/:id/menus`.

A role needs the gateway rule `GET /admin/v1/me` only if its console calls `/me` (the admin console does). Insights needs no
rule of this service for its sidebar. The seed data also contains a rule `GET /admin/v1/me/menus`; it matches no endpoint and
is harmless.

---

## Users

People are read from and written to Keycloak only; the service keeps no copy of them.

- A user's `id` is their Keycloak user id. Every URL addresses a person by it (`:id`), never by email.
- `isSystem` is the Keycloak user attribute `cce_system` = `"true"`.
- `facilityScope` is the user attribute `facility_scope`.
- `attention` is `INVITE_PENDING`, `INVITE_EXPIRED`, `RESET_PENDING`, `EMAIL_UNVERIFIED` or `null`, worked out from Keycloak
  (see [`attention`](#attention) below).
- Anyone created directly in Keycloak appears in the list; there is no import step.

The realm must first be prepared with `scripts/setup-realm-attributes.py`. See [design-keycloak-users.md](design-keycloak-users.md).

`/admin/v1/users`

| Method | Path | Purpose |
|---|---|---|
| `GET` | `/` | List, filtered, paginated |
| `POST` | `/` | Create: the Keycloak account, its attribute, its roles and the invitation email, in one call |
| `GET` | `/:id` | Fetch |
| `PUT` | `/:id` | Update profile fields |
| `PATCH` | `/:id/status` | Activate / deactivate |
| `PUT` | `/:id/roles` | Replace the role assignment |
| `POST` | `/:id/reset-password` | Send the invitation / password-reset email again |

Every user response has this shape:

```json
{ "id": "...", "username": "mira.live", "email": "mira@example.org", "firstName": "Mira", "lastName": "Live",
  "status": "ACTIVE", "roles": ["FACILITY_ADMIN"], "facilityScope": "Kigali", "isSystem": false,
  "attention": "INVITE_PENDING", "createdAt": "..." }
```

`status` is `ACTIVE` or `INACTIVE` (Keycloak's `enabled` flag). `roles` holds only the console roles, by name, sorted; Keycloak's
own roles such as `default-roles-cce` are left out. A name or facility scope that is not set is `null`; the console then shows
the username in place of a name.

### `GET /admin/v1/users`

Query parameters, all optional and combined with AND:

| Parameter | Meaning |
|---|---|
| `status` | `ACTIVE` or `INACTIVE`, any letter case |
| `roleId` | Only people who hold this role. A role id that matches no console role gives an empty page |
| `facilityScope` | Exact match, ignoring letter case |
| `q` | Substring of username, email, first or last name, ignoring letter case. `%` and `_` are plain characters |
| `page` | 0-based, default 0 |
| `pageSize` | 1–100, default 20 |

An unknown `status`, a non-UUID `roleId`, a negative `page` or a `pageSize` outside 1–100 is `400 VALIDATION_ERROR`.

The result is sorted newest first (by Keycloak's creation time) and carries `pagination: { page, pageSize, total }`.

How it works: Keycloak cannot combine these filters in one search, so the service reads up to 1000 users in one call, and the
members of each console role (up to 1000 per role) in one call per role. It then filters, sorts and pages in memory. For each
person on the returned page who could need attention, it also reads that person's credentials (see [`attention`](#attention)).
A realm with more than 1000 users would show only the first 1000.

### `POST /admin/v1/users`

```json
{ "username": "...", "email": "...", "firstName": "...", "lastName": "...",
  "facilityScope": "...", "roleIds": ["..."] }
```

| Field | Rule |
|---|---|
| `username` | Required. 3–100 characters: letters, digits and `. _ @ + -`. Lower-cased by the server |
| `email` | Required. A valid address, at most 255 characters. Lower-cased by the server |
| `firstName`, `lastName` | Optional, at most 100 characters each. Missing or blank means "not set" (`null`) |
| `facilityScope` | Optional free text, at most 255 characters. Missing or blank means not set |
| `roleIds` | Must be present; may be empty (a person with no roles is allowed). Duplicates are collapsed |

Only username and email are required. Keycloak itself needs only a username; the email is required because the invitation, and
every later password reset, is an email. The server lower-cases username and email because Keycloak does the same, so what the
console shows matches what Keycloak holds.

`201` with the created user (shape above).

**Steps, in order.**

1. **Checks; nothing is created yet.** Body validation, then every `roleId` must be a console role (`400 VALIDATION_ERROR`,
   `Unknown roleId`).
2. **Create the Keycloak account.** Keycloak decides duplicates: if it already has that username or email (any letter case),
   the answer is `409 USERNAME_IN_USE` / `EMAIL_IN_USE` and nothing was created.
3. **Set the `facility_scope` attribute** (only when one is given), **then assign the roles.**
4. **Write the audit row** `USER_CREATED`.
5. **Send the invitation email**, then stamp the user attribute `cce_invite_sent_at`.

There is no database transaction around the Keycloak calls; the audit row is the only database write. See
[flow-diagrams.md Flow 2](flow-diagrams.md#flow-2--user-creation).

**Invitation email.** One Keycloak action email covering `VERIFY_EMAIL` and then `UPDATE_PASSWORD`. The link is valid for
72 hours (`KEYCLOAK_INVITE_LIFESPAN_SECONDS`). After it, the person lands on `cce-admin-ui`
(`KEYCLOAK_INVITE_CLIENT_ID` / `KEYCLOAK_INVITE_REDIRECT_URI`).

The email is the last step on purpose: if it went out earlier, a later failure would leave a working "set your password" link
to an account that is then deleted.

If the send fails, the request still succeeds, because the account, attribute and roles are already complete. The answer is
`201` with a warning, and `attention` is `INVITE_EXPIRED` because no invitation is out:
```json
{ "data": { "...": "..." }, "warnings": ["Invitation email could not be sent — use Reset Password to resend"] }
```
The failure is also recorded on the `USER_CREATED` audit row (`"inviteEmailSent": false` in its `after` JSON), and the send time
is not stamped. There is no automatic retry; `POST /users/:id/reset-password` is the recovery path. A realm with no SMTP server
fails every send this way; locally, run `scripts/setup-local-mail.sh`.

After a successful send, a failure to stamp `cce_invite_sent_at` is only logged; the email did go out.

**Failure shapes.**

- **Keycloak refuses the account as a duplicate:** nothing was created; `409 USERNAME_IN_USE` / `EMAIL_IN_USE`.
- **Keycloak fails while creating the account:** `502 KEYCLOAK_SYNC_FAILED`, no audit row. After an ambiguous failure such as a
  timeout, Keycloak may have created the account anyway. It then shows in the Users list, where an admin can use or remove
  it (see [architecture-overview.md §7](architecture-overview.md#7-consistency-model)).
- **The account exists, but setting its attribute or assigning its roles fails:** the account is deleted again, a
  `USER_PROVISIONING_FAILED` audit row is written in its own transaction (`entity_type='USER'`,
  `entity_id=<Keycloak account id>`, `after={keycloakId, username, email, reason}`), and the answer is
  `502 KEYCLOAK_SYNC_FAILED`. If the delete fails too, the stray account remains and the audit row is how an admin finds it.
  A realm that never declared the `facility_scope` attribute (`scripts/setup-realm-attributes.py` not run) fails here whenever
  a facility scope is sent. See [data-dictionary.md §4](data-dictionary.md#4-audit-actions).

No email is sent in either `502` case, so nobody gets a link to an account that is not fully usable.

| Status | Cause |
|---|---|
| `400` | `VALIDATION_ERROR`: a missing or invalid field, malformed JSON, or an unknown `roleId` |
| `409` | `USERNAME_IN_USE` / `EMAIL_IN_USE`: Keycloak already has it (any letter case) |
| `502` | `KEYCLOAK_SYNC_FAILED`: nothing left behind, except the `USER_PROVISIONING_FAILED` audit row when the account had been created |

### How changes to an existing person are applied

The endpoints below change Keycloak only, as an ordered list of steps (`KeycloakChangeSet`), each paired with its reversal. If
a step fails, the steps already applied are reversed (best effort) and the answer is `502 KEYCLOAK_SYNC_FAILED`. The audit row
is written only after every step has succeeded, so a failed action leaves no audit row. If a reversal fails too, Keycloak may
differ from what was asked, so a `USER_SYNC_FAILED` row is written in its own transaction (see
[data-dictionary.md §4](data-dictionary.md#4-audit-actions)). There is no automatic repair. See
[flow-diagrams.md Flow 3](flow-diagrams.md#flow-3--role-assignment-diff).

### `GET /admin/v1/users/:id`

The user, in the shape above. `404 USER_NOT_FOUND` for an unknown id, `400 VALIDATION_ERROR` for a non-UUID id.

### `PUT /admin/v1/users/:id`

```json
{ "firstName": "...", "lastName": "...", "email": "...", "facilityScope": "..." }
```

Profile fields only. The username is permanent; status and roles have their own endpoints.

| Field | Rule |
|---|---|
| `email` | Required, a valid address, at most 255 characters. Lower-cased |
| `firstName`, `lastName` | Optional, at most 100 characters. Missing, `null` or blank **clears** the name |
| `facilityScope` | Optional, at most 255 characters. Missing, `null` or blank removes the attribute |

To clear a name the service sends Keycloak an empty string, because Keycloak keeps a name that is simply left out of an update.

- **Changing the email:** (a) if another person has it, the answer is `409 EMAIL_IN_USE` and nothing changes (the check reads
  up to 1000 users from Keycloak); (b) the new email is set and marked **unverified**; (c) after the update, a `VERIFY_EMAIL`
  email goes to the new address. If that send fails, the answer is still `200`, with a warning. Nothing breaks for the person
  meanwhile, because the console identifies people by Keycloak id, not email.
- **An unchanged email** leaves Keycloak's verified flag alone and sends nothing.
- The profile and the `facility_scope` attribute are two steps of one change list; if either fails, both are reversed.
- Audits `USER_UPDATED` with before/after of the four fields.

| Status | Cause |
|---|---|
| `400` | `VALIDATION_ERROR` |
| `404` | `USER_NOT_FOUND` |
| `409` | `SYSTEM_USER_IMMUTABLE`: the target is a system account |
| `409` | `EMAIL_IN_USE`: another person has the new email |
| `502` | `KEYCLOAK_SYNC_FAILED`: any change already made was reversed |

### `PATCH /admin/v1/users/:id/status`

```json
{ "status": "INACTIVE" }
```

`status` is `ACTIVE` or `INACTIVE` (exact upper case; anything else is `400`).

- **Deactivating** disables the Keycloak account **and ends all its sessions**, so a refresh token already issued stops working
  at once. The person's role assignments are kept.
- **Reactivating** re-enables the account and restores access without re-selecting roles.
- Audits `USER_DEACTIVATED` / `USER_REACTIVATED`.
- Asking for the status the person already has changes nothing: `200`, no Keycloak change, no audit row.

**When it takes effect.** This service refuses a deactivated person from their very next request, because it reads Keycloak's
`enabled` flag on every call. An access token already issued stays valid for other services until it expires, because they only
validate the token; ending the sessions stops renewal, not an unexpired access token.

Checks run in this order: the system-account check (even when the status would not change), then the no-change shortcut, then,
when deactivating, the self check and the last-`SUPER_ADMIN` check.

| Status | Cause |
|---|---|
| `400` | `VALIDATION_ERROR`: invalid `status` |
| `404` | `USER_NOT_FOUND` |
| `409` | `SYSTEM_USER_IMMUTABLE`: the target is a system account |
| `409` | `CANNOT_DEACTIVATE_SELF`: you cannot deactivate your own account |
| `409` | `LAST_SUPER_ADMIN`: would leave no active `SUPER_ADMIN` |
| `502` | `KEYCLOAK_SYNC_FAILED`: nothing changed (if ending the sessions fails, the disable is reversed) |

### `PUT /admin/v1/users/:id/roles`

```json
{ "roleIds": ["...", "..."] }
```

Full replacement: the payload is the complete desired set, not a change list. An empty list removes every console role;
`roleIds` itself must be present.

The service compares the set with the console roles Keycloak holds for the person (Keycloak's own roles such as
`default-roles-cce` are never touched) and assigns or removes **only the roles that changed**, in the configured role location
(`JWT_ROLES_CLAIM_PATH`). A person with 5 roles who gains a 6th costs one assign call and no removes. The same set again changes
nothing: `200`, no Keycloak change, no audit row. Audits `USER_ROLES_UPDATED` with the before/after role names. See
[flow-diagrams.md Flow 3](flow-diagrams.md#flow-3--role-assignment-diff).

| Status | Cause |
|---|---|
| `400` | `VALIDATION_ERROR`: an unknown `roleId` |
| `404` | `USER_NOT_FOUND` |
| `409` | `SYSTEM_USER_IMMUTABLE`: the target is a system account |
| `409` | `LAST_SUPER_ADMIN`: removing `SUPER_ADMIN` from the only active holder |
| `502` | `KEYCLOAK_SYNC_FAILED`: any change already made was reversed (if that fails, `USER_SYNC_FAILED` is audited) |

### `POST /admin/v1/users/:id/reset-password`

No body. Sends the same `VERIFY_EMAIL` + `UPDATE_PASSWORD` action email that `POST /users` sends (72-hour link). No password
ever passes through this service. Answers `200` with `{ "data": { "sent": true } }`.

After the send, the service stamps the user attribute `cce_reset_sent_at` (a failure to stamp is only logged) and audits
`USER_PASSWORD_RESET`. Both happen only when the email was sent.

One call serves two purposes: **resend** (the invitation expired, was lost or failed) and **reset** (a security concern for a
person who is already set up).

System accounts are allowed here: a reset changes nothing about the account, and it is the recovery path if the bootstrap admin
forgets their password.

| Status | Cause |
|---|---|
| `404` | `USER_NOT_FOUND` |
| `409` | `USER_NOT_ACTIVE`: a deactivated person cannot use the link; reactivate first |
| `502` | `KEYCLOAK_SYNC_FAILED`: the email is the whole operation here, so a failed send fails the request (unlike creation, where it is a warning) |

`cce-admin-ui` shows a **Resend invite / reset / verification** button in the Users list for anyone whose `attention` is set;
for everyone else it is on their detail page.

### `attention`

`attention` tells the console that a person may need a resend. It is `null` when nothing needs attention, and always `null` for a
disabled person. It is worked out from Keycloak:

| Value | Meaning |
|---|---|
| `INVITE_PENDING` | No password yet, and the last invitation/reset email is still inside its lifespan (72 h) |
| `INVITE_EXPIRED` | No password yet, and that email is older (or the invitation could not be sent) |
| `RESET_PENDING` | A reset email was sent within its lifespan and the password is older than that email |
| `EMAIL_UNVERIFIED` | Has a password but the email is still unverified |

The send times are the user attributes `cce_invite_sent_at` and `cce_reset_sent_at`, because Keycloak records nothing when it
sends these emails. Whether a person has a password, and when it was set, comes from that person's Keycloak credentials. The
credentials are read only for people who could need attention (an unverified email, or an invitation or reset email still inside
its lifespan), so a page of verified people costs no extra call. If the credentials read fails, the person is treated as having
no password yet.

### Lockout guards

The first admin is created by hand, so the service refuses actions that would leave nobody able to administer the console:

- **System accounts are read-only.** A person with `isSystem = true` (the bootstrap admin) cannot have their profile, status or
  roles changed by anyone: `PUT /users/:id`, `PATCH /users/:id/status` (even to the current value) and `PUT /users/:id/roles`
  answer `409 SYSTEM_USER_IMMUTABLE` before any Keycloak change. Password reset is the one exception (see above). People
  created through the console are never system accounts.
- **Nobody can deactivate themselves** (`409 CANNOT_DEACTIVATE_SELF`).
- **The last active `SUPER_ADMIN`** cannot be deactivated or lose the role (`409 LAST_SUPER_ADMIN`). The check asks Keycloak
  who holds `SUPER_ADMIN` and counts those who are enabled.

A system account that was disabled outside the console is restored by re-running `scripts/bootstrap-admin.sh`.

---

## Roles

`/admin/v1/roles`

| Method | Path | Purpose |
|---|---|---|
| `GET` | `/` | List |
| `POST` | `/` | Create |
| `GET` | `/:id` | Fetch |
| `PUT` | `/:id` | Update `displayName` / `description` (`name` is permanent) |
| `DELETE` | `/:id` | Delete, guarded |
| `GET` / `PUT` | `/:id/menus` | Read / replace the role's menu set |
| `GET` / `PUT` | `/:id/permissions` | Read / replace the role's gateway rules |
| `POST` | `/:id/sync` | Re-save the role's definition in Keycloak ("Re-sync") |

Roles live in Keycloak; there is no roles table (see [design-keycloak-menus.md](design-keycloak-menus.md)).

- A **console role** is a Keycloak role, in the location `JWT_ROLES_CLAIM_PATH` names (realm roles, or the client roles of one
  client), that carries the attribute `cce_console_role=true`. Keycloak's own roles and roles made by hand have no such flag
  and are not listed, but their names still count as taken.
- The role's `id` is its Keycloak role id.
- `displayName`, `description`, `isSystem`, `createdAt` and `updatedAt` are attributes of the Keycloak role
  (`cce_display_name`, `cce_description`, `cce_system`, `cce_created_at`, `cce_updated_at`). Keycloak's own description field
  is set to the display name so the role reads well in Keycloak's admin console, but it is never read back.
- Every read asks Keycloak. A Keycloak failure on any role endpoint is `502 KEYCLOAK_SYNC_FAILED`.
- A non-UUID `:id` on any role path is `400 VALIDATION_ERROR`; an unknown one is `404 ROLE_NOT_FOUND`.

Role response:

```json
{ "data": { "id": "...", "name": "FACILITY_ADMIN", "displayName": "Facility Administrator",
  "description": "...", "isSystem": false, "createdAt": "...", "updatedAt": "..." } }
```

### `GET /admin/v1/roles` and `GET /admin/v1/roles/:id`

`GET /roles` returns every console role, in the shape above, sorted by `name`. It is not paginated: the set is small.
`GET /roles/:id` returns one role.

### `POST /admin/v1/roles`

```json
{ "name": "FACILITY_ADMIN", "displayName": "Facility Administrator", "description": "..." }
```

| Field | Rule |
|---|---|
| `name` | Required, `UPPER_SNAKE_CASE`, at most 100 characters, **permanent** (there is no rename) |
| `displayName` | Required, at most 150 characters |
| `description` | Optional; blank is stored as `null` |

`UPPER_SNAKE_CASE` here means: upper-case letters and digits, words separated by a **single** underscore, starting with a
letter. `FACILITY_ADMIN` and `L2_SUPPORT` pass; `facility_admin`, `_ADMIN`, `ADMIN_`, `FAC__ADMIN` and `1ADMIN` do not. The name
is also the Keycloak role name and the `permission_name` of the role's gateway rules, which is why it is strict and permanent.

The service creates the role in Keycloak, then audits `ROLE_CREATED`. `201` with the created role. If the audit write fails
after Keycloak accepted the role, the Keycloak role is removed again.

| Status | Cause |
|---|---|
| `400` | `VALIDATION_ERROR`: a field rule failed |
| `409` | `DUPLICATE_ROLE_NAME`: Keycloak has a role of that name (console role or not) |
| `409` | `ROLE_NAME_RESERVED`: `api_permissions` already holds rows under that name. A new role would silently take over those rules, and deleting it would wipe them |
| `502` | `KEYCLOAK_SYNC_FAILED`: Keycloak could not create the role; nothing was created or audited |

### `PUT /admin/v1/roles/:id`

```json
{ "displayName": "Facility Administrator", "description": "..." }
```

Changes `displayName` (required, at most 150 characters) and `description` (blank is stored as `null`). A `name` field in the
body is ignored, not rejected, so a client can send back the whole role. Audits `ROLE_UPDATED`. `200` with the updated role.
No console screen calls this endpoint today.

| Status | Cause |
|---|---|
| `400` | `VALIDATION_ERROR` |
| `404` | `ROLE_NOT_FOUND` |
| `409` | `SYSTEM_ROLE_IMMUTABLE`: a system role cannot be changed |
| `502` | `KEYCLOAK_SYNC_FAILED`: Keycloak could not be updated; the role stays as it was |

### `DELETE /admin/v1/roles/:id`

`204` with no body. Checks run in order: system role, then in use. Then, in one database transaction: the role's
`api_permissions` rows are deleted, `ROLE_DELETED` is audited, and the Keycloak role is deleted **last**. Deleting the Keycloak
role also removes its menus and every assignment of it. If Keycloak fails, the transaction rolls back, so nothing is deleted.
Only that one Keycloak role is ever deleted.

| Status | Cause |
|---|---|
| `404` | `ROLE_NOT_FOUND` |
| `409` | `SYSTEM_ROLE_IMMUTABLE`: `isSystem` is true (for example `SUPER_ADMIN`) |
| `409` | `ROLE_IN_USE`: one or more people still hold the role (Keycloak is asked who holds it) |
| `502` | `KEYCLOAK_SYNC_FAILED`: Keycloak could not delete the role; nothing was deleted |

### `GET /admin/v1/roles/:id/menus`, `PUT /admin/v1/roles/:id/menus`

A role's menus are kept in Keycloak (see [design-keycloak-menus.md](design-keycloak-menus.md)). Each page is a client role
`menu-<key>` on its console's client (`cce-insights-ui` for Insights pages, `cce-admin-ui` for the admin tabs; set by
`KEYCLOAK_INSIGHTS_MENU_CLIENT_ID` and `KEYCLOAK_ADMIN_MENU_CLIENT_ID`). The role **contains** the menu roles of its pages (a
composite role), so Keycloak puts them in the login token of everyone who holds the role.

`GET` returns the role's menu keys in catalog order. It reads the role's composites on both menu clients. Labels come from
`GET /menus`.

```json
{ "data": { "menuKeys": ["dashboard", "facilities"] } }
```

`PUT` replaces the full set:

```json
{ "menuKeys": ["dashboard", "facilities"] }
```

- Full replacement: the payload is the complete desired set; an empty list clears the role's menus. `menuKeys` must be present.
- Duplicate keys are collapsed.
- If **any** key is not in the catalog, the whole request is `404 MENU_NOT_FOUND` and the current set is left untouched.
- Allowed on system roles too, within the rules below.
- Saving the same set again succeeds and still writes an audit row.
- `200` with the saved keys, in catalog order.

The admin console's own tabs are menus too, so three rules apply. All are `409` and are checked before anything is saved or
audited:

| Rule | Code |
|---|---|
| `SUPER_ADMIN` must keep all three admin tabs (Users, Roles, Protocols), so nobody can lock themselves out | `ADMIN_MENU_REQUIRED` |
| `SUPER_ADMIN` must also keep **every other menu**: it is the role that sees everything, and removing a page would hide it from every `SUPER_ADMIN` | `SUPER_ADMIN_MENU_REQUIRED` |
| The **Users** and **Roles** tabs can be given only to `SUPER_ADMIN`, because every call behind them is `SUPER_ADMIN`-only | `ADMIN_MENU_SUPER_ADMIN_ONLY` |

So `SUPER_ADMIN`'s menu set is fixed to the whole catalog. A request missing an admin tab gets `ADMIN_MENU_REQUIRED` (checked
first); a request missing any other entry gets `SUPER_ADMIN_MENU_REQUIRED`. At every start the service gives `SUPER_ADMIN` any
catalog page it lacks, so a page added in a release reaches it automatically. The Protocols tab and the Insights pages can be
given to any other role.

**On save**, inside one database transaction, the service:

1. writes the `ROLE_MENUS_UPDATED` audit row (before/after menu keys);
2. creates any `menu-<key>` client role that is missing in Keycloak;
3. adds and removes only the menu roles that differ, each paired with its reversal.

If Keycloak fails part-way, what was already changed is reversed, the audit row rolls back, and the answer is
`502 KEYCLOAK_SYNC_FAILED`.

| Status | Cause |
|---|---|
| `400` | `VALIDATION_ERROR`: `menuKeys` missing |
| `404` | `ROLE_NOT_FOUND` / `MENU_NOT_FOUND` |
| `409` | `ADMIN_MENU_REQUIRED` / `SUPER_ADMIN_MENU_REQUIRED` / `ADMIN_MENU_SUPER_ADMIN_ONLY` |
| `502` | `KEYCLOAK_SYNC_FAILED`: changes reversed, nothing audited |

**When the change shows.** A console draws its menus from the login token, so people see the change at their next token
renewal or sign-in (see [Menus are in the login token](#menus-are-in-the-login-token)).

### `GET /admin/v1/roles/:id/permissions`, `PUT /admin/v1/roles/:id/permissions`

A role's permissions are its gateway rules: rows of `api_permissions` whose `permission_name` is the role name.
`GET` returns them sorted by pattern, then method:

```json
{ "data": { "permissions": [
  { "id": 43, "httpMethod": "GET", "uriPattern": "/v1/insights/compliance/**",
    "description": "Read compliance insights", "category": "COMPLIANCE" }
] } }
```

`PUT` replaces the **complete** set (the body is never a change list):

```json
{ "permissions": [
  { "httpMethod": "GET", "uriPattern": "/v1/insights/compliance/**", "description": "...", "category": "COMPLIANCE" }
] }
```

| Field | Rule |
|---|---|
| `httpMethod` | Required: `GET`, `POST`, `PUT`, `PATCH` or `DELETE` (upper case) |
| `uriPattern` | Required, starts with `/`, no spaces, at most 512 characters |
| `description` | Optional; blank is stored as `null` |
| `category` | Optional, at most 255 characters; blank is stored as `null` |

Checks run in this order, before anything is written: the role exists; it is not a system role; no `(httpMethod, uriPattern)`
pair appears twice; and the set is not empty while people still hold the role.

Then:

1. **In one database transaction:** rows are compared on `(httpMethod, uriPattern)`. Kept rows keep their `id` and get the new
   description and category; removed rows are deleted; new rows are inserted. `ROLE_PERMISSIONS_UPDATED` is audited. This
   commits.
2. **Then** the service makes sure the role exists in Keycloak, with its display name as Keycloak's description. This runs
   outside the transaction, so it can never roll the rows back.

The service never calls gateway-service. Each gateway replica re-reads `api_permissions` on its own timer (default every
15 seconds), so a changed rule reaches every replica within that interval, with no restart.

`200` with `{ "data": { "permissions": [...], "syncStatus": "SYNCED" } }` when both steps succeed. If the Keycloak step
fails: `502 KEYCLOAK_SYNC_FAILED`, and the rows **and** the audit row stay saved. See
[flow-diagrams.md Flow 4](flow-diagrams.md#flow-4--permission-replacement).

| Status | Cause |
|---|---|
| `400` | `VALIDATION_ERROR`: a field rule failed, `permissions` missing, or the same `(httpMethod, uriPattern)` twice in one request |
| `404` | `ROLE_NOT_FOUND` |
| `409` | `SYSTEM_ROLE_IMMUTABLE`: a system role's rules cannot be changed (removing `SUPER_ADMIN`'s `/admin/v1/**` rules would lock every admin out) |
| `409` | `ROLE_IN_USE`: an **empty** set while people still hold the role (asked of Keycloak); they would lose all gateway access. An empty set is allowed once nobody holds the role |
| `502` | `KEYCLOAK_SYNC_FAILED`: rows saved, the Keycloak step failed; the rules still apply |

### `POST /admin/v1/roles/:id/sync`

The manual **Re-sync** action, which `cce-admin-ui` offers after a `KEYCLOAK_SYNC_FAILED`. It repeats only the Keycloak step of
`PUT /permissions`: it makes sure the role exists in Keycloak with its display name as Keycloak's description. It changes no
row, writes no audit row and does not call the gateway. Because roles already live in Keycloak, this is a safety net, not a
repair.

`200` with the same `{ permissions, syncStatus: "SYNCED" }` shape as `PUT`; `502 KEYCLOAK_SYNC_FAILED` if it fails;
`404 ROLE_NOT_FOUND` for an unknown role. The service account needs `manage-realm` (realm roles) or `manage-clients` (client
roles) for this step.

**`SYNCED` describes the Keycloak step only.** It does not mean the gateway has the new rules yet; the gateway loads the rows on
its own timer (see above).

**No sync status is stored.** `syncStatus` appears only on a response that follows a successful Keycloak step.
`cce-admin-ui` shows "status unknown" until the first Save or Re-sync in a session.

---

## Menus

`/admin/v1/menus`

| Method | Path | Purpose |
|---|---|---|
| `GET` | `/` | The pages a role can be given (read-only) |

**The catalog is fixed in code.** A menu points to a page that must exist in a console's code, so the list (keys, labels,
paths, icons and order) changes with a release, not on a screen. Other methods on this path answer `405 METHOD_NOT_ALLOWED`.
Which pages each role holds is set with `PUT /roles/:id/menus`.

`GET` returns the whole catalog, not filtered by the caller's roles (a person's own menus are in their login token): the
7 Insights pages first, then the admin console's 3 tabs, each in sidebar order. It is a flat list. Each entry is
`{ menuKey, console, label, path, icon, sortOrder }`, where `console` is `INSIGHTS` or `ADMIN` and `sortOrder` is the position
within its console.

| `menuKey` | `console` | `label` | `path` |
|---|---|---|---|
| `dashboard` | INSIGHTS | Dashboard | `/` |
| `facilities` | INSIGHTS | Facilities | `/facilities` |
| `compliance` | INSIGHTS | Compliance | `/compliance` |
| `deviations` | INSIGHTS | Deviations | `/deviations` |
| `patients` | INSIGHTS | Patients | `/compliance/patients` |
| `events` | INSIGHTS | Events | `/events` |
| `ingestion` | INSIGHTS | Ingestion | `/ingestion` |
| `admin-users` | ADMIN | Users | `/users` |
| `admin-roles` | ADMIN | Roles | `/roles` |
| `admin-protocols` | ADMIN | Protocols | `/protocols` |

Any key not in this table, `admin-menus` included, is `404 MENU_NOT_FOUND` in `PUT /roles/:id/menus`. The admin console reads
the labels from `GET /menus`. Like everything under `/admin/v1` except `/me` and `/health`, it needs `SUPER_ADMIN`.

---

## Payload reference: what each field becomes in Keycloak

For every endpoint that changes something, this section shows **one request with every field filled in**, what each field means,
and **what the service sends to Keycloak because of it**. The endpoint sections above give the rules and error codes; this section
answers "where does this value end up?".

How to read it:

- Keycloak paths are relative to `/admin/realms/cce`. The service signs in to Keycloak as its own service account
  (`cce-admin-service`, `client_credentials`) and sends that token on every call.
- Keycloak stores a custom attribute as a **list of strings**: `"facility_scope": ["Kigali"]`, even though the console treats it as one value.
- The bodies below are taken from the service code (`AdminClientKeycloakGateway`, `UserCreationService`, `UserManagementService`,
  `RoleDirectory`, `MenuRoles`). They were not captured from a live call, so a field Keycloak adds on its own (an `id`, a
  timestamp, `access` flags) is left out.
- A role is referred to by its **name** in Keycloak calls, and by its Keycloak **id** in this API. The service translates one
  into the other.
- Roles are realm roles when `JWT_ROLES_CLAIM_PATH` is `realm_access.roles` (the default). With a `resource_access.<client>.roles`
  path the same calls go to that client's roles instead.

Jump to: [create user](#post-users) · [edit user](#put-usersid) · [status](#patch-usersidstatus) · [user roles](#put-usersidroles) ·
[reset password](#post-usersidreset-password) · [create role](#post-roles) · [edit role](#put-rolesid) ·
[role menus](#put-rolesidmenus) · [role rules](#put-rolesidpermissions) · [delete role](#delete-rolesid)

### POST /users

Request, with every field:

```json
{
  "username": "mira.live",
  "email": "Mira@Example.org",
  "firstName": "Mira",
  "lastName": "Live",
  "facilityScope": "Kigali",
  "roleIds": ["5f0c2d1e-8a41-4a53-9b0e-1c7d3f2a6e90"]
}
```

| Field | Required | Meaning | Becomes in Keycloak |
|---|---|---|---|
| `username` | Yes. 3 to 100 characters: letters, digits and `. _ @ + -` | The sign-in name. Permanent | User field `username`. Lower-cased first, as Keycloak does |
| `email` | Yes. Valid address, at most 255 | Where the invitation goes | User field `email`. Lower-cased. `emailVerified` is set to `false` |
| `firstName`, `lastName` | No. At most 100 each | Display name. Blank is "not set" | User fields `firstName`, `lastName` |
| `facilityScope` | No. At most 255 | Which facility or area the person works in | User attribute `facility_scope` (a one-item list). The token carries it as the claim `facility_scope` |
| `roleIds` | Yes. Can be empty | Console roles to give the person. Each id is a Keycloak role id | Realm role mappings. The service looks up each name, then assigns them |

Not sent by the caller, but set by the service: `enabled: true`, and the attributes `cce_invite_sent_at` (see below). A new
account has no password; the person sets one from the invitation link.

What the service sends to Keycloak, in order:

```text
1  POST /users                                   create the account
   {"username":"mira.live","email":"mira@example.org","firstName":"Mira","lastName":"Live",
    "enabled":true,"emailVerified":false}
   -> 201, Location: .../users/<keycloak-user-id>   (this id is the user's id everywhere in this API)

2  GET  /users/<id>, then PUT /users/<id>        only when facilityScope was given
   the full user as read, with   "attributes":{"facility_scope":["Kigali"]}   merged in

3  GET  /roles/FACILITY_ADMIN                    once per role, to read its representation
   POST /users/<id>/role-mappings/realm          the role representations as read, for example
   [{"id":"5f0c2d1e-...","name":"FACILITY_ADMIN","composite":true,"clientRole":false,...}]

4  PUT  /users/<id>/execute-actions-email?client_id=cce-admin-ui
        &redirect_uri=http://localhost:3002/&lifespan=259200
   ["VERIFY_EMAIL","UPDATE_PASSWORD"]            the invitation email

5  GET  /users/<id>, then PUT /users/<id>        only when step 4 worked
   attributes merged with   "cce_invite_sent_at":["2026-12-04T09:30:00Z"]
```

- `client_id`, `redirect_uri` and `lifespan` come from `KEYCLOAK_INVITE_CLIENT_ID`, `KEYCLOAK_INVITE_REDIRECT_URI` and
  `KEYCLOAK_INVITE_LIFESPAN_SECONDS` (259200 s = 72 h).
- `VERIFY_EMAIL` and `UPDATE_PASSWORD` are Keycloak's **required actions**: the person must verify the address and choose a
  password before their first sign-in.
- If step 2 or 3 fails, the service deletes the account again (`DELETE /users/<id>`). See
  [How the service creates a user](#post-adminv1users).

### PUT /users/:id

Request, with every field:

```json
{ "firstName": "Mira", "lastName": "Live-Kamau", "email": "mira.new@example.org", "facilityScope": "Musanze" }
```

| Field | Required | Becomes in Keycloak |
|---|---|---|
| `firstName`, `lastName` | No. Missing, `null` or blank clears the name | User fields `firstName`, `lastName`. A cleared name is sent as `""`, because Keycloak ignores a field that is left out |
| `email` | Yes | User field `email`. If it differs from the current one, `emailVerified` is set to `false` as well |
| `facilityScope` | No. Missing, `null` or blank removes it | Attribute `facility_scope` set to `["Musanze"]`, or removed from `attributes` |

`username` cannot be changed, and `status` and roles have their own endpoints.

```text
1  GET /users/<id>, then PUT /users/<id>
   the full user as read, with   "firstName":"Mira","lastName":"Live-Kamau",
   "email":"mira.new@example.org","emailVerified":false      (emailVerified only when the email changed)

2  GET /users/<id>, then PUT /users/<id>
   "attributes":{"facility_scope":["Musanze"], ...other attributes untouched...}

3  PUT /users/<id>/execute-actions-email?client_id=cce-admin-ui&redirect_uri=...&lifespan=259200
   ["VERIFY_EMAIL"]                              only when the email changed; a failure here is a warning
```

### PATCH /users/:id/status

Request: `{ "status": "INACTIVE" }`

| Field | Allowed values | Becomes in Keycloak |
|---|---|---|
| `status` | `ACTIVE`, `INACTIVE` | User field `enabled`: `true` for `ACTIVE`, `false` for `INACTIVE` |

```text
INACTIVE:  GET /users/<id>, then PUT /users/<id>   {"enabled":false, ...rest as read...}
           POST /users/<id>/logout                  ends every session, so refresh tokens stop working
ACTIVE:    GET /users/<id>, then PUT /users/<id>   {"enabled":true, ...rest as read...}
```

The person's role mappings are left alone. If the logout fails, the disable is reversed.

### PUT /users/:id/roles

Request: `{ "roleIds": ["5f0c2d1e-8a41-4a53-9b0e-1c7d3f2a6e90", "a1b2c3d4-0000-4000-8000-00000000abcd"] }`

| Field | Meaning | Becomes in Keycloak |
|---|---|---|
| `roleIds` | The complete set of console roles the person should hold. `[]` removes them all | Only the **difference** is sent: roles added are assigned, roles removed are unassigned |

```text
added:    POST   /users/<id>/role-mappings/realm   [ {role representation}, ... ]
removed:  DELETE /users/<id>/role-mappings/realm   [ {role representation}, ... ]
```

Keycloak's own roles (for example `default-roles-cce`) are never in the difference, so they are never removed. The same set
sent again makes no Keycloak call.

### POST /users/:id/reset-password

No request body.

```text
PUT /users/<id>/execute-actions-email?client_id=cce-admin-ui&redirect_uri=...&lifespan=259200
["VERIFY_EMAIL","UPDATE_PASSWORD"]

GET /users/<id>, then PUT /users/<id>      only after the email was sent
attributes merged with   "cce_reset_sent_at":["2026-12-04T09:45:00Z"]
```

The two attributes `cce_invite_sent_at` and `cce_reset_sent_at` exist because Keycloak records nothing when it sends these
emails. The Users list compares them with the link lifespan to work out [`attention`](#attention).

### POST /roles

Request, with every field:

```json
{ "name": "FACILITY_ADMIN", "displayName": "Facility administrator", "description": "Manages one facility's staff and data." }
```

| Field | Required | Meaning | Becomes in Keycloak |
|---|---|---|---|
| `name` | Yes. `UPPER_SNAKE_CASE`, at most 100. Permanent | The role's identity. Also the `permission_name` of its gateway rules | Role field `name`. It must be free in Keycloak: a role of that name, console role or not, blocks it |
| `displayName` | Yes. At most 150 | What the consoles show | Attribute `cce_display_name`. Also written to the role's own `description` field, so it reads well in Keycloak's admin console |
| `description` | No | Longer text | Attribute `cce_description`. Left out when not given |

Set by the service, not by the caller: `cce_console_role` = `true` (this is what marks it as a role the console manages),
`cce_system` = `false`, `cce_created_at`, `cce_updated_at`.

```text
1  GET  /roles/FACILITY_ADMIN                   must answer 404, or the name is taken
2  POST /roles
   {"name":"FACILITY_ADMIN",
    "description":"Facility administrator",
    "attributes":{
      "cce_console_role":["true"],
      "cce_system":["false"],
      "cce_display_name":["Facility administrator"],
      "cce_description":["Manages one facility's staff and data."],
      "cce_created_at":["2026-12-04T09:00:00+00:00"],
      "cce_updated_at":["2026-12-04T09:00:00+00:00"]}}
```

A new role has no menus and no gateway rules until you set them with the two endpoints below.

### PUT /roles/:id

Request, with every field:

```json
{ "displayName": "Facility administrator (district)", "description": "Updated text." }
```

`name` in the body is ignored. The role keeps its name, `cce_system` and `cce_created_at`.

```text
GET /roles/FACILITY_ADMIN, then PUT /roles/FACILITY_ADMIN
"description":"Facility administrator (district)",
"attributes":{ "cce_display_name":["Facility administrator (district)"],
               "cce_description":["Updated text."], "cce_updated_at":["..."], ...others as read... }
```

### PUT /roles/:id/menus

Request, with every field:

```json
{ "menuKeys": ["dashboard", "facilities", "admin-users"] }
```

| Field | Meaning | Becomes in Keycloak |
|---|---|---|
| `menuKeys` | The complete set of menus the role should show. `[]` clears them. Keys come from `GET /menus` | Each key is a **client role** named `menu-<key>`. The console role **contains** it as a composite, so Keycloak puts it in the token of everyone who holds the role |

| Menu key | Keycloak client | Keycloak client role |
|---|---|---|
| `dashboard`, `facilities`, `compliance`, `deviations`, `patients`, `events`, `ingestion` | `cce-insights-ui` | `menu-dashboard`, `menu-facilities`, `menu-compliance`, `menu-deviations`, `menu-patients`, `menu-events`, `menu-ingestion` |
| `admin-users`, `admin-roles`, `admin-protocols` | `cce-admin-ui` | `menu-admin-users`, `menu-admin-roles`, `menu-admin-protocols` |

The menu client roles themselves are created once, at service startup, if they are missing
(`POST /clients/<uuid>/roles {"name":"menu-dashboard","description":"Dashboard","clientRole":true}`).

On each save only the difference is sent, once per client:

```text
GET  /clients?clientId=cce-insights-ui                      the client's internal id (cached after the first call)
GET  /clients/<uuid>/roles/menu-dashboard                   once per menu role, to read its representation
POST /roles/FACILITY_ADMIN/composites                       menus added:   [ {client role representation}, ... ]
DELETE /roles/FACILITY_ADMIN/composites                     menus removed: [ {client role representation}, ... ]
```

The person's token then carries, for example:
`"resource_access": { "cce-insights-ui": { "roles": ["menu-dashboard", "menu-facilities"] }, "cce-admin-ui": { "roles": ["menu-admin-users"] } }`.
This service also writes the audit row `ROLE_MENUS_UPDATED`, before the Keycloak calls, in one transaction.

### PUT /roles/:id/permissions

Request, with every field:

```json
{
  "permissions": [
    { "httpMethod": "GET", "uriPattern": "/v1/protocol/protocol-definitions", "description": "List protocols", "category": "Protocols" },
    { "httpMethod": "POST", "uriPattern": "/v1/protocol/protocol-definitions/*/retire", "description": "Retire a protocol", "category": "Protocols" }
  ]
}
```

These are **database rows, not Keycloak data**. Each one becomes a row of `api_permissions` for this role:

| Field | Required | Becomes in `api_permissions` |
|---|---|---|
| `httpMethod` | Yes. `GET`, `POST`, `PUT`, `PATCH` or `DELETE` | `http_method` |
| `uriPattern` | Yes. Starts with `/`, no spaces, at most 512. Ant-style: `*` matches one path segment, `**` matches several | `uri_pattern` |
| `description` | No | `description` |
| `category` | No. At most 255 | `resource_category` (the group shown in the Permissions tab) |
| (the role's name) | | `permission_name` |

The only Keycloak call is a safety check that the role exists: `GET /roles/FACILITY_ADMIN`, and a `POST /roles` or
`PUT /roles/FACILITY_ADMIN` that fills in the description only if the role was missing or its description differs. The gateway
then picks the rows up on its own timer. See [data-dictionary.md](data-dictionary.md#2-api_permissions-gateway-rules).

### DELETE /roles/:id

No request body.

```text
DELETE /roles/FACILITY_ADMIN
```

Run last, after the role's `api_permissions` rows and the audit row have been written in the same transaction. Deleting a role in
Keycloak also removes its composites (the menus) and every assignment of it.

---

## Operational endpoints

### `GET /admin/v1/health`

No token needed.

```json
{ "status": "UP" }
```

Always `200`. The body is `UP` when a database connection is valid within 2 seconds, otherwise `DEGRADED`. A database outage
never makes `/health` itself fail, so a load balancer can still read it. It does not check Keycloak.

### Swagger / OpenAPI

Generated from the controllers by springdoc-openapi, outside the base path: `/swagger-ui.html` (UI) and `/v3/api-docs` (JSON).
Both are open without a token. The spec defines no security scheme, so Swagger UI has no **Authorize** button; to call the API,
use a client that sends a Bearer token.

---

## Authorization

The service refuses what a role may not do, independent of the gateway. It uses the console roles **Keycloak holds for the
caller**, read from Keycloak on every request by the token's `sub`, not the role claim inside the token. `JWT_ROLES_CLAIM_PATH`
(default `realm_access.roles`) only says where the roles live in Keycloak: realm roles, or `resource_access.<client>.roles` for
the client roles of one client. Any other value stops the service at startup.

| Endpoints | Required | Otherwise |
|---|---|---|
| `/admin/v1/health`, Swagger | nothing | |
| `/admin/v1/me` | a valid token whose user exists and is enabled in Keycloak (no role needed) | `401` / `403` |
| every other `/admin/v1/**` path (users, roles, menus, permissions) | the same, plus the `SUPER_ADMIN` role | `401` / `403 FORBIDDEN` |

A deactivation or role change therefore applies to this service from the caller's next request.

---

## Protocols

**This service has no protocol endpoints.** `cce-admin-ui`'s Protocols tab calls `cce-protocol-service`'s own API **through the
gateway**, with the user's token:

| Method | Path (through the gateway) | Used for |
|---|---|---|
| `GET` | `/v1/protocol/protocol-definitions` | List, paged (`page`, `size`, `sort`) |
| `GET` | `/v1/protocol/protocol-definitions/{id}` | One definition |
| `POST` | `/v1/protocol/protocol-definitions` | Upload; body `{ "planDefinitionJson": "<the resource as a string>" }` |
| `POST` | `/v1/protocol/protocol-definitions/{id}/retire` | Retire |

Not offered: delete, rebuild-index, action definitions. Full request and response details are in
[cce-protocol-service's API reference](../../cce-protocol-service/docs/api-reference.md).

A role can use them only if it has the **Protocols** menu **and** gateway rules allowing the calls. `SUPER_ADMIN` gets the menu
at startup and the rules from the seed migration V5 (`GET` and `POST /v1/protocol/protocol-definitions/**`). For any other
role, a `SUPER_ADMIN` gives it the Protocols menu and adds three rules on the role's Permissions tab: `GET /admin/v1/me`, and
`GET` and `POST /v1/protocol/protocol-definitions/**`. See [architecture-overview.md](architecture-overview.md) and
[deployment-guide.md](deployment-guide.md).

**What comes back** (the UI decides by HTTP status first):

| Call | Success | Failure |
|---|---|---|
| list | `200`, a Spring `Page`: `content[]`, `totalElements`, `totalPages`, `number`, `size`, `first`, `last` | — |
| detail | `200`, `{ id, url, version, canonical, status, loadedAt, definition }` (`status` `ACTIVE` / `RETIRED`) | `404` unknown id |
| upload | `201`, the new definition (`ACTIVE`) | `400` the same `(url, version)` exists, message `Protocol definition already exists for url=…, version=…` (**400, not 409**); `400` blank body; `422` not FHIR JSON or failed protocol validation |
| retire | `200`, the definition now `RETIRED` | `409` already retired; `404` unknown id |

Errors from the protocol service look like `{ status, error, message, timestamp }`. Some answers come from the **gateway**
instead, with a different body:

- **`403`** `{ error, message: "Access denied: Insufficient permissions", status }` when the role has no matching rule.
- An **empty `403`** when the browser's `Origin` is not in the gateway's `ALLOWED_ORIGINS` (refused by CORS before any
  permission check; see [deployment-guide.md](deployment-guide.md)).
- **`500`** with no `message` (only `timestamp, path, status, error, requestId`) when the protocol service is **down**; the
  gateway does not turn that into `502`/`503`. A request with no token is also a gateway `500` ("Invalid Authorization header").

So the UI treats any `5xx` or network failure as "protocol service unavailable".

Retiring sets the status to `RETIRED` **and deletes the protocol's trigger-index entries**, so it stops matching new events;
existing enrollments are untouched. There is no un-retire.

Who uploaded or retired a protocol is not recorded.

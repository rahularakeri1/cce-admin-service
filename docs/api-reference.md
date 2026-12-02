# API Reference — Admin Service

Base path: `/admin/v1`. Content type: `application/json` on request and response.

This is the hand-written contract the service implements, derived from `CCE_Admin_Module_PRD.pdf` §7, §8 and Appendices A/B. It exists alongside
the generated OpenAPI/Swagger UI (B-06) rather than instead of it: Swagger gives integrating engineers
a live, explorable spec; this document gives the "why" behind each shape and error code, matching how
every other service in this platform documents itself (`api-reference.md` as the authoritative
narrative contract — see the Rwanda handover's documentation convention note).

All endpoints require a Bearer JWT except `GET /health`. A caller reaching this service has already
passed `gateway-service`'s authorization check for the route; this service re-validates the JWT
independently (defense in depth — [architecture-overview.md §5](architecture-overview.md#5-request-lifecycle-authenticated-endpoints)).

## Response envelope

Success:
```json
{ "data": { }, "pagination": { "page": 0, "pageSize": 20, "total": 0 } }
```
`pagination` is present only on list endpoints (B-04 — default page size 20, max 100).

An optional `warnings` array may accompany a success response when the primary operation succeeded
but a non-critical side effect didn't (e.g. `POST /users`' invitation email failing to send — see
below). `warnings` never downgrades the HTTP status; it's informational only.

Error:
```json
{ "error": { "code": "VALIDATION_ERROR", "message": "..." } }
```

## Error codes

| HTTP | Code | When |
|---|---|---|
| 400 | `VALIDATION_ERROR` | Body or query failed validation |
| 401 | `UNAUTHENTICATED` | Missing, invalid or expired token |
| 403 | `FORBIDDEN` | Role lacks permission, the account is disabled in Keycloak, or the token's subject is no Keycloak user |
| 404 | `USER_NOT_FOUND` / `ROLE_NOT_FOUND` / `MENU_NOT_FOUND` | Unknown id (a menu: unknown menu key) |
| 409 | `DUPLICATE_ROLE_NAME` / `EMAIL_IN_USE` / `USERNAME_IN_USE` | Name already used (roles: unique constraint; people: Keycloak refused the create, or another person has the email) |
| 409 | `ADMIN_MENU_REQUIRED` / `SUPER_ADMIN_MENU_REQUIRED` / `ADMIN_MENU_SUPER_ADMIN_ONLY` | A role's menu set breaks the menu rules (SUPER_ADMIN must keep every menu; Users, Roles, Menus are SUPER_ADMIN-only) — see `PUT /roles/:id/menus` |
| 409 | `ROLE_IN_USE` | Delete of a role still held by people (asked of Keycloak) |
| 409 | `SYSTEM_ROLE_IMMUTABLE` | Modify or delete of an `is_system` role |
| 502 | `KEYCLOAK_SYNC_FAILED` | A Keycloak call failed (or Keycloak could not be read); changes already made in Keycloak were reversed where possible — see [architecture-overview.md §7](architecture-overview.md#7-consistency-model) |

Every code above maps 1:1 to `@RestControllerAdvice` per milestone B1 — build this mapping before any
other endpoint, since every later milestone depends on it (PRD milestone note).

---

## Current user

### `GET /me`

Caller's own profile, resolved from the JWT.

```json
{ "data": { "id": "...", "username": "...", "roles": ["FACILITY_ADMIN"], "facilityScope": "..." } }
```

No pagination. `id` is the caller's **Keycloak user id**. `roles` is role **names**, not full role objects: the roles Keycloak holds for the caller in the configured pocket (`JWT_ROLES_CLAIM_PATH`) that are also defined in this service's `roles` table — not the raw JWT claim, whose realm roles also include Keycloak-internal ones (`default-roles-cce`, `offline_access`, `uma_authorization`). `facilityScope` comes from the token's `facility_scope` claim (the Keycloak attribute `facility_scope`, mapped by the realm's `cce-profile` scope), or is absent.

The caller is looked up in Keycloak **by the token's `sub`**, on every request. A token whose subject is no Keycloak user, or whose user is **disabled**, is rejected with `403` before this endpoint runs. A person created directly in Keycloak and holding no console role is **not** rejected: `/me` answers `200` with `roles: []`; only the management endpoints are `403` for them.

> The console records no logins (Keycloak owns sign-ins; the Users list's "needs attention" replaces the PRD's last-login signal), so there is no `lastLoginAt` and the `auth_time` claim is not used. See [design-keycloak-users.md](design-keycloak-users.md).

### Menus are in the login token, not asked of this service

There is **no `GET /me/menus`** any more (removed in improve/keycloak-menus phase 5, [design-keycloak-menus.md](design-keycloak-menus.md)).
Each console draws its sidebar from the person's login token: Keycloak puts the menu roles `menu-<key>` the person's console
roles contain into `resource_access.<client>.roles` (`cce-insights-ui` for Insights pages, `cce-admin-ui` for this console's
tabs), and the console keeps its own fixed list of label, icon, path and order per key (the list is `GET /menus` below). So a
sidebar works even when this service is down, and it never disagrees with what the gateway lets the person call. A role or
menu change reaches a token at its next refresh (about 5 minutes once the realm's access token lifespan is 300 s) or when the
person signs in again. Which pages a role holds is set with `PUT /roles/:id/menus`.

A role needs the gateway permission row `GET /admin/v1/me` only if its console uses `/me` (the admin console does); Insights
needs no row of this service for its sidebar. Older environments still have the row `GET /admin/v1/me/menus` (seeded by V2) —
harmless, unused.

---

## Users

> People are read from and written to **Keycloak only** — this service stores no copy of them. A user's `id` is their **Keycloak id**; `lastLoginAt` is gone; `isSystem` is the Keycloak attribute `cce_system` (`"true"`); `facilityScope` is the attribute `facility_scope`; `attention` (`INVITE_PENDING`, `INVITE_EXPIRED`, `RESET_PENDING`, `EMAIL_UNVERIFIED` or null) is worked out from Keycloak. Anyone created directly in Keycloak appears in the list with no import step. The realm must first be prepared with `scripts/setup-realm-attributes.py`. See [design-keycloak-users.md](design-keycloak-users.md).

`/admin/v1/users`

| Method | Path | Purpose |
|---|---|---|
| `GET` | `/` | List, filtered, paginated |
| `POST` | `/` | Create — the Keycloak account, its attributes, roles and the invitation email, in one call |
| `GET` | `/:id` | Fetch |
| `PUT` | `/:id` | Update profile fields |
| `PATCH` | `/:id/status` | Activate / deactivate |
| `PUT` | `/:id/roles` | Replace role assignment |
| `POST` | `/:id/reset-password` | Trigger a Keycloak password reset |

### `GET /admin/v1/users`

Query params (all optional, combined with AND): `status` (`ACTIVE` or `INACTIVE`, any case — `LOCKED` was dropped, see data-dictionary.md §2.1),
`roleId`, `facilityScope` (exact, case-insensitive), `q` (case-insensitive substring of username, email,
first or last name; `%` and `_` are literal), `page` (0-based, default 0), `pageSize` (1–100, default 20)
(B-30). A bad `status`, `roleId`, `page` or `pageSize` is `400 VALIDATION_ERROR`.

Newest first (by Keycloak's creation time). Each item has the same shape as the `POST` response (including `roles` as the role names this
console manages, and `attention`, which the UI shows in the Users list). The envelope carries `pagination: { page, pageSize, total }`.
Keycloak cannot combine these filters in one search, so the service loads all users in one call and filters, sorts and pages in memory (the
console serves tens of users). A `roleId` that matches no role gives an empty page.

### `POST /admin/v1/users`

**Keycloak only.** Creates the account in Keycloak, sets its `facility_scope` attribute (only when one is given), assigns the roles, writes the
`admin_audit_log` (`USER_CREATED`) row, and triggers a combined `VERIFY_EMAIL` + `UPDATE_PASSWORD` Keycloak action email as the very last
step. There is no local row and no database transaction around the Keycloak calls. If a step after the account exists fails, the half-created
account is **deleted again**. See [flow-diagrams.md](flow-diagrams.md#flow-2--user-creation) for the full sequencing.

```json
{ "username": "...", "email": "...", "firstName": "...", "lastName": "...",
  "facilityScope": "...", "roleIds": ["..."] }
```

`username` 3–100 chars of letters, digits and `. _ @ + -`; `email` a valid address; both are
**lower-cased by the server** before anything else (Keycloak does the same, so what the console shows and what Keycloak holds match). `facilityScope` is optional free text. `roleIds` may be
empty — a user with no roles is allowed; duplicates in it are collapsed.

`201` with the created user:

```json
{ "data": { "id": "...", "username": "mira.live", "email": "mira@example.org", "firstName": "Mira",
  "lastName": "Live", "status": "ACTIVE", "roles": ["FACILITY_ADMIN"], "facilityScope": "Kigali",
  "isSystem": false, "attention": "INVITE_PENDING", "createdAt": "..." } }
```

No separate "send invite" step is exposed — creation handles it automatically.

**Checks that run first — nothing is created.** In this order: body validation → every `roleId` is a console role (`400 Unknown roleId`;
roles live in Keycloak, so a role deleted there is simply unknown here). Username and email duplicates are
decided by **Keycloak** when it is asked to create the account (`409 USERNAME_IN_USE` / `EMAIL_IN_USE`, any letter case).

**Invitation email.** One action-token email covering both `VERIFY_EMAIL` and `UPDATE_PASSWORD` in
sequence, link valid for **72 hours** (`KEYCLOAK_INVITE_LIFESPAN_SECONDS`, matching this platform's
existing `onboard-insights-user.sh` precedent). The link sends the user on to `cce-admin-ui`
(`KEYCLOAK_INVITE_CLIENT_ID` / `KEYCLOAK_INVITE_REDIRECT_URI`). If the send fails, it does **not** fail
the request — the account, attributes and roles are already fully valid at that point, so the response is still
`201`, with a `warnings` entry instead (and `attention` is `INVITE_EXPIRED`, since no invitation is out):
```json
{ "data": { "...": "..." }, "warnings": ["Invitation email could not be sent — use Reset Password to resend"] }
```
The same failure is noted in that `USER_CREATED` audit row's `after` JSON (`"inviteEmailSent": false`)
rather than written as a separate audit action; the send time is **not** stamped. After a successful send the service stamps the Keycloak
attribute `cce_invite_sent_at` (a failure to stamp is only logged — the email did go out). No automatic retry — `POST /users/:id/reset-password`
(Milestone 6) is the recovery path, same as for an expired/lost link (see that endpoint below). A realm
with no SMTP configured fails every send this way — locally run `scripts/setup-local-mail.sh`.

**Failure shapes.**
- **Keycloak definitively refuses the account** because that username/email already exists → nothing was created; `409 EMAIL_IN_USE` /
  `USERNAME_IN_USE` — a clean "no", not a `502`.
- **Keycloak fails creating the account** → `502 KEYCLOAK_SYNC_FAILED`, no audit row. (After an *ambiguous* failure such as a timeout, Keycloak may
  have created the account anyway; it then shows up in the Users list and can be used or removed in Keycloak — see
  [architecture-overview.md §7](architecture-overview.md#7-consistency-model).)
- **The account exists but setting its attribute or assigning its roles fails** → the account is **deleted again** in Keycloak, a
  reconciliation row is written in its own transaction — `action=USER_PROVISIONING_FAILED`, `entity_type='USER'`,
  `entity_id=<the Keycloak account's id>`, `after={keycloakId, username, email, reason}` — and the answer is `502 KEYCLOAK_SYNC_FAILED`. If that
  delete fails too, the stray account is still there and the audit row is how an admin finds it. A realm that never declared the
  `facility_scope` attribute (`scripts/setup-realm-attributes.py` not run) fails here whenever a facility scope is sent. See
  [data-dictionary.md §2.2](data-dictionary.md#22-admin_audit_logaction).

No email is sent in either `502` case: nobody gets a link to an account that is not fully usable.

| Status | Cause |
|---|---|
| `400` | `VALIDATION_ERROR` — missing/invalid fields, malformed JSON, or an unknown `roleId` |
| `409` | `EMAIL_IN_USE` — already in Keycloak (any letter case) |
| `409` | `USERNAME_IN_USE` — already in Keycloak (any letter case) |
| `502` | `KEYCLOAK_SYNC_FAILED` — nothing was left behind (or, for the confirmed-account shape, only the reconciliation audit row) |

All the endpoints below change Keycloak **only**, in an ordered list of steps (`KeycloakChangeSet`): if a step fails, the ones already
applied are **reversed** (best effort) and the answer is `502 KEYCLOAK_SYNC_FAILED`. The audit row is written **after** every step has
succeeded, so a failed action leaves no audit row. If a *reversal* fails, Keycloak may differ from what was asked, so a `USER_SYNC_FAILED` row
is written in its own transaction (see [data-dictionary.md §2.2](data-dictionary.md#22-admin_audit_logaction)); there is no automatic repair.
See [flow-diagrams.md Flow 3](flow-diagrams.md#flow-3--role-assignment-diff).

People are addressed by their **Keycloak id** in every URL (`:id`); the console never looks anyone up by email.

### `GET /admin/v1/users/:id`

The same shape as a `POST` response (`roles` as role names, `isSystem`, `attention`). `404 USER_NOT_FOUND` for an
unknown id, `400` for a malformed one.

### `PUT /admin/v1/users/:id`

```json
{ "firstName": "...", "lastName": "...", "email": "...", "facilityScope": "..." }
```

Profile only — not username (permanent), `status` or roles. All three names/email are required;
`facilityScope` may be null. Email is lower-cased.

- **Changing the email** (a) must not belong to another user → `409 EMAIL_IN_USE`, nothing
  changes (the check lists Keycloak's users); (b) sets it in Keycloak and marks it **unverified**; (c) after the
  update, sends a `VERIFY_EMAIL` email to the *new* address. A failed send does not fail the request: `200` with a
  `warnings` entry. Nothing breaks for the person meanwhile: the console identifies them by Keycloak id, not email.
- An unchanged email leaves Keycloak's verified flag alone and sends nothing.
- `facilityScope` is written to the Keycloak attribute `facility_scope` (null removes it) in the same step list as the profile; if either fails both are reversed.
- Audits `USER_UPDATED` with before/after of the four fields, after the changes succeeded.

### `PATCH /admin/v1/users/:id/status`

```json
{ "status": "INACTIVE" }
```

`ACTIVE` or `INACTIVE` only (`LOCKED` does not exist). **Deactivating** **disables** the Keycloak account
**and ends all its sessions**, so an already-issued refresh token stops working at once. The person's
Keycloak role assignments are **kept**. **Re-activating** re-enables the account and restores access without
re-selecting roles (B-34). Audits `USER_DEACTIVATED` /
`USER_REACTIVATED`.

Effect timing: this service refuses the user from the very next request (Keycloak's `enabled` is read on
every call). A token already issued stays valid for other services until it expires (minutes), because
they only validate the token — ending the Keycloak sessions stops *refresh*, not an unexpired access token.

Asking for the status the user already has is a no-op: `200`, no Keycloak change, no audit row.

| Status | Cause |
|---|---|
| `409` | `SYSTEM_USER_IMMUTABLE` — the target is a system account |
| `409` | `CANNOT_DEACTIVATE_SELF` — you cannot deactivate your own account |
| `409` | `LAST_SUPER_ADMIN` — would leave no active `SUPER_ADMIN` |
| `404` / `400` | unknown user / invalid `status` |
| `502` | `KEYCLOAK_SYNC_FAILED` — nothing changed (if ending the sessions fails, the disable is reversed) |

### `PUT /admin/v1/users/:id/roles`

```json
{ "roleIds": ["...", "..."] }
```

**Full-replacement semantics** — the payload is the complete desired set, not a delta (empty = no roles).
The service diffs it against the roles Keycloak currently holds for the person (only those this console manages —
Keycloak's built-ins such as `default-roles-cce` are never touched) and assigns/removes **only the roles that
actually changed** in Keycloak, in the configured pocket (B-35) — a user with 5 roles who gains a 6th causes exactly one assign call
and no removes; see [flow-diagrams.md](flow-diagrams.md#flow-3--role-assignment-diff). The same set again
is a no-op (`200`, no Keycloak change, no audit row). Audits `USER_ROLES_UPDATED` with the before/after role
*names*.

| Status | Cause |
|---|---|
| `400` | unknown `roleId` |
| `409` | `SYSTEM_USER_IMMUTABLE` — the target is a system account |
| `409` | `LAST_SUPER_ADMIN` — removing `SUPER_ADMIN` from the only active holder |
| `502` | `KEYCLOAK_SYNC_FAILED` — any Keycloak change already made was reversed (if that fails, `USER_SYNC_FAILED` is audited) |

### `POST /admin/v1/users/:id/reset-password`

No body. Sends the same combined `VERIFY_EMAIL` + `UPDATE_PASSWORD` action email `POST /users` sends at
creation (72-hour link); no password ever passes through this service (B-36). `200` with `{ "sent": true }`.
Each call issues a fresh link and invalidates any earlier unused one. After the send the service stamps the Keycloak attribute
`cce_reset_sent_at` (a failure to stamp is only logged) and audits `USER_PASSWORD_RESET`, only when the email was actually sent.

Serves two purposes with the same call: **resend** (the creation email expired, was lost, or failed) and
**genuine reset** (a security concern for an already-onboarded user).

| Status | Cause |
|---|---|
| `409` | `USER_NOT_ACTIVE` — an inactive account can't use the link; reactivate first |
| `502` | `KEYCLOAK_SYNC_FAILED` — unlike creation (where a failed email is a warning), the email *is* the whole operation here |
| `404` | unknown user |

`cce-admin-ui` surfaces this more prominently — the **Attention** column with a **Resend invite / reset / verification**
button — for any user whose `attention` is set; every other user has it on their detail page.

**`attention`** (null when nothing needs attention; a disabled user is never flagged) is worked out from Keycloak: `INVITE_PENDING` — no
password yet and the last invite/reset email is still inside its lifespan (`KEYCLOAK_INVITE_LIFESPAN_SECONDS`, 72 h); `INVITE_EXPIRED` — no
password yet and that email is older (or the invitation could not be sent); `RESET_PENDING` — a reset email was sent (`cce_reset_sent_at`)
within its lifespan and the password is older than it; `EMAIL_UNVERIFIED` — everything else with an unverified email. The send times are the
attributes `cce_invite_sent_at` / `cce_reset_sent_at`; "has a password / when it was set" comes from Keycloak's credentials. The credentials
are only asked for people who could need attention, so a page of users costs no call per row.

**Lockout guards (not in the PRD).** The first admin is created by hand, so the console refuses actions
that would leave nobody able to administer it:

- **System accounts are read-only.** A user with `isSystem = true` (Keycloak attribute `cce_system` = `"true"`; the bootstrap admin) cannot be edited,
  deactivated or have its roles changed by **anyone** — `PUT /users/:id`, `PATCH /users/:id/status` (even to
  its current value) and `PUT /users/:id/roles` all answer `409 SYSTEM_USER_IMMUTABLE`, before any Keycloak
  call. Checked first, ahead of every rule below. **Password reset is the one exception**: it changes
  nothing about the account and is the recovery path if that admin forgets their password. Users created
  through the console are never system accounts.
- A user cannot deactivate **themselves**.
- The **last active `SUPER_ADMIN`** cannot be deactivated or have the role removed.

The "last active `SUPER_ADMIN`" check asks Keycloak who holds the role and counts those enabled.

A system account that was disabled out of band is restored by re-running `scripts/bootstrap-admin.sh`.

---

## Roles

`/admin/v1/roles`

| Method | Path | Purpose |
|---|---|---|
| `GET` | `/` | List |
| `POST` | `/` | Create |
| `GET` | `/:id` | Fetch |
| `PUT` | `/:id` | Update `displayName` / `description` only — `name` is immutable |
| `DELETE` | `/:id` | Delete — guarded |
| `GET` / `PUT` | `/:id/menus` | Read / replace the role's menu set |
| `GET` / `PUT` | `/:id/permissions` | Read / replace the role's permission set |
| `POST` | `/:id/sync` | Re-save the role's definition in Keycloak ("Re-sync") |

Since improve/keycloak-menus phase 6 **roles live in Keycloak, not in a database table** (see [design-keycloak-menus.md](design-keycloak-menus.md)).
A console role is a Keycloak role (in the pocket `JWT_ROLES_CLAIM_PATH` names) carrying the attribute `cce_console_role=true`; Keycloak's own
roles and any role made by hand have no such flag and are not listed (their names still count as taken). The role's **`id` is the Keycloak role
id**; `displayName`, `description`, `isSystem` and the times are attributes of that role (`cce_display_name`, …); Keycloak's own description field is kept equal to the display name but never read. Every read asks Keycloak, so
**a Keycloak failure on create, update or delete is `502 KEYCLOAK_SYNC_FAILED` and nothing is recorded** (it used to be best effort).

### `POST /admin/v1/roles`

```json
{ "name": "FACILITY_ADMIN", "displayName": "Facility Administrator", "description": "..." }
```

`name` must be `UPPER_SNAKE_CASE` and is **permanent** — there is no rename endpoint. Precisely:
uppercase letters and digits, words separated by a **single** underscore, starting with a letter,
at most 100 characters (`FACILITY_ADMIN`, `L2_SUPPORT` pass; `facility_admin`, `_ADMIN`, `ADMIN_`,
`FAC__ADMIN`, `1ADMIN` don't). `displayName` is required (max 150); `description` is optional. `201`
on success, with the created role:

```json
{ "data": { "id": "...", "name": "FACILITY_ADMIN", "displayName": "Facility Administrator",
  "description": "...", "isSystem": false, "createdAt": "...", "updatedAt": "..." } }
```

`GET /roles` returns the same shape as an array, ordered by `name` (not paginated — the set is
small). A malformed JSON body or a non-UUID `:id` in any path is also `400 VALIDATION_ERROR`, never a
`500`.

| Status | Cause |
|---|---|
| `400` | `VALIDATION_ERROR` — `name` not `UPPER_SNAKE_CASE` |
| `409` | `DUPLICATE_ROLE_NAME` — a Keycloak role of that name exists (console role or not) |
| `409` | `ROLE_NAME_RESERVED` — `api_permissions` already holds rows under that name |
| `502` | `KEYCLOAK_SYNC_FAILED` — Keycloak could not create the role; nothing was created or audited (if only the audit write fails, the new Keycloak role is removed again) |

### `PUT /admin/v1/roles/:id`

Only `displayName` and `description` are accepted; a `name` field in the body, if present, is
ignored rather than rejected — keep the client from needing special-case handling for an otherwise
uniform "replace this resource" shape. **Decided (Milestone 3):** ignore, not `400`. `displayName` is
required; a blank `description` is stored as `null`. A system role (`is_system`) cannot be modified at
all → `409 SYSTEM_ROLE_IMMUTABLE`. `502 KEYCLOAK_SYNC_FAILED` if Keycloak cannot be updated (the role stays as it was).

### `DELETE /admin/v1/roles/:id`

`204` with no body on success: the role's `api_permissions` rows and the audit row are written first, and the Keycloak role (its menus and
assignments with it) is deleted **last**, in the same transaction — so if Keycloak fails the whole delete rolls back (`502`). Audits `ROLE_DELETED`.
The system-role check runs first, then the in-use check.

| Status | Cause |
|---|---|
| `409` | `ROLE_IN_USE` — one or more people still hold this role (Keycloak is asked who holds it) |
| `409` | `SYSTEM_ROLE_IMMUTABLE` — `isSystem` is true (e.g. `SUPER_ADMIN`) |
| `502` | `KEYCLOAK_SYNC_FAILED` — Keycloak could not delete the role; nothing was deleted |

### `GET /admin/v1/roles/:id/menus`, `PUT /admin/v1/roles/:id/menus`

A role's menus are kept **in Keycloak** (improve/keycloak-menus phase 3, see
[design-keycloak-menus.md](design-keycloak-menus.md)): each page is a client role `menu-<key>` on its console's client
(`cce-insights-ui` for Insights pages, `cce-admin-ui` for the admin tabs; `KEYCLOAK_INSIGHTS_MENU_CLIENT_ID`,
`KEYCLOAK_ADMIN_MENU_CLIENT_ID`), and the role **contains** the menu roles of its pages (a composite role). Keycloak then
puts them in the login token of everyone holding the role.

`GET` returns the role's menu keys, in catalog order (cross-reference against `GET /menus` for labels —
`cce-admin-ui`'s Role Detail → Menus tab does exactly this, F-13). `PUT` replaces the full set.

```json
{ "menuKeys": ["dashboard", "facilities"] }
```

Full-replacement semantics — the payload is always the complete desired set; an empty list clears the
role's menus. Duplicate keys in the payload are collapsed. Saving the same set twice succeeds and
still writes an audit row. If **any** key is not in the catalog, the whole request is rejected with
`404 MENU_NOT_FOUND` and the existing set is left untouched. Allowed on system roles too. The admin console's own tabs
are menus too, so three rules apply — all `409`, all checked before anything is saved or audited:

| Rule | Code |
|---|---|
| `SUPER_ADMIN`'s four admin tabs (Users, Roles, Menus, Protocols) cannot be removed — a request that omits any of them is refused, so nobody can lock themselves out | `ADMIN_MENU_REQUIRED` |
| `SUPER_ADMIN` must also keep **every Insights page** — it is the role that sees everything, so a request that omits any menu of the catalog is refused; removing one would silently hide that page from every SUPER_ADMIN | `SUPER_ADMIN_MENU_REQUIRED` |
| The **Users, Roles and Menus** tabs can only be given to `SUPER_ADMIN` — every call behind them is `SUPER_ADMIN`-only | `ADMIN_MENU_SUPER_ADMIN_ONLY` |

So `SUPER_ADMIN`'s menu set is fixed: **the whole catalog** (the admin tabs are checked first, so a request missing one
of them is `ADMIN_MENU_REQUIRED`; any other missing entry is `SUPER_ADMIN_MENU_REQUIRED`). A page added to the catalog in
a release is given to `SUPER_ADMIN` automatically at the next start. The Protocols tab and the Insights pages stay
assignable to every **other** role. The UI shows `SUPER_ADMIN`'s menus ticked and locked, and greys out what the
server would refuse.

On save the service: writes the `ROLE_MENUS_UPDATED` audit row (before/after menu keys) inside its transaction; creates
the role in Keycloak if it is missing there (e.g. created while Keycloak was down) and the menu roles if they are
missing; then adds and removes only the menu roles that differ, each paired with its reversal. If Keycloak fails
part-way, what was already changed is reversed, the audit row rolls back, and the answer is `502 KEYCLOAK_SYNC_FAILED`.

```json
{ "data": { "menuKeys": [...] } }
```

**When the change shows.** A console draws its menus from the login token, so it sees the change at the token's next
refresh (about 5 minutes once the access token is shortened, design §4; also when the tab regains focus) or after signing in
again.

### `GET /admin/v1/roles/:id/permissions`, `PUT /admin/v1/roles/:id/permissions`

`GET` returns the role's rows from `api_permissions` (`permission_name` = role name), ordered by pattern
then method:

```json
{ "data": { "permissions": [
  { "id": 43, "httpMethod": "GET", "uriPattern": "/v1/insights/compliance/**",
    "description": "Read compliance insights", "category": "COMPLIANCE" }
] } }
```

`PUT` replaces the **complete** set (the body is never a diff) and then makes sure the role exists in Keycloak:

```json
{ "permissions": [
  { "httpMethod": "GET", "uriPattern": "/v1/insights/compliance/**", "description": "...", "category": "COMPLIANCE" }
] }
```

1. In **one transaction**: rows are diffed on `(httpMethod, uriPattern)` — kept rows keep their `id` and
   get the new description/category, removed rows are deleted, new rows inserted — and
   `ROLE_PERMISSIONS_UPDATED` is audited. This commits.
2. **Then** this service creates (or updates) the role definition in Keycloak, in the configured pocket (never inside that transaction, so it cannot roll it back). gateway-service is **not** called; it loads `api_permissions` at startup, so a changed rule reaches the gateway after its next restart.

`200` with `{ "permissions": [...], "syncStatus": "SYNCED" }` when both succeed. If creating the Keycloak role fails:
`502 KEYCLOAK_SYNC_FAILED`, the rows **and** the audit row stay saved — see
[flow-diagrams.md](flow-diagrams.md#flow-4--permission-replacement--sync).

| Status | Cause |
|---|---|
| `400` | `VALIDATION_ERROR` — `httpMethod` not one of `GET POST PUT PATCH DELETE` (upper case); `uriPattern` blank, not starting with `/`, containing spaces or longer than 512; `category` longer than 255; the same `(method, pattern)` twice in one request |
| `404` | `ROLE_NOT_FOUND` |
| `409` | `SYSTEM_ROLE_IMMUTABLE` — `SUPER_ADMIN`'s permissions cannot be edited (removing `/admin/v1/**` would lock every admin out) |
| `409` | `ROLE_IN_USE` — an **empty** set while people still hold the role (asked of Keycloak): they would lose all gateway access. An empty set is allowed once nobody holds the role |
| `502` | `KEYCLOAK_SYNC_FAILED` — rows saved, the Keycloak role definition could not be re-saved (Re-sync retries it) |

### `POST /admin/v1/roles/:id/sync`

Re-saves this role's definition (its description = display name) in Keycloak, without changing any row — the manual "Re-sync" action `cce-admin-ui` shows after a `KEYCLOAK_SYNC_FAILED` (F-14). Since the role already lives in Keycloak this is now a safety net rather than a repair. `200` on success with the same `{ permissions, syncStatus: "SYNCED" }` shape as `PUT`, `502 KEYCLOAK_SYNC_FAILED` if it fails. Changes no data, so it writes no audit row. Creating a role creates it in Keycloak, deleting a role removes exactly that role from Keycloak; no other Keycloak role is ever deleted. gateway-service is not called (see [design-keycloak-users.md](design-keycloak-users.md)); the service account needs `manage-realm` (realm roles) or `manage-clients` (client roles) for this.

**There is no stored sync status.** The API does not keep one: `syncStatus` appears only on a response that follows a successful sync, and
`cce-admin-ui` shows "status unknown" until the first Save or Re-sync in a session.

---

## Menus

`/admin/v1/menus`

| Method | Path | Purpose |
|---|---|---|
| `GET` | `/` | The pages a role can be given (read-only) |

**The catalog is fixed in code** (improve/keycloak-menus phase 3, [design-keycloak-menus.md](design-keycloak-menus.md)).
A menu is a pointer to a page that has to exist in a console's code, so the list — its keys, labels, paths, icons and
order — changes with a release, not on a screen. There is no `POST`, `PUT` or `DELETE` (`405`); editing, arranging
and deactivating entries (`PUT /menus/:id`, `PUT /menus/order`) were removed with the move. Which pages each role holds
is `PUT /roles/:id/menus` above.

`GET` returns the whole catalog (not filtered by the caller's roles — a person's own menus are in their login token): the 7 Insights pages
first, then the admin console's 4 tabs, each in sidebar order. Flat list — no nesting. Each entry:
`{ menuKey, console, label, path, icon, sortOrder }`, where `console` is `INSIGHTS` or `ADMIN` and `sortOrder` the
position within its console.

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
| `admin-menus` | ADMIN | Menus | `/menus` |
| `admin-protocols` | ADMIN | Protocols | `/protocols` |

`MENU_UPDATED`, `MENU_ORDER_UPDATED`, `MENU_CREATED` and `MENU_DELETED` are no longer written; rows from earlier releases
stay in the audit log. Like everything under `/admin/v1` except `/me` and `/health`, this needs `SUPER_ADMIN`.

---

## Permission catalog

`/admin/v1/permission-catalog`

| Method | Path | Purpose |
|---|---|---|
| `GET` | `/` | The suggestion list for a role's permissions (read-only) |

A **suggestion list**, fixed in code (improve/permission-catalog, [design-permission-catalog.md](design-permission-catalog.md)): one entry per
screen, each with the permission rows that screen needs. The admin console shows it as ticks on a role's Permissions tab. It only suggests:
saving rows is still `PUT /roles/:id/permissions`, and nothing about menus or roles changes. There is no `POST`, `PUT` or `DELETE` (`405`/`4xx`).
It reads nothing from the database and exposes no role's rows. Like everything under `/admin/v1` except `/me` and `/health`, it needs
`SUPER_ADMIN` (`403` for anyone else, `401` without a token).

`GET` returns the whole list, not filtered by the caller: the Insights pages with a menu first (sidebar order), then the Insights pages without
one, then the admin console's Protocols tab. Each entry:

```json
{ "data": [ { "key": "compliance", "group": "INSIGHTS", "label": "Compliance",
    "description": "Compliance overview and protocol analytics", "menuKey": "compliance",
    "rows": [ { "httpMethod": "GET", "uriPattern": "/v1/insights/facilities/**",
                "description": "Facility analytics, adoption, activity and compliance summaries", "category": "Insights" } ] } ] }
```

`key` is the screen's menu key where it has a menu (`menuKey` is then the same value; `null` for a page without a menu: `practitioners`,
`intelligence`, `exports`); `group` is `INSIGHTS` or `ADMIN`. Each row has the shape of a saved permission, so the console sends the rows it
ticks as they are. The list never offers anything under the admin management API (`/admin/v1/users`, `/roles`, `/menus`): those tabs are
`SUPER_ADMIN`'s alone. The entries and why each row is there: [design-permission-catalog.md §3](design-permission-catalog.md#3-the-list-traced-from-the-code-2026-12-02).

---

## Operational endpoints

### `GET /health`

Unauthenticated (B-05).

```json
{ "status": "UP" }
```

Best-effort DB status — a DB outage should not make `/health` itself throw; report degraded status
in the body rather than erroring, so load balancers can still reach the endpoint to read it.

### Swagger / OpenAPI

Generated from controllers via springdoc-openapi (B-06); served at the service's standard
`/swagger-ui.html` and `/v3/api-docs`. Covers every endpoint above — if it doesn't, that's a gap in
the controller annotations, not a gap in this document.

---

## Authorization (Milestone 7)

The service refuses what a role may not do, independent of the gateway, using the roles **Keycloak holds for the caller**
(read from Keycloak on every request, not the token's role claim — see [architecture-overview.md §9.9](architecture-overview.md#99-milestones-78--role-aware-console-and-protocol-management)):

| Endpoints | Required | Otherwise |
|---|---|---|
| `/admin/v1/health`, Swagger | none | |
| `/admin/v1/me` | a signed-in user who is enabled in Keycloak (no role needed) | `401` / `403` |
| every other `/admin/v1/**` (users, roles, menus, permissions) | `SUPER_ADMIN` | `403 FORBIDDEN` |

---

## Protocols (Milestone 8)

**This service has no protocol endpoints.** `cce-admin-ui`'s Protocols tab calls `cce-protocol-service`'s own
API **through the gateway** with the user's token:

| Method | Path (through the gateway) | Used for |
|---|---|---|
| `GET` | `/v1/protocol/protocol-definitions` | List, paged (`page`, `size`, `sort`) |
| `GET` | `/v1/protocol/protocol-definitions/{id}` | One definition |
| `POST` | `/v1/protocol/protocol-definitions` | Upload — body `{ "planDefinitionJson": "<the resource as a string>" }` |
| `POST` | `/v1/protocol/protocol-definitions/{id}/retire` | Retire |

Not in v1: delete, rebuild-index, action definitions. Full request/response details are in
[cce-protocol-service's API reference](../../cce-protocol-service/docs/api-reference.md).

A role may use them only if it has the **Protocols** menu **and** gateway permission rows allowing the calls.
`SUPER_ADMIN` gets both from migrations (V4 and V5). For any other role a `SUPER_ADMIN` adds three rows on the
role's Permissions tab: `GET /admin/v1/me`, and `GET` and `POST
/v1/protocol/protocol-definitions/**` — see
[architecture-overview.md §9.9](architecture-overview.md#99-milestones-78--role-aware-console-and-protocol-management).

**What comes back** (checked live through the gateway; the UI decides by HTTP status first):

| Call | Success | Failure |
|---|---|---|
| list | `200`, a Spring `Page`: `content[]`, `totalElements`, `totalPages`, `number`, `size`, `first`, `last` | — |
| detail | `200`, `{ id, url, version, canonical, status, loadedAt, definition }` (`status` `ACTIVE` / `RETIRED`) | `404` unknown id |
| upload | `201`, the new definition (`ACTIVE`) | `400` the same `(url, version)` exists — message `Protocol definition already exists for url=…, version=…` (**400, not 409**); `400` blank body; `422` not FHIR JSON / failed protocol validation |
| retire | `200`, the definition now `RETIRED` | `409` already retired; `404` unknown id |

Errors from the protocol service look like `{ status, error, message, timestamp }`. Two other answers come from
the **gateway**, not the protocol service, and have a different body: **`403`** `{ error, message: "Access
denied: Insufficient permissions", status }` when the role has no matching row (and an **empty `403`** when the
caller's browser `Origin` is not in the gateway's `ALLOWED_ORIGINS` — refused by CORS before any permission check;
see [deployment-guide.md](deployment-guide.md#protocol-management-milestone-8)), and **`500`** with no
`message` (only `timestamp, path, status, error, requestId`) when the protocol service is **down** — the gateway
does not translate that to 502/503. A request with no token is also a gateway `500` ("Invalid Authorization
header"). So the UI treats any `5xx` or a network failure as "protocol service unavailable".

Retiring sets the status to `RETIRED` **and deletes the protocol's trigger-index entries**, so it stops matching
new events; existing enrollments are untouched. There is no un-retire in this release (open question Q6).

Who uploaded or retired what is **not recorded** in this release (open question Q1, §9.10).

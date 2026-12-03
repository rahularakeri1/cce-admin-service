# Flow Diagrams — Admin Service

The PRD (`CCE_Admin_Module_PRD.pdf`) references "flow diagram 2" (B-31) and "flow diagram 4" (B-43,
milestone B4) as if they exist in the team's design documentation. They weren't included in the PRD
pages themselves, so this document reconstructs them from the written requirements — treat these as
a first draft to check against that source, not a replacement for it (PRD §1 golden rule).

---

## Flow 1 — Authenticated request lifecycle

> `CurrentUserAuthenticationFilter` resolves the caller by the token's `sub` through `IdentityDirectory` (Keycloak Admin API, read on every request, no cache), refuses a disabled user, and takes the roles from the pocket `JWT_ROLES_CLAIM_PATH` names — only roles flagged `cce_console_role` count (Keycloak's own `default-roles-*` and roles made by hand are ignored). There is no local copy of the person: the id is the Keycloak id, the audit actor snapshot comes from this lookup, and the facility scope from the token's `facility_scope` claim. A person with no console role is still let through (`/me` answers with empty roles); every other endpoint needs `SUPER_ADMIN` (Milestone 7). A Keycloak failure answers `502 KEYCLOAK_SYNC_FAILED`. See [design-keycloak-users.md](design-keycloak-users.md).

See [architecture-overview.md §5](architecture-overview.md#5-request-lifecycle-authenticated-endpoints)
for the gateway → admin-service sequence diagram. Every flow below happens *after* that check passes.

---

## Flow 2 — User creation

> Keycloak only — create the account, set its attribute, assign the roles, send the invite; a half-created account is deleted on failure. No database transaction wraps the Keycloak calls (the only database write is the audit row). See [design-keycloak-users.md](design-keycloak-users.md).

`POST /admin/v1/users` (B-31, B-32). Everything that can be refused is refused **before Keycloak is touched**; then the account, its attribute and roles are created, undone if a step fails; the audit row and the invitation email come last.

```mermaid
flowchart TD
    A["POST /admin/v1/users"] --> B["validate body, lower-case email + username — 400 VALIDATION_ERROR"]
    B --> C{"unknown roleId?"}
    C -->|yes| D["400 VALIDATION_ERROR — Keycloak not touched"]
    C -->|no| F["create the Keycloak account"]
    F -->|Keycloak says it already has that username/email| G0["409 USERNAME_IN_USE / EMAIL_IN_USE<br/>(a definitive no: nothing created)"]
    F -->|fails| G["502 KEYCLOAK_SYNC_FAILED — no audit row<br/>(ambiguous/timeout failure here = accepted residual risk, see note)"]
    F -->|succeeds| H["set attribute facility_scope (only if given),<br/>then assign the roles"]
    H -->|fails| I["delete the account again (best effort),<br/>audit USER_PROVISIONING_FAILED in its OWN transaction,<br/>entity_id = Keycloak account id — 502 KEYCLOAK_SYNC_FAILED"]
    H -->|succeeds| J["audit USER_CREATED (entity_id = Keycloak id)"]
    J --> K["send combined VERIFY_EMAIL + UPDATE_PASSWORD<br/>action email (72h link)"]
    K -->|email send fails| L["201 Created, with warnings: invite email not sent — non-fatal<br/>audit row gets inviteEmailSent:false; attention = INVITE_EXPIRED"]
    K -->|succeeds| N["stamp attribute cce_invite_sent_at<br/>(a failure to stamp is only logged)"]
    N --> M["201 Created, attention = INVITE_PENDING"]
```

Validation and the role checks happen **before any Keycloak change**, so a client error never touches Keycloak. Duplicate username/email is decided by **Keycloak** itself. Past that point, two failure shapes:

- **The account-creation call fails** — a definitive rejection (bad input, Keycloak-side duplicate) leaves nothing behind. An **ambiguous** failure (a timeout — not a confirmed "no") may mean Keycloak created the account anyway; there is no audit row for it, but the account is simply visible in the Users list, where an admin can use or remove it. This is an accepted residual risk — see [architecture-overview.md §7](architecture-overview.md#7-consistency-model).
- **Setting the attribute or assigning the roles fails** — the account's creation is **confirmed**, so this is always traceable: the account is deleted again and a `USER_PROVISIONING_FAILED` row is written in its own, immediately-committed transaction (`entity_id` = the Keycloak account's id). If the delete fails too, the stray account is still there and that audit row is how it is found. A realm that never declared the `facility_scope` attribute (`scripts/setup-realm-attributes.py` not run) fails here whenever a facility scope was sent.

**Why the invitation email is the very last step:** sending it earlier would mean a late failure leaves a real, working "set your password" link pointing at an account that is then deleted. After the account, attribute and roles are all in place — and `USER_CREATED` is audited — nobody can receive a working link to an account that isn't fully usable.

---

## Flow 3 — Role assignment diff

`PUT /users/:id/roles` (B-35). The request carries the **full desired set**; this service computes the delta against the roles Keycloak holds for the person (only roles this console manages) rather than touching Keycloak role-by-role for the whole set. All changes are made in Keycloak, each paired with its reversal (`KeycloakChangeSet`); the audit row is written only after they succeed.

> No database rows and no database transaction except the audit row; the current roles are read from Keycloak.

```mermaid
flowchart TD
    A["PUT /users/:id/roles { roleIds: [...] }"] --> B["read the person from Keycloak (404 if none);<br/>system account? → 409 SYSTEM_USER_IMMUTABLE;<br/>unknown roleId → 400"]
    B --> C["current = Keycloak roles of the person that this console manages<br/>added = requested − current, removed = current − requested"]
    C --> D{"added or removed non-empty?"}
    D -->|no| E["200 — no Keycloak change, no audit row"]
    D -->|yes| F3{"removing SUPER_ADMIN from the<br/>last active holder? (asked of Keycloak)"}
    F3 -->|yes| F4["409 LAST_SUPER_ADMIN — nothing changed"]
    F3 -->|no| H["Keycloak: assign ONLY the added roles, then remove ONLY the removed roles"]
    H -->|a call fails| I["reverse the calls already applied (best effort) — 502 KEYCLOAK_SYNC_FAILED, no audit row"]
    H -->|succeeds| J["audit USER_ROLES_UPDATED — 200"]
    I -->|a reversal failed too| M["USER_SYNC_FAILED audit row, own transaction"]
```

Only the changed roles are touched in Keycloak — a person with 5 roles who gains a 6th causes one
Keycloak role-assignment call, not six. The same shape (apply changes, each with its reversal → audit
after success) is used by profile edits (profile + `facility_scope` attribute) and by deactivate/reactivate,
which additionally ends the person's Keycloak sessions. Password reset is a single call (the email), then the
`cce_reset_sent_at` stamp (only logged if it fails) and the audit row.

---

## Flow 4 — Permission replacement + role creation in Keycloak

> This service creates the role in Keycloak itself; it does not call gateway-service's sync. gateway-service re-reads `api_permissions` on its own timer (default 15 s, [gateway-service PR #1](https://github.com/rahularakeri1/gateway-service/pull/1)); an older build loads it only at startup, so it applies a changed rule after a restart. See [design-keycloak-users.md](design-keycloak-users.md).

`PUT /admin/v1/roles/:id/permissions` (B-42, B-43, milestone B4). The database write and the Keycloak step are **not** one atomic operation — the database change is durable even if the Keycloak step fails.

```mermaid
flowchart TD
    A["PUT /roles/:id/permissions { permissions: [...] }"] --> A2{"empty set while people still hold the role<br/>(asked of Keycloak)?"}
    A2 -->|yes| A3["409 ROLE_IN_USE — nothing changed"]
    A2 -->|no| B["replace api_permissions rows for this role<br/>+ audit ROLE_PERMISSIONS_UPDATED (one DB transaction)"]
    B -->|DB write fails| C["400/500 — Keycloak not touched, nothing changed"]
    B -->|commits| E["create (or update) the role in Keycloak, in the configured pocket<br/>(only this role; no other role is ever deleted)"]
    E -->|fails| F["502 KEYCLOAK_SYNC_FAILED<br/>DB change is KEPT — not rolled back"]
    E -->|succeeds| G["200 — permissions saved, syncStatus SYNCED"]
```

The database change surviving a Keycloak failure is deliberate (PRD §9 "Consistency" — "DB changes remain saved"): a role's **intended** permission set is still correct in the database even if Keycloak hasn't caught up. `cce-admin-ui` shows a distinct "sync failed, retry" state (F-05) and a manual **Re-sync** action (`POST /roles/:id/sync`, Flow 5) rather than silently discarding the edit.

Roles live in Keycloak since phase 6 ([architecture-overview.md §9.14](architecture-overview.md)), so a role is always there and "role not in Keycloak yet" no longer exists (`ROLE_NOT_SYNCED` is gone; a role deleted in Keycloak is simply unknown here). **Creating** a role is Keycloak first, then the audit row (the Keycloak role is removed again if the audit write fails); **deleting** one writes the audit row and removes its `api_permissions` rows, then deletes exactly that role from Keycloak **last**, in the same transaction — a Keycloak failure rolls all of it back (`502`) — and is refused (`ROLE_IN_USE`) while people hold it. The service account needs `manage-realm` (realm roles) or `manage-clients` (client roles).

---

## Flow 5 — Manual re-sync (scenario S6, retired in the e2e runner)

> Re-sync re-saves the role's definition in Keycloak (the role already lives there since phase 6); it no longer calls gateway-service, so the e2e runner's "gateway down" scenario S6 is retired. See [design-keycloak-users.md](design-keycloak-users.md).

```mermaid
sequenceDiagram
    participant Admin as Admin (cce-admin-ui)
    participant AS as cce-admin-service
    participant KC as Keycloak

    Admin->>AS: PUT /roles/:id/permissions
    AS->>AS: replace api_permissions rows (committed)
    AS--xKC: create role fails
    AS-->>Admin: 502 KEYCLOAK_SYNC_FAILED
    Note over Admin: UI shows "sync failed, retry" (F-05)<br/>Admin must NOT assign this role to a person yet
    Admin->>AS: POST /roles/:id/sync
    AS->>KC: create/update the role definition
    KC-->>AS: ok
    AS-->>Admin: 200
    Note over Admin: Role may now be assigned to people
```

---

## Flow 6 — Sidebar render (scenario S1)

```mermaid
sequenceDiagram
    participant User as Console user
    participant UI as cce-insights-ui / cce-admin-ui
    participant KC as Keycloak
    participant AS as cce-admin-service

    User->>UI: login (Keycloak PKCE)
    UI->>KC: authorization code + PKCE
    KC->>KC: caller's roles → composite menu roles menu-<key>
    KC-->>UI: access token (resource_access.<client>.roles = menu-…)
    UI->>UI: menu keys from the token, fixed label/icon/order list in code
    UI->>UI: render sidebar, a page without its key is not drawn and redirects
    Note over UI,AS: no call to the admin service for menus, renewed with the token (about 5 min, or on tab focus)
    AS->>KC: (admin console only) PUT /roles/:id/menus adds/removes the composite menu roles
```

The admin service is involved only when an admin changes what a role holds (Keycloak composite roles, paired with their
reversal); see [design-keycloak-menus.md](design-keycloak-menus.md).

---

## Flow 7 — Users list (a read)

`GET /admin/v1/users` (B-30). Every list is read from Keycloak on the spot: nothing is cached and no database table is read. The page, the filters and the sort are applied by this service, in memory, after Keycloak has returned the people.

```mermaid
sequenceDiagram
    participant UI as cce-admin-ui
    participant GW as gateway-service
    participant AS as cce-admin-service
    participant KC as Keycloak

    UI->>GW: GET /admin/v1/users?status&roleId&facilityScope&q&page&pageSize, Bearer JWT
    GW->>GW: JWT valid? does a row of the caller's role allow GET /admin/v1/** ?
    Note over UI,GW: deployed. The local dev server sends the call straight to the service (:8085), skipping the gateway.
    GW->>AS: forward, Bearer kept
    AS->>AS: re-validate the JWT (signature, issuer, expiry)
    AS->>KC: read the caller: user, enabled?, roles
    Note over AS: not enabled, or no such user: 403. Not SUPER_ADMIN: 403.
    AS->>KC: list roles, keep those flagged cce_console_role
    loop each console role (N)
        AS->>KC: members of the role (up to 1000)
    end
    AS->>KC: search users, up to 1000
    AS->>AS: filter (status, facility scope, role, text), sort newest first, take the page
    AS-->>UI: 200 { data: users, pagination }
```

Keycloak is asked for at most 1000 users and 1000 members per role in one call; a larger realm would show only the first 1000.

---

## Flow 8 — Roles list (a read)

`GET /admin/v1/roles`. The same entry and identity check as Flow 7, then one Keycloak call. No database is read: a role's permission rows (`api_permissions`) are fetched only by `GET /roles/:id/permissions`.

```mermaid
sequenceDiagram
    participant UI as cce-admin-ui
    participant GW as gateway-service
    participant AS as cce-admin-service
    participant KC as Keycloak

    UI->>GW: GET /admin/v1/roles, Bearer JWT
    GW->>AS: forward, after the same token and api_permissions check as Flow 7
    AS->>KC: read the caller (the identity check of Flow 7)
    AS->>KC: list roles
    AS->>AS: keep roles flagged cce_console_role, sort by name
    AS-->>UI: 200 { data: roles }
```

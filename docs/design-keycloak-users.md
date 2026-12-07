# Design — Keycloak is the source of truth for people

**Status: built.** People, their enabled flag, their role assignments and a few admin-only attributes live only in
Keycloak. This service keeps no copy. Covered by the service's integration tests (with an in-memory Keycloak fake)
and the end-to-end runner ([e2e-report.md](e2e-report.md)). One item is open: a realm seed for the attributes and
mapper (section 7).

## Contents

- [1. Why](#1-why)
- [2. The design](#2-the-design)
- [3. Behaviour](#3-behaviour)
- [4. Field mapping (`users` → Keycloak)](#4-field-mapping-users--keycloak)
- [5. "Needs attention"](#5-needs-attention)
- [6. Realm setup (per environment)](#6-realm-setup-per-environment)
- [7. Delivery](#7-delivery)
- [8. Moving an existing database](#8-moving-an-existing-database)
- [9. Deviation from the PRD (`CCE_Admin_Module_PRD.pdf`)](#9-deviation-from-the-prd-cce_admin_module_prdpdf)
- [10. Keycloak rights the service account needs](#10-keycloak-rights-the-service-account-needs)

## 1. Why

Keeping people in both this service's database and Keycloak caused real problems:

- People created directly in Keycloak (all UAT users) were invisible to the console.
- Role *definitions* could reach Keycloak only through gateway-service's `POST /api/permissions/sync-to-keycloak`,
  which is switched off in UAT/production, creates only **realm** roles (the deployed gateway reads **client**
  roles), deletes every realm role without a permission row, and reloads only one gateway replica.
- Matching a person by **email** broke when the email changed.

The admin module serves tens of users. One source of truth for people beats a second copy.

## 2. The design

| Concern | Owner (source of truth) |
|---|---|
| Who a person is: account, password, login, email verification, enabled | **Keycloak** |
| Which roles a person holds | **Keycloak** (role mappings, in the pocket named by `JWT_ROLES_CLAIM_PATH`) |
| Extra facts about a person: facility scope, system user, invite/reset dates | **Keycloak user attributes** (admin-only, declared in the realm's User profile) |
| Role definitions (the role exists) | **Keycloak**, written by this service |
| Role details: display name, description, system flag | **Keycloak** role attributes (`cce_*`), see [design-keycloak-menus.md](design-keycloak-menus.md) |
| Role → menus | **Keycloak** composite roles, see [design-keycloak-menus.md](design-keycloak-menus.md) |
| Role → API rules | `api_permissions` (owned by gateway-service, written by this service) |
| What happened | `admin_audit_log` (this service), actor stored as a snapshot |

The two tables are described in [data-dictionary.md](data-dictionary.md).

**This service is the only writer** to Keycloak's people, roles and attributes, and to its own tables.

**gateway-service is not changed.** Its sync endpoint stays in place, but this service never calls it — otherwise
the sync would delete, on the next permission save, any realm role this service created that has no permission
rows yet. The gateway reloads `api_permissions` on a timer on every replica (default 15 s), so a saved change
reaches every replica within that interval. No gateway restart is needed.

**Role pocket.** `JWT_ROLES_CLAIM_PATH` is set to the same value on gateway-service and this service in every environment:
`realm_access.roles` (default, local) → realm roles; `resource_access.<client>.roles` (UAT/production: `gateway-service`) → client roles on that
client. Any other shape refuses to start.

**Not kept by this service:** a users or user-roles table, a "last login" time, and any email-based user lookup.
`JWT_AUDIENCE` is still declared in `application.yml` but nothing reads it
([architecture-overview.md §5](architecture-overview.md#5-request-lifecycle-authenticated-endpoints)).

## 3. Behaviour

Every check reads Keycloak **directly on each request** (no cache), so changes apply on the next click.

| Behaviour | How it works |
|---|---|
| Sign-in check | user found by the token's Keycloak id (`sub`); `enabled` and roles read from Keycloak. No such user or disabled → `403` |
| Deactivate / role change | applies to this service on the next call. Deactivating also ends the person's Keycloak sessions, so refresh tokens stop working; an access token already issued stays valid at the gateway until it expires |
| `/me` | roles read from Keycloak for this request. Menus are not served here: they are in the login token ([design-keycloak-menus.md](design-keycloak-menus.md)) |
| SUPER_ADMIN check, last-SUPER_ADMIN guard, role-in-use checks | Keycloak ("users in role", enabled) |
| Users list: text / status / facility / role filters, paging | up to 1000 users read from Keycloak in one call, and up to 1000 members per console role in one call per role; filtered, sorted (newest first) and paged in this service. Fine for the tens of users the console serves; beyond 1000 users or members the list would be incomplete |
| Create user | Keycloak only; only username and email are required (first and last name are optional, `null` when unset). A half-created Keycloak user is deleted on failure (and `USER_PROVISIONING_FAILED` audited) |
| Edit, deactivate/reactivate, change roles, reset password | Keycloak only. Editing sends `""` for an empty name, because Keycloak keeps a name that is left out |
| System user (`cce_system=true`) | read-only in the console (`409 SYSTEM_USER_IMMUTABLE`); reset password is still allowed. A console rule, not a Keycloak lock |
| Audit "who" | snapshot: actor Keycloak id + username |
| Users created directly in Keycloak | visible immediately; with no console role they get `/me` `200` with no roles, and no menus in their token |

Cost: one Keycloak lookup per request (about +5 ms measured locally); the console depends on Keycloak for reads,
as sign-in already does.

## 4. Field mapping (`users` → Keycloak)

Where each field of a person lives:

| Field | In Keycloak |
|---|---|
| `id` | Keycloak user id (UUID) — the `id` in every API response and URL |
| `username`, `email` | built-in user fields (required; stored lower-case) |
| `firstName`, `lastName` | built-in user fields (optional) |
| `status` | built-in `enabled` (`ACTIVE` / `INACTIVE`) |
| `facilityScope` | attribute `facility_scope` (admin-only), added to the **access token** by a User Attribute mapper |
| `isSystem` | attribute `cce_system` = `"true"` (admin-only; allowed values `true` / `false`) — set by `scripts/bootstrap-admin.sh` |
| `createdAt` | `createdTimestamp` |
| `attention` | worked out from Keycloak (section 5) |

There is no "updated at" or "last login" field: the audit log has the history.

## 5. "Needs attention"

Keycloak records nothing on the user when it sends an invite or reset email (no pending actions, no date), and
the user list's `disableableCredentialTypes` does not list passwords. So this service stamps the send time in the
attributes `cce_invite_sent_at` / `cce_reset_sent_at`, and reads "has a password / when it was set" from the
credentials endpoint — only for users who could need attention (unverified email, or an invite/reset still inside
its window), so a page of users doesn't cost a call per row.

| Status | Source (a disabled person is never flagged) |
|---|---|
| `INVITE_PENDING` | no password yet, and the last invite/reset email (`cce_invite_sent_at`, else the creation time) is within the invite lifespan |
| `INVITE_EXPIRED` | no password yet, and that email is older than the invite lifespan (`KEYCLOAK_INVITE_LIFESPAN_SECONDS`, 72 h) — also the answer to a create whose invitation email could not be sent |
| `RESET_PENDING` | `cce_reset_sent_at` is within the lifespan and the password is older than it (they have not chosen a new one yet) |
| `EMAIL_UNVERIFIED` | `emailVerified = false` and none of the above |
| none | none of the above |

Each status has a matching action in the console (resend invite / reset / verification), all using Keycloak's
execute-actions email.

## 6. Realm setup (per environment)

1. **User profile** (Realm settings → User profile): declare `facility_scope`, `cce_system` (allowed values `true`, `false`), `cce_invite_sent_at`, `cce_reset_sent_at`;
   view/edit **admin only**. `scripts/setup-realm-attributes.py` does 1 and 2 (idempotent). **Required.**
2. **Client scope `cce-profile`** with a **User Attribute** mapper: attribute `facility_scope` → claim `facility_scope`, access token on,
   multivalued on. Added as a **default** scope to `cce-insights-ui` and `cce-admin-ui`.
3. **Service-account client `cce-admin-service`** (confidential, service accounts on) with the `realm-management`
   roles in section 10. Its id and secret go to `KEYCLOAK_ADMIN_CLIENT_ID` / `KEYCLOAK_ADMIN_CLIENT_SECRET`.
4. `JWT_ROLES_CLAIM_PATH` set identically on gateway-service and this service.

## 7. Delivery

Built in stacked phases on branches `improve/keycloak-users-0N-*` and merged. One phase is still open: an
optional realm seed in `deploy-scripts` so new environments get the section 6 attributes and mapper without
running the script.

## 8. Moving an existing database

An earlier release **dropped the old `users` / `user_roles` tables at startup** (old migration V8; the current
migrations never create them). Copy first, drop after: anything only those tables knew (`facility_scope`, the system
flag, role mappings) had to be in Keycloak before that release ran. The local demo database was the only one with
such rows and has been copied; no other environment ran an older version, so no copy script is kept (it remains in
git history).

Old audit rows keep their old `actor_id` (an id from the dropped `users` table) and their `actor_username` snapshot.

## 9. Deviation from the PRD (`CCE_Admin_Module_PRD.pdf`)

The PRD keeps local `users`/`user_roles` tables, models every role as a **realm** role, and makes gateway-service's
sync the owner of role definitions. This design deliberately differs: Keycloak holds people and their role
assignments; role definitions are written by this service in the pocket `JWT_ROLES_CLAIM_PATH` names; the gateway
sync is not called (gateway-service itself is unchanged). Reason: the real UAT/production deployment (CCE Rwanda
handover, `deploy-scripts/k8s/base/services/gateway-service.yaml`) uses client roles on `gateway-service` with the
sync switched off, and a second copy of people causes drift. The PRD's intent — one identifier across systems, the
console manages access, config parity, least-privilege service account, everything audited — is kept. Needs the
PRD owner's sign-off.

## 10. Keycloak rights the service account needs

Creating a role is a realm-level or client-level right depending on the pocket. The menu roles are client roles
on `cce-insights-ui` and `cce-admin-ui`, so `manage-clients` is needed in both modes:

| `JWT_ROLES_CLAIM_PATH` | Roles are | The `cce-admin-service` client needs (in `realm-management`) |
|---|---|---|
| `realm_access.roles` (local default) | realm roles | `manage-users`, `view-users`, `view-realm`, `manage-clients`, **`manage-realm`** |
| `resource_access.gateway-service.roles` (UAT / production) | client roles on `gateway-service` | `manage-users`, `view-users`, `view-realm`, **`manage-clients`** |

Restart the service after changing the client's roles: it caches its access token.

# Design change — Keycloak is the source of truth for people (improve/keycloak-users)

**Status: phases 3, 4, 5 and 6 done (identity and roles read from Keycloak; role definitions written by this service; gateway sync no longer called; attributes, needs-attention and audit snapshot; local `users` / `user_roles` retired); phase 7 (optional realm seed) open.** Agreed 2026-12-01; built phase by phase on branch `improve/keycloak-users` (created from `demo-client`).
Nothing here is in `demo-client` or `main` until it is fixed and tested end to end and explicitly brought in.
Each phase updates this page from "planned" to "done". Phase 6 is built on branch `improve/keycloak-users-06-keycloak-only` and was tested with 193 service tests and the end-to-end runner (68/68, [e2e-report.md](e2e-report.md)); the old tables are dropped only by a separate, deliberate script (section 8).

## 1. Why

Today the admin service keeps its own copy of people (`users`) and of who holds which role (`user_roles`), and
Keycloak keeps a second copy. Keeping both in step causes real problems:

- People created directly in Keycloak (all UAT users today) are invisible to the console and get `403` from `/me` — open question **Q4**.
- Role *definitions* reach Keycloak only through gateway-service's `POST /api/permissions/sync-to-keycloak`, which is switched off in
  UAT/production, creates only **realm** roles (the deployed gateway reads **client** roles — **Q3**), deletes every realm role without a
  permission row, and reloads only one gateway replica.
- The user is matched by **email**, so an email change breaks the link until the next sign-in.

The admin module serves tens of users. One source of truth for people beats a second copy.

## 2. The design

| Concern | Owner (source of truth) |
|---|---|
| Who a person is: account, password, login, email verification, enabled | **Keycloak** |
| Which roles a person holds | **Keycloak** (role mappings, in the pocket named by `JWT_ROLES_CLAIM_PATH`) |
| Extra facts about a person: facility scope, system user, invite/reset dates | **Keycloak user attributes** (admin-only, declared in the realm's User profile) |
| Role definitions (the role exists) | **Keycloak**, written by this service — no gateway sync |
| Role details: display name, description, system flag | `roles` table (this service) |
| Role → menus | `menus`, `role_menus` (this service) |
| Role → API rules | `api_permissions` (owned by gateway-service, written by this service) |
| What happened | `admin_audit_log` (this service), actor stored as a snapshot |

**This service is the only writer** to both Keycloak (people, roles, attributes) and its own tables.

**gateway-service is not changed** (decided 2026-12-01). Its sync endpoint stays in place but this service **stops calling it** — otherwise the
sync would delete, on the next permission save, any realm role this service created that has no permission rows yet. gateway-service still
loads `api_permissions` only at startup, so **after saving permissions the gateway must be restarted** to apply them (UAT already does this);
the Permissions tab says so. A timed reload in gateway-service remains a possible later improvement.

**Role pocket.** `JWT_ROLES_CLAIM_PATH` is set to the same value on gateway-service and this service in every environment:
`realm_access.roles` (default, local) → realm roles; `resource_access.<client>.roles` (UAT/production: `gateway-service`) → client roles on that
client. Any other shape refuses to start.

**Removed (in this service only; done in phase 6):** tables `users`, `user_roles` (unused by the code; dropped by `scripts/sql/drop-users-tables.sql`); column `last_login_at` (and the "last login" display); the calls to the
gateway sync (the gateway-sync client); `JWT_AUDIENCE` (unused); email-based user lookup. Nothing is removed from gateway-service.

## 3. Behaviour stays the same as `demo-client`

Every check reads Keycloak **directly on each request** (no cache), so changes still apply on the next click.

| Behaviour | demo-client | After |
|---|---|---|
| Sign-in check | user by email in `users`, status + roles from DB | user by the token's Keycloak id (`sub`), `enabled` + roles from Keycloak |
| Deactivate / role change | next click | next click |
| `/me`, `/me/menus` (admin + Insights sidebars) | DB roles → menus | Keycloak roles → menus |
| SUPER_ADMIN check, last-SUPER_ADMIN guard, role-in-use checks | DB | Keycloak ("users in role", enabled) |
| Users list: text / status / facility / role filters, paging | one DB query | users loaded from Keycloak and filtered in this service (fine for a few hundred users) |
| Create user | DB transaction + Keycloak, rolled back on failure | Keycloak only; a half-created Keycloak user is deleted on failure (and `USER_PROVISIONING_FAILED` audited) |
| Edit, deactivate/reactivate, change roles, reset password | DB + Keycloak | Keycloak only |
| Audit "who" | link to `users` | snapshot: actor Keycloak id + username |
| Users created directly in Keycloak | invisible until imported | visible immediately; with no console role they get `/me` `200` with no roles and no menus |

Cost: one Keycloak call per request (about +5 ms measured locally); the console depends on Keycloak for reads (sign-in already does).

## 4. Field mapping (`users` → Keycloak)

| `users` column | After |
|---|---|
| `id` | Keycloak user id (UUID) — the `id` in every API response and URL |
| `username`, `email`, `first_name`, `last_name` | built-in user fields |
| `status` | built-in `enabled` |
| `facility_scope` | attribute `facility_scope` (admin-only), added to the **access token** by a User Attribute mapper (copied from the old table by `scripts/migrate-users-to-keycloak.py`) |
| `is_system` | attribute `cce_system` = `"true"` (admin-only; allowed values `true` / `false`) — set by `scripts/bootstrap-admin.sh`, copied from the old table by the migration script |
| `last_login_at` | removed — replaced by "needs attention" (section 5) |
| `created_at` | `createdTimestamp` |
| `updated_at` | dropped (the audit log has the history) |

## 5. "Needs attention" (replaces `last_login_at`)

> **Done in phase 5, with one correction found by testing:** Keycloak records nothing on the user when it sends an invite or reset email (no pending
> actions, no date), and the user list's `disableableCredentialTypes` does not list passwords. So this service stamps the send time in the attributes
> `cce_invite_sent_at` / `cce_reset_sent_at`, and reads "has a password / when it was set" from the credentials endpoint — only for users who could
> need attention (unverified email, or an invite/reset still inside its window), so a page of users doesn't cost a call per row.

| Status | Source (as built; a disabled person is never flagged) |
|---|---|
| `INVITE_PENDING` | no password yet, and the last invite/reset email (`cce_invite_sent_at`, else the creation time) is within the invite lifespan |
| `INVITE_EXPIRED` | no password yet, and that email is older than the invite lifespan (`KEYCLOAK_INVITE_LIFESPAN_SECONDS`, 72 h) — also the answer to a create whose invitation email could not be sent |
| `RESET_PENDING` | `cce_reset_sent_at` is within the lifespan and the password is older than it (they have not chosen a new one yet) |
| `EMAIL_UNVERIFIED` | `emailVerified = false` and none of the above |
| none | none of the above |

Each status has a matching action in the console (resend invite / reset / verification), all using Keycloak's execute-actions email.

## 6. Realm setup (per environment, also in the realm seed)

1. **User profile** (Realm settings → User profile): declare `facility_scope`, `cce_system` (allowed values `true`, `false`), `cce_invite_sent_at`, `cce_reset_sent_at`;
   view/edit **admin only**. `scripts/setup-realm-attributes.py` does 1 and 2 (idempotent); **required** since phase 6.
2. **Client scope `cce-profile`** with a **User Attribute** mapper: attribute `facility_scope` → claim `facility_scope`, access token on,
   multivalued on. Added as a **default** scope to `cce-insights-ui` and `cce-admin-ui`.
3. **Service-account client `cce-admin-service`** (confidential, service accounts on) with `realm-management` roles `manage-users`,
   `view-users`, `view-realm`, `manage-clients` — plus `manage-realm` when roles are realm roles (section 10). Its id and secret go to `KEYCLOAK_ADMIN_CLIENT_ID` / `KEYCLOAK_ADMIN_CLIENT_SECRET`.
   (Created and tested locally on 2026-12-01.)
4. `JWT_ROLES_CLAIM_PATH` set identically on gateway-service and this service.

## 7. Phases (each a branch stacked on the previous one; the whole system works end to end after every phase)

| # | Branch | What | How to test it |
|---|---|---|---|
| 1 | `improve/keycloak-users-01-docs` | this page + doc updates + PRD deviation | review |
| 3 ✅ done | `…-03-keycloak-reads` | Keycloak access layer; sign-in check, `/me`, `/me/menus`, SUPER_ADMIN check, Users list **read** from Keycloak; writes still go to both | whole console + Insights as before |
| 4 ✅ done | `…-04-keycloak-roles` | user/role operations Keycloak only; role definitions created by this service in the configured pocket; calls to the gateway sync removed (gateway untouched) | create/edit/deactivate users and roles as before; permission saves apply after a gateway restart |
| 5 ✅ done | `…-05-attributes-attention-audit` | `facility_scope` attribute + JWT claim, needs-attention statuses, audit actor snapshot | badges; `facility_scope` on the pass |
| 6 ✅ done | `…-06-keycloak-only` | the service uses Keycloak only (creation, edits, status, roles, list, sign-in, lockout guard, audit snapshot); `bootstrap-admin.sh` Keycloak-only and pocket-aware; `scripts/migrate-users-to-keycloak.py` copies `facility_scope` / `is_system` into attributes and reports unmatched users and role differences; `scripts/sql/drop-users-tables.sql` drops the tables; Flyway V7 drops the audit actor foreign key; e2e runner updated (`ADMIN`, `DB_NAME`; S6 retired, F1 changed) | 193 tests (in-memory Keycloak fake) and the e2e runner on a copy database: 68 passed, 0 failed |
| 7 | deploy-scripts `…-07-realm-seed` (optional, later) | realm seed (section 6) so new environments get the attributes and mapper | — |

## 8. Moving an existing database (phase 6)

Three deliberate steps, in this order (full runbook: [deployment-guide.md](deployment-guide.md#moving-an-existing-environment-to-the-keycloak-only-version-phase-6)):

1. **Start this version once** (Flyway `V6` adds the audit actor snapshot columns, `V7` drops the foreign key `admin_audit_log_actor_id_fkey`, so `actor_id` now holds a Keycloak user id). `V7` does **not** drop `users` / `user_roles`; the previous version can still run on the database until step 3. Flyway runs at startup, so never point this version (or its tests) at a database you do not want migrated.
2. **`scripts/migrate-users-to-keycloak.py [--dry-run]`** — matches each row of the old `users` table to the Keycloak user with the same **username**, sets `facility_scope` and `cce_system` attributes where they differ, and **reports** old users that have no Keycloak account and people whose old `user_roles` differ from their Keycloak roles (it never changes roles). Exit `0` only when nobody is unmatched and no role differs. It is idempotent.
3. **`scripts/sql/drop-users-tables.sql`** — drops `user_roles` and `users` in one transaction; refuses to run unless `V7` is applied. One-way: take a backup first.

Old audit rows keep their old `actor_id` (a former local id) and their `actor_username` snapshot. A **new** database still gets empty `users` / `user_roles` tables from `V1`; the drop script removes them too.

## 9. Deviation from the PRD (`CCE_Admin_Module_PRD.pdf`)

The PRD keeps local `users`/`user_roles` tables, models every role as a **realm** role, and makes gateway-service's sync the owner of role
definitions. This design deliberately differs: Keycloak holds people and their role assignments; role definitions are written by this service in
the pocket `JWT_ROLES_CLAIM_PATH` names; the gateway sync is no longer called (gateway-service itself is unchanged). Reason: the real UAT/production deployment (CCE Rwanda handover,
`deploy-scripts/k8s/base/services/gateway-service.yaml`) uses client roles on `gateway-service` with the sync switched off, and a second copy of
people causes drift. The PRD's intent — one identifier across systems, the console manages access, config parity, least-privilege service
account, everything audited — is kept. Needs the PRD owner's sign-off.

## 10. Keycloak rights the service account needs (found in phase 4 testing)

Creating a role is a realm-level or client-level right depending on the pocket:

| `JWT_ROLES_CLAIM_PATH` | Roles are | The `cce-admin-service` client needs (in `realm-management`) |
|---|---|---|
| `realm_access.roles` (local default) | realm roles | `manage-users`, `view-users`, `view-realm`, **`manage-realm`** |
| `resource_access.gateway-service.roles` (UAT / production) | client roles on `gateway-service` | `manage-users`, `view-users`, `view-realm`, **`manage-clients`** |

Local testing used the Keycloak admin login in realm mode (it can do everything) and the least-privilege client in client mode. The phase 6 end-to-end run used the `cce-admin-service` client in realm mode after granting it `manage-realm`; a service restart is needed after changing its roles (the access token is cached).

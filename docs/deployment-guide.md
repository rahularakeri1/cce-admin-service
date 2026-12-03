# Deployment Guide — Admin Service

Design-stage. Both `cce-admin-service` and `cce-admin-ui` are new deployables; nothing below has been
run in a real environment yet.

## Images

| Component | Build | Runtime | Port |
|---|---|---|---|
| `cce-admin-service` | Multi-stage Maven build | JRE image | `8085` |
| `cce-admin-ui` | `node:20-alpine` build → static assets | `caddy:2-alpine` | `3002` |

`cce-admin-ui`'s `VITE_*` values are baked in at build time (developer-setup.md §3), so — like
`cce-insights-ui` — **each environment needs its own image build**, not a shared image with
runtime-injected config.

## Network

In every non-local environment, both apps reach `cce-admin-service` only through `gateway-service`;
the service itself is not internet-facing (PRD §9 Non-functional — Network). Do not expose port
`8085` directly outside the cluster/VM network `gateway-service` also sits on.

## Protocol management (Milestone 8)

The Protocols page calls `cce-protocol-service` through the gateway, so a deployment needs: (1) a gateway route
for `/v1/protocol/**` to the protocol service with the JWT filter (the local script adds it; check the real
environment has it); (2) the gateway loading `SUPER_ADMIN`'s protocol rows after V5 (a gateway with the refresh timer, [gateway-service PR #1](https://github.com/rahularakeri1/gateway-service/pull/1), picks them up within 15 s; an older build reads `api_permissions` only at startup and needs a restart); (3) the
admin UI's origin in the gateway's `ALLOWED_ORIGINS` (CORS). This is **required, not optional**, and it also applies
behind a same-origin proxy such as the Vite dev server: a browser sends an `Origin` header on every `POST`, and
the gateway refuses an origin that isn't listed with an **empty `403` before any permission check**. The trap is that
`GET`s keep working (browsers omit `Origin` on same-origin `GET`s), so the Protocols list and detail open fine while
upload and retire fail — and a `curl` without `Origin` works too. Check with
`curl -i -X POST -H "Origin: <the UI's origin>" -H "Authorization: Bearer <token>" <gateway>/v1/protocol/protocol-definitions`:
an empty `403` means the origin is missing.
`cce-protocol-service` itself is unchanged and, like every service behind the gateway, does not check tokens —
keep it unreachable except through the gateway (open question Q2).

## Config parity with gateway-service

> `JWT_ROLES_CLAIM_PATH` must be set to the same value here and on gateway-service — it decides where this service reads and writes roles (`realm_access.roles` → realm roles; `resource_access.<client>.roles` → client roles on that client; any other shape refuses to start). See [design-keycloak-users.md](design-keycloak-users.md).

`JWT_ISSUER`, `JWT_AUDIENCE`, `JWT_ROLES_CLAIM_PATH` must match `gateway-service`'s configuration for
the same realm (PRD §9). A mismatch here means this service and the gateway disagree about who a
caller is even though both validated the same token successfully — confirm these three values first
whenever standing up a new environment, and see
[architecture-overview.md §9.2](architecture-overview.md#92-role-claim-path--confirm-before-keycloak-provisioning)
for why `JWT_ROLES_CLAIM_PATH` specifically needs a live check, not just copying the default.

## Keycloak Admin API and invitation email

> Run `python3 -I scripts/setup-realm-attributes.py` once per environment, **before** starting the service (needs a Keycloak admin login; idempotent) — it declares the admin-only user attributes `facility_scope`, `cce_system` (values `true`/`false` only), `cce_invite_sent_at`, `cce_reset_sent_at`, creates the client scope `cce-profile` with the `facility_scope` mapper and adds it as a default scope of `cce-insights-ui` and `cce-admin-ui`. Keycloak is the only place people live, so the attributes are **required**: Keycloak refuses undeclared attributes, and creating a person with a facility scope fails (`502`, the half-created account is removed) without them. The service-account client `cce-admin-service` needs these `realm-management` roles: `view-users`, `manage-users`, `view-realm`, `manage-clients`, plus **`manage-realm`** when roles are realm roles (`JWT_ROLES_CLAIM_PATH=realm_access.roles`); with client roles on `gateway-service` `manage-clients` is the one for creating roles. After changing the service account's roles, **restart the service** — it keeps its access token until it expires. See [design-keycloak-users.md](design-keycloak-users.md).

| Variable | Default | Notes |
|---|---|---|
| `KEYCLOAK_SERVER_URL` | `http://localhost:8081` | |
| `KEYCLOAK_TARGET_REALM` | `cce` | Realm users and roles are managed in |
| `KEYCLOAK_ADMIN_CLIENT_ID` / `KEYCLOAK_ADMIN_CLIENT_SECRET` | `admin-cli` / *(empty)* | **Set the secret in real environments**: then a service-account client (roles above) is used via `client_credentials` |
| `KEYCLOAK_ADMIN_REALM` / `KEYCLOAK_ADMIN_USERNAME` / `KEYCLOAK_ADMIN_PASSWORD` | `master` / `admin` / `admin` | Password-grant fallback when no secret is set — local only, never a shared environment (B-13) |
| `KEYCLOAK_INVITE_LIFESPAN_SECONDS` | `259200` (72 h) | Validity of the invitation link |
| `KEYCLOAK_INVITE_CLIENT_ID` / `KEYCLOAK_INVITE_REDIRECT_URI` | `cce-admin-ui` / `http://localhost:3002/` | Where the user lands after finishing the link; the redirect must be a valid redirect URI of that client |

> **Milestone 7:** in the `prod` Spring profile (`SPRING_PROFILES_ACTIVE=prod`) the service refuses to
> start unless `KEYCLOAK_ADMIN_CLIENT_SECRET` is set, so it can never silently run on the `admin`/`admin` fallback.
> Prerequisite for a Keycloak admin: a service-account client in the production `cce` realm with the user and role
> management rights it needs.

The realm itself must have **SMTP configured** (Realm settings → Email) or every invitation fails with a
warning; this service cannot do that for you. *(Production already has it: the handover documents SMTP on the `cce`
realm in production and UAT.)*

## Gateway reload

This service does not call gateway-service (its old `GATEWAY_URL` / `GATEWAY_SYNC_TIMEOUT_SECONDS` settings are gone): it creates
roles in Keycloak itself. gateway-service re-reads `api_permissions` on a timer (default 15 s, `PERMISSIONS_REFRESH_INTERVAL_MS`, from [gateway-service PR #1](https://github.com/rahularakeri1/gateway-service/pull/1)), so a saved
role's permissions reach **every replica within that interval, with no restart**. A gateway build without the timer loads them only at startup
and must be restarted (every pod) after saving permissions.

## CI

Jenkins CI (per PRD §6). Definition of done per PRD §11 — required before merge, not just before
deploy:
- `npm run build` / `npm run lint` / `mvn verify` pass.
- No secrets, `.env` files, or local Keycloak exports committed.
- Tests cover the happy path and at least one error code per endpoint/screen touched that PR.

## Database

`ccedb`, `public` schema — the same shared database/schema every other CCE service already deploys
into, confirmed against the real dev instance (not the separate `admin_service` database the PRD's
diagram shows — see
[architecture-overview.md §9.1](../docs/architecture-overview.md#91-schema-target-and-api_permissionsid-type--resolved)).
This service's own `flyway_schema_history_admin` ledger tracks only the table it owns (`admin_audit_log`); it does
not migrate `api_permissions`, which `gateway-service` already owns in the same schema. Deploying this
service therefore needs the **same** `POSTGRES_HOST`/`POSTGRES_PORT`/`POSTGRES_DB` (`ccedb`) config
every other service already gets from the shared `cce-config` ConfigMap — no new database
provisioning step.

## First deploy to a new environment

Order matters because of the bootstrap gap noted in
[architecture-overview.md §9.4](architecture-overview.md#94-bootstrap-sequencing--no-concrete-owner-yet) —
there is no UI path to create the first admin:

1. Prepare the realm: `python3 -I scripts/setup-realm-attributes.py` (attributes, `cce-profile` scope) and the service-account client `cce-admin-service` with the roles above; `JWT_ROLES_CLAIM_PATH` set identically here and on gateway-service.
2. Start the service; Flyway runs `V1`–`V9` (schema, seed — menus, `SUPER_ADMIN` role, bootstrap `api_permissions`
   rows for `/admin/v1/**` and `/admin/v1/me` — and the audit changes; V8 removes the PRD's `users` / `user_roles` tables that V1 creates, V9 removes `menus` / `role_menus`).
   On startup the service also creates the menu roles `menu-<key>` in Keycloak and gives `SUPER_ADMIN` every page. (The console's Menus tab was
   removed, so `menu-admin-menus` is no longer created; if an earlier release made it, it is harmless and can be deleted by hand: client
   `cce-admin-ui` → Roles → `menu-admin-menus`.)
3. Provision the first `SUPER_ADMIN` user — create the user in Keycloak, then run
   `scripts/bootstrap-admin.sh <email>` (set `KC_URL`, `KC_ADMIN_PASSWORD` and `JWT_ROLES_CLAIM_PATH` for the target
   environment). It creates the `SUPER_ADMIN` role in the right pocket, assigns it, enables the account and sets the Keycloak attribute `cce_system=true`
   (a read-only **system account**); it only talks to Keycloak (no database step) and is idempotent, so it doubles as the recovery
   tool for a disabled bootstrap admin. There is no self-service path.
4. Confirm `GET /health` is reachable and unauthenticated (B-05) before wiring up monitoring that
   depends on it.
5. Log in to `cce-admin-ui` as the bootstrap `SUPER_ADMIN` and run scenario S1 (sidebar loads) as the
   smoke test for the whole chain: Keycloak → gateway → admin-service → DB.

## An environment that ran an older version

Only a database that ran a version before the Keycloak-users change has rows in `users` / `user_roles`. **V8 drops them at startup**, so
before deploying, make sure everything only those tables knew is in Keycloak: each person's `facility_scope` and system flag as the
attributes `facility_scope` / `cce_system`, and the same role mappings. The local demo database was moved this way (2026-12-02); no other
environment ran the admin service, so the one-time copy script was removed afterwards (still in git history:
`git log --all -- scripts/migrate-users-to-keycloak.py`).

## Moving the menus into Keycloak (improve/keycloak-menus)

Which pages a role sees is kept in Keycloak (composite roles) and the page list is fixed in the consoles; Flyway **V9 drops
`menus` and `role_menus`**. Do it in this order, once per environment — V9 cannot be undone and the new version does not copy
the old settings itself:

1. **Realm.** Set the access token lifespan to 5 minutes (Realm settings → Tokens, or `PUT /admin/realms/cce` with
   `"accessTokenLifespan": 300`; new realms get it from `k8s/seeds/cce-realm.json`). Check the consoles' Keycloak clients keep
   *Full scope allowed*, so the token carries the menu roles (the default).
2. **Run the version with the startup copy once** (improve/keycloak-menus phase 3, still has the tables). It creates the 11 menu
   roles (client roles `menu-<key>` on `cce-insights-ui` and `cce-admin-ui`; the client names are
   `KEYCLOAK_INSIGHTS_MENU_CLIENT_ID` / `KEYCLOAK_ADMIN_MENU_CLIENT_ID`, and must equal each console's `VITE_MENU_ROLES_CLIENT`)
   and copies each role's menus from `role_menus` into Keycloak. Check the log lines `Copied menus of role …`, or a role's
   *Associated roles* tab in Keycloak.
3. **Then deploy this version** (V9), together with the consoles that read the menus from the token. With a pocket on the
   `gateway-service` client (`JWT_ROLES_CLAIM_PATH=resource_access.gateway-service.roles`), the console roles are client roles
   there; they can contain roles of other clients, so the same composites work.

The deployment needs the admin service's Keycloak service account to be allowed to create client roles and edit composites on the
two console clients (`manage-clients`, as it already needs for client-role pockets).

## Moving the roles into Keycloak (improve/keycloak-menus phases 6–7)

The console's roles are Keycloak roles flagged `cce_console_role=true` (details: [data-dictionary.md §1.2](data-dictionary.md)). Two releases,
in this order, once per environment — the **phase-6** build copies the `roles` table into Keycloak at startup and leaves the table in place;
the **phase-7** build (Flyway V10) drops it and does **not** copy, so skipping phase 6 loses the roles:

1. **Back up first.** Both databases — the app database (`ccedb`) and **Keycloak's own** (it now holds the roles and their attributes).
   Production has backups of both; confirm the latest one exists, and do not assume a restore has been tested.
2. **Deploy the phase-6 build** (after the menus step above). At startup `RoleBootstrap` flags `SUPER_ADMIN` as a system console role and copies
   every `roles` row into Keycloak. Check the log lines `Copied role … from the roles table into Keycloak` (and, if SUPER_ADMIN was not
   flagged yet, `Role SUPER_ADMIN is set up in Keycloak as the system console role`), or the role's *Attributes* tab in Keycloak.
   Running it again changes nothing, and nothing already set on a Keycloak role is overwritten. If Keycloak is unreachable at that moment
   the service still starts and the next start retries — roles are simply not listed until then.
3. **Role ids change.** The console now uses the Keycloak role id; a role copied from the table gets a new id. People keep their roles
   (assignments are by role name in Keycloak) and `api_permissions` rows are untouched (they are keyed by name). Bookmarked
   `/roles/<old id>` links stop working.
4. **The service account** needs to create roles and edit role attributes: `manage-realm` for realm roles, `manage-clients` for client
   roles on the `gateway-service` pocket (as the earlier steps already require).
5. **Going back** is possible until phase 7 ships: the old version still finds its `roles` table. Roles created
   or edited after the switch exist only in Keycloak, so they would be missing there — copy them by hand if you roll back after real use.
6. **Deploy the phase-7 build** only after checking that every role shows in Keycloak with the `cce_console_role` attribute and the console
   lists them (with a fresh backup of both databases). V10 cannot be undone from the service; a restore is the only way back.


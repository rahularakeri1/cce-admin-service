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
environment has it); (2) the gateway sync run after V5, so `SUPER_ADMIN`'s protocol rows are loaded; (3) the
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

> **Planned change (improve/keycloak-users, not in demo-client):** `JWT_ROLES_CLAIM_PATH` must be set to the same value here and on gateway-service — it decides where this service writes roles. See [design-keycloak-users.md](design-keycloak-users.md).

`JWT_ISSUER`, `JWT_AUDIENCE`, `JWT_ROLES_CLAIM_PATH` must match `gateway-service`'s configuration for
the same realm (PRD §9). A mismatch here means this service and the gateway disagree about who a
caller is even though both validated the same token successfully — confirm these three values first
whenever standing up a new environment, and see
[architecture-overview.md §9.2](architecture-overview.md#92-role-claim-path--confirm-before-keycloak-provisioning)
for why `JWT_ROLES_CLAIM_PATH` specifically needs a live check, not just copying the default.

## Keycloak Admin API and invitation email

> **Phase 5 (improve/keycloak-users, not in demo-client):** run `python3 -I scripts/setup-realm-attributes.py` once per environment (needs a Keycloak admin login; idempotent) — it declares the admin-only user attributes `facility_scope`, `cce_system`, `cce_invite_sent_at`, `cce_reset_sent_at`, creates the client scope `cce-profile` with the `facility_scope` mapper and adds it as a default scope of `cce-insights-ui` and `cce-admin-ui`. Without it the service still works (attribute writes are best effort and logged) but facility scope is not on the token and 'needs attention' dates are not stored. Use the service-account client `cce-admin-service` (`manage-users`, `view-users`, `view-realm`, `manage-clients`); the realm also needs the User-profile attributes and the `cce-profile` client scope with the `facility_scope` mapper (design page, section 6). See [design-keycloak-users.md](design-keycloak-users.md).

| Variable | Default | Notes |
|---|---|---|
| `KEYCLOAK_SERVER_URL` | `http://localhost:8081` | |
| `KEYCLOAK_TARGET_REALM` | `cce` | Realm users and roles are managed in |
| `KEYCLOAK_ADMIN_CLIENT_ID` / `KEYCLOAK_ADMIN_CLIENT_SECRET` | `admin-cli` / *(empty)* | **Set the secret in real environments**: then a service-account client (`manage-users` + `view-users` + `view-realm`) is used via `client_credentials` |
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

## Gateway sync

> **Planned change (improve/keycloak-users, not in demo-client):** no longer called by this service (gateway-service unchanged); restart the gateway after permission changes. See [design-keycloak-users.md](design-keycloak-users.md).

| Variable | Default | Notes |
|---|---|---|
| `GATEWAY_URL` | `http://localhost:8090` | Base URL of `gateway-service`; the sync calls `POST {GATEWAY_URL}/api/permissions/sync-to-keycloak` |
| `GATEWAY_SYNC_TIMEOUT_SECONDS` | `20` | Total time allowed for the call; a timeout is a `502 KEYCLOAK_SYNC_FAILED` |

gateway's `/api/permissions/**` endpoints require **no token** (architecture-overview.md §9.7), so this
service sends none; keep them unreachable from outside the cluster.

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
This service's own `flyway_schema_history_admin` ledger tracks only the six tables it owns; it does
not migrate `api_permissions`, which `gateway-service` already owns in the same schema. Deploying this
service therefore needs the **same** `POSTGRES_HOST`/`POSTGRES_PORT`/`POSTGRES_DB` (`ccedb`) config
every other service already gets from the shared `cce-config` ConfigMap — no new database
provisioning step.

## First deploy to a new environment

Order matters because of the bootstrap gap noted in
[architecture-overview.md §9.4](architecture-overview.md#94-bootstrap-sequencing--no-concrete-owner-yet) —
there is no UI path to create the first admin:

1. Run migrations (`V1` schema + `V2` seed — menus, `SUPER_ADMIN` role, bootstrap `api_permissions`
   rows for `/admin/v1/**` and `/admin/v1/me/menus`).
2. Provision the first `SUPER_ADMIN` user — create the user in Keycloak, then run
   `scripts/bootstrap-admin.sh <email>` (set `KC_URL`, `KC_ADMIN_PASSWORD` and `PSQL` for the target
   environment). It assigns the realm role, enables the Keycloak account, inserts the local `users` + `user_roles`
   rows and flags the user a read-only **system account**; it is idempotent and doubles as the recovery
   tool for a disabled bootstrap admin. There is no self-service path.
3. Confirm `GET /health` is reachable and unauthenticated (B-05) before wiring up monitoring that
   depends on it.
4. Log in to `cce-admin-ui` as the bootstrap `SUPER_ADMIN` and run scenario S1 (sidebar loads) as the
   smoke test for the whole chain: Keycloak → gateway → admin-service → DB.

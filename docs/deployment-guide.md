# Deployment Guide — Admin Service

How to deploy `cce-admin-service` (and the console that uses it, `cce-admin-ui`) to an environment.

## Contents

- [Images](#images)
- [Network](#network)
- [Protocol management](#protocol-management)
- [Configuration](#configuration)
- [Gateway reload](#gateway-reload)
- [CI](#ci)
- [Database](#database)
- [First deploy to a new environment](#first-deploy-to-a-new-environment)
- [Upgrading a database that ran an older version](#upgrading-a-database-that-ran-an-older-version)

## Images

| Component | Build | Port |
|---|---|---|
| `cce-admin-service` | `mvn package` → `target/cce-admin-service-0.1.0-SNAPSHOT.jar` (Spring Boot 3.3.5, Java 21), run with `java -jar` | `8085` |
| `cce-admin-ui` | `npm run build` (`tsc -b` then Vite) → static assets | `3002` in dev |

This repository has no Dockerfile; the container image is built by the platform's own pipeline.

`cce-admin-ui`'s `VITE_*` values are baked in at build time ([developer-setup.md §3](developer-setup.md#3-frontend--cce-admin-ui)),
so each environment needs its own UI build, not one shared image with config injected at runtime.

## Network

Outside local development, both consoles reach `cce-admin-service` only through `gateway-service`. The service is not
internet-facing: do not expose port `8085` outside the network the gateway sits on.

Endpoints that are open without a token: `GET /admin/v1/health` (for monitoring) and the API docs at `/swagger-ui.html` and
`/v3/api-docs`.

<a id="protocol-management-milestone-8"></a>

## Protocol management

The console's Protocols page calls `cce-protocol-service` through the gateway, with the user's own token. A deployment needs:

1. **A gateway route** for `/v1/protocol/**` to the protocol service, with the JWT filter. `scripts/run-gateway-local.sh` adds it
   locally; check the real environment has it.
2. **`SUPER_ADMIN`'s protocol rows** in `api_permissions`. Flyway V5 inserts them; the gateway picks them up within its refresh
   interval (see [Gateway reload](#gateway-reload)).
3. **The admin UI's origin in the gateway's `ALLOWED_ORIGINS`** (CORS). This is required, also behind a same-origin proxy such as
   the Vite dev server. A browser sends an `Origin` header on every `POST`, and the gateway refuses an unlisted origin with an
   empty `403` before any permission check. `GET`s keep working (browsers omit `Origin` on same-origin `GET`s), so the list and
   detail pages open while upload and retire fail. Check with:

   ```bash
   curl -i -X POST -H "Origin: <the UI's origin>" -H "Authorization: Bearer <token>" <gateway>/v1/protocol/protocol-definitions
   ```

   An empty `403` means the origin is missing.

`cce-protocol-service` does not check tokens itself, so keep it reachable only through the gateway.

## Configuration

Every setting is an environment variable read by `src/main/resources/application.yml`. The defaults are for local
development only.

### Database connection

| Variable | Default | Notes |
|---|---|---|
| `DATABASE_URL` | `jdbc:postgresql://localhost:5432/ccedb` | The shared `ccedb` database (see [Database](#database)) |
| `DATABASE_USERNAME` / `DATABASE_PASSWORD` | `cce_user` / `cce_pass` | Local defaults; always set real values in a shared environment |
| `CCE_FLYWAY_BASELINE_VERSION` | `0` | Leave at `0`. Flyway baselines below V1, so V1–V11 all run on a schema that already holds other services' tables |

### Tokens (must match gateway-service)

| Variable | Default | Notes |
|---|---|---|
| `JWT_ISSUER` | `http://localhost:8081/realms/cce` | Issuer of the tokens; the JWKS URL is `<JWT_ISSUER>/protocol/openid-connect/certs` |
| `JWT_ROLES_CLAIM_PATH` | `realm_access.roles` | Where roles are in the token, and where this service reads and writes roles in Keycloak |
| `JWT_AUDIENCE` | `account` | Present in `application.yml`, but the service code does not read it: the audience is not checked |

`JWT_ROLES_CLAIM_PATH` must have the same value here and on gateway-service:

- `realm_access.roles` → roles are realm roles.
- `resource_access.<client>.roles` → roles are client roles on that client (for example `resource_access.gateway-service.roles`).
- Any other value stops the service at startup.

If the two services disagree, a role assigned in the console is not the role the gateway checks, and users are refused at the
gateway. Confirm `JWT_ISSUER` and `JWT_ROLES_CLAIM_PATH` against the gateway's configuration first when setting up a new
environment. Background: [design-keycloak-users.md](design-keycloak-users.md) and
[architecture-overview.md](architecture-overview.md) (role claim path).

### Keycloak Admin API and invitation email

| Variable | Default | Notes |
|---|---|---|
| `KEYCLOAK_SERVER_URL` | `http://localhost:8081` | |
| `KEYCLOAK_TARGET_REALM` | `cce` | Realm where people and roles are managed |
| `KEYCLOAK_ADMIN_CLIENT_ID` | `admin-cli` | Set to `cce-admin-service` in a real environment |
| `KEYCLOAK_ADMIN_CLIENT_SECRET` | *(empty)* | **Set it in every real environment.** When set, the service signs in as the client's service account (`client_credentials`) in `KEYCLOAK_TARGET_REALM` |
| `KEYCLOAK_ADMIN_REALM` / `KEYCLOAK_ADMIN_USERNAME` / `KEYCLOAK_ADMIN_PASSWORD` | `master` / `admin` / `admin` | Used only when no secret is set: password login as the Keycloak admin. Local development only |
| `KEYCLOAK_INVITE_LIFESPAN_SECONDS` | `259200` (72 h) | How long the invitation link is valid |
| `KEYCLOAK_INVITE_CLIENT_ID` / `KEYCLOAK_INVITE_REDIRECT_URI` | `cce-admin-ui` / `http://localhost:3002/` | Where the user lands after finishing the email link. The URI must be a valid redirect URI of that client |
| `KEYCLOAK_INSIGHTS_MENU_CLIENT_ID` | `cce-insights-ui` | Client that holds the Insights pages as `menu-<key>` client roles. Must equal that console's `VITE_MENU_ROLES_CLIENT` |
| `KEYCLOAK_ADMIN_MENU_CLIENT_ID` | `cce-admin-ui` | The same for the admin console's tabs |
| `SPRING_PROFILES_ACTIVE` | *(unset)* | Set to `prod` in real environments: the service then refuses to start without `KEYCLOAK_ADMIN_CLIENT_SECRET`, so it can never fall back to `admin`/`admin` |

Never write the secret into a file in the repository; supply it from the environment's secret store.

### Keycloak realm setup (once per environment)

1. **Realm attributes and scope.** Run `python3 -I scripts/setup-realm-attributes.py` before starting the service. It needs a
   Keycloak admin login (env `KC`, `REALM`, `KC_ADMIN`, `KC_ADMIN_PASSWORD`) and is safe to re-run. It:
   - declares the admin-only user attributes `facility_scope`, `cce_system` (values `true`/`false` only), `cce_invite_sent_at`
     and `cce_reset_sent_at`;
   - creates the client scope `cce-profile` with a `facility_scope` mapper and adds it as a default scope of `cce-insights-ui`
     and `cce-admin-ui`.

   This is required. Keycloak refuses undeclared attributes, so without it creating a person with a facility scope fails
   (`502`; the half-created account is removed).
2. **Service-account client `cce-admin-service`** (confidential, service accounts on) with these `realm-management` roles:
   `view-users`, `manage-users`, `view-realm`, `manage-clients`, plus `manage-realm` when roles are realm roles
   (`JWT_ROLES_CLAIM_PATH=realm_access.roles`). `manage-clients` also lets it create the `menu-<key>` client roles on the two
   console clients. After changing these roles, restart the service: it keeps its access token until it expires.
3. **Access token lifespan** (Realm settings → Tokens, `accessTokenLifespan`). A role's pages are in the login token, so a change
   reaches a user when their token is renewed, and a token already issued stays valid at the gateway until it expires. The demo
   realm uses 12 hours. A few minutes (for example `300`) makes changes and deactivation apply sooner, at the cost of more
   refresh traffic. Check the console clients keep *Full scope allowed* (the default), so the token carries the menu roles.
4. **SMTP** (Realm settings → Email). Keycloak sends the invitation and password-reset emails itself. Without SMTP every
   invitation fails with a warning; this service cannot configure it for you.

## Gateway reload

This service never calls gateway-service. Saving a role's permissions writes the `api_permissions` rows and creates the role in
Keycloak. gateway-service re-reads `api_permissions` on a timer in every replica (`PERMISSIONS_REFRESH_INTERVAL_MS`, default
15000 ms, minimum 1000), so a change takes effect within that interval with no restart. With `PERMISSIONS_REFRESH_ENABLED=false`
the gateway loads the rules only once at startup.

## CI

Jenkins CI. Required before merge, not only before deploy:

- `mvn verify` (service) and `npm run build` / `npm run lint` (UI) pass.
- No secrets, `.env` files or Keycloak exports committed.
- Tests cover the happy path and at least one error code per endpoint or screen touched.

## Database

Database `ccedb`, schema `public`: the same database and schema every other CCE service uses, not a separate one. Point
`DATABASE_URL` at it; there is no new database to provision.

Flyway runs at startup and keeps its own history in `flyway_schema_history_admin`. After V10 this service uses only two tables:

- `api_permissions`: owned by gateway-service (this service never creates or alters it); this service writes its rows.
- `admin_audit_log`: owned by this service.

People, roles and which pages a role sees all live in Keycloak. Details and the list of migrations:
[data-dictionary.md](data-dictionary.md#5-migrations). V1 runs `CREATE EXTENSION IF NOT EXISTS pgcrypto`, so unless the
extension already exists the database user needs the right to create it.

## First deploy to a new environment

There is no UI path to create the first admin, so the order matters:

1. **Prepare the realm**: [Keycloak realm setup](#keycloak-realm-setup-once-per-environment) above, and `JWT_ROLES_CLAIM_PATH`
   set the same here and on gateway-service.
2. **Start the service.** Flyway runs V1–V11. They create `admin_audit_log`, seed the `api_permissions` rows `SUPER_ADMIN` needs
   (`/admin/v1/**`, `/admin/v1/me`, the protocol calls), and drop the old tables V1 also created. At startup the service also
   makes sure `SUPER_ADMIN` exists in Keycloak as a system console role, creates the 10 menu roles `menu-<key>` and gives
   `SUPER_ADMIN` every page. Both steps are best effort: a failure is logged and retried at the next start.
3. **Create the first `SUPER_ADMIN` user.** Create the user in Keycloak, then run `scripts/bootstrap-admin.sh <email>` with
   `KC_URL`, `KC_REALM`, `KC_ADMIN`, `KC_ADMIN_PASSWORD` and `JWT_ROLES_CLAIM_PATH` set for the target environment. It creates the
   `SUPER_ADMIN` role in the right place if missing, assigns it, enables the account and sets `cce_system=true`, which makes it a
   read-only **system account**. It talks only to Keycloak and is safe to re-run, so it is also the recovery tool for a disabled
   first admin.
4. **Check `GET /admin/v1/health`** answers without a token (`{"status":"UP"}`, or `DEGRADED` when the database is unreachable)
   before wiring monitoring to it.
5. **Smoke test**: sign in to `cce-admin-ui` as that admin and check the sidebar loads. This exercises Keycloak → gateway →
   admin service → database.

<a id="moving-the-menus-into-keycloak-improvekeycloak-menus"></a>
<a id="moving-the-roles-into-keycloak-improvekeycloak-menus-phase-6"></a>

## Upgrading a database that ran an older version

Only needed for a database where an older release of this service already ran. A new environment can skip it.

Earlier releases kept people, menus and roles in tables. V8, V9 and V10 drop those tables and **do not copy** anything:

| Migration | Drops | Must be in Keycloak first |
|---|---|---|
| V8 | `users`, `user_roles` | Each person's `facility_scope` and system flag (attributes `facility_scope`, `cce_system`) and their role mappings |
| V9 | `menus`, `role_menus` | Each role's pages, as composite roles holding the `menu-<key>` client roles |
| V10 | `roles` | Each console role, as a Keycloak role with the attribute `cce_console_role=true` ([design-keycloak-menus.md](design-keycloak-menus.md)) |

The copy into Keycloak was done by the releases just before V9 and V10, at startup. So on such a database:

1. **Back up both databases**: the app database (`ccedb`) and Keycloak's own, which now holds the roles. Confirm the latest backup
   exists; do not assume a restore has been tested.
2. Run the last release before V9 once, then the last release before V10 once. Check every role shows in Keycloak with the
   `cce_console_role` attribute and the console lists them.
3. Then deploy the current version. V9 and V10 cannot be undone from the service; a restore is the only way back.

After the move, roles have new ids (the Keycloak role id), so bookmarked `/roles/<old id>` links stop working. People keep their
roles, and `api_permissions` rows are untouched, because both are keyed by role name.

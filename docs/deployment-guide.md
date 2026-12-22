# Deployment Guide — Admin Service

How to deploy `cce-admin-service` (and the console that uses it, `cce-admin-ui`) to an environment.

## Contents

- [Images](#images)
- [Network](#network)
- [Protocol management](#protocol-management)
- [Configuration](#configuration)
- [Gateway reload](#gateway-reload)
- [Health checks & monitoring](#health-checks--monitoring)
- [CI](#ci)
- [Database](#database)
- [First deploy to a new environment](#first-deploy-to-a-new-environment)
- [Upgrading a database that ran an older version](#upgrading-a-database-that-ran-an-older-version)
- [Moving menus from user copies to groups](#moving-menus-from-user-copies-to-groups)

## Images

| Component | Build | Port |
|---|---|---|
| `cce-admin-service` | `./gradlew build` → `build/libs/cce-admin-service-0.1.0-SNAPSHOT.jar` (Spring Boot 4.2.0, Java 21), run with `java -jar` | `8085` |
| `cce-admin-ui` | `npm run build` (`tsc -b` then Vite) → static assets | `3002` in dev |

This repository has no Dockerfile; the container image is built by the platform's own pipeline.

`cce-admin-ui`'s `VITE_*` values are baked in at build time ([developer-setup.md §3](developer-setup.md#3-frontend--cce-admin-ui)),
so each environment needs its own UI build, not one shared image with config injected at runtime.

## Network

Outside local development, both consoles reach `cce-admin-service` only through `gateway-service`. The service is not
internet-facing: do not expose port `8085` outside the network the gateway sits on.

Open without a token: `GET /admin/v1/health` and the actuator endpoints `/actuator/health` (with `/liveness` and `/readiness`), `/actuator/info`, `/actuator/prometheus`, `/actuator/metrics`, the same set as the other CCE services, for Kubernetes probes and Prometheus ([Health checks & monitoring](#health-checks--monitoring)).
Route only `/admin/v1/**` through the gateway or an ingress; keep `/actuator/**` inside the cluster. The service serves no
Swagger or OpenAPI pages.

## Protocol management

The console's Protocols page calls `cce-protocol-service` through the gateway, with the user's own token. A deployment needs:

1. **A gateway route** for `/v1/protocol/**` to the protocol service, with the JWT filter. `scripts/run-gateway-local.sh` adds it
   locally; check the real environment has it.
2. **`SUPER_ADMIN`'s protocol rows** in `api_permissions`. Flyway V2 inserts them; the gateway picks them up at its next reload
   (see [Gateway reload](#gateway-reload)).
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
development only. `SERVER_PORT` sets the port (default `8085`).

### Database connection

| Variable | Default | Notes |
|---|---|---|
| `DATABASE_URL` | `jdbc:postgresql://localhost:5432/ccedb` | The shared `ccedb` database (see [Database](#database)) |
| `DATABASE_USERNAME` / `DATABASE_PASSWORD` | `cce_user` / `cce_pass` | Local defaults; always set real values in a shared environment |
| `CCE_FLYWAY_BASELINE_VERSION` | `0` | Leave at `0`. Flyway baselines below V1, so V1 and V2 both run on a schema that already holds other services' tables |

### Tokens (must match gateway-service)

| Variable | Default | Notes |
|---|---|---|
| `JWT_ISSUER` | `http://localhost:8081/realms/cce` | Issuer of the tokens; the JWKS URL is `<JWT_ISSUER>/protocol/openid-connect/certs` |
| `JWT_ROLES_CLAIM_PATH` | `realm_access.roles` | Where roles are in the token, and where this service reads and writes roles in Keycloak |
| `JWT_AUDIENCE` | `account` | Present in `application.yml`, but the service code does not read it: the audience is not checked |

`JWT_ROLES_CLAIM_PATH` must have the same value here and on gateway-service:

- `realm_access.roles` → roles are realm roles.
- `resource_access.<client>.roles` → roles are client roles on that client (for example `resource_access.cce-gateway.roles`,
  the default of gateway-service `release-2.1.0`).
- Any other value stops the service at startup.

If the two services disagree, a role assigned in the console is not the role the gateway checks, and users are refused at the
gateway. Confirm `JWT_ISSUER` and `JWT_ROLES_CLAIM_PATH` against the gateway's configuration first when setting up a new
environment. Background: [architecture-overview.md §10.4](architecture-overview.md#104-role-claim-path) (role claim path).

### Keycloak Admin API and invitation email

| Variable | Default | Notes |
|---|---|---|
| `KEYCLOAK_SERVER_URL` | `http://localhost:8081` | |
| `KEYCLOAK_TARGET_REALM` | `cce` | Realm where users and roles are managed |
| `KEYCLOAK_ADMIN_CLIENT_ID` | `admin-cli` | Set to `cce-admin-service` in a real environment |
| `KEYCLOAK_ADMIN_CLIENT_SECRET` | *(empty)* | **Set it in every real environment.** When set, the service signs in as the client's service account (`client_credentials`) in `KEYCLOAK_TARGET_REALM` |
| `KEYCLOAK_ADMIN_REALM` / `KEYCLOAK_ADMIN_USERNAME` / `KEYCLOAK_ADMIN_PASSWORD` | `master` / `admin` / `admin` | Used only when no secret is set: password login as the Keycloak admin. Local development only |
| `KEYCLOAK_INVITE_LIFESPAN_SECONDS` | `259200` (72 h) | How long the invitation link is valid |
| `KEYCLOAK_INVITE_CLIENT_ID` / `KEYCLOAK_INVITE_REDIRECT_URI` | `cce-admin-ui` / `http://localhost:3002/` | Where the user lands after finishing the email link. The URI must be a valid redirect URI of that client |
| `SPRING_PROFILES_ACTIVE` | *(unset)* | Set to `prod` in real environments: the service then refuses to start without `KEYCLOAK_ADMIN_CLIENT_SECRET`, so it can never fall back to `admin`/`admin` |

Never write the secret into a file in the repository; supply it from the environment's secret store.

### Keycloak realm setup (once per environment)

1. **Realm attributes and scope.** Run `python3 -I scripts/setup-realm-attributes.py` before starting the service. It needs a
   Keycloak admin login (env `KC`, `REALM`, `KC_ADMIN`, `KC_ADMIN_PASSWORD`) and is safe to re-run. It:
   - declares the admin-only user attributes `facility_scope`, `cce_system` (values `true`/`false` only), `cce_invite_sent_at`
     and `cce_reset_sent_at`. The menus need no user attribute: they are attributes of the roles' groups, which need no
     declaration;
   - creates the client scope `cce-profile` with the User Attribute mapper `facility_scope` (into the access-token claim of
     the same name) and adds it as a default scope of `cce-insights-ui` and `cce-admin-ui`;
   - adds each console's menus mapper to that console's client only, in its dedicated scope: `cce_insights_menus` on
     `cce-insights-ui` and `cce_admin_menus` on `cce-admin-ui`. Each is a *User Attribute* mapper with **Aggregate attribute
     values** on, so it collects the menus from all the user's groups. Each console's token then carries only its own menus.
     To also give other clients a console's menus, for example test copies of the consoles, re-run it with
     `INSIGHTS_MENU_CLIENT` and `ADMIN_MENU_CLIENT` set to them, after a run with the defaults.

   In a realm set up by an earlier version, where `cce-profile` also carried the two menus mappers, re-running it moves
   them: it adds the client mappers first, then removes the two from `cce-profile`, and switches the mappers to aggregate.
   No deploy is needed.

   This is required. Keycloak refuses undeclared user attributes, so without it creating a user with a facility scope fails
   (`502`; the half-created account is removed), and without the mappers no menus reach a token, so the consoles show "No access".
2. **Service-account client `cce-admin-service`** (confidential, service accounts on) with these `realm-management` roles:
   `view-users`, `manage-users`, `view-realm`, `manage-clients`, plus `manage-realm` when roles are realm roles
   (`JWT_ROLES_CLAIM_PATH=realm_access.roles`). `manage-users` also covers creating a role's group and adding users to it. After changing these
   roles, restart the service: it keeps its access token until it expires.
3. **Access token lifespan** (Realm settings → Tokens, `accessTokenLifespan`). A role's menus are in the login token, so a change
   reaches a user when their token is renewed, and a token already issued stays valid at the gateway until it expires. The demo
   realm uses 12 hours. A few minutes (for example `300`) makes changes and deactivation apply sooner, at the cost of more
   refresh traffic. Check the console clients keep *Full scope allowed* (the default), so the token carries the user's roles.
4. **SMTP** (Realm settings → Email). Keycloak sends the invitation and password-reset emails itself. Without SMTP every
   invitation fails with a warning; this service cannot configure it for you.

## Gateway reload

As built in gateway-service `release-2.1.0` (`DatabasePermissionLoaderService`):

- Each gateway replica keeps the `api_permissions` rules in memory. It loads them at startup, then again every
  `PERMISSIONS_REFRESH_INTERVAL` (default `5m`), counted from the end of the previous read.
- So a changed rule applies on every replica within one interval, with no restart. Replicas reload on their own, so for up
  to one interval some replicas can still use the old rules.
- A failed or empty read keeps the rules already loaded. The gateway has no endpoint to start a reload.
- This service never calls gateway-service. Saving a role's permissions writes only the `api_permissions` rows; Keycloak is
  not changed.

### The gateway's Keycloak role sync

`release-2.1.0` also keeps Keycloak roles in step with `api_permissions`. The sync is on by default
(`KEYCLOAK_ROLE_SYNC_ENABLED=true`) and works once `KEYCLOAK_ROLE_SYNC_CLIENT_SECRET` is set. After each reload it makes the
client roles of `KEYCLOAK_ROLES_CLIENT_ID` (default `cce-gateway`) match the permission names:

- it creates a role for each permission name that has none;
- it rewrites a role's description to the list of its rules;
- it deletes every client role on that client that has no rows, and Keycloak takes that role away from every user.

This clashes with the admin module when console roles are client roles on the same client
(`JWT_ROLES_CLAIM_PATH=resource_access.cce-gateway.roles`). A role created in the console has no rules yet, so the gateway
deletes it at its next reload, and a description edited in the console is overwritten. Set `KEYCLOAK_ROLE_SYNC_ENABLED=false`
on the gateway wherever the admin module manages roles, until this is agreed with the gateway team. A role the sync deletes
takes its mapping off the role's group too: the group stays, with its menus, but its members lose the role
([architecture-overview.md §12](architecture-overview.md#12-open-items)). The dev environment runs `release-2.1.0` with the
sync on.

## Health checks & monitoring

| Endpoint | Use |
|---|---|
| `/actuator/health/readiness` | Route traffic |
| `/actuator/health/liveness` | Restart decisions |
| `/actuator/prometheus` | Scrape target |

Readiness and liveness report the application's own state only (the Spring Boot default). The database check is in
`/actuator/health`, which answers `503` while the database is unreachable. Which metrics to watch and when to alert:
[Architecture §11](architecture-overview.md#11-observability).

**Prometheus.** Add a job to `k8s/base/monitoring/prometheus.yaml` in deploy-scripts, next to the other services. The
global 15 s interval is fine: a scrape reads counters already in memory and runs no query.

```yaml
- job_name: "cce-admin-service"
  metrics_path: /actuator/prometheus
  static_configs:
    - targets: ["cce-admin-service:8085"]
```

**Grafana.** The dashboard is [`monitoring/grafana/cce-admin-service.json`](../monitoring/grafana/cce-admin-service.json)
(uid `cce-admin-service`, data source variable `DS_PROMETHEUS`, like the other dashboards). Copy it into deploy-scripts
`grafana/dashboards/`. It shows service status, request rate, error rate and latency per endpoint, 4xx/5xx by endpoint,
the database connection pool, heap, CPU and threads. It reads the Prometheus job name `cce-admin-service`.

**Port.** The default port `8085` is also `cce-intelligence-service`'s default. In Kubernetes each service has its own
name, so this does not matter; on a single host, set `SERVER_PORT` on one of them.

## CI

Jenkins CI. Required before merge, not only before deploy:

- `./gradlew build` (service: tests, plus the JaCoCo report at `build/reports/jacoco/test/`) and `npm run build` / `npm run lint` (UI) pass.
- No secrets, `.env` files or Keycloak exports committed.
- Tests cover the happy path and at least one error code per endpoint or screen touched.

## Database

Database `ccedb`, schema `public`: the same database and schema every other CCE service uses, not a separate one. Point
`DATABASE_URL` at it; there is no new database to provision.

Flyway runs at startup and keeps its own history in `flyway_schema_history_admin`. This service uses only two tables:

- `api_permissions`: owned by gateway-service (this service never creates or alters it); this service writes its rows.
- `admin_audit_log`: owned by this service.

Users, roles and which menus a role sees all live in Keycloak. Details and the list of migrations:
[data-dictionary.md](data-dictionary.md#6-how-the-tables-are-created). V1 runs `CREATE EXTENSION IF NOT EXISTS pgcrypto`, so unless the
extension already exists the database user needs the right to create it.

## First deploy to a new environment

There is no UI path to create the first admin, so the order matters:

1. **Prepare the realm**: [Keycloak realm setup](#keycloak-realm-setup-once-per-environment) above, and `JWT_ROLES_CLAIM_PATH`
   set the same here and on gateway-service.
2. **Start the service.** Flyway runs V1 and V2. They create `admin_audit_log` and seed the `api_permissions` rows `SUPER_ADMIN`
   needs (`/admin/v1/**` and the protocol calls). At startup the service also
   makes sure `SUPER_ADMIN` and its group exist in Keycloak as a system console role with every menu, creates a missing group
   for any console role, and moves a user who holds a console role directly into its group. These steps are best effort: a
   failure is logged and retried at the next start. There is no timer and no sync job.
3. **Create the first `SUPER_ADMIN` user.** Create the user in Keycloak, then run `scripts/bootstrap-admin.sh <email>` with
   `KC_URL`, `KC_REALM`, `KC_ADMIN`, `KC_ADMIN_PASSWORD` and `JWT_ROLES_CLAIM_PATH` set for the target environment. It creates the
   `SUPER_ADMIN` role and its group in the right place if missing, adds the user to the group (which gives the role and every
   menu), enables the account and sets `cce_system=true`, which makes it a read-only **system account**. It talks only to Keycloak and is safe to re-run, so it is also the recovery tool for a disabled
   first admin.
4. **Check `GET /admin/v1/health`** answers without a token (`{"status":"UP"}`, or `DEGRADED` when the database is unreachable)
   before wiring monitoring to it.
5. **Smoke test**: sign in to `cce-admin-ui` as that admin and check the sidebar loads. This exercises Keycloak → gateway →
   admin service → database.

### Checklist for a first rollout of the admin module

For an environment that has the gateway and the Insights console but not yet the admin module (the dev environment, read on
2026-12-22). Everything below is **configuration and deployment**: the gateway (release-2.1.0) needs no code change.

**What dev had on 2026-12-22:** no admin service or console deployment, no gateway route for `/admin/**`, no `/admin` ingress path,
`ALLOWED_ORIGINS` empty (it comes from the `cce-config` config map), `KEYCLOAK_ROLE_SYNC_ENABLED=true`, and the roles claim and
audience already right (`resource_access.cce-gateway.roles`, `cce-gateway`). Console roles there are client roles of `cce-gateway`.

1. **Keycloak clients.** Create `cce-admin-ui` (public, PKCE, the console's redirect URI, with the `gateway-audience` scope so the
   token's audience includes `cce-gateway`) and `cce-admin-service` (confidential, service account, with the `realm-management`
   roles in [Keycloak realm setup](#keycloak-realm-setup-once-per-environment); its secret goes into the environment's secret store).
   Then run the realm script.
2. **Gateway route.** Add a route for `/admin/**` to the admin service, with the JWT filter, in the gateway's environment settings, in
   the same pattern as its other routes (5 is the next free index on dev; the service name and port are the deployment's):

   ```
   SPRING_CLOUD_GATEWAY_SERVER_WEBFLUX_ROUTES_5_ID=cce-admin-service
   SPRING_CLOUD_GATEWAY_SERVER_WEBFLUX_ROUTES_5_URI=http://cce-admin-service:8085
   SPRING_CLOUD_GATEWAY_SERVER_WEBFLUX_ROUTES_5_PREDICATES_0=Path=/admin/**
   SPRING_CLOUD_GATEWAY_SERVER_WEBFLUX_ROUTES_5_FILTERS_0_NAME=JwtValidationFilter
   ```

   Without it the admin console's calls never reach the service.
3. **Gateway settings.** `ALLOWED_ORIGINS` must contain the admin console's address, or the browser's saves (POST, PUT) are refused.
   `JWT_ROLES_CLAIM_PATH` must equal the admin service's value. `PERMISSIONS_REFRESH_INTERVAL` is `5m` by default; a shorter value
   makes a changed rule apply sooner.
4. **Ingress.** Add a path for the admin console's address, and for `/admin` if the console is served from the same host, to the
   environment's ingress. Dev's ingress today sends only `/insights`, `/v1`, `/auth`, `/grafana` and `/kafka-ui`.
5. **Role location.** If console roles are client roles of `cce-gateway`, set `JWT_ROLES_CLAIM_PATH=resource_access.cce-gateway.roles`
   here and on the gateway. Each group then maps a client role of that client; nothing else differs.
6. **Gateway role sync.** Decide it with the owners of the environment ([above](#the-gateways-keycloak-role-sync)): set
   `KEYCLOAK_ROLE_SYNC_ENABLED=false` where the admin module runs, or make sure every console role always has at least one
   `api_permissions` row. It is a setting of the shared gateway, so it affects every user of that environment.
7. **Existing Insights users.** The Insights console draws its sidebar from the token. A user with no console role that
   carries menus has no menus claim and sees "No access". Before the Insights menus mapper goes live, give every existing
   Insights user a console role with the menus they need. Their data access through the gateway does not change.
   `scripts/onboard-existing-users.py` does this ([below](#onboarding-existing-insights-users)).
8. **Order.** Deploy the admin service first, then the consoles, so a console never calls a service that is not there.
9. **Back up** the realm's roles, groups and users first, and run the realm script and the checks above.

Make every change in the environment's deployment files (here `deploy-scripts`), not on the running pods: a manual edit is overwritten
by the next deploy.

There is nothing to migrate: the first rollout starts on groups.

### Access repair at start-up

At every start the service checks each non-system console role that already has **generated rows** (category `screen:`) and rewrites
them if they no longer match the role's screens, for example after a release changed what a screen calls. It logs each role it fixes.
A role made before screens existed has none, so the start leaves it alone and its first save on the Access tab writes them. Only one
replica runs the repair at a time (a database advisory lock), so a rolling restart does not repeat it. This is part of the start,
not a timer.

### Onboarding existing Insights users

An environment that already runs the gateway and the Insights console has users who hold gateway roles directly (for example
`INSIGHTS_READ`) and no console roles, so no groups and no menus in their tokens. `scripts/onboard-existing-users.py` puts the
people among them into one starter console role, so they keep their sidebar when the menus mapper goes live.

**The starter role is `INSIGHTS_VIEWER`:**

| | |
|---|---|
| Menus | the 7 Insights menus (`dashboard`, `facilities`, `compliance`, `deviations`, `patients`, `events`, `ingestion`); **no admin console tab** |
| Gateway rule | `GET /v1/insights/**` (the same as `INSIGHTS_READ`; it also keeps the role alive under the gateway's role sync) |
| Group | made by the service with the role, so the menus reach the token |

It is **additive**: the users keep the gateway roles they hold, so their data access does not change; the new role only adds
the menus. It never gives `SUPER_ADMIN`. That role includes the Users and Roles tabs and every `/admin/v1/**` call, so it goes
only to the named admins, through `bootstrap-admin.sh` ([above](#first-deploy-to-a-new-environment)). Narrower roles
(`FACILITY_ADMIN`, `PATIENT_VIEWER`, a Protocols role) are not seeded: an admin creates them in the console when someone needs one.

**Who is picked.** An enabled user who holds `INSIGHTS_READ` and holds no gateway role other than `INSIGHTS_READ` and
`COMPLIANCE_READ`. Anyone with another role (an emitter, a test suite, an HIE adapter: `COLLECTOR_EVENTS_WRITE`,
`EMITTER_INBOUND_WRITE`, `COMPLIANCE_WRITE`, …) is treated as a system account and skipped, and so is a user who already holds a
console role. `--include` and `--exclude` (comma-separated usernames) override the choice.

**Running it.** The default is read-only and prints each user, their roles and what it would do:

```
python3 -I scripts/onboard-existing-users.py            # list only
user                    gateway roles                    decision
alice                   INSIGHTS_READ                    add to INSIGHTS_VIEWER
bob                     INSIGHTS_READ, COMPLIANCE_READ   add to INSIGHTS_VIEWER
emitter-inbound         EMITTER_INBOUND_WRITE            skip: system account (EMITTER_INBOUND_WRITE)
carol                   FACILITY_ADMIN (console)         skip: already holds a console role
```

With `--apply` it makes the changes **through the admin service**, so the role, its group, its audit rows and its rule are made
the normal way. It needs the service running and a `SUPER_ADMIN`'s access token in `ADMIN_TOKEN` (copy it from a signed-in
session, or use `ADMIN_USER`, `ADMIN_PASSWORD` and `TOKEN_CLIENT`, a client that allows password login). In order it:

1. creates `INSIGHTS_VIEWER` if missing (`POST /roles`);
2. sets its 7 menus (`PUT /roles/:id/menus`);
3. makes sure it has the rule `GET /v1/insights/**` (`PUT /roles/:id/permissions`, keeping any other rule);
4. gives the role to each picked user (`PUT /users/:id/roles`, keeping any console role they already hold).

Safe to re-run: what is already in place is skipped. Reading needs a Keycloak admin login (`KC`, `REALM`, `KC_ADMIN`,
`KC_ADMIN_PASSWORD`, `JWT_ROLES_CLAIM_PATH`, like the other scripts); writing needs the service (`ADMIN_API`, default
`http://localhost:8085/admin/v1`). Other options: `--role` (default `INSIGHTS_VIEWER`), `--source-role` (default `INSIGHTS_READ`).

**Order.** Run it after the admin service is deployed and before the Insights menus mapper goes live (and before an Insights
UI that reads the menus claim is deployed). A user's menus then reach their token at the next renewal.

## Upgrading a database that ran an older version

Only needed for a database where an earlier release of this service already ran. A new environment can skip it.

Earlier releases shipped eleven migrations (`V1` to `V11`). They were replaced by the two current files, which create the same
end state. Flyway refuses to start the service on a database whose history still lists the old eleven (their checksums no longer
match), so nothing changes by accident. To move such a database over:

1. **Check it reached the old `V11`.**
   `select max(version::int) from flyway_schema_history_admin where version <> '0'` must return `11`. If it returns less, deploy the
   last release with the old migrations first and follow its deployment guide: those releases also moved users, roles and menus
   from tables into Keycloak, and skipping them loses that data.
2. **Back up the database.**
3. **Drop the history table:** `DROP TABLE flyway_schema_history_admin;`. No other table is touched.
4. **Start the current version.** Flyway baselines at `0` and runs `V1` and `V2`. Both find everything in place and change nothing.

5. **Remove the rules for endpoints that no longer exist.** Older releases seeded `SUPER_ADMIN` rules for
   `GET /admin/v1/me` and `GET /admin/v1/me/menus`, and an admin may have added `GET /admin/v1/me` to other roles:
   `DELETE FROM api_permissions WHERE http_method = 'GET' AND uri_pattern IN ('/admin/v1/me', '/admin/v1/me/menus');`

## Moving menus from user copies to groups

Only needed for an environment where an earlier release kept each role's menus in the role attribute `cce_menus` and copied
them onto every user (`cce_insights_menus` and `cce_admin_menus` as user attributes), kept right by a sync job. A new
environment skips it. Background:
[architecture-overview.md §10.8](architecture-overview.md#108-menus-are-group-attributes-one-group-per-console-role). An
environment older than that, with menus as `menu-<key>` client roles, first moves to attributes with that release's guide.

Do the steps in this order. Step 1 only adds, so nobody loses a menu while it runs. Back up the realm's roles, groups and
users first.

1. **Create the groups.** Run `python3 -I scripts/migrate-menus-to-groups.py` (same variables as the realm script, plus
   `JWT_ROLES_CLAIM_PATH`). It first prints what it would do (`--dry-run`); without that flag, for every console role it
   creates the group of the same name, maps the role onto it, copies the role's `cce_menus` into the group's two menu
   attributes, and adds every user who holds the role directly to the group. It removes nothing, prints each change and is
   safe to re-run. A user now holds the role twice (directly and through the group). The mappers still read only the
   user's copy, so tokens do not change yet.
2. **Switch the mappers.** Re-run `python3 -I scripts/setup-realm-attributes.py`: it turns *Aggregate attribute values* on in
   each console's menus mapper. The mapper now merges the user's copy with the group's menus, which are the same, so nobody's
   menus change.
3. **Deploy this service.** It reads and writes the groups; the sync job is gone. Check one user's token in Keycloak
   (Clients → the console → Client scopes → Evaluate) before going on.
4. **Clean up.** Run `python3 -I scripts/migrate-menus-to-groups.py --cleanup`. It removes each user's direct console role
   (the group gives it), each user's two menu attributes, and `cce_menus` from the roles. After this, restoring the old design
   needs the backup.

Menus reach a user's token at their next renewal, as always.

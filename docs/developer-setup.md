# Developer Setup — Admin Service

Design-stage setup, following milestone M0 of `CCE_Admin_Module_PRD.pdf` §10. The local topology
below is **suggested, not prescribed** by the team's design docs — agree it with your lead before
treating it as fixed, per the PRD's own caveat.

## Prerequisites

- Java 21, Maven
- Node 20+, npm 10+
- Docker (for local Postgres + Keycloak)

## 1. Local environment (milestone M0)

**Use the platform's existing shared local infra — do not stand up a separate stack.**
`deploy-scripts/local/docker-compose.yml` already runs Postgres 16 and Keycloak 26.5.4 for every
service in this workspace:

```bash
cd deploy-scripts/local
cp .env.example .env
docker compose up -d
./scripts/setup.sh    # seeds the cce realm + gateway permissions, idempotent
```

| What | Address | Credentials |
|---|---|---|
| PostgreSQL | `localhost:5432`, db `ccedb` | `cce_user` / `cce_pass` |
| Keycloak | `http://localhost:8081` | `admin` / `admin` (realm `master`); realm `cce` seeded by `setup.sh` |

`cce-admin-service` points at this **same** `ccedb` database as every other service — not a
dedicated database (architecture-overview.md §9.1). It needs two things this stack doesn't create by
default:

1. A **public** Keycloak client `cce-admin-ui` in the `cce` realm, redirect URI
   `http://localhost:3002/*`.
2. A **confidential** service-account client `cce-admin-service` for the backend (used by the Keycloak Admin REST client
   in `client/`), with these `realm-management` roles: `view-users`, `manage-users`, `view-realm`, `manage-clients`, plus **`manage-realm`**
   when roles are realm roles (the local default) — it is what lets the service create role definitions. Restart the service after changing them.
3. The realm's user attributes and the `cce-profile` client scope: `python3 -I scripts/setup-realm-attributes.py` (idempotent). Required: Keycloak refuses undeclared attributes.

Neither exists in `k8s/seeds/cce-realm.json` yet — create both in the Keycloak admin console
(`http://localhost:8081`) until someone adds them to that seed file.

Exit check for M0: log in to the Keycloak account console as a test admin user, and confirm
`psql -h localhost -U cce_user -d ccedb -c '\dt'` shows the platform's existing tables (including
`api_permissions`) before writing this service's own migration against the same database.

Locally, `cce-admin-ui` can proxy `/admin/v1/*` straight to `localhost:8085` via the Vite dev proxy.
This service does not call `gateway-service`, so there is no need to run it to develop this service end to end; it is only needed to try gateway-level permissions.

## 2. Backend — `cce-admin-service`

```bash
mvn spring-boot:run
```

Runs migrations (Flyway) on startup against `ccedb` (same database as every other service), serves on
port `8085`.

| Env var | Default | Notes |
|---|---|---|
| `DATABASE_URL` | `jdbc:postgresql://localhost:5432/ccedb` | Same `ccedb` database every other CCE service connects to locally — not a dedicated database |
| `DATABASE_USERNAME` / `DATABASE_PASSWORD` | — | No local-dev default should be used in a shared environment (B-13) |
| `JWT_ISSUER` | — | Must match `gateway-service` for the same realm |
| `JWT_AUDIENCE` | — | Must match `gateway-service` for the same realm |
| `JWT_ROLES_CLAIM_PATH` | `realm_access.roles` | Confirm against the actually-configured realm — see [architecture-overview.md §9.2](architecture-overview.md#92-role-claim-path--confirm-before-keycloak-provisioning) before assuming the default is correct |
| `KEYCLOAK_*` | — | Admin REST API credentials (service-account client) |

> **Use your own database for this branch.** `DATABASE_URL` defaults to the shared demo `ccedb`, and **Flyway migrates whatever it connects to** (V8–V10 drop the old users, menus and roles tables) — for the Keycloak-only branch work on a copy (e.g. `createdb -T ccedb ccedb_kc`) and set `DATABASE_URL=jdbc:postgresql://localhost:5432/ccedb_kc` for the service **and for `mvn test`**.
| `SPRING_PROFILES_ACTIVE` | — | With `prod` the service refuses to start unless `KEYCLOAK_ADMIN_CLIENT_SECRET` is set (Milestone 7); leave it unset locally |

**Who may call what (Milestone 7).** The service decides on the roles **Keycloak holds for the caller** (read on every request by the token's `sub`, in the pocket `JWT_ROLES_CLAIM_PATH` names; `user_roles` before phase 6), so a
person with no console role gets `403` on `/admin/v1/users`, `/roles` and `/menus` even though you call the service
directly and the gateway is bypassed. Only `/me` and `/health` are open to any signed-in, enabled user. In
integration tests make the caller with `testsupport/TestAccounts` (`superAdmin(...)` + `tokenFor(...)`) over the in-memory Keycloak
(`FakeRealm` / `FakeKeycloak` / `FakeIdentityDirectory`): a token's subject is a person's Keycloak id, and a person with no role is roleless. The real Keycloak path is covered by the end-to-end runner (below).

Package layout, build order and testing approach: see
[architecture-overview.md §6 and §8](architecture-overview.md#6-package-layout).

Suggested build order (PRD milestone notes):
1. Scaffold Spring Boot 3 / Java 21 Maven project — Web, Data JPA, Flyway, Postgres driver, OAuth2
   Resource Server, Validation, springdoc.
2. Write `V1__create_admin_service_schema.sql` straight from
   [data-dictionary.md](data-dictionary.md) and `V2__seed.sql` for menus + `SUPER_ADMIN`. Have a
   reviewer diff the columns against the data dictionary.
3. Add a `@RestControllerAdvice` mapping domain exceptions to the error codes table in
   [api-reference.md](api-reference.md#error-codes) early — every later milestone depends on it.
4. Add the JWT re-validation filter/converter that resolves the token's `sub` to a Keycloak user
   (via `IdentityDirectory`) and enforces `enabled` (B-12) — see
   [data-dictionary.md §1.1](data-dictionary.md#11-people--in-keycloak-no-table) for where each piece of a person's data lives.
5. Wrap `keycloak-admin-client` behind a `KeycloakGateway` interface in `client/` so service tests
   can mock it without a running Keycloak.

### First admin (once per environment)

After `python3 -I scripts/setup-realm-attributes.py` has run (so the `cce_system` attribute is declared), create a user in the `cce`
realm in Keycloak, then:

```bash
scripts/bootstrap-admin.sh testadmin@example.com
```

It creates the role `SUPER_ADMIN` if missing (in the pocket `JWT_ROLES_CLAIM_PATH` names: realm roles by default, client roles on the client for `resource_access.<client>.roles`), assigns it to that Keycloak user, **enables** the
Keycloak account, and sets the Keycloak attribute `cce_system=true`, making it a **system account** (read-only in the console — nobody can deactivate or edit it). It only talks to Keycloak: there are no database rows (phase 6; before, it also inserted `users` / `user_roles` rows and needed `PSQL`). Safe to
re-run, which makes it the **recovery tool** too: if that admin is ever disabled out of band, run it again. Env overrides: `KC_URL`, `KC_REALM`,
`KC_ADMIN`, `KC_ADMIN_PASSWORD`, `JWT_ROLES_CLAIM_PATH` (see the script header). The script creates `SUPER_ADMIN` flagged as a console + system role (attributes `cce_console_role`, `cce_system`; roles live in Keycloak since phase 6, there is no roles table to seed). Its `api_permissions` rows come from the Flyway seed, so start the service once as well — at startup it also flags a `SUPER_ADMIN` that exists without the flags. (Flyway V10 drops the old `roles` table; an environment that still has roles in it must run the phase-6 build once first — see the deployment guide.)

## 3. Frontend — `cce-admin-ui`

```bash
npm run dev    # port 3002
```

| Env var | Default | Notes |
|---|---|---|
| `VITE_KEYCLOAK_URL` | `${origin}/auth` | Keycloak base URL |
| `VITE_KEYCLOAK_REALM` | required | Same realm as the service and `cce-insights-ui` |
| `VITE_KEYCLOAK_CLIENT_ID` | `cce-admin-ui` | Own client, separate from `cce-insights-ui` |
| `VITE_API_BASE_URL` | `""` | Prefixed to `/admin/v1/*` |

`VITE_*` values are inlined at build time — each environment needs its own image build, not a
runtime-injected config (unlike some other services in this platform that use `window._env_`
entrypoint injection — this service deliberately does not).

Scripts: `npm run dev`, `build` (`tsc -b` then Vite), `test`, `test:ci`, `lint`.

Suggested build order:
1. Scaffold with Vite's React + TS template; add Tailwind 4, React Router 7, TanStack Query/Table,
   React Hook Form, Zod, `keycloak-js`, MSW.
2. Build `auth/` first (`initAuth()`, `getToken()`, context), then `api/client.ts` with a typed
   `ApiError`, then MSW handlers mirroring [api-reference.md](api-reference.md)'s examples.
3. Every data-fetching hook lives in `hooks/` and wraps exactly one `api/` function. Pages never
   import `api/` directly (F-01–F-06).
4. Diff against the **last-fetched state only** to enable/disable Save on forms — the payload sent
   is always the complete replacement set, never a partial diff (F-11, F-13, F-14).

### Local email for user invitations (needed to see the invitation link)

Creating a user makes **Keycloak** email them a verify-and-set-password link, and your local realm has no
SMTP. Without it every creation succeeds but warns "Invitation email could not be sent".

```bash
scripts/setup-local-mail.sh       # starts Mailpit on the compose network, points realm `cce` SMTP at it
```

Then open **http://localhost:8025**: every email Keycloak sends shows up there with its link. Clicking
it walks through verify-email → set-password, after which the user can log in. Dev only — never run
against a shared realm. Keycloak admin credentials for the service itself: `KEYCLOAK_ADMIN_*` in
`application.yml` (defaults work locally; architecture-overview.md §9.8).

**Real inboxes instead of Mailpit.** Mailpit never delivers outside your machine. To have the invitation land
in a real mailbox, point the realm at a real SMTP server — your credentials stay in your own shell:

```bash
SMTP_HOST=smtp.gmail.com SMTP_PORT=587 SMTP_USER=you@gmail.com SMTP_PASSWORD='app-password' \
SMTP_FROM=you@gmail.com scripts/setup-realm-smtp.sh        # Gmail needs an APP PASSWORD, not your login one
```

From then on every user you create gets a real email, so only use addresses you own while testing. Switch
back with `scripts/setup-local-mail.sh`. Details and other providers are in the script's header.

### Running the gateway locally (needed to try gateway-level permissions)

This service does not call the gateway; saving permissions creates the role in Keycloak, and the gateway re-reads `api_permissions` every 15 s by default (`PERMISSIONS_REFRESH_INTERVAL_MS`, [gateway-service PR #1](https://github.com/rahularakeri1/gateway-service/pull/1)), so no restart is needed. On an older gateway build, restart it to apply a change (calling its own `POST /api/permissions/sync-to-keycloak` by hand also reloads, but it deletes realm roles that have no permission rows).

`gateway-service` is not in the compose stack, and its defaults point at another database and Keycloak.
Build it once (`cd ../gateway-service && ./gradlew bootJar`), then:

```bash
scripts/run-gateway-local.sh      # foreground, :8090, against local ccedb + Keycloak realm `cce`
```

The script also routes `/v1/protocol/**` to the protocol service (Milestone 8), so the Protocols page works
through the gateway as it does in a real environment. Run `cce-protocol-service` on **8091** (8090 is the
gateway), against the same `ccedb`:

```bash
cd ../cce-protocol-service && SERVER_PORT=8091 ./gradlew bootRun
```

`PROTOCOL_SERVICE_URI` overrides where the route points. The script also sets the gateway's `ALLOWED_ORIGINS` to
`http://localhost:3000,http://localhost:3002` (override with the env var): a browser sends `Origin` on every `POST`,
and without the admin UI's `:3002` in that list upload and retire fail with an empty `403` while list and detail
still work. After V5 has run (start this service once), the gateway picks up the new rules within 15 s ([gateway-service PR #1](https://github.com/rahularakeri1/gateway-service/pull/1); on an older build **restart the
gateway**) so `SUPER_ADMIN` can use the protocol calls. Testing upload: `emr-service-protocol.json` is
usually already loaded locally, so upload a **copy with a different `version`** (and only retire that copy:
retiring the real one stops it matching events).

`GATEWAY_URL` (default `http://localhost:8090`) tells this service where to find it. The **first sync
creates every distinct `api_permissions.permission_name` as a realm role** in the local realm
(`COMPLIANCE_READ`, `INSIGHTS_READ`, …) and deletes realm roles that have no rows — expected, but
don't hand-create roles in Keycloak that have no `api_permissions` rows, or the next sync removes them.
Without a running gateway, saving permissions still stores the rows and answers `502
KEYCLOAK_SYNC_FAILED`; start the gateway and use **Re-sync**.

## 4. Running the full loop locally

No optimistic UI anywhere (PRD §2 Out of scope, F-06) — every mutation waits for the server, and
queries are invalidated on success rather than patched client-side. This makes a broken local Keycloak
or gateway-sync stub immediately visible as a stuck "pending" button rather than a UI that looks
correct and isn't.

Integration check (milestone E2E): run scenarios S1–S6 from the PRD §3 against the real local service
— not against MSW — before considering the module done. Unit/integration tests: `DATABASE_URL=jdbc:postgresql://localhost:5432/<your own database> mvn -o test` (stop any service you started on the same port first); the suite uses the in-memory Keycloak fake, so no Keycloak is needed (193 tests).

### End-to-end run (Milestone 11)

`scripts/e2e/run_e2e.py` runs S1–S9, the failure paths and the Q3 claim-path check against the real local stack and
removes everything it creates. Python 3 standard library only; the gateway jar must be built and the stack running
(Keycloak, Postgres, this service, the protocol service on 8091, the insights service on 8093):

```bash
ADMIN=http://localhost:8085 DB_NAME=ccedb GATEWAY_JAR=<path to gateway-service-0.0.1-SNAPSHOT.jar> \
  python3 -I scripts/e2e/run_e2e.py --json /tmp/e2e.json
```

`ADMIN` is the service under test (default `http://localhost:8085`) and `DB_NAME` the database that service uses (default `ccedb`; it is used for the runner's own cleanup and for the throw-away gateways). The runner needs `psql` access through the docker container `cce-local-postgres`. Scenario S6 (gateway sync failure) is retired: this service no longer calls the gateway sync. `--skip-s6` is still accepted and does nothing.

It starts two throw-away gateways on 8190 and 8191, signs in test users through the `cce-admin-ui` client (the
"direct access grants" switch is turned on for the run and restored), and exits non-zero on any failed check. The last
results and findings are in [e2e-report.md](e2e-report.md).

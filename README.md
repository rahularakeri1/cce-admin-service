# cce-admin-service

The backend of the CCE admin console (`cce-admin-ui`). Administrators use it to manage users, roles, which console menus each
role can see, and which API calls each role may make. Users, roles and menus live in Keycloak (realm `cce`); the service changes
them through Keycloak's Admin API, signing in as the service account `cce-admin-service`, and Keycloak sends the invitation and
password-reset emails. In the shared Postgres database `ccedb` the service keeps only two tables: `api_permissions`, the rules
gateway-service enforces (it reloads them on its own timer), and `admin_audit_log`, a record of every change. Spring Boot 4.2.0
(Jackson 3), Java 21, Gradle, port `8085`, base path `/admin/v1`.

## Run it locally

Start the shared local stack (Postgres and Keycloak) from the `deploy-scripts` repository:

```bash
cd deploy-scripts/local && cp .env.example .env && docker compose up -d && ./scripts/setup.sh
```

Then, in this repository:

```bash
python3 -I scripts/setup-realm-attributes.py     # once per realm: user attributes and the cce-profile scope
./gradlew bootRun                                # migrates ccedb, serves http://localhost:8085/admin/v1
scripts/bootstrap-admin.sh testadmin@example.com # once: make an existing Keycloak user the first SUPER_ADMIN
```

Check it with `curl http://localhost:8085/admin/v1/health`. The API is described in
[docs/api-reference.md](docs/api-reference.md).
The full steps (Keycloak clients, the console, local email, the gateway) are in
[docs/developer-setup.md](docs/developer-setup.md).

## Documentation

- [Developer setup](docs/developer-setup.md): run the service, the console and the gateway locally, and the tests.
- [Deployment guide](docs/deployment-guide.md): configuration, Keycloak realm setup and the first deploy to an environment.
- [Architecture overview](docs/architecture-overview.md): what the service is responsible for and how it fits with Keycloak and the gateway.
- [API reference](docs/api-reference.md): every endpoint, its request and response, and the error codes.
- [Flow diagrams](docs/flow-diagrams.md): step-by-step diagrams of the main requests.
- [Data dictionary](docs/data-dictionary.md): the two database tables and the Flyway migrations.

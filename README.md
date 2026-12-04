# cce-admin-service

The backend of the CCE admin console (`cce-admin-ui`). Administrators use it to manage people, roles, which console pages each
role can see, and which API calls each role may make. People, roles and pages live in Keycloak (realm `cce`); the service changes
them through Keycloak's Admin API, signing in as the service account `cce-admin-service`, and Keycloak sends the invitation and
password-reset emails. In the shared Postgres database `ccedb` the service keeps only two tables: `api_permissions`, the rules
gateway-service enforces (it reloads them every 15 s), and `admin_audit_log`, a record of every change. Spring Boot 3.3.5,
Java 21, port `8085`, base path `/admin/v1`.

## Run it locally

Start the shared local stack (Postgres and Keycloak) from the `deploy-scripts` repository:

```bash
cd deploy-scripts/local && cp .env.example .env && docker compose up -d && ./scripts/setup.sh
```

Then, in this repository:

```bash
python3 -I scripts/setup-realm-attributes.py     # once per realm: user attributes and the cce-profile scope
mvn spring-boot:run                              # migrates ccedb, serves http://localhost:8085/admin/v1
scripts/bootstrap-admin.sh testadmin@example.com # once: make an existing Keycloak user the first SUPER_ADMIN
```

Check it with `curl http://localhost:8085/admin/v1/health`. API docs: `http://localhost:8085/swagger-ui.html`.
The full steps (Keycloak clients, the console, local email, the gateway) are in
[docs/developer-setup.md](docs/developer-setup.md).

## Documentation

- [Developer setup](docs/developer-setup.md): run the service, the console and the gateway locally; tests and the end-to-end runner.
- [Deployment guide](docs/deployment-guide.md): configuration, Keycloak realm setup and the first deploy to an environment.
- [Architecture overview](docs/architecture-overview.md): what the service is responsible for and how it fits with Keycloak and the gateway.
- [API reference](docs/api-reference.md): every endpoint, its request and response, and the error codes.
- [Flow diagrams](docs/flow-diagrams.md): step-by-step diagrams of the main requests.
- [Data dictionary](docs/data-dictionary.md): the two database tables and the Flyway migrations.
- [Keycloak: people](docs/design-keycloak-users.md): how people and their attributes are kept in Keycloak.
- [Keycloak: menus and roles](docs/design-keycloak-menus.md): how roles and the pages they show are kept in Keycloak.
- [End-to-end report](docs/e2e-report.md): results of the recorded end-to-end runs.

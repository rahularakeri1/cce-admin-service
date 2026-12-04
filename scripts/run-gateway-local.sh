#!/usr/bin/env bash
# Starts the gateway-service jar (release 2.1.0) against the LOCAL stack (deploy-scripts/local).
# Foreground; Ctrl-C to stop. gateway-service is not part of the compose stack, and its defaults point
# at a different database/Keycloak, hence the overrides below.
#
# gateway-service 2.1.0 differs from the older gateway in ways that matter here:
#  - the database is a JDBC connection (SPRING_DATASOURCE_URL), not R2DBC (DATABASE_URL is no longer read);
#  - roles are read from the claim JWT_ROLES_CLAIM_PATH (default: client roles of cce-gateway). The console assigns
#    REALM roles, so this script points it at realm_access.roles;
#  - the permissions are re-read every PERMISSIONS_REFRESH_INTERVAL (default 5m); this script sets 15s;
#  - the Keycloak role sync is off here (KEYCLOAK_ROLE_SYNC_ENABLED=false): it only manages client roles of cce-gateway;
#  - there is no permission sync endpoint any more.
#
# Usage: scripts/run-gateway-local.sh        (build the jar first: cd ../gateway-service && ./gradlew bootJar)
#   GATEWAY_JAR=...                              a different jar
#   SERVER_PORT=8190                             a different port (default 8090)
#   PROTOCOL_SERVICE_URI=http://localhost:8091   where /v1/protocol/** is forwarded (Milestone 8)
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
JAR="${GATEWAY_JAR:-$HERE/../../gateway-service/build/libs/gateway-service-0.0.1-SNAPSHOT.jar}"
[ -f "$JAR" ] || { echo "Gateway jar not found: $JAR (build it: cd gateway-service && ./gradlew bootJar)" >&2; exit 1; }

export SPRING_DATASOURCE_URL="${SPRING_DATASOURCE_URL:-jdbc:postgresql://localhost:5432/ccedb}"
export DATABASE_USERNAME="${DATABASE_USERNAME:-cce_user}"
export DATABASE_PASSWORD="${DATABASE_PASSWORD:-cce_pass}"
export JWT_ISSUER="${JWT_ISSUER:-http://localhost:8081/realms/cce}"
export JWT_AUDIENCE="${JWT_AUDIENCE:-account}"
export JWT_ROLES_CLAIM_PATH="${JWT_ROLES_CLAIM_PATH:-realm_access.roles}"
export PERMISSIONS_REFRESH_INTERVAL="${PERMISSIONS_REFRESH_INTERVAL:-15s}"
export KEYCLOAK_ROLE_SYNC_ENABLED="${KEYCLOAK_ROLE_SYNC_ENABLED:-false}"
export ADMIN_SERVICE_URI="${ADMIN_SERVICE_URI:-http://localhost:8085}"

# CORS: the gateway only accepts browser requests from ALLOWED_ORIGINS (default http://localhost:3000 plus a
# production host). A browser sends an Origin header on every POST, even through the Vite proxy, so without the
# admin UI's own origin here every upload/retire/POST is refused with an empty 403 BEFORE any permission check
# (GETs still work, because browsers omit Origin on same-origin GETs, which hides the problem). :3002 is cce-admin-ui.
export ALLOWED_ORIGINS="${ALLOWED_ORIGINS:-http://localhost:3000,http://localhost:3002}"

# Protocol management (Milestone 8): the console's Protocols page calls cce-protocol-service THROUGH this
# gateway. The 2.1.0 jar has no routes of its own (each deployment sets them), so both routes are spelled out
# here: /admin/** -> the admin service and /v1/protocol/** -> the protocol service (run it on 8091: 8090 is this gateway).
export PROTOCOL_SERVICE_URI="${PROTOCOL_SERVICE_URI:-http://localhost:8091}"
R=SPRING_CLOUD_GATEWAY_SERVER_WEBFLUX_ROUTES
export "${R}_0_ID=admin-service" "${R}_0_URI=$ADMIN_SERVICE_URI" "${R}_0_PREDICATES_0=Path=/admin/**" "${R}_0_FILTERS_0_NAME=JwtValidationFilter"
export "${R}_1_ID=protocol-service" "${R}_1_URI=$PROTOCOL_SERVICE_URI" "${R}_1_PREDICATES_0=Path=/v1/protocol/**" "${R}_1_FILTERS_0_NAME=JwtValidationFilter"

echo "Starting gateway-service on :${SERVER_PORT:-8090} (db=$SPRING_DATASOURCE_URL, issuer=$JWT_ISSUER, roles from $JWT_ROLES_CLAIM_PATH, refresh every $PERMISSIONS_REFRESH_INTERVAL)"
echo "Routes: /admin/** -> $ADMIN_SERVICE_URI, /v1/protocol/** -> $PROTOCOL_SERVICE_URI; CORS origins: $ALLOWED_ORIGINS"
exec java -jar "$JAR"

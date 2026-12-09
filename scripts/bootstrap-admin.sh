#!/usr/bin/env bash
# Provisions the FIRST SUPER_ADMIN for an environment. Idempotent — safe to re-run. Works only against Keycloak: since
# improve/keycloak-users people and their roles live there and nowhere else (docs/architecture-overview.md §3.1), so there is no database step.
#
#   1. Ensures the Keycloak role SUPER_ADMIN exists, in the pocket JWT_ROLES_CLAIM_PATH names (realm roles, or client roles on the
#      client in resource_access.<client>.roles), flagged as a console role + system role (attributes cce_console_role=true and
#      cce_system=true — the console's roles ARE flagged Keycloak roles, there is no roles table). It is the chicken-and-egg case in
#      architecture-overview.md §8: the first admin must exist before the console can run. A SUPER_ADMIN that already exists
#      without the flags is flagged by the admin service itself at its next start.
#   2. Assigns that role to an EXISTING Keycloak user (create the user in Keycloak first).
#   3. Marks that user a SYSTEM account (Keycloak attribute cce_system=true) — read-only in the console, so no other admin can
#      deactivate, edit or demote it — makes sure the Keycloak account is ENABLED, and writes its menu copy (every menu, as
#      SUPER_ADMIN holds them all) so its token carries the menus before the admin service's next re-sync.
#
# Because of 3 this doubles as the RECOVERY tool: if the bootstrap admin was ever disabled, re-running it restores it.
# Needs the realm attributes from scripts/setup-realm-attributes.py to exist first (Keycloak refuses undeclared attributes).
#
# The seed migration (V2) deliberately does NOT do this: no named admin account lives in a migration.
#
# Usage:  scripts/bootstrap-admin.sh [admin-email]        (default: testadmin@example.com)
# Env:    KC_URL (http://localhost:8081)  KC_REALM (cce)  KC_ADMIN (admin)  KC_ADMIN_PASSWORD (admin)
#         JWT_ROLES_CLAIM_PATH (realm_access.roles)  — use the same value as the admin service and the gateway
set -euo pipefail

EMAIL="${1:-testadmin@example.com}"
KC_URL="${KC_URL:-http://localhost:8081}"
KC_REALM="${KC_REALM:-cce}"
KC_ADMIN="${KC_ADMIN:-admin}"
KC_ADMIN_PASSWORD="${KC_ADMIN_PASSWORD:-admin}"
CLAIM_PATH="${JWT_ROLES_CLAIM_PATH:-realm_access.roles}"
ROLE="SUPER_ADMIN"

json() { python3 -I -c "import sys,json; d=json.load(sys.stdin); $1"; }

TOKEN=$(curl -sf -d "client_id=admin-cli&username=${KC_ADMIN}&password=${KC_ADMIN_PASSWORD}&grant_type=password" \
  "${KC_URL}/realms/master/protocol/openid-connect/token" | json 'print(d["access_token"])')
auth=(-H "Authorization: Bearer ${TOKEN}")
admin_api="${KC_URL}/admin/realms/${KC_REALM}"

# --- which pocket: realm roles, or client roles on one client ---------------------------------
case "$CLAIM_PATH" in
  realm_access.roles)
    roles_api="${admin_api}/roles"
    mapping_api_suffix="role-mappings/realm"
    POCKET="realm roles"
    ;;
  resource_access.*.roles)
    CLIENT_ID="${CLAIM_PATH#resource_access.}"; CLIENT_ID="${CLIENT_ID%.roles}"
    CLIENT_UUID=$(curl -sf "${auth[@]}" --get --data-urlencode "clientId=${CLIENT_ID}" "${admin_api}/clients" | json 'print(d[0]["id"] if d else "")')
    if [ -z "$CLIENT_UUID" ]; then
      echo "ERROR: JWT_ROLES_CLAIM_PATH names client '${CLIENT_ID}', which does not exist in realm ${KC_REALM}." >&2
      exit 1
    fi
    roles_api="${admin_api}/clients/${CLIENT_UUID}/roles"
    mapping_api_suffix="role-mappings/clients/${CLIENT_UUID}"
    POCKET="client roles on ${CLIENT_ID}"
    ;;
  *)
    echo "ERROR: JWT_ROLES_CLAIM_PATH must be realm_access.roles or resource_access.<client>.roles (got '${CLAIM_PATH}')" >&2
    exit 1
    ;;
esac

# --- 1. the role definition ---------------------------------------------------------------------
if curl -sf "${auth[@]}" "${roles_api}/${ROLE}" >/dev/null; then
  echo "Keycloak role ${ROLE} (${POCKET}): already exists"
else
  curl -sf "${auth[@]}" -H 'Content-Type: application/json' \
    -d "{\"name\":\"${ROLE}\",\"description\":\"Super Administrator\",\"attributes\":{\"cce_console_role\":[\"true\"],\"cce_system\":[\"true\"],\"cce_description\":[\"Full access to the admin console and every menu. System role: cannot be renamed or deleted.\"]}}" "${roles_api}"
  echo "Keycloak role ${ROLE} (${POCKET}): created"
fi

# --- 2. find the Keycloak user and assign the role ------------------------------------------------
USER_JSON=$(curl -sf "${auth[@]}" --get --data-urlencode "email=${EMAIL}" --data-urlencode "exact=true" "${admin_api}/users")
USER_ID=$(echo "$USER_JSON" | json 'print(d[0]["id"] if d else "")')
if [ -z "$USER_ID" ]; then
  echo "ERROR: no Keycloak user with email ${EMAIL} in realm ${KC_REALM}. Create it first." >&2
  exit 1
fi
USERNAME=$(echo "$USER_JSON" | json 'print(d[0]["username"])')

ROLE_JSON=$(curl -sf "${auth[@]}" "${roles_api}/${ROLE}")
curl -sf "${auth[@]}" -H 'Content-Type: application/json' -d "[${ROLE_JSON}]" "${admin_api}/users/${USER_ID}/${mapping_api_suffix}"
echo "Keycloak user ${USERNAME}: ${ROLE} assigned (${POCKET})"

# --- 3. system account + enabled + menu copy (read the whole user first: a PUT replaces what it does not mention) ---
# The menu keys, as in the admin service's MenuCatalog.
INSIGHTS_MENUS='["dashboard","facilities","compliance","deviations","patients","events","ingestion"]'
ADMIN_MENUS='["admin-users","admin-roles","admin-protocols"]'
curl -sf "${auth[@]}" "${admin_api}/users/${USER_ID}" \
  | json "a=d.setdefault('attributes',{}); d['enabled']=True; a['cce_system']=['true']; a['cce_insights_menus']=${INSIGHTS_MENUS}; a['cce_admin_menus']=${ADMIN_MENUS}; print(json.dumps(d))" \
  | curl -sf -X PUT "${auth[@]}" -H 'Content-Type: application/json' -d @- "${admin_api}/users/${USER_ID}"
echo "Keycloak user ${USERNAME}: enabled, system account (cce_system=true), every menu"

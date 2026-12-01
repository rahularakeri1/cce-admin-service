#!/usr/bin/env python3
"""
One-time copy of what only the admin service's own tables knew into Keycloak, so those tables can be dropped
(docs/design-keycloak-users.md §8). Idempotent: safe to re-run; it only writes what differs.

For each row of the old  users  table it finds the Keycloak user with the same username and sets, as Keycloak attributes:
    facility_scope = users.facility_scope      (when set)
    cce_system     = "true"                    (when users.is_system)
It does NOT touch roles: the console already created every role assignment in Keycloak when it was made. Instead it REPORTS where the old
user_roles table and Keycloak's roles disagree, because after the switch Keycloak is the truth and a difference changes someone's access.

Run this BEFORE scripts/sql/drop-users-tables.sql, and after scripts/setup-realm-attributes.py (Keycloak refuses undeclared attributes).

Usage:   python3 -I scripts/migrate-users-to-keycloak.py [--dry-run]
Env:     KC (default http://localhost:8081)  REALM (cce)  KC_ADMIN (admin)  KC_ADMIN_PASSWORD (admin)
         JWT_ROLES_CLAIM_PATH (realm_access.roles | resource_access.<client>.roles) - same value as the admin service
         PSQL - command that runs psql against the admin service's database. Default (local docker stack):
                docker exec -i cce-local-postgres psql -U cce_user -d ccedb
Exit code: 0 when every old user was matched and no role differences were found, 1 otherwise (so a pipeline can stop before the drop).
"""
import json, os, shlex, subprocess, sys, urllib.error, urllib.parse, urllib.request

KC = os.environ.get("KC", "http://localhost:8081").rstrip("/")
REALM = os.environ.get("REALM", "cce")
CLAIM_PATH = os.environ.get("JWT_ROLES_CLAIM_PATH", "realm_access.roles")
PSQL = os.environ.get("PSQL", "docker exec -i cce-local-postgres psql -U cce_user -d ccedb")
DRY = "--dry-run" in sys.argv

QUERY = """
select coalesce(json_agg(row_to_json(t)), '[]'::json) from (
  select u.username, u.email, u.facility_scope, u.is_system,
         coalesce((select json_agg(r.name order by r.name) from user_roles ur join roles r on r.id = ur.role_id where ur.user_id = u.id), '[]'::json) as roles
  from users u order by u.username) t
"""


def call(method, path, body=None, form=None, token=None):
    url = path if path.startswith("http") else f"{KC}/admin/realms/{REALM}{path}"
    data, headers = None, {}
    if token:
        headers["Authorization"] = "Bearer " + token
    if form is not None:
        data = urllib.parse.urlencode(form).encode()
        headers["Content-Type"] = "application/x-www-form-urlencoded"
    elif body is not None:
        data = json.dumps(body).encode()
        headers["Content-Type"] = "application/json"
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            raw = r.read().decode()
            return r.status, (json.loads(raw) if raw and raw[0] in "{[" else raw)
    except urllib.error.HTTPError as e:
        raw = e.read().decode()
        try:
            return e.code, json.loads(raw)
        except Exception:
            return e.code, raw


def psql_json(query):
    out = subprocess.run(shlex.split(PSQL) + ["-v", "ON_ERROR_STOP=1", "-At", "-c", query], capture_output=True, text=True)
    if out.returncode != 0:
        sys.exit(f"Could not read the admin service database: {out.stderr.strip() or out.stdout.strip()}")
    return json.loads(out.stdout.strip())


def keycloak_roles_of(user_id, token, client_uuid):
    path = f"/users/{user_id}/role-mappings/realm" if client_uuid is None else f"/users/{user_id}/role-mappings/clients/{client_uuid}"
    s, b = call("GET", path, token=token)
    assert s == 200, b
    return {r["name"] for r in b}


def main():
    s, b = call("POST", f"{KC}/realms/master/protocol/openid-connect/token",
                form={"client_id": "admin-cli", "username": os.environ.get("KC_ADMIN", "admin"),
                      "password": os.environ.get("KC_ADMIN_PASSWORD", "admin"), "grant_type": "password"})
    if s != 200:
        sys.exit(f"Could not log in to Keycloak as admin: {s} {b}")
    t = b["access_token"]

    client_uuid = None
    if CLAIM_PATH.startswith("resource_access.") and CLAIM_PATH.endswith(".roles"):
        client_id = CLAIM_PATH[len("resource_access."):-len(".roles")]
        s, found = call("GET", f"/clients?clientId={urllib.parse.quote(client_id)}", token=t)
        if not found:
            sys.exit(f"JWT_ROLES_CLAIM_PATH names client '{client_id}', which does not exist in realm {REALM}")
        client_uuid = found[0]["id"]
    elif CLAIM_PATH != "realm_access.roles":
        sys.exit(f"JWT_ROLES_CLAIM_PATH must be realm_access.roles or resource_access.<client>.roles (got '{CLAIM_PATH}')")

    rows = psql_json(QUERY)
    managed_roles = set(psql_json("select coalesce(json_agg(name), '[]'::json) from roles"))   # roles the console manages
    s, kc_users = call("GET", "/users?max=10000", token=t)
    assert s == 200, kc_users
    by_name = {u["username"].lower(): u for u in kc_users}

    unmatched, changed, unchanged, drift = [], [], [], []
    for row in rows:
        user = by_name.get(row["username"].lower())
        if user is None:
            unmatched.append(row["username"])
            continue
        s, full = call("GET", f"/users/{user['id']}", token=t)
        assert s == 200, full
        attrs = full.get("attributes") or {}
        want = {}
        if row["facility_scope"]:
            want["facility_scope"] = [row["facility_scope"]]
        if row["is_system"]:
            want["cce_system"] = ["true"]
        diff = {k: v for k, v in want.items() if attrs.get(k) != v}
        if diff:
            if not DRY:
                full["attributes"] = {**attrs, **diff}
                s, b = call("PUT", f"/users/{user['id']}", body=full, token=t)
                if s != 204:
                    sys.exit(f"Keycloak refused the attributes for {row['username']}: {s} {b}\n"
                             "Did you run scripts/setup-realm-attributes.py?")
            changed.append(f"{row['username']}: {', '.join(f'{k}={v[0]}' for k, v in diff.items())}")
        else:
            unchanged.append(row["username"])

        have = {r for r in keycloak_roles_of(user["id"], t, client_uuid) if r in managed_roles}
        old = set(row["roles"])
        if have != old:
            drift.append(f"{row['username']}: old table {sorted(old)}, Keycloak {sorted(have)}")

    verb = "would set" if DRY else "set"
    print(f"{len(rows)} users in the old table; {len(kc_users)} in Keycloak realm {REALM}")
    print(f"attributes {verb} for {len(changed)}, already correct for {len(unchanged)}")
    for line in changed:
        print(f"  {line}")
    if unmatched:
        print(f"NOT FOUND in Keycloak ({len(unmatched)}) - their facility scope / system flag cannot be copied:")
        for name in unmatched:
            print(f"  {name}")
    if drift:
        print(f"ROLE DIFFERENCES ({len(drift)}) - Keycloak is the truth after the switch; fix in Keycloak or the console first:")
        for line in drift:
            print(f"  {line}")
    only_kc = len(kc_users) - len(rows) + len(unmatched)
    if only_kc > 0:
        print(f"{only_kc} Keycloak user(s) have no row in the old table; they simply appear in the console without a facility scope")
    if DRY:
        print("dry run: nothing was written")
    sys.exit(1 if unmatched or drift else 0)


if __name__ == "__main__":
    main()

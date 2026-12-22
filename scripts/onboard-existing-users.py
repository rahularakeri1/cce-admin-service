#!/usr/bin/env python3
"""
Onboards the people who already use the Insights console into a starter console role, INSIGHTS_VIEWER, so they keep their sidebar
when the Insights menus mapper goes live (docs/deployment-guide.md, Onboarding existing Insights users).

Why: the Insights console draws its sidebar from the menus claim in the login token. An existing user holds only a gateway role
(for example INSIGHTS_READ) and has no console role, so no group and no menus: their token would carry no menus claim.

INSIGHTS_VIEWER: the 7 Insights menus (no admin console tab) and the gateway rule  GET /v1/insights/**. It is ADDITIVE: users keep the
gateway roles they hold, so their data access does not change. It never gives SUPER_ADMIN (that role includes the Users and Roles tabs
and every /admin/v1/** call: use bootstrap-admin.sh for the named admins).

Who is picked: an enabled user who holds --source-role (default INSIGHTS_READ) and no gateway role other than INSIGHTS_READ and
COMPLIANCE_READ. Anyone with another role (an emitter, a test suite, an adapter) is a system account and is skipped; so is a user who
already holds a console role. --include / --exclude (comma-separated usernames) override this.

  (no flag)  Read-only: prints each user, their roles and what would happen.
  --apply    Makes the changes THROUGH THE ADMIN SERVICE (role, group, audit rows and rule are made the normal way):
             1. POST /roles  INSIGHTS_VIEWER (if missing)      2. PUT /roles/:id/menus   the 7 Insights menus
             3. PUT /roles/:id/permissions  GET /v1/insights/** (other rules kept)
             4. PUT /users/:id/roles  for each picked user (console roles they already hold are kept)
             Safe to re-run: what is already in place is skipped.

Usage:   python3 -I scripts/onboard-existing-users.py [--apply] [--role NAME] [--source-role NAME] [--include a,b] [--exclude c,d]
Env:     KC (default http://localhost:8081)  REALM (cce)  KC_ADMIN (admin)  KC_ADMIN_PASSWORD (admin)  [master realm login, to READ users]
         JWT_ROLES_CLAIM_PATH (realm_access.roles)  — where roles live, the same value as the admin service and the gateway
         For --apply:  ADMIN_API (http://localhost:8085/admin/v1)  and a SUPER_ADMIN access token in ADMIN_TOKEN, or
                       ADMIN_USER + ADMIN_PASSWORD + TOKEN_CLIENT (a client of the realm that allows password login)
"""
import argparse, json, os, sys, urllib.error, urllib.parse, urllib.request

KC = os.environ.get("KC", "http://localhost:8081").rstrip("/")
REALM = os.environ.get("REALM", "cce")
CLAIM_PATH = os.environ.get("JWT_ROLES_CLAIM_PATH", "realm_access.roles")
API = os.environ.get("ADMIN_API", "http://localhost:8085/admin/v1").rstrip("/")
LIMIT = 1000
INSIGHTS_MENUS = ["dashboard", "facilities", "compliance", "deviations", "patients", "events", "ingestion"]
PEOPLE_ROLES = {"INSIGHTS_READ", "COMPLIANCE_READ"}   # roles a person may hold without being a system account
RULE = {"httpMethod": "GET", "uriPattern": "/v1/insights/**", "description": "Read Insights data", "category": "INSIGHTS"}


def http(method, url, body=None, form=None, token=None):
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


def kc(path, token):
    s, b = http("GET", f"{KC}/admin/realms/{REALM}{path}", token=token)
    assert s == 200, (path, s, b)
    return b


def keycloak_token():
    s, b = http("POST", f"{KC}/realms/master/protocol/openid-connect/token",
                form={"client_id": "admin-cli", "username": os.environ.get("KC_ADMIN", "admin"),
                      "password": os.environ.get("KC_ADMIN_PASSWORD", "admin"), "grant_type": "password"})
    if s != 200:
        sys.exit(f"Could not log in to Keycloak as admin: {s} {b}")
    return b["access_token"]


def admin_api_token():
    if os.environ.get("ADMIN_TOKEN"):
        return os.environ["ADMIN_TOKEN"]
    if os.environ.get("ADMIN_USER") and os.environ.get("TOKEN_CLIENT"):
        s, b = http("POST", f"{KC}/realms/{REALM}/protocol/openid-connect/token",
                    form={"client_id": os.environ["TOKEN_CLIENT"], "grant_type": "password", "scope": "openid",
                          "username": os.environ["ADMIN_USER"], "password": os.environ.get("ADMIN_PASSWORD", "")})
        if s != 200:
            sys.exit(f"Could not get a SUPER_ADMIN token for {os.environ['ADMIN_USER']}: {s} {b}")
        return b["access_token"]
    sys.exit("--apply needs a SUPER_ADMIN access token: set ADMIN_TOKEN, or ADMIN_USER + ADMIN_PASSWORD + TOKEN_CLIENT")


def role_names_of(user_id, t, scope):
    return sorted(r["name"] for r in kc(f"/users/{user_id}/role-mappings/{scope}", t) if not r["name"].startswith("default-roles"))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--apply", action="store_true")
    ap.add_argument("--role", default="INSIGHTS_VIEWER")
    ap.add_argument("--source-role", default="INSIGHTS_READ")
    ap.add_argument("--include", default="")
    ap.add_argument("--exclude", default="")
    a = ap.parse_args()
    include = {u for u in a.include.split(",") if u}
    exclude = {u for u in a.exclude.split(",") if u}

    t = keycloak_token()
    if CLAIM_PATH == "realm_access.roles":
        scope, roles_api = "realm", "/roles"
    elif CLAIM_PATH.startswith("resource_access.") and CLAIM_PATH.endswith(".roles"):
        client_id = CLAIM_PATH[len("resource_access."):-len(".roles")]
        found = kc("/clients?" + urllib.parse.urlencode({"clientId": client_id}), t)
        if not found:
            sys.exit(f"JWT_ROLES_CLAIM_PATH names client '{client_id}', which does not exist in realm {REALM}")
        scope, roles_api = f"clients/{found[0]['id']}", f"/clients/{found[0]['id']}/roles"
    else:
        sys.exit(f"JWT_ROLES_CLAIM_PATH must be realm_access.roles or resource_access.<client>.roles (got '{CLAIM_PATH}')")

    console = {r["name"] for r in kc(f"{roles_api}?briefRepresentation=false&max={LIMIT}", t)
               if (r.get("attributes") or {}).get("cce_console_role") == ["true"]}
    picked, rows = [], []
    for u in sorted(kc(f"/users?briefRepresentation=true&max={LIMIT}", t), key=lambda x: x["username"]):
        name = u["username"]
        if name.startswith("service-account-"):
            continue
        # effective roles (direct and through groups), without Keycloak's own
        roles = sorted(r["name"] for r in kc(f"/users/{u['id']}/role-mappings/{scope}/composite", t) if not r["name"].startswith("default-roles")
                       and r["name"] not in ("offline_access", "uma_authorization"))
        held_console = [r for r in roles if r in console]
        gateway = [r for r in roles if r not in console]
        if name in exclude:
            decision = "skip: excluded"
        elif held_console and name not in include:
            decision = "skip: already holds a console role"
        elif not u.get("enabled", True) and name not in include:
            decision = "skip: disabled"
        elif name in include:
            decision = f"add to {a.role} (included)"; picked.append(u)
        elif a.source_role not in gateway:
            decision = f"skip: does not hold {a.source_role}"
        elif any(r not in PEOPLE_ROLES for r in gateway):
            other = [r for r in gateway if r not in PEOPLE_ROLES]
            decision = f"skip: system account ({', '.join(other)})"
        else:
            decision = f"add to {a.role}"; picked.append(u)
        shown = (", ".join(gateway) + (" (console: " + ", ".join(held_console) + ")" if held_console else "")).strip()
        rows.append((name, shown or "-", decision))

    w1 = max([len(r[0]) for r in rows] + [4]); w2 = max([len(r[1]) for r in rows] + [13])
    print(f"{'user':<{w1}}  {'roles':<{w2}}  decision")
    for r in rows:
        print(f"{r[0]:<{w1}}  {r[1]:<{w2}}  {r[2]}")
    print(f"\n{len(picked)} user(s) to add to {a.role}; {len(rows) - len(picked)} skipped.")
    if not a.apply:
        print("Read-only. Re-run with --apply (and ADMIN_TOKEN) to make the changes through the admin service.")
        return

    at = admin_api_token()
    s, roles = http("GET", f"{API}/roles", token=at)
    if s != 200:
        sys.exit(f"The admin service refused GET /roles: {s} {roles}")
    by_name = {r["name"]: r for r in roles["data"]}
    if a.role in by_name:
        role = by_name[a.role]
        print(f"role {a.role}: already exists")
    else:
        s, b = http("POST", f"{API}/roles", token=at, body={"name": a.role, "displayName": "Insights viewer",
                    "description": "Sees every Insights menu. No admin console access."})
        if s != 201:
            sys.exit(f"Could not create role {a.role}: {s} {b}")
        role = b["data"]
        by_name[a.role] = role
        print(f"role {a.role}: created")
    rid = role["id"]
    s, b = http("PUT", f"{API}/roles/{rid}/menus", token=at, body={"menuKeys": INSIGHTS_MENUS})
    assert s == 200, b
    print(f"role {a.role}: menus set ({len(INSIGHTS_MENUS)} Insights menus)")
    s, b = http("GET", f"{API}/roles/{rid}/permissions", token=at)
    assert s == 200, b
    rules = b["data"]["permissions"]
    if any(r["httpMethod"] == RULE["httpMethod"] and r["uriPattern"] == RULE["uriPattern"] for r in rules):
        print(f"role {a.role}: rule {RULE['httpMethod']} {RULE['uriPattern']} already there")
    else:
        keep = [{k: r.get(k) for k in ("httpMethod", "uriPattern", "description", "category")} for r in rules]
        s, b = http("PUT", f"{API}/roles/{rid}/permissions", token=at, body={"permissions": keep + [RULE]})
        assert s == 200, b
        print(f"role {a.role}: rule {RULE['httpMethod']} {RULE['uriPattern']} added")

    for u in picked:
        name = u["username"]
        s, found = http("GET", f"{API}/users?" + urllib.parse.urlencode({"q": name, "pageSize": 100}), token=at)
        assert s == 200, found
        mine = next((x for x in found["data"] if x["username"] == name), None)
        if mine is None:
            print(f"user {name}: not found through the admin service (skipped)")
            continue
        held = [r for r in mine.get("roles", [])]
        if a.role in held:
            print(f"user {name}: already in {a.role}")
            continue
        ids = [by_name[r]["id"] for r in held if r in by_name] + [rid]
        s, b = http("PUT", f"{API}/users/{mine['id']}/roles", token=at, body={"roleIds": ids})
        if s != 200:
            print(f"user {name}: FAILED {s} {b}")
            continue
        print(f"user {name}: added to {a.role}")
    print("done")


if __name__ == "__main__":
    main()

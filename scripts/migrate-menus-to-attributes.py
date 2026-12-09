#!/usr/bin/env python3
"""
Moves menus from client roles to role attributes, for an environment where an earlier release kept each menu as a client role
menu-<key> on cce-insights-ui / cce-admin-ui and console roles contained them (docs/deployment-guide.md, Moving menus from client
roles to attributes). Run it in the order the deployment guide gives.

  (no flag)   For every console role (cce_console_role=true) that has no cce_menus attribute yet, writes the keys of the menu roles it
              contains into cce_menus. Removes nothing; prints each role and its keys; safe to re-run (roles that already have
              cce_menus are skipped). Run it BEFORE deploying the admin service that reads cce_menus.
  --cleanup   Deletes the menu-<key> client roles from both console clients, which also removes them from every console role. Run it
              AFTER both consoles read the new claims.

Usage:   python3 -I scripts/migrate-menus-to-attributes.py [--cleanup]
Env:     KC (default http://localhost:8081)  REALM (cce)  KC_ADMIN (admin)  KC_ADMIN_PASSWORD (admin)  [master realm login]
         JWT_ROLES_CLAIM_PATH (realm_access.roles)  — where console roles live, the same value as the admin service
         INSIGHTS_MENU_CLIENT (cce-insights-ui)  ADMIN_MENU_CLIENT (cce-admin-ui)  — the clients that hold the old menu roles
"""
import json, os, sys, urllib.error, urllib.parse, urllib.request

KC = os.environ.get("KC", "http://localhost:8081").rstrip("/")
REALM = os.environ.get("REALM", "cce")
CLAIM_PATH = os.environ.get("JWT_ROLES_CLAIM_PATH", "realm_access.roles")
MENU_CLIENTS = [os.environ.get("INSIGHTS_MENU_CLIENT", "cce-insights-ui"), os.environ.get("ADMIN_MENU_CLIENT", "cce-admin-ui")]
PREFIX = "menu-"
# Catalog order, as in the admin service's MenuCatalog; a key not listed here is dropped.
CATALOG = ["dashboard", "facilities", "compliance", "deviations", "patients", "events", "ingestion",
           "admin-users", "admin-roles", "admin-protocols"]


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
        with urllib.request.urlopen(req, timeout=30) as r:
            raw = r.read().decode()
            return r.status, (json.loads(raw) if raw and raw[0] in "{[" else raw)
    except urllib.error.HTTPError as e:
        raw = e.read().decode()
        try:
            return e.code, json.loads(raw)
        except Exception:
            return e.code, raw


def client_uuid(client_id, t):
    s, found = call("GET", "/clients?" + urllib.parse.urlencode({"clientId": client_id}), token=t)
    assert s == 200, found
    return found[0]["id"] if found else None


def roles_path(t):
    if CLAIM_PATH == "realm_access.roles":
        return "/roles"
    if CLAIM_PATH.startswith("resource_access.") and CLAIM_PATH.endswith(".roles"):
        client = CLAIM_PATH[len("resource_access."):-len(".roles")]
        uuid = client_uuid(client, t)
        if not uuid:
            sys.exit(f"JWT_ROLES_CLAIM_PATH names client '{client}', which does not exist in realm {REALM}")
        return f"/clients/{uuid}/roles"
    sys.exit(f"JWT_ROLES_CLAIM_PATH must be realm_access.roles or resource_access.<client>.roles (got '{CLAIM_PATH}')")


def migrate(t):
    rp = roles_path(t)
    menu_clients = {c: client_uuid(c, t) for c in MENU_CLIENTS}
    s, roles = call("GET", f"{rp}?briefRepresentation=false&first=0&max=1000", token=t)
    assert s == 200, roles
    for role in sorted(roles, key=lambda r: r["name"]):
        attrs = role.get("attributes") or {}
        if attrs.get("cce_console_role") != ["true"]:
            continue
        name = role["name"]
        if attrs.get("cce_menus"):
            print(f"{name}: already has cce_menus {attrs['cce_menus']} (skipped)")
            continue
        held = set()
        for client, uuid in menu_clients.items():
            if not uuid:
                continue
            s, composites = call("GET", f"{rp}/{urllib.parse.quote(name)}/composites/clients/{uuid}", token=t)
            assert s == 200, composites
            held |= {c["name"][len(PREFIX):] for c in composites if c["name"].startswith(PREFIX)}
        keys = [k for k in CATALOG if k in held]
        if not keys:
            print(f"{name}: holds no menu roles (nothing to write)")
            continue
        role["attributes"] = {**attrs, "cce_menus": keys}
        s, b = call("PUT", f"{rp}/{urllib.parse.quote(name)}", body=role, token=t)
        assert s == 204, b
        print(f"{name}: cce_menus = {keys}")


def cleanup(t):
    for client in MENU_CLIENTS:
        uuid = client_uuid(client, t)
        if not uuid:
            print(f"client {client}: not found in realm {REALM} (skipped)")
            continue
        s, roles = call("GET", f"/clients/{uuid}/roles?first=0&max=1000", token=t)
        assert s == 200, roles
        menu_roles = sorted(r["name"] for r in roles if r["name"].startswith(PREFIX))
        for name in menu_roles:
            s, b = call("DELETE", f"/clients/{uuid}/roles/{urllib.parse.quote(name)}", token=t)
            assert s == 204, b
        print(f"client {client}: deleted {menu_roles or 'nothing (no menu roles)'}")


def main():
    s, b = call("POST", f"{KC}/realms/master/protocol/openid-connect/token",
                form={"client_id": "admin-cli", "username": os.environ.get("KC_ADMIN", "admin"),
                      "password": os.environ.get("KC_ADMIN_PASSWORD", "admin"), "grant_type": "password"})
    if s != 200:
        sys.exit(f"Could not log in to Keycloak as admin: {s} {b}")
    t = b["access_token"]
    if sys.argv[1:] == ["--cleanup"]:
        cleanup(t)
    elif not sys.argv[1:]:
        migrate(t)
    else:
        sys.exit("Usage: migrate-menus-to-attributes.py [--cleanup]")
    print("done")


if __name__ == "__main__":
    main()

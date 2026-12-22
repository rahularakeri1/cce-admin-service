#!/usr/bin/env python3
"""
Moves menus from role attributes plus user copies to groups, for an environment where an earlier release kept each role's menus in
the role attribute cce_menus and copied them onto every user (cce_insights_menus / cce_admin_menus as user attributes), kept right
by a sync job (docs/deployment-guide.md, Moving menus from user copies to groups). Run it in the order the guide gives.

  (no flag)   For every console role (cce_console_role=true): makes the group of the same name, maps the role onto it, copies the
              role's cce_menus into the group's two menu attributes (split by console), and adds every user who holds the role
              directly to the group. Removes nothing. Prints each change. Safe to re-run: what is already in place is skipped.
  --cleanup   After the new admin service runs and a few tokens were checked: removes each user's direct console role (the group gives
              it), each user's two menu attributes, and cce_menus from the roles. Refuses to remove a role from a user who is not in
              the role's group. After this, going back needs a backup.
  --dry-run   With either of the above: prints what would be done and changes nothing.

Usage:   python3 -I scripts/migrate-menus-to-groups.py [--dry-run] [--cleanup]
Env:     KC (default http://localhost:8081)  REALM (cce)  KC_ADMIN (admin)  KC_ADMIN_PASSWORD (admin)  [master realm login]
         JWT_ROLES_CLAIM_PATH (realm_access.roles)  — where console roles live, the same value as the admin service
Needs a Keycloak admin (master realm) login. Back up the realm's roles, groups and users first.
"""
import json, os, sys, urllib.error, urllib.parse, urllib.request

KC = os.environ.get("KC", "http://localhost:8081").rstrip("/")
REALM = os.environ.get("REALM", "cce")
CLAIM_PATH = os.environ.get("JWT_ROLES_CLAIM_PATH", "realm_access.roles")
DRY = "--dry-run" in sys.argv
CLEANUP = "--cleanup" in sys.argv
LIMIT = 1000
# As in the admin service's MenuCatalog: the keys of each console; a key not listed is dropped.
INSIGHTS = ["dashboard", "facilities", "compliance", "deviations", "patients", "events", "ingestion"]
ADMIN = ["admin-users", "admin-roles", "admin-protocols"]
ATTR_INSIGHTS, ATTR_ADMIN, ATTR_ROLE_MENUS = "cce_insights_menus", "cce_admin_menus", "cce_menus"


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


def do(label, fn):
    """Runs a change unless this is a dry run; always prints it."""
    print(("[dry-run] would " if DRY else "") + label)
    if not DRY:
        fn()


def main():
    s, b = call("POST", f"{KC}/realms/master/protocol/openid-connect/token",
                form={"client_id": "admin-cli", "username": os.environ.get("KC_ADMIN", "admin"),
                      "password": os.environ.get("KC_ADMIN_PASSWORD", "admin"), "grant_type": "password"})
    if s != 200:
        sys.exit(f"Could not log in to Keycloak as admin: {s} {b}")
    t = b["access_token"]

    # where the console roles live
    if CLAIM_PATH == "realm_access.roles":
        roles_api, role_scope = "/roles", "realm"
    elif CLAIM_PATH.startswith("resource_access.") and CLAIM_PATH.endswith(".roles"):
        client_id = CLAIM_PATH[len("resource_access."):-len(".roles")]
        s, found = call("GET", "/clients?" + urllib.parse.urlencode({"clientId": client_id}), token=t)
        if s != 200 or not found:
            sys.exit(f"JWT_ROLES_CLAIM_PATH names client '{client_id}', which does not exist in realm {REALM}")
        cu = found[0]["id"]
        roles_api, role_scope = f"/clients/{cu}/roles", f"clients/{cu}"
    else:
        sys.exit(f"JWT_ROLES_CLAIM_PATH must be realm_access.roles or resource_access.<client>.roles (got '{CLAIM_PATH}')")

    s, roles = call("GET", f"{roles_api}?briefRepresentation=false&max={LIMIT}", token=t)
    assert s == 200, roles
    console = [r for r in roles if (r.get("attributes") or {}).get("cce_console_role") == ["true"]]
    print(f"{len(console)} console role(s) in {CLAIM_PATH}: {sorted(r['name'] for r in console)}")
    s, groups = call("GET", f"/groups?briefRepresentation=false&max={LIMIT}", token=t)
    assert s == 200, groups
    by_name = {g["name"]: g for g in groups}

    for role in sorted(console, key=lambda r: r["name"]):
        name = role["name"]
        print(f"--- {name}")
        group = by_name.get(name)
        if CLEANUP:
            if group is None:
                sys.exit(f"cleanup refused: role {name} has no group. Run without --cleanup first.")
            cleanup_role(t, role, group, roles_api, role_scope)
            continue

        menus = (role.get("attributes") or {}).get(ATTR_ROLE_MENUS, [])
        wanted = {ATTR_INSIGHTS: [k for k in INSIGHTS if k in menus], ATTR_ADMIN: [k for k in ADMIN if k in menus]}
        # 1. the group
        if group is None:
            def make(name=name, wanted=wanted):
                s, b = call("POST", "/groups", token=t, body={"name": name, "attributes": {k: v for k, v in wanted.items() if v}})
                assert s == 201, b
            do(f"create group {name} with menus {wanted}", make)
            if DRY:
                group = {"id": None, "name": name, "attributes": {}}
            else:
                s, found = call("GET", "/groups?" + urllib.parse.urlencode({"search": name, "exact": "true"}), token=t)
                group = next(g for g in found if g["name"] == name)
        else:
            have = group.get("attributes") or {}
            differs = {k: v for k, v in wanted.items() if v and have.get(k) != v}
            if differs and menus:
                def setattrs(group=group, differs=differs):
                    attrs = dict(group.get("attributes") or {})
                    attrs.update(differs)
                    group["attributes"] = attrs
                    s, b = call("PUT", f"/groups/{group['id']}", token=t, body=group)
                    assert s == 204, b
                do(f"set menus {differs} on group {name}", setattrs)
            else:
                print(f"group {name}: menus already in place")
        # 2. the role on the group
        if group["id"] is not None:
            s, mapped = call("GET", f"/groups/{group['id']}/role-mappings/{role_scope}", token=t)
            if not any(m["name"] == name for m in (mapped or [])):
                do(f"map role {name} onto group {name}", lambda g=group, r=role: call("POST", f"/groups/{g['id']}/role-mappings/{role_scope}", token=t, body=[r]))
            else:
                print(f"group {name}: role already mapped")
        else:
            print(f"[dry-run] would map role {name} onto group {name}")
        # 3. the direct holders join the group (they keep the direct role until --cleanup)
        s, holders = call("GET", f"{roles_api}/{urllib.parse.quote(name)}/users?max={LIMIT}", token=t)
        assert s == 200, holders
        members = set()
        if group["id"] is not None:
            s, ms = call("GET", f"/groups/{group['id']}/members?max={LIMIT}", token=t)
            members = {m["id"] for m in ms}
        for u in holders:
            if u["id"] in members:
                continue
            do(f"add {u['username']} to group {name}", lambda u=u, g=group: call("PUT", f"/users/{u['id']}/groups/{g['id']}", token=t))
        if not holders:
            print(f"role {name}: no direct holders")

    if CLEANUP:
        cleanup_user_attributes(t)
    print("done" + (" (dry run, nothing changed)" if DRY else ""))


def cleanup_role(t, role, group, roles_api, role_scope):
    name = role["name"]
    s, holders = call("GET", f"{roles_api}/{urllib.parse.quote(name)}/users?max={LIMIT}", token=t)
    assert s == 200, holders
    s, ms = call("GET", f"/groups/{group['id']}/members?max={LIMIT}", token=t)
    members = {m["id"] for m in ms}
    for u in holders:
        if u["id"] not in members:
            sys.exit(f"cleanup refused: {u['username']} holds {name} directly but is not in its group. Run without --cleanup first.")
        do(f"remove the direct role {name} from {u['username']} (the group gives it)",
           lambda u=u, r=role: call("DELETE", f"/users/{u['id']}/role-mappings/{role_scope}", token=t, body=[r]))
    attrs = dict(role.get("attributes") or {})
    if ATTR_ROLE_MENUS in attrs:
        attrs.pop(ATTR_ROLE_MENUS)
        body = dict(role)
        body["attributes"] = attrs
        put = f"{roles_api}/{urllib.parse.quote(name)}"
        do(f"remove {ATTR_ROLE_MENUS} from role {name}", lambda: call("PUT", put, token=t, body=body))


def cleanup_user_attributes(t):
    s, users = call("GET", f"/users?briefRepresentation=false&max={LIMIT}", token=t)
    assert s == 200, users
    n = 0
    for u in users:
        attrs = dict(u.get("attributes") or {})
        gone = [a for a in (ATTR_INSIGHTS, ATTR_ADMIN) if a in attrs]
        if not gone:
            continue
        for a in gone:
            attrs.pop(a)
        u["attributes"] = attrs
        do(f"remove {gone} from user {u['username']}", lambda u=u: call("PUT", f"/users/{u['id']}", token=t, body=u))
        n += 1
    print(f"user menu copies removed from {n} user(s)")


if __name__ == "__main__":
    main()

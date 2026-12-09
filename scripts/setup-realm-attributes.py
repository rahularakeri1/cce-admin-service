#!/usr/bin/env python3
"""
Sets up the Keycloak realm for improve/keycloak-users (docs/deployment-guide.md, Keycloak realm setup). Idempotent: safe to re-run.

  1. User profile: declares the admin-only attributes  facility_scope, cce_system, cce_invite_sent_at, cce_reset_sent_at, and the
     multi-valued menu copies  cce_insights_menus, cce_admin_menus  (Keycloak 24+ refuses attributes that are not declared).
     cce_system only accepts the values true and false.
  2. Client scope  cce-profile  with User Attribute mappers (multivalued), each into the access-token claim of the same name:
     facility_scope, cce_insights_menus, cce_admin_menus. The consoles draw their menus from the two menu claims.
  3. Adds that scope as a DEFAULT scope of the clients  cce-insights-ui  and  cce-admin-ui, so every access token they get carries
     the claims.

Usage:   python3 -I scripts/setup-realm-attributes.py
Env:     KC (default http://localhost:8081)  REALM (cce)  KC_ADMIN (admin)  KC_ADMIN_PASSWORD (admin)  [master realm login]
Needs a Keycloak admin (master realm) login: this is a one-time, per-environment setup, not something the service does at runtime.
"""
import json, os, sys, urllib.error, urllib.parse, urllib.request

KC = os.environ.get("KC", "http://localhost:8081").rstrip("/")
REALM = os.environ.get("REALM", "cce")
ATTRIBUTES = ["facility_scope", "cce_system", "cce_invite_sent_at", "cce_reset_sent_at", "cce_insights_menus", "cce_admin_menus"]
MULTIVALUED = {"cce_insights_menus", "cce_admin_menus"}
MAPPED = ["facility_scope", "cce_insights_menus", "cce_admin_menus"]   # user attribute -> access-token claim of the same name
SYSTEM_VALUES = {"options": {"options": ["true", "false"]}}
SCOPE = "cce-profile"
CLIENTS = ["cce-insights-ui", "cce-admin-ui"]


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


def main():
    s, b = call("POST", f"{KC}/realms/master/protocol/openid-connect/token",
                form={"client_id": "admin-cli", "username": os.environ.get("KC_ADMIN", "admin"),
                      "password": os.environ.get("KC_ADMIN_PASSWORD", "admin"), "grant_type": "password"})
    if s != 200:
        sys.exit(f"Could not log in to Keycloak as admin: {s} {b}")
    t = b["access_token"]

    # 1. user profile attributes
    s, profile = call("GET", "/users/profile", token=t)
    assert s == 200, profile
    have = {a["name"] for a in profile["attributes"]}
    added, tightened = [], []
    for name in ATTRIBUTES:
        validations = SYSTEM_VALUES if name == "cce_system" else {}
        if name in have:
            existing = next(a for a in profile["attributes"] if a["name"] == name)
            if name == "cce_system" and existing.get("validations") != validations:
                existing["validations"] = validations     # declared by an earlier run without the allowed values
                tightened.append(name)
            if name in MULTIVALUED and not existing.get("multivalued"):
                existing["multivalued"] = True            # a menu copy holds one value per menu key
                tightened.append(name)
            continue
        profile["attributes"].append({
            "name": name,
            "displayName": name,
            "validations": validations,
            "annotations": {},
            "permissions": {"view": ["admin"], "edit": ["admin"]},   # admin-only: a user can neither see nor change it
            "multivalued": name in MULTIVALUED,
        })
        added.append(name)
    if added or tightened:
        s, b = call("PUT", "/users/profile", body=profile, token=t)
        assert s == 200, b
    print(f"user profile: declared {added or 'nothing new'}"
          + (f", updated {tightened}" if tightened else "")
          + f" (already had {sorted(have & set(ATTRIBUTES))})")

    # 2. client scope with the mapper
    s, scopes = call("GET", "/client-scopes", token=t)
    scope = next((x for x in scopes if x["name"] == SCOPE), None)
    if scope is None:
        s, b = call("POST", "/client-scopes", body={"name": SCOPE, "protocol": "openid-connect", "description": "CCE user attributes on the token",
                                                   "attributes": {"include.in.token.scope": "false", "display.on.consent.screen": "false"}}, token=t)
        assert s == 201, b
        scope = next(x for x in call("GET", "/client-scopes", token=t)[1] if x["name"] == SCOPE)
        print(f"client scope {SCOPE}: created")
    else:
        print(f"client scope {SCOPE}: already exists")
    sid = scope["id"]
    s, mappers = call("GET", f"/client-scopes/{sid}/protocol-mappers/models", token=t)
    for name in MAPPED:
        if any(m["name"] == name for m in mappers):
            print(f"mapper {name}: already exists")
            continue
        s, b = call("POST", f"/client-scopes/{sid}/protocol-mappers/models", token=t, body={
            "name": name, "protocol": "openid-connect", "protocolMapper": "oidc-usermodel-attribute-mapper",
            "config": {"user.attribute": name, "claim.name": name, "jsonType.label": "String",
                       "multivalued": "true", "aggregate.attrs": "true", "access.token.claim": "true",
                       "id.token.claim": "false", "userinfo.token.claim": "false", "introspection.token.claim": "true"}})
        assert s == 201, b
        print(f"mapper {name} -> access token claim {name}: created")

    # 3. default scope of the two UIs
    for client_id in CLIENTS:
        s, found = call("GET", f"/clients?clientId={client_id}", token=t)
        if not found:
            print(f"client {client_id}: not found in realm {REALM} (skipped)")
            continue
        cid = found[0]["id"]
        s, defaults = call("GET", f"/clients/{cid}/default-client-scopes", token=t)
        if any(x["name"] == SCOPE for x in defaults):
            print(f"client {client_id}: already has {SCOPE}")
        else:
            s, b = call("PUT", f"/clients/{cid}/default-client-scopes/{sid}", token=t)
            assert s == 204, b
            print(f"client {client_id}: {SCOPE} added as a default scope")
    print("done")


if __name__ == "__main__":
    main()

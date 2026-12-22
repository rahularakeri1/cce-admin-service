#!/usr/bin/env python3
"""
Sets up the Keycloak realm for improve/keycloak-users (docs/deployment-guide.md, Keycloak realm setup). Idempotent: safe to re-run.

  1. User profile: declares the admin-only attributes  facility_scope, cce_system, cce_invite_sent_at, cce_reset_sent_at
     (Keycloak 24+ refuses attributes that are not declared). cce_system only accepts the values true and false. The menus need no
     user attribute: they are attributes of each console role's group, which need no declaration.
  2. Client scope  cce-profile  with the User Attribute mapper  facility_scope  (multivalued, into the access-token claim of the
     same name).
  3. Adds that scope as a DEFAULT scope of both console clients, so every access token they get carries facility_scope.
  4. Each console's menus mapper, on that console's client only (its dedicated scope):  cce_insights_menus  on the Insights client,
     cce_admin_menus  on the admin client. Each is a User Attribute mapper with "Aggregate attribute values" ON, so it collects the
     menus from all the user's groups. Each console's token carries only its own menus. A mapper made by an earlier version without
     aggregation is switched to it. A realm set up by an even earlier version had both menus mappers in cce-profile: they are
     removed from it, after the client mappers exist.

Usage:   python3 -I scripts/setup-realm-attributes.py
Env:     KC (default http://localhost:8081)  REALM (cce)  KC_ADMIN (admin)  KC_ADMIN_PASSWORD (admin)  [master realm login]
         INSIGHTS_MENU_CLIENT (cce-insights-ui)  ADMIN_MENU_CLIENT (cce-admin-ui)  — the console clients
Needs a Keycloak admin (master realm) login: this is a one-time, per-environment setup, not something the service does at runtime.
"""
import json, os, sys, urllib.error, urllib.parse, urllib.request

KC = os.environ.get("KC", "http://localhost:8081").rstrip("/")
REALM = os.environ.get("REALM", "cce")
ATTRIBUTES = ["facility_scope", "cce_system", "cce_invite_sent_at", "cce_reset_sent_at"]
SYSTEM_VALUES = {"options": {"options": ["true", "false"]}}
SCOPE = "cce-profile"
SCOPE_MAPPED = ["facility_scope"]   # in cce-profile, so in both consoles' tokens
INSIGHTS_CLIENT = os.environ.get("INSIGHTS_MENU_CLIENT", "cce-insights-ui")
ADMIN_CLIENT = os.environ.get("ADMIN_MENU_CLIENT", "cce-admin-ui")
CLIENTS = [INSIGHTS_CLIENT, ADMIN_CLIENT]
CLIENT_MAPPED = {INSIGHTS_CLIENT: "cce_insights_menus", ADMIN_CLIENT: "cce_admin_menus"}   # each only in its console's token
MENU_CLAIMS = set(CLIENT_MAPPED.values())


def attribute_mapper(name):
    """A User Attribute mapper: user attribute  name  -> access-token claim  name, multivalued."""
    return {"name": name, "protocol": "openid-connect", "protocolMapper": "oidc-usermodel-attribute-mapper",
            "config": {"user.attribute": name, "claim.name": name, "jsonType.label": "String",
                       "multivalued": "true", "aggregate.attrs": "true", "access.token.claim": "true",
                       "id.token.claim": "false", "userinfo.token.claim": "false", "introspection.token.claim": "true"}}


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
            continue
        profile["attributes"].append({
            "name": name,
            "displayName": name,
            "validations": validations,
            "annotations": {},
            "permissions": {"view": ["admin"], "edit": ["admin"]},   # admin-only: a user can neither see nor change it
            "multivalued": False,
        })
        added.append(name)
    if added or tightened:
        s, b = call("PUT", "/users/profile", body=profile, token=t)
        assert s == 200, b
    print(f"user profile: declared {added or 'nothing new'}"
          + (f", updated {tightened}" if tightened else "")
          + f" (already had {sorted(have & set(ATTRIBUTES))})")

    # 2. client scope with the facility_scope mapper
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
    for name in SCOPE_MAPPED:
        if any(m["name"] == name for m in mappers):
            print(f"{SCOPE} mapper {name}: already exists")
            continue
        s, b = call("POST", f"/client-scopes/{sid}/protocol-mappers/models", token=t, body=attribute_mapper(name))
        assert s == 201, b
        print(f"{SCOPE} mapper {name} -> access token claim {name}: created")

    # 3. default scope of the two consoles, and 4. each console's menus mapper on its own client
    all_menu_mappers = True
    for client_id in CLIENTS:
        s, found = call("GET", "/clients?" + urllib.parse.urlencode({"clientId": client_id}), token=t)
        if not found:
            print(f"client {client_id}: not found in realm {REALM} (skipped)")
            all_menu_mappers = False
            continue
        cid = found[0]["id"]
        s, defaults = call("GET", f"/clients/{cid}/default-client-scopes", token=t)
        if any(x["name"] == SCOPE for x in defaults):
            print(f"client {client_id}: already has {SCOPE}")
        else:
            s, b = call("PUT", f"/clients/{cid}/default-client-scopes/{sid}", token=t)
            assert s == 204, b
            print(f"client {client_id}: {SCOPE} added as a default scope")
        claim = CLIENT_MAPPED[client_id]
        s, own = call("GET", f"/clients/{cid}/protocol-mappers/models", token=t)
        assert s == 200, own
        existing = next((m for m in own if m["name"] == claim), None)
        if existing is not None:
            if existing.get("config", {}).get("aggregate.attrs") == "true":
                print(f"client {client_id}: mapper {claim} already exists (aggregating the user's groups)")
            else:
                existing["config"]["aggregate.attrs"] = "true"     # made by an earlier version: read the user's groups too
                s, b = call("PUT", f"/clients/{cid}/protocol-mappers/models/{existing['id']}", token=t, body=existing)
                assert s == 204, b
                print(f"client {client_id}: mapper {claim} now aggregates the user's groups")
        else:
            s, b = call("POST", f"/clients/{cid}/protocol-mappers/models", token=t, body=attribute_mapper(claim))
            assert s == 201, b
            print(f"client {client_id}: mapper {claim} -> access token claim {claim}: created")

    # Earlier versions put both menus mappers in cce-profile, so both tokens carried both. Removed only once every console
    # client has its own mapper, so no console loses its menus.
    old = [m for m in mappers if m["name"] in MENU_CLAIMS]
    if old and not all_menu_mappers:
        print(f"{SCOPE}: kept the menus mappers {[m['name'] for m in old]} (a console client is missing)")
    for m in old if all_menu_mappers else []:
        s, b = call("DELETE", f"/client-scopes/{sid}/protocol-mappers/models/{m['id']}", token=t)
        assert s == 204, b
        print(f"{SCOPE} mapper {m['name']}: removed (now on its console's client only)")
    print("done")


if __name__ == "__main__":
    main()

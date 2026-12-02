#!/usr/bin/env python3
"""
Milestone 11 end-to-end run: scenarios S1-S9 plus failure paths and the Q3 client-role check, against the
REAL local stack (Keycloak, Postgres, cce-admin-service, gateway-service, cce-protocol-service,
cce-insights-service). No mocks.

What it touches (and removes again in `finally`):
  * Keycloak (realm cce): temporary users/roles named e2e-* / E2E_*; cce-admin-ui's "direct access grants"
    switch is turned ON for the run and put back to its original value afterwards.
  * the admin service's database (DB_NAME, default ccedb): the roles' api_permissions rows and the audit rows they caused.
    People, roles and menus live only in Keycloak (phase 6), so there are no user or role rows to create or remove.
  * two throw-away gateway instances (ports 8190 default claim path, 8191 client-role claim path). The
    developer's own gateway on 8090 is only asked to reload its permissions at the end (S6 itself is retired).

Usage:  ADMIN=http://localhost:8085 DB_NAME=ccedb GATEWAY_JAR=... python3 -I scripts/e2e/run_e2e.py [--json out.json]
Needs: docker (container cce-local-postgres), the stack already running, gateway jar built.
"""
import argparse, base64, json, os, signal, subprocess, sys, time, urllib.error, urllib.parse, urllib.request, uuid

KC = os.environ.get("KC", "http://localhost:8081")
ADMIN = os.environ.get("ADMIN", "http://localhost:8085")
DB_NAME = os.environ.get("DB_NAME", "ccedb")  # the database the admin service under test uses
GW_MAIN = os.environ.get("GW_MAIN", "http://localhost:8090")
GW_A = "http://localhost:8190"  # default claim path realm_access.roles (what local uses)
GW_B = "http://localhost:8191"  # deployed claim path resource_access.gateway-service.roles
HERE = os.path.dirname(os.path.abspath(__file__))
JAR = os.environ.get("GATEWAY_JAR", os.path.join(HERE, "..", "..", "..", "gateway-service", "build", "libs", "gateway-service-0.0.1-SNAPSHOT.jar"))
RUN = uuid.uuid4().hex[:6]
RESULTS = []


# ---------------------------------------------------------------- helpers
def http(method, url, body=None, headers=None, form=None, timeout=30):
    data, h = None, dict(headers or {})
    if form is not None:
        data = urllib.parse.urlencode(form).encode()
        h["Content-Type"] = "application/x-www-form-urlencoded"
    elif body is not None:
        data = json.dumps(body).encode()
        h["Content-Type"] = "application/json"
    req = urllib.request.Request(url, data=data, headers=h, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            raw = r.read().decode()
            return r.status, (json.loads(raw) if raw and raw[0] in "{[" else raw)
    except urllib.error.HTTPError as e:
        raw = e.read().decode()
        try:
            return e.code, json.loads(raw)
        except Exception:
            return e.code, raw
    except Exception as e:  # connection refused, timeout ...
        return 0, str(e)


def psql(sql):
    out = subprocess.run(["docker", "exec", "-e", "PGPASSWORD=cce_pass", "cce-local-postgres", "psql", "-U", "cce_user", "-d", DB_NAME, "-At", "-F", "|", "-c", sql],
                         capture_output=True, text=True)
    if out.returncode != 0:
        raise RuntimeError(out.stderr.strip())
    return [r for r in out.stdout.strip().split("\n") if r]


def check(sid, name, ok, detail=""):
    RESULTS.append({"scenario": sid, "check": name, "ok": bool(ok), "detail": str(detail)[:300]})
    print(("  PASS " if ok else "  FAIL ") + f"[{sid}] {name}" + (f"  -> {detail}" if detail and not ok else ""))
    return ok


def note(sid, name, detail):
    RESULTS.append({"scenario": sid, "check": name, "ok": None, "detail": str(detail)[:400]})
    print(f"  INFO [{sid}] {name}: {detail}")


# ---------------------------------------------------------------- keycloak
class Keycloak:
    def __init__(self):
        self.tok = None
        self.created_users, self.created_roles, self.created_client = [], [], None
        self.orig_direct = None
        self.admin_client_id = None

    def master(self):
        s, b = http("POST", f"{KC}/realms/master/protocol/openid-connect/token",
                    form={"client_id": "admin-cli", "username": "admin", "password": "admin", "grant_type": "password"})
        assert s == 200, f"master token {s} {b}"
        return {"Authorization": "Bearer " + b["access_token"]}

    def call(self, method, path, body=None):
        return http(method, f"{KC}/admin/realms/cce{path}", body=body, headers=self.master())

    def enable_direct_grant(self):
        s, b = self.call("GET", "/clients?clientId=cce-admin-ui")
        c = b[0]
        self.admin_client_id, self.orig_direct = c["id"], c.get("directAccessGrantsEnabled", False)
        c["directAccessGrantsEnabled"] = True
        s, _ = self.call("PUT", f"/clients/{c['id']}", c)
        assert s == 204, f"enable direct grant {s}"

    def restore_direct_grant(self):
        if self.admin_client_id is None:
            return
        s, c = self.call("GET", f"/clients/{self.admin_client_id}")
        c["directAccessGrantsEnabled"] = self.orig_direct
        self.call("PUT", f"/clients/{self.admin_client_id}", c)

    def make_user(self, username, email, password="E2e-Pass-1!"):
        s, _ = self.call("POST", "/users", {"username": username, "email": email, "firstName": "E2E", "lastName": username,
                                            "enabled": True, "emailVerified": True,
                                            "credentials": [{"type": "password", "value": password, "temporary": False}]})
        assert s == 201, f"kc create user {s}"
        uid = self.user_id(username)
        self.created_users.append(uid)
        return uid

    def user_id(self, username):
        s, b = self.call("GET", f"/users?username={urllib.parse.quote(username)}&exact=true")
        return b[0]["id"] if s == 200 and b else None

    def set_password(self, uid, password="E2e-Pass-1!"):
        s, _ = self.call("PUT", f"/users/{uid}/reset-password", {"type": "password", "value": password, "temporary": False})
        # also clear any required actions the console's invite set (verify email / update password)
        s2, u = self.call("GET", f"/users/{uid}")
        u.update({"requiredActions": [], "emailVerified": True, "enabled": True})
        self.call("PUT", f"/users/{uid}", u)
        return s == 204

    def realm_roles_of(self, uid):
        s, b = self.call("GET", f"/users/{uid}/role-mappings/realm")
        return sorted(r["name"] for r in b) if s == 200 else None

    def token(self, username, password="E2e-Pass-1!"):
        s, b = http("POST", f"{KC}/realms/cce/protocol/openid-connect/token",
                    form={"client_id": "cce-admin-ui", "grant_type": "password", "username": username, "password": password, "scope": "openid email"})
        return b["access_token"] if s == 200 else None, s, b

    def delete_user(self, uid):
        self.call("DELETE", f"/users/{uid}")

    def delete_realm_role(self, name):
        self.call("DELETE", f"/roles/{urllib.parse.quote(name)}")


kc = Keycloak()


# The pages, fixed in code like the consoles' own lists (docs/design-keycloak-menus.md): key -> (console, label), in sidebar order.
MENU_LABELS = [("dashboard", "INSIGHTS", "Dashboard"), ("facilities", "INSIGHTS", "Facilities"), ("compliance", "INSIGHTS", "Compliance"),
               ("deviations", "INSIGHTS", "Deviations"), ("patients", "INSIGHTS", "Patients"), ("events", "INSIGHTS", "Events"),
               ("ingestion", "INSIGHTS", "Ingestion"), ("admin-users", "ADMIN", "Users"), ("admin-roles", "ADMIN", "Roles"),
               ("admin-menus", "ADMIN", "Menus"), ("admin-protocols", "ADMIN", "Protocols")]
MENU_CLIENT = {"INSIGHTS": "cce-insights-ui", "ADMIN": "cce-admin-ui"}


def token_menus(tok, console):
    """The menus a console would draw from this LOGIN TOKEN: resource_access.<client>.roles named menu-<key>, in the fixed order."""
    p = tok.split(".")[1]
    claims = json.loads(base64.urlsafe_b64decode(p + "=" * (-len(p) % 4)))
    held = {r[len("menu-"):] for r in claims.get("resource_access", {}).get(MENU_CLIENT[console], {}).get("roles", []) if r.startswith("menu-")}
    return [label for key, con, label in MENU_LABELS if con == console and key in held]


def bearer(t):
    return {"Authorization": "Bearer " + t}


def api(method, path, token, body=None, base=ADMIN):
    return http(method, f"{base}{path}", body=body, headers=bearer(token))


# ---------------------------------------------------------------- gateways
class Gateway:
    def __init__(self, port, claim_path=None):
        self.port, self.claim_path, self.proc = port, claim_path, None

    def start(self):
        env = dict(os.environ)
        env.update({
            "SERVER_PORT": str(self.port),
            "DATABASE_URL": f"r2dbc:postgresql://localhost:5432/{DB_NAME}", "DATABASE_USERNAME": "cce_user", "DATABASE_PASSWORD": "cce_pass",
            "JWT_ISSUER": "http://localhost:8081/realms/cce", "JWT_AUDIENCE": "account",
            "KEYCLOAK_SERVER_URL": KC, "KEYCLOAK_REALM": "master", "KEYCLOAK_TARGET_REALM": "cce",
            "KEYCLOAK_ADMIN_USERNAME": "admin", "KEYCLOAK_ADMIN_PASSWORD": "admin",
            "ADMIN_SERVICE_URI": ADMIN, "LOAD_PERMISSIONS_FROM_DATABASE_ON_STARTUP": "true",
            "ALLOWED_ORIGINS": "http://localhost:3002",
        })
        if self.claim_path:
            env["JWT_ROLES_CLAIM_PATH"] = self.claim_path
        R = "SPRING_CLOUD_GATEWAY_SERVER_WEBFLUX_ROUTES"
        for i, (rid, uri, path) in enumerate([("admin-service", ADMIN, "/admin/**"), ("protocol-service", "http://localhost:8091", "/v1/protocol/**"),
                                              ("insights-service", "http://localhost:8093", "/v1/insights/**")]):
            env.update({f"{R}_{i}_ID": rid, f"{R}_{i}_URI": uri, f"{R}_{i}_PREDICATES_0": f"Path={path}", f"{R}_{i}_FILTERS_0_NAME": "JwtValidationFilter"})
        self.proc = subprocess.Popen(["java", "-jar", JAR], env=env, stdout=open(f"/tmp/e2e-gw-{self.port}.log", "w"), stderr=subprocess.STDOUT)
        for _ in range(60):
            s, _ = http("GET", f"http://localhost:{self.port}/nothing")
            if s != 0:
                return True
            time.sleep(2)
        return False

    def reload(self):
        return http("POST", f"http://localhost:{self.port}/api/permissions/sync-to-keycloak", timeout=60)

    def stop(self):
        if self.proc and self.proc.poll() is None:
            self.proc.send_signal(signal.SIGTERM)
            try:
                self.proc.wait(10)
            except Exception:
                self.proc.kill()


# ---------------------------------------------------------------- scenarios
class Ctx:
    pass


c = Ctx()


def audit_count(actor_id, action=None):
    q = f"select count(*) from admin_audit_log where actor_id='{actor_id}'" + (f" and action='{action}'" if action else "")
    return int(psql(q)[0])


def bootstrap():
    """One SUPER_ADMIN to drive the console API with: a Keycloak user holding the SUPER_ADMIN role, nothing else (like the real bootstrap script)."""
    uname = f"e2e-super-{RUN}"
    email = f"{uname}@example.org"
    kuid = kc.make_user(uname, email)
    s, b = http("GET", f"{KC}/admin/realms/cce/roles/SUPER_ADMIN", headers=kc.master())
    assert s == 200, "realm role SUPER_ADMIN missing in Keycloak (run scripts/bootstrap-admin.sh)"
    http("POST", f"{KC}/admin/realms/cce/users/{kuid}/role-mappings/realm", body=[b], headers=kc.master())
    c.super_name, c.super_email, c.super_id = uname, email, kuid  # the console's own id for a person IS their Keycloak id
    tok, s, b = kc.token(uname)
    assert tok, f"super token {s} {b}"
    c.sup = tok


def sup():
    t, s, b = kc.token(c.super_name)
    return t


def create_role(name, menus=(), perms=()):
    s, b = api("POST", "/admin/v1/roles", sup(), {"name": name, "displayName": name.title(), "description": "e2e"})
    if s != 201:
        return None, f"create role {s} {b}"
    rid = b["data"]["id"]
    kc.created_roles.append(name)
    if menus:
        s, b2 = api("PUT", f"/admin/v1/roles/{rid}/menus", sup(), {"menuKeys": list(menus)})
        if s != 200:
            return rid, f"menus {s} {b2}"
    s, b3 = api("PUT", f"/admin/v1/roles/{rid}/permissions", sup(), {"permissions": [dict(httpMethod=m, uriPattern=u, description="e2e", category="E2E") for m, u in perms]})
    return rid, (s, b3)




def role_id(name):
    """A console role's id is its Keycloak role id (roles live in Keycloak); None if there is no such role."""
    s, b = kc.call("GET", f"/roles/{urllib.parse.quote(name)}")
    return b["id"] if s == 200 else None


ME_ROWS = [("GET", "/admin/v1/me")]  # /me/menus is gone: menus come from the login token


def create_user(prefix, role_ids):
    uname = f"e2e-{prefix}-{RUN}"
    email = f"{uname}@example.org"
    s, b = api("POST", "/admin/v1/users", sup(), {"username": uname, "email": email, "firstName": "E2E", "lastName": prefix, "roleIds": role_ids})
    if s == 201 and b["data"]["id"] not in kc.created_users:
        kc.created_users.append(b["data"]["id"])  # so cleanup removes it from Keycloak, the only place people live
    return uname, email, s, b


def s_setup():
    print("\n== setup")
    check("setup", "direct-grant switch on cce-admin-ui turned on for the run", True)
    check("setup", "SUPER_ADMIN bootstrap user can call /me", api("GET", "/admin/v1/me", c.sup)[0] == 200)
    c.gwa, c.gwb = Gateway(8190), Gateway(8191, "resource_access.gateway-service.roles")
    check("setup", "test gateway A (realm_access.roles) up on 8190", c.gwa.start())
    check("setup", "test gateway B (resource_access.gateway-service.roles) up on 8191", c.gwb.start())


def s1():
    print("\n== S1 sidebar for a real role")
    rid, res = create_role(f"E2E_S1_{RUN.upper()}", menus=["dashboard", "facilities"], perms=ME_ROWS + [("GET", "/v1/insights/**")])
    check("S1", "role with 2 insights menus and 3 permission rows saved + synced", rid and res[0] == 200, res)
    c.gwa.reload()
    uname, email, s, b = create_user("s1", [rid])
    check("S1", "user created with that role", s == 201, b)
    kc.set_password(kc.user_id(uname))
    tok, _, _ = kc.token(uname)
    labels = token_menus(tok, "INSIGHTS")
    check("S1", "the login token carries exactly the role's 2 Insights menus (resource_access.cce-insights-ui.roles)", labels == ["Dashboard", "Facilities"], labels)
    check("S1", "...and no admin console tab", token_menus(tok, "ADMIN") == [], token_menus(tok, "ADMIN"))
    s, b = api("GET", "/admin/v1/me", tok, base=GW_A)
    check("S1", "GET /me through the gateway (realm-role path) works", s == 200, f"{s} {b}")
    check("S1", "SUPER_ADMIN's login token has the 4 admin console tabs", token_menus(c.sup, "ADMIN") == ["Users", "Roles", "Menus", "Protocols"], token_menus(c.sup, "ADMIN"))
    check("S1", "SUPER_ADMIN's login token has all 7 Insights pages", len(token_menus(c.sup, "INSIGHTS")) == 7, token_menus(c.sup, "INSIGHTS"))
    s, b = api("GET", "/admin/v1/me/menus?console=INSIGHTS", tok)
    check("S1", "the old GET /me/menus is gone (a limited user is refused, no longer an open path)", s == 403, f"{s}")
    c.s1 = dict(rid=rid, uname=uname, email=email)


def s2_s3_s4_s5():
    print("\n== S2 onboarding, S3 role config, S4 role change, S5 deactivation")
    # S3 first (S2 needs the role)
    before = audit_count(c.super_id)
    name_a, name_b = f"E2E_A_{RUN.upper()}", f"E2E_B_{RUN.upper()}"
    s, b = api("POST", "/admin/v1/roles", sup(), {"name": name_a, "displayName": "E2E A"})
    check("S3", "role created (201)", s == 201, b)
    ridA = b["data"]["id"]; kc.created_roles.append(name_a)
    s, b = api("PUT", f"/admin/v1/roles/{ridA}/menus", sup(), {"menuKeys": ["dashboard"]})
    check("S3", "menus saved", s == 200, b)
    s, b = api("PUT", f"/admin/v1/roles/{ridA}/permissions", sup(), {"permissions": [dict(httpMethod=m, uriPattern=u, description="e2e", category="E2E") for m, u in ME_ROWS]})
    check("S3", "permissions saved and gateway sync SYNCED", s == 200 and b.get("data", b).get("syncStatus") == "SYNCED" if s == 200 else False, f"{s} {b}")
    check("S3", "role exists in Keycloak as a realm role after the sync", kc.call("GET", f"/roles/{name_a}")[0] == 200)
    s, b = api("POST", "/admin/v1/roles", sup(), {"name": name_b, "displayName": "E2E B"}); kc.created_roles.append(name_b)
    ridB = b["data"]["id"]
    s, b = api("PUT", f"/admin/v1/roles/{ridB}/permissions", sup(), {"permissions": [dict(httpMethod="GET", uriPattern="/admin/v1/me", description="e2e", category="E2E")]})
    after = audit_count(c.super_id)
    check("S3", "each of the 5 mutating role calls wrote exactly one audit row", after - before == 5, f"delta={after - before}")
    # S2
    before = audit_count(c.super_id)
    uname, email, s, b = create_user("s2", [ridA])
    check("S2", "POST /users returns 201 with the role", s == 201 and b["data"]["roles"] == [name_a], f"{s} {b}")
    kuid = kc.user_id(uname)
    check("S2", "Keycloak account created", kuid is not None)
    check("S2", "Keycloak realm role mapped", kuid and name_a in (kc.realm_roles_of(kuid) or []), kc.realm_roles_of(kuid) if kuid else None)
    uid = b["data"]["id"]
    check("S2", "the console's id for the person is their Keycloak id", uid == kuid, f"{uid} vs {kuid}")
    check("S2", "exactly one USER_CREATED audit row", audit_count(c.super_id) - before == 1 and audit_count(c.super_id, "USER_CREATED") >= 1)
    if kuid:
        kc.created_users.append(kuid)
        kc.set_password(kuid)
    # duplicate email: zero side effects
    s, b = api("POST", "/admin/v1/users", sup(), {"username": uname + "x", "email": email, "firstName": "x", "lastName": "x", "roleIds": [ridA]})
    check("S2", "duplicate email refused with 409", s == 409, f"{s} {b}")
    # S4
    before = audit_count(c.super_id)
    s, b = api("PUT", f"/admin/v1/users/{uid}/roles", sup(), {"roleIds": [ridB]})
    check("S4", "role replaced A -> B (200)", s == 200, f"{s} {b}")
    roles = kc.realm_roles_of(kuid) or []
    check("S4", "Keycloak: A removed, B added, other mappings untouched", name_a not in roles and name_b in roles and "default-roles-cce" in roles, roles)
    check("S4", "one USER_ROLES_UPDATED audit row", audit_count(c.super_id) - before == 1)
    s, b = api("PUT", f"/admin/v1/users/{uid}/roles", sup(), {"roleIds": [ridB]})
    check("S4", "same set again is a no-op: 200 and no new audit row", s == 200 and audit_count(c.super_id) - before == 1)
    # S5
    before = audit_count(c.super_id)
    s, b = api("PATCH", f"/admin/v1/users/{uid}/status", sup(), {"status": "INACTIVE"})
    check("S5", "deactivate (200)", s == 200, f"{s} {b}")
    s, u = kc.call("GET", f"/users/{kuid}")
    check("S5", "Keycloak account disabled", s == 200 and u.get("enabled") is False)
    check("S5", "role assignments kept in Keycloak", name_b in (kc.realm_roles_of(kuid) or []), kc.realm_roles_of(kuid))
    tok, st, _ = kc.token(uname)
    check("S5", "disabled user can no longer get a token", tok is None, st)
    check("S5", "one USER_DEACTIVATED audit row", audit_count(c.super_id) - before == 1)
    s, b = api("PATCH", f"/admin/v1/users/{uid}/status", sup(), {"status": "ACTIVE"})
    check("S5", "reactivation restores access without re-selecting roles", s == 200 and kc.token(uname)[0] is not None, f"{s}")
    c.s2 = dict(uname=uname, uid=uid, kuid=kuid, ridB=ridB, name_b=name_b)


def phase5():
    print("\n== P5 attributes, token claim, needs attention, audit snapshot (improve/keycloak-users)")
    import base64
    s0, prof = kc.call("GET", "/users/profile")
    declared = {a["name"] for a in prof.get("attributes", [])} if s0 == 200 else set()
    if not {"facility_scope", "cce_invite_sent_at", "cce_reset_sent_at"} <= declared:
        note("P5", "skipped", "realm user profile lacks the attributes: run scripts/setup-realm-attributes.py")
        return
    rid = role_id(f"E2E_A_{RUN.upper()}")
    uname = f"e2e-p5-{RUN}"
    email = f"{uname}@example.org"
    s, b = api("POST", "/admin/v1/users", sup(), {"username": uname, "email": email, "firstName": "P", "lastName": "Five",
                                                  "facilityScope": "Kigali-E2E", "roleIds": [rid] if rid else []})
    check("P5", "user created with a facility scope", s == 201, f"{s} {str(b)[:120]}")
    if s != 201:
        return
    uid, kuid = b["data"]["id"], kc.user_id(uname)
    kc.created_users.append(kuid)
    s, u = kc.call("GET", f"/users/{kuid}")
    attrs = u.get("attributes") or {}
    check("P5", "Keycloak holds facility_scope as an attribute", attrs.get("facility_scope") == ["Kigali-E2E"], attrs)
    check("P5", "Keycloak holds when the invite was sent", bool(attrs.get("cce_invite_sent_at")), attrs)
    check("P5", "create answers attention INVITE_PENDING", b["data"].get("attention") == "INVITE_PENDING", b["data"].get("attention"))
    s, d = api("GET", f"/admin/v1/users/{uid}", sup())
    check("P5", "detail shows INVITE_PENDING while no password is set", d["data"].get("attention") == "INVITE_PENDING", d["data"].get("attention"))
    s, lst = api("GET", f"/admin/v1/users?q={uname}", sup())
    row = next((x for x in lst["data"] if x["username"] == uname), {})
    check("P5", "the Users list shows the same", row.get("attention") == "INVITE_PENDING", row.get("attention"))

    kc.set_password(kuid)  # the person finishes the invitation
    s, d = api("GET", f"/admin/v1/users/{uid}", sup())
    check("P5", "once the password is set and the email verified, nothing needs attention", d["data"].get("attention") is None, d["data"].get("attention"))

    tok, _, _ = kc.token(uname)
    claims = json.loads(base64.urlsafe_b64decode(tok.split(".")[1] + "==="))
    check("P5", "the access token carries facility_scope (realm mapper)", claims.get("facility_scope") == ["Kigali-E2E"], claims.get("facility_scope"))

    time.sleep(1.2)
    s, _ = api("POST", f"/admin/v1/users/{uid}/reset-password", sup())
    check("P5", "reset password accepted", s == 200, s)
    s, u = kc.call("GET", f"/users/{kuid}")
    check("P5", "Keycloak holds when the reset was sent", bool((u.get("attributes") or {}).get("cce_reset_sent_at")), u.get("attributes"))
    s, d = api("GET", f"/admin/v1/users/{uid}", sup())
    check("P5", "after a reset email the user shows RESET_PENDING", d["data"].get("attention") == "RESET_PENDING", d["data"].get("attention"))
    time.sleep(1.2)
    kc.set_password(kuid)  # the person chooses a new password
    s, d = api("GET", f"/admin/v1/users/{uid}", sup())
    check("P5", "after they choose a new password it clears", d["data"].get("attention") is None, d["data"].get("attention"))

    s, _ = api("PUT", f"/admin/v1/users/{uid}", sup(), {"firstName": "P", "lastName": "Five", "email": email, "facilityScope": "Huye-E2E"})
    s, u = kc.call("GET", f"/users/{kuid}")
    check("P5", "changing the facility scope updates the Keycloak attribute", (u.get("attributes") or {}).get("facility_scope") == ["Huye-E2E"], u.get("attributes"))

    rows = psql(f"select actor_keycloak_id, actor_username from admin_audit_log where actor_id='{c.super_id}' order by created_at desc limit 3")
    ksuper = kc.user_id(c.super_name)
    check("P5", "audit rows keep an actor snapshot (Keycloak id + username)", bool(rows) and all(r.split("|")[0] == ksuper and r.split("|")[1] == c.super_name for r in rows), rows)


def s7_s8():
    print("\n== S7 protocol access, S8 limited user is limited")
    rows = ME_ROWS + [("GET", "/v1/protocol/protocol-definitions/**"), ("POST", "/v1/protocol/protocol-definitions/**")]
    name = f"E2E_PROTO_{RUN.upper()}"
    s, b = api("POST", "/admin/v1/roles", sup(), {"name": name, "displayName": "E2E protocols"}); kc.created_roles.append(name)
    rid = b["data"]["id"]
    s1, _ = api("PUT", f"/admin/v1/roles/{rid}/menus", sup(), {"menuKeys": ["admin-protocols"]})
    s2, b2 = api("PUT", f"/admin/v1/roles/{rid}/permissions", sup(), {"permissions": [dict(httpMethod=m, uriPattern=u, description="e2e", category="E2E") for m, u in rows]})
    check("S7", "custom role with the Protocols tab and the 3 permission rows saved + synced", s1 == 200 and s2 == 200, f"{s1} {s2} {b2}")
    c.gwa.reload()
    uname, email, s, b = create_user("s7", [rid])
    kuid = kc.user_id(uname); kc.created_users.append(kuid); kc.set_password(kuid)
    tok, _, _ = kc.token(uname)
    check("S7", "signed-in user's admin sidebar (from the login token) is ONLY Protocols", token_menus(tok, "ADMIN") == ["Protocols"], token_menus(tok, "ADMIN"))
    s, b = api("GET", "/v1/protocol/protocol-definitions", tok, base=GW_A)
    check("S7", "GET protocols through the gateway is allowed", s == 200, f"{s} {str(b)[:120]}")
    s, b = http("POST", f"{GW_A}/v1/protocol/protocol-definitions", body={"resourceType": "PlanDefinition"}, headers=bearer(tok))
    check("S7", "POST protocols is allowed by the gateway (answer is NOT 401/403; an invalid body is rejected by the protocol service itself)", s not in (401, 403, 0), f"{s} {str(b)[:120]}")
    # S8
    for path in ("/admin/v1/users", "/admin/v1/roles", "/admin/v1/menus"):
        s, b = api("GET", path, tok)
        check("S8", f"service refuses {path} for the limited user even with the gateway bypassed", s == 403, f"{s} {str(b)[:100]}")
        s, b = api("GET", path, tok, base=GW_A)
        check("S8", f"gateway refuses {path} for the limited user", s in (401, 403), f"{s} {str(b)[:100]}")
    c.s7 = dict(rid=rid, uname=uname)


def s9():
    print("\n== S9 role-aware Insights")
    name = f"E2E_S9_{RUN.upper()}"
    rid, res = create_role(name, menus=["dashboard"], perms=ME_ROWS + [("GET", "/v1/insights/**")])
    c.gwa.reload()
    uname, email, s, b = create_user("s9", [rid])
    kuid = kc.user_id(uname); kc.created_users.append(kuid); kc.set_password(kuid)
    tok, _, _ = kc.token(uname)
    check("S9", "user holding only Dashboard has exactly [Dashboard] in the login token", token_menus(tok, "INSIGHTS") == ["Dashboard"], token_menus(tok, "INSIGHTS"))
    s, b = api("GET", "/v1/insights/lookups/protocols", tok, base=GW_A)
    check("S9", "an Insights data call through the gateway works for that role", s == 200 and "data" in b, f"{s} {str(b)[:100]}")
    s, b = api("PUT", f"/admin/v1/roles/{rid}/menus", sup(), {"menuKeys": ["dashboard", "events"]})
    check("S9", "after an admin ticks Events, the OLD token still shows [Dashboard] (a token only changes when it is refreshed)", token_menus(tok, "INSIGHTS") == ["Dashboard"], token_menus(tok, "INSIGHTS"))
    tok_new, _, _ = kc.token(uname)
    check("S9", "a freshly issued token (what a refresh gives) shows [Dashboard, Events]", token_menus(tok_new, "INSIGHTS") == ["Dashboard", "Events"], token_menus(tok_new, "INSIGHTS"))
    api("PUT", f"/admin/v1/roles/{rid}/menus", sup(), {"menuKeys": []})
    tok_none, _, _ = kc.token(uname)
    check("S9", "a user whose role has no menus has none in a fresh token (the UI shows 'No access')", token_menus(tok_none, "INSIGHTS") == [], token_menus(tok_none, "INSIGHTS"))
    c.s9 = dict(rid=rid, uname=uname, kuid=kuid)


def failures():
    print("\n== failure paths")
    # a person created directly in Keycloak (no console involvement)
    uname = f"e2e-kconly-{RUN}"
    kuid = kc.make_user(uname, f"{uname}@example.org")
    tok, _, _ = kc.token(uname)
    s, b = api("GET", "/admin/v1/me", tok)
    check("F1", "a Keycloak-only person with no roles may call /me (Q4: Keycloak is the source of people) and has no roles", s == 200 and b["data"]["roles"] == [], f"{s} {str(b)[:100]}")
    s, b = api("GET", "/admin/v1/users", tok)
    check("F1", "...but is refused the management endpoints", s == 403, f"{s}")
    s, b = api("GET", f"/admin/v1/users?q={uname}", sup())
    check("F1", "the console lists them, no import step needed", s == 200 and any(u["username"] == uname for u in b["data"]), f"{s} {str(b)[:100]}")
    # role without the /me rows
    name = f"E2E_NOROWS_{RUN.upper()}"
    rid, res = create_role(name, menus=["dashboard"], perms=[("GET", "/v1/insights/**")])
    c.gwa.reload()
    uname2, _, s, b = create_user("norows", [rid])
    k2 = kc.user_id(uname2); kc.created_users.append(k2); kc.set_password(k2)
    tok2, _, _ = kc.token(uname2)
    s, b = api("GET", "/admin/v1/me", tok2, base=GW_A)
    check("F2", "a role WITHOUT the /me permission row is refused at the gateway", s in (401, 403), f"{s} {str(b)[:100]}")
    s, b = api("GET", "/admin/v1/me", tok2)
    check("F2", "the same call straight to the admin service works (why local never shows the problem)", s == 200, f"{s}")
    check("F2", "its sidebar still works: the menus are in the token, no call to the admin service is needed", token_menus(tok2, "INSIGHTS") == ["Dashboard"], token_menus(tok2, "INSIGHTS"))
    # unknown route, unauthenticated, CORS
    s, b = http("GET", f"{GW_A}/v1/does-not-exist", headers=bearer(tok2))
    note("F3", "unknown gateway route answers", f"{s} {str(b)[:80]}")
    s, b = http("GET", f"{GW_A}/admin/v1/me")
    note("F3", "no token at all answers", f"{s} {str(b)[:80]}")
    s, b = http("POST", f"{GW_A}/admin/v1/users", body={}, headers={"Origin": "http://evil.example", **bearer(tok2)})
    check("F4", "a browser POST from an origin not in ALLOWED_ORIGINS is refused", s == 403, f"{s} {str(b)[:80]}")
    s, b = http("POST", f"{GW_A}/admin/v1/users", body={}, headers={"Origin": "http://localhost:3002", **bearer(tok2)})
    check("F4", "the same POST from an allowed origin is judged on its token/permissions instead (not blocked by CORS)", s != 0, f"{s}")


def q3():
    print("\n== Q3 production-style claim path")
    uname, kuid, rname = c.s1["uname"], kc.user_id(c.s1["uname"]), f"E2E_S1_{RUN.upper()}"
    tok, _, _ = kc.token(uname)
    import base64
    claims = json.loads(base64.urlsafe_b64decode(tok.split(".")[1] + "==="))
    note("Q3", "token claims of a console-created user", {"realm_access": claims.get("realm_access"), "resource_access": list((claims.get("resource_access") or {}).keys())})
    c.gwb.reload()  # gateway B started before the test roles existed: make it read the permission rows
    s, b = api("GET", "/v1/insights/lookups/protocols", tok, base=GW_A)
    check("Q3", "gateway A (realm roles, local default): the console-assigned role works", s == 200, f"{s}")
    s, b = api("GET", "/v1/insights/lookups/protocols", tok, base=GW_B)
    check("Q3", "gateway B (client roles, as deployed in k8s): the SAME user is refused", s in (401, 403), f"{s} {str(b)[:100]}")
    # now give the user the CLIENT role on gateway-service
    s, cl = kc.call("GET", "/clients?clientId=gateway-service")
    if not cl:
        s, _ = kc.call("POST", "/clients", {"clientId": "gateway-service", "enabled": True, "publicClient": False, "bearerOnly": True})
        s, cl = kc.call("GET", "/clients?clientId=gateway-service")
        kc.created_client = cl[0]["id"]
        note("Q3", "client gateway-service did not exist locally", "created for the test, removed afterwards")
    cid = cl[0]["id"]
    kc.call("POST", f"/clients/{cid}/roles", {"name": rname})
    s, role = kc.call("GET", f"/clients/{cid}/roles/{rname}")
    kc.call("POST", f"/users/{kuid}/role-mappings/clients/{cid}", [role])
    tok, _, _ = kc.token(uname)
    claims = json.loads(base64.urlsafe_b64decode(tok.split(".")[1] + "==="))
    note("Q3", "after adding the client role, token has", (claims.get("resource_access") or {}).get("gateway-service"))
    s, b = api("GET", "/v1/insights/lookups/protocols", tok, base=GW_B)
    check("Q3", "gateway B: with the client role on gateway-service the user is allowed", s == 200, f"{s} {str(b)[:100]}")
    kc.call("DELETE", f"/clients/{cid}/roles/{rname}")


def s6(skip):
    print("\n== S6 (retired) gateway sync failure")
    note("S6", "retired", "the admin service no longer calls gateway-service's sync; role definitions are created in Keycloak by the service itself (phase 4). A permission change reaches the gateway after its restart")


def cleanup():
    print("\n== cleanup")
    for g in (getattr(c, "gwa", None), getattr(c, "gwb", None)):
        if g:
            g.stop()
    try:
        if getattr(c, "super_id", None):
            psql(f"delete from admin_audit_log where actor_id='{c.super_id}'")
        names = ",".join(f"'{n}'" for n in kc.created_roles)
        if names:
            psql(f"delete from api_permissions where permission_name in ({names})")
    except Exception as e:
        print("  db cleanup problem:", e)
    for uid in kc.created_users:
        kc.delete_user(uid)
    for n in kc.created_roles:
        kc.delete_realm_role(n)
    if kc.created_client:
        kc.call("DELETE", f"/clients/{kc.created_client}")
    kc.restore_direct_grant()
    s, cl = kc.call("GET", "/clients?clientId=cce-admin-ui")
    print("  direct access grants on cce-admin-ui restored to:", cl[0].get("directAccessGrantsEnabled"))
    http("POST", f"{GW_MAIN}/api/permissions/sync-to-keycloak", timeout=60)  # reload the main gateway without the e2e rows
    s, kr = kc.call("GET", "/roles?search=E2E_&max=100")
    left_roles = sum(1 for x in kr if x["name"].startswith("E2E_")) if s == 200 else "?"
    left_rows = psql("select count(*) from api_permissions where permission_name like 'E2E_%'")[0]
    print("  leftovers (Keycloak roles|permission rows):", f"{left_roles}|{left_rows}")
    s, u = kc.call("GET", "/users?search=e2e-&max=100")
    print("  leftover Keycloak users named e2e-*:", sum(1 for x in u if x["username"].startswith("e2e-")) if s == 200 else "?")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--skip-s6", action="store_true")
    ap.add_argument("--json")
    a = ap.parse_args()
    t0 = time.time()
    try:
        kc.enable_direct_grant()
        bootstrap()
        s_setup(); s1(); s2_s3_s4_s5(); phase5(); s7_s8(); s9(); failures(); q3(); s6(a.skip_s6)
    finally:
        cleanup()
    ok = sum(1 for r in RESULTS if r["ok"] is True); bad = [r for r in RESULTS if r["ok"] is False]
    print(f"\n{ok} passed, {len(bad)} failed, {sum(1 for r in RESULTS if r['ok'] is None)} informational  ({time.time() - t0:.0f}s)")
    for r in bad:
        print("  FAILED:", r["scenario"], r["check"], "->", r["detail"])
    if a.json:
        json.dump(RESULTS, open(a.json, "w"), indent=2)
    sys.exit(1 if bad else 0)


if __name__ == "__main__":
    main()

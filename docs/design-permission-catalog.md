# Design — the permission suggestion list (improve/permission-catalog)

**Status: built on stacked branches, not merged** (`improve/permission-catalog-01-service` here, `improve/permission-catalog-02-ui` in
`cce-admin-ui`). It is a proposal for review: the mapping below is traced from the code, the open decisions at the end are not yet
confirmed by Shashank, and changes are expected after review.

## 1. What it is, in one minute

A role's API permissions (`api_permissions` rows: method + URI pattern) are typed by hand today, on the Role → Permissions tab. The list adds
**help, not automation**: the Permissions tab shows one tick per screen ("Compliance", "Events", "Protocols" …). Ticking a screen adds the rows
that screen needs; unticking removes them. **Nothing is saved until the admin presses Save**, and the rows stay ordinary rows that can still be
typed, edited and removed by hand.

It follows the PRD's own words: auto-suggesting permissions is named there as a future enhancement, while *deriving* permissions from menus is
excluded (menus are the soft control, permission rows the hard one: "wrong config is a security issue"). So:

| | Menus | Suggestion list |
|---|---|---|
| Ticking something changes… | what the sidebar shows (soft control) | the rows in the Permissions tab only; Save is still an explicit step (hard control) |
| Menus and permissions | stay independent | the list is keyed like the menus, so the two tabs read alike, but ticking a menu never ticks a permission |

## 2. How it works

1. **Where the list lives.** Fixed in the admin service's code (`PermissionCatalog`), like the menu list. A new read-only endpoint
   `GET /admin/v1/permission-catalog` returns it ([api-reference.md → Permission catalog](api-reference.md#permission-catalog)). SUPER_ADMIN only,
   like everything under `/admin/v1`. It reads no database and exposes no role's rows (so it is not the "cross-role permission catalog" the
   PRD puts out of scope).
2. **Who maintains it.** The developers, in the same release as an API change. Tests keep it honest: unique keys, every row passes the same
   validation as a saved row, every Insights page and the Protocols tab has an entry, nothing under the admin management API is offered, and
   each page's traced areas are pinned (so a change is a visible diff).
3. **What the console does.** On the Permissions tab it loads the list next to the role's saved rows. A screen shows as **ticked** when all its
   rows are present. Rows that belong to no ticked screen show as **custom rows**, editable as before. Ticking adds the screen's missing rows;
   unticking removes the screen's rows that no other ticked screen needs. Save sends the complete set to the unchanged
   `PUT /roles/:id/permissions`.
4. **What does not change.** Who may call what is still decided at the gateway from `api_permissions`; the gateway still reads the rows at
   startup, so a change applies after a gateway restart (the tab now says so).

## 3. The list (traced from the code, 2026-12-02)

Each entry is a screen; its key is the screen's menu key where it has a menu. Every Insights row is `GET /v1/insights/<area>/**` (a whole area),
except one narrow row (see the notes); the areas are what each page's code really calls, including its components (`cce-insights-ui`
`src/api/*`), found by following each page's imports. The senior's table (the screenshots reviewed on 2026-12-02) was compared against this
one: where they differ, this one follows the code (Dashboard calls facilities, not events; no screen calls the hotspots endpoint yet).

| Entry (key) | Menu? | Rows |
|---|---|---|
| `dashboard` | yes | `dashboard`, `deviations`, `facilities` |
| `facilities` | yes | `dashboard`, `facilities` |
| `compliance` | yes | `facilities/*/compliance-summary` (narrow), `lookups`, `protocols` |
| `deviations` | yes | `deviations`, `lookups`, `protocols` |
| `patients` | yes | `facilities/*/compliance-summary` (narrow), `lookups`, `patients`, `protocols` |
| `events` | yes | `events`, `lookups` |
| `ingestion` | yes | `ingestion` |
| `practitioners` | no (open page) | `dashboard`, `lookups`, `practitioners` |
| `intelligence` | no (open page) | `intelligence`, `lookups`, `protocols` |
| `exports` | no (open page) | `exports` |
| `admin-protocols` | yes (admin console) | `GET /admin/v1/me`, `GET` + `POST /v1/protocol/protocol-definitions/**` |

Notes on the choices:
- **Shared areas repeat.** `lookups` (the filter lists), `protocols`, `facilities` and `dashboard` appear under several screens. A row is
  matched by method + pattern, so a shared row is one row however many ticked screens need it.
- **One narrow row, on purpose.** Compliance and Patients call a single facilities endpoint (one facility's compliance summary), so they get
  `GET /v1/insights/facilities/*/compliance-summary`, not the whole `facilities` area: a role given only Compliance no longer reaches the
  Facilities screen's data (ranking, adoption, activity). It follows the senior's proposal of exact URL patterns. The gateway matches with
  Spring's `AntPathMatcher` (`*` = one path segment, the facility id); a unit test checks the pattern with that same class. The other rows stay
  whole areas, because exact patterns per endpoint would break whenever an endpoint is added.
- **What still ticks together.** The panel shows a screen as ticked when all its rows are present, so a screen whose rows are a subset of
  another's is ticked by ticking that one. There are exactly two such pairs, and a test pins them: **Facilities in Dashboard** (Dashboard takes
  the whole `facilities` area, which covers everything Facilities uses) and **Compliance in Patients** (Patients needs everything Compliance
  does). It is true to the access: granting Dashboard really does open Facilities' data. Making them independent would need exact patterns per
  endpoint (the open decision "exact endpoints" below).
- **Open pages have entries too.** Practitioners, Intelligence and Exports have no menu (the UI leaves them open to every signed-in user), but
  their data calls are still checked by the gateway, so a role that should use them needs their rows.
- **Not offered, on purpose:** the admin console's Users, Roles and Menus tabs (SUPER_ADMIN's alone; this service refuses them to every other
  role whatever rows it holds); `PUT`/`PATCH`/`DELETE` of anything the consoles do not use; protocol edit/delete (none in this release).
- **`/admin/v1/me`** is on the Protocols entry because the admin console loads the signed-in profile on every page. Insights makes no call to
  the admin service.

## 4. Risks

- **Wrong mapping.** A missing row means a screen opens but its data call is refused; an extra row means more access than the screen needs.
  Mitigation: the list is traced from code, reviewed by a person, and the admin still sees and edits every row before Save. Not yet checked in a
  browser against the gateway for every screen.
- **Restart delay.** Unchanged: the gateway reads `api_permissions` at startup.
- **Maintenance.** A new API means a new row here; the tests catch malformed rows, not forgotten ones.

## 5. Open decisions (for Shashank; the list is built on the defaults in bold)

1. **Granularity:** **per screen** (as built: one entry per page, keyed like the menus) or per data area (`dashboard`, `facilities`, … as separate
   permissions that screens combine)? Per screen reads better for admins; per area avoids repeating shared rows.
2. **Naming:** entry keys equal menu keys (as built). Align them further with the gateway's permission names (e.g. `COMPLIANCE_READ`)?
3. **Open pages:** **offered as entries without a menu** (as built), or left to a role's "general read" rows?
4. **PRD:** this is a deliberate, small step into the PRD's "auto-suggesting permissions" future enhancement (§2); record it as such.
5. Whether ticking a menu should *offer* its permission (still not derive it). **Not built.**
6. **Exact endpoints:** **whole areas, plus one narrow row** (as built), or an exact URL pattern per endpoint everywhere, as the senior's
   proposal suggests? Exact is stricter (least access) and would also stop Facilities being ticked by Dashboard and Compliance by Patients,
   but every new endpoint then needs a catalog change or the screen's call is refused.

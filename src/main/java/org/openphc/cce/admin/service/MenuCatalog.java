package org.openphc.cce.admin.service;

import java.util.List;
import java.util.Optional;

/**
 * The pages a role can be given, fixed in code (docs/design-keycloak-menus.md). Which pages a role holds lives in Keycloak:
 * each page is a client role {@code menu-<key>} on its console's client, and a console role CONTAINS the menu roles it may see
 * (a composite role), so Keycloak puts them in the person's token by itself. Label, path, icon and order here are what the admin
 * console shows when an admin ticks a role's menus; each console draws its own sidebar from its own copy of this list.
 */
public final class MenuCatalog {

  public static final String CONSOLE_INSIGHTS = "INSIGHTS";
  public static final String CONSOLE_ADMIN = "ADMIN";

  /** The prefix of a menu's Keycloak role name, so menu roles are told apart from any other role on the client. */
  public static final String ROLE_PREFIX = "menu-";

  public record Entry(String key, String console, String label, String path, String icon, int order) {
    public String roleName() {
      return ROLE_PREFIX + key;
    }
  }

  private static final List<Entry> ENTRIES =
      List.of(
          new Entry("dashboard", CONSOLE_INSIGHTS, "Dashboard", "/", "ChartBarIcon", 1),
          new Entry("facilities", CONSOLE_INSIGHTS, "Facilities", "/facilities", "BuildingOffice2Icon", 2),
          new Entry("compliance", CONSOLE_INSIGHTS, "Compliance", "/compliance", "ClipboardDocumentCheckIcon", 3),
          new Entry("deviations", CONSOLE_INSIGHTS, "Deviations", "/deviations", "ExclamationTriangleIcon", 4),
          new Entry("patients", CONSOLE_INSIGHTS, "Patients", "/compliance/patients", "ClipboardDocumentCheckIcon", 5),
          new Entry("events", CONSOLE_INSIGHTS, "Events", "/events", "SignalIcon", 6),
          new Entry("ingestion", CONSOLE_INSIGHTS, "Ingestion", "/ingestion", "CogIcon", 7),
          new Entry("admin-users", CONSOLE_ADMIN, "Users", "/users", "UsersIcon", 1),
          new Entry("admin-roles", CONSOLE_ADMIN, "Roles", "/roles", "ShieldCheckIcon", 2),
          new Entry("admin-menus", CONSOLE_ADMIN, "Menus", "/menus", "Bars3Icon", 3),
          new Entry("admin-protocols", CONSOLE_ADMIN, "Protocols", "/protocols", "DocumentTextIcon", 4));

  private MenuCatalog() {}

  /** Insights pages first, then the admin console's tabs, each in sidebar order. */
  public static List<Entry> all() {
    return ENTRIES;
  }

  public static Optional<Entry> byKey(String key) {
    return ENTRIES.stream().filter(e -> e.key().equals(key)).findFirst();
  }

  public static List<Entry> forConsole(String console) {
    return ENTRIES.stream().filter(e -> e.console().equals(console)).toList();
  }
}

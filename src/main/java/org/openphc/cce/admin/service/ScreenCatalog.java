package org.openphc.cce.admin.service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The screens a role can be given, fixed in code (docs/api-reference.md → Screens, docs/architecture-overview.md §3.6). A screen is
 * what an admin ticks on a role's Access tab: it shows a menu (if it has one) and carries the exact API calls the screen makes,
 * which become the role's generated gateway rows. The list was traced from what the consoles call; a new call on a screen
 * changes this catalog in the same release, and the next start repairs the roles that already have generated rows.
 */
public final class ScreenCatalog {

  public static final String GROUP_INSIGHTS = MenuCatalog.CONSOLE_INSIGHTS;
  public static final String GROUP_ADMIN = MenuCatalog.CONSOLE_ADMIN;

  /** The category prefix of a generated gateway row: {@code screen:<key of the screen that needs it>}. */
  public static final String CATEGORY_PREFIX = "screen:";

  public static final String PROTOCOLS = "admin-protocols";
  public static final String PROTOCOLS_VIEW = "admin-protocols:view";

  /** One API call: this role may call {@code method} on {@code uriPattern}. */
  public record Row(String method, String uriPattern, String description) {
    public String key() {
      return ScreenCatalog.key(method, uriPattern);
    }
  }

  /**
   * One screen or action. {@code menuKey} is null for a data-only screen and for an action; {@code parent} is the screen an
   * action belongs to (null for a screen).
   */
  public record Screen(String key, String group, String label, String menuKey, String parent, List<Row> rows) {
    public boolean isAction() {
      return parent != null;
    }

    public boolean isDataOnly() {
      return menuKey == null && parent == null && GROUP_INSIGHTS.equals(group);
    }
  }

  private static final String INSIGHTS = "/v1/insights/";
  private static final String PROTOCOL_DEFS = "/v1/protocol/protocol-definitions";

  /** The two header filters every Insights screen needs; written once per role. */
  private static final List<Row> HEADER_LOOKUPS =
      List.of(
          new Row("GET", INSIGHTS + "lookups/districts", "Insights header filter: districts"),
          new Row("GET", INSIGHTS + "lookups/facilities", "Insights header filter: facilities"));

  private static final List<Screen> SCREENS =
      List.of(
          insights("dashboard", "Dashboard", true,
              "dashboard/overview", "dashboard/referrals", "deviations/kpis", "facilities/activity-summary",
              "facilities/adoption", "facilities/ranking"),
          insights("facilities", "Facilities", true,
              "dashboard/referrals", "facilities/activity-summary", "facilities/activity-detail", "facilities/adoption",
              "facilities/ranking"),
          insights("compliance", "Compliance", true,
              "lookups/protocols", "protocols/compliance-summary", "protocols/*/compliance-summary",
              "protocols/*/action-order", "protocols/*/step-analytics", "protocols/*/completion-funnel",
              "protocols/*/enrollment-trends", "protocols/*/outcome-distribution"),
          insights("deviations", "Deviations", true,
              "deviations", "deviations/kpis", "deviations/trends", "deviations/by-action", "deviations/by-facility",
              "lookups/protocols", "protocols/*/action-order"),
          insights("patients", "Patients", true,
              "lookups/protocols", "protocols/*/patients", "protocols/*/action-order", "patients/*/compliance-timeline",
              "patients/*/deviations", "patients/*/intelligence-deliveries", "patients/*/protocol-tracking",
              "patients/*/protocol-tracking/*"),
          insights("events", "Events", true,
              "events/summary", "events/trends", "events/by-resource-type", "events/by-facility", "events/zero-match"),
          insights("ingestion", "Ingestion", true,
              "ingestion/funnel", "ingestion/last-event", "ingestion/rejections", "ingestion/source-quality",
              "ingestion/pipeline-loss"),
          insights("practitioners", "Practitioners", false,
              "dashboard/compliance-summary", "lookups/protocols", "practitioners/ranking"),
          insights("intelligence", "Intelligence", false,
              "intelligence/summary", "lookups/protocols", "protocols/*/action-order"),
          insights("exports", "Exports", false, "exports/compliance-report"),
          new Screen("admin-users", GROUP_ADMIN, "Users", "admin-users", null, List.of()),
          new Screen("admin-roles", GROUP_ADMIN, "Roles", "admin-roles", null, List.of()),
          new Screen(PROTOCOLS, GROUP_ADMIN, "Protocols", PROTOCOLS, null, viewRows()),
          new Screen(PROTOCOLS_VIEW, GROUP_ADMIN, "View protocols", null, PROTOCOLS, viewRows()),
          new Screen(
              "admin-protocols:upload", GROUP_ADMIN, "Upload a protocol", null, PROTOCOLS,
              List.of(new Row("POST", PROTOCOL_DEFS, "Protocols: upload"))),
          new Screen(
              "admin-protocols:retire", GROUP_ADMIN, "Retire a protocol", null, PROTOCOLS,
              List.of(new Row("POST", PROTOCOL_DEFS + "/*/retire", "Protocols: retire"))),
          new Screen(
              "admin-protocols:reindex", GROUP_ADMIN, "Reindex a protocol", null, PROTOCOLS,
              List.of(new Row("POST", PROTOCOL_DEFS + "/*/rebuild-index", "Protocols: reindex"))));

  private ScreenCatalog() {}

  /** Every screen and action, in catalog order (Insights screens, then the admin console's). */
  public static List<Screen> all() {
    return SCREENS;
  }

  public static Optional<Screen> byKey(String key) {
    return SCREENS.stream().filter(s -> s.key().equals(key)).findFirst();
  }

  public static List<String> allKeys() {
    return SCREENS.stream().map(Screen::key).toList();
  }

  /** The known keys among {@code keys}, without duplicates, in catalog order. */
  public static List<String> inCatalogOrder(Collection<String> keys) {
    return SCREENS.stream().map(Screen::key).filter(keys::contains).toList();
  }

  /** {@code keys} in catalog order, plus {@code admin-protocols:view} whenever {@code admin-protocols} is held. */
  public static List<String> withImplied(Collection<String> keys) {
    List<String> wanted = new ArrayList<>(keys);
    if (wanted.contains(PROTOCOLS) && !wanted.contains(PROTOCOLS_VIEW)) {
      wanted.add(PROTOCOLS_VIEW);
    }
    return inCatalogOrder(wanted);
  }

  /** What one screen needs: the header filters (Insights screens) and its own rows. */
  public static List<Row> rowsOf(Screen screen) {
    if (!GROUP_INSIGHTS.equals(screen.group())) {
      return screen.rows();
    }
    List<Row> rows = new ArrayList<>(HEADER_LOOKUPS);
    rows.addAll(screen.rows());
    return rows;
  }

  /** A row a set of screens needs, with the category it is stored under. */
  public record Needed(Row row, String category) {}

  /**
   * Every row the given screens need, once each, in catalog order; the category is {@code screen:<key of the first screen, in
   * catalog order, that needs it>}. {@code admin-protocols:view} is implied by {@code admin-protocols}.
   */
  public static List<Needed> neededRows(Collection<String> screenKeys) {
    List<String> keys = withImplied(screenKeys);
    Map<String, Needed> needed = new LinkedHashMap<>();
    for (Screen screen : SCREENS) {
      if (!keys.contains(screen.key())) {
        continue;
      }
      for (Row row : rowsOf(screen)) {
        needed.putIfAbsent(row.key(), new Needed(row, CATEGORY_PREFIX + screen.key()));
      }
    }
    return List.copyOf(needed.values());
  }

  static String key(String method, String uriPattern) {
    return method + " " + uriPattern;
  }

  private static List<Row> viewRows() {
    return List.of(
        new Row("GET", PROTOCOL_DEFS, "Protocols: list"), new Row("GET", PROTOCOL_DEFS + "/*", "Protocols: detail"));
  }

  private static Screen insights(String key, String label, boolean hasMenu, String... paths) {
    List<Row> rows = new ArrayList<>();
    for (String path : paths) {
      rows.add(new Row("GET", INSIGHTS + path, label + ": " + path));
    }
    return new Screen(key, GROUP_INSIGHTS, label, hasMenu ? key : null, null, List.copyOf(rows));
  }
}

package org.openphc.cce.admin.service;

import java.util.List;
import java.util.Optional;

/**
 * The suggestion list for a role's API permissions, fixed in code (docs/design-permission-catalog.md): one entry per screen, each with
 * the permission rows that screen needs. The admin console shows the entries as ticks on a role's Permissions tab; ticking one adds its
 * rows to the role's rows, and nothing is saved until the admin presses Save. It SUGGESTS, it never derives: ticking a menu does not
 * touch permissions (menus are the soft control, permission rows the hard one), and a role's rows stay plain {@code api_permissions}
 * rows that can still be typed, edited and removed by hand.
 *
 * <p>An entry's key is the menu key of the screen it belongs to ({@link MenuCatalog}) where there is one; screens that have no
 * menu (they are open to every signed-in user in the UI, but their data calls are still guarded by the gateway) have no menu key.
 * The rows were traced from the code of the consoles: each Insights page's API calls, including those made by its components, in
 * {@code cce-insights-ui}; the Protocols tab's calls in {@code cce-admin-ui}. A new API call means a new row here, in the same release.
 *
 * <p>Deliberately not offered: the admin console's Users, Roles and Menus tabs (they are SUPER_ADMIN's alone, enforced by this service
 * whatever rows a role holds), and any write or delete the consoles do not use.
 */
public final class PermissionCatalog {

  public static final String GROUP_INSIGHTS = "INSIGHTS";
  public static final String GROUP_ADMIN = "ADMIN";

  /** One permission row: the role may call {@code httpMethod} on {@code uriPattern} (the shape of {@code api_permissions}). */
  public record Row(String httpMethod, String uriPattern, String description, String category) {}

  /** One screen: its rows, and the menu key it belongs to (null for a screen without a menu). */
  public record Entry(String key, String group, String label, String description, String menuKey, List<Row> rows) {}

  private static final String INSIGHTS = "Insights";
  private static final String PROTOCOL = "Protocol";
  private static final String ADMIN = "Admin";

  // ---- the data areas of insights-service, as the gateway sees them (/v1/insights/<area>/**) -------------------------------
  private static final Row DASHBOARD = insights("dashboard", "Dashboard overview, compliance summary and referrals");
  private static final Row DEVIATIONS = insights("deviations", "Deviations: figures, trends and records");
  private static final Row EVENTS = insights("events", "Event volume, trends and KPIs");
  private static final Row EXPORTS = insights("exports", "Compliance report export (JSON or CSV)");
  private static final Row FACILITIES = insights("facilities", "Facility analytics, adoption, activity and compliance summaries");
  /**
   * Narrower than an area, on purpose: Compliance and Patients call only this one facilities endpoint (one facility's compliance
   * summary), so they get that and not the rest of {@code /facilities}. The gateway matches rules with Spring's AntPathMatcher, in which
   * {@code *} stands for exactly one path segment, here the facility id.
   */
  private static final Row FACILITY_COMPLIANCE_SUMMARY =
      new Row("GET", "/v1/insights/facilities/*/compliance-summary", "Compliance summary of one facility", INSIGHTS);
  private static final Row INGESTION = insights("ingestion", "Ingestion funnel, rejections, source quality and pipeline loss");
  private static final Row INTELLIGENCE = insights("intelligence", "Intelligence deliveries summary");
  private static final Row LOOKUPS = insights("lookups", "Filter lists: protocols, facilities, districts, practitioners, sources, patients");
  private static final Row PATIENTS = insights("patients", "Patient timelines, protocol tracking, events, deviations and referrals");
  private static final Row PRACTITIONERS = insights("practitioners", "Practitioner ranking");
  private static final Row PROTOCOLS = insights("protocols", "Protocol compliance, step analytics and completion funnels");

  private static final List<Entry> ENTRIES =
      List.of(
          // Insights pages that have a menu: key = menu key, in sidebar order.
          new Entry("dashboard", GROUP_INSIGHTS, "Dashboard", "The Insights dashboard", "dashboard", List.of(DASHBOARD, DEVIATIONS, FACILITIES)),
          new Entry("facilities", GROUP_INSIGHTS, "Facilities", "Facility analytics and adoption", "facilities", List.of(DASHBOARD, FACILITIES)),
          new Entry("compliance", GROUP_INSIGHTS, "Compliance", "Compliance overview and protocol analytics", "compliance", List.of(FACILITY_COMPLIANCE_SUMMARY, LOOKUPS, PROTOCOLS)),
          new Entry("deviations", GROUP_INSIGHTS, "Deviations", "Deviation analytics", "deviations", List.of(DEVIATIONS, LOOKUPS, PROTOCOLS)),
          new Entry("patients", GROUP_INSIGHTS, "Patients", "Patient list and patient detail", "patients", List.of(FACILITY_COMPLIANCE_SUMMARY, LOOKUPS, PATIENTS, PROTOCOLS)),
          new Entry("events", GROUP_INSIGHTS, "Events", "Event volume", "events", List.of(EVENTS, LOOKUPS)),
          new Entry("ingestion", GROUP_INSIGHTS, "Ingestion", "Ingestion pipeline", "ingestion", List.of(INGESTION)),
          // Insights pages without a menu: open in the UI, but their data calls are guarded by the gateway like any other.
          new Entry("practitioners", GROUP_INSIGHTS, "Practitioners (no menu)", "Practitioner analytics, a page without a menu entry", null, List.of(DASHBOARD, LOOKUPS, PRACTITIONERS)),
          new Entry("intelligence", GROUP_INSIGHTS, "Intelligence (no menu)", "Intelligence page, a page without a menu entry", null, List.of(INTELLIGENCE, LOOKUPS, PROTOCOLS)),
          new Entry("exports", GROUP_INSIGHTS, "Exports (no menu)", "Compliance report export page, a page without a menu entry", null, List.of(EXPORTS)),
          // The admin console's Protocols tab: the only admin tab other than SUPER_ADMIN's own that a role may hold.
          new Entry(
              "admin-protocols",
              GROUP_ADMIN,
              "Protocols",
              "The admin console's Protocols tab: list, view, upload and retire protocol definitions",
              "admin-protocols",
              List.of(
                  new Row("GET", "/admin/v1/me", "Signed-in profile, loaded by the admin console", ADMIN),
                  new Row("GET", "/v1/protocol/protocol-definitions/**", "View protocol definitions", PROTOCOL),
                  new Row("POST", "/v1/protocol/protocol-definitions/**", "Upload and retire protocol definitions", PROTOCOL))));

  private PermissionCatalog() {}

  /** Insights screens first (those with a menu in sidebar order, then those without), then the admin console's. */
  public static List<Entry> all() {
    return ENTRIES;
  }

  public static Optional<Entry> byKey(String key) {
    return ENTRIES.stream().filter(e -> e.key().equals(key)).findFirst();
  }

  private static Row insights(String area, String description) {
    return new Row("GET", "/v1/insights/" + area + "/**", description, INSIGHTS);
  }
}

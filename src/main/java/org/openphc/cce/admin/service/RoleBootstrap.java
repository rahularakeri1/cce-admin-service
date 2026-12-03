package org.openphc.cce.admin.service;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * At startup, makes sure the console roles exist in Keycloak (docs/design-keycloak-menus.md, phase 6), best effort — a failure is
 * logged and the next start tries again:
 *
 * <ol>
 *   <li>{@code SUPER_ADMIN} exists and is flagged as a console role and a system role (it was a seeded database row before);
 *   <li>the first time only, copies every row of the old {@code roles} table into Keycloak as a flagged role (display name,
 *       description, system flag, created/updated). Nothing already set on a Keycloak role is overwritten, and the table is only
 *       read, so running again changes nothing.
 * </ol>
 *
 * Runs before {@link MenuRoleProvisioner}, which needs {@code SUPER_ADMIN} to exist.
 */
@Component
public class RoleBootstrap {

  private static final Logger log = LoggerFactory.getLogger(RoleBootstrap.class);

  static final String SUPER_ADMIN = "SUPER_ADMIN";
  static final String SUPER_ADMIN_DISPLAY = "Super Administrator";
  static final String SUPER_ADMIN_DESCRIPTION =
      "Full access to the admin console and every menu. System role: cannot be renamed or deleted.";

  private final RoleDirectory roles;
  private final JdbcTemplate jdbc;

  public RoleBootstrap(RoleDirectory roles, JdbcTemplate jdbc) {
    this.roles = roles;
    this.jdbc = jdbc;
  }

  /** {@code @Order} on the method: Spring orders event listeners by it, not by the class. */
  @EventListener(ApplicationReadyEvent.class)
  @Order(1)
  public void onStartup() {
    try {
      run();
    } catch (RuntimeException e) {
      log.warn("Could not set up the console roles in Keycloak yet (the next start retries): {}", e.getMessage());
    }
  }

  /** The two steps above; throws on a Keycloak failure. */
  public void run() {
    copyFromOldTable();
    if (roles.ensureConsoleRole(SUPER_ADMIN, SUPER_ADMIN_DISPLAY, SUPER_ADMIN_DESCRIPTION, true, null, null)) {
      log.info("Role {} is set up in Keycloak as the system console role", SUPER_ADMIN);
    }
  }

  private void copyFromOldTable() {
    Boolean present = jdbc.queryForObject("select to_regclass('public.roles') is not null", Boolean.class);
    if (!Boolean.TRUE.equals(present)) {
      return;
    }
    List<Map<String, Object>> rows =
        jdbc.queryForList("select name, display_name, description, is_system, created_at, updated_at from roles order by name");
    for (Map<String, Object> row : rows) {
      String name = (String) row.get("name");
      boolean changed =
          roles.ensureConsoleRole(
              name,
              (String) row.get("display_name"),
              (String) row.get("description"),
              Boolean.TRUE.equals(row.get("is_system")),
              offset(row.get("created_at")),
              offset(row.get("updated_at")));
      if (changed) {
        log.info("Copied role {} from the roles table into Keycloak", name);
      }
    }
  }

  private static OffsetDateTime offset(Object value) {
    if (value instanceof OffsetDateTime o) {
      return o;
    }
    if (value instanceof java.sql.Timestamp t) {
      return t.toInstant().atOffset(java.time.ZoneOffset.UTC);
    }
    return null;
  }
}

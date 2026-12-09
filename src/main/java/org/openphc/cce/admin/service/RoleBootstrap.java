package org.openphc.cce.admin.service;

import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * At startup, makes sure {@code SUPER_ADMIN} exists in Keycloak, is flagged as a console role and a system role, and holds every
 * menu (docs/architecture-overview.md §8), best effort — a failure is logged and the next start tries again. A {@code SUPER_ADMIN}
 * made by an older bootstrap script has no flags; a new environment has none at all. Nothing already set on the role is
 * overwritten; a menu added to the catalog in a release is added to it.
 *
 * <p>Runs before {@link UserMenuSync}'s startup re-sync, so the holders' copies include those menus.
 */
@Component
public class RoleBootstrap {

  private static final Logger log = LoggerFactory.getLogger(RoleBootstrap.class);

  static final String SUPER_ADMIN = "SUPER_ADMIN";
  static final String SUPER_ADMIN_DISPLAY = "Super Administrator";
  static final String SUPER_ADMIN_DESCRIPTION =
      "Full access to the admin console and every menu. System role: cannot be renamed or deleted.";

  private final RoleDirectory roles;
  private final RoleMenus roleMenus;

  public RoleBootstrap(RoleDirectory roles, RoleMenus roleMenus) {
    this.roles = roles;
    this.roleMenus = roleMenus;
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

  /** Makes SUPER_ADMIN a flagged system console role holding every menu; throws on a Keycloak failure. */
  public void run() {
    if (roles.ensureConsoleRole(SUPER_ADMIN, SUPER_ADMIN_DISPLAY, SUPER_ADMIN_DESCRIPTION, true)) {
      log.info("Role {} is set up in Keycloak as the system console role", SUPER_ADMIN);
    }
    List<String> held = roleMenus.keysOf(SUPER_ADMIN);
    List<String> missing = MenuCatalog.all().stream().map(MenuCatalog.Entry::key).filter(k -> !held.contains(k)).toList();
    if (!missing.isEmpty()) {
      roleMenus.add(SUPER_ADMIN, missing);
      log.info("{} now holds menus {}", SUPER_ADMIN, missing);
    }
  }
}

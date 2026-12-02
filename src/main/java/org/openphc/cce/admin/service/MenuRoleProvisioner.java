package org.openphc.cce.admin.service;

import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * At startup, keeps the menus in Keycloak complete (docs/design-keycloak-menus.md), best effort — a failure is logged and the
 * next start tries again:
 *
 * <ol>
 *   <li>creates every page's {@code menu-<key>} client role that is missing;
 *   <li>makes SUPER_ADMIN hold every page, so a page added in a release reaches SUPER_ADMIN by itself.
 * </ol>
 *
 * <p>The one-time copy of the old {@code role_menus} table into Keycloak was done by the previous version (phase 3), which
 * must have run once before the version that drops the table (Flyway V9).
 */
@Component
public class MenuRoleProvisioner {

  private static final Logger log = LoggerFactory.getLogger(MenuRoleProvisioner.class);
  private static final String SUPER_ADMIN = "SUPER_ADMIN";

  private final MenuRoles menuRoles;

  public MenuRoleProvisioner(MenuRoles menuRoles) {
    this.menuRoles = menuRoles;
  }

  /** {@code @Order} on the method: Spring orders event listeners by it, not by the class. */
  @EventListener(ApplicationReadyEvent.class)
  @Order(2)
  public void onStartup() {
    try {
      run();
    } catch (RuntimeException e) {
      log.warn("Could not put the menus into Keycloak yet (the next start retries): {}", e.getMessage());
    }
  }

  /** The two steps above; throws on a Keycloak failure. */
  public void run() {
    menuRoles.ensureMenuRolesExist();
    List<String> held = menuRoles.keysOf(SUPER_ADMIN);
    List<String> missing = MenuCatalog.all().stream().map(MenuCatalog.Entry::key).filter(k -> !held.contains(k)).toList();
    if (!missing.isEmpty()) {
      menuRoles.add(SUPER_ADMIN, missing);
      log.info("SUPER_ADMIN now holds menus {}", missing);
    }
  }
}

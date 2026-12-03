package org.openphc.cce.admin.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * At startup, makes sure {@code SUPER_ADMIN} exists in Keycloak and is flagged as a console role and a system role (docs/design-
 * keycloak-menus.md, phase 6), best effort — a failure is logged and the next start tries again. A {@code SUPER_ADMIN} made by an
 * older bootstrap script has no flags; a new environment has none at all. Nothing already set on the role is overwritten.
 *
 * <p>The copy of the old {@code roles} table into Keycloak, which the phase-6 version did here, is gone with the table (Flyway
 * V10): run that version once before this one on an environment that still has roles in the table.
 *
 * <p>Runs before {@link MenuRoleProvisioner}, which needs {@code SUPER_ADMIN} to exist.
 */
@Component
public class RoleBootstrap {

  private static final Logger log = LoggerFactory.getLogger(RoleBootstrap.class);

  static final String SUPER_ADMIN = "SUPER_ADMIN";
  static final String SUPER_ADMIN_DISPLAY = "Super Administrator";
  static final String SUPER_ADMIN_DESCRIPTION =
      "Full access to the admin console and every menu. System role: cannot be renamed or deleted.";

  private final RoleDirectory roles;

  public RoleBootstrap(RoleDirectory roles) {
    this.roles = roles;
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

  /** Makes SUPER_ADMIN a flagged system console role; throws on a Keycloak failure. */
  public void run() {
    if (roles.ensureConsoleRole(SUPER_ADMIN, SUPER_ADMIN_DISPLAY, SUPER_ADMIN_DESCRIPTION, true)) {
      log.info("Role {} is set up in Keycloak as the system console role", SUPER_ADMIN);
    }
  }
}

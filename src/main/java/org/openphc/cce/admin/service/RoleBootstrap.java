package org.openphc.cce.admin.service;

import java.util.List;
import org.openphc.cce.admin.client.KeycloakGateway;
import org.openphc.cce.admin.entity.Role;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * At startup, makes sure {@code SUPER_ADMIN} exists in Keycloak, is flagged as a console role and a system role, and holds every
 * screen: every menu, the Protocols actions and the data-only screens (docs/architecture-overview.md §8); makes sure every console role has its group, and moves a user who holds a console role
 * directly (given in Keycloak's own screens) into that group (§3.3), best effort — a failure is logged and the next start tries again. A {@code SUPER_ADMIN}
 * made by an older bootstrap script has no flags; a new environment has none at all. Nothing already set on the role is
 * overwritten; a menu added to the catalog in a release is added to it.
 *
 * <p>Runs once at start. It is not a timer: Keycloak reads the groups when it builds each token, so there is nothing to keep in step.
 */
@Component
public class RoleBootstrap {

  private static final Logger log = LoggerFactory.getLogger(RoleBootstrap.class);

  static final String SUPER_ADMIN = "SUPER_ADMIN";
  static final String SUPER_ADMIN_DISPLAY = "Super Administrator";
  static final String SUPER_ADMIN_DESCRIPTION =
      "Full access to the admin console and every menu. System role: cannot be renamed or deleted.";

  private final RoleDirectory roles;
  private final RoleScreens roleScreens;
  private final KeycloakGateway keycloak;

  public RoleBootstrap(RoleDirectory roles, RoleScreens roleScreens, KeycloakGateway keycloak) {
    this.roles = roles;
    this.roleScreens = roleScreens;
    this.keycloak = keycloak;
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
    repairGroups();
    List<String> held = roleScreens.keysOf(SUPER_ADMIN);
    List<String> missing = ScreenCatalog.allKeys().stream().filter(k -> !held.contains(k)).toList();
    if (!missing.isEmpty()) {
      roleScreens.add(SUPER_ADMIN, missing);
      log.info("{} now holds screens {}", SUPER_ADMIN, missing);
    }
  }

  /**
   * Gives every console role its group, and moves each user who holds a console role directly into the group of that role. A
   * user who only holds the role directly would have the permission but no menus. Safe to repeat: it changes nothing once
   * every role and user is in place. Throws on a Keycloak failure.
   */
  void repairGroups() {
    for (Role role : roles.findAll()) {
      keycloak.ensureRoleGroup(role.getName());
      for (String userId : keycloak.directHoldersOf(role.getName())) {
        keycloak.assignRoles(userId, List.of(role.getName()));
        keycloak.removeDirectRoles(userId, List.of(role.getName()));
        log.info("User {} held role {} directly; moved into its group", userId, role.getName());
      }
    }
  }
}

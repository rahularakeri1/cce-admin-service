package org.openphc.cce.admin.service;

import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import org.openphc.cce.admin.client.KeycloakGateway;
import org.openphc.cce.admin.client.KeycloakRole;
import org.openphc.cce.admin.client.KeycloakUser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Keeps each user's menu copy right (docs/architecture-overview.md §3.3). A user's menus are every menu of every console role they
 * hold, split by console into the multi-valued user attributes {@code cce_insights_menus} and {@code cce_admin_menus}, which the
 * realm's mappers put into the token.
 *
 * <p>The copy is derived, so writing it never fails the change that caused it: a failure is logged, and the full re-sync (at
 * startup and every {@code MENU_SYNC_INTERVAL}) writes it. Only copies that differ are written.
 */
@Component
public class UserMenuSync {

  public static final String ATTR_INSIGHTS_MENUS = "cce_insights_menus";
  public static final String ATTR_ADMIN_MENUS = "cce_admin_menus";

  private static final Logger log = LoggerFactory.getLogger(UserMenuSync.class);

  private final KeycloakGateway keycloak;
  private final RoleList roleList;

  public UserMenuSync(KeycloakGateway keycloak, RoleList roleList) {
    this.keycloak = keycloak;
    this.roleList = roleList;
  }

  /** At startup, after RoleBootstrap has given SUPER_ADMIN every menu. */
  @EventListener(ApplicationReadyEvent.class)
  @Order(2)
  public void onStartup() {
    syncAllQuietly();
  }

  @Scheduled(fixedDelayString = "${menus.sync-interval:5m}", initialDelayString = "${menus.sync-interval:5m}")
  public void onSchedule() {
    syncAllQuietly();
  }

  private void syncAllQuietly() {
    try {
      int written = syncAll();
      if (written > 0) {
        log.info("Menu re-sync: wrote the menus of {} user(s)", written);
      }
    } catch (RuntimeException e) {
      log.warn("Menu re-sync failed (the next one retries): {}", e.getMessage());
    }
  }

  /** Re-syncs every user: rewrites each copy that differs, and removes the copy from users with no console role. */
  public int syncAll() {
    return sync(id -> true);
  }

  /** After a role's menus were saved: re-syncs the users who hold it. Never throws. */
  public void syncHoldersOf(String roleName) {
    try {
      Set<String> holders = new HashSet<>(keycloak.usersInRole(roleName));
      if (!holders.isEmpty()) {
        sync(holders::contains);
      }
    } catch (RuntimeException e) {
      log.warn("Could not update the menus of the users holding {} (the next re-sync does): {}", roleName, e.getMessage());
    }
  }

  /** After a user was created or their roles changed: rewrites that user's copy. Never throws. */
  public void syncUser(String keycloakUserId) {
    try {
      Map<String, KeycloakRole> consoleRoles = consoleRoles();
      KeycloakUser user = keycloak.getUser(keycloakUserId).orElse(null);
      if (user != null) {
        writeIfChanged(user, menusFor(keycloak.rolesOf(keycloakUserId), consoleRoles));
      }
    } catch (RuntimeException e) {
      log.warn("Could not update the menus of user {} (the next re-sync does): {}", keycloakUserId, e.getMessage());
    }
  }

  /** Re-syncs the users the filter accepts; returns how many copies were written. A failed user write is logged and skipped. */
  private int sync(Predicate<String> users) {
    Map<String, KeycloakRole> consoleRoles = consoleRoles();
    Map<String, Set<String>> rolesByUser = new LinkedHashMap<>();
    for (String role : consoleRoles.keySet()) {
      for (String userId : keycloak.usersInRole(role)) {
        rolesByUser.computeIfAbsent(userId, u -> new HashSet<>()).add(role);
      }
    }
    int written = 0;
    for (KeycloakUser user : keycloak.listUsers()) {
      if (!users.test(user.id())) {
        continue;
      }
      try {
        if (writeIfChanged(user, menusFor(rolesByUser.getOrDefault(user.id(), Set.of()), consoleRoles))) {
          written++;
        }
      } catch (RuntimeException e) {
        log.warn("Could not update the menus of user {} (the next re-sync does): {}", user.username(), e.getMessage());
      }
    }
    return written;
  }

  private Map<String, KeycloakRole> consoleRoles() {
    Map<String, KeycloakRole> byName = new LinkedHashMap<>();
    for (KeycloakRole r : roleList.all()) {
      if (RoleDirectory.isConsoleRole(r)) {
        byName.put(r.name(), r);
      }
    }
    return byName;
  }

  /** The user's copy: attribute name -> menu keys of that console, in catalog order. */
  static Map<String, List<String>> menusFor(Collection<String> roleNames, Map<String, KeycloakRole> consoleRoles) {
    Set<String> keys = new HashSet<>();
    for (String name : roleNames) {
      KeycloakRole role = consoleRoles.get(name);
      if (role != null) {
        keys.addAll(RoleMenus.keysOf(role));
      }
    }
    Map<String, List<String>> copy = new LinkedHashMap<>();
    copy.put(ATTR_INSIGHTS_MENUS, keysOfConsole(MenuCatalog.CONSOLE_INSIGHTS, keys));
    copy.put(ATTR_ADMIN_MENUS, keysOfConsole(MenuCatalog.CONSOLE_ADMIN, keys));
    return copy;
  }

  private static List<String> keysOfConsole(String console, Set<String> keys) {
    return MenuCatalog.forConsole(console).stream().map(MenuCatalog.Entry::key).filter(keys::contains).toList();
  }

  private boolean writeIfChanged(KeycloakUser user, Map<String, List<String>> copy) {
    boolean same = copy.entrySet().stream().allMatch(e -> Objects.equals(user.values(e.getKey()), e.getValue()));
    if (same) {
      return false;
    }
    keycloak.setAttributeValues(user.id(), copy);
    return true;
  }
}

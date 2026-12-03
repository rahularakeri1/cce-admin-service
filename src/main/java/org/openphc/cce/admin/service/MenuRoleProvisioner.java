package org.openphc.cce.admin.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.openphc.cce.admin.client.KeycloakGateway;
import org.openphc.cce.admin.entity.Menu;
import org.openphc.cce.admin.entity.Role;
import org.openphc.cce.admin.entity.RoleMenu;
import org.openphc.cce.admin.repository.MenuRepository;
import org.openphc.cce.admin.repository.RoleMenuRepository;
import org.openphc.cce.admin.repository.RoleRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * At startup, puts the menus into Keycloak (docs/design-keycloak-menus.md §7), best effort — a failure is logged and the next
 * start tries again:
 *
 * <ol>
 *   <li>creates every page's {@code menu-<key>} client role that is missing;
 *   <li>the first time only (SUPER_ADMIN holds no menu role yet), copies each role's menus from the old {@code role_menus}
 *       table into Keycloak;
 *   <li>makes SUPER_ADMIN hold every page, so a page added in a release reaches SUPER_ADMIN by itself.
 * </ol>
 *
 * <p>"First time" is safe to judge by SUPER_ADMIN: once copied, SUPER_ADMIN can never be saved with fewer than all menus
 * (RoleService), so the copy never runs again and never overwrites what admins changed since. The old tables are only read.
 */
@Component
public class MenuRoleProvisioner {

  private static final Logger log = LoggerFactory.getLogger(MenuRoleProvisioner.class);
  private static final String SUPER_ADMIN = "SUPER_ADMIN";

  private final MenuRoles menuRoles;
  private final KeycloakGateway keycloak;
  private final RoleRepository roleRepository;
  private final RoleMenuRepository roleMenuRepository;
  private final MenuRepository menuRepository;

  public MenuRoleProvisioner(
      MenuRoles menuRoles,
      KeycloakGateway keycloak,
      RoleRepository roleRepository,
      RoleMenuRepository roleMenuRepository,
      MenuRepository menuRepository) {
    this.menuRoles = menuRoles;
    this.keycloak = keycloak;
    this.roleRepository = roleRepository;
    this.roleMenuRepository = roleMenuRepository;
    this.menuRepository = menuRepository;
  }

  @EventListener(ApplicationReadyEvent.class)
  public void onStartup() {
    try {
      run();
    } catch (RuntimeException e) {
      log.warn("Could not put the menus into Keycloak yet (the next start retries): {}", e.getMessage());
    }
  }

  /** The three steps above; throws on a Keycloak failure. */
  @Transactional(readOnly = true)
  public void run() {
    menuRoles.ensureMenuRolesExist();
    if (menuRoles.keysOf(SUPER_ADMIN).isEmpty()) {
      copyFromOldTables();
    }
    List<String> held = menuRoles.keysOf(SUPER_ADMIN);
    List<String> missing = MenuCatalog.all().stream().map(MenuCatalog.Entry::key).filter(k -> !held.contains(k)).toList();
    if (!missing.isEmpty()) {
      menuRoles.add(SUPER_ADMIN, missing);
      log.info("SUPER_ADMIN now holds menus {}", missing);
    }
  }

  private void copyFromOldTables() {
    Map<UUID, String> keyByMenu = menuRepository.findAll().stream().collect(Collectors.toMap(Menu::getId, Menu::getMenuKey));
    Map<UUID, Role> roles = roleRepository.findAll().stream().collect(Collectors.toMap(Role::getId, Function.identity()));
    Map<Role, List<String>> keysByRole = new LinkedHashMap<>();
    for (RoleMenu rm : roleMenuRepository.findAll()) {
      Role role = roles.get(rm.getRoleId());
      String key = keyByMenu.get(rm.getMenuId());
      if (role != null && key != null && MenuCatalog.byKey(key).isPresent()) {
        keysByRole.computeIfAbsent(role, r -> new ArrayList<>()).add(key);
      }
    }
    keysByRole.forEach(
        (role, keys) -> {
          keycloak.ensureRole(role.getName(), role.getDisplayName());
          menuRoles.add(role.getName(), keys);
          log.info("Copied menus of role {} into Keycloak: {}", role.getName(), keys);
        });
  }
}

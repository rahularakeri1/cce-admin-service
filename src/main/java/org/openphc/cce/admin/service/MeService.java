package org.openphc.cce.admin.service;

import java.util.List;
import org.openphc.cce.admin.dto.MeResponse;
import org.openphc.cce.admin.dto.MenuItemResponse;
import org.openphc.cce.admin.entity.Role;
import org.openphc.cce.admin.repository.RoleRepository;
import org.openphc.cce.admin.security.CurrentUser;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * GET /me and /me/menus: the caller's own profile and menus. Their roles were read from Keycloak for this request; the menus
 * are the menu roles their console roles contain in Keycloak — the same ones the login token carries.
 */
@Service
public class MeService {

  private final RoleRepository roleRepository;
  private final MenuRoles menuRoles;

  public MeService(RoleRepository roleRepository, MenuRoles menuRoles) {
    this.roleRepository = roleRepository;
    this.menuRoles = menuRoles;
  }

  public MeResponse profile(CurrentUser current) {
    return new MeResponse(current.id(), current.username(), current.roles(), current.facilityScope());
  }

  @Transactional(readOnly = true)
  public List<MenuItemResponse> menus(CurrentUser current, String console) {
    // Only console roles hold menus; Keycloak's own roles (default-roles-cce, offline_access, …) are skipped.
    List<String> consoleRoles = roleRepository.findAllByNameIn(current.roles()).stream().map(Role::getName).toList();
    if (consoleRoles.isEmpty()) {
      return List.of();
    }
    List<String> keys = menuRoles.keysOf(consoleRoles);
    return MenuCatalog.forConsole(console).stream()
        .filter(e -> keys.contains(e.key()))
        .map(MenuItemResponse::from)
        .toList();
  }
}

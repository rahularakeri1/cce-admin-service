package org.openphc.cce.admin.service;

import java.util.List;
import java.util.UUID;
import org.openphc.cce.admin.dto.MeResponse;
import org.openphc.cce.admin.dto.MenuItemResponse;
import org.openphc.cce.admin.entity.Role;
import org.openphc.cce.admin.repository.RoleRepository;
import org.openphc.cce.admin.security.CurrentUser;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** GET /me and /me/menus: the caller's own profile and menus. Their roles were read from Keycloak for this request. */
@Service
public class MeService {

  private final RoleRepository roleRepository;
  private final MenuUnionService menuUnionService;

  public MeService(RoleRepository roleRepository, MenuUnionService menuUnionService) {
    this.roleRepository = roleRepository;
    this.menuUnionService = menuUnionService;
  }

  public MeResponse profile(CurrentUser current) {
    return new MeResponse(current.id(), current.username(), current.roles(), current.facilityScope());
  }

  @Transactional(readOnly = true)
  public List<MenuItemResponse> menus(CurrentUser current, String console) {
    List<UUID> roleIds = roleRepository.findAllByNameIn(current.roles()).stream().map(Role::getId).toList();
    return menuUnionService.menusForRoles(roleIds).stream()
        .filter(menu -> console.equals(menu.getConsole()))
        .map(MenuItemResponse::from)
        .toList();
  }
}

package org.openphc.cce.admin.service;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.openphc.cce.admin.client.KeycloakGateway;
import org.openphc.cce.admin.client.KeycloakRole;
import org.springframework.stereotype.Component;

/**
 * Which menus a console role holds: the role's multi-valued attribute {@code cce_menus} (docs/architecture-overview.md §3.3).
 * Works in menu keys from {@link MenuCatalog}; a stored key the catalog does not know is ignored.
 */
@Component
public class RoleMenus {

  public static final String ATTR_MENUS = "cce_menus";

  private final KeycloakGateway keycloak;
  private final RoleList roleList;

  public RoleMenus(KeycloakGateway keycloak, RoleList roleList) {
    this.keycloak = keycloak;
    this.roleList = roleList;
  }

  /** The role's menu keys, in catalog order (empty if the role does not exist). */
  public List<String> keysOf(String roleName) {
    return keycloak.findRole(roleName).map(RoleMenus::keysOf).orElse(List.of());
  }

  /** The menu keys of a role already read from Keycloak, in catalog order. */
  public static List<String> keysOf(KeycloakRole role) {
    return inCatalogOrder(role.values(ATTR_MENUS));
  }

  /** Makes the role hold exactly {@code keys} (known keys). One Keycloak write. */
  public void replace(String roleName, Collection<String> keys) {
    try {
      keycloak.setRoleAttributeValues(roleName, ATTR_MENUS, inCatalogOrder(keys));
    } finally {
      roleList.invalidate();
    }
  }

  /** Adds these keys to what the role already holds (never removes anything). */
  public void add(String roleName, Collection<String> keys) {
    Set<String> all = new LinkedHashSet<>(keysOf(roleName));
    all.addAll(keys);
    replace(roleName, all);
  }

  /** The known keys among {@code keys}, without duplicates, in catalog order. */
  static List<String> inCatalogOrder(Collection<String> keys) {
    return MenuCatalog.all().stream().map(MenuCatalog.Entry::key).filter(keys::contains).toList();
  }
}

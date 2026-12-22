package org.openphc.cce.admin.service;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.openphc.cce.admin.client.KeycloakGateway;
import org.openphc.cce.admin.client.KeycloakRole;
import org.springframework.stereotype.Component;

/**
 * Which screens a console role holds (docs/architecture-overview.md §3.6): the union of three attributes of the role's Keycloak
 * group, {@code cce_insights_menus} (Insights menu screens), {@code cce_admin_menus} (admin tabs and the Protocols actions) and
 * {@code cce_data_screens} (screens with no menu, which go into no token). Works in keys from {@link ScreenCatalog}; a stored key
 * the catalog does not know is ignored. {@link RoleMenus} keeps working in menu keys only.
 */
@Component
public class RoleScreens {

  public static final String ATTR_DATA_SCREENS = "cce_data_screens";

  private final KeycloakGateway keycloak;
  private final RoleList roleList;

  public RoleScreens(KeycloakGateway keycloak, RoleList roleList) {
    this.keycloak = keycloak;
    this.roleList = roleList;
  }

  /** The role's screen keys, in catalog order (empty if the role does not exist). */
  public List<String> keysOf(String roleName) {
    return keycloak.findRole(roleName).map(RoleScreens::keysOf).orElse(List.of());
  }

  /** The screen keys of a role already read from Keycloak (with its group's attributes), in catalog order. */
  public static List<String> keysOf(KeycloakRole role) {
    Set<String> keys = new LinkedHashSet<>(role.values(RoleMenus.ATTR_INSIGHTS_MENUS));
    keys.addAll(role.values(RoleMenus.ATTR_ADMIN_MENUS));
    keys.addAll(role.values(ATTR_DATA_SCREENS));
    return ScreenCatalog.inCatalogOrder(keys);
  }

  /** Makes the role hold exactly {@code keys} (known keys), written on its group in ONE Keycloak call. */
  public void replace(String roleName, Collection<String> keys) {
    List<String> known = ScreenCatalog.inCatalogOrder(keys);
    Map<String, List<String>> attributes = new LinkedHashMap<>();
    attributes.put(RoleMenus.ATTR_INSIGHTS_MENUS, pick(known, ScreenCatalog.GROUP_INSIGHTS, true));
    attributes.put(RoleMenus.ATTR_ADMIN_MENUS, pick(known, ScreenCatalog.GROUP_ADMIN, true));
    attributes.put(ATTR_DATA_SCREENS, pick(known, ScreenCatalog.GROUP_INSIGHTS, false));
    try {
      keycloak.setGroupAttributeValues(roleName, attributes);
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

  /** The screens of a group, split into those stored as menus (admin tabs and actions, Insights menus) or as data-only screens. */
  private static List<String> pick(List<String> keys, String group, boolean menus) {
    return ScreenCatalog.all().stream()
        .filter(s -> group.equals(s.group()) && keys.contains(s.key()))
        .filter(s -> ScreenCatalog.GROUP_ADMIN.equals(group) || (s.menuKey() != null) == menus)
        .filter(s -> ScreenCatalog.GROUP_INSIGHTS.equals(group) || menus)
        .map(ScreenCatalog.Screen::key)
        .toList();
  }
}

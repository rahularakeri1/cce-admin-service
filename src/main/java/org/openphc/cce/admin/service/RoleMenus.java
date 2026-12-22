package org.openphc.cce.admin.service;

import java.util.ArrayList;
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
 * Which menus a console role holds: the attributes {@code cce_insights_menus} and {@code cce_admin_menus} of the role's Keycloak
 * group, one value per menu key (docs/architecture-overview.md §3.3). The gateway adds the group's attributes to the role it
 * returns, so reading needs no second call. Works in menu keys from {@link MenuCatalog}; a stored key the catalog does not
 * know is ignored.
 */
@Component
public class RoleMenus {

  public static final String ATTR_INSIGHTS_MENUS = "cce_insights_menus";
  public static final String ATTR_ADMIN_MENUS = "cce_admin_menus";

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

  /** The menu keys of a role already read from Keycloak (with its group's attributes), in catalog order. */
  public static List<String> keysOf(KeycloakRole role) {
    Set<String> keys = new LinkedHashSet<>(role.values(ATTR_INSIGHTS_MENUS));
    keys.addAll(role.values(ATTR_ADMIN_MENUS));
    return inCatalogOrder(keys);
  }

  /**
   * Makes the role hold exactly {@code keys} (known menu keys), written on its group. One Keycloak write. The admin console's
   * action keys in {@code cce_admin_menus} (such as {@code admin-protocols:upload}) are kept while the role still holds
   * {@code admin-protocols}, and the role's data-only screens ({@code cce_data_screens}) are never touched.
   */
  public void replace(String roleName, Collection<String> keys) {
    List<String> known = inCatalogOrder(keys);
    List<String> adminKeys = new ArrayList<>(ofConsole(known, MenuCatalog.CONSOLE_ADMIN));
    if (adminKeys.contains(ScreenCatalog.PROTOCOLS)) {
      Set<String> held = new LinkedHashSet<>(keycloak.findRole(roleName).map(r -> r.values(ATTR_ADMIN_MENUS)).orElse(List.of()));
      adminKeys.addAll(ScreenCatalog.inCatalogOrder(held).stream().filter(RoleMenus::isAction).toList());
    }
    Map<String, List<String>> byConsole = new LinkedHashMap<>();
    byConsole.put(ATTR_INSIGHTS_MENUS, ofConsole(known, MenuCatalog.CONSOLE_INSIGHTS));
    byConsole.put(ATTR_ADMIN_MENUS, adminKeys);
    try {
      keycloak.setGroupAttributeValues(roleName, byConsole);
    } finally {
      roleList.invalidate();
    }
  }

  private static boolean isAction(String key) {
    return key.indexOf(':') >= 0;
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

  private static List<String> ofConsole(List<String> keys, String console) {
    return MenuCatalog.all().stream().filter(e -> console.equals(e.console()) && keys.contains(e.key())).map(MenuCatalog.Entry::key).toList();
  }
}

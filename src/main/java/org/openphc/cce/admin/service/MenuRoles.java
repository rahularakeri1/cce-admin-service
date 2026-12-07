package org.openphc.cce.admin.service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.openphc.cce.admin.client.KeycloakChangeSet;
import org.openphc.cce.admin.client.KeycloakGateway;
import org.openphc.cce.admin.config.KeycloakProperties;
import org.springframework.stereotype.Component;

/**
 * Which pages a console role holds, read from and written to Keycloak (docs/architecture-overview.md §9.13): the role CONTAINS the
 * {@code menu-<key>} client roles of its pages. Works in menu keys ({@link MenuCatalog}); the Keycloak names stay in here.
 */
@Component
public class MenuRoles {

  private final KeycloakGateway keycloak;
  private final KeycloakProperties props;

  public MenuRoles(KeycloakGateway keycloak, KeycloakProperties props) {
    this.keycloak = keycloak;
    this.props = props;
  }

  /** Creates every page's menu role on its console's client if it is missing (idempotent). */
  public void ensureMenuRolesExist() {
    for (MenuCatalog.Entry e : MenuCatalog.all()) {
      keycloak.ensureClientRole(props.menuClientId(e.console()), e.roleName(), e.label());
    }
  }

  /** The menu keys the role holds, in catalog order; a menu role unknown to the catalog is ignored. */
  public List<String> keysOf(String roleName) {
    Set<String> held = new LinkedHashSet<>();
    for (String clientId : clientIds()) {
      held.addAll(keycloak.clientRoleComposites(roleName, clientId));
    }
    return MenuCatalog.all().stream().filter(e -> held.contains(e.roleName())).map(MenuCatalog.Entry::key).toList();
  }

  /** The union of the menu keys of several roles, in catalog order. */
  public List<String> keysOf(Collection<String> roleNames) {
    Set<String> held = new LinkedHashSet<>();
    for (String role : roleNames) {
      held.addAll(keysOf(role));
    }
    return MenuCatalog.all().stream().map(MenuCatalog.Entry::key).filter(held::contains).toList();
  }

  /**
   * Makes the role hold exactly {@code wanted} (known keys), touching only what differs. Each Keycloak change is paired with its
   * reversal, so a failure half-way leaves the role as it was (and rethrows).
   */
  public void replace(String roleName, Collection<String> wanted) {
    Set<String> current = new LinkedHashSet<>(keysOf(roleName));
    Set<String> target = new LinkedHashSet<>(wanted);
    Map<String, List<String>> add = byClient(target.stream().filter(k -> !current.contains(k)).toList());
    Map<String, List<String>> remove = byClient(current.stream().filter(k -> !target.contains(k)).toList());

    KeycloakChangeSet changes = new KeycloakChangeSet();
    add.forEach(
        (clientId, names) ->
            changes.add(
                "add " + names + " to " + roleName,
                () -> keycloak.addClientRoleComposites(roleName, clientId, names),
                () -> keycloak.removeClientRoleComposites(roleName, clientId, names)));
    remove.forEach(
        (clientId, names) ->
            changes.add(
                "remove " + names + " from " + roleName,
                () -> keycloak.removeClientRoleComposites(roleName, clientId, names),
                () -> keycloak.addClientRoleComposites(roleName, clientId, names)));
    changes.execute();
  }

  /** Adds these keys to what the role already holds (never removes anything). */
  public void add(String roleName, Collection<String> keys) {
    byClient(keys).forEach((clientId, names) -> keycloak.addClientRoleComposites(roleName, clientId, names));
  }

  private Map<String, List<String>> byClient(Collection<String> keys) {
    Map<String, List<String>> grouped = new LinkedHashMap<>();
    for (String key : keys) {
      MenuCatalog.Entry e = MenuCatalog.byKey(key).orElseThrow(() -> new IllegalArgumentException("Unknown menu " + key));
      grouped.computeIfAbsent(props.menuClientId(e.console()), c -> new ArrayList<>()).add(e.roleName());
    }
    return grouped;
  }

  private List<String> clientIds() {
    return new ArrayList<>(
        new LinkedHashSet<>(
            List.of(props.menuClientId(MenuCatalog.CONSOLE_INSIGHTS), props.menuClientId(MenuCatalog.CONSOLE_ADMIN))));
  }
}

package org.openphc.cce.admin.service;

import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.openphc.cce.admin.client.KeycloakGateway;
import org.openphc.cce.admin.client.KeycloakRole;
import org.openphc.cce.admin.entity.Role;
import org.springframework.stereotype.Component;

/**
 * The console roles, kept in Keycloak (docs/design-keycloak-menus.md, phase 6) — there is no roles table. A console role is a
 * Keycloak role of the configured pocket that carries the attribute {@code cce_console_role=true}; Keycloak's own roles
 * ({@code default-roles-cce}, {@code offline_access}, …) and any role made by hand have no such flag and are ignored.
 *
 * <p>Where each field lives: the display name is the Keycloak role's description (so it reads well in Keycloak's console too);
 * the longer description, the system flag and the created/updated times are attributes. A Keycloak failure is a
 * {@code SyncFailedException} (502). Reads call Keycloak every time, like the other per-request checks.
 */
@Component
public class RoleDirectory {

  public static final String ATTR_CONSOLE_ROLE = "cce_console_role";
  public static final String ATTR_SYSTEM = "cce_system";
  public static final String ATTR_DESCRIPTION = "cce_description";
  public static final String ATTR_CREATED_AT = "cce_created_at";
  public static final String ATTR_UPDATED_AT = "cce_updated_at";

  private final KeycloakGateway keycloak;

  public RoleDirectory(KeycloakGateway keycloak) {
    this.keycloak = keycloak;
  }

  /** All console roles, by name. */
  public List<Role> findAll() {
    return keycloak.listRoles().stream()
        .filter(RoleDirectory::isConsoleRole)
        .map(RoleDirectory::toRole)
        .sorted(java.util.Comparator.comparing(Role::getName))
        .toList();
  }

  public Optional<Role> findById(UUID id) {
    return findAll().stream().filter(r -> r.getId().equals(id)).findFirst();
  }

  public List<Role> findAllById(Collection<UUID> ids) {
    Set<UUID> wanted = new HashSet<>(ids);
    return findAll().stream().filter(r -> wanted.contains(r.getId())).toList();
  }

  public Optional<Role> findByName(String name) {
    return keycloak.findRole(name).filter(RoleDirectory::isConsoleRole).map(RoleDirectory::toRole);
  }

  public List<Role> findAllByNameIn(Collection<String> names) {
    if (names.isEmpty()) {
      return List.of();
    }
    Set<String> wanted = new HashSet<>(names);
    return findAll().stream().filter(r -> wanted.contains(r.getName())).toList();
  }

  public boolean existsByName(String name) {
    return keycloak.findRole(name).isPresent(); // a Keycloak role of that name, console role or not, blocks a new one
  }

  /** Creates a new (non-system) console role. */
  public Role create(String name, String displayName, String description) {
    String now = OffsetDateTime.now().toString();
    Map<String, String> attrs = new LinkedHashMap<>();
    attrs.put(ATTR_CONSOLE_ROLE, "true");
    attrs.put(ATTR_SYSTEM, "false");
    attrs.put(ATTR_DESCRIPTION, description);
    attrs.put(ATTR_CREATED_AT, now);
    attrs.put(ATTR_UPDATED_AT, now);
    return toRole(keycloak.saveRole(name, displayName, attrs));
  }

  /** Changes display name and description of an existing console role (name, system flag and created time stay). */
  public Role update(String name, String displayName, String description) {
    Map<String, String> attrs = new HashMap<>();
    attrs.put(ATTR_DESCRIPTION, description);
    attrs.put(ATTR_UPDATED_AT, OffsetDateTime.now().toString());
    return toRole(keycloak.saveRole(name, displayName, attrs));
  }

  /**
   * Makes sure a role exists and is flagged as a console role, without overwriting what is already set (startup: SUPER_ADMIN,
   * and the one-time copy of the old roles table). Returns true if it had to change anything.
   */
  public boolean ensureConsoleRole(
      String name, String displayName, String description, boolean system, OffsetDateTime createdAt, OffsetDateTime updatedAt) {
    Optional<KeycloakRole> existing = keycloak.findRole(name);
    if (existing.isPresent() && isConsoleRole(existing.get()) && system == "true".equals(existing.get().attribute(ATTR_SYSTEM))) {
      return false;
    }
    Map<String, String> attrs = new LinkedHashMap<>();
    attrs.put(ATTR_CONSOLE_ROLE, "true");
    attrs.put(ATTR_SYSTEM, String.valueOf(system));
    if (existing.isEmpty() || existing.get().attribute(ATTR_DESCRIPTION) == null) {
      attrs.put(ATTR_DESCRIPTION, description);
    }
    if (existing.isEmpty() || existing.get().attribute(ATTR_CREATED_AT) == null) {
      attrs.put(ATTR_CREATED_AT, (createdAt == null ? OffsetDateTime.now() : createdAt).toString());
      attrs.put(ATTR_UPDATED_AT, (updatedAt == null ? OffsetDateTime.now() : updatedAt).toString());
    }
    String shownName = existing.map(KeycloakRole::description).filter(d -> d != null && !d.isBlank()).orElse(displayName);
    keycloak.saveRole(name, shownName, attrs);
    return true;
  }

  /** Deletes the Keycloak role (and with it its menus and its holders' assignments). */
  public void delete(String name) {
    keycloak.deleteRole(name);
  }

  private static boolean isConsoleRole(KeycloakRole r) {
    return "true".equals(r.attribute(ATTR_CONSOLE_ROLE));
  }

  private static Role toRole(KeycloakRole r) {
    return new Role(
        UUID.fromString(r.id()),
        r.name(),
        r.description() == null || r.description().isBlank() ? r.name() : r.description(),
        r.attribute(ATTR_DESCRIPTION),
        "true".equals(r.attribute(ATTR_SYSTEM)),
        time(r.attribute(ATTR_CREATED_AT)),
        time(r.attribute(ATTR_UPDATED_AT)));
  }

  private static OffsetDateTime time(String value) {
    try {
      return value == null ? OffsetDateTime.parse("1970-01-01T00:00:00Z") : OffsetDateTime.parse(value);
    } catch (RuntimeException e) {
      return OffsetDateTime.parse("1970-01-01T00:00:00Z");
    }
  }
}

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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * The console roles, kept in Keycloak (docs/architecture-overview.md §3.2) — there is no roles table. A console role is a
 * Keycloak role of the configured pocket that carries the attribute {@code cce_console_role=true}; Keycloak's own roles
 * ({@code default-roles-cce}, {@code offline_access}, …) and any role made by hand have no such flag and are ignored.
 *
 * <p>Where each field lives: all of it in attributes of the console's own ({@code cce_display_name}, {@code cce_description},
 * {@code cce_system}, {@code cce_created_at}, {@code cce_updated_at}). Keycloak's own description field is only kept equal to the
 * display name on create/update so the role reads well in Keycloak's console — it is never read back, because other tools (the
 * gateway's permission sync) write their own text there. A Keycloak failure is a
 * {@code KeycloakErrorException} (502). Reads call Keycloak every time, like the other per-request checks.
 */
@Component
public class RoleDirectory {

  public static final String ATTR_CONSOLE_ROLE = "cce_console_role";
  public static final String ATTR_SYSTEM = "cce_system";
  public static final String ATTR_DISPLAY_NAME = "cce_display_name";
  public static final String ATTR_DESCRIPTION = "cce_description";
  public static final String ATTR_CREATED_AT = "cce_created_at";
  public static final String ATTR_UPDATED_AT = "cce_updated_at";

  private final KeycloakGateway keycloak;
  private final RoleList roleList;

  @Autowired
  public RoleDirectory(KeycloakGateway keycloak, RoleList roleList) {
    this.keycloak = keycloak;
    this.roleList = roleList;
  }

  /** Without Spring (unit tests): reads the role list from Keycloak on every call. */
  public RoleDirectory(KeycloakGateway keycloak) {
    this(keycloak, new RoleList(keycloak));
  }

  /** All console roles, by name. */
  public List<Role> findAll() {
    return roleList.all().stream()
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
    attrs.put(ATTR_DISPLAY_NAME, displayName);
    attrs.put(ATTR_DESCRIPTION, description);
    attrs.put(ATTR_CREATED_AT, now);
    attrs.put(ATTR_UPDATED_AT, now);
    try {
      KeycloakRole saved = keycloak.saveRole(name, displayName, attrs);
      try {
        keycloak.ensureRoleGroup(name); // the role's group carries its menus and its members
      } catch (RuntimeException e) {
        try {
          keycloak.deleteRole(name); // no role without its group
        } catch (RuntimeException ignored) {
          // best effort: a retry reports the name as taken, and the startup repair makes the missing group
        }
        throw e;
      }
      return toRole(saved);
    } finally {
      roleList.invalidate();
    }
  }

  /** Changes display name and description of an existing console role (name, system flag and created time stay). */
  public Role update(String name, String displayName, String description) {
    Map<String, String> attrs = new HashMap<>();
    attrs.put(ATTR_DISPLAY_NAME, displayName);
    attrs.put(ATTR_DESCRIPTION, description);
    attrs.put(ATTR_UPDATED_AT, OffsetDateTime.now().toString());
    try {
      return toRole(keycloak.saveRole(name, displayName, attrs));
    } finally {
      roleList.invalidate();
    }
  }

  /**
   * Makes sure a role exists, is flagged as a console role with the given system flag, and has its display name, description and
   * times set — filling in only what is missing, never overwriting what is already set (startup: SUPER_ADMIN). Keycloak's own
   * description field is not read, because other tools (the gateway's permission sync) write their own text there.
   * Returns true if it had to change anything.
   */
  public boolean ensureConsoleRole(String name, String displayName, String description, boolean system) {
    Optional<KeycloakRole> existing = keycloak.findRole(name);
    Map<String, String> attrs = new LinkedHashMap<>();
    if (existing.isEmpty() || !isConsoleRole(existing.get())) {
      attrs.put(ATTR_CONSOLE_ROLE, "true");
    }
    if (existing.isEmpty() || system != "true".equals(existing.get().attribute(ATTR_SYSTEM))) {
      attrs.put(ATTR_SYSTEM, String.valueOf(system));
    }
    if (existing.isEmpty() || isMissing(existing.get(), ATTR_DISPLAY_NAME)) {
      attrs.put(ATTR_DISPLAY_NAME, displayName);
    }
    if (description != null && (existing.isEmpty() || isMissing(existing.get(), ATTR_DESCRIPTION))) {
      attrs.put(ATTR_DESCRIPTION, description);
    }
    if (existing.isEmpty() || isMissing(existing.get(), ATTR_CREATED_AT)) {
      String now = OffsetDateTime.now().toString();
      attrs.put(ATTR_CREATED_AT, now);
      attrs.put(ATTR_UPDATED_AT, now);
    }
    if (attrs.isEmpty()) {
      return false;
    }
    // Keycloak's own description field is left as it is on an existing role (the gateway's sync writes its text there).
    String keycloakDescription =
        existing.map(KeycloakRole::description).filter(d -> d != null && !d.isBlank()).orElse(displayName);
    try {
      keycloak.saveRole(name, keycloakDescription, attrs);
    } finally {
      roleList.invalidate();
    }
    return true;
  }

  /** Deletes the Keycloak role (and with it its menus and its holders' assignments). */
  public void delete(String name) {
    try {
      keycloak.deleteRole(name);
    } finally {
      roleList.invalidate();
    }
  }

  private static boolean isMissing(KeycloakRole r, String attribute) {
    String v = r.attribute(attribute);
    return v == null || v.isBlank();
  }

  public static boolean isConsoleRole(KeycloakRole r) {
    return "true".equals(r.attribute(ATTR_CONSOLE_ROLE));
  }

  private static Role toRole(KeycloakRole r) {
    return new Role(
        UUID.fromString(r.id()),
        r.name(),
        displayNameOf(r),
        r.attribute(ATTR_DESCRIPTION),
        "true".equals(r.attribute(ATTR_SYSTEM)),
        time(r.attribute(ATTR_CREATED_AT)),
        time(r.attribute(ATTR_UPDATED_AT)),
        RoleMenus.keysOf(r),
        RoleScreens.keysOf(r));
  }

  /** The console's own display name; a role flagged by hand without one falls back to its Keycloak description, then its name. */
  private static String displayNameOf(KeycloakRole r) {
    if (!isMissing(r, ATTR_DISPLAY_NAME)) {
      return r.attribute(ATTR_DISPLAY_NAME);
    }
    return r.description() == null || r.description().isBlank() ? r.name() : r.description();
  }

  private static OffsetDateTime time(String value) {
    try {
      return value == null ? OffsetDateTime.parse("1970-01-01T00:00:00Z") : OffsetDateTime.parse(value);
    } catch (RuntimeException e) {
      return OffsetDateTime.parse("1970-01-01T00:00:00Z");
    }
  }
}

package org.openphc.cce.admin.service;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.openphc.cce.admin.audit.AuditAction;
import org.openphc.cce.admin.audit.AuditLogWriter;
import org.openphc.cce.admin.dto.CreateRoleRequest;
import org.openphc.cce.admin.dto.RoleMenusResponse;
import org.openphc.cce.admin.dto.RoleResponse;
import org.openphc.cce.admin.dto.UpdateRoleRequest;
import org.openphc.cce.admin.entity.Role;
import org.openphc.cce.admin.exception.ConflictException;
import org.openphc.cce.admin.exception.NotFoundException;
import org.openphc.cce.admin.repository.ApiPermissionRepository;
import org.openphc.cce.admin.repository.RoleRepository;
import org.openphc.cce.admin.client.KeycloakGateway;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Roles CRUD (B-40) and the menus a role holds (B-41). Every mutation writes exactly one audit row in the same transaction —
 * including a menu save that changes nothing. A role's menus live in Keycloak: the role contains the {@code menu-<key>} client
 * roles of its pages (docs/design-keycloak-menus.md), so the login token carries them.
 */
@Service
public class RoleService {

  private static final String ENTITY_TYPE = "ROLE";
  private static final String SUPER_ADMIN = "SUPER_ADMIN";

  /** The four admin console tabs; SUPER_ADMIN must hold all of them. */
  static final Set<String> ADMIN_TABS = Set.of("admin-users", "admin-roles", "admin-menus", "admin-protocols");

  /** The tabs only SUPER_ADMIN may hold. Protocols is deliberately assignable to other roles. */
  static final Set<String> SUPER_ADMIN_ONLY_TABS = Set.of("admin-users", "admin-roles", "admin-menus");

  private final RoleRepository roleRepository;
  private final KeycloakGateway keycloak;
  private final MenuRoles menuRoles;
  private final ApiPermissionRepository permissionRepository;
  private final AuditLogWriter auditLogWriter;

  public RoleService(
      RoleRepository roleRepository,
      KeycloakGateway keycloak,
      MenuRoles menuRoles,
      ApiPermissionRepository permissionRepository,
      AuditLogWriter auditLogWriter) {
    this.roleRepository = roleRepository;
    this.keycloak = keycloak;
    this.menuRoles = menuRoles;
    this.permissionRepository = permissionRepository;
    this.auditLogWriter = auditLogWriter;
  }

  @Transactional(readOnly = true)
  public List<RoleResponse> list() {
    return roleRepository.findAll(Sort.by("name")).stream().map(RoleResponse::from).toList();
  }

  @Transactional(readOnly = true)
  public RoleResponse get(UUID id) {
    return RoleResponse.from(find(id));
  }

  @Transactional
  public RoleResponse create(CreateRoleRequest request, UUID actorId, String ip) {
    if (roleRepository.existsByName(request.name())) {
      throw ConflictException.duplicateRoleName(request.name());
    }
    // A role's name is also its api_permissions.permission_name. If gateway already owns rows under
    // that name, a new role would silently adopt them — and deleting it would wipe gateway's rules.
    if (permissionRepository.existsByPermissionName(request.name())) {
      throw ConflictException.roleNameReserved(request.name());
    }
    Role role = new Role();
    role.setId(UUID.randomUUID());
    role.setName(request.name());
    role.setDisplayName(request.displayName().trim());
    role.setDescription(blankToNull(request.description()));
    role.setSystem(false);
    Role saved;
    try {
      saved = roleRepository.saveAndFlush(role);
    } catch (DataIntegrityViolationException race) {
      // Two admins creating the same name at once: the unique constraint is the final authority.
      throw ConflictException.duplicateRoleName(request.name());
    }
    RoleResponse response = RoleResponse.from(saved);
    auditLogWriter.write(actorId, AuditAction.ROLE_CREATED, ENTITY_TYPE, saved.getId().toString(), null, response, ip);
    return response;
  }

  @Transactional
  public RoleResponse update(UUID id, UpdateRoleRequest request, UUID actorId, String ip) {
    Role role = find(id);
    if (role.isSystem()) {
      throw ConflictException.systemRoleImmutable(role.getName());
    }
    RoleResponse before = RoleResponse.from(role);
    role.setDisplayName(request.displayName().trim());
    role.setDescription(blankToNull(request.description()));
    Role saved = roleRepository.saveAndFlush(role);
    RoleResponse after = RoleResponse.from(saved);
    auditLogWriter.write(actorId, AuditAction.ROLE_UPDATED, ENTITY_TYPE, id.toString(), before, after, ip);
    return after;
  }

  /**
   * Both guards are service-layer checks so the client gets a precise code, not an FK error. Also
   * removes the role's api_permissions rows (same transaction) so no orphaned rules keep granting
   * access under a name that no longer exists.
   *
   * @return true if permission rows were removed — the caller then runs a gateway sync so Keycloak
   *     drops the realm role too
   */
  @Transactional
  public boolean delete(UUID id, UUID actorId, String ip) {
    Role role = find(id);
    if (role.isSystem()) {
      throw ConflictException.systemRoleImmutable(role.getName());
    }
    if (!keycloak.usersInRole(role.getName()).isEmpty()) { // still held by someone (read from Keycloak)
      throw ConflictException.roleInUse(role.getName());
    }
    RoleResponse before = RoleResponse.from(role);
    boolean hadPermissionRows = permissionRepository.existsByPermissionName(role.getName());
    if (hadPermissionRows) {
      permissionRepository.deleteAllByPermissionName(role.getName());
    }
    roleRepository.delete(role); // its menus go with the Keycloak role (the controller deletes it after this commits)
    roleRepository.flush();
    auditLogWriter.write(actorId, AuditAction.ROLE_DELETED, ENTITY_TYPE, id.toString(), before, null, ip);
    return hadPermissionRows;
  }

  /** The role's menu keys, read from Keycloak. A role not (yet) created in Keycloak holds none. */
  @Transactional(readOnly = true)
  public RoleMenusResponse menus(UUID roleId) {
    return new RoleMenusResponse(menuRoles.keysOf(find(roleId).getName()));
  }

  /**
   * Makes the role hold exactly {@code requested} (menu keys from GET /menus). The audit row is written first, inside the
   * transaction, and Keycloak changed last: if Keycloak fails, its changes are undone and the audit row rolls back with the
   * transaction, so nothing is recorded that did not happen. (As for user changes, a failure of the database commit itself,
   * after Keycloak succeeded, would keep the Keycloak change without its audit row.)
   */
  @Transactional
  public RoleMenusResponse replaceMenus(UUID roleId, Collection<String> requested, UUID actorId, String ip) {
    Role role = find(roleId);
    Set<String> wanted = new LinkedHashSet<>(requested);
    for (String key : wanted) {
      if (MenuCatalog.byKey(key).isEmpty()) {
        throw NotFoundException.menu(key);
      }
    }
    enforceAdminTabRules(role, wanted);

    List<String> before = menuRoles.keysOf(role.getName());
    List<String> after = MenuCatalog.all().stream().map(MenuCatalog.Entry::key).filter(wanted::contains).toList();
    Map<String, Object> beforePayload = new LinkedHashMap<>();
    beforePayload.put("menuKeys", before);
    Map<String, Object> afterPayload = new LinkedHashMap<>();
    afterPayload.put("menuKeys", after);
    auditLogWriter.write(
        actorId, AuditAction.ROLE_MENUS_UPDATED, ENTITY_TYPE, roleId.toString(), beforePayload, afterPayload, ip);

    // A role created while Keycloak was unreachable may not exist there yet, nor the menu roles on a fresh realm.
    keycloak.ensureRole(role.getName(), role.getDisplayName());
    menuRoles.ensureMenuRolesExist();
    menuRoles.replace(role.getName(), after);
    return new RoleMenusResponse(after);
  }

  /**
   * The admin console's own tabs are menus too, so the menus screen could lock people out of it: SUPER_ADMIN must keep all
   * four (and, as the role that sees everything, every other menu too), and the three management tabs (Users, Roles, Menus)
   * belong to SUPER_ADMIN alone — the service refuses those endpoints to any other role anyway (docs/api-reference.md).
   */
  private void enforceAdminTabRules(Role role, Set<String> wanted) {
    if (SUPER_ADMIN.equals(role.getName())) {
      List<String> missing =
          MenuCatalog.forConsole(MenuCatalog.CONSOLE_ADMIN).stream()
              .filter(e -> ADMIN_TABS.contains(e.key()) && !wanted.contains(e.key()))
              .map(MenuCatalog.Entry::label)
              .toList();
      if (!missing.isEmpty()) {
        throw ConflictException.adminMenuRequired(missing);
      }
      // SUPER_ADMIN sees everything: the whole catalog, so no page can be hidden from every SUPER_ADMIN by accident.
      List<String> missingOthers =
          MenuCatalog.all().stream().filter(e -> !wanted.contains(e.key())).map(MenuCatalog.Entry::label).sorted().toList();
      if (!missingOthers.isEmpty()) {
        throw ConflictException.superAdminMenuRequired(missingOthers);
      }
      return;
    }
    List<String> forbidden =
        wanted.stream()
            .filter(SUPER_ADMIN_ONLY_TABS::contains)
            .map(k -> MenuCatalog.byKey(k).orElseThrow().label())
            .sorted()
            .toList();
    if (!forbidden.isEmpty()) {
      throw ConflictException.adminMenuSuperAdminOnly(forbidden, role.getName());
    }
  }

  private Role find(UUID id) {
    return roleRepository.findById(id).orElseThrow(() -> NotFoundException.role(id));
  }

  private static String blankToNull(String value) {
    return value == null || value.isBlank() ? null : value.trim();
  }
}

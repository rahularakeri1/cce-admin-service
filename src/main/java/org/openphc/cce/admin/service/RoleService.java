package org.openphc.cce.admin.service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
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
import org.openphc.cce.admin.entity.ApiPermission;
import org.openphc.cce.admin.entity.Role;
import org.openphc.cce.admin.exception.ConflictException;
import org.openphc.cce.admin.exception.NotFoundException;
import org.openphc.cce.admin.repository.ApiPermissionRepository;
import org.openphc.cce.admin.client.KeycloakGateway;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Roles CRUD (B-40) and the menus a role holds (B-41). Every mutation writes exactly one audit row in the same transaction —
 * including a menu save that changes nothing. A role's menus are attributes of its Keycloak group, which the login token
 * carries through a standard mapper (docs/architecture-overview.md §3.3).
 */
@Service
public class RoleService {

  private static final String ENTITY_TYPE = "ROLE";
  private static final String SUPER_ADMIN = "SUPER_ADMIN";

  /** The three admin console tabs; SUPER_ADMIN must hold all of them. */
  static final Set<String> ADMIN_TABS = Set.of("admin-users", "admin-roles", "admin-protocols");

  /** The tabs only SUPER_ADMIN may hold. Protocols is deliberately assignable to other roles. */
  static final Set<String> SUPER_ADMIN_ONLY_TABS = Set.of("admin-users", "admin-roles");

  private final RoleDirectory roleDirectory;
  private final KeycloakGateway keycloak;
  private final RoleMenus roleMenus;
  private final ApiPermissionRepository permissionRepository;
  private final AuditLogWriter auditLogWriter;

  public RoleService(
      RoleDirectory roleDirectory,
      KeycloakGateway keycloak,
      RoleMenus roleMenus,
      ApiPermissionRepository permissionRepository,
      AuditLogWriter auditLogWriter) {
    this.roleDirectory = roleDirectory;
    this.keycloak = keycloak;
    this.roleMenus = roleMenus;
    this.permissionRepository = permissionRepository;
    this.auditLogWriter = auditLogWriter;
  }

  @Transactional(readOnly = true)
  public List<RoleResponse> list() {
    List<Role> roles = roleDirectory.findAll();
    Map<String, List<ApiPermission>> rows = new HashMap<>();
    if (!roles.isEmpty()) { // one query for every role's rows
      permissionRepository
          .findAllByPermissionNameIn(roles.stream().map(Role::getName).toList())
          .forEach(p -> rows.computeIfAbsent(p.getPermissionName(), k -> new ArrayList<>()).add(p));
    }
    return roles.stream().map(r -> RoleResponse.withMenus(r, outOfStep(r, rows.getOrDefault(r.getName(), List.of())))).toList();
  }

  /** A system role has no generated rows (its rules are seeded), so it is never out of step. */
  private static boolean outOfStep(Role role, List<ApiPermission> rows) {
    return !role.isSystem() && GeneratedRows.outOfStep(role.getScreenKeys(), rows);
  }

  @Transactional(readOnly = true)
  public RoleResponse get(UUID id) {
    Role role = find(id);
    return RoleResponse.withMenus(role, outOfStep(role, permissionRepository.findAllByPermissionName(role.getName())));
  }

  /**
   * Creates the role in Keycloak (the only place roles are stored) and audits it. A Keycloak failure is a 502 and nothing is
   * recorded; if the audit write fails after Keycloak accepted the role, the role is removed again.
   */
  @Transactional
  public RoleResponse create(CreateRoleRequest request, UUID actorId, String ip) {
    // Keycloak refuses a duplicate role name too, but this gives the precise code (and also catches a role made by hand there).
    if (roleDirectory.existsByName(request.name())) {
      throw ConflictException.duplicateRoleName(request.name());
    }
    // A role's name is also its api_permissions.permission_name. If gateway already owns rows under
    // that name, a new role would silently adopt them — and deleting it would wipe gateway's rules.
    if (permissionRepository.existsByPermissionName(request.name())) {
      throw ConflictException.roleNameReserved(request.name());
    }
    Role saved = roleDirectory.create(request.name(), request.displayName().trim(), blankToNull(request.description()));
    RoleResponse response = RoleResponse.from(saved);
    try {
      auditLogWriter.write(actorId, AuditAction.ROLE_CREATED, ENTITY_TYPE, saved.getId().toString(), null, response, ip);
    } catch (RuntimeException e) {
      undoCreate(request.name());
      throw e;
    }
    return response;
  }

  private void undoCreate(String name) {
    try {
      roleDirectory.delete(name);
    } catch (RuntimeException ignored) {
      // best effort: the role stays in Keycloak, and a retry of the create reports it as a duplicate
    }
  }

  @Transactional
  public RoleResponse update(UUID id, UpdateRoleRequest request, UUID actorId, String ip) {
    Role role = find(id);
    if (role.isSystem()) {
      throw ConflictException.systemRoleImmutable(role.getName());
    }
    RoleResponse before = RoleResponse.from(role);
    Role saved = roleDirectory.update(role.getName(), request.displayName().trim(), blankToNull(request.description()));
    RoleResponse after = RoleResponse.from(saved);
    auditLogWriter.write(actorId, AuditAction.ROLE_UPDATED, ENTITY_TYPE, id.toString(), before, after, ip);
    return after;
  }

  /**
   * Both guards are service-layer checks so the client gets a precise code. Also removes the role's api_permissions rows (same
   * transaction) so no orphaned rules keep granting access under a name that no longer exists. The Keycloak role is deleted
   * last, inside the transaction: if Keycloak fails, the rows and the audit row roll back with it.
   *
   * @return true if permission rows were removed (the gateway then needs a restart to forget them)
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
    auditLogWriter.write(actorId, AuditAction.ROLE_DELETED, ENTITY_TYPE, id.toString(), before, null, ip);
    roleDirectory.delete(role.getName()); // its menus and assignments go with the Keycloak role
    return hadPermissionRows;
  }

  /** The role's menu keys, read from Keycloak. */
  @Transactional(readOnly = true)
  public RoleMenusResponse menus(UUID roleId) {
    return new RoleMenusResponse(roleMenus.keysOf(find(roleId).getName()));
  }

  /**
   * Makes the role hold exactly {@code requested} (menu keys from MenuCatalog). The audit row is written first, inside the
   * transaction, and the group's attributes last: if Keycloak fails, the audit row rolls back with the transaction, so nothing is
   * recorded that did not happen. (As for user changes, a failure of the database commit itself, after Keycloak succeeded, would
   * keep the Keycloak change without its audit row.) No user is touched: every member's token carries the new menus from their next token on.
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

    List<String> before = roleMenus.keysOf(role.getName());
    List<String> after = MenuCatalog.all().stream().map(MenuCatalog.Entry::key).filter(wanted::contains).toList();
    Map<String, Object> beforePayload = new LinkedHashMap<>();
    beforePayload.put("menuKeys", before);
    Map<String, Object> afterPayload = new LinkedHashMap<>();
    afterPayload.put("menuKeys", after);
    auditLogWriter.write(
        actorId, AuditAction.ROLE_MENUS_UPDATED, ENTITY_TYPE, roleId.toString(), beforePayload, afterPayload, ip);

    roleMenus.replace(role.getName(), after);
    return new RoleMenusResponse(after);
  }

  /**
   * The admin console's own tabs are menus too, so saving a role's menus could lock people out of it: SUPER_ADMIN must keep all
   * three (and, as the role that sees everything, every other menu too), and the two management tabs (Users, Roles)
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
    return roleDirectory.findById(id).orElseThrow(() -> NotFoundException.role(id));
  }

  private static String blankToNull(String value) {
    return value == null || value.isBlank() ? null : value.trim();
  }

}

package org.openphc.cce.admin.service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.openphc.cce.admin.audit.AuditAction;
import org.openphc.cce.admin.audit.AuditLogWriter;
import org.openphc.cce.admin.client.KeycloakGateway;
import org.openphc.cce.admin.dto.RoleAccessRequest;
import org.openphc.cce.admin.dto.RoleAccessResponse;
import org.openphc.cce.admin.entity.ApiPermission;
import org.openphc.cce.admin.entity.Role;
import org.openphc.cce.admin.exception.ConflictException;
import org.openphc.cce.admin.exception.NotFoundException;
import org.openphc.cce.admin.exception.ValidationException;
import org.openphc.cce.admin.repository.ApiPermissionRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * A role's access as a set of screens (docs/architecture-overview.md §3.6): one tick per screen grants its menu and its data.
 * A save writes, in one database transaction, the audit row, the role's generated gateway rows and, last, the group's three
 * attributes in Keycloak. If Keycloak fails its exception leaves the method and the transaction rolls back, so the rows and the
 * audit row vanish with it.
 */
@Service
public class AccessService {

  private static final String ENTITY_TYPE = "ROLE";
  private static final Set<String> SUPER_ADMIN_ONLY = Set.of("admin-users", "admin-roles");

  private final RoleDirectory roleDirectory;
  private final RoleScreens roleScreens;
  private final GeneratedRows generatedRows;
  private final ApiPermissionRepository permissionRepository;
  private final KeycloakGateway keycloak;
  private final AuditLogWriter auditLogWriter;

  public AccessService(
      RoleDirectory roleDirectory,
      RoleScreens roleScreens,
      GeneratedRows generatedRows,
      ApiPermissionRepository permissionRepository,
      KeycloakGateway keycloak,
      AuditLogWriter auditLogWriter) {
    this.roleDirectory = roleDirectory;
    this.roleScreens = roleScreens;
    this.generatedRows = generatedRows;
    this.permissionRepository = permissionRepository;
    this.keycloak = keycloak;
    this.auditLogWriter = auditLogWriter;
  }

  @Transactional(readOnly = true)
  public RoleAccessResponse get(UUID roleId) {
    Role role = find(roleId);
    if (role.isSystem()) {
      return new RoleAccessResponse(ScreenCatalog.allKeys(), List.of(), List.of(), false);
    }
    return describe(role.getScreenKeys(), permissionRepository.findAllByPermissionName(role.getName()));
  }

  /** Makes the role hold exactly the requested screens; validation order as in docs/api-reference.md. */
  @Transactional
  public RoleAccessResponse replace(UUID roleId, RoleAccessRequest request, UUID actorId, String ip) {
    Role role = find(roleId);
    Set<String> requested = new LinkedHashSet<>(request.screenKeys());
    for (String key : requested) {
      if (ScreenCatalog.byKey(key).isEmpty()) {
        throw NotFoundException.screen(key);
      }
    }
    if (role.isSystem()) {
      throw ConflictException.systemRoleImmutable(role.getName());
    }
    for (String key : requested) {
      ScreenCatalog.Screen screen = ScreenCatalog.byKey(key).orElseThrow();
      if (screen.isAction() && !requested.contains(screen.parent())) {
        throw new ValidationException("Action " + key + " needs its screen " + screen.parent());
      }
    }
    List<String> forbidden =
        requested.stream().filter(SUPER_ADMIN_ONLY::contains).map(k -> ScreenCatalog.byKey(k).orElseThrow().label()).sorted().toList();
    if (!forbidden.isEmpty()) {
      throw ConflictException.adminMenuSuperAdminOnly(forbidden, role.getName());
    }

    List<String> wanted = ScreenCatalog.withImplied(requested);
    Set<String> removeKeys = new LinkedHashSet<>();
    request.removeRulesOrEmpty().forEach(r -> removeKeys.add(ScreenCatalog.key(r.httpMethod(), r.uriPattern())));

    List<ApiPermission> existing = permissionRepository.findAllByPermissionName(role.getName());
    GeneratedRows.Plan plan = generatedRows.plan(role.getName(), wanted, existing, removeKeys);
    int remaining = existing.size() - plan.delete().size() + plan.added().size();
    if (remaining == 0 && !keycloak.usersInRole(role.getName()).isEmpty()) {
      throw ConflictException.roleNeedsPermissions(role.getName());
    }

    Map<String, Object> before = new LinkedHashMap<>();
    before.put("screenKeys", role.getScreenKeys());
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("screenKeys", wanted);
    after.put("rowsAdded", plan.added());
    after.put("rowsRemoved", plan.removed());
    auditLogWriter.write(actorId, AuditAction.ROLE_ACCESS_UPDATED, ENTITY_TYPE, roleId.toString(), before, after, ip);

    generatedRows.apply(plan);
    roleScreens.replace(role.getName(), wanted); // last: if Keycloak fails, the rows and the audit row roll back

    return describe(wanted, permissionRepository.findAllByPermissionName(role.getName()));
  }

  private static RoleAccessResponse describe(List<String> screenKeys, List<ApiPermission> rows) {
    List<RoleAccessResponse.OtherRule> others = new ArrayList<>();
    rows.stream()
        .filter(r -> !GeneratedRows.isGenerated(r))
        .sorted(Comparator.comparing(ApiPermission::getUriPattern).thenComparing(ApiPermission::getHttpMethod))
        .forEach(r -> others.add(new RoleAccessResponse.OtherRule(r.getHttpMethod(), r.getUriPattern(), r.getDescription(), r.getResourceCategory())));
    return new RoleAccessResponse(
        screenKeys, others, GeneratedRows.incomplete(screenKeys, rows), GeneratedRows.outOfStep(screenKeys, rows));
  }

  private Role find(UUID id) {
    return roleDirectory.findById(id).orElseThrow(() -> NotFoundException.role(id));
  }
}

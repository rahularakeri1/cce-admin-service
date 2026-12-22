package org.openphc.cce.admin.controller;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.util.UUID;
import org.openphc.cce.admin.dto.ApiResponse;
import org.openphc.cce.admin.dto.PermissionsResponse;
import org.openphc.cce.admin.dto.ReplacePermissionsRequest;
import org.openphc.cce.admin.security.CurrentUserProvider;
import org.openphc.cce.admin.service.RolePermissionService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * A role's gateway rules: the rows in gateway-service's api_permissions table for this role's name (docs/api-reference.md →
 * Roles). The gateway reloads the table on its own timer; this service never calls the gateway.
 */
@RestController
@RequestMapping("/admin/v1/roles/{id}")
public class RolePermissionController {

  private final RolePermissionService permissionService;
  private final CurrentUserProvider currentUser;

  public RolePermissionController(RolePermissionService permissionService, CurrentUserProvider currentUser) {
    this.permissionService = permissionService;
    this.currentUser = currentUser;
  }

  @GetMapping("/permissions")
  public ApiResponse<PermissionsResponse> get(@PathVariable UUID id) {
    return ApiResponse.of(new PermissionsResponse(permissionService.get(id)));
  }

  @PutMapping("/permissions")
  public ApiResponse<PermissionsResponse> replace(
      @PathVariable UUID id, @Valid @RequestBody ReplacePermissionsRequest body, HttpServletRequest request) {
    return ApiResponse.of(
        new PermissionsResponse(
            permissionService.replace(id, body.permissions(), currentUser.get().id(), request.getRemoteAddr())));
  }
}

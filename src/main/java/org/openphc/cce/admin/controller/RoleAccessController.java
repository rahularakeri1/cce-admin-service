package org.openphc.cce.admin.controller;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.util.UUID;
import org.openphc.cce.admin.dto.ApiResponse;
import org.openphc.cce.admin.dto.RoleAccessRequest;
import org.openphc.cce.admin.dto.RoleAccessResponse;
import org.openphc.cce.admin.security.CurrentUserProvider;
import org.openphc.cce.admin.service.AccessService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** A role's access as screens: one tick grants the menu and the data (docs/api-reference.md → Roles, Screens). */
@RestController
@RequestMapping("/admin/v1/roles/{id}/access")
public class RoleAccessController {

  private final AccessService accessService;
  private final CurrentUserProvider currentUser;

  public RoleAccessController(AccessService accessService, CurrentUserProvider currentUser) {
    this.accessService = accessService;
    this.currentUser = currentUser;
  }

  @GetMapping
  public ApiResponse<RoleAccessResponse> get(@PathVariable UUID id) {
    return ApiResponse.of(accessService.get(id));
  }

  @PutMapping
  public ApiResponse<RoleAccessResponse> replace(
      @PathVariable UUID id, @Valid @RequestBody RoleAccessRequest body, HttpServletRequest request) {
    return ApiResponse.of(accessService.replace(id, body, currentUser.get().id(), request.getRemoteAddr()));
  }
}

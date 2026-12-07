package org.openphc.cce.admin.controller;

import org.openphc.cce.admin.dto.ApiResponse;
import org.openphc.cce.admin.dto.MeResponse;
import org.openphc.cce.admin.security.CurrentUserProvider;
import org.openphc.cce.admin.service.MeService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The caller's own profile, resolved from the JWT (docs/api-reference.md → Current user). Their menus are not asked of this
 * service any more: Keycloak puts them in the login token (docs/architecture-overview.md §9.13).
 */
@RestController
@RequestMapping("/admin/v1/me")
public class MeController {

  private final MeService meService;
  private final CurrentUserProvider currentUserProvider;

  public MeController(MeService meService, CurrentUserProvider currentUserProvider) {
    this.meService = meService;
    this.currentUserProvider = currentUserProvider;
  }

  @GetMapping
  public ApiResponse<MeResponse> me() {
    return ApiResponse.of(meService.profile(currentUserProvider.get()));
  }
}

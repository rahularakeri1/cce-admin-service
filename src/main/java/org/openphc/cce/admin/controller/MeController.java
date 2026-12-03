package org.openphc.cce.admin.controller;

import java.util.List;
import org.openphc.cce.admin.dto.ApiResponse;
import org.openphc.cce.admin.dto.MeResponse;
import org.openphc.cce.admin.dto.MenuItemResponse;
import org.openphc.cce.admin.exception.ValidationException;
import org.openphc.cce.admin.security.CurrentUserProvider;
import org.openphc.cce.admin.service.MeService;
import org.openphc.cce.admin.service.MenuCatalog;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** The caller's own profile and menus, resolved from the JWT (docs/api-reference.md → Current user). */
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

  /** {@code ?console=INSIGHTS|ADMIN}, default INSIGHTS so callers that predate the parameter are unchanged. */
  @GetMapping("/menus")
  public ApiResponse<List<MenuItemResponse>> menus(@RequestParam(defaultValue = MenuCatalog.CONSOLE_INSIGHTS) String console) {
    if (!MenuCatalog.CONSOLE_INSIGHTS.equals(console) && !MenuCatalog.CONSOLE_ADMIN.equals(console)) {
      throw new ValidationException("console must be INSIGHTS or ADMIN");
    }
    return ApiResponse.of(meService.menus(currentUserProvider.get(), console));
  }
}

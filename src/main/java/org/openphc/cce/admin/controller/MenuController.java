package org.openphc.cce.admin.controller;

import java.util.List;
import org.openphc.cce.admin.dto.ApiResponse;
import org.openphc.cce.admin.dto.MenuResponse;
import org.openphc.cce.admin.service.MenuService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The pages a role can be given (docs/api-reference.md → Menus), read-only: the list is fixed in code. SUPER_ADMIN only, like
 * everything under /admin/v1 except /me and /health.
 */
@RestController
@RequestMapping("/admin/v1/menus")
public class MenuController {

  private final MenuService menuService;

  public MenuController(MenuService menuService) {
    this.menuService = menuService;
  }

  @GetMapping
  public ApiResponse<List<MenuResponse>> list() {
    return ApiResponse.of(menuService.list());
  }
}

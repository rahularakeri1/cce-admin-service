package org.openphc.cce.admin.controller;

import java.util.List;
import org.openphc.cce.admin.dto.ApiResponse;
import org.openphc.cce.admin.dto.PermissionCatalogEntryResponse;
import org.openphc.cce.admin.service.PermissionCatalog;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The permission suggestion list (docs/api-reference.md → Permission catalog), read-only: the list is fixed in code. SUPER_ADMIN only,
 * like everything under /admin/v1 except /me and /health. It reads nothing from the database and exposes no role's rows.
 */
@RestController
@RequestMapping("/admin/v1/permission-catalog")
public class PermissionCatalogController {

  @GetMapping
  public ApiResponse<List<PermissionCatalogEntryResponse>> list() {
    return ApiResponse.of(PermissionCatalog.all().stream().map(PermissionCatalogEntryResponse::from).toList());
  }
}

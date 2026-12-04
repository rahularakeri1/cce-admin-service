package org.openphc.cce.admin.controller;

import org.openphc.cce.admin.dto.ApiResponse;
import org.openphc.cce.admin.dto.DashboardResponse;
import org.openphc.cce.admin.service.DashboardService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** The admin console's Home page. SUPER_ADMIN only, like every path except /me and /health (SecurityConfig). */
@RestController
@RequestMapping("/admin/v1/dashboard")
public class DashboardController {

  private final DashboardService dashboardService;

  public DashboardController(DashboardService dashboardService) {
    this.dashboardService = dashboardService;
  }

  @GetMapping
  public ApiResponse<DashboardResponse> get() {
    return ApiResponse.of(dashboardService.get());
  }
}

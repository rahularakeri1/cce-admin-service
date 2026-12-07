package org.openphc.cce.admin.service;

import java.util.List;
import org.openphc.cce.admin.dto.MenuResponse;
import org.springframework.stereotype.Service;

/**
 * The pages a role can be given (GET /menus). The list is fixed in code ({@link MenuCatalog}): a page's label, icon, path
 * and order change with a release, not on a screen (docs/architecture-overview.md §9.13). Which pages each role holds is
 * {@link RoleService#replaceMenus}.
 */
@Service
public class MenuService {

  /** Insights pages first, then the admin console's tabs, each in sidebar order. */
  public List<MenuResponse> list() {
    return MenuCatalog.all().stream().map(MenuResponse::from).toList();
  }
}

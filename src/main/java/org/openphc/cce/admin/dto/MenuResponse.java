package org.openphc.cce.admin.dto;

import org.openphc.cce.admin.service.MenuCatalog;

/** One page a role can be given, for GET /menus (the fixed catalog, docs/architecture-overview.md §3.3). */
public record MenuResponse(String menuKey, String console, String label, String path, String icon, int sortOrder) {

  public static MenuResponse from(MenuCatalog.Entry e) {
    return new MenuResponse(e.key(), e.console(), e.label(), e.path(), e.icon(), e.order());
  }
}

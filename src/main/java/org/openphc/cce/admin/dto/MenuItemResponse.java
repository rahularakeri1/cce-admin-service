package org.openphc.cce.admin.dto;

import org.openphc.cce.admin.service.MenuCatalog;

/**
 * One entry of GET /me/menus — flat, no nesting. {@code id} is the menu key (it was a database id before the menus moved to
 * Keycloak; consoles only use it as a list key).
 */
public record MenuItemResponse(String id, String label, String path, String icon) {

  public static MenuItemResponse from(MenuCatalog.Entry e) {
    return new MenuItemResponse(e.key(), e.label(), e.path(), e.icon());
  }
}

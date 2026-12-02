package org.openphc.cce.admin.dto;

import java.util.List;
import org.openphc.cce.admin.service.PermissionCatalog;

/** One screen of the permission suggestion list, for GET /permission-catalog (docs/design-permission-catalog.md). */
public record PermissionCatalogEntryResponse(
    String key, String group, String label, String description, String menuKey, List<Row> rows) {

  /** One suggested permission row, in the shape the role's permissions are saved in. */
  public record Row(String httpMethod, String uriPattern, String description, String category) {}

  public static PermissionCatalogEntryResponse from(PermissionCatalog.Entry e) {
    return new PermissionCatalogEntryResponse(
        e.key(),
        e.group(),
        e.label(),
        e.description(),
        e.menuKey(),
        e.rows().stream().map(r -> new Row(r.httpMethod(), r.uriPattern(), r.description(), r.category())).toList());
  }
}

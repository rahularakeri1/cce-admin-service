package org.openphc.cce.admin.dto;

import jakarta.validation.constraints.NotNull;
import java.util.List;

/**
 * Full-replacement payload: always the complete desired set of menu keys (the keys of MenuCatalog). An empty list clears the
 * role's menus.
 */
public record RoleMenusRequest(@NotNull List<String> menuKeys) {}

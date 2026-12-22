package org.openphc.cce.admin.dto;

import java.util.List;

/** A role's complete set of gateway rules. */
public record PermissionsResponse(List<PermissionResponse> permissions) {}

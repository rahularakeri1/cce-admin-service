package org.openphc.cce.admin.dto;

import java.util.List;

/** The menu keys a role holds (in Keycloak), in catalog order. */
public record RoleMenusResponse(List<String> menuKeys) {}

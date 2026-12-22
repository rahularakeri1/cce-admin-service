package org.openphc.cce.admin.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.openphc.cce.admin.entity.Role;

/**
 * A role. {@code menuKeys} is filled only by {@code GET /roles} and {@code GET /roles/{id}}, which already hold it from the one
 * Keycloak read; it is left out (null) in the create and update responses and in the audit rows, which stay as they were.
 * {@code outOfStep} (the role has generated gateway rows that do not match its screens) is filled the same way.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record RoleResponse(
    UUID id,
    String name,
    String displayName,
    String description,
    boolean isSystem,
    OffsetDateTime createdAt,
    OffsetDateTime updatedAt,
    List<String> menuKeys,
    Boolean outOfStep) {

  /** Without menuKeys: used for create, update and the audit rows. */
  public static RoleResponse from(Role role) {
    return build(role, null);
  }

  /** With menuKeys: used for the role list and one role. */
  public static RoleResponse withMenus(Role role, boolean outOfStep) {
    return build(role, role.getMenuKeys(), outOfStep);
  }

  private static RoleResponse build(Role role, List<String> menuKeys) {
    return build(role, menuKeys, null);
  }

  private static RoleResponse build(Role role, List<String> menuKeys, Boolean outOfStep) {
    return new RoleResponse(
        role.getId(),
        role.getName(),
        role.getDisplayName(),
        role.getDescription(),
        role.isSystem(),
        role.getCreatedAt(),
        role.getUpdatedAt(),
        menuKeys,
        outOfStep);
  }
}

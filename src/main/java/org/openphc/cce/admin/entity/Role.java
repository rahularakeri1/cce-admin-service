package org.openphc.cce.admin.entity;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * A console role (docs/design-keycloak-menus.md, phase 6). Not a database row any more: it is a Keycloak role flagged with the
 * attribute {@code cce_console_role}; {@link org.openphc.cce.admin.service.RoleDirectory} reads and writes it. The name is
 * immutable and is also {@code api_permissions.permission_name}; the id is the Keycloak role id.
 */
public class Role {

  private final UUID id;
  private final String name;
  private final String displayName;
  private final String description;
  private final boolean system;
  private final OffsetDateTime createdAt;
  private final OffsetDateTime updatedAt;

  public Role(
      UUID id,
      String name,
      String displayName,
      String description,
      boolean system,
      OffsetDateTime createdAt,
      OffsetDateTime updatedAt) {
    this.id = id;
    this.name = name;
    this.displayName = displayName;
    this.description = description;
    this.system = system;
    this.createdAt = createdAt;
    this.updatedAt = updatedAt;
  }

  public UUID getId() {
    return id;
  }

  public String getName() {
    return name;
  }

  public String getDisplayName() {
    return displayName;
  }

  public String getDescription() {
    return description;
  }

  public boolean isSystem() {
    return system;
  }

  public OffsetDateTime getCreatedAt() {
    return createdAt;
  }

  public OffsetDateTime getUpdatedAt() {
    return updatedAt;
  }
}

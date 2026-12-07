package org.openphc.cce.admin.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Where a user's roles live in Keycloak, taken from the same {@code JWT_ROLES_CLAIM_PATH} gateway-service reads
 * (docs/architecture-overview.md §10.4): {@code realm_access.roles} means realm roles, {@code resource_access.<client>.roles}
 * means client roles on that client. Any other value refuses to start, so a typo can never silently send roles to the wrong
 * place.
 */
@Component
public class RolePocket {

  public enum Kind { REALM, CLIENT }

  private final Kind kind;
  private final String clientId;
  private final String claimPath;

  public RolePocket(@Value("${jwt.roles-claim-path:realm_access.roles}") String claimPath) {
    this.claimPath = claimPath == null ? "" : claimPath.trim();
    String[] parts = this.claimPath.split("\\.");
    if (parts.length == 2 && parts[0].equals("realm_access") && parts[1].equals("roles")) {
      this.kind = Kind.REALM;
      this.clientId = null;
    } else if (parts.length == 3 && parts[0].equals("resource_access") && parts[2].equals("roles") && !parts[1].isBlank()) {
      this.kind = Kind.CLIENT;
      this.clientId = parts[1];
    } else {
      throw new IllegalStateException(
          "JWT_ROLES_CLAIM_PATH must be 'realm_access.roles' or 'resource_access.<client>.roles', got '" + claimPath + "'");
    }
  }

  public Kind kind() {
    return kind;
  }

  /** The client whose roles are used, or null for realm roles. */
  public String clientId() {
    return clientId;
  }

  public String claimPath() {
    return claimPath;
  }

  @Override
  public String toString() {
    return kind == Kind.REALM ? "realm roles" : "client roles on '" + clientId + "'";
  }
}

package org.openphc.cce.admin.client;

import java.time.Instant;
import java.util.Map;

/** A person as Keycloak holds them (the source of truth since improve/keycloak-users): the account and our admin-only attributes. */
public record KeycloakUser(
    String id,
    String username,
    String email,
    String firstName,
    String lastName,
    boolean enabled,
    boolean emailVerified,
    Instant createdAt,
    Map<String, String> attributes) {

  public static final String FACILITY_SCOPE = "facility_scope";
  public static final String SYSTEM = "cce_system";

  public String facilityScope() {
    String v = attributes.get(FACILITY_SCOPE);
    return v == null || v.isBlank() ? null : v;
  }

  /** The platform-created account (the bootstrap admin): read-only in the console. */
  public boolean isSystem() {
    return "true".equalsIgnoreCase(attributes.get(SYSTEM));
  }
}

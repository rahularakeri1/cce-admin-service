package org.openphc.cce.admin.dto;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.openphc.cce.admin.client.KeycloakUser;

/** A person as the console shows them — built from Keycloak (the id is the Keycloak user id). */
public record UserResponse(
    UUID id,
    String username,
    String email,
    String firstName,
    String lastName,
    String status,
    List<String> roles,
    String facilityScope,
    boolean isSystem,
    OffsetDateTime createdAt,
    /** What needs attention (INVITE_PENDING, INVITE_EXPIRED, RESET_PENDING, EMAIL_UNVERIFIED) or null. */
    String attention) {

  public static UserResponse from(KeycloakUser u, List<String> roleNames, String attention) {
    return new UserResponse(
        UUID.fromString(u.id()),
        u.username(),
        u.email(),
        u.firstName(),
        u.lastName(),
        u.enabled() ? "ACTIVE" : "INACTIVE",
        roleNames,
        u.facilityScope(),
        u.isSystem(),
        u.createdAt() == null ? null : u.createdAt().atOffset(java.time.ZoneOffset.UTC),
        attention);
  }
}

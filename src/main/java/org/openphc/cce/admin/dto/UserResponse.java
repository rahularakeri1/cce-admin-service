package org.openphc.cce.admin.dto;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.openphc.cce.admin.entity.User;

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
    OffsetDateTime lastLoginAt,
    OffsetDateTime createdAt,
    /** What needs attention (INVITE_PENDING, INVITE_EXPIRED, RESET_PENDING, EMAIL_UNVERIFIED) or null. From Keycloak. */
    String attention) {

  public static UserResponse from(User u, List<String> roleNames) {
    return new UserResponse(
        u.getId(),
        u.getUsername(),
        u.getEmail(),
        u.getFirstName(),
        u.getLastName(),
        u.getStatus().name(),
        roleNames,
        u.getFacilityScope(),
        u.isSystem(),
        u.getLastLoginAt(),
        u.getCreatedAt(),
        null);
  }

  public UserResponse withAttention(String attention) {
    return new UserResponse(id, username, email, firstName, lastName, status, roles, facilityScope, isSystem, lastLoginAt, createdAt, attention);
  }
}

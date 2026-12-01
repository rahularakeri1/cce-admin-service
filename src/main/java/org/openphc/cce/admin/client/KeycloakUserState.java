package org.openphc.cce.admin.client;

import java.time.Instant;
import java.util.Map;

/** What Keycloak's user list tells us about one person: enabled, email verified, created, and our attributes. (Whether a password is set needs the credentials call.) */
public record KeycloakUserState(
    String id,
    String username,
    boolean enabled,
    boolean emailVerified,
    Instant createdAt,
    Map<String, String> attributes) {}

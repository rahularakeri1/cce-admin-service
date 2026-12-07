package org.openphc.cce.admin.client;

import java.util.List;
import java.util.Optional;

/**
 * Reads who a signed-in person is from the identity provider, on every request (docs/architecture-overview.md §9.12):
 * their Keycloak id, whether they are enabled, and the roles they hold in the configured role pocket. Keycloak is the
 * source of truth for these; an interface so integration tests can answer without a real Keycloak.
 */
public interface IdentityDirectory {

  /** The user with this Keycloak id (the token's {@code sub}), or empty if there is no such user. */
  Optional<DirectoryUser> findById(String keycloakId);

  record DirectoryUser(String id, String username, String email, boolean enabled, List<String> roles) {}
}

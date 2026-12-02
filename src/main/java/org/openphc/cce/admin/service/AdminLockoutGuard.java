package org.openphc.cce.admin.service;

import java.util.List;
import org.openphc.cce.admin.client.KeycloakGateway;
import org.openphc.cce.admin.client.KeycloakUser;
import org.openphc.cce.admin.exception.ConflictException;
import org.springframework.stereotype.Component;

/** Never lets the console lock itself out: the last active SUPER_ADMIN cannot lose that access. Reads Keycloak. */
@Component
public class AdminLockoutGuard {

  static final String SUPER_ADMIN = "SUPER_ADMIN";

  private final KeycloakGateway keycloak;

  public AdminLockoutGuard(KeycloakGateway keycloak) {
    this.keycloak = keycloak;
  }

  /**
   * Call before an action that takes an ACTIVE user's SUPER_ADMIN access away (deactivating them, or removing the role).
   * A no-op unless that user currently holds it and is the only active holder.
   */
  public void assertNotLastSuperAdmin(String keycloakUserId) {
    List<String> holders = keycloak.usersInRole(SUPER_ADMIN);
    if (!holders.contains(keycloakUserId)) {
      return;
    }
    long active = holders.stream().map(keycloak::getUser).filter(u -> u.map(KeycloakUser::enabled).orElse(false)).count();
    if (active <= 1) {
      throw ConflictException.lastSuperAdmin();
    }
  }
}

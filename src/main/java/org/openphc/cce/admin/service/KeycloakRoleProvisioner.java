package org.openphc.cce.admin.service;

import org.openphc.cce.admin.client.KeycloakGateway;

/**
 * Re-saves a role's definition in Keycloak, in the configured pocket (docs/design-keycloak-users.md §2): the manual "Re-sync"
 * and the step after saving a role's permissions. Since the roles live in Keycloak (phase 6) the role normally exists already;
 * this only makes sure its description (the display name) is in place. One role at a time, never deleting any other role.
 */
@org.springframework.stereotype.Service
public class KeycloakRoleProvisioner {

  private final KeycloakGateway keycloak;
  private final RoleDirectory roles;

  public KeycloakRoleProvisioner(KeycloakGateway keycloak, RoleDirectory roles) {
    this.keycloak = keycloak;
    this.roles = roles;
  }

  /** Creates (or updates) the role in Keycloak; a failure is {@code 502 KEYCLOAK_SYNC_FAILED}. */
  public void ensure(String roleName) {
    String description = roles.findByName(roleName).map(r -> r.getDisplayName()).orElse(null);
    keycloak.ensureRole(roleName, description);
  }
}

package org.openphc.cce.admin.service;

import org.openphc.cce.admin.client.KeycloakGateway;
import org.openphc.cce.admin.exception.SyncFailedException;
import org.openphc.cce.admin.repository.RoleRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Keeps a role's definition in Keycloak, in the configured pocket (docs/design-keycloak-users.md §2). Replaces
 * gateway-service's sync, which this service no longer calls: one role at a time, never deleting any other role.
 * Runs after the database change has committed, so a Keycloak failure never undoes it.
 */
@Service
public class KeycloakRoleProvisioner {

  private static final Logger log = LoggerFactory.getLogger(KeycloakRoleProvisioner.class);

  private final KeycloakGateway keycloak;
  private final RoleRepository roleRepository;

  public KeycloakRoleProvisioner(KeycloakGateway keycloak, RoleRepository roleRepository) {
    this.keycloak = keycloak;
    this.roleRepository = roleRepository;
  }

  /** Creates (or updates) the role in Keycloak; a failure is {@code 502 KEYCLOAK_SYNC_FAILED} and Re-sync retries it. */
  public void ensure(String roleName) {
    String description = roleRepository.findByName(roleName).map(r -> r.getDisplayName()).orElse(null);
    keycloak.ensureRole(roleName, description);
  }

  /** Best effort, for role creation: a failure is logged; saving the role's permissions or Re-sync creates it later. */
  public boolean tryEnsure(String roleName) {
    try {
      ensure(roleName);
      return true;
    } catch (SyncFailedException e) {
      log.warn("Could not create role {} in Keycloak yet (saving its permissions or Re-sync will): {}", roleName, e.getMessage());
      return false;
    }
  }

  /** Best effort, after a role was deleted here: removes exactly that role from Keycloak. */
  public void tryDelete(String roleName) {
    try {
      keycloak.deleteRole(roleName);
    } catch (SyncFailedException e) {
      log.warn("Could not delete role {} from Keycloak: {}", roleName, e.getMessage());
    }
  }
}

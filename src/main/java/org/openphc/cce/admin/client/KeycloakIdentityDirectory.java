package org.openphc.cce.admin.client;

import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.WebApplicationException;
import java.util.List;
import java.util.Optional;
import org.keycloak.admin.client.Keycloak;
import org.keycloak.admin.client.resource.RealmResource;
import org.keycloak.admin.client.resource.UserResource;
import org.keycloak.representations.idm.ClientRepresentation;
import org.keycloak.representations.idm.RoleRepresentation;
import org.keycloak.representations.idm.UserRepresentation;
import org.openphc.cce.admin.config.KeycloakProperties;
import org.openphc.cce.admin.config.RolePocket;
import org.openphc.cce.admin.exception.KeycloakErrorException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * {@link IdentityDirectory} backed by Keycloak's Admin API, read directly on each call (no cache) so a deactivation or a role
 * change applies on the very next request, exactly as when this service read its own tables. Roles come from the pocket
 * {@link RolePocket} names: realm roles, or client roles on one client.
 */
@Component
public class KeycloakIdentityDirectory implements IdentityDirectory {

  private static final Logger log = LoggerFactory.getLogger(KeycloakIdentityDirectory.class);

  private final KeycloakProperties props;
  private final RolePocket pocket;
  private volatile Keycloak client;
  private volatile String roleClientUuid;

  public KeycloakIdentityDirectory(KeycloakProperties props, RolePocket pocket) {
    this.props = props;
    this.pocket = pocket;
    log.info("Identity directory: Keycloak realm '{}', roles read from {}", props.realm(), pocket);
  }

  @Override
  public Optional<DirectoryUser> findById(String keycloakId) {
    if (keycloakId == null || keycloakId.isBlank()) {
      return Optional.empty();
    }
    try {
      UserResource resource = realm().users().get(keycloakId);
      UserRepresentation user = resource.toRepresentation();
      List<RoleRepresentation> mapped =
          pocket.kind() == RolePocket.Kind.REALM
              ? resource.roles().realmLevel().listEffective() // effective: includes the roles the user's groups give
              : resource.roles().clientLevel(roleClientUuid()).listEffective();
      List<String> roles = mapped.stream().map(RoleRepresentation::getName).sorted().toList();
      return Optional.of(
          new DirectoryUser(
              user.getId(), user.getUsername(), user.getEmail(), Boolean.TRUE.equals(user.isEnabled()), roles));
    } catch (NotFoundException e) {
      return Optional.empty();
    } catch (WebApplicationException | ProcessingException e) {
      throw new KeycloakErrorException("Could not read the signed-in user from Keycloak", e);
    }
  }

  private String roleClientUuid() {
    String uuid = roleClientUuid;
    if (uuid == null) {
      List<ClientRepresentation> found = realm().clients().findByClientId(pocket.clientId());
      if (found.isEmpty()) {
        throw new IllegalStateException(
            "JWT_ROLES_CLAIM_PATH names client '" + pocket.clientId() + "', which does not exist in realm " + props.realm());
      }
      uuid = found.get(0).getId();
      roleClientUuid = uuid;
    }
    return uuid;
  }

  private RealmResource realm() {
    Keycloak k = client;
    if (k == null) {
      synchronized (this) {
        if (client == null) {
          client = AdminClientKeycloakGateway.buildClient(props);
        }
        k = client;
      }
    }
    return k.realm(props.realm());
  }
}

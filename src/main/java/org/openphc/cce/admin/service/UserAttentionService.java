package org.openphc.cce.admin.service;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import org.openphc.cce.admin.client.KeycloakGateway;
import org.openphc.cce.admin.client.KeycloakUser;
import org.openphc.cce.admin.config.KeycloakProperties;
import org.openphc.cce.admin.exception.KeycloakErrorException;
import org.springframework.stereotype.Service;

/** "Needs attention" for one person, worked out from what Keycloak already told us plus (only when needed) their credentials. */
@Service
public class UserAttentionService {

  private final KeycloakGateway keycloak;
  private final KeycloakProperties properties;

  public UserAttentionService(KeycloakGateway keycloak, KeycloakProperties properties) {
    this.keycloak = keycloak;
    this.properties = properties;
  }

  /** The attention state's name, or null when nothing needs attention. */
  public String forUser(KeycloakUser user, Instant now) {
    Duration lifespan = Duration.ofSeconds(properties.inviteLifespanSeconds());
    Attention a =
        Attention.of(
            user,
            now,
            lifespan,
            () -> {
              try {
                return keycloak.passwordCreatedAt(user.id());
              } catch (KeycloakErrorException e) {
                return Optional.empty();
              }
            });
    return a == null ? null : a.name();
  }
}

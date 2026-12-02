package org.openphc.cce.admin.service;

import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.openphc.cce.admin.client.KeycloakGateway;
import org.openphc.cce.admin.client.KeycloakUserState;
import org.openphc.cce.admin.config.KeycloakProperties;
import org.openphc.cce.admin.exception.SyncFailedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/** Fills in "needs attention" for the Users screen from Keycloak. Best effort: if Keycloak can't be read, the field is simply empty. */
@Service
public class UserAttentionService {

  private static final Logger log = LoggerFactory.getLogger(UserAttentionService.class);

  private final KeycloakGateway keycloak;
  private final KeycloakProperties properties;

  public UserAttentionService(KeycloakGateway keycloak, KeycloakProperties properties) {
    this.keycloak = keycloak;
    this.properties = properties;
  }

  /** username → attention name, only for users that need attention. One Keycloak call for the whole page. */
  public Map<String, String> forUsernames(Collection<String> usernames) {
    Map<String, String> result = new HashMap<>();
    if (usernames.isEmpty()) {
      return result;
    }
    try {
      Map<String, KeycloakUserState> states = keycloak.userStates();
      Instant now = Instant.now();
      for (String username : usernames) {
        KeycloakUserState state = states.get(username);
        if (state != null) {
          Attention a = compute(state, now);
          if (a != null) {
            result.put(username, a.name());
          }
        }
      }
    } catch (SyncFailedException e) {
      log.warn("Could not read user states from Keycloak for 'needs attention': {}", e.getMessage());
    }
    return result;
  }

  public String forUsername(String username) {
    return forUsernames(java.util.List.of(username)).get(username);
  }

  private Attention compute(KeycloakUserState state, Instant now) {
    Duration lifespan = Duration.ofSeconds(properties.inviteLifespanSeconds());
    return Attention.of(state, now, lifespan, () -> {
      try {
        return keycloak.passwordCreatedAt(state.id());
      } catch (SyncFailedException e) {
        return Optional.empty();
      }
    });
  }
}

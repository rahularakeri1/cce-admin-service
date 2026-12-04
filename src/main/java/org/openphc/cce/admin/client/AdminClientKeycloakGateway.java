package org.openphc.cce.admin.client;

import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.jboss.resteasy.client.jaxrs.internal.ResteasyClientBuilderImpl;
import org.keycloak.OAuth2Constants;
import org.keycloak.admin.client.CreatedResponseUtil;
import org.keycloak.admin.client.Keycloak;
import org.keycloak.admin.client.KeycloakBuilder;
import org.keycloak.admin.client.resource.RealmResource;
import org.keycloak.admin.client.resource.RoleScopeResource;
import org.keycloak.admin.client.resource.RolesResource;
import org.keycloak.representations.idm.ClientRepresentation;
import org.keycloak.representations.idm.RealmRepresentation;
import org.keycloak.representations.idm.RoleRepresentation;
import org.keycloak.representations.idm.UserRepresentation;
import org.openphc.cce.admin.config.KeycloakProperties;
import org.openphc.cce.admin.config.RolePocket;
import org.openphc.cce.admin.exception.SyncFailedException;
import org.springframework.stereotype.Component;

/** keycloak-admin-client behind the {@link KeycloakGateway} interface. Built lazily on first use. */
@Component
public class AdminClientKeycloakGateway implements KeycloakGateway {

  private final KeycloakProperties props;
  private final RolePocket pocket;
  private volatile String roleClientUuid;
  private volatile Keycloak client;

  public AdminClientKeycloakGateway(KeycloakProperties props, RolePocket pocket) {
    this.props = props;
    this.pocket = pocket;
  }

  private RealmResource realm() {
    Keycloak k = client;
    if (k == null) {
      synchronized (this) {
        if (client == null) {
          client = buildClient(props);
        }
        k = client;
      }
    }
    return k.realm(props.realm());
  }

  /** Builds the Admin API client (also used by {@link KeycloakIdentityDirectory}). */
  static Keycloak buildClient(KeycloakProperties props) {
    // Explicit timeouts: a hung Keycloak must become a 502, not a hung request holding a DB
    // transaction open (user creation keeps one open across the Keycloak calls).
    var http =
        new ResteasyClientBuilderImpl()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .connectionPoolSize(10)
            .build();
    KeycloakBuilder builder = KeycloakBuilder.builder().serverUrl(props.serverUrl()).resteasyClient(http);
    if (props.useClientCredentials()) {
      return builder
          .realm(props.realm())
          .grantType(OAuth2Constants.CLIENT_CREDENTIALS)
          .clientId(props.adminClientId())
          .clientSecret(props.adminClientSecret())
          .build();
    }
    return builder
        .realm(props.adminRealm())
        .grantType(OAuth2Constants.PASSWORD)
        .clientId(props.adminClientId())
        .username(props.adminUsername())
        .password(props.adminPassword())
        .build();
  }


  /** The roles of the configured pocket: realm roles, or the roles of one client (JWT_ROLES_CLAIM_PATH). */
  private RolesResource rolesResource(RealmResource realm) {
    return pocket.kind() == RolePocket.Kind.REALM ? realm.roles() : realm.clients().get(roleClientUuid(realm)).roles();
  }

  private RoleScopeResource userScope(RealmResource realm, String keycloakUserId) {
    var mappings = realm.users().get(keycloakUserId).roles();
    return pocket.kind() == RolePocket.Kind.REALM ? mappings.realmLevel() : mappings.clientLevel(roleClientUuid(realm));
  }

  private String roleClientUuid(RealmResource realm) {
    String uuid = roleClientUuid;
    if (uuid == null) {
      List<ClientRepresentation> found = realm.clients().findByClientId(pocket.clientId());
      if (found.isEmpty()) {
        throw new IllegalStateException("JWT_ROLES_CLAIM_PATH names client '" + pocket.clientId() + "', which does not exist");
      }
      uuid = found.get(0).getId();
      roleClientUuid = uuid;
    }
    return uuid;
  }

  @Override
  public void ensureRole(String roleName, String description) {
    try {
      RolesResource roles = rolesResource(realm());
      try {
        RoleRepresentation existing = roles.get(roleName).toRepresentation();
        if (description != null && !description.equals(existing.getDescription())) {
          existing.setDescription(description);
          roles.get(roleName).update(existing);
        }
      } catch (NotFoundException e) {
        RoleRepresentation role = new RoleRepresentation();
        role.setName(roleName);
        role.setDescription(description);
        roles.create(role);
      }
    } catch (RuntimeException e) {
      throw failure("creating role " + roleName + " (" + pocket + ")", e);
    }
  }

  @Override
  public List<KeycloakRole> listRoles() {
    try {
      return rolesResource(realm()).list(0, 1000, false).stream().map(AdminClientKeycloakGateway::toRole).toList();
    } catch (RuntimeException e) {
      throw failure("listing roles (" + pocket + ")", e);
    }
  }

  @Override
  public java.util.Optional<KeycloakRole> findRole(String roleName) {
    try {
      return java.util.Optional.of(toRole(rolesResource(realm()).get(roleName).toRepresentation()));
    } catch (NotFoundException e) {
      return java.util.Optional.empty();
    } catch (RuntimeException e) {
      throw failure("reading role " + roleName + " (" + pocket + ")", e);
    }
  }

  @Override
  public KeycloakRole saveRole(String roleName, String description, java.util.Map<String, String> attributes) {
    try {
      RolesResource roles = rolesResource(realm());
      RoleRepresentation role;
      boolean exists = true;
      try {
        role = roles.get(roleName).toRepresentation();
      } catch (NotFoundException e) {
        exists = false;
        role = new RoleRepresentation();
        role.setName(roleName);
      }
      role.setDescription(description);
      java.util.Map<String, List<String>> merged =
          role.getAttributes() == null ? new java.util.HashMap<>() : new java.util.HashMap<>(role.getAttributes());
      if (attributes != null) {
        attributes.forEach(
            (k, v) -> {
              if (v == null) {
                merged.remove(k);
              } else {
                merged.put(k, List.of(v));
              }
            });
      }
      role.setAttributes(merged);
      if (exists) {
        roles.get(roleName).update(role);
      } else {
        roles.create(role);
      }
      return toRole(roles.get(roleName).toRepresentation());
    } catch (RuntimeException e) {
      throw failure("saving role " + roleName + " (" + pocket + ")", e);
    }
  }

  private static KeycloakRole toRole(RoleRepresentation r) {
    java.util.Map<String, String> attrs = new java.util.HashMap<>();
    if (r.getAttributes() != null) {
      r.getAttributes().forEach((k, v) -> {
        if (v != null && !v.isEmpty()) {
          attrs.put(k, v.get(0));
        }
      });
    }
    return new KeycloakRole(r.getId(), r.getName(), r.getDescription(), attrs);
  }

  @Override
  public void deleteRole(String roleName) {
    try {
      rolesResource(realm()).deleteRole(roleName);
    } catch (NotFoundException e) {
      // already gone
    } catch (RuntimeException e) {
      throw failure("deleting role " + roleName + " (" + pocket + ")", e);
    }
  }

  @Override
  public void assignRoles(String keycloakUserId, Collection<String> roleNames) {
    if (roleNames.isEmpty()) {
      return;
    }
    try {
      RealmResource realm = realm();
      RolesResource roles = rolesResource(realm);
      List<RoleRepresentation> reps = new ArrayList<>();
      for (String name : roleNames) {
        reps.add(roles.get(name).toRepresentation());
      }
      userScope(realm, keycloakUserId).add(reps);
    } catch (RuntimeException e) {
      throw failure("assigning roles (" + pocket + ")", e);
    }
  }

  @Override
  public void removeRoles(String keycloakUserId, Collection<String> roleNames) {
    if (roleNames.isEmpty()) {
      return;
    }
    try {
      RealmResource realm = realm();
      RolesResource roles = rolesResource(realm);
      List<RoleRepresentation> reps = new ArrayList<>();
      for (String name : roleNames) {
        reps.add(roles.get(name).toRepresentation());
      }
      userScope(realm, keycloakUserId).remove(reps);
    } catch (RuntimeException e) {
      throw failure("removing roles (" + pocket + ")", e);
    }
  }

  @Override
  public String createUser(KeycloakUserSpec spec) {
    UserRepresentation user = new UserRepresentation();
    user.setUsername(spec.username());
    user.setEmail(spec.email());
    user.setFirstName(spec.firstName());
    user.setLastName(spec.lastName());
    user.setEnabled(true);
    user.setEmailVerified(false);

    try (Response response = realm().users().create(user)) {
      if (response.getStatus() == Response.Status.CONFLICT.getStatusCode()) {
        String body = response.hasEntity() ? response.readEntity(String.class) : "";
        KeycloakUserExistsException.Field field =
            body.toLowerCase().contains("username")
                ? KeycloakUserExistsException.Field.USERNAME
                : KeycloakUserExistsException.Field.EMAIL;
        throw new KeycloakUserExistsException(field, "Keycloak already has that " + field.name().toLowerCase());
      }
      return CreatedResponseUtil.getCreatedId(response);
    } catch (KeycloakUserExistsException e) {
      throw e;
    } catch (WebApplicationException e) {
      throw new SyncFailedException(
          "Keycloak rejected user creation (HTTP " + e.getResponse().getStatus() + ")", e);
    } catch (RuntimeException e) {
      throw failure("creating the user", e);
    }
  }


  @Override
  public String findUserId(String username) {
    try {
      List<UserRepresentation> found = realm().users().searchByUsername(username, true);
      if (found.isEmpty()) {
        throw new SyncFailedException("User '" + username + "' does not exist in Keycloak");
      }
      return found.get(0).getId();
    } catch (SyncFailedException e) {
      throw e;
    } catch (RuntimeException e) {
      throw failure("looking the user up", e);
    }
  }

  @Override
  public KeycloakUserProfile updateUser(String keycloakUserId, KeycloakUserProfile profile) {
    try {
      var resource = realm().users().get(keycloakUserId);
      UserRepresentation user = resource.toRepresentation();
      KeycloakUserProfile before =
          new KeycloakUserProfile(user.getFirstName(), user.getLastName(), user.getEmail(), user.isEmailVerified());
      // Keycloak leaves a name alone when it is missing from the update, so "no name" is sent as an empty string, which clears it.
      // This also makes the reversal exact when the name used to be empty.
      user.setFirstName(profile.firstName() == null ? "" : profile.firstName());
      user.setLastName(profile.lastName() == null ? "" : profile.lastName());
      user.setEmail(profile.email());
      if (profile.emailVerified() != null) {
        user.setEmailVerified(profile.emailVerified());
      }
      resource.update(user);
      return before;
    } catch (RuntimeException e) {
      throw failure("updating the user", e);
    }
  }

  @Override
  public void setEnabled(String keycloakUserId, boolean enabled) {
    try {
      var resource = realm().users().get(keycloakUserId);
      UserRepresentation user = resource.toRepresentation();
      user.setEnabled(enabled);
      resource.update(user);
    } catch (RuntimeException e) {
      throw failure(enabled ? "enabling the user" : "disabling the user", e);
    }
  }


  @Override
  public void setAttributes(String keycloakUserId, java.util.Map<String, String> attributes) {
    try {
      var resource = realm().users().get(keycloakUserId);
      UserRepresentation user = resource.toRepresentation();
      java.util.Map<String, List<String>> merged =
          user.getAttributes() == null ? new java.util.HashMap<>() : new java.util.HashMap<>(user.getAttributes());
      attributes.forEach(
          (name, value) -> {
            if (value == null) {
              merged.remove(name);
            } else {
              merged.put(name, List.of(value));
            }
          });
      user.setAttributes(merged);
      resource.update(user);
    } catch (RuntimeException e) {
      throw failure("setting user attributes", e);
    }
  }

  @Override
  public java.util.Optional<KeycloakUser> getUser(String keycloakUserId) {
    try {
      return java.util.Optional.of(toUser(realm().users().get(keycloakUserId).toRepresentation()));
    } catch (NotFoundException e) {
      return java.util.Optional.empty();
    } catch (RuntimeException e) {
      throw failure("reading the user", e);
    }
  }

  @Override
  public List<KeycloakUser> listUsers() {
    try {
      return realm().users().search("*", 0, READ_LIMIT, false).stream().map(AdminClientKeycloakGateway::toUser).toList();
    } catch (RuntimeException e) {
      throw failure("reading users", e);
    }
  }

  @Override
  public List<String> rolesOf(String keycloakUserId) {
    try {
      RealmResource realm = realm();
      return userScope(realm, keycloakUserId).listAll().stream().map(RoleRepresentation::getName).sorted().toList();
    } catch (RuntimeException e) {
      throw failure("reading the user's roles (" + pocket + ")", e);
    }
  }

  @Override
  public List<String> usersInRole(String roleName) {
    try {
      return rolesResource(realm()).get(roleName).getUserMembers(0, READ_LIMIT).stream().map(UserRepresentation::getId).toList();
    } catch (NotFoundException e) {
      return List.of();
    } catch (RuntimeException e) {
      throw failure("listing the holders of role " + roleName + " (" + pocket + ")", e);
    }
  }

  @Override
  public void deleteUser(String keycloakUserId) {
    try (Response response = realm().users().delete(keycloakUserId)) {
      if (response.getStatus() >= 300 && response.getStatus() != 404) {
        throw new SyncFailedException("Keycloak refused to delete the user (HTTP " + response.getStatus() + ")");
      }
    } catch (SyncFailedException e) {
      throw e;
    } catch (RuntimeException e) {
      throw failure("deleting the user", e);
    }
  }

  @Override
  public java.util.Optional<java.time.Instant> passwordCreatedAt(String keycloakUserId) {
    try {
      return realm().users().get(keycloakUserId).credentials().stream()
          .filter(c -> "password".equals(c.getType()) && c.getCreatedDate() != null)
          .map(c -> java.time.Instant.ofEpochMilli(c.getCreatedDate()))
          .max(java.util.Comparator.naturalOrder());
    } catch (RuntimeException e) {
      throw failure("reading the user's credentials", e);
    }
  }

  @Override
  public RealmSettings realmSettings() {
    try {
      RealmRepresentation r = realm().toRepresentation();
      java.util.Map<String, String> smtp = r.getSmtpServer();
      String host = smtp == null ? null : smtp.get("host");
      return new RealmSettings(host != null && !host.isBlank(), Boolean.TRUE.equals(r.isBruteForceProtected()));
    } catch (RuntimeException e) {
      throw failure("reading the realm settings", e);
    }
  }

  private static KeycloakUser toUser(UserRepresentation u) {
    java.util.Map<String, String> attributes = new java.util.HashMap<>();
    if (u.getAttributes() != null) {
      u.getAttributes().forEach((k, v) -> {
        if (v != null && !v.isEmpty()) {
          attributes.put(k, v.get(0));
        }
      });
    }
    return new KeycloakUser(
        u.getId(),
        u.getUsername(),
        u.getEmail(),
        u.getFirstName(),
        u.getLastName(),
        Boolean.TRUE.equals(u.isEnabled()),
        Boolean.TRUE.equals(u.isEmailVerified()),
        u.getCreatedTimestamp() == null ? null : java.time.Instant.ofEpochMilli(u.getCreatedTimestamp()),
        attributes);
  }

  @Override
  public void logoutUser(String keycloakUserId) {
    try {
      realm().users().get(keycloakUserId).logout();
    } catch (RuntimeException e) {
      throw failure("ending the user's sessions", e);
    }
  }

  @Override
  public void sendActionsEmail(String keycloakUserId, List<String> actions, long lifespanSeconds) {
    try {
      var user = realm().users().get(keycloakUserId);
      int lifespan = (int) lifespanSeconds;
      if (props.inviteClientId() != null && !props.inviteClientId().isBlank()) {
        user.executeActionsEmail(props.inviteClientId(), props.inviteRedirectUri(), lifespan, actions);
      } else {
        user.executeActionsEmail(actions, lifespan);
      }
    } catch (RuntimeException e) {
      throw failure("sending the invitation email", e);
    }
  }

  private final java.util.Map<String, String> clientUuids = new java.util.concurrent.ConcurrentHashMap<>();

  /** The internal id of a client, looked up once by its clientId. */
  private String clientUuid(RealmResource realm, String clientId) {
    return clientUuids.computeIfAbsent(
        clientId,
        id -> {
          List<ClientRepresentation> found = realm.clients().findByClientId(id);
          if (found.isEmpty()) {
            throw new IllegalStateException("Keycloak client '" + id + "' does not exist in realm " + props.realm());
          }
          return found.get(0).getId();
        });
  }

  @Override
  public void ensureClientRole(String clientId, String roleName, String description) {
    try {
      RealmResource realm = realm();
      RolesResource roles = realm.clients().get(clientUuid(realm, clientId)).roles();
      try {
        roles.get(roleName).toRepresentation();
      } catch (NotFoundException e) {
        RoleRepresentation role = new RoleRepresentation();
        role.setName(roleName);
        role.setDescription(description);
        role.setClientRole(true);
        roles.create(role);
      }
    } catch (RuntimeException e) {
      throw failure("creating role " + roleName + " on client " + clientId, e);
    }
  }

  @Override
  public List<String> clientRoleComposites(String roleName, String clientId) {
    try {
      RealmResource realm = realm();
      return rolesResource(realm).get(roleName).getClientRoleComposites(clientUuid(realm, clientId)).stream()
          .map(RoleRepresentation::getName)
          .sorted()
          .toList();
    } catch (NotFoundException e) {
      return List.of();
    } catch (RuntimeException e) {
      throw failure("reading the menus of role " + roleName, e);
    }
  }

  @Override
  public void addClientRoleComposites(String roleName, String clientId, Collection<String> clientRoleNames) {
    changeComposites(roleName, clientId, clientRoleNames, true);
  }

  @Override
  public void removeClientRoleComposites(String roleName, String clientId, Collection<String> clientRoleNames) {
    changeComposites(roleName, clientId, clientRoleNames, false);
  }

  private void changeComposites(String roleName, String clientId, Collection<String> clientRoleNames, boolean add) {
    if (clientRoleNames.isEmpty()) {
      return;
    }
    try {
      RealmResource realm = realm();
      RolesResource clientRoles = realm.clients().get(clientUuid(realm, clientId)).roles();
      List<RoleRepresentation> reps = new ArrayList<>();
      for (String name : clientRoleNames) {
        reps.add(clientRoles.get(name).toRepresentation());
      }
      var role = rolesResource(realm).get(roleName);
      if (add) {
        role.addComposites(reps);
      } else {
        role.deleteComposites(reps);
      }
    } catch (RuntimeException e) {
      throw failure((add ? "adding menus to" : "removing menus from") + " role " + roleName, e);
    }
  }

  private static SyncFailedException failure(String what, RuntimeException e) {
    String detail =
        e instanceof ProcessingException
            ? "Keycloak unreachable or timed out"
            : e instanceof WebApplicationException w
                ? "HTTP " + w.getResponse().getStatus()
                : (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
    return new SyncFailedException("Keycloak failed while " + what + ": " + detail, e);
  }
}

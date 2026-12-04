package org.openphc.cce.admin.testsupport;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.openphc.cce.admin.client.KeycloakGateway;
import org.openphc.cce.admin.client.KeycloakRole;
import org.openphc.cce.admin.client.KeycloakUser;
import org.openphc.cce.admin.client.KeycloakUserExistsException;
import org.openphc.cce.admin.client.KeycloakUserProfile;
import org.openphc.cce.admin.client.KeycloakUserSpec;
import org.openphc.cce.admin.client.RealmSettings;
import org.openphc.cce.admin.exception.SyncFailedException;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

/**
 * The Keycloak gateway on top of {@link FakeRealm}: it really changes the in-memory people and roles, records every call (in order)
 * in {@link #calls()}, and can be told to fail: {@code failOn("sendActionsEmail", e)} makes that method throw until {@link #reset()}.
 */
@Component
@Primary
public class FakeKeycloak implements KeycloakGateway {

  private final FakeRealm realm;
  private final List<String> calls = Collections.synchronizedList(new ArrayList<>());
  private final Map<String, RuntimeException> failures = new HashMap<>();
  private final Map<String, Integer> failOnCall = new HashMap<>(); // method -> the call number (1-based) that fails, once

  public FakeKeycloak(FakeRealm realm) {
    this.realm = realm;
  }

  public void reset() {
    calls.clear();
    failures.clear();
    failOnCall.clear();
  }

  public List<String> calls() {
    return new ArrayList<>(calls);
  }

  public long count(String method) {
    return calls.stream().filter(c -> c.equals(method) || c.startsWith(method + ":")).count();
  }

  public void failOn(String method, RuntimeException e) {
    failures.put(method, e);
  }

  /** Only the n-th call (1-based, counted from now) of this method fails; the others work. */
  public void failOnNthCall(String method, int n, RuntimeException e) {
    calls.removeIf(c -> c.equals(method) || c.startsWith(method + ":"));
    failures.put(method + "#nth", e);
    failOnCall.put(method, n);
  }

  public void stopFailing(String method) {
    failures.remove(method);
  }

  private void enter(String method, String detail) {
    calls.add(detail == null ? method : method + ":" + detail);
    RuntimeException e = failures.get(method);
    if (e != null) {
      throw e;
    }
    Integer nth = failOnCall.get(method);
    if (nth != null && count(method) == nth) {
      throw failures.get(method + "#nth");
    }
  }

  private FakeRealm.Person need(String id) {
    FakeRealm.Person p = realm.person(id);
    if (p == null) {
      throw new SyncFailedException("Keycloak has no user " + id);
    }
    return p;
  }

  @Override
  public void ensureRole(String roleName, String description) {
    enter("ensureRole", roleName);
    realm.addRole(roleName);
  }

  @Override
  public List<KeycloakRole> listRoles() {
    enter("listRoles", null);
    return realm.roles().stream().map(FakeKeycloak::toRole).toList();
  }

  @Override
  public Optional<KeycloakRole> findRole(String roleName) {
    enter("findRole", roleName);
    return Optional.ofNullable(realm.role(roleName)).map(FakeKeycloak::toRole);
  }

  @Override
  public KeycloakRole saveRole(String roleName, String description, Map<String, String> attributes) {
    enter("saveRole", roleName);
    FakeRealm.RealmRole r = realm.addRole(roleName);
    r.description = description;
    attributes.forEach((k, v) -> {
      if (v == null) {
        r.attributes.remove(k);
      } else {
        r.attributes.put(k, v);
      }
    });
    return toRole(r);
  }

  @Override
  public void deleteRole(String roleName) {
    enter("deleteRole", roleName);
    realm.removeRole(roleName);
  }

  @Override
  public void ensureClientRole(String clientId, String roleName, String description) {
    enter("ensureClientRole", clientId + "/" + roleName);
    realm.addClientRole(clientId, roleName);
  }

  @Override
  public List<String> clientRoleComposites(String roleName, String clientId) {
    enter("clientRoleComposites", roleName);
    return realm.composites(roleName, clientId);
  }

  @Override
  public void addClientRoleComposites(String roleName, String clientId, Collection<String> clientRoleNames) {
    enter("addClientRoleComposites", roleName + ":" + String.join(",", clientRoleNames));
    needComposable(roleName, clientId, clientRoleNames);
    clientRoleNames.forEach(n -> realm.addComposite(roleName, clientId, n));
  }

  @Override
  public void removeClientRoleComposites(String roleName, String clientId, Collection<String> clientRoleNames) {
    enter("removeClientRoleComposites", roleName + ":" + String.join(",", clientRoleNames));
    needComposable(roleName, clientId, clientRoleNames);
    clientRoleNames.forEach(n -> realm.removeComposite(roleName, clientId, n));
  }

  private void needComposable(String roleName, String clientId, Collection<String> clientRoleNames) {
    if (!realm.roleExists(roleName)) {
      throw new SyncFailedException("Keycloak has no role " + roleName);
    }
    for (String n : clientRoleNames) {
      if (!realm.clientRoleExists(clientId, n)) {
        throw new SyncFailedException("Keycloak client " + clientId + " has no role " + n);
      }
    }
  }

  @Override
  public String createUser(KeycloakUserSpec spec) {
    enter("createUser", spec.username());
    for (FakeRealm.Person p : realm.all()) {
      if (spec.username().equalsIgnoreCase(p.username)) {
        throw new KeycloakUserExistsException(KeycloakUserExistsException.Field.USERNAME, "exists");
      }
      if (spec.email().equalsIgnoreCase(p.email)) {
        throw new KeycloakUserExistsException(KeycloakUserExistsException.Field.EMAIL, "exists");
      }
    }
    FakeRealm.Person p = new FakeRealm.Person();
    p.username = spec.username();
    p.email = spec.email();
    p.firstName = spec.firstName();
    p.lastName = spec.lastName();
    p.emailVerified = false;
    p.passwordCreatedAt = null; // no password until the person finishes the invitation
    realm.add(p);
    return p.keycloakId;
  }

  @Override
  public void assignRoles(String keycloakUserId, Collection<String> roleNames) {
    enter("assignRoles", String.join(",", roleNames));
    FakeRealm.Person p = need(keycloakUserId);
    for (String n : roleNames) {
      if (!realm.roleExists(n)) {
        throw new SyncFailedException("Keycloak has no role " + n);
      }
    }
    p.roles.addAll(roleNames);
  }

  @Override
  public String findUserId(String username) {
    enter("findUserId", username);
    return realm.all().stream().filter(p -> username.equalsIgnoreCase(p.username)).map(p -> p.keycloakId).findFirst()
        .orElseThrow(() -> new SyncFailedException("Keycloak has no user " + username));
  }

  @Override
  public KeycloakUserProfile updateUser(String keycloakUserId, KeycloakUserProfile profile) {
    enter("updateUser", null);
    FakeRealm.Person p = need(keycloakUserId);
    KeycloakUserProfile before = new KeycloakUserProfile(p.firstName, p.lastName, p.email, p.emailVerified);
    p.firstName = profile.firstName();
    p.lastName = profile.lastName();
    p.email = profile.email();
    if (profile.emailVerified() != null) {
      p.emailVerified = profile.emailVerified();
    }
    return before;
  }

  @Override
  public void setEnabled(String keycloakUserId, boolean enabled) {
    enter("setEnabled", String.valueOf(enabled));
    need(keycloakUserId).enabled = enabled;
  }

  @Override
  public void removeRoles(String keycloakUserId, Collection<String> roleNames) {
    enter("removeRoles", String.join(",", roleNames));
    need(keycloakUserId).roles.removeAll(roleNames);
  }

  @Override
  public void setAttributes(String keycloakUserId, Map<String, String> attributes) {
    enter("setAttributes", null);
    FakeRealm.Person p = need(keycloakUserId);
    attributes.forEach((k, v) -> {
      if (v == null) {
        p.attributes.remove(k);
      } else {
        p.attributes.put(k, v);
      }
    });
  }

  @Override
  public Optional<KeycloakUser> getUser(String keycloakUserId) {
    enter("getUser", null);
    FakeRealm.Person p = realm.person(keycloakUserId);
    return p == null ? Optional.empty() : Optional.of(toUser(p));
  }

  @Override
  public List<KeycloakUser> listUsers() {
    enter("listUsers", null);
    return realm.all().stream().limit(READ_LIMIT).map(FakeKeycloak::toUser).toList(); // as Keycloak's search, capped
  }

  @Override
  public List<String> rolesOf(String keycloakUserId) {
    enter("rolesOf", null);
    return List.copyOf(need(keycloakUserId).roles);
  }

  @Override
  public List<String> usersInRole(String roleName) {
    enter("usersInRole", roleName);
    return realm.all().stream().filter(p -> p.roles.contains(roleName)).map(p -> p.keycloakId).toList();
  }

  @Override
  public void deleteUser(String keycloakUserId) {
    enter("deleteUser", null);
    realm.remove(keycloakUserId);
  }

  @Override
  public Optional<Instant> passwordCreatedAt(String keycloakUserId) {
    enter("passwordCreatedAt", null);
    return Optional.ofNullable(need(keycloakUserId).passwordCreatedAt);
  }

  @Override
  public void logoutUser(String keycloakUserId) {
    enter("logoutUser", null);
  }

  @Override
  public void sendActionsEmail(String keycloakUserId, List<String> actions, long lifespanSeconds) {
    enter("sendActionsEmail", String.join(",", actions));
    need(keycloakUserId);
  }

  @Override
  public RealmSettings realmSettings() {
    enter("realmSettings", null);
    return new RealmSettings(realm.emailConfigured, realm.bruteForceProtected);
  }

  private static KeycloakRole toRole(FakeRealm.RealmRole r) {
    return new KeycloakRole(r.id, r.name, r.description, new HashMap<>(r.attributes));
  }

  private static KeycloakUser toUser(FakeRealm.Person p) {
    return new KeycloakUser(p.keycloakId, p.username, p.email, p.firstName, p.lastName, p.enabled, p.emailVerified, p.createdAt, new HashMap<>(p.attributes));
  }
}

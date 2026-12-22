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
import org.openphc.cce.admin.exception.KeycloakErrorException;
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
      throw new KeycloakErrorException("Keycloak has no user " + id);
    }
    return p;
  }

  @Override
  public List<KeycloakRole> listRoles() {
    enter("listRoles", null);
    return realm.roles().stream().map(this::toRole).toList();
  }

  @Override
  public Optional<KeycloakRole> findRole(String roleName) {
    enter("findRole", roleName);
    return Optional.ofNullable(realm.role(roleName)).map(this::toRole);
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
    realm.removeRole(roleName); // and its group
  }

  @Override
  public void ensureRoleGroup(String roleName) {
    enter("ensureRoleGroup", roleName);
    if (!realm.roleExists(roleName)) {
      throw new KeycloakErrorException("Keycloak has no role " + roleName);
    }
    realm.ensureGroup(roleName);
  }

  @Override
  public void setGroupAttributeValues(String roleName, Map<String, List<String>> attributes) {
    enter("setGroupAttributeValues", roleName + ":" + attributes);
    if (!realm.roleExists(roleName)) {
      throw new KeycloakErrorException("Keycloak has no role " + roleName);
    }
    FakeRealm.Group g = realm.ensureGroup(roleName);
    attributes.forEach((k, v) -> {
      if (v.isEmpty()) {
        g.values.remove(k);
      } else {
        g.values.put(k, List.copyOf(v));
      }
    });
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
        throw new KeycloakErrorException("Keycloak has no role " + n);
      }
    }
    for (String n : roleNames) {
      realm.ensureGroup(n).members.add(p.keycloakId); // the user joins the role's group, which gives the role
      p.roles.add(n);
    }
  }

  @Override
  public String findUserId(String username) {
    enter("findUserId", username);
    return realm.all().stream().filter(p -> username.equalsIgnoreCase(p.username)).map(p -> p.keycloakId).findFirst()
        .orElseThrow(() -> new KeycloakErrorException("Keycloak has no user " + username));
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
    FakeRealm.Person p = need(keycloakUserId);
    for (String n : roleNames) {
      FakeRealm.Group g = realm.group(n);
      if (g != null) {
        g.members.remove(p.keycloakId);
      }
      p.directRoles.remove(n);
      p.roles.remove(n);
    }
  }

  @Override
  public void removeDirectRoles(String keycloakUserId, Collection<String> roleNames) {
    enter("removeDirectRoles", String.join(",", roleNames));
    FakeRealm.Person p = need(keycloakUserId);
    for (String n : roleNames) {
      p.directRoles.remove(n);
      FakeRealm.Group g = realm.group(n);
      if (g == null || !g.members.contains(p.keycloakId)) {
        p.roles.remove(n); // still held only if the user is in the role's group
      }
    }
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
    return realm.all().stream().limit(READ_LIMIT).map(FakeKeycloak::toUser).toList();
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
  public List<String> directHoldersOf(String roleName) {
    enter("directHoldersOf", roleName);
    return realm.all().stream().filter(p -> p.directRoles.contains(roleName)).map(p -> p.keycloakId).toList();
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

  /** The role with its group's attributes (the menus) added, as the real gateway returns it. */
  private KeycloakRole toRole(FakeRealm.RealmRole r) {
    Map<String, List<String>> values = new HashMap<>(r.values);
    FakeRealm.Group g = realm.group(r.name);
    if (g != null) {
      values.putAll(g.values);
    }
    return new KeycloakRole(r.id, r.name, r.description, new HashMap<>(r.attributes), values);
  }

  private static KeycloakUser toUser(FakeRealm.Person p) {
    return new KeycloakUser(p.keycloakId, p.username, p.email, p.firstName, p.lastName, p.enabled, p.emailVerified, p.createdAt, new HashMap<>(p.attributes), new HashMap<>(p.values));
  }
}

package org.openphc.cce.admin.testsupport;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * An in-memory Keycloak for the integration tests: the people (account, enabled, attributes, roles) and which roles exist. The
 * identity directory and the gateway fakes sit on top of it, so a test sets people up here and the service sees them exactly as
 * it would see Keycloak. (The real Keycloak path is covered by the end-to-end runner.)
 */
@Component
public class FakeRealm {

  /** One person. {@code getId()} is the Keycloak id; tokens carry it as the subject. */
  public static class Person {
    public final String keycloakId = UUID.randomUUID().toString();
    public String username;
    public String email;
    public String firstName = "Test";
    public String lastName = "Account";
    public boolean enabled = true;
    public boolean emailVerified = true;
    public Instant createdAt = Instant.now();
    public Instant passwordCreatedAt = Instant.now();
    public final Map<String, String> attributes = new HashMap<>();
    public final Set<String> roles = new TreeSet<>();

    public UUID getId() {
      return UUID.fromString(keycloakId);
    }

    public String getUsername() {
      return username;
    }

    public String getEmail() {
      return email;
    }
  }

  private final Map<String, Person> people = new LinkedHashMap<>();
  private final Set<String> existingRoles = new TreeSet<>();

  public FakeRealm() {
    clear();
  }

  /** Back to just the roles the seed migration creates in Keycloak terms (SUPER_ADMIN), and nobody. */
  public synchronized void clear() {
    people.clear();
    existingRoles.clear();
    existingRoles.add("SUPER_ADMIN");
  }

  public synchronized Person add(Person p) {
    people.put(p.keycloakId, p);
    return p;
  }

  public synchronized Person person(String keycloakId) {
    return people.get(keycloakId);
  }

  public synchronized List<Person> all() {
    return new ArrayList<>(people.values());
  }

  public synchronized void remove(String keycloakId) {
    people.remove(keycloakId);
  }

  public synchronized void addRole(String name) {
    existingRoles.add(name);
  }

  public synchronized void removeRole(String name) {
    existingRoles.remove(name);
    people.values().forEach(p -> p.roles.remove(name));
  }

  public synchronized boolean roleExists(String name) {
    return existingRoles.contains(name);
  }
}

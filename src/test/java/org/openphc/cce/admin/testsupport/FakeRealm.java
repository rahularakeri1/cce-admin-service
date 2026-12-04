package org.openphc.cce.admin.testsupport;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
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

  /** A realm role as the fake Keycloak holds it: id, description and attributes (a console role carries the cce_* ones). */
  public static class RealmRole {
    public final String id = UUID.randomUUID().toString();
    public final String name;
    public String description;
    public final Map<String, String> attributes = new HashMap<>();

    RealmRole(String name) {
      this.name = name;
    }
  }

  private final Map<String, Person> people = new LinkedHashMap<>();
  private final Map<String, RealmRole> roles = new TreeMap<>();
  /** Client roles that exist, as "clientId/name". */
  private final Set<String> clientRoles = new TreeSet<>();
  /** Realm role -> the client roles it contains (composite), as "clientId/name". */
  private final Map<String, Set<String>> composites = new HashMap<>();
  /** The realm settings GET /dashboard reports; both on, as in a configured realm, until a test changes them. */
  public boolean emailConfigured;
  public boolean bruteForceProtected;

  public FakeRealm() {
    clear();
  }

  /** Back to nobody and just SUPER_ADMIN, set up as the service sets it up at startup (a flagged console + system role). */
  public synchronized void clear() {
    people.clear();
    roles.clear();
    addConsoleRole("SUPER_ADMIN", "Super Administrator", "Full access to the admin console and every menu.", true);
    clientRoles.clear();
    composites.clear();
    emailConfigured = true;
    bruteForceProtected = true;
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

  /** A plain Keycloak role (not a console role) — what Keycloak's own roles and hand-made ones are. No-op if it exists. */
  public synchronized RealmRole addRole(String name) {
    return roles.computeIfAbsent(name, RealmRole::new);
  }

  /** A console role: flagged so the service lists it. {@code displayName} is also stored as the Keycloak role description. */
  public synchronized RealmRole addConsoleRole(String name, String displayName, String description, boolean system) {
    RealmRole r = roles.computeIfAbsent(name, RealmRole::new);
    r.description = displayName; // Keycloak's description field, kept equal as the service does on create/update
    r.attributes.put("cce_console_role", "true");
    r.attributes.put("cce_display_name", displayName);
    r.attributes.put("cce_system", String.valueOf(system));
    if (description != null) {
      r.attributes.put("cce_description", description);
    }
    r.attributes.put("cce_created_at", Instant.now().toString());
    r.attributes.put("cce_updated_at", Instant.now().toString());
    return r;
  }

  public synchronized void removeRole(String name) {
    roles.remove(name);
    composites.remove(name);
    people.values().forEach(p -> p.roles.remove(name));
  }

  public synchronized boolean roleExists(String name) {
    return roles.containsKey(name);
  }

  public synchronized RealmRole role(String name) {
    return roles.get(name);
  }

  public synchronized List<RealmRole> roles() {
    return new ArrayList<>(roles.values());
  }

  public synchronized void addClientRole(String clientId, String name) {
    clientRoles.add(clientId + "/" + name);
  }

  public synchronized boolean clientRoleExists(String clientId, String name) {
    return clientRoles.contains(clientId + "/" + name);
  }

  /** The names of the client's roles that this realm role contains, sorted. */
  public synchronized List<String> composites(String roleName, String clientId) {
    String prefix = clientId + "/";
    return composites.getOrDefault(roleName, Set.of()).stream()
        .filter(c -> c.startsWith(prefix))
        .map(c -> c.substring(prefix.length()))
        .sorted()
        .toList();
  }

  public synchronized void addComposite(String roleName, String clientId, String name) {
    composites.computeIfAbsent(roleName, r -> new TreeSet<>()).add(clientId + "/" + name);
  }

  public synchronized void removeComposite(String roleName, String clientId, String name) {
    Set<String> held = composites.get(roleName);
    if (held != null) {
      held.remove(clientId + "/" + name);
    }
  }
}

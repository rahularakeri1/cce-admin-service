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
 * An in-memory Keycloak for the integration tests: the users (account, enabled, attributes, roles) and which roles exist. The
 * identity directory and the gateway fakes sit on top of it, so a test sets users up here and the service sees them exactly as
 * it would see Keycloak.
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
    /** Multi-valued user attributes (none are used for menus any more: the menus are on the groups). */
    public final Map<String, List<String>> values = new HashMap<>();
    /** The roles the person holds, directly or through a group (what Keycloak's effective role mappings show). */
    public final Set<String> roles = new TreeSet<>();
    /** The roles mapped straight onto the person, not through a group (given in Keycloak's own screens): a test sets these to try the repair. */
    public final Set<String> directRoles = new TreeSet<>();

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
    public final Map<String, List<String>> values = new HashMap<>();

    RealmRole(String name) {
      this.name = name;
    }
  }

  /** A group as the fake Keycloak holds it: it maps the role of the same name, carries its menus as attributes, and has members. */
  public static class Group {
    public final String name;
    /** The menus: cce_insights_menus, cce_admin_menus. */
    public final Map<String, List<String>> values = new HashMap<>();
    public final Set<String> members = new TreeSet<>();

    Group(String name) {
      this.name = name;
    }
  }

  private final Map<String, Person> people = new LinkedHashMap<>();
  private final Map<String, RealmRole> roles = new TreeMap<>();
  private final Map<String, Group> groups = new TreeMap<>();

  public FakeRealm() {
    clear();
  }

  /** Back to nobody and just SUPER_ADMIN, set up as the service sets it up at startup (a flagged console + system role). */
  public synchronized void clear() {
    people.clear();
    roles.clear();
    groups.clear();
    addConsoleRole("SUPER_ADMIN", "Super Administrator", "Full access to the admin console and every menu.", true);
    ensureGroup("SUPER_ADMIN");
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
    ensureGroup(name); // a console role always has its group
    return r;
  }

  public synchronized void removeRole(String name) {
    roles.remove(name);
    groups.remove(name);
    people.values().forEach(p -> {
      p.roles.remove(name);
      p.directRoles.remove(name);
    });
  }

  public synchronized Group ensureGroup(String name) {
    return groups.computeIfAbsent(name, Group::new);
  }

  /** Test helper: drop a group, as if it had never been made. */
  public synchronized void removeGroupForTest(String name) {
    groups.remove(name);
  }

  public synchronized Group group(String name) {
    return groups.get(name);
  }

  public synchronized boolean groupExists(String name) {
    return groups.containsKey(name);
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

  /** The role's menu keys as stored on its group (the Insights keys, then the admin ones; empty if none). */
  public synchronized List<String> menusOf(String roleName) {
    Group g = groups.get(roleName);
    if (g == null) {
      return List.of();
    }
    List<String> keys = new ArrayList<>(g.values.getOrDefault("cce_insights_menus", List.of()));
    keys.addAll(g.values.getOrDefault("cce_admin_menus", List.of()));
    return keys;
  }
}

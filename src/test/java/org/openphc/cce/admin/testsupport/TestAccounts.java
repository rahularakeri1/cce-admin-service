package org.openphc.cce.admin.testsupport;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.openphc.cce.admin.entity.Role;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.JwtRequestPostProcessor;

/**
 * Makes the people and tokens the integration tests call the API as. Since improve/keycloak-users people live in Keycloak, a test
 * "admin" is a person in the {@link FakeRealm} who really holds SUPER_ADMIN there; the token's subject is their Keycloak id.
 */
public class TestAccounts {

  private final FakeRealm realm;

  public TestAccounts(FakeRealm realm) {
    this.realm = realm;
  }

  /** An enabled person with no roles. */
  public FakeRealm.Person activeUser(String prefix) {
    return user(prefix, true);
  }

  public FakeRealm.Person user(String prefix, boolean enabled) {
    FakeRealm.Person p = new FakeRealm.Person();
    p.username = prefix + "-" + p.keycloakId;
    p.email = p.username + "@example.org";
    p.enabled = enabled;
    return realm.add(p);
  }

  /** An enabled person holding SUPER_ADMIN. */
  public FakeRealm.Person superAdmin(String prefix) {
    FakeRealm.Person p = activeUser(prefix);
    grant(p, "SUPER_ADMIN");
    return p;
  }

  /** A new console role in the fake Keycloak (as an admin would create it). Not a database row: roles live in Keycloak. */
  public Role consoleRole(String prefix, String displayName) {
    String name = prefix + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
    FakeRealm.RealmRole r = realm.addConsoleRole(name, displayName, null, false);
    return new Role(UUID.fromString(r.id), name, displayName, null, false, OffsetDateTime.now(), OffsetDateTime.now());
  }

  public void grant(FakeRealm.Person person, String roleName) {
    realm.addRole(roleName);
    person.roles.add(roleName);
  }

  /** A token as Keycloak would issue it for this person: the subject is their Keycloak id. */
  public static JwtRequestPostProcessor tokenFor(FakeRealm.Person person) {
    return jwt().jwt(b -> b.subject(person.keycloakId).claim("email", person.email).claim("auth_time", Instant.now().getEpochSecond()));
  }
}

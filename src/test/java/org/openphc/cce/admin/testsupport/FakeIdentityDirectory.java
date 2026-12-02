package org.openphc.cce.admin.testsupport;

import java.util.List;
import java.util.Optional;
import org.openphc.cce.admin.client.IdentityDirectory;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

/** Answers "who is this token's subject" from the {@link FakeRealm}, instead of asking a real Keycloak. */
@Component
@Primary
public class FakeIdentityDirectory implements IdentityDirectory {

  private final FakeRealm realm;

  public FakeIdentityDirectory(FakeRealm realm) {
    this.realm = realm;
  }

  @Override
  public Optional<DirectoryUser> findById(String keycloakId) {
    FakeRealm.Person p = realm.person(keycloakId);
    if (p == null) {
      return Optional.empty();
    }
    return Optional.of(new DirectoryUser(p.keycloakId, p.username, p.email, p.enabled, List.copyOf(p.roles)));
  }
}

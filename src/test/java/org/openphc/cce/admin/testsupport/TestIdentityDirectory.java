package org.openphc.cce.admin.testsupport;

import java.util.Optional;
import java.util.UUID;
import org.openphc.cce.admin.client.IdentityDirectory;
import org.openphc.cce.admin.entity.UserStatus;
import org.openphc.cce.admin.repository.RoleRepository;
import org.openphc.cce.admin.repository.UserRepository;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

/**
 * Stands in for Keycloak in the integration tests, which sign requests with made-up tokens (no real Keycloak user). The
 * token's subject is the test account's id ({@link TestAccounts#tokenFor}); enabled and roles mirror that account, just as
 * Keycloak mirrors the console's writes in a real environment. The real Keycloak path is covered by the end-to-end runner.
 */
@Component
@Primary
public class TestIdentityDirectory implements IdentityDirectory {

  private final UserRepository userRepository;
  private final RoleRepository roleRepository;

  public TestIdentityDirectory(UserRepository userRepository, RoleRepository roleRepository) {
    this.userRepository = userRepository;
    this.roleRepository = roleRepository;
  }

  @Override
  public Optional<DirectoryUser> findById(String keycloakId) {
    UUID id;
    try {
      id = UUID.fromString(keycloakId);
    } catch (RuntimeException e) {
      return Optional.empty();
    }
    return userRepository
        .findById(id)
        .map(
            u ->
                new DirectoryUser(
                    u.getId().toString(),
                    u.getUsername(),
                    u.getEmail(),
                    u.getStatus() == UserStatus.ACTIVE,
                    roleRepository.findNamesByUserId(u.getId())));
  }
}

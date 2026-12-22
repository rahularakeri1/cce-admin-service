package org.openphc.cce.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.openphc.cce.admin.entity.Role;
import org.openphc.cce.admin.exception.KeycloakErrorException;
import org.openphc.cce.admin.service.RoleBootstrap;
import org.openphc.cce.admin.service.RoleDirectory;
import org.openphc.cce.admin.testsupport.FakeKeycloak;
import org.openphc.cce.admin.testsupport.FakeRealm;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * The startup step that makes SUPER_ADMIN a flagged system console role (docs/architecture-overview.md §3.2). Keycloak is
 * the in-memory fake, reset before every test.
 */
@SpringBootTest
class RoleBootstrapIntegrationTest {

  @Autowired private RoleBootstrap bootstrap;
  @Autowired private RoleDirectory directory;
  @Autowired private FakeRealm realm;
  @Autowired private FakeKeycloak keycloak;

  @BeforeEach
  void setUp() {
    realm.clear();
    keycloak.reset();
  }

  @AfterEach
  void cleanUp() {
    keycloak.reset();
    realm.clear();
  }

  @Test
  void superAdminIsCreatedAsAFlaggedSystemRoleWhenKeycloakHasNone() {
    realm.removeRole("SUPER_ADMIN");

    bootstrap.run();

    Role r = directory.findByName("SUPER_ADMIN").orElseThrow();
    assertThat(r.isSystem()).isTrue();
    assertThat(r.getDisplayName()).isEqualTo("Super Administrator");
    assertThat(realm.role("SUPER_ADMIN").attributes).containsEntry("cce_console_role", "true");
  }

  @Test
  void aPlainSuperAdminRoleFromTheBootstrapScriptIsFlaggedAndKeepsItsHolders() {
    realm.removeRole("SUPER_ADMIN");
    realm.addRole("SUPER_ADMIN").description = "Super admin"; // made by hand / by an older script: no flag
    FakeRealm.Person holder = realm.add(new FakeRealm.Person());
    holder.roles.add("SUPER_ADMIN");

    bootstrap.run();

    Role r = directory.findByName("SUPER_ADMIN").orElseThrow();
    assertThat(r.isSystem()).isTrue();
    assertThat(realm.role("SUPER_ADMIN").description).isEqualTo("Super admin"); // Keycloak's own field is left as it was
    assertThat(holder.roles).containsExactly("SUPER_ADMIN");
  }

  @Test
  void everyConsoleRoleGetsItsGroup() {
    realm.addConsoleRole("FACILITY_ADMIN", "Facility admin", null, false);
    realm.removeGroupForTest("FACILITY_ADMIN");

    bootstrap.run();

    assertThat(realm.groupExists("FACILITY_ADMIN")).isTrue();
    assertThat(realm.groupExists("SUPER_ADMIN")).isTrue();
  }

  @Test
  void aUserWhoHoldsAConsoleRoleDirectlyIsMovedIntoItsGroup() {
    realm.addConsoleRole("FACILITY_ADMIN", "Facility admin", null, false);
    FakeRealm.Person holder = realm.add(new FakeRealm.Person());
    holder.roles.add("FACILITY_ADMIN");
    holder.directRoles.add("FACILITY_ADMIN"); // given in Keycloak's own screens

    bootstrap.run();

    assertThat(realm.group("FACILITY_ADMIN").members).contains(holder.keycloakId);
    assertThat(holder.directRoles).isEmpty();
    assertThat(holder.roles).containsExactly("FACILITY_ADMIN"); // still holds it, now through the group
  }

  @Test
  void aSecondRunMovesNobodyAndMakesNoGroup() {
    realm.addConsoleRole("FACILITY_ADMIN", "Facility admin", null, false);
    FakeRealm.Person holder = realm.add(new FakeRealm.Person());
    holder.roles.add("FACILITY_ADMIN");
    holder.directRoles.add("FACILITY_ADMIN");
    bootstrap.run();
    keycloak.reset();

    bootstrap.run();

    assertThat(keycloak.count("assignRoles")).isZero();
    assertThat(keycloak.count("removeDirectRoles")).isZero();
  }

  @Test
  void aSecondRunWritesNothing() {
    realm.removeRole("SUPER_ADMIN");
    bootstrap.run();
    keycloak.reset();

    bootstrap.run();

    assertThat(keycloak.count("saveRole")).isZero();
  }

  @Test
  void aKeycloakFailureAtStartupIsLoggedAndDoesNotStopTheService_theNextStartRetries() {
    realm.removeRole("SUPER_ADMIN");
    keycloak.failOn("findRole", new KeycloakErrorException("keycloak down"));

    assertThatCode(bootstrap::onStartup).doesNotThrowAnyException();
    assertThat(realm.role("SUPER_ADMIN")).isNull();

    keycloak.reset();
    bootstrap.onStartup();
    assertThat(directory.findByName("SUPER_ADMIN")).isPresent();
  }
}

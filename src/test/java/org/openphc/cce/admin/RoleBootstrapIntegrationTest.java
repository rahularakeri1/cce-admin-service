package org.openphc.cce.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.openphc.cce.admin.entity.Role;
import org.openphc.cce.admin.exception.SyncFailedException;
import org.openphc.cce.admin.service.RoleBootstrap;
import org.openphc.cce.admin.service.RoleDirectory;
import org.openphc.cce.admin.testsupport.FakeKeycloak;
import org.openphc.cce.admin.testsupport.FakeRealm;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The startup step that puts the console roles into Keycloak (docs/design-keycloak-menus.md, phase 6): SUPER_ADMIN is a flagged
 * system role, and every row of the old {@code roles} table is copied once. The table is the real local database's; Keycloak is
 * the in-memory fake, reset before every test.
 */
@SpringBootTest
class RoleBootstrapIntegrationTest {

  @Autowired private RoleBootstrap bootstrap;
  @Autowired private RoleDirectory directory;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private FakeRealm realm;
  @Autowired private FakeKeycloak keycloak;

  private final String tag = "TEST_BOOT_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();

  @BeforeEach
  void setUp() {
    realm.clear();
    keycloak.reset();
  }

  @AfterEach
  void cleanUp() {
    jdbc.update("delete from roles where name like ?", tag + "%");
    keycloak.reset();
    realm.clear();
  }

  private void insertOldRow(String name, String display, String description, boolean system) {
    jdbc.update(
        "insert into roles (id, name, display_name, description, is_system, created_at, updated_at)"
            + " values (?, ?, ?, ?, ?, timestamptz '2026-01-02 03:04:05+00', timestamptz '2026-02-03 04:05:06+00')",
        UUID.randomUUID(), name, display, description, system);
  }

  @Test
  void superAdminIsCreatedAsAFlaggedSystemRoleWhenKeycloakHasNone() {
    realm.removeRole("SUPER_ADMIN");

    bootstrap.run();

    Role r = directory.findByName("SUPER_ADMIN").orElseThrow();
    assertThat(r.isSystem()).isTrue();
    assertThat(realm.role("SUPER_ADMIN").attributes).containsEntry("cce_console_role", "true");
  }

  @Test
  void aPlainSuperAdminRoleFromTheBootstrapScriptIsFlaggedAndKeepsItsHolders() {
    realm.removeRole("SUPER_ADMIN");
    realm.addRole("SUPER_ADMIN").description = "Super admin"; // made by hand / by the old script: no flag
    FakeRealm.Person holder = realm.add(new FakeRealm.Person());
    holder.roles.add("SUPER_ADMIN");

    bootstrap.run();

    Role r = directory.findByName("SUPER_ADMIN").orElseThrow();
    assertThat(r.isSystem()).isTrue();
    assertThat(realm.role("SUPER_ADMIN").description).isEqualTo("Super admin"); // Keycloak's own field is left as it was
    assertThat(holder.roles).containsExactly("SUPER_ADMIN");
  }

  @Test
  void everyRowOfTheOldRolesTableIsCopiedIntoKeycloakWithItsFields() {
    insertOldRow(tag + "_A", "Role A", "about A", false);
    insertOldRow(tag + "_B", "Role B", null, false);

    bootstrap.run();

    Role a = directory.findByName(tag + "_A").orElseThrow();
    assertThat(a.getDisplayName()).isEqualTo("Role A");
    assertThat(a.getDescription()).isEqualTo("about A");
    assertThat(a.isSystem()).isFalse();
    assertThat(a.getCreatedAt().toInstant()).isEqualTo(java.time.Instant.parse("2026-01-02T03:04:05Z"));
    assertThat(a.getUpdatedAt().toInstant()).isEqualTo(java.time.Instant.parse("2026-02-03T04:05:06Z"));
    Role b = directory.findByName(tag + "_B").orElseThrow();
    assertThat(b.getDescription()).isNull();
  }

  @Test
  void theOldRowsDisplayNameWinsOverTextAnotherToolWroteIntoKeycloaksDescription() {
    // like the local realm: the gateway's permission sync had put "Allows N operations: ..." into the role's description
    realm.addRole(tag + "_G").description = "Allows 2 operations: GET /x, POST /y";
    insertOldRow(tag + "_G", "Role G", "about G", false);

    bootstrap.run();

    assertThat(directory.findByName(tag + "_G")).get().extracting(Role::getDisplayName).isEqualTo("Role G");
    assertThat(realm.role(tag + "_G").description).isEqualTo("Allows 2 operations: GET /x, POST /y");
  }

  @Test
  void theCopyRunsOnceInEffect_aSecondRunWritesNothingAndOverwritesNothing() {
    insertOldRow(tag + "_C", "Role C", "about C", false);
    bootstrap.run();
    directory.update(tag + "_C", "Edited since", "edited text"); // an admin changed it in the console after the copy
    keycloak.reset();

    bootstrap.run();

    assertThat(keycloak.count("saveRole")).isZero();
    Role c = directory.findByName(tag + "_C").orElseThrow();
    assertThat(c.getDisplayName()).isEqualTo("Edited since");
    assertThat(c.getDescription()).isEqualTo("edited text");
  }

  @Test
  void aRoleAlreadyInKeycloakIsNotOverwrittenByTheOldRow() {
    directory.create(tag + "_D", "Already in Keycloak", "kc text");
    insertOldRow(tag + "_D", "Old table name", "old text", false);

    bootstrap.run();

    Role d = directory.findByName(tag + "_D").orElseThrow();
    assertThat(d.getDisplayName()).isEqualTo("Already in Keycloak");
    assertThat(d.getDescription()).isEqualTo("kc text");
  }

  @Test
  void theOldTableIsOnlyReadNeverChanged() {
    insertOldRow(tag + "_E", "Role E", "about E", false);
    Integer before = jdbc.queryForObject("select count(*) from roles", Integer.class);

    bootstrap.run();

    assertThat(jdbc.queryForObject("select count(*) from roles", Integer.class)).isEqualTo(before);
  }

  @Test
  void aKeycloakFailureAtStartupIsLoggedAndDoesNotStopTheService_theNextStartRetries() {
    insertOldRow(tag + "_F", "Role F", null, false);
    keycloak.failOn("findRole", new SyncFailedException("keycloak down"));

    assertThatCode(bootstrap::onStartup).doesNotThrowAnyException();
    assertThat(realm.role(tag + "_F")).isNull();

    keycloak.reset();
    bootstrap.onStartup();
    assertThat(directory.findByName(tag + "_F")).isPresent();
  }
}

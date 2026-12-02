package org.openphc.cce.admin.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.openphc.cce.admin.entity.Role;
import org.openphc.cce.admin.testsupport.FakeKeycloak;
import org.openphc.cce.admin.testsupport.FakeRealm;

/**
 * The console roles as kept in Keycloak (phase 6): how a role maps to a Keycloak role and its attributes. No Spring and no
 * database — just the directory over the in-memory Keycloak.
 */
class RoleDirectoryTest {

  private FakeRealm realm;
  private FakeKeycloak keycloak;
  private RoleDirectory directory;

  @BeforeEach
  void setUp() {
    realm = new FakeRealm();
    keycloak = new FakeKeycloak(realm);
    directory = new RoleDirectory(keycloak);
  }

  @Test
  void aCreatedRoleIsAFlaggedKeycloakRoleAndReadsBackWithEveryField() {
    Role created = directory.create("FACILITY_ADMIN", "Facility Admin", "Runs a facility");

    assertThat(created.getName()).isEqualTo("FACILITY_ADMIN");
    assertThat(created.getDisplayName()).isEqualTo("Facility Admin");
    assertThat(created.getDescription()).isEqualTo("Runs a facility");
    assertThat(created.isSystem()).isFalse();
    assertThat(created.getCreatedAt()).isAfter(OffsetDateTime.now().minusMinutes(1));

    FakeRealm.RealmRole stored = realm.role("FACILITY_ADMIN");
    assertThat(stored.description).isEqualTo("Facility Admin"); // Keycloak's description kept equal, for its own console
    assertThat(stored.attributes)
        .containsEntry("cce_console_role", "true")
        .containsEntry("cce_system", "false")
        .containsEntry("cce_display_name", "Facility Admin");
    assertThat(directory.findByName("FACILITY_ADMIN")).get().extracting(Role::getId).isEqualTo(created.getId());
    assertThat(directory.findById(created.getId())).isPresent();
  }

  @Test
  void onlyFlaggedRolesAreConsoleRoles_otherKeycloakRolesAreIgnoredButTheirNamesAreTaken() {
    realm.addRole("default-roles-cce");
    directory.create("MINE", "Mine", null);

    assertThat(directory.findAll()).extracting(Role::getName).containsExactly("MINE", "SUPER_ADMIN");
    assertThat(directory.findByName("default-roles-cce")).isEmpty();
    assertThat(directory.findAllByNameIn(List.of("MINE", "default-roles-cce", "NOPE"))).extracting(Role::getName).containsExactly("MINE");
    assertThat(directory.existsByName("default-roles-cce")).isTrue(); // a new role of that name would clash
    assertThat(directory.existsByName("NOPE")).isFalse();
  }

  @Test
  void findAllByIdAndFindAllByNameInAnswerEmptyForNothingAsked() {
    assertThat(directory.findAllById(List.of())).isEmpty();
    assertThat(directory.findAllByNameIn(List.of())).isEmpty();
    assertThat(directory.findAllById(List.of(UUID.randomUUID()))).isEmpty();
  }

  @Test
  void updateChangesDisplayNameAndDescriptionKeepsNameSystemFlagAndCreatedTime() {
    Role created = directory.create("R", "Old", "old text");
    String createdAt = realm.role("R").attributes.get("cce_created_at");

    Role updated = directory.update("R", "New", "new text");

    assertThat(updated.getId()).isEqualTo(created.getId());
    assertThat(updated.getDisplayName()).isEqualTo("New");
    assertThat(updated.getDescription()).isEqualTo("new text");
    assertThat(updated.isSystem()).isFalse();
    assertThat(realm.role("R").attributes).containsEntry("cce_created_at", createdAt);
  }

  @Test
  void aBlankDescriptionIsStoredAsNoDescription() {
    directory.create("R", "R", "text");
    Role updated = directory.update("R", "R", null);

    assertThat(updated.getDescription()).isNull();
    assertThat(realm.role("R").attributes).doesNotContainKey("cce_description");
  }

  @Test
  void aRoleWithoutADescriptionShowsItsNameAsDisplayName() {
    FakeRealm.RealmRole plain = realm.addRole("BARE");
    plain.attributes.put("cce_console_role", "true");

    assertThat(directory.findByName("BARE")).get().extracting(Role::getDisplayName).isEqualTo("BARE");
  }

  @Test
  void aGarbledTimeAttributeDoesNotBreakReadingTheRole() {
    FakeRealm.RealmRole r = realm.addRole("ODD");
    r.attributes.put("cce_console_role", "true");
    r.attributes.put("cce_created_at", "not a time");

    assertThat(directory.findByName("ODD")).get().extracting(Role::getCreatedAt).isEqualTo(OffsetDateTime.parse("1970-01-01T00:00:00Z"));
  }

  // ---- ensureConsoleRole: startup + the one-time copy from the old table ----------------------------------------------

  @Test
  void ensureCreatesAMissingRoleWithTheGivenFields() {
    OffsetDateTime created = OffsetDateTime.parse("2026-01-02T03:04:05Z");

    boolean changed = directory.ensureConsoleRole("OLD_ROW", "Old Row", "from the table", false, created, created);

    assertThat(changed).isTrue();
    Role r = directory.findByName("OLD_ROW").orElseThrow();
    assertThat(r.getDisplayName()).isEqualTo("Old Row");
    assertThat(r.getDescription()).isEqualTo("from the table");
    assertThat(r.getCreatedAt().toInstant()).isEqualTo(created.toInstant());
    assertThat(r.isSystem()).isFalse();
  }

  @Test
  void ensureFlagsAPlainRoleWithTheCallersDisplayNameAndLeavesKeycloaksDescriptionAlone() {
    realm.addRole("HAND_MADE").description = "Allows 3 operations: GET /x, ..."; // text another tool (the gateway sync) wrote

    boolean changed = directory.ensureConsoleRole("HAND_MADE", "Hand Made", "text", false, null, null);

    assertThat(changed).isTrue();
    assertThat(directory.findByName("HAND_MADE")).get().extracting(Role::getDisplayName).isEqualTo("Hand Made");
    assertThat(realm.role("HAND_MADE").description).isEqualTo("Allows 3 operations: GET /x, ...");
  }

  @Test
  void aTextWrittenIntoKeycloaksDescriptionLaterNeverBecomesTheDisplayName() {
    directory.create("STABLE", "Stable Name", null);
    realm.role("STABLE").description = "Allows 9 operations: DELETE /admin/v1/**, ..."; // e.g. the gateway's permission sync

    assertThat(directory.findByName("STABLE")).get().extracting(Role::getDisplayName).isEqualTo("Stable Name");
  }

  @Test
  void aRoleFlaggedByHandWithoutADisplayNameFallsBackToKeycloaksDescription() {
    FakeRealm.RealmRole r = realm.addRole("BY_HAND");
    r.description = "Described in Keycloak";
    r.attributes.put("cce_console_role", "true");

    assertThat(directory.findByName("BY_HAND")).get().extracting(Role::getDisplayName).isEqualTo("Described in Keycloak");
  }

  @Test
  void ensureFillsAMissingDisplayNameOnAnAlreadyFlaggedRoleAndThenSettles() {
    FakeRealm.RealmRole r = realm.addRole("HALF");
    r.description = "Allows 2 operations";
    r.attributes.put("cce_console_role", "true");
    r.attributes.put("cce_system", "false");
    r.attributes.put("cce_description", "long text");
    r.attributes.put("cce_created_at", "2026-01-02T03:04:05Z");

    assertThat(directory.ensureConsoleRole("HALF", "Half Done", "other text", false, null, null)).isTrue();

    assertThat(r.attributes).containsEntry("cce_display_name", "Half Done").containsEntry("cce_description", "long text");
    assertThat(r.description).isEqualTo("Allows 2 operations");
    assertThat(directory.ensureConsoleRole("HALF", "Half Done", "other text", false, null, null)).isFalse();
  }

  @Test
  void ensureOnAnAlreadyFlaggedRoleChangesNothingAndNeverOverwritesWhatIsSet() {
    directory.create("KEEP", "Edited in the console", "edited");
    int saves = (int) keycloak.count("saveRole");

    boolean changed = directory.ensureConsoleRole("KEEP", "From the old table", "old text", false, null, null);

    assertThat(changed).isFalse();
    assertThat(keycloak.count("saveRole")).isEqualTo(saves); // not even a write
    assertThat(directory.findByName("KEEP")).get().extracting(Role::getDisplayName).isEqualTo("Edited in the console");
  }

  @Test
  void ensureMakesAFlaggedRoleASystemRoleWhenAskedTo() {
    directory.create("PROMOTE", "Promote", "d");

    assertThat(directory.ensureConsoleRole("PROMOTE", "Promote", "d", true, null, null)).isTrue();

    assertThat(directory.findByName("PROMOTE")).get().extracting(Role::isSystem).isEqualTo(true);
    assertThat(directory.ensureConsoleRole("PROMOTE", "Promote", "d", true, null, null)).isFalse(); // and then it is settled
  }

  @Test
  void deleteRemovesTheKeycloakRole() {
    directory.create("GONE", "Gone", null);

    directory.delete("GONE");

    assertThat(realm.roleExists("GONE")).isFalse();
    assertThat(directory.findByName("GONE")).isEmpty();
  }
}

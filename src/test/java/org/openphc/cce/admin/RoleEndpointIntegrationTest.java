package org.openphc.cce.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.openphc.cce.admin.client.KeycloakGateway;
import org.openphc.cce.admin.entity.Role;
import org.openphc.cce.admin.repository.AdminAuditLogRepository;
import org.openphc.cce.admin.repository.RoleRepository;
import org.openphc.cce.admin.service.MenuRoleProvisioner;
import org.openphc.cce.admin.service.MenuRoles;
import org.openphc.cce.admin.testsupport.FakeRealm;
import org.openphc.cce.admin.testsupport.TestAccounts;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.http.MediaType;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.JwtRequestPostProcessor;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Roles CRUD and the menus a role holds. Roles are in the database (Flyway seed applied); people, Keycloak roles and the menus
 * those roles contain are in the in-memory Keycloak fake, reset before every test. Every test creates uniquely-named roles and
 * removes them — plus its own actor and audit rows — afterwards.
 */
@SpringBootTest
@AutoConfigureMockMvc
class RoleEndpointIntegrationTest {

  @Autowired private MockMvc mockMvc;
  @Autowired private RoleRepository roleRepository;
  @Autowired private FakeRealm realm;
  @Autowired private AdminAuditLogRepository auditLogRepository;
  @Autowired private MenuRoles menuRoles;
  @Autowired private MenuRoleProvisioner menuRoleProvisioner;
  // The in-memory Keycloak, wrapped so a test can check a call or make one fail; never a real Keycloak.
  @SpyBean private KeycloakGateway keycloak;

  private FakeRealm.Person actor;
  private final List<UUID> createdRoleIds = new ArrayList<>();

  @BeforeEach
  void createActor() {
    reset(keycloak);
    realm.clear();
    menuRoleProvisioner.run(); // the menu roles exist and SUPER_ADMIN holds them all, as after a start
    actor = accounts().superAdmin("role-test-actor");
  }

  @AfterEach
  void cleanUp() {
    createdRoleIds.forEach(id -> roleRepository.findById(id).ifPresent(roleRepository::delete));
    auditLogRepository.deleteAllByActorId(actor.getId());
    realm.clear();
  }

  private TestAccounts accounts() {
    return new TestAccounts(realm);
  }

  private JwtRequestPostProcessor token() {
    return TestAccounts.tokenFor(actor);
  }

  private String uniqueName() {
    return "TEST_ROLE_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10).toUpperCase();
  }

  /** Creates a role through the API and returns its id (registered for cleanup). */
  private UUID createRole(String name) throws Exception {
    String body =
        mockMvc
            .perform(
                post("/admin/v1/roles")
                    .with(token())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"name\":\"" + name + "\",\"displayName\":\"Test " + name + "\",\"description\":\"d\"}"))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    UUID id = UUID.fromString(JsonPath.read(body, "$.data.id"));
    createdRoleIds.add(id);
    return id;
  }

  /** The first {@code count} Insights pages: the ones any role may hold. */
  private List<String> insightsKeys(int count) {
    return ALL_KEYS.subList(0, count);
  }

  private static final List<String> ALL_KEYS =
      List.of(
          "dashboard", "facilities", "compliance", "deviations", "patients", "events", "ingestion",
          "admin-users", "admin-roles", "admin-menus", "admin-protocols");

  private UUID superAdminId() {
    return roleRepository.findByName("SUPER_ADMIN").orElseThrow().getId();
  }

  private String nameOf(UUID roleId) {
    return roleRepository.findById(roleId).orElseThrow().getName();
  }

  private String menusBody(List<String> keys) {
    return "{\"menuKeys\":[" + String.join(",", keys.stream().map(k -> "\"" + k + "\"").toList()) + "]}";
  }

  private List<String> auditActions() {
    return auditLogRepository.findAll().stream()
        .filter(row -> actor.getId().equals(row.getActorId()))
        .map(row -> row.getAction())
        .toList();
  }

  // ---- roles CRUD -----------------------------------------------------------------------------

  @Test
  void createdRoleIsReturnedWith201AndAppearsInTheList() throws Exception {
    String name = uniqueName();
    UUID id = createRole(name);

    mockMvc
        .perform(get("/admin/v1/roles").with(token()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data[?(@.name=='" + name + "')].id").value(hasItem(id.toString())))
        .andExpect(jsonPath("$.data[?(@.name=='" + name + "')].isSystem").value(hasItem(false)));
    mockMvc
        .perform(get("/admin/v1/roles/" + id).with(token()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.name").value(name));
  }

  @Test
  void listIncludesTheSeededSuperAdminAsASystemRole() throws Exception {
    mockMvc
        .perform(get("/admin/v1/roles").with(token()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data[?(@.name=='SUPER_ADMIN')].isSystem").value(hasItem(true)));
  }

  @Test
  void namesThatAreNotUpperSnakeCaseAreRejectedWith400() throws Exception {
    for (String bad :
        List.of("facility_admin", "Facility_Admin", "FACILITY ADMIN", "FACILITY-ADMIN", "_ADMIN", "ADMIN_", "FAC__ADMIN", "1ADMIN", "")) {
      mockMvc
          .perform(
              post("/admin/v1/roles")
                  .with(token())
                  .contentType(MediaType.APPLICATION_JSON)
                  .content("{\"name\":\"" + bad + "\",\"displayName\":\"x\"}"))
          .andExpect(status().isBadRequest())
          .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
    }
    assertThat(roleRepository.existsByName("facility_admin")).isFalse();
  }

  @Test
  void missingDisplayNameIsRejectedWith400() throws Exception {
    mockMvc
        .perform(
            post("/admin/v1/roles")
                .with(token())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"" + uniqueName() + "\"}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
  }

  @Test
  void malformedJsonIsA400NotA500() throws Exception {
    mockMvc
        .perform(post("/admin/v1/roles").with(token()).contentType(MediaType.APPLICATION_JSON).content("{not json"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
  }

  @Test
  void duplicateNameIs409() throws Exception {
    String name = uniqueName();
    createRole(name);

    mockMvc
        .perform(
            post("/admin/v1/roles")
                .with(token())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"" + name + "\",\"displayName\":\"again\"}"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error.code").value("DUPLICATE_ROLE_NAME"));
  }

  @Test
  void updateChangesDisplayNameAndDescriptionAndIgnoresANameInTheBody() throws Exception {
    String name = uniqueName();
    UUID id = createRole(name);

    mockMvc
        .perform(
            put("/admin/v1/roles/" + id)
                .with(token())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"HIJACKED_NAME\",\"displayName\":\"Renamed Display\",\"description\":\"new desc\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.name").value(name))
        .andExpect(jsonPath("$.data.displayName").value("Renamed Display"))
        .andExpect(jsonPath("$.data.description").value("new desc"));
    assertThat(roleRepository.existsByName("HIJACKED_NAME")).isFalse();
  }

  @Test
  void updatingASystemRoleIs409() throws Exception {
    UUID superAdmin = roleRepository.findByName("SUPER_ADMIN").orElseThrow().getId();

    mockMvc
        .perform(
            put("/admin/v1/roles/" + superAdmin)
                .with(token())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"displayName\":\"Nope\"}"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error.code").value("SYSTEM_ROLE_IMMUTABLE"));
  }

  @Test
  void deletingSuperAdminIs409SystemRoleImmutableNotAForeignKeyError() throws Exception {
    UUID superAdmin = roleRepository.findByName("SUPER_ADMIN").orElseThrow().getId();

    mockMvc
        .perform(delete("/admin/v1/roles/" + superAdmin).with(token()))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error.code").value("SYSTEM_ROLE_IMMUTABLE"));
    assertThat(roleRepository.existsById(superAdmin)).isTrue();
  }

  @Test
  void deletingARoleThatUsersStillHoldIs409RoleInUse() throws Exception {
    UUID id = createRole(uniqueName());
    String roleName = roleRepository.findById(id).orElseThrow().getName();
    when(keycloak.usersInRole(roleName)).thenReturn(List.of(UUID.randomUUID().toString())); // someone holds it in Keycloak

    mockMvc
        .perform(delete("/admin/v1/roles/" + id).with(token()))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error.code").value("ROLE_IN_USE"));
    assertThat(roleRepository.existsById(id)).isTrue();
  }

  @Test
  void deletingAFreeRoleIs204AndItsMenusGoWithTheKeycloakRole() throws Exception {
    UUID id = createRole(uniqueName());
    String name = nameOf(id);
    saveMenus(id, insightsKeys(2));
    assertThat(menuRoles.keysOf(name)).hasSize(2);

    mockMvc.perform(delete("/admin/v1/roles/" + id).with(token())).andExpect(status().isNoContent());

    assertThat(roleRepository.existsById(id)).isFalse();
    assertThat(realm.roleExists(name)).isFalse();
    assertThat(menuRoles.keysOf(name)).isEmpty();
    mockMvc.perform(get("/admin/v1/roles/" + id).with(token())).andExpect(status().isNotFound());
  }

  @Test
  void unknownRoleIsA404AndAnInvalidIdIsA400() throws Exception {
    mockMvc
        .perform(get("/admin/v1/roles/" + UUID.randomUUID()).with(token()))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.error.code").value("ROLE_NOT_FOUND"));
    mockMvc
        .perform(get("/admin/v1/roles/not-a-uuid").with(token()))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
  }

  // ---- role → menus (kept in Keycloak as composite roles) ------------------------------------------

  @Test
  void aSavedMenuSetRoundTripsThroughKeycloakAndASecondIdenticalSaveStillSucceedsAndAudits() throws Exception {
    UUID id = createRole(uniqueName());
    List<String> two = insightsKeys(2);

    for (int i = 0; i < 2; i++) {
      putMenus(id, two).andExpect(status().isOk()).andExpect(jsonPath("$.data.menuKeys.length()").value(2));
    }

    mockMvc
        .perform(get("/admin/v1/roles/" + id + "/menus").with(token()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.menuKeys[0]").value("dashboard"))
        .andExpect(jsonPath("$.data.menuKeys[1]").value("facilities"));
    // In Keycloak: the role contains the two menu roles of the Insights client — what the login token will carry.
    assertThat(realm.composites(nameOf(id), "cce-insights-ui")).containsExactly("menu-dashboard", "menu-facilities");
    assertThat(auditActions()).filteredOn("ROLE_MENUS_UPDATED"::equals).hasSize(2);
  }

  @Test
  void replacingTheSetKeepsTheOverlapAddsNewAndRemovesTheRest() throws Exception {
    UUID id = createRole(uniqueName());
    List<String> menus = insightsKeys(4);

    saveMenus(id, List.of(menus.get(0), menus.get(1)));
    reset(keycloak);
    saveMenus(id, List.of(menus.get(1), menus.get(2), menus.get(3)));

    assertThat(menuRoles.keysOf(nameOf(id))).containsExactly(menus.get(1), menus.get(2), menus.get(3));
    // Only the difference is sent to Keycloak: the menu both sets share is neither removed nor added again.
    verify(keycloak).addClientRoleComposites(nameOf(id), "cce-insights-ui", List.of("menu-compliance", "menu-deviations"));
    verify(keycloak).removeClientRoleComposites(nameOf(id), "cce-insights-ui", List.of("menu-dashboard"));
  }

  @Test
  void insightsPagesAndAdminTabsGoToTheirOwnConsolesClient() throws Exception {
    UUID id = createRole(uniqueName());
    saveMenus(id, List.of("dashboard", "admin-protocols"));

    assertThat(realm.composites(nameOf(id), "cce-insights-ui")).containsExactly("menu-dashboard");
    assertThat(realm.composites(nameOf(id), "cce-admin-ui")).containsExactly("menu-admin-protocols");
  }

  @Test
  void anEmptySetClearsTheRolesMenus() throws Exception {
    UUID id = createRole(uniqueName());
    saveMenus(id, insightsKeys(3));
    saveMenus(id, List.of());

    assertThat(menuRoles.keysOf(nameOf(id))).isEmpty();
  }

  @Test
  void anUnknownMenuKeyIs404AndLeavesTheExistingSetUntouched() throws Exception {
    UUID id = createRole(uniqueName());
    List<String> two = insightsKeys(2);
    saveMenus(id, two);

    putMenus(id, List.of(two.get(0), "no-such-page"))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.error.code").value("MENU_NOT_FOUND"));

    assertThat(menuRoles.keysOf(nameOf(id))).isEqualTo(two);
  }

  @Test
  void aRoleMissingFromKeycloakIsCreatedThereWhenItsMenusAreSaved() throws Exception {
    // e.g. created while Keycloak was unreachable: the role is in the database but not yet in Keycloak.
    UUID id = createRole(uniqueName());
    realm.removeRole(nameOf(id));

    saveMenus(id, insightsKeys(1));

    assertThat(realm.roleExists(nameOf(id))).isTrue();
    assertThat(menuRoles.keysOf(nameOf(id))).containsExactly("dashboard");
  }

  @Test
  void aKeycloakFailureHalfWayUndoesTheChangesAndRecordsNothing() throws Exception {
    UUID id = createRole(uniqueName());
    saveMenus(id, List.of("dashboard"));
    // Adds the admin tab, then fails removing dashboard: the add is undone, the audit row rolls back.
    doThrow(new org.openphc.cce.admin.exception.SyncFailedException("keycloak down"))
        .when(keycloak)
        .removeClientRoleComposites(anyString(), org.mockito.ArgumentMatchers.eq("cce-insights-ui"), any());
    long auditsBefore = auditActions().stream().filter("ROLE_MENUS_UPDATED"::equals).count();

    putMenus(id, List.of("admin-protocols")).andExpect(status().isBadGateway());

    reset(keycloak);
    assertThat(menuRoles.keysOf(nameOf(id))).containsExactly("dashboard");
    assertThat(auditActions().stream().filter("ROLE_MENUS_UPDATED"::equals).count()).isEqualTo(auditsBefore);
  }

  @Test
  void menusOfAnUnknownRoleIs404() throws Exception {
    mockMvc
        .perform(get("/admin/v1/roles/" + UUID.randomUUID() + "/menus").with(token()))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.error.code").value("ROLE_NOT_FOUND"));
  }

  private void saveMenus(UUID roleId, List<String> keys) throws Exception {
    putMenus(roleId, keys).andExpect(status().isOk());
  }

  private org.springframework.test.web.servlet.ResultActions putMenus(UUID roleId, List<String> keys) throws Exception {
    return mockMvc.perform(
        put("/admin/v1/roles/" + roleId + "/menus")
            .with(token())
            .contentType(MediaType.APPLICATION_JSON)
            .content(menusBody(keys)));
  }

  // ---- audit + catalog ------------------------------------------------------------------------

  @Test
  void everyMutationWritesOneAuditRow() throws Exception {
    UUID id = createRole(uniqueName());
    mockMvc
        .perform(
            put("/admin/v1/roles/" + id)
                .with(token())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"displayName\":\"Changed\"}"))
        .andExpect(status().isOk());
    saveMenus(id, insightsKeys(1));
    mockMvc.perform(delete("/admin/v1/roles/" + id).with(token())).andExpect(status().isNoContent());

    assertThat(auditActions())
        .containsExactlyInAnyOrder("ROLE_CREATED", "ROLE_UPDATED", "ROLE_MENUS_UPDATED", "ROLE_DELETED");
  }

  @Test
  void menuCatalogIsTheFixedListInsightsFirstThenTheAdminTabsEachInOrder() throws Exception {
    String body =
        mockMvc.perform(get("/admin/v1/menus").with(token())).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    assertThat(JsonPath.<List<String>>read(body, "$.data[*].menuKey")).isEqualTo(ALL_KEYS);
    assertThat(JsonPath.<List<String>>read(body, "$.data[*].console"))
        .containsExactly("INSIGHTS", "INSIGHTS", "INSIGHTS", "INSIGHTS", "INSIGHTS", "INSIGHTS", "INSIGHTS", "ADMIN", "ADMIN", "ADMIN", "ADMIN");
    assertThat(JsonPath.<List<Integer>>read(body, "$.data[*].sortOrder")).containsExactly(1, 2, 3, 4, 5, 6, 7, 1, 2, 3, 4);
    assertThat(JsonPath.<List<String>>read(body, "$.data[?(@.menuKey=='patients')].path")).containsExactly("/compliance/patients");
  }

  @Test
  void theCatalogCanNoLongerBeEdited() throws Exception {
    mockMvc
        .perform(put("/admin/v1/menus").with(token()).contentType(MediaType.APPLICATION_JSON).content("{}"))
        .andExpect(status().isMethodNotAllowed());
    mockMvc
        .perform(post("/admin/v1/menus").with(token()).contentType(MediaType.APPLICATION_JSON).content("{}"))
        .andExpect(status().isMethodNotAllowed());
  }

  // ---- admin tab rules (Milestone 7) ------------------------------------------------------------

  @Test
  void aCustomRoleMayHoldTheProtocolsTabAlongsideInsightsMenus() throws Exception {
    UUID id = createRole(uniqueName());
    List<String> wanted = new ArrayList<>(insightsKeys(2));
    wanted.add("admin-protocols");

    putMenus(id, wanted).andExpect(status().isOk()).andExpect(jsonPath("$.data.menuKeys.length()").value(3));
  }

  @Test
  void usersRolesAndMenusTabsCannotBeAssignedToACustomRole() throws Exception {
    UUID id = createRole(uniqueName());
    for (String key : List.of("admin-users", "admin-roles", "admin-menus")) {
      putMenus(id, List.of(key))
          .andExpect(status().isConflict())
          .andExpect(jsonPath("$.error.code").value("ADMIN_MENU_SUPER_ADMIN_ONLY"));
    }
    // Rejected, so nothing was saved and nothing audited as a menu change.
    mockMvc.perform(get("/admin/v1/roles/" + id + "/menus").with(token())).andExpect(jsonPath("$.data.menuKeys.length()").value(0));
    assertThat(auditActions()).doesNotContain("ROLE_MENUS_UPDATED");
  }

  @Test
  void superAdminCannotLoseAnyOfItsFourAdminTabs() throws Exception {
    List<String> withoutProtocols = ALL_KEYS.stream().filter(k -> !k.equals("admin-protocols")).toList();

    putMenus(superAdminId(), withoutProtocols)
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error.code").value("ADMIN_MENU_REQUIRED"));
    putMenus(superAdminId(), List.of()).andExpect(status().isConflict());
    assertThat(menuRoles.keysOf("SUPER_ADMIN")).isEqualTo(ALL_KEYS);
  }

  @Test
  void superAdminCannotLoseAnInsightsMenuEither() throws Exception {
    // the whole catalog is allowed (and is what the UI always sends)
    putMenus(superAdminId(), ALL_KEYS).andExpect(status().isOk()).andExpect(jsonPath("$.data.menuKeys.length()").value(ALL_KEYS.size()));

    // the four admin tabs alone are not enough: every insights menu must stay
    putMenus(superAdminId(), ALL_KEYS.subList(7, 11))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error.code").value("SUPER_ADMIN_MENU_REQUIRED"));

    // one insights menu missing is refused, and nothing changes
    putMenus(superAdminId(), ALL_KEYS.subList(1, 11))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error.code").value("SUPER_ADMIN_MENU_REQUIRED"));
    assertThat(menuRoles.keysOf("SUPER_ADMIN")).isEqualTo(ALL_KEYS);
  }

  @Test
  void roleEndpointsRequireAToken() throws Exception {
    mockMvc.perform(get("/admin/v1/roles")).andExpect(status().isUnauthorized());
    mockMvc.perform(get("/admin/v1/menus")).andExpect(status().isUnauthorized());
  }

  // ---- role definitions in Keycloak (improve/keycloak-users phase 4): this service creates/removes them, no gateway sync -------

  @Test
  void creatingARoleAlsoCreatesItInKeycloakWithItsDisplayNameAsDescription() throws Exception {
    String name = uniqueName();
    createRole(name);
    verify(keycloak).ensureRole(name, "Test " + name);
  }

  @Test
  void aKeycloakFailureOnCreateDoesNotFailTheCreate_savingItsPermissionsOrReSyncCreatesItLater() throws Exception {
    doThrow(new org.openphc.cce.admin.exception.SyncFailedException("keycloak down")).when(keycloak).ensureRole(anyString(), any());
    String name = uniqueName();
    UUID id = createRole(name); // still 201
    assertThat(roleRepository.existsById(id)).isTrue();
  }

  @Test
  void deletingARoleRemovesExactlyThatRoleFromKeycloak() throws Exception {
    String name = uniqueName();
    UUID id = createRole(name);
    mockMvc.perform(delete("/admin/v1/roles/" + id).with(token())).andExpect(status().isNoContent());
    verify(keycloak).deleteRole(name);
    verify(keycloak, never()).deleteRole(org.mockito.ArgumentMatchers.argThat(n -> !n.equals(name)));
  }

  @Test
  void aRoleThatCannotBeDeletedHereIsNotRemovedFromKeycloak() throws Exception {
    mockMvc.perform(delete("/admin/v1/roles/" + superAdminId()).with(token())).andExpect(status().isConflict());
    verify(keycloak, never()).deleteRole(anyString());
  }
}

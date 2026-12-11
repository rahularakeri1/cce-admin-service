package org.openphc.cce.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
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
import org.openphc.cce.admin.audit.AuditAction;
import org.openphc.cce.admin.audit.AuditLogWriter;
import org.openphc.cce.admin.client.KeycloakGateway;
import org.openphc.cce.admin.exception.KeycloakErrorException;
import org.openphc.cce.admin.entity.Role;
import org.openphc.cce.admin.repository.AdminAuditLogRepository;
import org.openphc.cce.admin.service.RoleDirectory;
import org.openphc.cce.admin.service.MenuCatalog;
import org.openphc.cce.admin.service.RoleBootstrap;
import org.openphc.cce.admin.service.RoleMenus;
import org.openphc.cce.admin.service.UserMenuSync;
import org.openphc.cce.admin.testsupport.FakeRealm;
import org.openphc.cce.admin.testsupport.TestAccounts;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.http.MediaType;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.JwtRequestPostProcessor;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Roles CRUD and the menus a role holds. Roles, users and the menus (role attribute cce_menus, users' copies) live in the in-memory Keycloak fake, reset
 * before every test (a role is a Keycloak role flagged as a console role; there is no roles table). Every test creates
 * uniquely-named roles; its own actor and audit rows are removed afterwards.
 */
@SpringBootTest
@AutoConfigureMockMvc
class RoleEndpointIntegrationTest {

  @Autowired private MockMvc mockMvc;
  @Autowired private RoleDirectory roleDirectory;
  @Autowired private FakeRealm realm;
  @Autowired private AdminAuditLogRepository auditLogRepository;
  @Autowired private RoleMenus roleMenus;
  @Autowired private RoleBootstrap roleBootstrap;
  @Autowired private UserMenuSync userMenuSync;
  // The in-memory Keycloak, wrapped so a test can check a call or make one fail; never a real Keycloak.
  @MockitoSpyBean private KeycloakGateway keycloak;
  @MockitoSpyBean private AuditLogWriter auditLogWriter;

  private FakeRealm.Person actor;

  @BeforeEach
  void createActor() {
    reset(keycloak);
    realm.clear();
    roleBootstrap.run(); // SUPER_ADMIN holds every menu, as after a start
    actor = accounts().superAdmin("role-test-actor");
  }

  @AfterEach
  void cleanUp() {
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
    return id;
  }

  /** The first {@code count} Insights pages: the ones any role may hold. */
  private List<String> insightsKeys(int count) {
    return ALL_KEYS.subList(0, count);
  }

  private static final List<String> ALL_KEYS =
      List.of(
          "dashboard", "facilities", "compliance", "deviations", "patients", "events", "ingestion",
          "admin-users", "admin-roles", "admin-protocols");

  private UUID superAdminId() {
    return roleDirectory.findByName("SUPER_ADMIN").orElseThrow().getId();
  }

  private String nameOf(UUID roleId) {
    return roleDirectory.findById(roleId).orElseThrow().getName();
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
    assertThat(roleDirectory.existsByName("facility_admin")).isFalse();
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
    assertThat(roleDirectory.existsByName("HIJACKED_NAME")).isFalse();
  }

  @Test
  void updatingASystemRoleIs409() throws Exception {
    UUID superAdmin = roleDirectory.findByName("SUPER_ADMIN").orElseThrow().getId();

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
    UUID superAdmin = roleDirectory.findByName("SUPER_ADMIN").orElseThrow().getId();

    mockMvc
        .perform(delete("/admin/v1/roles/" + superAdmin).with(token()))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error.code").value("SYSTEM_ROLE_IMMUTABLE"));
    assertThat(roleDirectory.findById(superAdmin)).isPresent();
  }

  @Test
  void deletingARoleThatUsersStillHoldIs409RoleInUse() throws Exception {
    UUID id = createRole(uniqueName());
    String roleName = roleDirectory.findById(id).orElseThrow().getName();
    accounts().grant(accounts().activeUser("role-holder"), roleName); // someone holds it in Keycloak

    mockMvc
        .perform(delete("/admin/v1/roles/" + id).with(token()))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error.code").value("ROLE_IN_USE"));
    assertThat(roleDirectory.findById(id)).isPresent();
  }

  @Test
  void deletingAFreeRoleIs204AndItsMenusGoWithTheKeycloakRole() throws Exception {
    UUID id = createRole(uniqueName());
    String name = nameOf(id);
    saveMenus(id, insightsKeys(2));
    assertThat(roleMenus.keysOf(name)).hasSize(2);

    mockMvc.perform(delete("/admin/v1/roles/" + id).with(token())).andExpect(status().isNoContent());

    assertThat(roleDirectory.findById(id)).isEmpty();
    assertThat(realm.roleExists(name)).isFalse();
    assertThat(roleMenus.keysOf(name)).isEmpty();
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

  // ---- role → menus (the role attribute cce_menus, copied onto holders) -----------------------------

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
    // In Keycloak: the role's cce_menus attribute holds the two keys.
    assertThat(realm.menusOf(nameOf(id))).containsExactly("dashboard", "facilities");
    assertThat(auditActions()).filteredOn("ROLE_MENUS_UPDATED"::equals).hasSize(2);
  }

  @Test
  void replacingTheSetWritesTheWholeNewSetInOneCall() throws Exception {
    UUID id = createRole(uniqueName());
    List<String> menus = insightsKeys(4);

    saveMenus(id, List.of(menus.get(0), menus.get(1)));
    reset(keycloak);
    saveMenus(id, List.of(menus.get(1), menus.get(2), menus.get(3)));

    assertThat(roleMenus.keysOf(nameOf(id))).containsExactly(menus.get(1), menus.get(2), menus.get(3));
    String roleName = nameOf(id); // not inside verify(): nameOf itself calls Keycloak
    verify(keycloak).setRoleAttributeValues(roleName, "cce_menus", List.of(menus.get(1), menus.get(2), menus.get(3)));
  }

  @Test
  void savingMenusRewritesTheCopyOfEveryHolder_splitByConsole_andLeavesOthersAlone() throws Exception {
    UUID id = createRole(uniqueName());
    String name = nameOf(id);
    FakeRealm.Person holder = accounts().activeUser("menu-holder");
    accounts().grant(holder, name);
    FakeRealm.Person other = accounts().activeUser("menu-other");

    saveMenus(id, List.of("admin-protocols", "dashboard"));

    assertThat(holder.values.get(UserMenuSync.ATTR_INSIGHTS_MENUS)).containsExactly("dashboard");
    assertThat(holder.values.get(UserMenuSync.ATTR_ADMIN_MENUS)).containsExactly("admin-protocols");
    assertThat(other.values).isEmpty();
  }

  @Test
  void aHolderWithTwoRolesGetsTheMenusOfBoth() throws Exception {
    UUID first = createRole(uniqueName());
    UUID second = createRole(uniqueName());
    FakeRealm.Person holder = accounts().activeUser("two-roles");
    accounts().grant(holder, nameOf(first));
    accounts().grant(holder, nameOf(second));
    saveMenus(first, List.of("events"));

    saveMenus(second, List.of("dashboard"));

    assertThat(holder.values.get(UserMenuSync.ATTR_INSIGHTS_MENUS)).containsExactly("dashboard", "events");
  }

  @Test
  void aFailedCopyWriteDoesNotFailTheSave_andTheNextResyncWritesIt() throws Exception {
    UUID id = createRole(uniqueName());
    FakeRealm.Person holder = accounts().activeUser("copy-fails");
    accounts().grant(holder, nameOf(id));
    doThrow(new org.openphc.cce.admin.exception.KeycloakErrorException("keycloak down"))
        .when(keycloak)
        .setAttributeValues(anyString(), any());

    putMenus(id, List.of("dashboard")).andExpect(status().isOk());
    assertThat(realm.menusOf(nameOf(id))).containsExactly("dashboard");
    assertThat(holder.values).isEmpty();

    reset(keycloak);
    userMenuSync.syncAll();
    assertThat(holder.values.get(UserMenuSync.ATTR_INSIGHTS_MENUS)).containsExactly("dashboard");
  }

  @Test
  void anEmptySetClearsTheRolesMenus() throws Exception {
    UUID id = createRole(uniqueName());
    saveMenus(id, insightsKeys(3));
    saveMenus(id, List.of());

    assertThat(roleMenus.keysOf(nameOf(id))).isEmpty();
  }

  @Test
  void theRetiredMenusTabIsNotInTheCatalogAndIsRefusedLikeAnyUnknownPage() throws Exception {
    // The read-only Menus tab was removed: its key is gone from the catalog and cannot be saved on a role.
    assertThat(MenuCatalog.byKey("admin-menus")).isEmpty();

    putMenus(superAdminId(), List.of("admin-menus"))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.error.code").value("MENU_NOT_FOUND"));
  }

  @Test
  void anUnknownMenuKeyIs404AndLeavesTheExistingSetUntouched() throws Exception {
    UUID id = createRole(uniqueName());
    List<String> two = insightsKeys(2);
    saveMenus(id, two);

    putMenus(id, List.of(two.get(0), "no-such-page"))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.error.code").value("MENU_NOT_FOUND"));

    assertThat(roleMenus.keysOf(nameOf(id))).isEqualTo(two);
  }

  @Test
  void aRoleDeletedInKeycloakIsGoneHere_itsMenusCannotBeSaved() throws Exception {
    // Roles live in Keycloak: delete one there (say, in the Keycloak console) and the console no longer knows it.
    UUID id = createRole(uniqueName());
    String name = nameOf(id);
    realm.removeRole(name);

    putMenus(id, insightsKeys(1)).andExpect(status().isNotFound()).andExpect(jsonPath("$.error.code").value("ROLE_NOT_FOUND"));
    mockMvc.perform(get("/admin/v1/roles/" + id).with(token())).andExpect(status().isNotFound());
    assertThat(realm.roleExists(name)).isFalse();
  }

  @Test
  void aKeycloakFailureSavingTheRoleChangesNothingAndRecordsNothing() throws Exception {
    UUID id = createRole(uniqueName());
    saveMenus(id, List.of("dashboard"));
    // Writing the role's attribute fails: the audit row rolls back with the transaction.
    doThrow(new org.openphc.cce.admin.exception.KeycloakErrorException("keycloak down"))
        .when(keycloak)
        .setRoleAttributeValues(anyString(), anyString(), any());
    long auditsBefore = auditActions().stream().filter("ROLE_MENUS_UPDATED"::equals).count();

    putMenus(id, List.of("admin-protocols")).andExpect(status().isBadGateway());

    reset(keycloak);
    assertThat(roleMenus.keysOf(nameOf(id))).containsExactly("dashboard");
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
  void menuCatalogIsTheFixedListInsightsFirstThenTheAdminTabsEachInOrder() {
    // The consoles keep their own copy (cce-admin-ui lib/menuCatalog.ts); no endpoint serves this list.
    List<MenuCatalog.Entry> all = MenuCatalog.all();
    assertThat(all).extracting(MenuCatalog.Entry::key).isEqualTo(ALL_KEYS);
    assertThat(all)
        .extracting(MenuCatalog.Entry::console)
        .containsExactly("INSIGHTS", "INSIGHTS", "INSIGHTS", "INSIGHTS", "INSIGHTS", "INSIGHTS", "INSIGHTS", "ADMIN", "ADMIN", "ADMIN");
    assertThat(all).extracting(MenuCatalog.Entry::order).containsExactly(1, 2, 3, 4, 5, 6, 7, 1, 2, 3);
    assertThat(MenuCatalog.byKey("patients")).map(MenuCatalog.Entry::path).contains("/compliance/patients");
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
  void usersAndRolesTabsCannotBeAssignedToACustomRole() throws Exception {
    UUID id = createRole(uniqueName());
    for (String key : List.of("admin-users", "admin-roles")) {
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
    assertThat(roleMenus.keysOf("SUPER_ADMIN")).isEqualTo(ALL_KEYS);
  }

  @Test
  void superAdminCannotLoseAnInsightsMenuEither() throws Exception {
    // the whole catalog is allowed (and is what the UI always sends)
    putMenus(superAdminId(), ALL_KEYS).andExpect(status().isOk()).andExpect(jsonPath("$.data.menuKeys.length()").value(ALL_KEYS.size()));

    // the three admin tabs alone are not enough: every insights menu must stay
    putMenus(superAdminId(), ALL_KEYS.subList(7, 10))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error.code").value("SUPER_ADMIN_MENU_REQUIRED"));

    // one insights menu missing is refused, and nothing changes
    putMenus(superAdminId(), ALL_KEYS.subList(1, 10))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error.code").value("SUPER_ADMIN_MENU_REQUIRED"));
    assertThat(roleMenus.keysOf("SUPER_ADMIN")).isEqualTo(ALL_KEYS);
  }

  @Test
  void roleEndpointsRequireAToken() throws Exception {
    mockMvc.perform(get("/admin/v1/roles")).andExpect(status().isUnauthorized());
  }

  // ---- roles live in Keycloak (phase 6): this service creates/updates/removes them there, there is no roles table -------------

  @Test
  void aCreatedRoleIsAFlaggedKeycloakRoleWithItsDisplayNameAsDescription() throws Exception {
    String name = uniqueName();
    UUID id = createRole(name);

    FakeRealm.RealmRole stored = realm.role(name);
    assertThat(stored).isNotNull();
    assertThat(stored.id).isEqualTo(id.toString()); // the API id is the Keycloak role id
    assertThat(stored.description).isEqualTo("Test " + name);
    assertThat(stored.attributes)
        .containsEntry("cce_console_role", "true")
        .containsEntry("cce_system", "false")
        .containsEntry("cce_description", "d")
        .containsEntry("cce_display_name", "Test " + name)
        .containsKeys("cce_created_at", "cce_updated_at");
  }

  @Test
  void aRoleMadeByHandInKeycloakWithoutTheFlagIsNotListedAndItsNameIsTaken() throws Exception {
    String name = uniqueName();
    realm.addRole(name); // a plain Keycloak role

    mockMvc
        .perform(get("/admin/v1/roles").with(token()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data[?(@.name=='" + name + "')]").isEmpty());
    mockMvc
        .perform(
            post("/admin/v1/roles")
                .with(token())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"" + name + "\",\"displayName\":\"x\"}"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error.code").value("DUPLICATE_ROLE_NAME"));
  }

  @Test
  void updatingARoleChangesItsKeycloakDescriptionAndAttributesButNotItsName() throws Exception {
    String name = uniqueName();
    UUID id = createRole(name);
    String createdAt = realm.role(name).attributes.get("cce_created_at");

    mockMvc
        .perform(
            put("/admin/v1/roles/" + id)
                .with(token())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"displayName\":\"Renamed\",\"description\":\"longer text\"}"))
        .andExpect(status().isOk());

    FakeRealm.RealmRole stored = realm.role(name);
    assertThat(stored.description).isEqualTo("Renamed");
    assertThat(stored.attributes)
        .containsEntry("cce_display_name", "Renamed")
        .containsEntry("cce_description", "longer text")
        .containsEntry("cce_created_at", createdAt);
  }

  @Test
  void aKeycloakFailureOnCreateIs502AndNothingIsCreatedOrRecorded() throws Exception {
    doThrow(new KeycloakErrorException("keycloak down")).when(keycloak).saveRole(anyString(), any(), any());
    String name = uniqueName();

    mockMvc
        .perform(
            post("/admin/v1/roles")
                .with(token())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"" + name + "\",\"displayName\":\"x\"}"))
        .andExpect(status().isBadGateway())
        .andExpect(jsonPath("$.error.code").value("KEYCLOAK_ERROR"));

    assertThat(realm.roleExists(name)).isFalse();
    assertThat(auditActions()).doesNotContain("ROLE_CREATED");
  }

  @Test
  void ifTheAuditRowCannotBeWrittenTheNewKeycloakRoleIsRemovedAgain() throws Exception {
    // Keycloak is changed before the audit row is written (the row's write is the last thing that can fail the transaction),
    // so a failing audit write must not leave a role in Keycloak that the console never recorded.
    doThrow(new IllegalStateException("audit write failed")).when(auditLogWriter).write(any(), eq(AuditAction.ROLE_CREATED), any(), any(), any(), any(), any());
    String name = uniqueName();

    mockMvc
        .perform(
            post("/admin/v1/roles")
                .with(token())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"" + name + "\",\"displayName\":\"x\"}"))
        .andExpect(status().is5xxServerError());

    assertThat(realm.roleExists(name)).isFalse();
  }

  @Test
  void aKeycloakFailureOnUpdateIs502AndTheRoleIsUnchanged() throws Exception {
    String name = uniqueName();
    UUID id = createRole(name);
    doThrow(new KeycloakErrorException("keycloak down")).when(keycloak).saveRole(anyString(), any(), any());

    mockMvc
        .perform(
            put("/admin/v1/roles/" + id)
                .with(token())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"displayName\":\"Nope\"}"))
        .andExpect(status().isBadGateway());

    assertThat(realm.role(name).description).isEqualTo("Test " + name);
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
  void aKeycloakFailureOnDeleteIs502AndTheRoleAndItsAuditTrailAreKept() throws Exception {
    String name = uniqueName();
    UUID id = createRole(name);
    doThrow(new KeycloakErrorException("keycloak down")).when(keycloak).deleteRole(anyString());

    mockMvc.perform(delete("/admin/v1/roles/" + id).with(token())).andExpect(status().isBadGateway());

    assertThat(realm.roleExists(name)).isTrue();
    assertThat(roleDirectory.findById(id)).isPresent();
    assertThat(auditActions()).doesNotContain("ROLE_DELETED");
  }

  @Test
  void aRoleThatCannotBeDeletedHereIsNotRemovedFromKeycloak() throws Exception {
    mockMvc.perform(delete("/admin/v1/roles/" + superAdminId()).with(token())).andExpect(status().isConflict());
    verify(keycloak, never()).deleteRole(anyString());
  }

  // ---- the role list is read once per request, and carries each role's menus ------------------

  @Test
  void theRoleListCarriesEachRolesMenusAndCostsOneRoleListReadWithNoPerRoleLookups() throws Exception {
    UUID id = createRole(uniqueName());
    saveMenus(id, List.of("dashboard", "facilities"));
    String name = nameOf(id);
    reset(keycloak);

    String list =
        mockMvc.perform(get("/admin/v1/roles").with(token())).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    assertThat(JsonPath.<List<List<String>>>read(list, "$.data[?(@.name=='" + name + "')].menuKeys").get(0)).containsExactly("dashboard", "facilities");
    assertThat(JsonPath.<List<List<String>>>read(list, "$.data[?(@.name=='SUPER_ADMIN')].menuKeys").get(0)).containsExactlyElementsOf(ALL_KEYS);

    verify(keycloak, times(1)).listRoles(); // the caller check and the list share one read
    verify(keycloak, never()).findRole(anyString()); // no lookup per role
  }

  @Test
  void aNewRequestReadsTheRoleListAgain_nothingIsKeptBetweenRequests() throws Exception {
    reset(keycloak);

    mockMvc.perform(get("/admin/v1/roles").with(token())).andExpect(status().isOk());
    mockMvc.perform(get("/admin/v1/roles").with(token())).andExpect(status().isOk());

    verify(keycloak, times(2)).listRoles();
  }

  @Test
  void oneRoleCarriesItsMenusToo_butCreateAndUpdateResponsesDoNot() throws Exception {
    String name = uniqueName();
    String created =
        mockMvc
            .perform(
                post("/admin/v1/roles")
                    .with(token())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"name\":\"" + name + "\",\"displayName\":\"Test\"}"))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.data.menuKeys").doesNotExist())
            .andReturn()
            .getResponse()
            .getContentAsString();
    UUID id = UUID.fromString(JsonPath.read(created, "$.data.id"));
    saveMenus(id, List.of("events"));

    String one =
        mockMvc.perform(get("/admin/v1/roles/" + id).with(token())).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    assertThat(JsonPath.<List<String>>read(one, "$.data.menuKeys")).containsExactly("events");
  }

  @Test
  void aMenusSaveIsSeenByTheMenuCopyWrittenInTheSameRequest() throws Exception {
    // The role list kept for the request is dropped when the role's menus change, so the holders' copies use the new menus.
    UUID id = createRole(uniqueName());
    FakeRealm.Person holder = accounts().activeUser("same-request-holder");
    accounts().grant(holder, nameOf(id));

    saveMenus(id, List.of("dashboard"));

    assertThat(holder.values.get(UserMenuSync.ATTR_INSIGHTS_MENUS)).containsExactly("dashboard");
  }

  @Test
  void changingAUsersRolesReadsTheRoleListOnceForTheWholeRequest() throws Exception {
    UUID roleId = createRole(uniqueName());
    FakeRealm.Person user = accounts().activeUser("role-change-user");
    reset(keycloak);

    mockMvc
        .perform(
            put("/admin/v1/users/" + user.getId() + "/roles")
                .with(token())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"roleIds\":[\"" + roleId + "\"]}"))
        .andExpect(status().isOk());

    // caller check, role ids, the user's roles, the menu copy and the response all share one read
    verify(keycloak, times(1)).listRoles();
  }
}

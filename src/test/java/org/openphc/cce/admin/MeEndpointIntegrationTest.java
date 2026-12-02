package org.openphc.cce.admin;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.openphc.cce.admin.entity.Role;
import org.openphc.cce.admin.entity.RoleMenu;
import org.openphc.cce.admin.repository.MenuRepository;
import org.openphc.cce.admin.repository.RoleMenuRepository;
import org.openphc.cce.admin.repository.RoleRepository;
import org.openphc.cce.admin.testsupport.FakeKeycloak;
import org.openphc.cce.admin.testsupport.FakeRealm;
import org.openphc.cce.admin.testsupport.TestAccounts;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

/**
 * GET /me and GET /me/menus against the real local database, with the seed data (7 insights menus + 4 admin tabs,
 * SUPER_ADMIN) already applied by Flyway at context start. The caller and their roles are a person in the in-memory
 * Keycloak fake, removed after every test.
 */
@SpringBootTest
@AutoConfigureMockMvc
class MeEndpointIntegrationTest {

  @Autowired private MockMvc mockMvc;
  @Autowired private RoleRepository roleRepository;
  @Autowired private MenuRepository menuRepository;
  @Autowired private RoleMenuRepository roleMenuRepository;
  @Autowired private FakeRealm realm;
  @Autowired private FakeKeycloak keycloak;

  private TestAccounts accounts;
  private FakeRealm.Person user;

  @BeforeEach
  void createUser() {
    realm.clear();
    keycloak.reset();
    accounts = new TestAccounts(realm);
    user = accounts.superAdmin("me-test");
  }

  @AfterEach
  void deleteUser() {
    realm.clear();
  }

  @Test
  void meReturnsTheKeycloakProfileAndRoleNames() throws Exception {
    mockMvc
        .perform(get("/admin/v1/me").with(TestAccounts.tokenFor(user)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.id").value(user.keycloakId))
        .andExpect(jsonPath("$.data.username").value(user.username))
        .andExpect(jsonPath("$.data.roles[0]").value("SUPER_ADMIN"))
        .andExpect(jsonPath("$.data.roles.length()").value(1));
  }

  @Test
  void meMenusReturnsTheSevenSeededMenus() throws Exception {
    // Not their order or the catalog's size: admins arrange the menus and may add their own, and this runs against the
    // shared local database. What must hold is that SUPER_ADMIN holds the seven seeded insights menus, and only insights.
    mockMvc
        .perform(get("/admin/v1/me/menus").with(TestAccounts.tokenFor(user)))
        .andExpect(status().isOk())
        .andExpect(
            jsonPath("$.data[*].label")
                .value(org.hamcrest.Matchers.hasItems("Dashboard", "Facilities", "Compliance", "Deviations", "Patients", "Events", "Ingestion")))
        .andExpect(jsonPath("$.data[*].path").value(org.hamcrest.Matchers.hasItems("/", "/compliance/patients")))
        .andExpect(jsonPath("$.data[*].path").value(org.hamcrest.Matchers.not(org.hamcrest.Matchers.hasItem("/users"))));
  }

  @Test
  void consoleAdminReturnsTheFourAdminTabsForSuperAdmin() throws Exception {
    mockMvc
        .perform(get("/admin/v1/me/menus").param("console", "ADMIN").with(TestAccounts.tokenFor(user)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.length()").value(4)) // the admin tabs only ever come from a migration
        .andExpect(jsonPath("$.data[*].path").value(org.hamcrest.Matchers.containsInAnyOrder("/users", "/roles", "/menus", "/protocols")))
        .andExpect(jsonPath("$.data[*].label").value(org.hamcrest.Matchers.containsInAnyOrder("Users", "Roles", "Menus", "Protocols")));
  }

  @Test
  void consoleInsightsIsTheExplicitFormOfTheDefault() throws Exception {
    mockMvc
        .perform(get("/admin/v1/me/menus").param("console", "INSIGHTS").with(TestAccounts.tokenFor(user)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data[*].label").value(org.hamcrest.Matchers.hasItems("Dashboard", "Ingestion")));
  }

  @Test
  void anUnknownConsoleIs400() throws Exception {
    mockMvc
        .perform(get("/admin/v1/me/menus").param("console", "nope").with(TestAccounts.tokenFor(user)))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
  }

  @Test
  void aRoleHoldingOnlyTheProtocolsTabGetsJustThatTabAndNoInsightsMenus() throws Exception {
    Role custom = new Role();
    custom.setId(UUID.randomUUID());
    custom.setName("TEST_ME_PROTO_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase());
    custom.setDisplayName("Me test");
    roleRepository.save(custom);
    FakeRealm.Person holder = accounts.activeUser("me-holder");
    try {
      accounts.grant(holder, custom.getName());
      UUID protocols = menuRepository.findAll().stream().filter(m -> m.getMenuKey().equals("admin-protocols")).findFirst().orElseThrow().getId();
      roleMenuRepository.save(new RoleMenu(custom.getId(), protocols));

      mockMvc
          .perform(get("/admin/v1/me/menus").param("console", "ADMIN").with(TestAccounts.tokenFor(holder)))
          .andExpect(jsonPath("$.data.length()").value(1))
          .andExpect(jsonPath("$.data[0].path").value("/protocols"));
      mockMvc
          .perform(get("/admin/v1/me/menus").with(TestAccounts.tokenFor(holder)))
          .andExpect(jsonPath("$.data.length()").value(0));

      // Untick it: the very next call sees nothing (no token refresh involved).
      roleMenuRepository.deleteAll(roleMenuRepository.findAllByRoleId(custom.getId()));
      mockMvc
          .perform(get("/admin/v1/me/menus").param("console", "ADMIN").with(TestAccounts.tokenFor(holder)))
          .andExpect(jsonPath("$.data.length()").value(0));
    } finally {
      roleRepository.deleteById(custom.getId());
    }
  }

  @Test
  void aRoleKeycloakHasButTheConsoleDoesNotManageIsIgnored() throws Exception {
    // e.g. a realm role like "offline_access" or a service's own role: it never opens a menu or a management endpoint.
    FakeRealm.Person other = accounts.activeUser("me-foreign");
    accounts.grant(other, "SOME_OTHER_SERVICE_ROLE");

    mockMvc
        .perform(get("/admin/v1/me").with(TestAccounts.tokenFor(other)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.roles.length()").value(0));
  }

  @Test
  void userWithNoRolesGetsNoMenus() throws Exception {
    FakeRealm.Person roleless = accounts.activeUser("me-roleless");
    mockMvc
        .perform(get("/admin/v1/me/menus").with(TestAccounts.tokenFor(roleless)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.length()").value(0));
  }

  @Test
  void aTokenForSomeoneKeycloakDoesNotKnowIsForbidden() throws Exception {
    FakeRealm.Person ghost = new FakeRealm.Person(); // never added to the realm
    ghost.username = "ghost";
    ghost.email = "ghost-" + UUID.randomUUID() + "@example.org";
    mockMvc.perform(get("/admin/v1/me").with(TestAccounts.tokenFor(ghost))).andExpect(status().isForbidden());
  }

  @Test
  void aDisabledPersonIsForbidden() throws Exception {
    FakeRealm.Person inactive = accounts.user("me-inactive", false);
    mockMvc.perform(get("/admin/v1/me").with(TestAccounts.tokenFor(inactive))).andExpect(status().isForbidden());
  }

  @Test
  void aDeactivationAppliesOnTheVeryNextRequest() throws Exception {
    var token = TestAccounts.tokenFor(user); // one token, never refreshed
    mockMvc.perform(get("/admin/v1/me").with(token)).andExpect(status().isOk());

    user.enabled = false;
    mockMvc.perform(get("/admin/v1/me").with(token)).andExpect(status().isForbidden());
  }
}

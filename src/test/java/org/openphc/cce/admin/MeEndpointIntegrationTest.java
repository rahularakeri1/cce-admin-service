package org.openphc.cce.admin;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.openphc.cce.admin.entity.Role;
import org.openphc.cce.admin.repository.RoleRepository;
import org.openphc.cce.admin.service.MenuRoleProvisioner;
import org.openphc.cce.admin.testsupport.FakeKeycloak;
import org.openphc.cce.admin.testsupport.FakeRealm;
import org.openphc.cce.admin.testsupport.TestAccounts;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

/**
 * GET /me and GET /me/menus. The caller, their roles and the menus those roles contain (composite roles) are in the in-memory
 * Keycloak fake, reset before every test; the startup step that puts the menus into Keycloak runs again after each reset, so
 * SUPER_ADMIN holds every page.
 */
@SpringBootTest
@AutoConfigureMockMvc
class MeEndpointIntegrationTest {

  @Autowired private MockMvc mockMvc;
  @Autowired private RoleRepository roleRepository;
  @Autowired private MenuRoleProvisioner menuRoleProvisioner;
  @Autowired private FakeRealm realm;
  @Autowired private FakeKeycloak keycloak;

  private TestAccounts accounts;
  private FakeRealm.Person user;

  @BeforeEach
  void createUser() {
    realm.clear();
    menuRoleProvisioner.run();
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
  void meMenusReturnsTheSevenInsightsPagesInOrder() throws Exception {
    mockMvc
        .perform(get("/admin/v1/me/menus").with(TestAccounts.tokenFor(user)))
        .andExpect(status().isOk())
        .andExpect(
            jsonPath("$.data[*].label")
                .value(org.hamcrest.Matchers.contains("Dashboard", "Facilities", "Compliance", "Deviations", "Patients", "Events", "Ingestion")))
        .andExpect(jsonPath("$.data[0].id").value("dashboard"))
        .andExpect(jsonPath("$.data[*].path").value(org.hamcrest.Matchers.hasItems("/", "/compliance/patients")))
        .andExpect(jsonPath("$.data[*].path").value(org.hamcrest.Matchers.not(org.hamcrest.Matchers.hasItem("/users"))));
  }

  @Test
  void consoleAdminReturnsTheFourAdminTabsForSuperAdmin() throws Exception {
    mockMvc
        .perform(get("/admin/v1/me/menus").param("console", "ADMIN").with(TestAccounts.tokenFor(user)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.length()").value(4))
        .andExpect(jsonPath("$.data[*].path").value(org.hamcrest.Matchers.contains("/users", "/roles", "/menus", "/protocols")))
        .andExpect(jsonPath("$.data[*].label").value(org.hamcrest.Matchers.contains("Users", "Roles", "Menus", "Protocols")));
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
      realm.addComposite(custom.getName(), "cce-admin-ui", "menu-admin-protocols");

      mockMvc
          .perform(get("/admin/v1/me/menus").param("console", "ADMIN").with(TestAccounts.tokenFor(holder)))
          .andExpect(jsonPath("$.data.length()").value(1))
          .andExpect(jsonPath("$.data[0].path").value("/protocols"));
      mockMvc
          .perform(get("/admin/v1/me/menus").with(TestAccounts.tokenFor(holder)))
          .andExpect(jsonPath("$.data.length()").value(0));

      // Taken out of the role in Keycloak: /me/menus sees it on the very next call (a token would at its next refresh).
      realm.removeComposite(custom.getName(), "cce-admin-ui", "menu-admin-protocols");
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

package org.openphc.cce.admin;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.openphc.cce.admin.testsupport.FakeKeycloak;
import org.openphc.cce.admin.testsupport.FakeRealm;
import org.openphc.cce.admin.testsupport.TestAccounts;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

/**
 * GET /me. The caller and their roles are people in the in-memory Keycloak fake, reset before every test. (Menus are not asked
 * of this service any more — they are in the login token; docs/architecture-overview.md §9.13.)
 */
@SpringBootTest
@AutoConfigureMockMvc
class MeEndpointIntegrationTest {

  @Autowired private MockMvc mockMvc;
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

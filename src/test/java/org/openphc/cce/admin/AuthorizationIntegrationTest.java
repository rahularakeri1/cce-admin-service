package org.openphc.cce.admin;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.openphc.cce.admin.entity.Role;
import org.openphc.cce.admin.testsupport.FakeKeycloak;
import org.openphc.cce.admin.testsupport.FakeRealm;
import org.openphc.cce.admin.testsupport.TestAccounts;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.JwtRequestPostProcessor;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Service-level authorization (Milestone 7): every /admin/v1/** endpoint but /health needs
 * SUPER_ADMIN, decided on the roles Keycloak holds for the caller. MockMvc bypasses the gateway entirely, so every 403
 * here comes from the service itself.
 */
@SpringBootTest
@AutoConfigureMockMvc
class AuthorizationIntegrationTest {

  private static final List<String> MANAGEMENT_PATHS =
      List.of("/admin/v1/users", "/admin/v1/roles");

  @Autowired private MockMvc mockMvc;
  @Autowired private FakeRealm realm;
  @Autowired private FakeKeycloak keycloak;

  private TestAccounts accounts;

  @BeforeEach
  void setUp() {
    realm.clear();
    keycloak.reset();
    accounts = new TestAccounts(realm);
  }

  @AfterEach
  void cleanUp() {
    realm.clear();
  }

  private FakeRealm.Person track(FakeRealm.Person person) {
    return person;
  }

  private Role newRole() {
    return accounts.consoleRole("TEST_AUTHZ_", "Authz test");
  }

  @Test
  void aRolelessUserIsRefusedEveryEndpoint() throws Exception {
    FakeRealm.Person roleless = track(accounts.activeUser("authz-roleless"));

    for (String path : MANAGEMENT_PATHS) {
      mockMvc
          .perform(get(path).with(TestAccounts.tokenFor(roleless)))
          .andExpect(status().isForbidden())
          .andExpect(jsonPath("$.error.code").value("FORBIDDEN"));
    }
    // There is no profile endpoint any more (the consoles read the token), so no path is open to a user without SUPER_ADMIN.
    for (String gone : List.of("/admin/v1/me", "/admin/v1/me/menus", "/admin/v1/menus")) {
      mockMvc.perform(get(gone).with(TestAccounts.tokenFor(roleless))).andExpect(status().isForbidden());
    }
  }

  @Test
  void writesAreRefusedToo() throws Exception {
    FakeRealm.Person roleless = track(accounts.activeUser("authz-write"));

    mockMvc
        .perform(
            post("/admin/v1/roles")
                .with(TestAccounts.tokenFor(roleless))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"SNEAKY\",\"displayName\":\"x\"}"))
        .andExpect(status().isForbidden());
    mockMvc
        .perform(post("/admin/v1/users").with(TestAccounts.tokenFor(roleless)).contentType(MediaType.APPLICATION_JSON).content("{}"))
        .andExpect(status().isForbidden());
  }

  @Test
  void aUserWithSomeOtherRoleIsRefusedToo() throws Exception {
    Role custom = newRole();
    FakeRealm.Person holder = track(accounts.activeUser("authz-other"));
    accounts.grant(holder, custom.getName());

    mockMvc.perform(get("/admin/v1/users").with(TestAccounts.tokenFor(holder))).andExpect(status().isForbidden());
    mockMvc.perform(get("/admin/v1/roles").with(TestAccounts.tokenFor(holder))).andExpect(status().isForbidden());
  }

  @Test
  void superAdminIsUnchanged() throws Exception {
    FakeRealm.Person admin = track(accounts.superAdmin("authz-admin"));

    for (String path : MANAGEMENT_PATHS) {
      mockMvc.perform(get(path).with(TestAccounts.tokenFor(admin))).andExpect(status().isOk());
    }
  }

  @Test
  void theProfileAndMenuListEndpointsAreGone() throws Exception {
    FakeRealm.Person admin = track(accounts.superAdmin("authz-gone"));

    for (String gone : List.of("/admin/v1/me", "/admin/v1/me/menus", "/admin/v1/menus")) {
      mockMvc.perform(get(gone).with(TestAccounts.tokenFor(admin))).andExpect(status().isNotFound());
    }
  }

  @Test
  void aRoleChangeTakesEffectOnTheVeryNextRequest() throws Exception {
    FakeRealm.Person user = track(accounts.activeUser("authz-change"));
    JwtRequestPostProcessor sameToken = TestAccounts.tokenFor(user); // one token, never refreshed

    mockMvc.perform(get("/admin/v1/users").with(sameToken)).andExpect(status().isForbidden());

    accounts.grant(user, "SUPER_ADMIN");
    mockMvc.perform(get("/admin/v1/users").with(sameToken)).andExpect(status().isOk());

    user.roles.remove("SUPER_ADMIN");
    mockMvc.perform(get("/admin/v1/users").with(sameToken)).andExpect(status().isForbidden());
  }

  @Test
  void theTokensOwnRoleClaimIsNotWhatDecidesAccess() throws Exception {
    FakeRealm.Person roleless = track(accounts.activeUser("authz-claim"));
    JwtRequestPostProcessor claimsSuperAdmin =
        jwt().jwt(b -> b.subject(roleless.keycloakId).claim("email", roleless.getEmail()).claim("realm_access", Map.of("roles", List.of("SUPER_ADMIN"))).claim("auth_time", Instant.now().getEpochSecond()));

    mockMvc.perform(get("/admin/v1/users").with(claimsSuperAdmin)).andExpect(status().isForbidden());
  }

  @Test
  void anInactiveSuperAdminIsRefused() throws Exception {
    FakeRealm.Person inactive = track(accounts.user("authz-inactive", false));
    accounts.grant(inactive, "SUPER_ADMIN");

    mockMvc.perform(get("/admin/v1/users").with(TestAccounts.tokenFor(inactive))).andExpect(status().isForbidden());
  }

  @Test
  void noTokenIsStill401AndHealthStaysOpen() throws Exception {
    mockMvc.perform(get("/admin/v1/users")).andExpect(status().isUnauthorized());
    mockMvc.perform(get("/admin/v1/roles")).andExpect(status().isUnauthorized());
    mockMvc.perform(get("/admin/v1/health")).andExpect(status().isOk());
  }
}

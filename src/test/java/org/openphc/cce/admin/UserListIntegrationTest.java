package org.openphc.cce.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.UUID;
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
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.JwtRequestPostProcessor;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/**
 * GET /users: filters, search, pagination, ordering, over the people in Keycloak (the in-memory fake). Every test person carries
 * a unique facility tag so assertions are isolated from anything else in the realm.
 */
@SpringBootTest
@AutoConfigureMockMvc
class UserListIntegrationTest {

  @Autowired private MockMvc mockMvc;
  @Autowired private FakeRealm realm;
  @Autowired private FakeKeycloak keycloak;

  private TestAccounts accounts;
  private FakeRealm.Person actor;
  private Role roleA;
  private Role roleB;
  private String tag;

  @BeforeEach
  void setUp() {
    realm.clear();
    keycloak.reset();
    accounts = new TestAccounts(realm);
    tag = "TAG" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    actor = accounts.superAdmin("list-actor");
    roleA = newRole("TEST_LIST_A_");
    roleB = newRole("TEST_LIST_B_");
  }

  @AfterEach
  void cleanUp() {
    realm.clear();
  }

  private Role newRole(String prefix) {
    return accounts.consoleRole(prefix, "List test");
  }

  private FakeRealm.Person tagged(String name, boolean enabled, String first, String last, Role... roles) {
    FakeRealm.Person p = new FakeRealm.Person();
    p.username = name + "-" + tag.toLowerCase();
    p.email = p.username + "@example.org";
    p.firstName = first;
    p.lastName = last;
    p.enabled = enabled;
    p.attributes.put("facility_scope", tag);
    realm.add(p);
    for (Role r : roles) {
      accounts.grant(p, r.getName());
    }
    return p;
  }

  private JwtRequestPostProcessor token() {
    return TestAccounts.tokenFor(actor);
  }

  private ResultActions list(String query) throws Exception {
    return mockMvc.perform(get("/admin/v1/users?facilityScope=" + tag + (query.isEmpty() ? "" : "&" + query)).with(token()));
  }

  @Test
  void listsUsersWithTheirRolesAndAPaginationBlock() throws Exception {
    tagged("alice", true, "Alice", "Ng", roleA, roleB);
    tagged("bob", true, "Bob", "Roe");

    list("")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.pagination.total").value(2))
        .andExpect(jsonPath("$.pagination.page").value(0))
        .andExpect(jsonPath("$.pagination.pageSize").value(20))
        .andExpect(jsonPath("$.data.length()").value(2))
        .andExpect(jsonPath("$.data[?(@.firstName=='Alice')].roles.length()").value(org.hamcrest.Matchers.hasItem(2)))
        .andExpect(jsonPath("$.data[?(@.firstName=='Bob')].roles.length()").value(org.hamcrest.Matchers.hasItem(0)))
        .andExpect(jsonPath("$.data[0].password").doesNotExist());
  }

  @Test
  void filtersByStatus() throws Exception {
    tagged("act", true, "A", "One");
    tagged("ina", false, "I", "Two");

    list("status=INACTIVE").andExpect(jsonPath("$.pagination.total").value(1)).andExpect(jsonPath("$.data[0].status").value("INACTIVE"));
    list("status=active").andExpect(jsonPath("$.pagination.total").value(1)); // case-insensitive
  }

  @Test
  void filtersByRole() throws Exception {
    tagged("holds-a", true, "Has", "RoleA", roleA);
    tagged("holds-b", true, "Has", "RoleB", roleB);
    tagged("holds-both", true, "Has", "Both", roleA, roleB);

    list("roleId=" + roleA.getId()).andExpect(jsonPath("$.pagination.total").value(2));
    list("roleId=" + roleB.getId()).andExpect(jsonPath("$.pagination.total").value(2));
    list("roleId=" + UUID.randomUUID()).andExpect(jsonPath("$.pagination.total").value(0));
  }

  @Test
  void searchMatchesUsernameEmailFirstAndLastNameCaseInsensitively() throws Exception {
    tagged("zed", true, "Zoltan", "Kovacs");
    tagged("other", true, "Mary", "Smith");

    list("q=zoltan").andExpect(jsonPath("$.pagination.total").value(1));
    list("q=KOVACS").andExpect(jsonPath("$.pagination.total").value(1));
    list("q=zed-" + tag.toLowerCase()).andExpect(jsonPath("$.pagination.total").value(1)); // username
    list("q=smith").andExpect(jsonPath("$.data[0].lastName").value("Smith"));
    list("q=%25").andExpect(jsonPath("$.pagination.total").value(0)); // a literal %, not a wildcard
    list("q=nomatchhere").andExpect(jsonPath("$.pagination.total").value(0));
  }

  @Test
  void aPersonWithNoNameIsListedAndSearchableByUsernameAndEmail() throws Exception {
    FakeRealm.Person nameless = tagged("nameless", true, null, null); // tagged() also adds the person to the fake realm

    list("q=" + nameless.username.toLowerCase())
        .andExpect(jsonPath("$.pagination.total").value(1))
        .andExpect(jsonPath("$.data[0].firstName").value(org.hamcrest.Matchers.nullValue()))
        .andExpect(jsonPath("$.data[0].lastName").value(org.hamcrest.Matchers.nullValue()));
    list("q=nobody-has-this-name").andExpect(jsonPath("$.pagination.total").value(0)); // a null name never throws
  }

  @Test
  void filtersByFacilityScopeExactlyAndCaseInsensitively() throws Exception {
    tagged("here", true, "Here", "One");
    FakeRealm.Person elsewhere = tagged("there", true, "There", "Two");
    elsewhere.attributes.put("facility_scope", tag + "-other");

    list("").andExpect(jsonPath("$.pagination.total").value(1));
    mockMvc.perform(get("/admin/v1/users?facilityScope=" + tag.toLowerCase()).with(token())).andExpect(jsonPath("$.pagination.total").value(1));
  }

  @Test
  void paginatesOnTheServerNewestFirstWithoutOverlap() throws Exception {
    Instant base = Instant.now().minusSeconds(3600);
    for (int i = 1; i <= 5; i++) {
      tagged("page" + i, true, "P" + i, "User").createdAt = base.plusSeconds(i * 60L); // distinct creation times
    }

    String page0 = list("page=0&pageSize=2").andExpect(jsonPath("$.pagination.total").value(5)).andExpect(jsonPath("$.data.length()").value(2)).andReturn().getResponse().getContentAsString();
    String page2 = list("page=2&pageSize=2").andExpect(jsonPath("$.data.length()").value(1)).andReturn().getResponse().getContentAsString();
    list("page=1&pageSize=2").andExpect(jsonPath("$.data.length()").value(2));
    list("page=3&pageSize=2").andExpect(jsonPath("$.data.length()").value(0));

    assertThat(page0).contains("\"firstName\":\"P5\"").contains("\"firstName\":\"P4\""); // newest first
    assertThat(page2).contains("\"firstName\":\"P1\"");
  }

  @Test
  void rejectsBadPagingAndStatusParametersWith400() throws Exception {
    list("page=-1").andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
    list("pageSize=0").andExpect(status().isBadRequest());
    list("pageSize=101").andExpect(status().isBadRequest());
    list("status=bogus").andExpect(status().isBadRequest());
    list("roleId=not-a-uuid").andExpect(status().isBadRequest());
  }

  @Test
  void rolesTheConsoleDoesNotManageAreNotListed() throws Exception {
    FakeRealm.Person p = tagged("foreign", true, "For", "Eign", roleA);
    accounts.grant(p, "default-roles-cce"); // Keycloak's own built-in, not a console role

    list("q=foreign").andExpect(jsonPath("$.data[0].roles.length()").value(1)).andExpect(jsonPath("$.data[0].roles[0]").value(roleA.getName()));
  }

  @Test
  void aPersonInvitedButNotYetSetUpShowsNeedsAttention() throws Exception {
    FakeRealm.Person invited = tagged("invited", true, "Inv", "Ited");
    invited.emailVerified = false;
    invited.passwordCreatedAt = null; // has not chosen a password yet
    invited.attributes.put("cce_invite_sent_at", Instant.now().toString());
    tagged("fine", true, "Fine", "Person");

    list("q=invited").andExpect(jsonPath("$.data[0].attention").value("INVITE_PENDING"));
    list("q=fine").andExpect(jsonPath("$.data[0].attention").doesNotExist());
  }

  @Test
  void filtersByAttentionBeforePaging() throws Exception {
    for (int i = 0; i < 3; i++) {
      FakeRealm.Person p = tagged("waiting" + i, true, "Wait", "Ing" + i);
      p.emailVerified = false;
      p.passwordCreatedAt = null;
      p.createdAt = Instant.now().minusSeconds(60L * i);
    }
    FakeRealm.Person expired = tagged("expired", true, "Ex", "Pired");
    expired.emailVerified = false;
    expired.passwordCreatedAt = null;
    expired.createdAt = Instant.now().minus(java.time.Duration.ofDays(30));
    FakeRealm.Person disabled = tagged("disabled", false, "Dis", "Abled"); // never flagged
    disabled.emailVerified = false;
    disabled.passwordCreatedAt = null;
    tagged("fine", true, "Fine", "Person");

    list("attention=INVITE_PENDING&pageSize=2")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.pagination.total").value(3))
        .andExpect(jsonPath("$.data.length()").value(2))
        .andExpect(jsonPath("$.data[0].username").value("waiting0-" + tag.toLowerCase()))
        .andExpect(jsonPath("$.data[0].attention").value("INVITE_PENDING"));
    list("attention=invite_expired") // case does not matter
        .andExpect(jsonPath("$.pagination.total").value(1))
        .andExpect(jsonPath("$.data[0].username").value("expired-" + tag.toLowerCase()));
    list("attention=RESET_PENDING").andExpect(jsonPath("$.pagination.total").value(0));
    list("attention=INVITE_PENDING&q=waiting1").andExpect(jsonPath("$.pagination.total").value(1));
  }

  @Test
  void rejectsAnUnknownAttentionWith400() throws Exception {
    list("attention=LOCKED")
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
  }

  @Test
  void requiresAToken() throws Exception {
    mockMvc.perform(get("/admin/v1/users")).andExpect(status().isUnauthorized());
  }
}

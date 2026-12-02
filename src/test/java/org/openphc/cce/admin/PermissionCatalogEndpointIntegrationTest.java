package org.openphc.cce.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.openphc.cce.admin.entity.Role;
import org.openphc.cce.admin.repository.AdminAuditLogRepository;
import org.openphc.cce.admin.repository.ApiPermissionRepository;
import org.openphc.cce.admin.service.PermissionCatalog;
import org.openphc.cce.admin.testsupport.FakeKeycloak;
import org.openphc.cce.admin.testsupport.FakeRealm;
import org.openphc.cce.admin.testsupport.TestAccounts;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

/**
 * GET /permission-catalog (docs/api-reference.md): SUPER_ADMIN only, the fixed list as data — and that what it suggests can really
 * be saved through the role permissions endpoint. Keycloak is the in-memory fake.
 */
@SpringBootTest
@AutoConfigureMockMvc
class PermissionCatalogEndpointIntegrationTest {

  @Autowired private MockMvc mockMvc;
  @Autowired private FakeRealm realm;
  @Autowired private FakeKeycloak keycloak;
  @Autowired private ApiPermissionRepository permissionRepository;
  @Autowired private AdminAuditLogRepository auditLogRepository;

  private TestAccounts accounts;
  private FakeRealm.Person actor;
  private final java.util.ArrayList<String> roleNames = new java.util.ArrayList<>();

  @BeforeEach
  void setUp() {
    realm.clear();
    keycloak.reset();
    accounts = new TestAccounts(realm);
    actor = accounts.superAdmin("catalog-actor");
  }

  @AfterEach
  void cleanUp() {
    roleNames.forEach(permissionRepository::deleteAllByPermissionName);
    auditLogRepository.deleteAllByActorId(actor.getId());
    realm.clear();
  }

  @Test
  void superAdminGetsTheWholeListInOrderWithItsRows() throws Exception {
    mockMvc
        .perform(get("/admin/v1/permission-catalog").with(TestAccounts.tokenFor(actor)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.length()").value(PermissionCatalog.all().size()))
        .andExpect(jsonPath("$.data[0].key").value("dashboard"))
        .andExpect(jsonPath("$.data[0].group").value("INSIGHTS"))
        .andExpect(jsonPath("$.data[0].menuKey").value("dashboard"))
        .andExpect(jsonPath("$.data[0].rows.length()").value(3))
        .andExpect(jsonPath("$.data[0].rows[0].httpMethod").value("GET"))
        .andExpect(jsonPath("$.data[0].rows[0].uriPattern").value("/v1/insights/dashboard/**"))
        .andExpect(jsonPath("$.data[7].key").value("practitioners"))
        .andExpect(jsonPath("$.data[7].menuKey").doesNotExist())
        .andExpect(jsonPath("$.data[10].key").value("admin-protocols"))
        .andExpect(jsonPath("$.data[10].group").value("ADMIN"));
  }

  @Test
  void anyoneWhoIsNotSuperAdminIsRefusedAndNoTokenIs401() throws Exception {
    FakeRealm.Person roleless = accounts.activeUser("catalog-roleless");
    Role custom = accounts.consoleRole("TEST_CATALOG_", "Catalog test");
    FakeRealm.Person holder = accounts.activeUser("catalog-holder");
    accounts.grant(holder, custom.getName());

    mockMvc.perform(get("/admin/v1/permission-catalog").with(TestAccounts.tokenFor(roleless))).andExpect(status().isForbidden());
    mockMvc.perform(get("/admin/v1/permission-catalog").with(TestAccounts.tokenFor(holder))).andExpect(status().isForbidden());
    mockMvc.perform(get("/admin/v1/permission-catalog")).andExpect(status().isUnauthorized());
  }

  @Test
  void theListIsReadOnly() throws Exception {
    mockMvc
        .perform(put("/admin/v1/permission-catalog").with(TestAccounts.tokenFor(actor)).contentType(MediaType.APPLICATION_JSON).content("[]"))
        .andExpect(status().is4xxClientError());
  }

  @Test
  void everyEntrysRowsCanBeSavedAsARolesPermissions() throws Exception {
    for (PermissionCatalog.Entry e : PermissionCatalog.all()) {
      Role role = accounts.consoleRole("TEST_CATALOG_", "Catalog " + e.key());
      roleNames.add(role.getName());
      String rows =
          String.join(
              ",",
              e.rows().stream()
                  .map(r -> "{\"httpMethod\":\"" + r.httpMethod() + "\",\"uriPattern\":\"" + r.uriPattern() + "\",\"description\":\""
                      + r.description() + "\",\"category\":\"" + r.category() + "\"}")
                  .toList());

      mockMvc
          .perform(
              put("/admin/v1/roles/" + role.getId() + "/permissions")
                  .with(TestAccounts.tokenFor(actor))
                  .contentType(MediaType.APPLICATION_JSON)
                  .content("{\"permissions\":[" + rows + "]}"))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.data.permissions.length()").value(e.rows().size()));

      assertThat(permissionRepository.findAllByPermissionName(role.getName())).hasSize(e.rows().size());
    }
  }

  @Test
  void noEntryOffersAnythingUnderTheAdminManagementApi() throws Exception {
    List<String> all =
        PermissionCatalog.all().stream().flatMap(e -> e.rows().stream()).map(PermissionCatalog.Row::uriPattern).distinct().toList();

    assertThat(all).doesNotContain("/admin/v1/**", "/admin/v1/users/**", "/admin/v1/roles/**", "/admin/v1/menus/**");
  }
}

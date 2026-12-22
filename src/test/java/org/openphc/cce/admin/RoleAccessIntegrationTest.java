package org.openphc.cce.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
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
import org.openphc.cce.admin.entity.ApiPermission;
import org.openphc.cce.admin.exception.KeycloakErrorException;
import org.openphc.cce.admin.repository.AdminAuditLogRepository;
import org.openphc.cce.admin.repository.ApiPermissionRepository;
import org.openphc.cce.admin.service.AccessRepair;
import org.openphc.cce.admin.service.RoleBootstrap;
import org.openphc.cce.admin.service.RoleDirectory;
import org.openphc.cce.admin.service.ScreenCatalog;
import org.openphc.cce.admin.testsupport.FakeRealm;
import org.openphc.cce.admin.testsupport.TestAccounts;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.JwtRequestPostProcessor;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/** A role's access as screens: one save writes the menus, the data rows and the audit row together (docs Flow 9). */
@SpringBootTest
@AutoConfigureMockMvc
class RoleAccessIntegrationTest {

  @Autowired private MockMvc mockMvc;
  @Autowired private RoleDirectory roleDirectory;
  @Autowired private ApiPermissionRepository permissionRepository;
  @Autowired private AdminAuditLogRepository auditLogRepository;
  @Autowired private FakeRealm realm;
  @Autowired private RoleBootstrap roleBootstrap;
  @Autowired private AccessRepair accessRepair;
  @MockitoSpyBean private KeycloakGateway keycloak;

  private FakeRealm.Person actor;
  private final List<String> roleNames = new ArrayList<>();

  @BeforeEach
  void setUp() {
    reset(keycloak);
    realm.clear();
    roleBootstrap.run();
    actor = new TestAccounts(realm).superAdmin("access-test-actor");
  }

  @AfterEach
  void cleanUp() {
    roleNames.forEach(permissionRepository::deleteAllByPermissionName);
    auditLogRepository.deleteAllByActorId(actor.getId());
    realm.clear();
  }

  private JwtRequestPostProcessor token() {
    return TestAccounts.tokenFor(actor);
  }

  private UUID createRole() throws Exception {
    String name = "TEST_ACC_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10).toUpperCase();
    roleNames.add(name);
    String body =
        mockMvc
            .perform(post("/admin/v1/roles").with(token()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"" + name + "\",\"displayName\":\"Access test\"}"))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString();
    return UUID.fromString(JsonPath.read(body, "$.data.id"));
  }

  private String nameOf(UUID id) {
    return roleDirectory.findById(id).orElseThrow().getName();
  }

  private static String json(List<String> keys) {
    return String.join(",", keys.stream().map(k -> "\"" + k + "\"").toList());
  }

  private ResultActions putAccess(UUID id, List<String> keys, String removeRulesJson) throws Exception {
    String body = "{\"screenKeys\":[" + json(keys) + "]" + (removeRulesJson == null ? "" : ",\"removeRules\":" + removeRulesJson) + "}";
    return mockMvc.perform(put("/admin/v1/roles/" + id + "/access").with(token()).contentType(MediaType.APPLICATION_JSON).content(body));
  }

  private ResultActions putAccess(UUID id, List<String> keys) throws Exception {
    return putAccess(id, keys, null);
  }

  private ResultActions getAccess(UUID id) throws Exception {
    return mockMvc.perform(get("/admin/v1/roles/" + id + "/access").with(token()));
  }

  private List<ApiPermission> rows(UUID id) {
    return permissionRepository.findAllByPermissionName(nameOf(id));
  }

  private ApiPermission addRow(UUID id, String method, String uri, String category) {
    ApiPermission p = new ApiPermission();
    p.setPermissionName(nameOf(id));
    p.setHttpMethod(method);
    p.setUriPattern(uri);
    p.setResourceCategory(category);
    return permissionRepository.save(p);
  }

  private long audits() {
    return auditLogRepository.findAll().stream()
        .filter(r -> "ROLE_ACCESS_UPDATED".equals(r.getAction()) && actor.getId().equals(r.getActorId()))
        .count();
  }

  private boolean has(UUID id, String method, String uri) {
    return rows(id).stream().anyMatch(r -> r.getHttpMethod().equals(method) && r.getUriPattern().equals(uri));
  }

  @Test
  void aSaveWritesTheGeneratedRowsAndTheGroupAttributesInOneGo() throws Exception {
    UUID id = createRole();

    putAccess(id, List.of("dashboard", "practitioners", "admin-protocols:upload", "admin-protocols"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.screenKeys").value(contains("dashboard", "practitioners", "admin-protocols", "admin-protocols:view", "admin-protocols:upload")))
        .andExpect(jsonPath("$.data.otherRules.length()").value(0))
        .andExpect(jsonPath("$.data.incomplete.length()").value(0))
        .andExpect(jsonPath("$.data.outOfStep").value(false));

    assertThat(has(id, "GET", "/v1/insights/dashboard/overview")).isTrue();
    assertThat(has(id, "GET", "/v1/insights/lookups/districts")).isTrue();
    assertThat(has(id, "GET", "/v1/insights/practitioners/ranking")).isTrue();
    assertThat(has(id, "POST", "/v1/protocol/protocol-definitions")).isTrue();
    assertThat(has(id, "GET", "/v1/protocol/protocol-definitions/*")).isTrue();
    assertThat(rows(id)).allMatch(r -> r.getResourceCategory().startsWith("screen:"));
    assertThat(rows(id)).filteredOn(r -> r.getUriPattern().endsWith("lookups/districts")).singleElement()
        .satisfies(r -> assertThat(r.getResourceCategory()).isEqualTo("screen:dashboard"));
    FakeRealm.Group g = realm.group(nameOf(id));
    assertThat(g.values.get("cce_insights_menus")).containsExactly("dashboard");
    assertThat(g.values.get("cce_admin_menus")).containsExactly("admin-protocols", "admin-protocols:view", "admin-protocols:upload");
    assertThat(g.values.get("cce_data_screens")).containsExactly("practitioners");
    assertThat(audits()).isEqualTo(1);
    getAccess(id).andExpect(status().isOk()).andExpect(jsonPath("$.data.screenKeys.length()").value(5));
  }

  @Test
  void otherRulesAreKeptAndOnlyAnOtherRuleCanBeRemoved() throws Exception {
    UUID id = createRole();
    addRow(id, "GET", "/v1/insights/facilities/**", null);
    addRow(id, "POST", "/v1/other/thing", "misc");

    putAccess(id, List.of("dashboard"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.otherRules.length()").value(2));

    // naming a generated row does nothing; naming an other rule removes it
    putAccess(id, List.of("dashboard"),
            "[{\"httpMethod\":\"GET\",\"uriPattern\":\"/v1/insights/dashboard/overview\"},{\"httpMethod\":\"POST\",\"uriPattern\":\"/v1/other/thing\"}]")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.otherRules.length()").value(1))
        .andExpect(jsonPath("$.data.otherRules[0].uriPattern").value("/v1/insights/facilities/**"));
    assertThat(has(id, "GET", "/v1/insights/dashboard/overview")).isTrue();
    assertThat(has(id, "POST", "/v1/other/thing")).isFalse();
  }

  @Test
  void aTypedRowEqualToANeededRowIsAdopted() throws Exception {
    UUID id = createRole();
    ApiPermission typed = addRow(id, "GET", "/v1/insights/dashboard/overview", "typed");

    putAccess(id, List.of("dashboard")).andExpect(status().isOk()).andExpect(jsonPath("$.data.otherRules.length()").value(0));

    ApiPermission after = permissionRepository.findById(typed.getId()).orElseThrow();
    assertThat(after.getResourceCategory()).isEqualTo("screen:dashboard");
    assertThat(rows(id).stream().filter(r -> r.getUriPattern().equals("/v1/insights/dashboard/overview"))).hasSize(1);
  }

  @Test
  void aTypedRuleThatCoversAScreenIsNotReportedAsIncomplete() throws Exception {
    UUID id = createRole();
    mockMvc.perform(put("/admin/v1/roles/" + id + "/menus").with(token()).contentType(MediaType.APPLICATION_JSON)
        .content("{\"menuKeys\":[\"admin-protocols\"]}")).andExpect(status().isOk());
    addRow(id, "GET", "/v1/protocol/protocol-definitions/**", null); // covers the list and the detail rows

    getAccess(id)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.screenKeys").value(contains("admin-protocols")))
        .andExpect(jsonPath("$.data.incomplete.length()").value(0));
  }

  @Test
  void aTypedRuleThatCoversOnlyPartOfAScreenIsStillIncomplete() throws Exception {
    UUID id = createRole();
    mockMvc.perform(put("/admin/v1/roles/" + id + "/menus").with(token()).contentType(MediaType.APPLICATION_JSON)
        .content("{\"menuKeys\":[\"events\"]}")).andExpect(status().isOk());
    addRow(id, "GET", "/v1/insights/events/**", null); // the events data, but not the header filters (districts, facilities)

    getAccess(id).andExpect(jsonPath("$.data.incomplete").value(contains("events")));
  }

  @Test
  void aLegacyRoleWithMenusButNoRowsListsThemAsIncompleteAndIsNotOutOfStep() throws Exception {
    UUID id = createRole();
    mockMvc.perform(put("/admin/v1/roles/" + id + "/menus").with(token()).contentType(MediaType.APPLICATION_JSON)
        .content("{\"menuKeys\":[\"dashboard\",\"events\"]}")).andExpect(status().isOk());

    getAccess(id)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.screenKeys").value(contains("dashboard", "events")))
        .andExpect(jsonPath("$.data.incomplete").value(contains("dashboard", "events")))
        .andExpect(jsonPath("$.data.outOfStep").value(false));
    assertThat(rows(id)).isEmpty();
  }

  @Test
  void aStaleGeneratedRowMakesTheRoleOutOfStepAndASaveRepairsIt() throws Exception {
    UUID id = createRole();
    putAccess(id, List.of("dashboard")).andExpect(status().isOk());
    addRow(id, "GET", "/v1/insights/gone/away", "screen:dashboard");

    getAccess(id).andExpect(jsonPath("$.data.outOfStep").value(true));
    mockMvc.perform(get("/admin/v1/roles/" + id).with(token())).andExpect(jsonPath("$.data.outOfStep").value(true));
    mockMvc.perform(get("/admin/v1/roles").with(token()))
        .andExpect(jsonPath("$.data[?(@.name=='" + nameOf(id) + "')].outOfStep").value(contains(true)))
        .andExpect(jsonPath("$.data[?(@.name=='SUPER_ADMIN')].outOfStep").value(contains(false)));

    putAccess(id, List.of("dashboard")).andExpect(jsonPath("$.data.outOfStep").value(false));
    assertThat(has(id, "GET", "/v1/insights/gone/away")).isFalse();
  }

  @Test
  void aKeycloakFailureIs502AndLeavesNoRowAndNoAuditChange() throws Exception {
    UUID id = createRole();
    putAccess(id, List.of("dashboard")).andExpect(status().isOk());
    int rowsBefore = rows(id).size();
    long auditsBefore = audits();
    doThrow(new KeycloakErrorException("keycloak down")).when(keycloak).setGroupAttributeValues(anyString(), any());

    putAccess(id, List.of("dashboard", "events", "admin-protocols")).andExpect(status().isBadGateway())
        .andExpect(jsonPath("$.error.code").value("KEYCLOAK_ERROR"));

    reset(keycloak);
    assertThat(rows(id)).hasSize(rowsBefore);
    assertThat(has(id, "GET", "/v1/insights/events/summary")).isFalse();
    assertThat(audits()).isEqualTo(auditsBefore);
    assertThat(realm.group(nameOf(id)).values.get("cce_insights_menus")).containsExactly("dashboard");
  }

  @Test
  void aSystemRoleHoldsEveryScreenAndRefusesASave() throws Exception {
    UUID superAdmin = roleDirectory.findByName("SUPER_ADMIN").orElseThrow().getId();

    getAccess(superAdmin)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.screenKeys.length()").value(ScreenCatalog.allKeys().size()))
        .andExpect(jsonPath("$.data.otherRules.length()").value(0))
        .andExpect(jsonPath("$.data.incomplete.length()").value(0))
        .andExpect(jsonPath("$.data.outOfStep").value(false));
    putAccess(superAdmin, List.of("dashboard")).andExpect(status().isConflict())
        .andExpect(jsonPath("$.error.code").value("SYSTEM_ROLE_IMMUTABLE"));
  }

  @Test
  void anActionWithoutItsScreenIs400() throws Exception {
    UUID id = createRole();
    putAccess(id, List.of("admin-protocols:upload")).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
    assertThat(rows(id)).isEmpty();
  }

  @Test
  void theManagementTabsAreSuperAdminOnly() throws Exception {
    UUID id = createRole();
    putAccess(id, List.of("admin-users")).andExpect(status().isConflict())
        .andExpect(jsonPath("$.error.code").value("ADMIN_MENU_SUPER_ADMIN_ONLY"));
    putAccess(id, List.of("admin-roles", "dashboard")).andExpect(status().isConflict())
        .andExpect(jsonPath("$.error.code").value("ADMIN_MENU_SUPER_ADMIN_ONLY"));
  }

  @Test
  void anUnknownScreenIs404AndAMissingListIs400() throws Exception {
    UUID id = createRole();
    putAccess(id, List.of("dashboard", "nope")).andExpect(status().isNotFound())
        .andExpect(jsonPath("$.error.code").value("SCREEN_NOT_FOUND"));
    mockMvc.perform(put("/admin/v1/roles/" + id + "/access").with(token()).contentType(MediaType.APPLICATION_JSON).content("{}"))
        .andExpect(status().isBadRequest());
    mockMvc.perform(get("/admin/v1/roles/" + UUID.randomUUID() + "/access").with(token())).andExpect(status().isNotFound())
        .andExpect(jsonPath("$.error.code").value("ROLE_NOT_FOUND"));
  }

  @Test
  void anEmptySetWithNoRulesWhileUsersHoldTheRoleIs409ButAnotherRuleKeepsItValid() throws Exception {
    UUID id = createRole();
    putAccess(id, List.of("dashboard")).andExpect(status().isOk());
    new TestAccounts(realm).grant(new TestAccounts(realm).activeUser("access-holder"), nameOf(id));

    putAccess(id, List.of()).andExpect(status().isConflict()).andExpect(jsonPath("$.error.code").value("ROLE_IN_USE"));
    assertThat(rows(id)).isNotEmpty();

    addRow(id, "GET", "/v1/other/**", null);
    putAccess(id, List.of()).andExpect(status().isOk()).andExpect(jsonPath("$.data.otherRules.length()").value(1));
    assertThat(rows(id)).hasSize(1);
  }

  @Test
  void aSecondIdenticalSaveChangesNoRowButStillWritesAnAuditRow() throws Exception {
    UUID id = createRole();
    putAccess(id, List.of("dashboard", "facilities")).andExpect(status().isOk());
    List<Long> ids = rows(id).stream().map(ApiPermission::getId).sorted().toList();

    putAccess(id, List.of("dashboard", "facilities")).andExpect(status().isOk());

    assertThat(rows(id).stream().map(ApiPermission::getId).sorted().toList()).isEqualTo(ids);
    assertThat(audits()).isEqualTo(2);
  }

  @Test
  void theMenusEndpointKeepsActionKeysAndDataScreens() throws Exception {
    UUID id = createRole();
    putAccess(id, List.of("dashboard", "practitioners", "admin-protocols", "admin-protocols:retire")).andExpect(status().isOk());

    mockMvc.perform(put("/admin/v1/roles/" + id + "/menus").with(token()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"menuKeys\":[\"events\",\"admin-protocols\"]}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.menuKeys").value(contains("events", "admin-protocols")));

    FakeRealm.Group g = realm.group(nameOf(id));
    assertThat(g.values.get("cce_insights_menus")).containsExactly("events");
    assertThat(g.values.get("cce_admin_menus")).containsExactly("admin-protocols", "admin-protocols:view", "admin-protocols:retire");
    assertThat(g.values.get("cce_data_screens")).containsExactly("practitioners");
    mockMvc.perform(get("/admin/v1/roles/" + id).with(token())).andExpect(jsonPath("$.data.menuKeys").value(contains("events", "admin-protocols")));

    // dropping the Protocols menu drops its actions, never the data screens
    mockMvc.perform(put("/admin/v1/roles/" + id + "/menus").with(token()).contentType(MediaType.APPLICATION_JSON)
        .content("{\"menuKeys\":[\"events\"]}")).andExpect(status().isOk());
    assertThat(realm.group(nameOf(id)).values.get("cce_admin_menus")).isNull();
    assertThat(realm.group(nameOf(id)).values.get("cce_data_screens")).containsExactly("practitioners");
  }

  @Test
  void theStartupRepairRewritesAManagedOutOfStepRoleAndLeavesALegacyRoleAlone() throws Exception {
    UUID managed = createRole();
    putAccess(managed, List.of("dashboard")).andExpect(status().isOk());
    ApiPermission stale = addRow(managed, "GET", "/v1/insights/old/path", "screen:dashboard");
    permissionRepository.delete(
        rows(managed).stream().filter(r -> r.getUriPattern().equals("/v1/insights/dashboard/overview")).findFirst().orElseThrow());

    UUID legacy = createRole();
    mockMvc.perform(put("/admin/v1/roles/" + legacy + "/menus").with(token()).contentType(MediaType.APPLICATION_JSON)
        .content("{\"menuKeys\":[\"dashboard\"]}")).andExpect(status().isOk());
    addRow(legacy, "GET", "/v1/insights/**", null);
    long auditsBefore = audits();

    List<String> fixed = accessRepair.run();

    assertThat(fixed).contains(nameOf(managed)).doesNotContain(nameOf(legacy));
    assertThat(permissionRepository.findById(stale.getId())).isEmpty();
    assertThat(has(managed, "GET", "/v1/insights/dashboard/overview")).isTrue();
    getAccess(managed).andExpect(jsonPath("$.data.outOfStep").value(false));
    assertThat(rows(legacy)).hasSize(1);
    assertThat(audits()).isEqualTo(auditsBefore);
  }

  @Test
  void superAdminGetsEveryScreenAtBootstrap() {
    realm.group("SUPER_ADMIN").values.clear();

    roleBootstrap.run();

    FakeRealm.Group g = realm.group("SUPER_ADMIN");
    assertThat(g.values.get("cce_insights_menus")).hasSize(7);
    assertThat(g.values.get("cce_admin_menus"))
        .containsExactly("admin-users", "admin-roles", "admin-protocols", "admin-protocols:view", "admin-protocols:upload",
            "admin-protocols:retire", "admin-protocols:reindex");
    assertThat(g.values.get("cce_data_screens")).containsExactly("practitioners", "intelligence", "exports");
  }
}

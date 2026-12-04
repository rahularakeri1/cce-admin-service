package org.openphc.cce.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.openphc.cce.admin.config.KeycloakProperties;
import org.openphc.cce.admin.entity.Role;
import org.openphc.cce.admin.exception.SyncFailedException;
import org.openphc.cce.admin.repository.AdminAuditLogRepository;
import org.openphc.cce.admin.service.Attention;
import org.openphc.cce.admin.service.MenuCatalog;
import org.openphc.cce.admin.testsupport.FakeKeycloak;
import org.openphc.cce.admin.testsupport.FakeRealm;
import org.openphc.cce.admin.testsupport.TestAccounts;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/**
 * GET /admin/v1/dashboard (docs/api-reference.md § Home dashboard): the counts over the fake Keycloak, the console-rule check over
 * api_permissions, the realm checks, the audit rows, the partial answers and who may call it.
 */
@SpringBootTest
@AutoConfigureMockMvc
class DashboardEndpointIntegrationTest {

  @Autowired private MockMvc mockMvc;
  @Autowired private FakeRealm realm;
  @Autowired private FakeKeycloak keycloak;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private KeycloakProperties properties;
  @SpyBean private AdminAuditLogRepository auditLog; // the real repository, made to fail in one test

  private TestAccounts accounts;
  private FakeRealm.Person actor;
  private final List<String> permissionNames = new ArrayList<>();
  private final List<UUID> auditIds = new ArrayList<>();

  @BeforeEach
  void setUp() {
    realm.clear();
    keycloak.reset();
    accounts = new TestAccounts(realm);
    actor = accounts.superAdmin("dash-actor");
  }

  @AfterEach
  void cleanUp() {
    for (String name : permissionNames) {
      jdbc.update("DELETE FROM api_permissions WHERE permission_name = ?", name);
    }
    for (UUID id : auditIds) {
      jdbc.update("DELETE FROM admin_audit_log WHERE id = ?", id);
    }
    realm.clear();
    keycloak.reset();
  }

  private ResultActions dashboard() throws Exception {
    return mockMvc.perform(get("/admin/v1/dashboard").with(TestAccounts.tokenFor(actor)));
  }

  private String adminClient() {
    return properties.menuClientId(MenuCatalog.CONSOLE_ADMIN);
  }

  /** A console role holding the given admin console tab (by menu key). */
  private Role roleWithTab(String prefix, String tabKey) {
    Role r = accounts.consoleRole(prefix, "Dashboard test");
    realm.addClientRole(adminClient(), "menu-" + tabKey);
    realm.addComposite(r.getName(), adminClient(), "menu-" + tabKey);
    return r;
  }

  private void rule(String roleName, String method, String uriPattern) {
    jdbc.update(
        "INSERT INTO api_permissions (permission_name, http_method, uri_pattern) VALUES (?, ?, ?)", roleName, method, uriPattern);
    permissionNames.add(roleName);
  }

  /** An audit row created at the database's clock now, or {@code ageDays} ago; each later call is newer. */
  private UUID auditRow(String action, String entityType, String entityId, String before, String after, int ageDays) {
    UUID id = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO admin_audit_log (id, actor_id, actor_username, action, entity_type, entity_id, before, after, created_at)"
            + " VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, clock_timestamp() - make_interval(days => ?))",
        id,
        UUID.fromString(actor.keycloakId),
        actor.username,
        action,
        entityType,
        entityId,
        before,
        after,
        ageDays);
    auditIds.add(id);
    return id;
  }

  private long failuresInTheLast30Days() {
    Long n =
        jdbc.queryForObject(
            "SELECT count(*) FROM admin_audit_log WHERE action IN ('USER_PROVISIONING_FAILED', 'USER_SYNC_FAILED')"
                + " AND created_at > now() - interval '30 days'",
            Long.class);
    return n == null ? 0 : n;
  }

  @Test
  void countsPeopleAndTheirAttentionStatesOverEveryoneInKeycloak() throws Exception {
    FakeRealm.Person invited = accounts.activeUser("dash-invited");
    invited.emailVerified = false;
    invited.passwordCreatedAt = null;
    FakeRealm.Person expired = accounts.activeUser("dash-expired");
    expired.emailVerified = false;
    expired.passwordCreatedAt = null;
    expired.createdAt = Instant.now().minus(Duration.ofDays(30));
    FakeRealm.Person unverified = accounts.activeUser("dash-unverified");
    unverified.emailVerified = false;
    FakeRealm.Person disabled = accounts.user("dash-disabled", false);
    disabled.emailVerified = false;
    disabled.passwordCreatedAt = null; // would be INVITE_PENDING if enabled: never counted

    dashboard()
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.generatedAt").isNotEmpty())
        .andExpect(jsonPath("$.data.people.total").value(5))
        .andExpect(jsonPath("$.data.people.active").value(4))
        .andExpect(jsonPath("$.data.people.inactive").value(1))
        .andExpect(jsonPath("$.data.people.attention.INVITE_PENDING").value(1))
        .andExpect(jsonPath("$.data.people.attention.INVITE_EXPIRED").value(1))
        .andExpect(jsonPath("$.data.people.attention.RESET_PENDING").value(0))
        .andExpect(jsonPath("$.data.people.attention.EMAIL_UNVERIFIED").value(1))
        .andExpect(jsonPath("$.data.people.capped").value(false));
  }

  @Test
  void attentionHasAllFourKeysEvenWhenNobodyNeedsIt() throws Exception {
    ResultActions r = dashboard().andExpect(status().isOk());
    for (Attention a : Attention.values()) {
      r.andExpect(jsonPath("$.data.people.attention." + a.name()).value(0));
    }
  }

  @Test
  void saysTheCountsAreCappedWhenKeycloakReturnsItsReadLimit() throws Exception {
    for (int i = 0; i < 1000; i++) { // with the actor that is 1001; Keycloak (and the fake) return 1000
      accounts.activeUser("dash-many" + i);
    }
    dashboard().andExpect(jsonPath("$.data.people.total").value(1000)).andExpect(jsonPath("$.data.people.capped").value(true));
  }

  @Test
  void listsConsoleRolesNobodyHoldsSortedByName() throws Exception {
    Role held = accounts.consoleRole("TEST_DASH_HELD_", "Held");
    Role emptyB = accounts.consoleRole("TEST_DASH_EMPTY_B_", "Empty B");
    Role emptyA = accounts.consoleRole("TEST_DASH_EMPTY_A_", "Empty A");
    accounts.grant(accounts.activeUser("dash-holder"), held.getName());
    realm.addRole("offline_access"); // a Keycloak role, not a console role: never counted

    dashboard()
        .andExpect(jsonPath("$.data.roles.total").value(4)) // SUPER_ADMIN + the three above
        .andExpect(jsonPath("$.data.roles.withoutMembers[*].name").value(contains(emptyA.getName(), emptyB.getName())))
        .andExpect(jsonPath("$.data.roles.withoutMembers[0].id").value(emptyA.getId().toString()))
        .andExpect(jsonPath("$.data.roles.withoutMembers[0].displayName").value("Empty A"));
  }

  @Test
  void flagsRolesWithAnAdminTabButNoGatewayRuleForTheConsolesFirstCall() throws Exception {
    Role noRule = roleWithTab("TEST_DASH_A_NORULE_", "admin-protocols");
    Role wrongRules = roleWithTab("TEST_DASH_B_WRONG_", "admin-protocols");
    rule(wrongRules.getName(), "POST", "/admin/v1/**"); // wrong method
    rule(wrongRules.getName(), "GET", "/admin/v1/users/**"); // does not cover /me
    rule(wrongRules.getName(), "GET", "/protocol/v1/**");
    Role allAdmin = roleWithTab("TEST_DASH_C_ALL_", "admin-protocols");
    rule(allAdmin.getName(), "get", "/admin/v1/**"); // the gateway compares methods ignoring case
    Role oneSegment = roleWithTab("TEST_DASH_D_ONE_", "admin-protocols");
    rule(oneSegment.getName(), "GET", "/admin/v1/*"); // * is one segment: covers /admin/v1/me
    Role exact = roleWithTab("TEST_DASH_E_EXACT_", "admin-protocols");
    rule(exact.getName(), "GET", "/admin/v1/me");
    Role insightsOnly = accounts.consoleRole("TEST_DASH_F_INSIGHTS_", "Insights only");
    realm.addClientRole(properties.menuClientId(MenuCatalog.CONSOLE_INSIGHTS), "menu-dashboard");
    realm.addComposite(insightsOnly.getName(), properties.menuClientId(MenuCatalog.CONSOLE_INSIGHTS), "menu-dashboard");

    dashboard()
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.roles.missingConsoleRule[*].name").value(contains(noRule.getName(), wrongRules.getName())))
        .andExpect(jsonPath("$.data.roles.missingConsoleRule[0].displayName").value("Dashboard test"));
  }

  @Test
  void reportsTheRealmSettingsAndUnknownWhenTheyCannotBeRead() throws Exception {
    dashboard()
        .andExpect(jsonPath("$.data.checks.database").value("UP"))
        .andExpect(jsonPath("$.data.checks.email").value("SET"))
        .andExpect(jsonPath("$.data.checks.bruteForceProtection").value("ON"));

    realm.emailConfigured = false;
    realm.bruteForceProtected = false;
    dashboard()
        .andExpect(jsonPath("$.data.checks.email").value("NOT_SET"))
        .andExpect(jsonPath("$.data.checks.bruteForceProtection").value("OFF"));

    keycloak.failOn("realmSettings", new SyncFailedException("403 Forbidden"));
    dashboard()
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.checks.database").value("UP"))
        .andExpect(jsonPath("$.data.checks.email").value("UNKNOWN"))
        .andExpect(jsonPath("$.data.checks.bruteForceProtection").value("UNKNOWN"));
  }

  @Test
  void showsTheLatestChangesWithAReadableNameNewestFirst() throws Exception {
    FakeRealm.Person renamed = accounts.activeUser("dash-current");
    Role role = accounts.consoleRole("TEST_DASH_ROLE_", "Role");
    for (int i = 0; i < 6; i++) { // so there are more than 10 rows, whatever ran before
      auditRow("FILLER", "OTHER", "x", null, null, 0);
    }
    auditRow("ROLE_DELETED", "ROLE", UUID.randomUUID().toString(), "{\"name\":\"GONE_ROLE\"}", null, 0);
    auditRow("ROLE_UPDATED", "ROLE", role.getId().toString(), "{\"name\":\"x\"}", "{\"name\":\"x\"}", 0);
    auditRow("USER_UPDATED", "USER", UUID.randomUUID().toString(), null, "{\"username\":\"gone.person\"}", 0);
    auditRow("SOMETHING", "OTHER", "x", null, null, 0);
    UUID newest =
        auditRow("USER_ROLES_UPDATED", "USER", renamed.keycloakId, "{\"username\":\"old.name\"}", "{\"username\":\"old.name\"}", 0);

    dashboard()
        .andExpect(jsonPath("$.data.activity.recent", hasSize(10)))
        .andExpect(jsonPath("$.data.activity.recent[0].id").value(newest.toString()))
        .andExpect(jsonPath("$.data.activity.recent[0].action").value("USER_ROLES_UPDATED"))
        .andExpect(jsonPath("$.data.activity.recent[0].actorUsername").value(actor.username))
        .andExpect(jsonPath("$.data.activity.recent[0].entityType").value("USER"))
        .andExpect(jsonPath("$.data.activity.recent[0].entityId").value(renamed.keycloakId))
        .andExpect(jsonPath("$.data.activity.recent[0].entityLabel").value(renamed.username)) // the current name wins
        .andExpect(jsonPath("$.data.activity.recent[0].createdAt").isNotEmpty())
        .andExpect(jsonPath("$.data.activity.recent[1].entityLabel").value(nullValue())) // not a person or a role
        .andExpect(jsonPath("$.data.activity.recent[2].entityLabel").value("gone.person")) // kept in the row
        .andExpect(jsonPath("$.data.activity.recent[3].entityLabel").value(role.getName()))
        .andExpect(jsonPath("$.data.activity.recent[4].entityLabel").value("GONE_ROLE"));
  }

  @Test
  void listsTheFailedChangesOfTheLast30DaysWithWhetherThePersonExists() throws Exception {
    FakeRealm.Person existing = accounts.activeUser("dash-drift");
    auditRow(
        "USER_PROVISIONING_FAILED",
        "USER",
        UUID.randomUUID().toString(),
        null,
        "{\"username\":\"too.old\",\"reason\":\"old\"}",
        31); // outside the window: neither listed nor counted
    long before = failuresInTheLast30Days();
    UUID creation =
        auditRow(
            "USER_PROVISIONING_FAILED",
            "USER",
            UUID.randomUUID().toString(),
            null,
            "{\"keycloakId\":\"x\",\"username\":\"john.k\",\"email\":\"j@example.org\",\"reason\":\"Keycloak could not assign the roles\"}",
            0);
    UUID drift =
        auditRow(
            "USER_SYNC_FAILED",
            "USER",
            existing.keycloakId,
            null,
            "{\"operation\":\"deactivation\",\"username\":\"" + existing.username + "\",\"reason\":\"timeout\",\"note\":\"n\"}",
            0);

    dashboard()
        .andExpect(jsonPath("$.data.activity.failedLast30Days").value(before + 2))
        .andExpect(jsonPath("$.data.activity.failed[0].id").value(drift.toString()))
        .andExpect(jsonPath("$.data.activity.failed[0].action").value("USER_SYNC_FAILED"))
        .andExpect(jsonPath("$.data.activity.failed[0].operation").value("deactivation"))
        .andExpect(jsonPath("$.data.activity.failed[0].username").value(existing.username))
        .andExpect(jsonPath("$.data.activity.failed[0].reason").value("timeout"))
        .andExpect(jsonPath("$.data.activity.failed[0].entityId").value(existing.keycloakId))
        .andExpect(jsonPath("$.data.activity.failed[0].personExists").value(true))
        .andExpect(jsonPath("$.data.activity.failed[1].id").value(creation.toString()))
        .andExpect(jsonPath("$.data.activity.failed[1].operation").value("creation"))
        .andExpect(jsonPath("$.data.activity.failed[1].username").value("john.k"))
        .andExpect(jsonPath("$.data.activity.failed[1].reason").value("Keycloak could not assign the roles"))
        .andExpect(jsonPath("$.data.activity.failed[1].personExists").value(false))
        .andExpect(jsonPath("$.data.activity.failed[*].username").value(not(hasItem("too.old"))));
  }

  @Test
  void listsAtMost20FailedChangesButCountsThemAll() throws Exception {
    long before = failuresInTheLast30Days();
    for (int i = 0; i < 21; i++) {
      auditRow("USER_SYNC_FAILED", "USER", UUID.randomUUID().toString(), null, "{\"operation\":\"role change\"}", 0);
    }
    dashboard()
        .andExpect(jsonPath("$.data.activity.failed", hasSize(20)))
        .andExpect(jsonPath("$.data.activity.failedLast30Days").value(before + 21));
  }

  @Test
  void aDatabaseFailureBlanksOnlyThePartsReadFromTheDatabase() throws Exception {
    roleWithTab("TEST_DASH_DOWN_", "admin-protocols");
    doThrow(new DataAccessResourceFailureException("connection refused")).when(auditLog).findTop10ByOrderByCreatedAtDesc();

    dashboard()
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.checks.database").value("DOWN"))
        .andExpect(jsonPath("$.data.checks.email").value("SET"))
        .andExpect(jsonPath("$.data.people.total").value(1))
        .andExpect(jsonPath("$.data.roles.total").value(2))
        .andExpect(jsonPath("$.data.roles.missingConsoleRule").value(nullValue()))
        .andExpect(content().string(containsString("\"missingConsoleRule\":null"))) // written as null, not left out
        .andExpect(jsonPath("$.data.activity.recent").value(nullValue()))
        .andExpect(jsonPath("$.data.activity.failed").value(nullValue()))
        .andExpect(jsonPath("$.data.activity.failedLast30Days").value(nullValue()));
  }

  @Test
  void aKeycloakFailureIsA502() throws Exception {
    keycloak.failOn("listUsers", new SyncFailedException("Keycloak reading users failed"));
    dashboard().andExpect(status().isBadGateway()).andExpect(jsonPath("$.error.code").value("KEYCLOAK_SYNC_FAILED"));
  }

  @Test
  void onlySuperAdminMayReadIt() throws Exception {
    Role protocols = roleWithTab("TEST_DASH_PM_", "admin-protocols");
    FakeRealm.Person manager = accounts.activeUser("dash-manager");
    accounts.grant(manager, protocols.getName());

    mockMvc
        .perform(get("/admin/v1/dashboard").with(TestAccounts.tokenFor(manager)))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.error.code").value("FORBIDDEN"));
    mockMvc.perform(get("/admin/v1/dashboard")).andExpect(status().isUnauthorized());
  }

  @Test
  void writesNothing() throws Exception {
    Long rowsBefore = jdbc.queryForObject("SELECT count(*) FROM admin_audit_log", Long.class);
    dashboard().andExpect(status().isOk());
    assertThat(jdbc.queryForObject("SELECT count(*) FROM admin_audit_log", Long.class))
        .isEqualTo(rowsBefore);
  }
}

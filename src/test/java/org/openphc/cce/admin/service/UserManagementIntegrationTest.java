package org.openphc.cce.admin.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.openphc.cce.admin.entity.AdminAuditLog;
import org.openphc.cce.admin.entity.Role;
import org.openphc.cce.admin.exception.ConflictException;
import org.openphc.cce.admin.exception.KeycloakErrorException;
import org.openphc.cce.admin.repository.AdminAuditLogRepository;
import org.openphc.cce.admin.testsupport.FakeKeycloak;
import org.openphc.cce.admin.testsupport.FakeRealm;
import org.openphc.cce.admin.testsupport.TestAccounts;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.http.MediaType;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.JwtRequestPostProcessor;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/**
 * Fetch / edit / status / roles / reset-password against the real database (roles, audit) with Keycloak as the in-memory fake: what
 * ends up in Keycloak after each action, what is undone when a step fails, and what is audited.
 */
@SpringBootTest
@AutoConfigureMockMvc
class UserManagementIntegrationTest {

  @Autowired private MockMvc mockMvc;
  @Autowired private AdminAuditLogRepository auditLogRepository;
  @Autowired private FakeRealm realm;
  @Autowired private FakeKeycloak keycloak;
  @MockitoSpyBean private AdminLockoutGuard lockoutGuard;

  private TestAccounts accounts;
  private FakeRealm.Person actor;
  private FakeRealm.Person target;
  private final List<Role> roles = new ArrayList<>();

  @BeforeEach
  void setUp() {
    realm.clear();
    accounts = new TestAccounts(realm);
    actor = accounts.superAdmin("mgmt-actor");
    target = newPerson("target", true);
    for (int i = 0; i < 6; i++) {
      roles.add(accounts.consoleRole("TEST_MGMT_" + i + "_", "Mgmt test"));
    }
    keycloak.reset(); // forget the calls made while staging
  }

  @AfterEach
  void cleanUp() {
    auditLogRepository.deleteAllByActorId(actor.getId());
    realm.clear();
    keycloak.reset();
  }

  private FakeRealm.Person newPerson(String tag, boolean enabled) {
    FakeRealm.Person p = accounts.user("mgmt-" + tag, enabled);
    p.firstName = "First";
    p.lastName = "Last";
    p.attributes.put("facility_scope", "Kigali");
    return p;
  }

  private void give(FakeRealm.Person person, Role... rs) {
    for (Role r : rs) person.roles.add(r.getName());
  }

  private JwtRequestPostProcessor token() {
    return TestAccounts.tokenFor(actor);
  }

  private ResultActions callPut(String path, String json) throws Exception {
    return mockMvc.perform(put(path).with(token()).contentType(MediaType.APPLICATION_JSON).content(json));
  }

  private ResultActions callPatch(String path, String json) throws Exception {
    return mockMvc.perform(patch(path).with(token()).contentType(MediaType.APPLICATION_JSON).content(json));
  }

  private ResultActions callPost(String path) throws Exception {
    return mockMvc.perform(post(path).with(token()));
  }

  private String path(FakeRealm.Person p) {
    return "/admin/v1/users/" + p.keycloakId;
  }

  private List<AdminAuditLog> audit() {
    return auditLogRepository.findAll().stream().filter(r -> actor.getId().equals(r.getActorId())).toList();
  }

  private List<String> auditActions() {
    return audit().stream().map(AdminAuditLog::getAction).toList();
  }

  private String profile(String first, String last, String email, String facility) {
    return "{\"firstName\":\"" + first + "\",\"lastName\":\"" + last + "\",\"email\":\"" + email + "\",\"facilityScope\":" + (facility == null ? "null" : "\"" + facility + "\"") + "}";
  }

  private String roleIds(Role... rs) {
    return "{\"roleIds\":[" + String.join(",", java.util.Arrays.stream(rs).map(r -> "\"" + r.getId() + "\"").toList()) + "]}";
  }

  private long changeCalls() {
    return keycloak.count("updateUser") + keycloak.count("setAttributes") + keycloak.count("setEnabled") + keycloak.count("logoutUser")
        + keycloak.count("assignRoles") + keycloak.count("removeRoles") + keycloak.count("sendActionsEmail");
  }

  // ---- GET ------------------------------------------------------------------------------------

  @Test
  void fetchReturnsThePersonWithRolesAndTheRightErrorsForBadIds() throws Exception {
    give(target, roles.get(0), roles.get(1));

    mockMvc
        .perform(get(path(target)).with(token()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.id").value(target.keycloakId))
        .andExpect(jsonPath("$.data.username").value(target.username))
        .andExpect(jsonPath("$.data.facilityScope").value("Kigali"))
        .andExpect(jsonPath("$.data.roles.length()").value(2));
    mockMvc.perform(get("/admin/v1/users/" + UUID.randomUUID()).with(token())).andExpect(status().isNotFound()).andExpect(jsonPath("$.error.code").value("USER_NOT_FOUND"));
    mockMvc.perform(get("/admin/v1/users/not-a-uuid").with(token())).andExpect(status().isBadRequest());
  }

  // ---- PUT profile ----------------------------------------------------------------------------

  @Test
  void editingProfileFieldsUpdatesKeycloakAndAuditsWithoutReverifyingAnUnchangedEmail() throws Exception {
    callPut(path(target), profile("Mira", "Live", target.email, "Huye"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.firstName").value("Mira"))
        .andExpect(jsonPath("$.data.facilityScope").value("Huye"))
        .andExpect(jsonPath("$.warnings").doesNotExist());

    assertThat(target.firstName).isEqualTo("Mira");
    assertThat(target.lastName).isEqualTo("Live");
    assertThat(target.attributes).containsEntry("facility_scope", "Huye");
    assertThat(target.emailVerified).isTrue(); // an unchanged email is not re-verified
    assertThat(keycloak.count("sendActionsEmail")).isZero();
    assertThat(auditActions()).containsExactly("USER_UPDATED");
    assertThat(audit().get(0).getEntityId()).isEqualTo(target.keycloakId);
    assertThat(audit().get(0).getBefore()).contains("Kigali");
    assertThat(audit().get(0).getAfter()).contains("Huye");
  }

  @Test
  void clearingTheFacilityScopeRemovesTheAttribute() throws Exception {
    callPut(path(target), profile("First", "Last", target.email, null)).andExpect(status().isOk()).andExpect(jsonPath("$.data.facilityScope").doesNotExist());
    assertThat(target.attributes).doesNotContainKey("facility_scope");
  }

  @Test
  void changingTheEmailLowerCasesItMarksItUnverifiedAndSendsAVerification() throws Exception {
    callPut(path(target), profile("First", "Last", "New.Address@Example.ORG", "Kigali"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.email").value("new.address@example.org"));

    assertThat(target.email).isEqualTo("new.address@example.org");
    assertThat(target.emailVerified).isFalse();
    assertThat(keycloak.calls()).contains("sendActionsEmail:VERIFY_EMAIL");
    assertThat(keycloak.count("sendActionsEmail")).isEqualTo(1);
  }

  @Test
  void aFailedVerificationEmailAfterAnEmailChangeIsAWarningNotAnError() throws Exception {
    keycloak.failOn("sendActionsEmail", new KeycloakErrorException("smtp down"));

    callPut(path(target), profile("First", "Last", "changed@example.org", null))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.warnings[0]").value(containsString("verification email could not be sent")));
    assertThat(target.email).isEqualTo("changed@example.org");
  }

  @Test
  void anEmailAlreadyUsedByAnotherPersonIs409AndNothingChanges() throws Exception {
    FakeRealm.Person other = newPerson("other", true);

    callPut(path(target), profile("First", "Last", other.email.toUpperCase(), null))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error.code").value("EMAIL_IN_USE"));

    assertThat(changeCalls()).isZero();
    assertThat(target.email).isNotEqualTo(other.email);
    assertThat(audit()).isEmpty();
  }

  @Test
  void namesCanBeClearedAndSetAgainBecauseOnlyUsernameAndEmailAreRequired() throws Exception {
    callPut(path(target), "{\"firstName\":\"\",\"lastName\":null,\"email\":\"" + target.email + "\",\"facilityScope\":\"Kigali\"}")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.firstName").value(org.hamcrest.Matchers.nullValue()))
        .andExpect(jsonPath("$.data.lastName").value(org.hamcrest.Matchers.nullValue()));
    assertThat(target.firstName).isNull();
    assertThat(target.lastName).isNull();
    assertThat(auditActions()).containsExactly("USER_UPDATED");

    callPut(path(target), profile("Back", "Again", target.email, "Kigali")).andExpect(status().isOk());
    assertThat(target.firstName).isEqualTo("Back");
    assertThat(target.lastName).isEqualTo("Again");
  }

  @Test
  void aProfileEditStillNeedsAValidEmail() throws Exception {
    callPut(path(target), "{\"firstName\":\"A\",\"lastName\":\"B\",\"email\":\"\"}").andExpect(status().isBadRequest());
    callPut(path(target), "{\"firstName\":\"A\",\"lastName\":\"B\"}").andExpect(status().isBadRequest());
    assertThat(changeCalls()).isZero();
  }

  @Test
  void keycloakFailingDuringAProfileEditChangesNothingAndWritesNoAudit() throws Exception {
    keycloak.failOn("updateUser", new KeycloakErrorException("keycloak down"));

    callPut(path(target), profile("Changed", "Name", target.email, "Elsewhere"))
        .andExpect(status().isBadGateway())
        .andExpect(jsonPath("$.error.code").value("KEYCLOAK_ERROR"));

    assertThat(target.firstName).isEqualTo("First");
    assertThat(target.attributes).containsEntry("facility_scope", "Kigali");
    assertThat(audit()).isEmpty();
  }

  @Test
  void ifTheFacilityScopeStepFailsTheProfileChangeIsReversed() throws Exception {
    keycloak.failOnNthCall("setAttributes", 1, new KeycloakErrorException("attribute rejected")); // the second call (the restore) works

    callPut(path(target), profile("Changed", "Name", "changed@example.org", "Elsewhere")).andExpect(status().isBadGateway());

    assertThat(target.firstName).isEqualTo("First");
    assertThat(target.email).isNotEqualTo("changed@example.org");
    assertThat(target.attributes).containsEntry("facility_scope", "Kigali");
    assertThat(audit()).isEmpty(); // a clean reversal leaves nothing to reconcile
  }

  @Test
  void invalidProfilesAre400AndUnknownPeopleAre404() throws Exception {
    callPut(path(target), profile("x".repeat(101), "Last", target.email, null)).andExpect(status().isBadRequest()); // a name may be empty, not huge
    callPut(path(target), profile("First", "Last", "not-an-email", null)).andExpect(status().isBadRequest());
    callPut("/admin/v1/users/" + UUID.randomUUID(), profile("A", "B", "a@example.org", null)).andExpect(status().isNotFound());
    assertThat(changeCalls()).isZero();
  }

  // ---- PATCH status ---------------------------------------------------------------------------

  @Test
  void deactivatingDisablesTheAccountEndsSessionsKeepsTheRolesAndAudits() throws Exception {
    give(target, roles.get(0), roles.get(1));

    callPatch(path(target) + "/status", "{\"status\":\"INACTIVE\"}")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.status").value("INACTIVE"))
        .andExpect(jsonPath("$.data.roles.length()").value(2));

    assertThat(target.enabled).isFalse();
    assertThat(target.roles).hasSize(2); // kept
    assertThat(keycloak.calls()).containsSubsequence("setEnabled:false", "logoutUser");
    assertThat(auditActions()).containsExactly("USER_DEACTIVATED");
  }

  @Test
  void reactivatingRestoresAccessWithoutRepickingRoles() throws Exception {
    give(target, roles.get(0), roles.get(1), roles.get(2));
    callPatch(path(target) + "/status", "{\"status\":\"INACTIVE\"}").andExpect(status().isOk());

    callPatch(path(target) + "/status", "{\"status\":\"ACTIVE\"}")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.status").value("ACTIVE"))
        .andExpect(jsonPath("$.data.roles.length()").value(3));

    assertThat(target.enabled).isTrue();
    assertThat(target.roles).hasSize(3);
    assertThat(keycloak.calls()).contains("setEnabled:true");
    assertThat(auditActions()).containsExactly("USER_DEACTIVATED", "USER_REACTIVATED");
  }

  @Test
  void aNoOpStatusChangeChangesNothingAndWritesNoAuditRow() throws Exception {
    callPatch(path(target) + "/status", "{\"status\":\"ACTIVE\"}").andExpect(status().isOk());

    assertThat(changeCalls()).isZero();
    assertThat(audit()).isEmpty();
  }

  @Test
  void youCannotDeactivateYourself() throws Exception {
    callPatch(path(actor) + "/status", "{\"status\":\"INACTIVE\"}")
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error.code").value("CANNOT_DEACTIVATE_SELF"));

    assertThat(actor.enabled).isTrue();
    assertThat(changeCalls()).isZero();
  }

  @Test
  void keycloakFailingToDisableLeavesThePersonActiveAndWritesNoAudit() throws Exception {
    keycloak.failOn("setEnabled", new KeycloakErrorException("down"));

    callPatch(path(target) + "/status", "{\"status\":\"INACTIVE\"}").andExpect(status().isBadGateway());

    assertThat(target.enabled).isTrue();
    assertThat(audit()).isEmpty();
  }

  @Test
  void ifEndingSessionsFailsTheDisableIsReversed() throws Exception {
    keycloak.failOn("logoutUser", new KeycloakErrorException("logout failed"));

    callPatch(path(target) + "/status", "{\"status\":\"INACTIVE\"}").andExpect(status().isBadGateway());

    assertThat(keycloak.calls()).containsSubsequence("setEnabled:false", "setEnabled:true"); // applied, then reversed
    assertThat(target.enabled).isTrue();
    assertThat(audit()).isEmpty(); // clean reversal: nothing to reconcile
  }

  @Test
  void anInvalidStatusIs400() throws Exception {
    callPatch(path(target) + "/status", "{\"status\":\"LOCKED\"}").andExpect(status().isBadRequest());
    callPatch(path(target) + "/status", "{}").andExpect(status().isBadRequest());
  }

  // ---- PUT roles ------------------------------------------------------------------------------

  @Test
  void aSixthRoleIsExactlyOneAssignCallAndNoRemoves() throws Exception {
    give(target, roles.get(0), roles.get(1), roles.get(2), roles.get(3), roles.get(4));

    callPut(path(target) + "/roles", roleIds(roles.get(0), roles.get(1), roles.get(2), roles.get(3), roles.get(4), roles.get(5)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.roles.length()").value(6));

    assertThat(keycloak.calls()).contains("assignRoles:" + roles.get(5).getName()); // only the delta
    assertThat(keycloak.count("assignRoles")).isEqualTo(1);
    assertThat(keycloak.count("removeRoles")).isZero();
    assertThat(target.roles).hasSize(6);
    assertThat(auditActions()).containsExactly("USER_ROLES_UPDATED");
    assertThat(audit().get(0).getBefore()).doesNotContain(roles.get(5).getName());
    assertThat(audit().get(0).getAfter()).contains(roles.get(5).getName());
  }

  @Test
  void aSwapAddsTheNewRoleAndRemovesTheOldOneAndNothingElse() throws Exception {
    give(target, roles.get(0), roles.get(1));

    callPut(path(target) + "/roles", roleIds(roles.get(1), roles.get(2))).andExpect(status().isOk());

    assertThat(keycloak.calls()).contains("assignRoles:" + roles.get(2).getName(), "removeRoles:" + roles.get(0).getName());
    assertThat(target.roles).containsExactlyInAnyOrder(roles.get(1).getName(), roles.get(2).getName());
  }

  @Test
  void changingRolesRewritesTheUsersMenuCopy() throws Exception {
    realm.role(roles.get(0).getName()).values.put("cce_menus", List.of("dashboard"));
    realm.role(roles.get(1).getName()).values.put("cce_menus", List.of("events"));
    give(target, roles.get(0));
    target.values.put(UserMenuSync.ATTR_INSIGHTS_MENUS, List.of("dashboard"));

    callPut(path(target) + "/roles", roleIds(roles.get(1))).andExpect(status().isOk());

    assertThat(target.values.get(UserMenuSync.ATTR_INSIGHTS_MENUS)).containsExactly("events");
  }

  @Test
  void anEmptySetClearsAllRoles() throws Exception {
    give(target, roles.get(0), roles.get(1));

    callPut(path(target) + "/roles", roleIds()).andExpect(status().isOk()).andExpect(jsonPath("$.data.roles.length()").value(0));

    assertThat(keycloak.count("assignRoles")).isZero();
    assertThat(keycloak.count("removeRoles")).isEqualTo(1);
    assertThat(target.roles).isEmpty();
  }

  @Test
  void theSameSetAgainTouchesNothingAndWritesNoAuditRow() throws Exception {
    give(target, roles.get(0), roles.get(1));

    callPut(path(target) + "/roles", roleIds(roles.get(1), roles.get(0))).andExpect(status().isOk());

    assertThat(changeCalls()).isZero();
    assertThat(audit()).isEmpty();
  }

  @Test
  void rolesTheConsoleDoesNotManageAreLeftAloneByAReplace() throws Exception {
    give(target, roles.get(0));
    target.roles.add("default-roles-cce"); // Keycloak's own, not a console role

    callPut(path(target) + "/roles", roleIds(roles.get(1))).andExpect(status().isOk());

    assertThat(target.roles).containsExactlyInAnyOrder(roles.get(1).getName(), "default-roles-cce");
  }

  @Test
  void addingARoleDeletedFromKeycloakIs400AndChangesNothing() throws Exception {
    give(target, roles.get(0));
    realm.removeRole(roles.get(1).getName()); // roles live in Keycloak: gone there means unknown here

    callPut(path(target) + "/roles", roleIds(roles.get(0), roles.get(1))).andExpect(status().isBadRequest());

    assertThat(target.roles).containsExactly(roles.get(0).getName());
    assertThat(keycloak.count("assignRoles")).isZero();
    assertThat(audit()).isEmpty();
  }

  @Test
  void anUnknownRoleIdIs400() throws Exception {
    callPut(path(target) + "/roles", "{\"roleIds\":[\"" + UUID.randomUUID() + "\"]}").andExpect(status().isBadRequest());
    assertThat(changeCalls()).isZero();
  }

  @Test
  void ifRemovingFailsAfterAssigningTheAssignIsReversed() throws Exception {
    give(target, roles.get(0));
    // only the REMOVAL of the old role fails (the first removeRoles call); reversing the assign (the second) works
    keycloak.failOnNthCall("removeRoles", 1, new KeycloakErrorException("remove failed"));

    callPut(path(target) + "/roles", roleIds(roles.get(1))).andExpect(status().isBadGateway());

    assertThat(keycloak.calls()).contains("assignRoles:" + roles.get(1).getName(), "removeRoles:" + roles.get(1).getName()); // the reversal
    assertThat(target.roles).containsExactly(roles.get(0).getName());
    assertThat(audit()).isEmpty(); // clean reversal: nothing to reconcile
  }

  @Test
  void ifKeycloakCannotBeReversedEitherAReconciliationRowIsWritten() throws Exception {
    give(target, roles.get(0));
    keycloak.failOn("removeRoles", new KeycloakErrorException("remove failed")); // breaks the removal AND the reversal

    callPut(path(target) + "/roles", roleIds(roles.get(1))).andExpect(status().isBadGateway());

    assertThat(target.roles).contains(roles.get(1).getName()); // the assign could not be taken back: Keycloak differs from what was asked
    assertThat(auditActions()).containsExactly("USER_SYNC_FAILED");
    assertThat(audit().get(0).getEntityId()).isEqualTo(target.keycloakId);
    assertThat(audit().get(0).getAfter()).contains("role change").contains(target.username);
  }

  @Test
  void bothDeactivatingAndRemovingTheRoleConsultTheLastSuperAdminGuard() throws Exception {
    // The guard's own logic is unit-tested (AdminLockoutGuardTest). Here we only prove it is wired into both endpoints.
    accounts.grant(target, "SUPER_ADMIN");
    doThrow(ConflictException.lastSuperAdmin()).when(lockoutGuard).assertNotLastSuperAdmin(target.keycloakId);

    callPut(path(target) + "/roles", roleIds())
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error.code").value("LAST_SUPER_ADMIN"));
    callPatch(path(target) + "/status", "{\"status\":\"INACTIVE\"}")
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error.code").value("LAST_SUPER_ADMIN"));

    assertThat(target.roles).contains("SUPER_ADMIN"); // untouched
    assertThat(target.enabled).isTrue();
    assertThat(changeCalls()).isZero();
    assertThat(audit()).isEmpty();
  }

  @Test
  void theLastSuperAdminGuardWorksEndToEndOnThePeopleInKeycloak() throws Exception {
    // two active SUPER_ADMINs (actor + target): deactivating the target is fine; then the actor is the only one left
    accounts.grant(target, "SUPER_ADMIN");
    callPatch(path(target) + "/status", "{\"status\":\"INACTIVE\"}").andExpect(status().isOk());
    assertThat(target.enabled).isFalse();

    // the actor cannot remove their own SUPER_ADMIN role now that they are the only active holder
    callPut(path(actor) + "/roles", roleIds())
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error.code").value("LAST_SUPER_ADMIN"));
    assertThat(actor.roles).contains("SUPER_ADMIN");
  }

  // ---- system accounts ------------------------------------------------------------------------

  private void makeTargetSystem() {
    target.attributes.put("cce_system", "true");
  }

  @Test
  void aSystemAccountCannotBeEditedDeactivatedOrHaveItsRolesChanged() throws Exception {
    makeTargetSystem();
    give(target, roles.get(0));

    callPut(path(target), profile("Hacked", "Name", target.email, "Elsewhere"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error.code").value("SYSTEM_USER_IMMUTABLE"));
    callPatch(path(target) + "/status", "{\"status\":\"INACTIVE\"}")
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error.code").value("SYSTEM_USER_IMMUTABLE"));
    callPatch(path(target) + "/status", "{\"status\":\"ACTIVE\"}") // even a no-op change is refused
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error.code").value("SYSTEM_USER_IMMUTABLE"));
    callPut(path(target) + "/roles", roleIds(roles.get(0), roles.get(1)))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error.code").value("SYSTEM_USER_IMMUTABLE"));
    callPut(path(target) + "/roles", roleIds())
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error.code").value("SYSTEM_USER_IMMUTABLE"));

    assertThat(changeCalls()).isZero(); // refused before any Keycloak change
    assertThat(target.firstName).isEqualTo("First");
    assertThat(target.enabled).isTrue();
    assertThat(target.attributes).containsEntry("facility_scope", "Kigali");
    assertThat(target.roles).containsExactly(roles.get(0).getName());
    assertThat(audit()).isEmpty();
  }

  @Test
  void onlyTheExactValueTrueMakesAnAccountASystemAccount() throws Exception {
    target.attributes.put("cce_system", "false");
    callPatch(path(target) + "/status", "{\"status\":\"INACTIVE\"}").andExpect(status().isOk());
    assertThat(target.enabled).isFalse();
  }

  @Test
  void aSystemAccountCanStillBeSentAPasswordResetBecauseThatChangesNothingAboutIt() throws Exception {
    makeTargetSystem();

    callPost(path(target) + "/reset-password").andExpect(status().isOk());

    assertThat(keycloak.calls()).contains("sendActionsEmail:VERIFY_EMAIL,UPDATE_PASSWORD");
  }

  @Test
  void fetchingShowsWhetherAnAccountIsASystemAccount() throws Exception {
    mockMvc.perform(get(path(target)).with(token())).andExpect(jsonPath("$.data.isSystem").value(false));
    makeTargetSystem();
    mockMvc.perform(get(path(target)).with(token())).andExpect(jsonPath("$.data.isSystem").value(true));
  }

  // ---- POST reset-password --------------------------------------------------------------------

  @Test
  void resetSendsTheSameTwoActionEmailAndStampsWhenAndAudits() throws Exception {
    callPost(path(target) + "/reset-password").andExpect(status().isOk()).andExpect(jsonPath("$.data.sent").value(true));

    assertThat(keycloak.count("sendActionsEmail")).isEqualTo(1);
    assertThat(keycloak.calls()).contains("sendActionsEmail:VERIFY_EMAIL,UPDATE_PASSWORD");
    assertThat(target.attributes).containsKey("cce_reset_sent_at");
    assertThat(auditActions()).containsExactly("USER_PASSWORD_RESET");
    assertThat(audit().get(0).getAfter()).doesNotContain("password"); // no secret anywhere, just the email
  }

  @Test
  void resetIsRefusedForAnInactivePerson() throws Exception {
    FakeRealm.Person inactive = newPerson("inactive", false);

    callPost(path(inactive) + "/reset-password")
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error.code").value("USER_NOT_ACTIVE"));
    assertThat(keycloak.count("sendActionsEmail")).isZero();
    assertThat(audit()).isEmpty();
  }

  @Test
  void anEmailFailureOnResetIsA502BecauseTheEmailIsTheWholeOperation() throws Exception {
    keycloak.failOn("sendActionsEmail", new KeycloakErrorException("smtp down"));

    callPost(path(target) + "/reset-password")
        .andExpect(status().isBadGateway())
        .andExpect(jsonPath("$.error.code").value("KEYCLOAK_ERROR"));
    assertThat(audit()).isEmpty(); // nothing happened, so nothing audited
    assertThat(target.attributes).doesNotContainKey("cce_reset_sent_at");
  }

  @Test
  void ifOnlyStampingTheResetTimeFailsTheResetStillSucceeds() throws Exception {
    keycloak.failOn("setAttributes", new KeycloakErrorException("stamp failed"));

    callPost(path(target) + "/reset-password").andExpect(status().isOk());
    assertThat(auditActions()).containsExactly("USER_PASSWORD_RESET");
  }

  @Test
  void resetOfAnUnknownPersonIs404() throws Exception {
    callPost("/admin/v1/users/" + UUID.randomUUID() + "/reset-password").andExpect(status().isNotFound());
    assertThat(changeCalls()).isZero();
  }

  @Test
  void everyEndpointRequiresAToken() throws Exception {
    UUID id = UUID.randomUUID();
    mockMvc.perform(get("/admin/v1/users/" + id)).andExpect(status().isUnauthorized());
    mockMvc.perform(put("/admin/v1/users/" + id).contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isUnauthorized());
    mockMvc.perform(patch("/admin/v1/users/" + id + "/status").contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isUnauthorized());
    mockMvc.perform(put("/admin/v1/users/" + id + "/roles").contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isUnauthorized());
    mockMvc.perform(post("/admin/v1/users/" + id + "/reset-password")).andExpect(status().isUnauthorized());
  }
}

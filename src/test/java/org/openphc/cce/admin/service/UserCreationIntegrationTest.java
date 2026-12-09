package org.openphc.cce.admin.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.openphc.cce.admin.client.KeycloakUserExistsException;
import org.openphc.cce.admin.entity.AdminAuditLog;
import org.openphc.cce.admin.entity.Role;
import org.openphc.cce.admin.exception.KeycloakErrorException;
import org.openphc.cce.admin.repository.AdminAuditLogRepository;
import org.openphc.cce.admin.testsupport.FakeKeycloak;
import org.openphc.cce.admin.testsupport.FakeRealm;
import org.openphc.cce.admin.testsupport.TestAccounts;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.JwtRequestPostProcessor;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/**
 * POST /users against the real database (audit rows, roles) with Keycloak replaced by the in-memory fake: the happy path, every
 * point where creation can fail, and what must (not) be left behind in Keycloak and in the audit log.
 */
@SpringBootTest
@AutoConfigureMockMvc
class UserCreationIntegrationTest {

  @Autowired private MockMvc mockMvc;
  @Autowired private AdminAuditLogRepository auditLogRepository;
  @Autowired private FakeRealm realm;
  @Autowired private FakeKeycloak keycloak;

  private FakeRealm.Person actor;
  private Role role;
  private final List<String> createdEmails = new ArrayList<>();

  @BeforeEach
  void setUp() {
    realm.clear();
    keycloak.reset();
    actor = new TestAccounts(realm).superAdmin("create-actor");
    keycloak.reset(); // forget the calls made while staging the actor

    role = new TestAccounts(realm).consoleRole("TEST_CREATE_", "Create test");
  }

  @AfterEach
  void cleanUp() {
    auditLogRepository.deleteAllByActorId(actor.getId());
    realm.clear();
    keycloak.reset();
  }

  private JwtRequestPostProcessor token() {
    return TestAccounts.tokenFor(actor);
  }

  private String body(String username, String email, UUID... roleIds) {
    return "{\"username\":\"" + username + "\",\"email\":\"" + email + "\",\"firstName\":\"Fay\",\"lastName\":\"Admin\","
        + "\"facilityScope\":\"Kigali\",\"roleIds\":[" + String.join(",", java.util.Arrays.stream(roleIds).map(i -> "\"" + i + "\"").toList()) + "]}";
  }

  private ResultActions postUser(String json) throws Exception {
    return mockMvc.perform(post("/admin/v1/users").with(token()).contentType(MediaType.APPLICATION_JSON).content(json));
  }

  private String freshEmail() {
    String email = "new-user-" + UUID.randomUUID().toString().substring(0, 8) + "@example.org";
    createdEmails.add(email);
    return email;
  }

  private List<AdminAuditLog> auditRows() {
    return auditLogRepository.findAll().stream().filter(r -> actor.getId().equals(r.getActorId())).toList();
  }

  private FakeRealm.Person personWithEmail(String email) {
    return realm.all().stream().filter(p -> email.equalsIgnoreCase(p.email)).findFirst().orElse(null);
  }

  // ---- happy path -----------------------------------------------------------------------------

  @Test
  void createsThePersonInKeycloakWithAttributesAndRolesAndSendsTheInviteLast() throws Exception {
    String email = freshEmail();
    postUser(body("fay.admin", email, role.getId()))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.data.email").value(email))
        .andExpect(jsonPath("$.data.status").value("ACTIVE"))
        .andExpect(jsonPath("$.data.isSystem").value(false)) // only the bootstrap script makes system accounts
        .andExpect(jsonPath("$.data.roles[0]").value(role.getName()))
        .andExpect(jsonPath("$.data.attention").value("INVITE_PENDING"))
        .andExpect(jsonPath("$.data.lastLoginAt").doesNotExist())
        .andExpect(jsonPath("$.warnings").doesNotExist());

    FakeRealm.Person saved = personWithEmail(email);
    assertThat(saved).isNotNull();
    assertThat(saved.username).isEqualTo("fay.admin");
    assertThat(saved.enabled).isTrue();
    assertThat(saved.roles).containsExactly(role.getName());
    assertThat(saved.attributes).containsEntry("facility_scope", "Kigali").containsKey("cce_invite_sent_at");
    assertThat(auditRows()).filteredOn(r -> "USER_CREATED".equals(r.getAction()) && saved.keycloakId.equals(r.getEntityId())).hasSize(1);

    assertThat(keycloak.calls())
        .containsSubsequence("createUser:fay.admin", "setAttributes", "assignRoles:" + role.getName(), "sendActionsEmail:VERIFY_EMAIL,UPDATE_PASSWORD");
    assertThat(keycloak.count("sendActionsEmail")).isEqualTo(1); // both actions, exactly once
  }

  @Test
  void theNewUsersMenuCopyIsWrittenFromTheirRoles() throws Exception {
    realm.role(role.getName()).values.put("cce_menus", List.of("events", "admin-protocols"));
    String email = freshEmail();

    postUser(body("menu.user", email, role.getId())).andExpect(status().isCreated());

    FakeRealm.Person saved = personWithEmail(email);
    assertThat(saved.values.get(UserMenuSync.ATTR_INSIGHTS_MENUS)).containsExactly("events");
    assertThat(saved.values.get(UserMenuSync.ATTR_ADMIN_MENUS)).containsExactly("admin-protocols");
  }

  @Test
  void aFailedMenuCopyWriteStillCreatesTheUser() throws Exception {
    realm.role(role.getName()).values.put("cce_menus", List.of("events"));
    keycloak.failOn("setAttributeValues", new org.openphc.cce.admin.exception.KeycloakErrorException("keycloak down"));
    String email = freshEmail();

    postUser(body("menu.fails", email, role.getId())).andExpect(status().isCreated());

    assertThat(personWithEmail(email).values).isEmpty(); // the next re-sync writes it
  }

  @Test
  void emailAndUsernameAreStoredLowerCase() throws Exception {
    String email = freshEmail();
    postUser(body("Fay.ADMIN", email.toUpperCase(), role.getId())).andExpect(status().isCreated());

    FakeRealm.Person saved = personWithEmail(email);
    assertThat(saved.username).isEqualTo("fay.admin");
    assertThat(saved.email).isEqualTo(email);
  }

  @Test
  void aPersonCanBeCreatedWithNoRolesAndNoFacility() throws Exception {
    String email = freshEmail();
    postUser("{\"username\":\"no.roles\",\"email\":\"" + email + "\",\"firstName\":\"No\",\"lastName\":\"Roles\",\"roleIds\":[]}")
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.data.roles.length()").value(0));
    assertThat(personWithEmail(email).roles).isEmpty();
    assertThat(personWithEmail(email).attributes).doesNotContainKey("facility_scope");
  }

  @Test
  void firstAndLastNameAreOptionalLikeInKeycloakOnlyUsernameAndEmailAreRequired() throws Exception {
    String email = freshEmail();
    postUser("{\"username\":\"nameless.one\",\"email\":\"" + email + "\",\"roleIds\":[]}")
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.data.username").value("nameless.one"))
        .andExpect(jsonPath("$.data.firstName").value(org.hamcrest.Matchers.nullValue()))
        .andExpect(jsonPath("$.data.lastName").value(org.hamcrest.Matchers.nullValue()));

    FakeRealm.Person saved = personWithEmail(email);
    assertThat(saved.firstName).isNull();
    assertThat(saved.lastName).isNull();
    assertThat(keycloak.count("sendActionsEmail")).isEqualTo(1); // the invitation needs an email, not a name
  }

  @Test
  void blankNamesAreStoredAsNotSetAndOneNameAloneIsFine() throws Exception {
    String email = freshEmail();
    postUser("{\"username\":\"half.named\",\"email\":\"" + email + "\",\"firstName\":\"  Solo \",\"lastName\":\"   \",\"roleIds\":[]}")
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.data.firstName").value("Solo"))
        .andExpect(jsonPath("$.data.lastName").value(org.hamcrest.Matchers.nullValue()));

    assertThat(personWithEmail(email).firstName).isEqualTo("Solo");
    assertThat(personWithEmail(email).lastName).isNull();
  }

  // ---- rejected before anything is created ------------------------------------------------------

  @Test
  void aDuplicateEmailIs409EvenWhenOnlyTheCaseDiffersAndLeavesNoSecondAccount() throws Exception {
    String email = freshEmail();
    postUser(body("first.user", email, role.getId())).andExpect(status().isCreated());

    postUser(body("second.user", email.toUpperCase(), role.getId()))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error.code").value("EMAIL_IN_USE"));

    assertThat(realm.all()).filteredOn(p -> "second.user".equals(p.username)).isEmpty();
  }

  @Test
  void aDuplicateUsernameIs409() throws Exception {
    postUser(body("taken.name", freshEmail(), role.getId())).andExpect(status().isCreated());

    postUser(body("TAKEN.NAME", freshEmail(), role.getId()))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error.code").value("USERNAME_IN_USE"));
  }

  @Test
  void anUnknownRoleIdIs400AndKeycloakIsNotTouched() throws Exception {
    postUser(body("ghost.role", freshEmail(), UUID.randomUUID()))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
    assertThat(keycloak.calls()).allMatch("listRoles"::equals); // only the read of the roles; nothing is changed
  }

  @Test
  void invalidBodiesAre400AndKeycloakIsNotTouched() throws Exception {
    for (String bad :
        List.of(
            body("ab", freshEmail(), role.getId()), // username too short
            body("has space", freshEmail(), role.getId()),
            body("valid.name", "not-an-email", role.getId()),
            "{\"username\":\"valid.name\",\"email\":\"" + freshEmail() + "\",\"firstName\":\"" + "x".repeat(101) + "\",\"roleIds\":[]}", // name too long
            "{\"username\":\"valid.name\",\"roleIds\":[]}", // email is still required
            "{\"username\":\"valid.name\",\"email\":\"" + freshEmail() + "\",\"firstName\":\"A\",\"lastName\":\"B\"}", // roleIds missing
            "{not json")) {
      postUser(bad).andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
    }
    assertThat(keycloak.calls()).allMatch("listRoles"::equals); // at most a read of the roles; nothing is changed
    assertThat(auditRows()).isEmpty();
  }

  @Test
  void aRoleDeletedFromKeycloakIsUnknownAndNothingIsCreated() throws Exception {
    realm.removeRole(role.getName()); // roles live in Keycloak: gone there means gone here
    String email = freshEmail();

    postUser(body("gone", email, role.getId()))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"))
        .andExpect(jsonPath("$.error.message").value(org.hamcrest.Matchers.containsString("Unknown roleId")));

    assertThat(keycloak.count("createUser")).isZero();
    assertThat(personWithEmail(email)).isNull();
    assertThat(auditRows()).isEmpty();
  }

  @Test
  void aKeycloakRoleThatIsNotAConsoleRoleCannotBeChosen() throws Exception {
    FakeRealm.RealmRole plain = realm.addRole("some-keycloak-role"); // made by hand: no console flag
    String email = freshEmail();

    postUser(body("plain", email, UUID.fromString(plain.id))).andExpect(status().isBadRequest());

    assertThat(keycloak.count("createUser")).isZero();
    assertThat(personWithEmail(email)).isNull();
  }

  // ---- failure points -------------------------------------------------------------------------

  @Test
  void keycloakCreateFailingIs502WithNothingCreatedAndNoAuditRow() throws Exception {
    keycloak.failOn("createUser", new KeycloakErrorException("keycloak down"));
    String email = freshEmail();

    postUser(body("fails.create", email, role.getId()))
        .andExpect(status().isBadGateway())
        .andExpect(jsonPath("$.error.code").value("KEYCLOAK_ERROR"));

    assertThat(personWithEmail(email)).isNull();
    assertThat(auditRows()).isEmpty(); // nothing to reconcile for this failure point
    assertThat(keycloak.count("assignRoles")).isZero();
    assertThat(keycloak.count("sendActionsEmail")).isZero();
  }

  @Test
  void aDefinitiveDuplicateFromKeycloakIs409NotA502() throws Exception {
    keycloak.failOn("createUser", new KeycloakUserExistsException(KeycloakUserExistsException.Field.EMAIL, "exists"));
    postUser(body("kc.has.email", freshEmail(), role.getId()))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error.code").value("EMAIL_IN_USE"));
    assertThat(auditRows()).isEmpty();

    keycloak.failOn("createUser", new KeycloakUserExistsException(KeycloakUserExistsException.Field.USERNAME, "exists"));
    postUser(body("kc.has.username", freshEmail(), role.getId()))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error.code").value("USERNAME_IN_USE"));
    assertThat(auditRows()).isEmpty();
  }

  @Test
  void roleAssignmentFailingAfterTheAccountExistsDeletesItAgainAndRecordsAProvisioningFailure() throws Exception {
    keycloak.failOn("assignRoles", new KeycloakErrorException("assign failed"));
    String email = freshEmail();

    postUser(body("fails.assign", email, role.getId()))
        .andExpect(status().isBadGateway())
        .andExpect(jsonPath("$.error.code").value("KEYCLOAK_ERROR"));

    assertThat(personWithEmail(email)).isNull(); // the half-created account was deleted again
    assertThat(keycloak.count("deleteUser")).isEqualTo(1);
    List<AdminAuditLog> rows = auditRows();
    assertThat(rows).hasSize(1); // no USER_CREATED row; only the reconciliation row
    AdminAuditLog failure = rows.get(0);
    assertThat(failure.getAction()).isEqualTo("USER_PROVISIONING_FAILED");
    assertThat(failure.getEntityType()).isEqualTo("USER");
    assertThat(failure.getAfter()).contains(email).contains("assign failed");
    assertThat(keycloak.count("sendActionsEmail")).isZero(); // nobody gets a link to a removed account
  }

  @Test
  void attributesKeycloakRefusesAlsoUndoTheCreate() throws Exception {
    // e.g. facility_scope was never declared in the realm's user profile (scripts/setup-realm-attributes.py not run)
    keycloak.failOn("setAttributes", new KeycloakErrorException("attribute not declared"));
    String email = freshEmail();

    postUser(body("fay.refused", email, role.getId())).andExpect(status().isBadGateway());

    assertThat(personWithEmail(email)).isNull();
    assertThat(auditRows()).extracting(AdminAuditLog::getAction).containsExactly("USER_PROVISIONING_FAILED");
  }

  @Test
  void aFailedDeleteWhileUndoingStillRecordsTheProvisioningFailure() throws Exception {
    keycloak.failOn("assignRoles", new KeycloakErrorException("assign failed"));
    keycloak.failOn("deleteUser", new KeycloakErrorException("delete failed too"));
    String email = freshEmail();

    postUser(body("fails.both", email, role.getId())).andExpect(status().isBadGateway());

    assertThat(auditRows()).extracting(AdminAuditLog::getAction).containsExactly("USER_PROVISIONING_FAILED");
    assertThat(personWithEmail(email)).isNotNull(); // the stray account is left, and the audit row says so for the admin to clean up
  }

  @Test
  void aFailedInviteEmailStillReturns201WithAWarningAndIsNotedOnTheAuditRow() throws Exception {
    keycloak.failOn("sendActionsEmail", new KeycloakErrorException("smtp down"));
    String email = freshEmail();

    postUser(body("no.mail", email, role.getId()))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.data.email").value(email))
        .andExpect(jsonPath("$.data.attention").value("INVITE_EXPIRED"))
        .andExpect(jsonPath("$.warnings[0]").value(org.hamcrest.Matchers.containsString("Invitation email could not be sent")));

    FakeRealm.Person saved = personWithEmail(email); // the account, roles and attributes are all in place
    assertThat(saved.roles).hasSize(1);
    assertThat(saved.attributes).containsEntry("facility_scope", "Kigali").doesNotContainKey("cce_invite_sent_at"); // nothing was sent
    AdminAuditLog created = auditRows().stream().filter(r -> "USER_CREATED".equals(r.getAction())).findFirst().orElseThrow();
    assertThat(created.getAfter()).contains("\"inviteEmailSent\"").contains("false");
    assertThat(auditRows()).extracting(AdminAuditLog::getAction).doesNotContain("USER_PROVISIONING_FAILED");
  }

  @Test
  void ifOnlyStampingTheSendTimeFailsTheInviteIsStillReportedAsSent() throws Exception {
    // The email went out; a second setAttributes (the stamp) fails. The first one (facility) must have worked.
    keycloak.failOnNthCall("setAttributes", 2, new KeycloakErrorException("stamp failed"));
    String email = freshEmail();

    postUser(body("stamp.fails", email, role.getId()))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.warnings").doesNotExist());
    assertThat(personWithEmail(email).attributes).doesNotContainKey("cce_invite_sent_at");
  }

  @Test
  void aSuccessfulInviteLeavesNoInviteEmailSentFlagOnTheAuditRow() throws Exception {
    postUser(body("with.mail", freshEmail(), role.getId())).andExpect(status().isCreated());

    AdminAuditLog created = auditRows().stream().filter(r -> "USER_CREATED".equals(r.getAction())).findFirst().orElseThrow();
    assertThat(created.getAfter()).doesNotContain("inviteEmailSent");
  }

  @Test
  void theEndpointRequiresAToken() throws Exception {
    mockMvc.perform(post("/admin/v1/users").contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isUnauthorized());
  }

  @Test
  void theAuditRowRecordsWhoActed() throws Exception {
    postUser(body("fay.audit", freshEmail(), role.getId())).andExpect(status().isCreated());
    AdminAuditLog created = auditRows().stream().filter(r -> "USER_CREATED".equals(r.getAction())).findFirst().orElseThrow();
    assertThat(created.getActorId().toString()).isEqualTo(actor.keycloakId); // the test token's subject
    assertThat(created.getActorUsername()).isEqualTo(actor.username);
  }
}

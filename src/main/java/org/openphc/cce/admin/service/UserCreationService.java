package org.openphc.cce.admin.service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.openphc.cce.admin.audit.AuditAction;
import org.openphc.cce.admin.audit.AuditLogWriter;
import org.openphc.cce.admin.client.KeycloakGateway;
import org.openphc.cce.admin.client.KeycloakUser;
import org.openphc.cce.admin.client.KeycloakUserExistsException;
import org.openphc.cce.admin.client.KeycloakUserSpec;
import org.openphc.cce.admin.config.KeycloakProperties;
import org.openphc.cce.admin.dto.CreateUserRequest;
import org.openphc.cce.admin.dto.UserResponse;
import org.openphc.cce.admin.entity.Role;
import org.openphc.cce.admin.exception.ConflictException;
import org.openphc.cce.admin.exception.KeycloakErrorException;
import org.openphc.cce.admin.exception.ValidationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Creates a person in Keycloak, the only place people live (docs/architecture-overview.md §3.1): the account, its admin-only attributes,
 * its roles in the configured pocket, and the invitation email. If a step after the account exists fails, the half-created account
 * is deleted again, so a failure never leaves a stray person behind.
 */
@Service
public class UserCreationService {

  private static final Logger log = LoggerFactory.getLogger(UserCreationService.class);
  static final List<String> INVITE_ACTIONS = List.of("VERIFY_EMAIL", "UPDATE_PASSWORD");

  private final RoleDirectory roleDirectory;
  private final AuditLogWriter auditLogWriter;
  private final KeycloakGateway keycloak;
  private final KeycloakProperties keycloakProperties;
  private final UserMenuSync userMenuSync;

  public UserCreationService(
      RoleDirectory roleDirectory,
      AuditLogWriter auditLogWriter,
      KeycloakGateway keycloak,
      KeycloakProperties keycloakProperties,
      UserMenuSync userMenuSync) {
    this.roleDirectory = roleDirectory;
    this.auditLogWriter = auditLogWriter;
    this.keycloak = keycloak;
    this.keycloakProperties = keycloakProperties;
    this.userMenuSync = userMenuSync;
  }

  public record Created(UserResponse user, List<String> warnings) {}

  public Created create(CreateUserRequest request, UUID actorId, String ip) {
    // ---- 1. everything that can be rejected before Keycloak is touched ----
    String username = request.username().trim().toLowerCase();
    String email = request.email().trim().toLowerCase();
    String firstName = blankToNull(request.firstName());
    String lastName = blankToNull(request.lastName());
    String facilityScope = blankToNull(request.facilityScope());

    List<UUID> roleIds = new ArrayList<>(new LinkedHashSet<>(request.roleIds()));
    List<Role> roles = roleDirectory.findAllById(roleIds);
    if (roles.size() != roleIds.size()) {
      List<UUID> known = roles.stream().map(Role::getId).toList();
      UUID unknown = roleIds.stream().filter(id -> !known.contains(id)).findFirst().orElseThrow();
      throw new ValidationException("Unknown roleId: " + unknown);
    }
    List<String> roleNames = roles.stream().map(Role::getName).sorted().toList();

    // ---- 2. Keycloak: account, attributes, roles — undone if any step fails ----
    String keycloakId;
    try {
      keycloakId = keycloak.createUser(new KeycloakUserSpec(username, email, firstName, lastName));
    } catch (KeycloakUserExistsException e) {
      throw e.getField() == KeycloakUserExistsException.Field.USERNAME
          ? ConflictException.usernameInUse(username)
          : ConflictException.emailInUse(email);
    } catch (RuntimeException e) {
      throw e instanceof KeycloakErrorException ? e : new KeycloakErrorException("Keycloak user creation failed: " + e.getMessage(), e);
    }

    try {
      if (facilityScope != null) {
        keycloak.setAttributes(keycloakId, Map.of(KeycloakUser.FACILITY_SCOPE, facilityScope));
      }
      keycloak.assignRoles(keycloakId, roleNames);
    } catch (RuntimeException e) {
      undoCreation(actorId, keycloakId, username, email, e, ip);
      throw e instanceof KeycloakErrorException ? e : new KeycloakErrorException("Keycloak could not finish creating the user: " + e.getMessage(), e);
    }

    // The menu copy is derived from the roles: a failure is only logged, and the next re-sync writes it.
    userMenuSync.syncUser(keycloakId);

    Map<String, Object> after = new LinkedHashMap<>();
    after.put("userId", keycloakId);
    after.put("username", username);
    after.put("email", email);
    after.put("roles", roleNames);
    after.put("facilityScope", facilityScope);
    UUID auditId = auditLogWriter.write(actorId, AuditAction.USER_CREATED, "USER", keycloakId, null, after, ip);

    // ---- 3. the invitation email: last, and a failure here is a warning, not a failure ----
    List<String> warnings = new ArrayList<>();
    try {
      keycloak.sendActionsEmail(keycloakId, INVITE_ACTIONS, keycloakProperties.inviteLifespanSeconds());
    } catch (RuntimeException e) {
      log.warn("Invitation email for {} could not be sent: {}", email, e.getMessage());
      warnings.add("Invitation email could not be sent — use Reset Password to resend");
      try {
        auditLogWriter.markInviteEmailFailed(auditId);
      } catch (RuntimeException auditFailure) {
        log.warn("Could not record inviteEmailSent=false on the audit row", auditFailure);
      }
    }

    if (warnings.isEmpty()) {
      try {
        keycloak.setAttributes(keycloakId, Map.of(Attention.INVITE_SENT, Instant.now().toString()));
      } catch (RuntimeException e) {
        // The email went out; only the "sent at" note is missing, so the list may show this person as needing attention later.
        log.warn("Invitation for {} was sent but its send time could not be recorded: {}", email, e.getMessage());
      }
    }

    UserResponse response =
        new UserResponse(
            UUID.fromString(keycloakId),
            username,
            email,
            firstName,
            lastName,
            "ACTIVE",
            roleNames,
            facilityScope,
            false,
            Instant.now().atOffset(java.time.ZoneOffset.UTC),
            warnings.isEmpty() ? Attention.INVITE_PENDING.name() : Attention.INVITE_EXPIRED.name());
    return new Created(response, warnings);
  }

  /** A blank optional field means "not set". */
  private static String blankToNull(String value) {
    return value == null || value.isBlank() ? null : value.trim();
  }

  /** The account exists but a later step failed: remove it and record what happened (in its own transaction). */
  private void undoCreation(UUID actorId, String keycloakId, String username, String email, Exception cause, String ip) {
    try {
      keycloak.deleteUser(keycloakId);
    } catch (RuntimeException deleteFailure) {
      log.error("Could not delete the half-created Keycloak account {} ({})", keycloakId, username, deleteFailure);
    }
    try {
      Map<String, Object> after = new LinkedHashMap<>();
      after.put("keycloakId", keycloakId);
      after.put("username", username);
      after.put("email", email);
      after.put("reason", cause.getMessage());
      auditLogWriter.writeInNewTransaction(actorId, AuditAction.USER_PROVISIONING_FAILED, "USER", keycloakId, null, after, ip);
    } catch (RuntimeException auditFailure) {
      log.error("Could not write USER_PROVISIONING_FAILED for Keycloak account {}", keycloakId, auditFailure);
    }
  }
}

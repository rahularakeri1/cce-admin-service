package org.openphc.cce.admin.service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import org.openphc.cce.admin.audit.AuditAction;
import org.openphc.cce.admin.audit.AuditLogWriter;
import org.openphc.cce.admin.client.KeycloakChangeSet;
import org.openphc.cce.admin.client.KeycloakGateway;
import org.openphc.cce.admin.client.KeycloakUser;
import org.openphc.cce.admin.client.KeycloakUserProfile;
import org.openphc.cce.admin.config.KeycloakProperties;
import org.openphc.cce.admin.dto.ReplaceUserRolesRequest;
import org.openphc.cce.admin.dto.UpdateUserRequest;
import org.openphc.cce.admin.dto.UserResponse;
import org.openphc.cce.admin.entity.Role;
import org.openphc.cce.admin.exception.ConflictException;
import org.openphc.cce.admin.exception.NotFoundException;
import org.openphc.cce.admin.exception.SyncFailedException;
import org.openphc.cce.admin.exception.ValidationException;
import org.openphc.cce.admin.repository.RoleRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Everything done to an existing person: profile, activation, roles, password reset. Keycloak is the only place people live, so every
 * change is made there; changes that take several Keycloak calls are undone if a later call fails (KeycloakChangeSet), and an audit row
 * is written only once the change has succeeded.
 */
@Service
public class UserManagementService {

  private static final Logger log = LoggerFactory.getLogger(UserManagementService.class);

  private final RoleRepository roleRepository;
  private final AuditLogWriter auditLogWriter;
  private final KeycloakGateway keycloak;
  private final KeycloakProperties keycloakProperties;
  private final AdminLockoutGuard lockoutGuard;
  private final UserQueryService queryService;

  public UserManagementService(
      RoleRepository roleRepository,
      AuditLogWriter auditLogWriter,
      KeycloakGateway keycloak,
      KeycloakProperties keycloakProperties,
      AdminLockoutGuard lockoutGuard,
      UserQueryService queryService) {
    this.roleRepository = roleRepository;
    this.auditLogWriter = auditLogWriter;
    this.keycloak = keycloak;
    this.keycloakProperties = keycloakProperties;
    this.lockoutGuard = lockoutGuard;
    this.queryService = queryService;
  }

  public record Result(UserResponse user, List<String> warnings) {}

  // ---------------------------------------------------------------------------------------------
  // PUT /users/:id — profile
  // ---------------------------------------------------------------------------------------------

  public Result updateProfile(UUID id, UpdateUserRequest request, UUID actorId, String ip) {
    KeycloakUser current = find(id);
    assertNotSystem(current);
    String firstName = request.firstName().trim();
    String lastName = request.lastName().trim();
    String email = request.email().trim().toLowerCase();
    String facilityScope = blankToNull(request.facilityScope());
    boolean emailChanged = !email.equalsIgnoreCase(current.email());
    if (emailChanged && keycloak.listUsers().stream().anyMatch(u -> !u.id().equals(current.id()) && email.equalsIgnoreCase(u.email()))) {
      throw ConflictException.emailInUse(email);
    }

    Map<String, Object> before = profileSnapshot(current.firstName(), current.lastName(), current.email(), current.facilityScope());
    AtomicReference<KeycloakUserProfile> previous = new AtomicReference<>();
    KeycloakChangeSet changes =
        new KeycloakChangeSet()
            .add(
                "update profile",
                // a changed email must be re-verified; otherwise leave Keycloak's flag alone
                () -> previous.set(keycloak.updateUser(current.id(), new KeycloakUserProfile(firstName, lastName, email, emailChanged ? Boolean.FALSE : null))),
                () -> keycloak.updateUser(current.id(), previous.get()));
    Map<String, String> scope = new HashMap<>();
    scope.put(KeycloakUser.FACILITY_SCOPE, facilityScope);
    changes.add(
        "set facility scope",
        () -> keycloak.setAttributes(current.id(), scope),
        () -> {
          Map<String, String> restore = new HashMap<>();
          restore.put(KeycloakUser.FACILITY_SCOPE, current.facilityScope());
          keycloak.setAttributes(current.id(), restore);
        });
    run("profile update", changes, current, actorId, ip);

    Map<String, Object> after = profileSnapshot(firstName, lastName, email, facilityScope);
    auditLogWriter.write(actorId, AuditAction.USER_UPDATED, "USER", current.id(), before, after, ip);

    List<String> warnings = new ArrayList<>();
    if (emailChanged) {
      try {
        keycloak.sendActionsEmail(current.id(), List.of("VERIFY_EMAIL"), keycloakProperties.inviteLifespanSeconds());
      } catch (RuntimeException e) {
        log.warn("Verification email for the new address {} could not be sent: {}", email, e.getMessage());
        warnings.add("The new email address was saved, but the verification email could not be sent — use Reset Password to resend");
      }
    }
    return new Result(queryService.get(id), warnings);
  }

  // ---------------------------------------------------------------------------------------------
  // PATCH /users/:id/status — deactivate / reactivate
  // ---------------------------------------------------------------------------------------------

  public UserResponse setStatus(UUID id, String target, UUID actorUserId, String ip) {
    KeycloakUser current = find(id);
    assertNotSystem(current);
    boolean deactivating = "INACTIVE".equalsIgnoreCase(target);
    if (current.enabled() != deactivating) {
      return queryService.get(id); // already there: no Keycloak change, no audit row
    }
    if (deactivating) {
      if (id.equals(actorUserId)) {
        throw ConflictException.cannotDeactivateSelf();
      }
      lockoutGuard.assertNotLastSuperAdmin(current.id());
    }

    KeycloakChangeSet changes =
        new KeycloakChangeSet()
            .add(deactivating ? "disable account" : "enable account", () -> keycloak.setEnabled(current.id(), !deactivating), () -> keycloak.setEnabled(current.id(), deactivating));
    if (deactivating) {
      // Without this, an already-issued refresh token keeps working until it expires.
      changes.add("end sessions", () -> keycloak.logoutUser(current.id()), () -> {});
    }
    run(deactivating ? "deactivation" : "reactivation", changes, current, actorUserId, ip);

    auditLogWriter.write(
        actorUserId,
        deactivating ? AuditAction.USER_DEACTIVATED : AuditAction.USER_REACTIVATED,
        "USER",
        current.id(),
        Map.of("status", current.enabled() ? "ACTIVE" : "INACTIVE"),
        Map.of("status", deactivating ? "INACTIVE" : "ACTIVE"),
        ip);
    return queryService.get(id);
  }

  // ---------------------------------------------------------------------------------------------
  // PUT /users/:id/roles — full-replacement diff (Flow 3)
  // ---------------------------------------------------------------------------------------------

  public UserResponse replaceRoles(UUID id, ReplaceUserRolesRequest request, UUID actorId, String ip) {
    KeycloakUser current = find(id);
    assertNotSystem(current);
    Set<UUID> requested = new LinkedHashSet<>(request.roleIds());
    Map<UUID, Role> known = roleRepository.findAllById(requested).stream().collect(Collectors.toMap(Role::getId, r -> r));
    for (UUID roleId : requested) {
      if (!known.containsKey(roleId)) {
        throw new ValidationException("Unknown roleId: " + roleId);
      }
    }

    List<String> beforeNames = queryService.rolesOf(current.id());
    List<String> afterNames = requested.stream().map(r -> known.get(r).getName()).sorted().toList();
    List<String> added = afterNames.stream().filter(n -> !beforeNames.contains(n)).toList();
    List<String> removed = beforeNames.stream().filter(n -> !afterNames.contains(n)).toList();
    if (added.isEmpty() && removed.isEmpty()) {
      return queryService.get(id); // nothing changed: no Keycloak change, no audit row
    }

    // Read-only Keycloak check before anything is changed (same rule as creation).
    List<String> missing = added.isEmpty() ? List.of() : keycloak.missingRoles(added);
    if (!missing.isEmpty()) {
      throw ConflictException.roleNotSynced(missing);
    }
    if (removed.contains(AdminLockoutGuard.SUPER_ADMIN) && current.enabled()) {
      lockoutGuard.assertNotLastSuperAdmin(current.id());
    }

    KeycloakChangeSet changes = new KeycloakChangeSet();
    // ONLY the delta is touched in Keycloak — a sixth role is one assign call, not six.
    if (!added.isEmpty()) {
      changes.add("assign " + added, () -> keycloak.assignRoles(current.id(), added), () -> keycloak.removeRoles(current.id(), added));
    }
    if (!removed.isEmpty()) {
      changes.add("remove " + removed, () -> keycloak.removeRoles(current.id(), removed), () -> keycloak.assignRoles(current.id(), removed));
    }
    run("role change", changes, current, actorId, ip);

    auditLogWriter.write(
        actorId, AuditAction.USER_ROLES_UPDATED, "USER", current.id(), Map.of("roles", beforeNames), Map.of("roles", afterNames), ip);
    return queryService.get(id);
  }

  // ---------------------------------------------------------------------------------------------
  // POST /users/:id/reset-password — resend or genuine reset
  // ---------------------------------------------------------------------------------------------

  public void resetPassword(UUID id, UUID actorId, String ip) {
    KeycloakUser user = find(id);
    if (!user.enabled()) {
      throw ConflictException.userNotActive(user.username());
    }
    // The email IS the whole operation here, so a failure is a 502 (unlike creation, where it's a warning).
    keycloak.sendActionsEmail(user.id(), UserCreationService.INVITE_ACTIONS, keycloakProperties.inviteLifespanSeconds());
    try {
      keycloak.setAttributes(user.id(), Map.of(Attention.RESET_SENT, Instant.now().toString()));
    } catch (RuntimeException e) {
      log.warn("Could not record when the reset email was sent for {}: {}", user.username(), e.getMessage());
    }
    auditLogWriter.write(actorId, AuditAction.USER_PASSWORD_RESET, "USER", user.id(), null, Map.of("email", user.email()), ip);
  }

  // ---------------------------------------------------------------------------------------------

  /** Applies the Keycloak changes; on failure they have been reversed, and if a reversal failed that is recorded for reconciliation. */
  private void run(String operation, KeycloakChangeSet changes, KeycloakUser subject, UUID actorId, String ip) {
    try {
      changes.execute();
    } catch (RuntimeException e) {
      if (changes.hasUnreversedChanges()) {
        recordDrift(operation, subject, actorId, e, ip);
      }
      throw e instanceof SyncFailedException s ? s : new SyncFailedException("Keycloak " + operation + " failed: " + e.getMessage(), e);
    }
  }

  private void recordDrift(String operation, KeycloakUser subject, UUID actorId, Exception cause, String ip) {
    try {
      Map<String, Object> after = new LinkedHashMap<>();
      after.put("operation", operation);
      after.put("username", subject.username());
      after.put("reason", cause.getMessage());
      after.put("note", "A Keycloak change could not be reversed — check this user in Keycloak");
      auditLogWriter.writeInNewTransaction(actorId, AuditAction.USER_SYNC_FAILED, "USER", subject.id(), null, after, ip);
    } catch (RuntimeException auditFailure) {
      log.error("Could not write USER_SYNC_FAILED for {}", subject.username(), auditFailure);
    }
  }

  /** A system-created account is read-only. Reset-password is deliberately exempt: it changes nothing about the account. */
  private static void assertNotSystem(KeycloakUser user) {
    if (user.isSystem()) {
      throw ConflictException.systemUserImmutable(user.username());
    }
  }

  private KeycloakUser find(UUID id) {
    return keycloak.getUser(id.toString()).orElseThrow(() -> NotFoundException.user(id));
  }

  private static Map<String, Object> profileSnapshot(String firstName, String lastName, String email, String facilityScope) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("firstName", firstName);
    m.put("lastName", lastName);
    m.put("email", email);
    m.put("facilityScope", facilityScope);
    return m;
  }

  private static String blankToNull(String value) {
    return value == null || value.isBlank() ? null : value.trim();
  }
}

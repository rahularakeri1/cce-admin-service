package org.openphc.cce.admin.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.openphc.cce.admin.audit.AuditAction;
import org.openphc.cce.admin.client.KeycloakGateway;
import org.openphc.cce.admin.client.KeycloakUser;
import org.openphc.cce.admin.client.RealmSettings;
import org.openphc.cce.admin.config.KeycloakProperties;
import org.openphc.cce.admin.dto.DashboardResponse;
import org.openphc.cce.admin.dto.DashboardResponse.Activity;
import org.openphc.cce.admin.dto.DashboardResponse.Checks;
import org.openphc.cce.admin.dto.DashboardResponse.FailedChange;
import org.openphc.cce.admin.dto.DashboardResponse.People;
import org.openphc.cce.admin.dto.DashboardResponse.RecentChange;
import org.openphc.cce.admin.dto.DashboardResponse.RoleRef;
import org.openphc.cce.admin.dto.DashboardResponse.Roles;
import org.openphc.cce.admin.entity.AdminAuditLog;
import org.openphc.cce.admin.entity.ApiPermission;
import org.openphc.cce.admin.entity.Role;
import org.openphc.cce.admin.exception.SyncFailedException;
import org.openphc.cce.admin.repository.AdminAuditLogRepository;
import org.openphc.cce.admin.repository.ApiPermissionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.util.AntPathMatcher;

/**
 * The Home dashboard (docs/api-reference.md § Home dashboard, docs/architecture-overview.md §9.15): one read-only summary of
 * people, roles, system checks and recent changes. Nothing is cached and nothing is written. Keycloak failures are a 502 (the
 * realm settings excepted: those become {@code UNKNOWN}); a database failure only blanks the parts read from the database.
 */
@Service
public class DashboardService {

  private static final Logger log = LoggerFactory.getLogger(DashboardService.class);

  /** The two "look at this person in Keycloak" actions (docs/data-dictionary.md §3). */
  static final List<String> FAILURE_ACTIONS =
      List.of(AuditAction.USER_PROVISIONING_FAILED.name(), AuditAction.USER_SYNC_FAILED.name());

  static final Duration FAILURE_WINDOW = Duration.ofDays(30);

  /** The admin console's first call: without a gateway rule for it, a person with an admin tab sees "no access". */
  static final String CONSOLE_FIRST_METHOD = "GET";

  static final String CONSOLE_FIRST_PATH = "/admin/v1/me";

  /** Matches as gateway-service's AuthorizationService does. */
  private static final AntPathMatcher PATHS = new AntPathMatcher();

  private final KeycloakGateway keycloak;
  private final RoleDirectory roleDirectory;
  private final UserAttentionService attentionService;
  private final KeycloakProperties properties;
  private final ApiPermissionRepository permissions;
  private final AdminAuditLogRepository auditLog;
  private final ObjectMapper objectMapper;

  public DashboardService(
      KeycloakGateway keycloak,
      RoleDirectory roleDirectory,
      UserAttentionService attentionService,
      KeycloakProperties properties,
      ApiPermissionRepository permissions,
      AdminAuditLogRepository auditLog,
      ObjectMapper objectMapper) {
    this.keycloak = keycloak;
    this.roleDirectory = roleDirectory;
    this.attentionService = attentionService;
    this.properties = properties;
    this.permissions = permissions;
    this.auditLog = auditLog;
    this.objectMapper = objectMapper;
  }

  public DashboardResponse get() {
    Instant now = Instant.now();

    List<KeycloakUser> users = keycloak.listUsers();
    People people = people(users, now);

    List<Role> roles = roleDirectory.findAll().stream().sorted(Comparator.comparing(Role::getName)).toList();
    List<RoleRef> withoutMembers =
        roles.stream().filter(r -> keycloak.usersInRole(r.getName()).isEmpty()).map(RoleRef::from).toList();
    List<Role> withAdminTab = withAdminTab(roles);

    String database = "UP";
    List<RoleRef> missingConsoleRule = null;
    Activity activity = new Activity(null, null, null);
    try {
      missingConsoleRule = missingConsoleRule(withAdminTab);
      activity = activity(users, roles, now);
    } catch (DataAccessException | TransactionException e) {
      log.warn("Home dashboard: the database could not be read ({})", e.getMessage());
      database = "DOWN";
      missingConsoleRule = null;
      activity = new Activity(null, null, null); // also drops a missingConsoleRule worked out before the failure
    }

    return new DashboardResponse(
        now,
        people,
        new Roles(roles.size(), withoutMembers, missingConsoleRule),
        checks(database),
        activity);
  }

  private People people(List<KeycloakUser> users, Instant now) {
    Map<String, Integer> attention = new LinkedHashMap<>();
    for (Attention a : Attention.values()) {
      attention.put(a.name(), 0);
    }
    int active = 0;
    for (KeycloakUser u : users) {
      if (!u.enabled()) {
        continue; // never counted for attention, as in the Users list
      }
      active++;
      String state = attentionService.forUser(u, now);
      if (state != null) {
        attention.merge(state, 1, Integer::sum);
      }
    }
    return new People(users.size(), active, users.size() - active, attention, users.size() >= KeycloakGateway.READ_LIMIT);
  }

  /** Console roles holding at least one admin console tab (a {@code menu-admin-*} composite on the admin console's client). */
  private List<Role> withAdminTab(List<Role> roles) {
    String adminClient = properties.menuClientId(MenuCatalog.CONSOLE_ADMIN);
    Set<String> adminTabs =
        MenuCatalog.forConsole(MenuCatalog.CONSOLE_ADMIN).stream().map(MenuCatalog.Entry::roleName).collect(Collectors.toSet());
    return roles.stream()
        .filter(r -> keycloak.clientRoleComposites(r.getName(), adminClient).stream().anyMatch(adminTabs::contains))
        .toList();
  }

  private List<RoleRef> missingConsoleRule(List<Role> withAdminTab) {
    if (withAdminTab.isEmpty()) {
      return List.of();
    }
    Set<String> covered =
        permissions.findAllByPermissionNameIn(withAdminTab.stream().map(Role::getName).toList()).stream()
            .filter(DashboardService::letsTheConsoleStart)
            .map(ApiPermission::getPermissionName)
            .collect(Collectors.toSet());
    return withAdminTab.stream().filter(r -> !covered.contains(r.getName())).map(RoleRef::from).toList();
  }

  static boolean letsTheConsoleStart(ApiPermission p) {
    return CONSOLE_FIRST_METHOD.equalsIgnoreCase(p.getHttpMethod())
        && p.getUriPattern() != null
        && PATHS.match(p.getUriPattern(), CONSOLE_FIRST_PATH);
  }

  private Activity activity(List<KeycloakUser> users, List<Role> roles, Instant now) {
    Map<String, String> usernames = new HashMap<>();
    for (KeycloakUser u : users) {
      usernames.put(u.id(), u.username());
    }
    Map<String, String> roleNames = roles.stream().collect(Collectors.toMap(r -> r.getId().toString(), Role::getName, (a, b) -> a));

    List<RecentChange> recent =
        auditLog.findTop10ByOrderByCreatedAtDesc().stream().map(row -> recent(row, usernames, roleNames)).toList();

    var since = now.minus(FAILURE_WINDOW).atOffset(ZoneOffset.UTC);
    List<FailedChange> failed =
        auditLog.findTop20ByActionInAndCreatedAtAfterOrderByCreatedAtDesc(FAILURE_ACTIONS, since).stream()
            .map(row -> failed(row, usernames::containsKey))
            .toList();
    long failedLast30Days = auditLog.countByActionInAndCreatedAtAfter(FAILURE_ACTIONS, since);
    return new Activity(recent, failed, failedLast30Days);
  }

  private RecentChange recent(AdminAuditLog row, Map<String, String> usernames, Map<String, String> roleNames) {
    return new RecentChange(
        row.getId(),
        row.getCreatedAt() == null ? null : row.getCreatedAt().toInstant(),
        row.getActorUsername(),
        row.getAction(),
        row.getEntityType(),
        row.getEntityId(),
        entityLabel(row, usernames, roleNames));
  }

  /** The current username or role name; for one that no longer exists, the name kept in the row; otherwise null. */
  private String entityLabel(AdminAuditLog row, Map<String, String> usernames, Map<String, String> roleNames) {
    String key =
        switch (row.getEntityType() == null ? "" : row.getEntityType()) {
          case "USER" -> "username";
          case "ROLE" -> "name";
          default -> null;
        };
    if (key == null) {
      return null;
    }
    String current = "USER".equals(row.getEntityType()) ? usernames.get(row.getEntityId()) : roleNames.get(row.getEntityId());
    if (current != null) {
      return current;
    }
    String kept = text(row.getAfter(), key);
    return kept != null ? kept : text(row.getBefore(), key);
  }

  private FailedChange failed(AdminAuditLog row, Function<String, Boolean> personExists) {
    String operation =
        AuditAction.USER_PROVISIONING_FAILED.name().equals(row.getAction()) ? "creation" : text(row.getAfter(), "operation");
    return new FailedChange(
        row.getId(),
        row.getCreatedAt() == null ? null : row.getCreatedAt().toInstant(),
        row.getActorUsername(),
        row.getAction(),
        row.getEntityId(),
        text(row.getAfter(), "username"),
        operation,
        text(row.getAfter(), "reason"),
        row.getEntityId() != null && personExists.apply(row.getEntityId()));
  }

  /** A top-level text field of a row's before/after JSON, or null. */
  private String text(String json, String field) {
    if (json == null || json.isBlank()) {
      return null;
    }
    try {
      JsonNode value = objectMapper.readTree(json).get(field);
      return value == null || value.isNull() ? null : value.asText();
    } catch (Exception e) {
      return null;
    }
  }

  private Checks checks(String database) {
    try {
      RealmSettings realm = keycloak.realmSettings();
      return new Checks(database, realm.emailConfigured() ? "SET" : "NOT_SET", realm.bruteForceProtected() ? "ON" : "OFF");
    } catch (SyncFailedException e) {
      log.warn("Home dashboard: the realm settings could not be read ({})", e.getMessage());
      return new Checks(database, "UNKNOWN", "UNKNOWN");
    }
  }
}

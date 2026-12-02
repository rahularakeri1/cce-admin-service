package org.openphc.cce.admin.service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.openphc.cce.admin.client.KeycloakGateway;
import org.openphc.cce.admin.client.KeycloakUser;
import org.openphc.cce.admin.dto.PageMeta;
import org.openphc.cce.admin.dto.UserResponse;
import org.openphc.cce.admin.entity.Role;
import org.openphc.cce.admin.exception.NotFoundException;
import org.openphc.cce.admin.exception.ValidationException;
import org.openphc.cce.admin.repository.RoleRepository;
import org.springframework.stereotype.Service;

/**
 * GET /users: people read from Keycloak (the source of truth), filtered and paged here. Keycloak's own search cannot combine
 * text, status, role and facility in one call, and the console serves tens of users, so everyone is loaded in one call and
 * filtered in memory. Newest first.
 */
@Service
public class UserQueryService {

  static final int DEFAULT_PAGE_SIZE = 20;
  static final int MAX_PAGE_SIZE = 100;

  private final KeycloakGateway keycloak;
  private final RoleRepository roleRepository;
  private final UserAttentionService attentionService;

  public UserQueryService(KeycloakGateway keycloak, RoleRepository roleRepository, UserAttentionService attentionService) {
    this.keycloak = keycloak;
    this.roleRepository = roleRepository;
    this.attentionService = attentionService;
  }

  public record Result(List<UserResponse> users, PageMeta pagination) {}

  public Result list(String status, UUID roleId, String facilityScope, String q, Integer page, Integer pageSize) {
    int pageNo = page == null ? 0 : page;
    int size = pageSize == null ? DEFAULT_PAGE_SIZE : pageSize;
    if (pageNo < 0) {
      throw new ValidationException("page must be 0 or greater");
    }
    if (size < 1 || size > MAX_PAGE_SIZE) {
      throw new ValidationException("pageSize must be between 1 and " + MAX_PAGE_SIZE);
    }
    Boolean enabledFilter = null;
    if (status != null && !status.isBlank()) {
      switch (status.trim().toUpperCase(Locale.ROOT)) {
        case "ACTIVE" -> enabledFilter = true;
        case "INACTIVE" -> enabledFilter = false;
        default -> throw new ValidationException("Unknown status: " + status);
      }
    }
    Role roleFilter = null;
    if (roleId != null) {
      roleFilter = roleRepository.findById(roleId).orElse(null);
      if (roleFilter == null) {
        return new Result(List.of(), new PageMeta(pageNo, size, 0));
      }
    }

    Map<String, List<String>> rolesByUser = rolesByUser();
    String needle = q == null || q.isBlank() ? null : q.trim().toLowerCase(Locale.ROOT);
    String facility = facilityScope == null || facilityScope.isBlank() ? null : facilityScope.trim().toLowerCase(Locale.ROOT);
    final String roleName = roleFilter == null ? null : roleFilter.getName();

    List<KeycloakUser> matching = new ArrayList<>();
    for (KeycloakUser u : keycloak.listUsers()) {
      if (enabledFilter != null && u.enabled() != enabledFilter) continue;
      if (facility != null && (u.facilityScope() == null || !u.facilityScope().toLowerCase(Locale.ROOT).equals(facility))) continue;
      if (roleName != null && !rolesByUser.getOrDefault(u.id(), List.of()).contains(roleName)) continue;
      if (needle != null && !matches(u, needle)) continue;
      matching.add(u);
    }
    matching.sort(
        Comparator.comparing(KeycloakUser::createdAt, Comparator.nullsLast(Comparator.reverseOrder())).thenComparing(KeycloakUser::id));

    int from = Math.min(pageNo * size, matching.size());
    int to = Math.min(from + size, matching.size());
    Instant now = Instant.now();
    List<UserResponse> users =
        matching.subList(from, to).stream()
            .map(u -> UserResponse.from(u, rolesByUser.getOrDefault(u.id(), List.of()), attentionService.forUser(u, now)))
            .toList();
    return new Result(users, new PageMeta(pageNo, size, matching.size()));
  }

  public UserResponse get(UUID id) {
    KeycloakUser user = keycloak.getUser(id.toString()).orElseThrow(() -> NotFoundException.user(id));
    return UserResponse.from(user, rolesOf(user.id()), attentionService.forUser(user, Instant.now()));
  }

  /** A person's roles that this console manages (Keycloak also maps built-ins such as default-roles-*, which are ignored). */
  public List<String> rolesOf(String keycloakUserId) {
    Set<String> managed = new HashSet<>();
    roleRepository.findAll().forEach(r -> managed.add(r.getName()));
    return keycloak.rolesOf(keycloakUserId).stream().filter(managed::contains).sorted().toList();
  }

  /** user id → managed role names, built from "who holds this role" for each role (one call per role, not per person). */
  private Map<String, List<String>> rolesByUser() {
    Map<String, List<String>> byUser = new HashMap<>();
    for (Role role : roleRepository.findAll()) {
      for (String userId : keycloak.usersInRole(role.getName())) {
        byUser.computeIfAbsent(userId, k -> new ArrayList<>()).add(role.getName());
      }
    }
    byUser.values().forEach(names -> names.sort(String::compareTo));
    return byUser;
  }

  private static boolean matches(KeycloakUser u, String needle) {
    return contains(u.username(), needle) || contains(u.email(), needle) || contains(u.firstName(), needle) || contains(u.lastName(), needle);
  }

  private static boolean contains(String value, String needle) {
    return value != null && value.toLowerCase(Locale.ROOT).contains(needle);
  }
}

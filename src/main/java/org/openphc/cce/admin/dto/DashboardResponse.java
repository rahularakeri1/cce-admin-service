package org.openphc.cce.admin.dto;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.openphc.cce.admin.entity.Role;

/**
 * The Home dashboard: {@code GET /admin/v1/dashboard} (docs/api-reference.md § Home dashboard). The parts read from the database
 * are {@code null} when it could not be read ({@code checks.database = DOWN}); they are written as {@code null}, not left out.
 */
public record DashboardResponse(Instant generatedAt, People people, Roles roles, Checks checks, Activity activity) {

  /**
   * @param attention how many people are in each attention state, always all four keys
   * @param capped Keycloak returned its read limit of people: there may be more, and every count is then a lower bound
   */
  public record People(int total, int active, int inactive, Map<String, Integer> attention, boolean capped) {}

  /** @param missingConsoleRule null when the database could not be read */
  public record Roles(int total, List<RoleRef> withoutMembers, List<RoleRef> missingConsoleRule) {}

  public record RoleRef(UUID id, String name, String displayName) {
    public static RoleRef from(Role role) {
      return new RoleRef(role.getId(), role.getName(), role.getDisplayName());
    }
  }

  /**
   * @param database {@code UP} or {@code DOWN}
   * @param email {@code SET}, {@code NOT_SET} or {@code UNKNOWN}
   * @param bruteForceProtection {@code ON}, {@code OFF} or {@code UNKNOWN}
   */
  public record Checks(String database, String email, String bruteForceProtection) {}

  /** Every field is null when the database could not be read. */
  public record Activity(List<RecentChange> recent, List<FailedChange> failed, Long failedLast30Days) {}

  /** @param entityLabel the current username or role name, else the one kept in the row, else null */
  public record RecentChange(
      UUID id,
      Instant createdAt,
      String actorUsername,
      String action,
      String entityType,
      String entityId,
      String entityLabel) {}

  /**
   * @param operation {@code creation}, or the operation a {@code USER_SYNC_FAILED} row recorded
   * @param personExists whether Keycloak has a person with {@code entityId} now
   */
  public record FailedChange(
      UUID id,
      Instant createdAt,
      String actorUsername,
      String action,
      String entityId,
      String username,
      String operation,
      String reason,
      boolean personExists) {}
}

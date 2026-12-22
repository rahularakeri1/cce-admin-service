package org.openphc.cce.admin.service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.openphc.cce.admin.entity.ApiPermission;
import org.openphc.cce.admin.entity.Role;
import org.openphc.cce.admin.repository.ApiPermissionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * At startup, rewrites the generated gateway rows of every non-system console role that already has some, when they no longer
 * match the role's screens (a release changed what a screen calls; docs/architecture-overview.md §3.6). Best effort: a failure is
 * logged and never stops the service. No Keycloak write and no audit row, only one INFO line per role fixed. A role made before
 * screens existed has no generated rows and is left alone; its first save on the Access tab writes them. Only one replica runs
 * it at a time, by a PostgreSQL advisory lock taken for the length of the transaction.
 */
@Component
public class AccessRepair {

  private static final Logger log = LoggerFactory.getLogger(AccessRepair.class);

  /** The advisory lock key of this repair ("ACCESS" in ASCII hex), shared by every replica. */
  static final long LOCK_KEY = 0x414343455353L;

  private final RoleDirectory roles;
  private final ApiPermissionRepository permissionRepository;
  private final GeneratedRows generatedRows;
  private final JdbcTemplate jdbc;
  private final TransactionTemplate transaction;

  public AccessRepair(
      RoleDirectory roles,
      ApiPermissionRepository permissionRepository,
      GeneratedRows generatedRows,
      JdbcTemplate jdbc,
      TransactionTemplate transaction) {
    this.roles = roles;
    this.permissionRepository = permissionRepository;
    this.generatedRows = generatedRows;
    this.jdbc = jdbc;
    this.transaction = transaction;
  }

  /** {@code @Order} on the method: Spring orders event listeners by it, not by the class. After {@link RoleBootstrap}. */
  @EventListener(ApplicationReadyEvent.class)
  @Order(3)
  public void onStartup() {
    try {
      run();
    } catch (RuntimeException e) {
      log.warn("Could not check the roles' generated gateway rows (the next start retries): {}", e.getMessage());
    }
  }

  /** Repairs the roles out of step; returns the names fixed (empty if the lock was taken by another replica). Throws on failure. */
  public List<String> run() {
    List<String> fixed = transaction.execute(status -> {
      Boolean locked = jdbc.queryForObject("select pg_try_advisory_xact_lock(?)", Boolean.class, LOCK_KEY);
      if (!Boolean.TRUE.equals(locked)) {
        log.info("Another replica is repairing the roles' gateway rows; skipped");
        return List.<String>of();
      }
      return repairAll();
    });
    return fixed == null ? List.of() : fixed;
  }

  private List<String> repairAll() {
    List<Role> managed = roles.findAll().stream().filter(r -> !r.isSystem()).toList();
    if (managed.isEmpty()) {
      return List.of();
    }
    Map<String, List<ApiPermission>> rowsByRole = new LinkedHashMap<>();
    managed.forEach(r -> rowsByRole.put(r.getName(), new java.util.ArrayList<>()));
    permissionRepository.findAllByPermissionNameIn(rowsByRole.keySet()).forEach(p -> rowsByRole.get(p.getPermissionName()).add(p));

    List<String> fixed = new java.util.ArrayList<>();
    for (Role role : managed) {
      List<ApiPermission> rows = rowsByRole.get(role.getName());
      if (rows.stream().noneMatch(GeneratedRows::isGenerated)) {
        continue; // made before screens existed: its first save writes the rows
      }
      List<String> keys = ScreenCatalog.withImplied(role.getScreenKeys());
      GeneratedRows.Plan plan = generatedRows.plan(role.getName(), keys, rows, Set.of());
      if (plan.delete().isEmpty() && plan.save().isEmpty()) {
        continue;
      }
      generatedRows.apply(plan);
      fixed.add(role.getName());
      log.info(
          "Repaired the generated gateway rows of role {}: {} added, {} removed",
          role.getName(), plan.added().size(), plan.removed().size());
    }
    return fixed;
  }
}

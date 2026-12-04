package org.openphc.cce.admin.repository;

import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import org.openphc.cce.admin.entity.AdminAuditLog;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.transaction.annotation.Transactional;

public interface AdminAuditLogRepository extends JpaRepository<AdminAuditLog, UUID> {

  /** The Home dashboard's "Recent changes": the newest 10 rows. */
  List<AdminAuditLog> findTop10ByOrderByCreatedAtDesc();

  /** The Home dashboard's failed changes: the newest 20 rows with one of these actions since a moment. */
  List<AdminAuditLog> findTop20ByActionInAndCreatedAtAfterOrderByCreatedAtDesc(Collection<String> actions, OffsetDateTime after);

  long countByActionInAndCreatedAtAfter(Collection<String> actions, OffsetDateTime after);

  /** For test cleanup only — production never deletes audit rows (docs/data-dictionary.md §1.1). */
  @Transactional
  void deleteAllByActorId(UUID actorId);
}

package org.openphc.cce.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.openphc.cce.admin.audit.AuditAction;
import org.openphc.cce.admin.audit.AuditLogWriter;
import org.openphc.cce.admin.entity.AdminAuditLog;
import org.openphc.cce.admin.repository.AdminAuditLogRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Runs against the real local database (deploy-scripts/local) — no mocking of the database, per this
 * service's own testability convention (docs/architecture-overview.md §9). People and roles in Keycloak are
 * the in-memory test fake (testsupport/FakeRealm).
 */
@SpringBootTest
@AutoConfigureMockMvc
class AdminServiceIntegrationTest {

  @Autowired private MockMvc mockMvc;
  @Autowired private AuditLogWriter auditLogWriter;
  @Autowired private AdminAuditLogRepository auditLogRepository;

  private UUID actorId;

  @AfterEach
  void cleanup() {
    if (actorId != null) {
      auditLogRepository.deleteAllByActorId(actorId);
    }
  }

  @Test
  void healthIsUnauthenticatedAndReportsUp() throws Exception {
    mockMvc
        .perform(get("/admin/v1/health"))
        .andExpect(status().isOk())
        .andExpect(content().json("{\"status\":\"UP\"}"));
  }

  @Test
  void protectedPathWithNoTokenReturns401() throws Exception {
    mockMvc.perform(get("/admin/v1/users")).andExpect(status().isUnauthorized());
  }

  @Test
  void auditLogWriterWritesExactlyOneRow() {
    // Cleaned up in @AfterEach: production never deletes audit rows, but a test must not leave any.
    // There is no users table any more, so any id is a valid actor (a script or a test has no request to snapshot from).
    actorId = UUID.randomUUID();
    String entityId = UUID.randomUUID().toString();

    auditLogWriter.write(actorId, AuditAction.USER_CREATED, "USER", entityId, null, Map.of("username", "audit-test-user"), "127.0.0.1");

    List<AdminAuditLog> rows = auditLogRepository.findAll();
    assertThat(rows)
        .filteredOn(row -> actorId.equals(row.getActorId()))
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.getAction()).isEqualTo("USER_CREATED");
              assertThat(row.getEntityId()).isEqualTo(entityId);
              assertThat(row.getActorUsername()).isNull(); // outside a request, the id is all that is known
            });
  }
}

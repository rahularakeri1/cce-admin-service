package org.openphc.cce.admin;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

/** What the migrations left in the real local ccedb (Flyway applies them at context start). */
@SpringBootTest
class SeedMigrationsIntegrationTest {

  @Autowired private JdbcTemplate jdbc;

  @Test
  void v5GivesSuperAdminExactlyGetAndPostOnProtocolDefinitions() {
    List<Map<String, Object>> rows =
        jdbc.queryForList(
            "select http_method, uri_pattern, resource_category from api_permissions"
                + " where permission_name = 'SUPER_ADMIN' and uri_pattern like '/v1/protocol/%' order by http_method");

    assertThat(rows).hasSize(2);
    assertThat(rows)
        .extracting(r -> r.get("http_method") + " " + r.get("uri_pattern"))
        .containsExactly("GET /v1/protocol/protocol-definitions/**", "POST /v1/protocol/protocol-definitions/**");
    assertThat(rows).allSatisfy(r -> assertThat(r.get("resource_category")).isEqualTo("Protocol"));
  }

  @Test
  void v9DroppedTheMenuTablesTheMenusLiveInKeycloakNow() {
    assertThat(
            jdbc.queryForList(
                "select table_name from information_schema.tables where table_schema = 'public'"
                    + " and table_name in ('menus', 'role_menus', 'users', 'user_roles')",
                String.class))
        .isEmpty();
    // what this service still owns
    assertThat(
            jdbc.queryForList(
                "select table_name from information_schema.tables where table_schema = 'public'"
                    + " and table_name in ('roles', 'admin_audit_log')",
                String.class))
        .containsExactlyInAnyOrder("roles", "admin_audit_log");
  }
}

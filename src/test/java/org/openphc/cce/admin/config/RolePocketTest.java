package org.openphc.cce.admin.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class RolePocketTest {

  @Test
  void realmRolesIsTheDefaultShape() {
    RolePocket p = new RolePocket("realm_access.roles");
    assertThat(p.kind()).isEqualTo(RolePocket.Kind.REALM);
    assertThat(p.clientId()).isNull();
  }

  @Test
  void clientRolesNameTheirClient() {
    RolePocket p = new RolePocket("resource_access.gateway-service.roles");
    assertThat(p.kind()).isEqualTo(RolePocket.Kind.CLIENT);
    assertThat(p.clientId()).isEqualTo("gateway-service");
  }

  @Test
  void anythingElseRefusesToStart() {
    for (String bad : new String[] {"", "roles", "realm_access", "resource_access.roles", "resource_access..roles", "realm_access.groups", "a.b.c.d"}) {
      assertThatThrownBy(() -> new RolePocket(bad)).isInstanceOf(IllegalStateException.class);
    }
  }
}

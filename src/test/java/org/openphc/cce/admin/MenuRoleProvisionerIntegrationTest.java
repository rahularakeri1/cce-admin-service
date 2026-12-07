package org.openphc.cce.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.openphc.cce.admin.exception.KeycloakErrorException;
import org.openphc.cce.admin.service.MenuCatalog;
import org.openphc.cce.admin.service.MenuRoleProvisioner;
import org.openphc.cce.admin.service.MenuRoles;
import org.openphc.cce.admin.testsupport.FakeKeycloak;
import org.openphc.cce.admin.testsupport.FakeRealm;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * The startup step that keeps the menus in Keycloak complete (docs/architecture-overview.md §9.13): the menu roles exist and
 * SUPER_ADMIN holds every page. Keycloak is the in-memory fake, reset before every test.
 */
@SpringBootTest
class MenuRoleProvisionerIntegrationTest {

  private static final List<String> ALL_KEYS = MenuCatalog.all().stream().map(MenuCatalog.Entry::key).toList();

  @Autowired private MenuRoleProvisioner provisioner;
  @Autowired private MenuRoles menuRoles;
  @Autowired private FakeRealm realm;
  @Autowired private FakeKeycloak keycloak;

  @BeforeEach
  void setUp() {
    realm.clear(); // a fresh realm: no menu roles, SUPER_ADMIN holds nothing
    keycloak.reset();
  }

  @AfterEach
  void cleanUp() {
    keycloak.reset();
    realm.clear();
  }

  @Test
  void aFreshRealmGetsTheMenuRolesAndSuperAdminHoldsEveryPage() {
    provisioner.run();

    for (MenuCatalog.Entry e : MenuCatalog.all()) {
      String client = e.console().equals(MenuCatalog.CONSOLE_ADMIN) ? "cce-admin-ui" : "cce-insights-ui";
      assertThat(realm.clientRoleExists(client, e.roleName())).as(e.roleName()).isTrue();
    }
    assertThat(menuRoles.keysOf("SUPER_ADMIN")).isEqualTo(ALL_KEYS);
  }

  @Test
  void runningAgainChangesNothing_andOtherRolesAreNeverTouched() {
    provisioner.run();
    realm.addRole("SOME_ROLE");
    menuRoles.replace("SOME_ROLE", List.of("dashboard"));

    provisioner.run();

    assertThat(menuRoles.keysOf("SOME_ROLE")).containsExactly("dashboard");
    assertThat(menuRoles.keysOf("SUPER_ADMIN")).isEqualTo(ALL_KEYS);
  }

  @Test
  void aPageSuperAdminLacksIsAddedOnTheNextStart() {
    provisioner.run();
    realm.removeComposite("SUPER_ADMIN", "cce-insights-ui", "menu-events"); // e.g. a page new in this release

    provisioner.run();

    assertThat(menuRoles.keysOf("SUPER_ADMIN")).isEqualTo(ALL_KEYS);
  }

  @Test
  void aKeycloakFailureAtStartupIsLoggedAndDoesNotStopTheService() {
    keycloak.failOn("ensureClientRole", new KeycloakErrorException("keycloak down"));

    assertThatCode(provisioner::onStartup).doesNotThrowAnyException();
    assertThat(menuRoles.keysOf("SUPER_ADMIN")).isEmpty();

    keycloak.reset();
    provisioner.onStartup(); // the next start retries
    assertThat(menuRoles.keysOf("SUPER_ADMIN")).isEqualTo(ALL_KEYS);
  }
}

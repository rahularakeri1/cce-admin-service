package org.openphc.cce.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.openphc.cce.admin.entity.Menu;
import org.openphc.cce.admin.entity.Role;
import org.openphc.cce.admin.entity.RoleMenu;
import org.openphc.cce.admin.exception.SyncFailedException;
import org.openphc.cce.admin.repository.MenuRepository;
import org.openphc.cce.admin.repository.RoleMenuRepository;
import org.openphc.cce.admin.repository.RoleRepository;
import org.openphc.cce.admin.service.MenuCatalog;
import org.openphc.cce.admin.service.MenuRoleProvisioner;
import org.openphc.cce.admin.service.MenuRoles;
import org.openphc.cce.admin.testsupport.FakeKeycloak;
import org.openphc.cce.admin.testsupport.FakeRealm;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * The startup step that puts the menus into Keycloak (docs/design-keycloak-menus.md §7): the menu roles, the one-time copy of
 * the old role_menus table, and SUPER_ADMIN holding every page. Keycloak is the in-memory fake, reset before every test; the
 * old tables are the real local database and are only read (a test role and its rows are removed afterwards).
 */
@SpringBootTest
class MenuRoleProvisionerIntegrationTest {

  private static final List<String> ALL_KEYS = MenuCatalog.all().stream().map(MenuCatalog.Entry::key).toList();

  @Autowired private MenuRoleProvisioner provisioner;
  @Autowired private MenuRoles menuRoles;
  @Autowired private FakeRealm realm;
  @Autowired private FakeKeycloak keycloak;
  @Autowired private RoleRepository roleRepository;
  @Autowired private MenuRepository menuRepository;
  @Autowired private RoleMenuRepository roleMenuRepository;

  private Role testRole;

  @BeforeEach
  void setUp() {
    realm.clear(); // a fresh realm: no menu roles, SUPER_ADMIN holds nothing
    keycloak.reset();
    testRole = new Role();
    testRole.setId(UUID.randomUUID());
    testRole.setName("TEST_COPY_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase());
    testRole.setDisplayName("Copy test");
    roleRepository.saveAndFlush(testRole);
    for (String key : List.of("facilities", "admin-protocols")) {
      roleMenuRepository.save(new RoleMenu(testRole.getId(), menuId(key)));
    }
    roleMenuRepository.flush();
  }

  @AfterEach
  void cleanUp() {
    roleRepository.deleteById(testRole.getId()); // its role_menus rows go with it
    keycloak.reset();
    realm.clear();
  }

  private UUID menuId(String key) {
    return menuRepository.findAll().stream().filter(m -> m.getMenuKey().equals(key)).map(Menu::getId).findFirst().orElseThrow();
  }

  @Test
  void theFirstRunCreatesTheMenuRolesAndCopiesEachRolesMenusFromTheOldTable() {
    provisioner.run();

    for (MenuCatalog.Entry e : MenuCatalog.all()) {
      String client = e.console().equals(MenuCatalog.CONSOLE_ADMIN) ? "cce-admin-ui" : "cce-insights-ui";
      assertThat(realm.clientRoleExists(client, e.roleName())).as(e.roleName()).isTrue();
    }
    assertThat(realm.roleExists(testRole.getName())).isTrue(); // created in Keycloak to hold its menus
    assertThat(menuRoles.keysOf(testRole.getName())).containsExactly("facilities", "admin-protocols");
    assertThat(menuRoles.keysOf("SUPER_ADMIN")).isEqualTo(ALL_KEYS);
  }

  @Test
  void laterRunsNeverCopyAgain_soAChangeMadeSinceStays() {
    provisioner.run();
    menuRoles.replace(testRole.getName(), List.of("dashboard")); // an admin changed the role's menus

    provisioner.run();

    assertThat(menuRoles.keysOf(testRole.getName())).containsExactly("dashboard");
  }

  @Test
  void aPageSuperAdminLacksIsAddedOnTheNextStart() {
    provisioner.run();
    realm.removeComposite("SUPER_ADMIN", "cce-insights-ui", "menu-events"); // e.g. a page new in this release

    provisioner.run();

    assertThat(menuRoles.keysOf("SUPER_ADMIN")).isEqualTo(ALL_KEYS);
    assertThat(menuRoles.keysOf(testRole.getName())).containsExactly("facilities", "admin-protocols"); // untouched
  }

  @Test
  void aKeycloakFailureAtStartupIsLoggedAndDoesNotStopTheService() {
    keycloak.failOn("ensureClientRole", new SyncFailedException("keycloak down"));

    assertThatCode(provisioner::onStartup).doesNotThrowAnyException();
    assertThat(menuRoles.keysOf("SUPER_ADMIN")).isEmpty();

    keycloak.reset();
    provisioner.onStartup(); // the next start retries
    assertThat(menuRoles.keysOf("SUPER_ADMIN")).isEqualTo(ALL_KEYS);
  }
}

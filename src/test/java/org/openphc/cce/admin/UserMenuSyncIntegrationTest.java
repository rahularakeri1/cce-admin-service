package org.openphc.cce.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.openphc.cce.admin.exception.KeycloakErrorException;
import org.openphc.cce.admin.service.MenuCatalog;
import org.openphc.cce.admin.service.RoleBootstrap;
import org.openphc.cce.admin.service.RoleMenus;
import org.openphc.cce.admin.service.UserMenuSync;
import org.openphc.cce.admin.testsupport.FakeKeycloak;
import org.openphc.cce.admin.testsupport.FakeRealm;
import org.openphc.cce.admin.testsupport.TestAccounts;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * Menus in Keycloak (docs/architecture-overview.md §3.3): SUPER_ADMIN holds every menu after a start, and each user's menu copy
 * (cce_insights_menus, cce_admin_menus) follows their roles' cce_menus. Keycloak is the in-memory fake, reset before every test.
 */
@SpringBootTest
class UserMenuSyncIntegrationTest {

  private static final List<String> ALL_KEYS = MenuCatalog.all().stream().map(MenuCatalog.Entry::key).toList();
  private static final List<String> INSIGHTS_KEYS =
      MenuCatalog.forConsole(MenuCatalog.CONSOLE_INSIGHTS).stream().map(MenuCatalog.Entry::key).toList();
  private static final List<String> ADMIN_KEYS =
      MenuCatalog.forConsole(MenuCatalog.CONSOLE_ADMIN).stream().map(MenuCatalog.Entry::key).toList();

  @Autowired private RoleBootstrap roleBootstrap;
  @Autowired private RoleMenus roleMenus;
  @Autowired private UserMenuSync sync;
  @Autowired private FakeRealm realm;
  @Autowired private FakeKeycloak keycloak;

  @BeforeEach
  void setUp() {
    realm.clear(); // a fresh realm: SUPER_ADMIN holds no menus yet
    keycloak.reset();
  }

  @AfterEach
  void cleanUp() {
    keycloak.reset();
    realm.clear();
  }

  private TestAccounts accounts() {
    return new TestAccounts(realm);
  }

  // ---- SUPER_ADMIN at startup --------------------------------------------------------------------

  @Test
  void atStartupSuperAdminGetsEveryMenu_andRunningAgainChangesNothing() {
    roleBootstrap.run();
    assertThat(roleMenus.keysOf("SUPER_ADMIN")).isEqualTo(ALL_KEYS);

    keycloak.reset();
    roleBootstrap.run();
    assertThat(keycloak.count("setRoleAttributeValues")).isZero();
  }

  @Test
  void aMenuSuperAdminLacksIsAddedOnTheNextStart_otherRolesAreNeverTouched() {
    roleBootstrap.run();
    realm.addConsoleRole("SOME_ROLE", "Some role", null, false);
    roleMenus.replace("SOME_ROLE", List.of("dashboard"));
    roleMenus.replace("SUPER_ADMIN", ALL_KEYS.stream().filter(k -> !k.equals("events")).toList()); // e.g. new in a release

    roleBootstrap.run();

    assertThat(roleMenus.keysOf("SUPER_ADMIN")).isEqualTo(ALL_KEYS);
    assertThat(roleMenus.keysOf("SOME_ROLE")).containsExactly("dashboard");
  }

  @Test
  void aKeycloakFailureAtStartupIsLoggedAndDoesNotStopTheService() {
    keycloak.failOn("listRoles", new KeycloakErrorException("keycloak down"));
    keycloak.failOn("findRole", new KeycloakErrorException("keycloak down"));

    assertThatCode(roleBootstrap::onStartup).doesNotThrowAnyException();
    assertThatCode(sync::onStartup).doesNotThrowAnyException();

    keycloak.reset();
    roleBootstrap.onStartup(); // the next start retries
    assertThat(roleMenus.keysOf("SUPER_ADMIN")).isEqualTo(ALL_KEYS);
  }

  @Test
  void aStoredKeyTheCatalogDoesNotKnowIsIgnored() {
    realm.addConsoleRole("OLD_ROLE", "Old", null, false).values.put(RoleMenus.ATTR_MENUS, List.of("admin-menus", "dashboard"));

    assertThat(roleMenus.keysOf("OLD_ROLE")).containsExactly("dashboard");
  }

  // ---- the users' copies ---------------------------------------------------------------------------

  @Test
  void theResyncWritesEachUsersMenus_splitByConsole_unionOfTheirRoles_inCatalogOrder() {
    roleBootstrap.run();
    realm.addConsoleRole("ANALYST", "Analyst", null, false);
    roleMenus.replace("ANALYST", List.of("events", "dashboard"));
    realm.addConsoleRole("PROTOCOL_MANAGER", "Protocol manager", null, false);
    roleMenus.replace("PROTOCOL_MANAGER", List.of("admin-protocols", "compliance"));
    FakeRealm.Person admin = accounts().superAdmin("sa");
    FakeRealm.Person both = accounts().activeUser("both");
    accounts().grant(both, "ANALYST");
    accounts().grant(both, "PROTOCOL_MANAGER");

    int written = sync.syncAll();

    assertThat(written).isEqualTo(2);
    assertThat(admin.values.get(UserMenuSync.ATTR_INSIGHTS_MENUS)).isEqualTo(INSIGHTS_KEYS);
    assertThat(admin.values.get(UserMenuSync.ATTR_ADMIN_MENUS)).isEqualTo(ADMIN_KEYS);
    assertThat(both.values.get(UserMenuSync.ATTR_INSIGHTS_MENUS)).containsExactly("dashboard", "compliance", "events");
    assertThat(both.values.get(UserMenuSync.ATTR_ADMIN_MENUS)).containsExactly("admin-protocols");
  }

  @Test
  void onlyCopiesThatDifferAreWritten() {
    realm.addConsoleRole("ANALYST", "Analyst", null, false);
    roleMenus.replace("ANALYST", List.of("dashboard"));
    FakeRealm.Person user = accounts().activeUser("same");
    accounts().grant(user, "ANALYST");
    sync.syncAll();
    keycloak.reset();

    assertThat(sync.syncAll()).isZero();
    assertThat(keycloak.count("setAttributeValues")).isZero();
  }

  @Test
  void aCopyIsRemovedFromAUserWhoNoLongerHoldsAConsoleRole_andAHandEditIsOverwritten() {
    realm.addConsoleRole("ANALYST", "Analyst", null, false);
    roleMenus.replace("ANALYST", List.of("dashboard"));
    FakeRealm.Person former = accounts().activeUser("former");
    former.values.put(UserMenuSync.ATTR_INSIGHTS_MENUS, List.of("dashboard")); // left over from a role taken away in Keycloak
    FakeRealm.Person edited = accounts().activeUser("edited");
    accounts().grant(edited, "ANALYST");
    edited.values.put(UserMenuSync.ATTR_INSIGHTS_MENUS, List.of("ingestion")); // changed by hand in Keycloak

    sync.syncAll();

    assertThat(former.values).isEmpty();
    assertThat(edited.values.get(UserMenuSync.ATTR_INSIGHTS_MENUS)).containsExactly("dashboard");
  }

  @Test
  void aNonConsoleRoleGivesNoMenus() {
    realm.addRole("offline_access").values.put(RoleMenus.ATTR_MENUS, List.of("dashboard"));
    FakeRealm.Person user = accounts().activeUser("plain");
    accounts().grant(user, "offline_access");

    sync.syncAll();

    assertThat(user.values).isEmpty();
  }

  @Test
  void oneFailedUserWriteIsSkipped_theOthersAreWritten_andTheNextResyncFixesIt() {
    realm.addConsoleRole("ANALYST", "Analyst", null, false);
    roleMenus.replace("ANALYST", List.of("dashboard"));
    FakeRealm.Person first = accounts().activeUser("first");
    FakeRealm.Person second = accounts().activeUser("second");
    accounts().grant(first, "ANALYST");
    accounts().grant(second, "ANALYST");
    keycloak.failOnNthCall("setAttributeValues", 1, new KeycloakErrorException("keycloak down"));

    assertThat(sync.syncAll()).isEqualTo(1);

    keycloak.reset();
    assertThat(sync.syncAll()).isEqualTo(1);
    assertThat(first.values.get(UserMenuSync.ATTR_INSIGHTS_MENUS)).containsExactly("dashboard");
    assertThat(second.values.get(UserMenuSync.ATTR_INSIGHTS_MENUS)).containsExactly("dashboard");
  }

  @Test
  void syncHoldersOfTouchesOnlyThatRolesHolders_andSyncUserOnlyThatUser() {
    realm.addConsoleRole("ANALYST", "Analyst", null, false);
    realm.addConsoleRole("VIEWER", "Viewer", null, false);
    roleMenus.replace("ANALYST", List.of("dashboard"));
    roleMenus.replace("VIEWER", List.of("events"));
    FakeRealm.Person analyst = accounts().activeUser("analyst");
    FakeRealm.Person viewer = accounts().activeUser("viewer");
    accounts().grant(analyst, "ANALYST");
    accounts().grant(viewer, "VIEWER");

    sync.syncHoldersOf("ANALYST");
    assertThat(analyst.values.get(UserMenuSync.ATTR_INSIGHTS_MENUS)).containsExactly("dashboard");
    assertThat(viewer.values).isEmpty();

    sync.syncUser(viewer.keycloakId);
    assertThat(viewer.values.get(UserMenuSync.ATTR_INSIGHTS_MENUS)).containsExactly("events");
  }

  @Test
  void syncHoldersOfAndSyncUserNeverThrow() {
    keycloak.failOn("usersInRole", new KeycloakErrorException("keycloak down"));
    keycloak.failOn("listRoles", new KeycloakErrorException("keycloak down"));

    assertThatCode(() -> sync.syncHoldersOf("SUPER_ADMIN")).doesNotThrowAnyException();
    assertThatCode(() -> sync.syncUser("no-such-user")).doesNotThrowAnyException();
  }
}

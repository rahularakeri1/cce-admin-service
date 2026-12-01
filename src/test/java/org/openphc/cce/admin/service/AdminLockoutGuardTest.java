package org.openphc.cce.admin.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.openphc.cce.admin.exception.ConflictException;
import org.openphc.cce.admin.testsupport.FakeKeycloak;
import org.openphc.cce.admin.testsupport.FakeRealm;
import org.openphc.cce.admin.testsupport.TestAccounts;

/** Unit-tested on a private in-memory realm, so "the last one" can be staged exactly. */
class AdminLockoutGuardTest {

  private final FakeRealm realm = new FakeRealm();
  private final AdminLockoutGuard guard = new AdminLockoutGuard(new FakeKeycloak(realm));
  private final TestAccounts accounts = new TestAccounts(realm);

  @Test
  void refusesWhenThePersonIsTheOnlyActiveSuperAdmin() {
    FakeRealm.Person only = accounts.superAdmin("only");
    accounts.superAdmin("off").enabled = false; // a deactivated SUPER_ADMIN does not count as a way back in

    assertThatThrownBy(() -> guard.assertNotLastSuperAdmin(only.keycloakId))
        .isInstanceOfSatisfying(ConflictException.class, e -> assertThat(e.getCode()).isEqualTo("LAST_SUPER_ADMIN"));
  }

  @Test
  void allowsWhenAnotherActiveSuperAdminRemains() {
    FakeRealm.Person first = accounts.superAdmin("first");
    accounts.superAdmin("second");

    assertThatCode(() -> guard.assertNotLastSuperAdmin(first.keycloakId)).doesNotThrowAnyException();
  }

  @Test
  void allowsWhenThePersonIsNotASuperAdminAtAll() {
    accounts.superAdmin("someone-else"); // the only one, but irrelevant to this person
    FakeRealm.Person plain = accounts.activeUser("plain");

    assertThatCode(() -> guard.assertNotLastSuperAdmin(plain.keycloakId)).doesNotThrowAnyException();
  }

  @Test
  void allowsWhenKeycloakHasNoSuperAdminRoleHolders() {
    FakeRealm.Person plain = accounts.activeUser("plain");
    realm.removeRole("SUPER_ADMIN");

    assertThatCode(() -> guard.assertNotLastSuperAdmin(plain.keycloakId)).doesNotThrowAnyException();
  }
}

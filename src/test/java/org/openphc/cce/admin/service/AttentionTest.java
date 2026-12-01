package org.openphc.cce.admin.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.openphc.cce.admin.client.KeycloakUser;

class AttentionTest {

  private static final Instant NOW = Instant.parse("2026-12-01T12:00:00Z");
  private static final Duration LIFESPAN = Duration.ofHours(72);

  private static KeycloakUser user(boolean enabled, boolean verified, boolean hasPassword, Instant created, Map<String, String> attrs) {
    return new KeycloakUser("id", "u", "u@example.org", "F", "L", enabled, verified, created, attrs);
  }

  /** The password's creation time comes from the credentials call; a null here means no password yet. */
  private static Attention of(KeycloakUser u, Instant passwordCreated) {
    return Attention.of(u, NOW, LIFESPAN, () -> Optional.ofNullable(passwordCreated));
  }

  @Test
  void noPasswordYetAndTheInviteIsFreshIsInvitePending() {
    var u = user(true, false, false, NOW.minus(Duration.ofDays(10)), Map.of(Attention.INVITE_SENT, NOW.minus(Duration.ofHours(5)).toString()));
    assertThat(of(u, null)).isEqualTo(Attention.INVITE_PENDING);
  }

  @Test
  void noPasswordYetAndTheInviteIsOlderThanTheLifespanIsInviteExpired() {
    var u = user(true, false, false, NOW.minus(Duration.ofDays(10)), Map.of(Attention.INVITE_SENT, NOW.minus(Duration.ofHours(73)).toString()));
    assertThat(of(u, null)).isEqualTo(Attention.INVITE_EXPIRED);
  }

  @Test
  void aUserCreatedBeforeThisWasTrackedFallsBackToTheCreationTime() {
    assertThat(of(user(true, false, false, NOW.minus(Duration.ofHours(1)), Map.of()), null)).isEqualTo(Attention.INVITE_PENDING);
    assertThat(of(user(true, false, false, NOW.minus(Duration.ofDays(30)), Map.of()), null)).isEqualTo(Attention.INVITE_EXPIRED);
  }

  @Test
  void aResendAfterExpiryStartsANewWindow() {
    var u = user(true, false, false, NOW.minus(Duration.ofDays(30)),
        Map.of(Attention.INVITE_SENT, NOW.minus(Duration.ofDays(20)).toString(), Attention.RESET_SENT, NOW.minus(Duration.ofHours(2)).toString()));
    assertThat(of(u, null)).isEqualTo(Attention.INVITE_PENDING);
  }

  @Test
  void aResetThatTheUserHasNotAnsweredIsResetPending() {
    Instant sent = NOW.minus(Duration.ofHours(3));
    var u = user(true, true, true, NOW.minus(Duration.ofDays(30)), Map.of(Attention.RESET_SENT, sent.toString()));
    assertThat(of(u, sent.minus(Duration.ofDays(5)))).isEqualTo(Attention.RESET_PENDING); // password older than the reset email
  }

  @Test
  void aResetTheUserCompletedIsNotFlagged() {
    Instant sent = NOW.minus(Duration.ofHours(3));
    var u = user(true, true, true, NOW.minus(Duration.ofDays(30)), Map.of(Attention.RESET_SENT, sent.toString()));
    assertThat(of(u, sent.plus(Duration.ofMinutes(10)))).isNull(); // new password set after the email
  }

  @Test
  void aResetOlderThanTheLifespanIsNoLongerFlagged() {
    Instant sent = NOW.minus(Duration.ofDays(5));
    var u = user(true, true, true, NOW.minus(Duration.ofDays(30)), Map.of(Attention.RESET_SENT, sent.toString()));
    assertThat(of(u, sent.minus(Duration.ofDays(1)))).isNull();
  }

  @Test
  void aPasswordButAnUnverifiedEmailIsEmailUnverified() {
    assertThat(of(user(true, false, true, NOW.minus(Duration.ofDays(3)), Map.of()), NOW.minus(Duration.ofDays(2)))).isEqualTo(Attention.EMAIL_UNVERIFIED);
  }

  @Test
  void aHealthyUserAndADisabledUserAreNotFlagged() {
    assertThat(of(user(true, true, true, NOW.minus(Duration.ofDays(3)), Map.of()), NOW.minus(Duration.ofDays(2)))).isNull();
    assertThat(of(user(false, false, false, NOW.minus(Duration.ofDays(3)), Map.of()), null)).isNull();
  }

  @Test
  void aGarbledDateIsTreatedAsMissing() {
    var u = user(true, false, false, NOW.minus(Duration.ofHours(1)), Map.of(Attention.INVITE_SENT, "not-a-date"));
    assertThat(of(u, null)).isEqualTo(Attention.INVITE_PENDING); // falls back to the creation time
  }

  @Test
  void theCredentialsAreOnlyAskedForUsersWhoCouldNeedAttention() {
    boolean[] asked = {false};
    Attention.of(user(true, true, true, NOW.minus(Duration.ofDays(3)), Map.of()), NOW, LIFESPAN, () -> { asked[0] = true; return Optional.empty(); });
    assertThat(asked[0]).isFalse(); // verified, no email of ours waiting

    Attention.of(user(true, false, true, NOW.minus(Duration.ofDays(3)), Map.of()), NOW, LIFESPAN, () -> { asked[0] = true; return Optional.empty(); });
    assertThat(asked[0]).isTrue(); // unverified email
  }

  @Test
  void anInviteInsideItsWindowToAVerifiedUserWithNoPasswordIsStillInvitePending() {
    var u = user(true, true, false, NOW.minus(Duration.ofDays(10)), Map.of(Attention.INVITE_SENT, NOW.minus(Duration.ofHours(4)).toString()));
    assertThat(of(u, null)).isEqualTo(Attention.INVITE_PENDING); // verified the email but never chose a password
  }
}

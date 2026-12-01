package org.openphc.cce.admin.service;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Optional;
import java.util.function.Supplier;
import org.openphc.cce.admin.client.KeycloakUserState;

/**
 * "Needs attention" for the Users screen, worked out from Keycloak alone (docs/design-keycloak-users.md §5) — it replaces
 * {@code last_login_at}. Keycloak records nothing when it sends an invite or reset email, so this service stamps the send time in
 * the attributes {@value #INVITE_SENT} and {@value #RESET_SENT}; "no password yet" and "password created after the reset email"
 * come from the user's credentials (the credentials endpoint — the user list's disableableCredentialTypes does not list passwords).
 */
public enum Attention {
  INVITE_PENDING,
  INVITE_EXPIRED,
  RESET_PENDING,
  EMAIL_UNVERIFIED;

  public static final String INVITE_SENT = "cce_invite_sent_at";
  public static final String RESET_SENT = "cce_reset_sent_at";

  /**
   * @param passwordCreatedAt when the user's password was set (empty = no password yet); asked only for users who could need
   *     attention — an unverified email, or an invite/reset email still inside its lifespan — so a page of users doesn't cost a
   *     credentials call per row
   * @return what needs attention, or null when nothing does (a disabled user is never flagged)
   */
  public static Attention of(KeycloakUserState user, Instant now, Duration lifespan, Supplier<Optional<Instant>> passwordCreatedAt) {
    if (!user.enabled()) {
      return null;
    }
    Instant invite = parse(user.attributes().get(INVITE_SENT));
    Instant reset = parse(user.attributes().get(RESET_SENT));
    Instant lastEmail = latest(invite == null ? user.createdAt() : invite, reset);
    boolean resetRecent = reset != null && now.isBefore(reset.plus(lifespan));
    boolean inviteRecent = invite != null && now.isBefore(invite.plus(lifespan));

    if (user.emailVerified() && !resetRecent && !inviteRecent) {
      return null; // nothing to look at: verified, and no email of ours is still waiting
    }
    Optional<Instant> password = passwordCreatedAt.get();
    if (password.isEmpty()) {
      return lastEmail != null && now.isBefore(lastEmail.plus(lifespan)) ? INVITE_PENDING : INVITE_EXPIRED;
    }
    if (resetRecent && password.get().isBefore(reset)) {
      return RESET_PENDING;
    }
    return user.emailVerified() ? null : EMAIL_UNVERIFIED;
  }

  private static Instant latest(Instant a, Instant b) {
    if (a == null) return b;
    if (b == null) return a;
    return a.isAfter(b) ? a : b;
  }

  private static Instant parse(String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    try {
      return Instant.parse(value);
    } catch (DateTimeParseException e) {
      return null;
    }
  }
}

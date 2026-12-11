package org.openphc.cce.admin.service;

import java.util.List;
import org.openphc.cce.admin.client.KeycloakGateway;
import org.openphc.cce.admin.client.KeycloakRole;
import org.springframework.stereotype.Component;

/**
 * Every role of the pocket, read from Keycloak at most once per HTTP request. One request used to read the list up to five times
 * (the caller check, the role ids, the user's current roles, the menu copy, the response); now the first read is kept for the rest
 * of that request. Nothing is kept between requests, so every new request still reads Keycloak afresh. Outside a request (the
 * menu re-sync job, startup) nothing is kept and every call reads Keycloak.
 *
 * <p>{@link RoleListRequestFilter} opens and closes the request scope. Whatever changes a role in the request must call
 * {@link #invalidate()} so a later step does not see the old role.
 */
@Component
public class RoleList {

  /** The copy kept for the request running on this thread; null when no request scope is open. */
  private static final ThreadLocal<Kept> CURRENT = new ThreadLocal<>();

  private static final class Kept {
    List<KeycloakRole> roles;
  }

  private final KeycloakGateway keycloak;

  public RoleList(KeycloakGateway keycloak) {
    this.keycloak = keycloak;
  }

  public List<KeycloakRole> all() {
    Kept kept = CURRENT.get();
    if (kept == null) {
      return keycloak.listRoles();
    }
    if (kept.roles == null) {
      kept.roles = keycloak.listRoles();
    }
    return kept.roles;
  }

  /** Drops the copy kept for this request, after a role was created, changed or deleted. */
  public void invalidate() {
    Kept kept = CURRENT.get();
    if (kept != null) {
      kept.roles = null;
    }
  }

  static void openRequestScope() {
    CURRENT.set(new Kept());
  }

  static void closeRequestScope() {
    CURRENT.remove();
  }
}

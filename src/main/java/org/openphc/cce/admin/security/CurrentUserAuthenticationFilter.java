package org.openphc.cce.admin.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.UUID;
import org.openphc.cce.admin.client.IdentityDirectory;
import org.openphc.cce.admin.entity.Role;
import org.openphc.cce.admin.exception.KeycloakErrorException;
import org.openphc.cce.admin.service.RoleDirectory;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Reads the caller from Keycloak by the token's subject on every request: the user, whether they are enabled, and the
 * console roles they hold. A missing or disabled user is refused; the result is stored as the {@link CurrentUser} for
 * {@link SuperAdminAuthorizationManager}. Runs after Spring Security has already checked the JWT itself
 * (docs/architecture-overview.md §4).
 */
@Component
public class CurrentUserAuthenticationFilter extends OncePerRequestFilter {

  private final RoleDirectory roleDirectory;
  private final IdentityDirectory identityDirectory;

  public CurrentUserAuthenticationFilter(RoleDirectory roleDirectory, IdentityDirectory identityDirectory) {
    this.roleDirectory = roleDirectory;
    this.identityDirectory = identityDirectory;
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
      throws ServletException, IOException {

    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    if (authentication == null || !(authentication.getPrincipal() instanceof Jwt jwt)) {
      // Unauthenticated path (e.g. /admin/v1/health) — nothing to resolve.
      filterChain.doFilter(request, response);
      return;
    }

    // Who the caller is, whether they are enabled and which roles they hold: read from Keycloak on every request, by the
    // token's subject (docs/architecture-overview.md §3.1). Read directly, so a deactivation or role change applies on the
    // very next call.
    IdentityDirectory.DirectoryUser identity;
    List<String> roles;
    try {
      identity =
          identityDirectory
              .findById(jwt.getSubject())
              .orElseThrow(() -> new AccessDeniedException("No Keycloak user for the token's subject"));
      // Only the roles this service manages count (Keycloak also maps e.g. default-roles-cce to everyone).
      roles = roleDirectory.findAllByNameIn(identity.roles()).stream().map(Role::getName).sorted().toList();
    } catch (KeycloakErrorException e) {
      response.setStatus(HttpServletResponse.SC_BAD_GATEWAY);
      response.setContentType("application/json");
      response.getWriter().write("{\"error\":{\"code\":\"KEYCLOAK_ERROR\",\"message\":\"Could not read the signed-in user from Keycloak\"}}");
      return;
    }
    if (!identity.enabled()) {
      throw new AccessDeniedException("User is disabled in Keycloak");
    }

    // Facility scope comes from the token (the 'facility_scope' claim a realm mapper puts there from the Keycloak attribute).
    List<String> scopeClaim = jwt.getClaimAsStringList("facility_scope");
    String facilityScope = scopeClaim == null || scopeClaim.isEmpty() ? null : scopeClaim.get(0);

    UUID id = UUID.fromString(identity.id());
    CurrentUser currentUser = new CurrentUser(id, identity.id(), identity.username(), roles, facilityScope);
    request.setAttribute(CurrentUserProvider.REQUEST_ATTRIBUTE, currentUser);

    filterChain.doFilter(request, response);
  }

  @Override
  protected boolean shouldNotFilter(HttpServletRequest request) {
    String path = request.getServletPath();
    return path.equals("/admin/v1/health")
        || path.startsWith("/swagger-ui")
        || path.startsWith("/v3/api-docs");
  }
}

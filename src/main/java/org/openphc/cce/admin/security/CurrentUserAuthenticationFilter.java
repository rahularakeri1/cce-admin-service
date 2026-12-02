package org.openphc.cce.admin.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import org.openphc.cce.admin.client.IdentityDirectory;
import org.openphc.cce.admin.entity.Role;
import org.openphc.cce.admin.exception.SyncFailedException;
import org.openphc.cce.admin.entity.User;
import org.openphc.cce.admin.repository.RoleRepository;
import org.openphc.cce.admin.repository.UserRepository;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Resolves the JWT's email claim to a local user, enforces ACTIVE status (B-12) and loads that user's
 * database roles into {@link CurrentUser} (see {@link SuperAdminAuthorizationManager}). Simplified
 * from the PRD's sub/keycloak_id join — see docs/data-dictionary.md §1.1 for the accepted
 * trade-off. Runs after Spring Security has already authenticated the JWT itself.
 */
@Component
public class CurrentUserAuthenticationFilter extends OncePerRequestFilter {

  private final UserRepository userRepository;
  private final RoleRepository roleRepository;
  private final IdentityDirectory identityDirectory;

  public CurrentUserAuthenticationFilter(
      UserRepository userRepository, RoleRepository roleRepository, IdentityDirectory identityDirectory) {
    this.userRepository = userRepository;
    this.roleRepository = roleRepository;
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
    // token's subject (docs/design-keycloak-users.md §3). Read directly, so a deactivation or role change applies on the
    // very next call.
    IdentityDirectory.DirectoryUser identity;
    try {
      identity =
          identityDirectory
              .findById(jwt.getSubject())
              .orElseThrow(() -> new AccessDeniedException("No Keycloak user for the token's subject"));
    } catch (SyncFailedException e) {
      response.setStatus(HttpServletResponse.SC_BAD_GATEWAY);
      response.setContentType("application/json");
      response.getWriter().write("{\"error\":{\"code\":\"KEYCLOAK_SYNC_FAILED\",\"message\":\"Could not read the signed-in user from Keycloak\"}}");
      return;
    }
    if (!identity.enabled()) {
      throw new AccessDeniedException("User is disabled in Keycloak");
    }

    // Still needed until the users table is retired (phase 6): this service's own row, for its id (audit) and facility scope.
    String email = jwt.getClaimAsString("email");
    if (email == null) {
      throw new AccessDeniedException("Token has no email claim");
    }

    User user =
        userRepository
            .findByEmail(email)
            .orElseThrow(() -> new AccessDeniedException("No local user for email " + email));

    // Only the roles this service manages count (Keycloak also maps e.g. default-roles-cce to everyone).
    List<String> roles =
        roleRepository.findAllByNameIn(identity.roles()).stream().map(Role::getName).sorted().toList();

    CurrentUser currentUser = new CurrentUser(user.getId(), identity.id(), user.getUsername(), roles, user.getFacilityScope());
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

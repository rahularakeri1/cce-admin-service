package org.openphc.cce.admin.config;

import org.openphc.cce.admin.security.CurrentUserAuthenticationFilter;
import org.openphc.cce.admin.security.JwtRoleConverter;
import org.openphc.cce.admin.security.RestAccessDeniedHandler;
import org.openphc.cce.admin.security.RestAuthenticationEntryPoint;
import org.openphc.cce.admin.security.SuperAdminAuthorizationManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.oauth2.server.resource.OAuth2ResourceServerConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;

/**
 * /health and the actuator endpoints are open (B-05; monitoring, like the other services); everything else under
 * /admin/v1/** needs a signed-in ACTIVE user holding SUPER_ADMIN (Milestone 7). The JWT is re-validated independently
 * of gateway-service, defense in depth — see docs/architecture-overview.md §4.
 */
@Configuration
public class SecurityConfig {

  @Bean
  public SecurityFilterChain filterChain(
      HttpSecurity http,
      JwtRoleConverter jwtRoleConverter,
      CurrentUserAuthenticationFilter currentUserAuthenticationFilter,
      SuperAdminAuthorizationManager superAdminAuthorizationManager,
      RestAuthenticationEntryPoint authenticationEntryPoint,
      RestAccessDeniedHandler accessDeniedHandler)
      throws Exception {

    http.csrf(csrf -> csrf.disable())
        .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .authorizeHttpRequests(
            auth ->
                auth.requestMatchers("/admin/v1/health")
                    .permitAll()
                    // Only the exposed ones exist: health (with liveness/readiness), info, prometheus, metrics.
                    .requestMatchers("/actuator/**")
                    .permitAll()
                    // Everything else (users, roles with their menus and permissions) is SUPER_ADMIN's.
                    .anyRequest()
                    .access(superAdminAuthorizationManager))
        .oauth2ResourceServer(
            (OAuth2ResourceServerConfigurer<HttpSecurity> oauth2) ->
                oauth2
                    .jwt(jwt -> jwt.jwtAuthenticationConverter(jwtRoleConverter))
                    .authenticationEntryPoint(authenticationEntryPoint))
        .exceptionHandling(handling -> handling.accessDeniedHandler(accessDeniedHandler))
        // Must sit AFTER ExceptionTranslationFilter (which precedes AuthorizationFilter) so the
        // AccessDeniedException this filter throws becomes a JSON 403, not an unhandled 500.
        .addFilterBefore(currentUserAuthenticationFilter, AuthorizationFilter.class);

    return http.build();
  }
}

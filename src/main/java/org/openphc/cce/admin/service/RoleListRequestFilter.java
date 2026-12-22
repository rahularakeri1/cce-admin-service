package org.openphc.cce.admin.service;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** Opens {@link RoleList}'s per-request scope around the whole request (before the security filters) and closes it after. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RoleListRequestFilter extends OncePerRequestFilter {

  @Override
  protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    RoleList.openRequestScope();
    try {
      chain.doFilter(request, response);
    } finally {
      RoleList.closeRequestScope();
    }
  }
}

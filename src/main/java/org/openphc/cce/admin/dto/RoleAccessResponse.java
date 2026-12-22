package org.openphc.cce.admin.dto;

import java.util.List;

/**
 * A role's access (docs/api-reference.md → {@code GET /roles/:id/access}): its screens, the gateway rows no screen generated,
 * the ticked screens whose generated rows are not all there, and whether its generated rows are out of step with its screens.
 */
public record RoleAccessResponse(
    List<String> screenKeys, List<OtherRule> otherRules, List<String> incomplete, boolean outOfStep) {

  /** A gateway row of the role that no screen generated. */
  public record OtherRule(String httpMethod, String uriPattern, String description, String category) {}
}

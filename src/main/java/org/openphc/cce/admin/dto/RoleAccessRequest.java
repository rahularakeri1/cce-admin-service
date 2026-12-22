package org.openphc.cce.admin.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.util.List;

/**
 * Full-replacement payload: the complete set of screen keys the role should hold (may be empty), and optionally the "other" rules
 * (from {@code otherRules}) to delete in the same save.
 */
public record RoleAccessRequest(@NotNull List<String> screenKeys, @Valid List<RuleRef> removeRules) {

  /** One rule named by its method and path. */
  public record RuleRef(
      @NotBlank @Pattern(regexp = "^(GET|POST|PUT|PATCH|DELETE)$", message = "must be GET, POST, PUT, PATCH or DELETE")
          String httpMethod,
      @NotBlank String uriPattern) {}

  public List<RuleRef> removeRulesOrEmpty() {
    return removeRules == null ? List.of() : removeRules;
  }
}

package org.openphc.cce.admin.client;

import java.util.List;
import java.util.Map;

/**
 * A role as Keycloak holds it: its id, name, description and attributes. {@code attributes} has the first value of each;
 * {@code values} has all of them, for the multi-valued ones such as {@code cce_menus}.
 */
public record KeycloakRole(
    String id, String name, String description, Map<String, String> attributes, Map<String, List<String>> values) {

  /** A role whose attributes are all single-valued. */
  public KeycloakRole(String id, String name, String description, Map<String, String> attributes) {
    this(id, name, description, attributes, Map.of());
  }

  public String attribute(String key) {
    return attributes == null ? null : attributes.get(key);
  }

  /** Every value of a multi-valued attribute (empty if missing). */
  public List<String> values(String key) {
    if (values != null && values.containsKey(key)) {
      return values.get(key);
    }
    String single = attribute(key);
    return single == null ? List.of() : List.of(single);
  }
}

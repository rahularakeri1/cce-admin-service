package org.openphc.cce.admin.client;

import java.util.Map;

/** A role as Keycloak holds it: its id, name, description and attributes (first value of each). */
public record KeycloakRole(String id, String name, String description, Map<String, String> attributes) {

  public String attribute(String key) {
    return attributes == null ? null : attributes.get(key);
  }
}

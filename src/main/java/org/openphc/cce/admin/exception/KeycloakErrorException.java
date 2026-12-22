package org.openphc.cce.admin.exception;

import org.springframework.http.HttpStatus;

/** A call to Keycloak failed (unreachable, timed out or refused): 502. */
public class KeycloakErrorException extends ApiException {

  public KeycloakErrorException(String message) {
    super(HttpStatus.BAD_GATEWAY, "KEYCLOAK_ERROR", message);
  }

  public KeycloakErrorException(String message, Throwable cause) {
    super(HttpStatus.BAD_GATEWAY, "KEYCLOAK_ERROR", message);
    initCause(cause);
  }
}

package org.openphc.cce.admin.service;

import org.openphc.cce.admin.dto.MeResponse;
import org.openphc.cce.admin.security.CurrentUser;
import org.springframework.stereotype.Service;

/** GET /me: the caller's own profile. Their roles were read from Keycloak for this request. */
@Service
public class MeService {

  public MeResponse profile(CurrentUser current) {
    return new MeResponse(current.id(), current.username(), current.roles(), current.facilityScope());
  }
}

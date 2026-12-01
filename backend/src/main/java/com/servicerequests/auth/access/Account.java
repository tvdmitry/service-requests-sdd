package com.servicerequests.auth.access;

import java.util.UUID;

public record Account(UUID id, String displayName, Role role, UUID serviceId) {
  public enum Role {
    REQUESTER,
    EXECUTOR,
    SERVICE_MANAGER,
    ORG_MANAGER
  }
}

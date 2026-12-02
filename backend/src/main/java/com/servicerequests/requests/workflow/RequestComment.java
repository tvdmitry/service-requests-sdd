package com.servicerequests.requests.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.servicerequests.auth.access.Account.Role;
import com.servicerequests.web.ApiProblem;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

record RequestComment(String text, String visibility) {
  private static final Set<String> VISIBILITIES = Set.of("PUBLIC", "INTERNAL");

  static RequestComment parse(JsonNode body) {
    if (!body.isObject()) throw ApiProblem.validation("body", "Ожидается объект комментария.");
    var errors = new LinkedHashMap<String, String>();
    var fields = new CreateRequest.Fields(body, "", errors);
    fields.closed(Set.of("text", "visibility"));
    var input =
        new RequestComment(fields.text("text", 2000), fields.choice("visibility", VISIBILITIES));
    if (!errors.isEmpty()) throw ApiProblem.validation(errors);
    return input;
  }

  Map<String, Object> canonical(UUID requestId) {
    return Map.of("requestId", requestId, "text", text, "visibility", visibility);
  }

  static boolean canReadInternal(Role role) {
    return role == Role.EXECUTOR || role == Role.SERVICE_MANAGER || role == Role.ORG_MANAGER;
  }

  static boolean canWrite(Role role) {
    return role == Role.REQUESTER || role == Role.EXECUTOR || role == Role.SERVICE_MANAGER;
  }

  boolean allowedFor(Role role) {
    return canWrite(role) && ("PUBLIC".equals(visibility) || canReadInternal(role));
  }
}

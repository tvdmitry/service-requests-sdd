package com.servicerequests.requests.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.servicerequests.web.ApiProblem;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.UUID;

record RequestAssignment(UUID assigneeId, int expectedVersion) {
  private static final Set<String> FIELDS = Set.of("assigneeId", "expectedVersion");

  static RequestAssignment parse(JsonNode body) {
    if (!body.isObject()) {
      throw ApiProblem.validation("body", "Ожидается объект команды.");
    }
    var errors = new LinkedHashMap<String, String>();
    var fields = new CreateRequest.Fields(body, "", errors);
    fields.closed(FIELDS);
    UUID assignee = fields.id("assigneeId", "Выберите исполнителя.");
    int version = fields.version();
    if (!errors.isEmpty()) throw ApiProblem.validation(errors);
    return new RequestAssignment(assignee, version);
  }

  enum Action {
    ASSIGN("assign", Set.of("NEW"), "ASSIGNED"),
    REASSIGN(
        "reassign",
        Set.of("IN_PROGRESS", "WAITING_CLARIFICATION", "WAITING_ACCEPTANCE"),
        "REASSIGNED");

    final String code;
    final Set<String> fromStatuses;
    final String eventType;

    Action(String code, Set<String> fromStatuses, String eventType) {
      this.code = code;
      this.fromStatuses = fromStatuses;
      this.eventType = eventType;
    }

    static Action fromPath(String path) {
      return "assign".equals(path) ? ASSIGN : REASSIGN;
    }
  }
}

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
    body.fieldNames()
        .forEachRemaining(
            name -> {
              if (!FIELDS.contains(name)) errors.put(name, "Неизвестное поле.");
            });
    String target = body.path("assigneeId").textValue();
    UUID assignee = null;
    if (target == null || target.isEmpty()) {
      errors.put("assigneeId", "Выберите исполнителя.");
    } else {
      assignee = CreateRequest.parseId(target);
    }
    var version = body.path("expectedVersion");
    if (!version.isIntegralNumber() || !version.canConvertToInt() || version.intValue() < 1) {
      errors.put("expectedVersion", "Укажите положительную целую версию.");
    }
    if (!errors.isEmpty()) throw ApiProblem.validation(errors);
    return new RequestAssignment(assignee, version.intValue());
  }

  enum Action {
    ASSIGN("assign", "NEW", "ASSIGNED"),
    REASSIGN("reassign", "IN_PROGRESS", "REASSIGNED");

    final String code;
    final String fromStatus;
    final String eventType;

    Action(String code, String fromStatus, String eventType) {
      this.code = code;
      this.fromStatus = fromStatus;
      this.eventType = eventType;
    }

    static Action fromPath(String path) {
      return "assign".equals(path) ? ASSIGN : REASSIGN;
    }
  }
}

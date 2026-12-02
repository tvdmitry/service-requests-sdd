package com.servicerequests.requests.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.servicerequests.auth.access.Account.Role;
import com.servicerequests.web.ApiProblem;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

record RequestTransition(int expectedVersion, UUID resultId, String message) {
  static RequestTransition parse(Action action, JsonNode body) {
    if (!body.isObject()) throw ApiProblem.validation("body", "Ожидается объект команды.");
    var errors = new LinkedHashMap<String, String>();
    var fields = new CreateRequest.Fields(body, "", errors);
    fields.closed(action.fields);
    int version = fields.version();
    String message = action.messageField == null ? null : fields.text(action.messageField, 2000);
    UUID resultId =
        action.fields.contains("resultId") ? fields.id("resultId", "Укажите результат.") : null;
    if (!errors.isEmpty()) throw ApiProblem.validation(errors);
    return new RequestTransition(version, resultId, message);
  }

  Map<String, Object> canonical(UUID requestId, Action action) {
    var fields = new LinkedHashMap<String, Object>();
    fields.put("requestId", requestId);
    fields.put("expectedVersion", expectedVersion);
    if (resultId != null) fields.put("resultId", resultId);
    if (message != null) fields.put(action.messageField, message);
    return fields;
  }

  enum Action {
    ASK(
        "IN_PROGRESS",
        "WAITING_CLARIFICATION",
        "CLARIFICATION_ASKED",
        false,
        "text",
        Set.of("expectedVersion", "text")),
    ANSWER(
        "WAITING_CLARIFICATION",
        "IN_PROGRESS",
        "CLARIFICATION_ANSWERED",
        true,
        "text",
        Set.of("expectedVersion", "text")),
    SUBMIT_RESULT(
        "IN_PROGRESS",
        "WAITING_ACCEPTANCE",
        "RESULT_SUBMITTED",
        false,
        "text",
        Set.of("expectedVersion", "text")),
    ACCEPT(
        "WAITING_ACCEPTANCE",
        "ACCEPTED",
        "ACCEPTED",
        true,
        null,
        Set.of("expectedVersion", "resultId")),
    RETURN(
        "WAITING_ACCEPTANCE",
        "IN_PROGRESS",
        "RETURNED",
        true,
        "reason",
        Set.of("expectedVersion", "resultId", "reason"));

    final String code = name().toLowerCase(Locale.ROOT);
    final String from;
    final String to;
    final String eventType;
    final boolean authorAction;
    final String messageField;
    final Set<String> fields;

    Action(
        String from,
        String to,
        String eventType,
        boolean authorAction,
        String messageField,
        Set<String> fields) {
      this.from = from;
      this.to = to;
      this.eventType = eventType;
      this.authorAction = authorAction;
      this.messageField = messageField;
      this.fields = fields;
    }

    static Action fromPath(String path) {
      return valueOf(path.toUpperCase(Locale.ROOT));
    }

    boolean allows(Role role) {
      return authorAction
          ? role == Role.REQUESTER
          : role == Role.EXECUTOR || role == Role.SERVICE_MANAGER;
    }
  }
}

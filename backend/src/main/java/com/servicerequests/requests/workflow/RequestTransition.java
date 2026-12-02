package com.servicerequests.requests.workflow;

import static com.servicerequests.auth.access.Account.Role.EXECUTOR;
import static com.servicerequests.auth.access.Account.Role.REQUESTER;
import static com.servicerequests.auth.access.Account.Role.SERVICE_MANAGER;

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
        Set.of("IN_PROGRESS"),
        "WAITING_CLARIFICATION",
        "CLARIFICATION_ASKED",
        Set.of(EXECUTOR, SERVICE_MANAGER),
        "text",
        Set.of("expectedVersion", "text")),
    ANSWER(
        Set.of("WAITING_CLARIFICATION"),
        "IN_PROGRESS",
        "CLARIFICATION_ANSWERED",
        Set.of(REQUESTER),
        "text",
        Set.of("expectedVersion", "text")),
    SUBMIT_RESULT(
        Set.of("IN_PROGRESS"),
        "WAITING_ACCEPTANCE",
        "RESULT_SUBMITTED",
        Set.of(EXECUTOR, SERVICE_MANAGER),
        "text",
        Set.of("expectedVersion", "text")),
    ACCEPT(
        Set.of("WAITING_ACCEPTANCE"),
        "ACCEPTED",
        "ACCEPTED",
        Set.of(REQUESTER),
        null,
        Set.of("expectedVersion", "resultId")),
    RETURN(
        Set.of("WAITING_ACCEPTANCE"),
        "IN_PROGRESS",
        "RETURNED",
        Set.of(REQUESTER),
        "reason",
        Set.of("expectedVersion", "resultId", "reason")),
    REFUSE(
        Set.of("NEW", "IN_PROGRESS", "WAITING_CLARIFICATION"),
        "REFUSED",
        "REFUSED",
        Set.of(SERVICE_MANAGER),
        "reason",
        Set.of("expectedVersion", "reason"));

    final String code = name().toLowerCase(Locale.ROOT);
    final Set<String> fromStatuses;
    final String to;
    final String eventType;
    final Set<Role> roles;
    final String messageField;
    final Set<String> fields;

    Action(
        Set<String> fromStatuses,
        String to,
        String eventType,
        Set<Role> roles,
        String messageField,
        Set<String> fields) {
      this.fromStatuses = fromStatuses;
      this.to = to;
      this.eventType = eventType;
      this.roles = roles;
      this.messageField = messageField;
      this.fields = fields;
    }

    static Action fromPath(String path) {
      return valueOf(path.toUpperCase(Locale.ROOT));
    }

    boolean allows(Role role) {
      return roles.contains(role);
    }

    boolean allows(RequestViews.Snapshot request) {
      return fromStatuses.contains(request.status()) && (this != REFUSE || !request.hasResults());
    }
  }
}

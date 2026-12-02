package com.servicerequests.requests.workflow;

import static com.servicerequests.auth.access.Account.Role.REQUESTER;
import static com.servicerequests.auth.access.Account.Role.SERVICE_MANAGER;

import com.fasterxml.jackson.databind.JsonNode;
import com.servicerequests.auth.access.Account.Role;
import com.servicerequests.web.ApiProblem;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

record RequestDeadline(int expectedVersion, Instant proposedDueAt, String reason, UUID proposalId) {
  private static final Set<String> OPEN_STATES =
      Set.of("NEW", "IN_PROGRESS", "WAITING_CLARIFICATION");

  static boolean allowedState(String status) {
    return OPEN_STATES.contains(status);
  }

  static RequestDeadline parse(Action action, JsonNode body) {
    if (!body.isObject()) throw ApiProblem.validation("body", "Ожидается объект команды.");
    var errors = new LinkedHashMap<String, String>();
    var fields = new CreateRequest.Fields(body, "", errors);
    fields.closed(action.fields);
    int version = fields.version();
    Instant date = action == Action.PROPOSE_DUE ? fields.date("proposedDueAt") : null;
    String reason = action == Action.PROPOSE_DUE ? fields.text("reason", 2000) : null;
    UUID id = action.isDecision() ? fields.id("proposalId", "Укажите предложение.") : null;
    if (!errors.isEmpty()) throw ApiProblem.validation(errors);
    return new RequestDeadline(version, date, reason, id);
  }

  Map<String, Object> canonical(UUID requestId) {
    var fields = new LinkedHashMap<String, Object>();
    fields.put("requestId", requestId);
    fields.put("expectedVersion", expectedVersion);
    if (proposalId != null) fields.put("proposalId", proposalId);
    if (proposedDueAt != null) {
      fields.put("proposedDueAt", CreateRequest.timestamp(proposedDueAt));
      fields.put("reason", reason);
    }
    return fields;
  }

  enum Action {
    CONFIRM_REQUESTED_DUE(SERVICE_MANAGER, "DUE_CONFIRMED", Set.of("expectedVersion")),
    PROPOSE_DUE(
        SERVICE_MANAGER, "DUE_PROPOSED", Set.of("expectedVersion", "proposedDueAt", "reason")),
    APPROVE_DUE(REQUESTER, "DUE_APPROVED", Set.of("expectedVersion", "proposalId")),
    REJECT_DUE(REQUESTER, "DUE_REJECTED", Set.of("expectedVersion", "proposalId"));

    final String code = name().toLowerCase(Locale.ROOT);
    final Role role;
    final String eventType;
    final Set<String> fields;

    Action(Role role, String eventType, Set<String> fields) {
      this.role = role;
      this.eventType = eventType;
      this.fields = fields;
    }

    static Action fromPath(String path) {
      return valueOf(path.toUpperCase(Locale.ROOT));
    }

    boolean isDecision() {
      return role == REQUESTER;
    }

    boolean available(RequestViews.Snapshot request, Instant now) {
      if (!allowedState(request.status())) return false;
      boolean pending =
          request.proposal() != null && request.proposal().statusAt(now) == Status.PENDING;
      return switch (this) {
        case CONFIRM_REQUESTED_DUE ->
            !pending
                && request.initialPromisedDueAt() == null
                && request.requestedDueAt().isAfter(now);
        case PROPOSE_DUE -> !pending;
        case APPROVE_DUE, REJECT_DUE -> pending;
      };
    }
  }

  enum Status {
    PENDING,
    APPROVED,
    REJECTED,
    EXPIRED,
    SUPERSEDED
  }

  record Proposal(
      UUID id,
      Status status,
      Instant dueAt,
      String reason,
      Instant proposedAt,
      UUID proposedBy,
      String proposedByName,
      boolean requestedConfirmedAfterExpiry) {
    Status statusAt(Instant now) {
      return status == Status.PENDING && !now.isBefore(dueAt) ? Status.EXPIRED : status;
    }

    RequestViews.Proposal detail(Instant now) {
      return new RequestViews.Proposal(
          id,
          statusAt(now),
          CreateRequest.timestamp(dueAt),
          reason,
          CreateRequest.timestamp(proposedAt));
    }
  }
}

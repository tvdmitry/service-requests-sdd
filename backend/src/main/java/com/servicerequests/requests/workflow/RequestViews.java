package com.servicerequests.requests.workflow;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.fasterxml.jackson.databind.JsonNode;
import com.servicerequests.auth.access.Account;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

final class RequestViews {
  private RequestViews() {}

  record Page<T>(List<T> items, int page, int size, long total) {}

  record Project(UUID id, String name) {}

  record Service(String code, String name) {}

  record NextAction(String code, Account.Role role) {}

  record Attention(String code, String since) {}

  record Contact(String displayName, String email) {}

  record Contacts(Contact author, Contact assignee, Contact service) {}

  record Durations(long calendarMs, long clarificationMs, long calendarWithoutClarificationMs) {}

  record Row(
      UUID id,
      Project project,
      Service service,
      String status,
      String responsible,
      String createdAt,
      String effectiveDueAt,
      String dueKind,
      boolean openLate,
      Boolean terminalLate,
      boolean acceptanceOver24h,
      NextAction nextAction,
      String blockedReason,
      List<Attention> attention) {}

  record Detail(
      @JsonUnwrapped Row row,
      String asOf,
      String description,
      JsonNode details,
      int version,
      String requestedDueAt,
      String initialPromisedDueAt,
      String currentDueAt,
      JsonNode result,
      JsonNode proposal,
      String terminalAt,
      String refusalReason,
      Contacts contacts,
      Durations durations,
      List<String> availableActions) {}

  record Event(UUID id, String type, String at, String actorName, Map<String, String> details) {}

  record Mutation(UUID requestId, UUID eventId, UUID entityId, boolean replayed, Detail request) {}

  record Snapshot(
      UUID id,
      Project project,
      Service service,
      String status,
      String description,
      String detailsJson,
      int version,
      Instant createdAt,
      Instant requestedDueAt,
      Contact author,
      Contact department,
      UUID assigneeId,
      Contact assignee) {
    Row row(Account viewer, Instant asOf) {
      boolean unassigned = assigneeId == null;
      boolean late = asOf.isAfter(requestedDueAt);
      List<Attention> attention = new ArrayList<>();
      if (unassigned && viewer.role() == Account.Role.SERVICE_MANAGER) {
        attention.add(new Attention("ASSIGN", CreateRequest.timestamp(createdAt)));
      }
      if (late) {
        attention.add(
            new Attention("OPEN_LATE", CreateRequest.timestamp(requestedDueAt.plusMillis(1))));
      }
      return new Row(
          id,
          project,
          service,
          status,
          unassigned ? department.displayName() : assignee.displayName(),
          CreateRequest.timestamp(createdAt),
          CreateRequest.timestamp(requestedDueAt),
          "REQUESTED",
          late,
          null,
          false,
          unassigned
              ? new NextAction("ASSIGN", Account.Role.SERVICE_MANAGER)
              : new NextAction("PERFORM_WORK", Account.Role.EXECUTOR),
          unassigned ? "UNASSIGNED" : null,
          List.copyOf(attention));
    }

    Detail detail(Account viewer, Instant asOf, JsonNode details) {
      long elapsed = Duration.between(createdAt, asOf).toMillis();
      var duration =
          viewer.role() == Account.Role.REQUESTER ? null : new Durations(elapsed, 0, elapsed);
      return new Detail(
          row(viewer, asOf),
          CreateRequest.timestamp(asOf),
          description,
          details,
          version,
          CreateRequest.timestamp(requestedDueAt),
          null,
          null,
          null,
          null,
          null,
          null,
          new Contacts(author, assignee, department),
          duration,
          viewer.role() == Account.Role.SERVICE_MANAGER
              ? List.of(assigneeId == null ? "assign" : "reassign")
              : List.of());
    }
  }
}

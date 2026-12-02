package com.servicerequests.requests.workflow;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.fasterxml.jackson.databind.JsonNode;
import com.servicerequests.auth.access.Account;
import com.servicerequests.auth.access.Account.Role;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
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

  record Revision(UUID id, String text, String submittedAt) {
    Instant submittedTime() {
      return Instant.parse(submittedAt);
    }

    Instant attentionAt() {
      return submittedTime().plus(Duration.ofHours(24));
    }

    boolean needsAttention(Instant asOf) {
      return !asOf.isBefore(attentionAt());
    }
  }

  record Outcome(
      Instant at, Instant effectiveDueAt, String dueKind, boolean late, String refusalReason) {}

  record Proposal(
      UUID id,
      RequestDeadline.Status status,
      String proposedDueAt,
      String reason,
      String proposedAt) {}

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
      Revision result,
      Proposal proposal,
      String terminalAt,
      String refusalReason,
      Contacts contacts,
      Durations durations,
      List<String> availableActions) {}

  record Event(UUID id, String type, String at, String actorName, JsonNode details) {}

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
      Instant initialPromisedDueAt,
      Instant currentDueAt,
      RequestDeadline.Proposal proposal,
      Contact author,
      Contact department,
      UUID assigneeId,
      Contact assignee,
      Revision result,
      boolean hasResults,
      Instant clarificationStartedAt,
      Instant returnedAt,
      Outcome outcome) {
    Instant effectiveDueAt() {
      if (outcome != null) return outcome.effectiveDueAt();
      return currentDueAt == null ? requestedDueAt : currentDueAt;
    }

    String dueKind() {
      if (outcome != null) return outcome.dueKind();
      return currentDueAt == null ? "REQUESTED" : "PROMISED";
    }

    Row row(Account viewer, Instant asOf) {
      Instant effectiveDueAt = effectiveDueAt();
      boolean late = outcome == null && asOf.isAfter(effectiveDueAt);
      boolean acceptanceOver24h =
          "WAITING_ACCEPTANCE".equals(status) && result.needsAttention(asOf);
      Role role = viewer.role();
      boolean serviceViewer = role == Role.EXECUTOR || role == Role.SERVICE_MANAGER;
      List<Attention> attention = new ArrayList<>();
      String blockedReason = null;
      NextAction nextAction = null;
      switch (status) {
        case "NEW" -> {
          blockedReason = "UNASSIGNED";
          nextAction = new NextAction("ASSIGN", Role.SERVICE_MANAGER);
          if (role == Role.SERVICE_MANAGER) attention.add(attention("ASSIGN", createdAt));
        }
        case "IN_PROGRESS" -> {
          nextAction =
              new NextAction(returnedAt == null ? "PERFORM_WORK" : "REWORK_RESULT", Role.EXECUTOR);
          if (serviceViewer && returnedAt != null)
            attention.add(attention("REWORK_RESULT", returnedAt));
        }
        case "WAITING_CLARIFICATION" -> {
          blockedReason = "CLARIFICATION_REQUIRED";
          nextAction = new NextAction("ANSWER_CLARIFICATION", Role.REQUESTER);
          if (role == Role.REQUESTER)
            attention.add(attention("ANSWER_CLARIFICATION", clarificationStartedAt));
        }
        case "WAITING_ACCEPTANCE" -> {
          blockedReason = "ACCEPTANCE_REQUIRED";
          nextAction = new NextAction("REVIEW_RESULT", Role.REQUESTER);
          if (role == Role.REQUESTER)
            attention.add(attention("REVIEW_RESULT", result.submittedTime()));
          if (serviceViewer && acceptanceOver24h)
            attention.add(attention("ACCEPTANCE_OVER_24H", result.attentionAt()));
        }
        default -> {
          if (outcome == null) throw new IllegalStateException("Unknown request state " + status);
        }
      }
      if (proposal != null && RequestDeadline.allowedState(status)) {
        var proposalStatus = proposal.statusAt(asOf);
        if (role == Role.REQUESTER && proposalStatus == RequestDeadline.Status.PENDING) {
          attention.add(attention("REVIEW_DUE_PROPOSAL", proposal.proposedAt()));
        } else if (proposalStatus == RequestDeadline.Status.EXPIRED
            && !proposal.requestedConfirmedAfterExpiry()) {
          attention.add(attention("PROPOSAL_EXPIRED", proposal.dueAt()));
        }
      }
      if (late) {
        attention.add(attention("OPEN_LATE", effectiveDueAt.plusMillis(1)));
      }
      return new Row(
          id,
          project,
          service,
          status,
          assigneeId == null ? department.displayName() : assignee.displayName(),
          CreateRequest.timestamp(createdAt),
          CreateRequest.timestamp(effectiveDueAt),
          dueKind(),
          late,
          outcome == null ? null : outcome.late(),
          acceptanceOver24h,
          nextAction,
          blockedReason,
          List.copyOf(attention));
    }

    Instant stopAt(Instant asOf) {
      return outcome == null ? asOf : outcome.at();
    }

    Detail detail(Account viewer, Instant asOf, JsonNode details, long clarificationMs) {
      long elapsed = Duration.between(createdAt, stopAt(asOf)).toMillis();
      var duration =
          viewer.role() == Role.REQUESTER
              ? null
              : new Durations(elapsed, clarificationMs, elapsed - clarificationMs);
      List<String> available = new ArrayList<>();
      if (viewer.role() == Role.SERVICE_MANAGER) {
        for (var assignment : RequestAssignment.Action.values()) {
          if (assignment.fromStatuses.contains(status)) available.add(assignment.code);
        }
      }
      for (var transition : RequestTransition.Action.values()) {
        if (transition.allows(viewer.role()) && transition.allows(this)) {
          available.add(transition.code);
        }
      }
      for (var action : RequestDeadline.Action.values()) {
        if (action.role == viewer.role() && action.available(this, asOf)) {
          available.add(action.code);
        }
      }
      if (outcome == null && RequestComment.canWrite(viewer.role())) available.add("comment");
      return new Detail(
          row(viewer, asOf),
          CreateRequest.timestamp(asOf),
          description,
          details,
          version,
          CreateRequest.timestamp(requestedDueAt),
          initialPromisedDueAt == null ? null : CreateRequest.timestamp(initialPromisedDueAt),
          currentDueAt == null ? null : CreateRequest.timestamp(currentDueAt),
          result,
          proposal == null ? null : proposal.detail(asOf),
          outcome == null ? null : CreateRequest.timestamp(outcome.at()),
          outcome == null ? null : outcome.refusalReason(),
          new Contacts(author, assignee, department),
          duration,
          List.copyOf(available));
    }
  }

  private static Attention attention(String code, Instant since) {
    return new Attention(code, CreateRequest.timestamp(since));
  }
}

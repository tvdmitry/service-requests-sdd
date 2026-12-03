package com.servicerequests.requests.workflow;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.servicerequests.auth.access.Account;
import com.servicerequests.auth.access.Accounts;
import com.servicerequests.catalog.AssigneeCatalog;
import com.servicerequests.catalog.RequestCatalog;
import com.servicerequests.requests.workflow.RequestDeadline.Status;
import com.servicerequests.web.ApiProblem;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AuthenticationCredentialsNotFoundException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
class RequestWorkflow {
  private static final String CREATE = "create";
  private static final String COMMENT = "comment";
  private final RequestStore store;
  private final Accounts accounts;
  private final AssigneeCatalog assignees;
  private final RequestCatalog catalog;
  private final Clock clock;
  private final ObjectMapper json;
  private final ObjectWriter canonical;

  RequestWorkflow(
      RequestStore store,
      Accounts accounts,
      AssigneeCatalog assignees,
      RequestCatalog catalog,
      Clock clock,
      ObjectMapper json) {
    this.store = store;
    this.accounts = accounts;
    this.assignees = assignees;
    this.catalog = catalog;
    this.clock = clock;
    this.json = json;
    this.canonical = json.writer().with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public RequestViews.Mutation create(
      Account actor, UUID key, CreateRequest input, UUID correlationId) {
    Object details = json.convertValue(input.details(), Object.class);
    String fingerprint =
        fingerprint(
            serialize(
                Map.of(
                    "projectId",
                    input.projectId().toString(),
                    "serviceCode",
                    input.serviceCode(),
                    "description",
                    input.description(),
                    "requestedDueAt",
                    CreateRequest.timestamp(input.requestedDueAt()),
                    "details",
                    details)));
    var receipt = new RequestStore.Receipt(UUID.randomUUID(), UUID.randomUUID(), fingerprint, null);
    if (!store.reserve(actor, CREATE, key, receipt)) {
      return replay(actor, CREATE, key, receipt);
    }

    var service =
        catalog.requireRouteForCreation(actor.id(), input.projectId(), input.serviceCode());
    var currentActor = current(actor);
    if (currentActor.role() != Account.Role.REQUESTER) {
      throw new AccessDeniedException("Only a requester can create a request");
    }
    var asOf = now();
    input.checkTime(asOf);
    store.insert(currentActor, input, receipt, service, asOf, serialize(details), correlationId);
    return mutation(
        receipt, currentActor, store.detail(currentActor, receipt.requestId()), asOf, false);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public RequestViews.Mutation assignment(
      Account actor,
      UUID requestId,
      RequestAssignment.Action action,
      UUID key,
      RequestAssignment input,
      UUID correlationId) {
    var receipt =
        new RequestStore.Receipt(
            requestId,
            UUID.randomUUID(),
            fingerprint(
                serialize(
                    Map.of(
                        "requestId", requestId,
                        "assigneeId", input.assigneeId(),
                        "expectedVersion", input.expectedVersion()))),
            null);
    if (!store.reserve(actor, action.code, key, receipt)) {
      return replay(actor, action.code, key, receipt);
    }

    store.lock(actor, requestId);
    var currentActor = current(actor);
    var request = store.detail(currentActor, requestId);
    if (currentActor.role() != Account.Role.SERVICE_MANAGER) {
      throw new AccessDeniedException("Only a service manager can assign a request");
    }
    if (request.version() != input.expectedVersion()) throw ApiProblem.staleVersion();
    if (!action.fromStatuses.contains(request.status())) throw ApiProblem.notAllowedState();
    if (input.assigneeId().equals(request.assigneeId())) {
      throw ApiProblem.validation("assigneeId", "Выберите другого исполнителя.");
    }
    var assignee = assignees.requireForAssignment(currentActor.serviceId(), input.assigneeId());
    var asOf = checkedWriteTime(request, false);

    var audit = new LinkedHashMap<String, Object>();
    audit.put("previousAssigneeId", request.assigneeId());
    audit.put(
        "previousAssigneeName",
        request.assignee() == null ? null : request.assignee().displayName());
    audit.put("newAssigneeId", assignee.id());
    audit.put("newAssigneeName", assignee.displayName());
    store.assign(requestId, assignee.id());
    store.event(currentActor, receipt, action.eventType, asOf, serialize(audit), correlationId);
    return mutation(receipt, currentActor, store.detail(currentActor, requestId), asOf, false);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public RequestViews.Mutation transition(
      Account actor,
      UUID requestId,
      RequestTransition.Action action,
      UUID key,
      RequestTransition input,
      UUID correlationId) {
    UUID entityId =
        switch (action) {
          case ASK, SUBMIT_RESULT -> UUID.randomUUID();
          default -> null;
        };
    var receipt =
        new RequestStore.Receipt(
            requestId,
            UUID.randomUUID(),
            fingerprint(serialize(input.canonical(requestId, action))),
            entityId);
    if (!store.reserve(actor, action.code, key, receipt)) {
      return replay(actor, action.code, key, receipt);
    }

    store.lock(actor, requestId);
    var currentActor = current(actor);
    var request = store.detail(currentActor, requestId);
    if (!action.allows(currentActor.role())) throw new AccessDeniedException("Action forbidden");
    if (request.version() != input.expectedVersion()) throw ApiProblem.staleVersion();
    if (!action.allows(request)) throw ApiProblem.notAllowedState();
    if (input.resultId() != null && !input.resultId().equals(request.result().id())) {
      throw ApiProblem.staleTarget();
    }
    var asOf = checkedWriteTime(request, false);

    var audit = new LinkedHashMap<String, Object>();
    audit.put("previousStatus", request.status());
    audit.put("newStatus", action.to);
    UUID clarificationId = null;
    UUID resultId = input.resultId();
    UUID closedProposalId = null;
    RequestViews.Outcome outcome = null;
    switch (action) {
      case ASK -> {
        store.openClarification(requestId, entityId, currentActor.id(), asOf);
        clarificationId = entityId;
      }
      case ANSWER ->
          clarificationId = store.closeClarification(requestId, currentActor.id(), null, asOf);
      case SUBMIT_RESULT -> {
        closedProposalId = closePendingProposal(request, asOf, currentActor.id(), audit);
        resultId = entityId;
        audit.put(
            "revisionNumber",
            store.submitResult(requestId, resultId, currentActor.id(), asOf, input.message()));
      }
      case ACCEPT, REFUSE -> {
        boolean refused = action == RequestTransition.Action.REFUSE;
        var due = request.effectiveDueAt();
        outcome =
            new RequestViews.Outcome(
                asOf, due, request.dueKind(), asOf.isAfter(due), refused ? input.message() : null);
        if (refused) {
          if ("WAITING_CLARIFICATION".equals(request.status())) {
            clarificationId = store.closeClarification(requestId, null, currentActor.id(), asOf);
          }
          closedProposalId = closePendingProposal(request, asOf, currentActor.id(), audit);
        }
        audit.put("effectiveDueAt", CreateRequest.timestamp(outcome.effectiveDueAt()));
        audit.put("dueKind", outcome.dueKind());
        audit.put("terminalLate", outcome.late());
      }
      case RETURN -> {
        // The returned revision remains in history while the request is back in progress.
      }
    }
    if (clarificationId != null) audit.put("intervalId", clarificationId);
    if (resultId != null) audit.put("resultId", resultId);
    if (input.message() != null) audit.put(action.messageField, input.message());
    store.transition(
        requestId, action.to, action == RequestTransition.Action.RETURN ? null : resultId, outcome);
    store.event(
        currentActor,
        receipt,
        action.eventType,
        asOf,
        serialize(audit),
        correlationId,
        new RequestStore.EventLinks(clarificationId, resultId, null, null, closedProposalId));
    return mutation(receipt, currentActor, store.detail(currentActor, requestId), asOf, false);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public RequestViews.Mutation deadline(
      Account actor,
      UUID requestId,
      RequestDeadline.Action action,
      UUID key,
      RequestDeadline input,
      UUID correlationId) {
    UUID entityId = action == RequestDeadline.Action.PROPOSE_DUE ? UUID.randomUUID() : null;
    var receipt =
        new RequestStore.Receipt(
            requestId,
            UUID.randomUUID(),
            fingerprint(serialize(input.canonical(requestId))),
            entityId);
    if (!store.reserve(actor, action.code, key, receipt)) {
      return replay(actor, action.code, key, receipt);
    }

    store.lock(actor, requestId);
    var currentActor = current(actor);
    var request = store.detail(currentActor, requestId);
    if (action.role != currentActor.role()) throw new AccessDeniedException("Action forbidden");
    if (request.version() != input.expectedVersion()) throw ApiProblem.staleVersion();
    if (!RequestDeadline.allowedState(request.status())) throw ApiProblem.notAllowedState();
    var proposal = request.proposal();
    boolean decision = action.isDecision();
    if (decision) {
      if (proposal == null || !proposal.id().equals(input.proposalId())) {
        throw ApiProblem.staleProposal();
      }
      if (proposal.status() == Status.EXPIRED) throw ApiProblem.proposalExpired();
      if (proposal.status() != Status.PENDING) throw ApiProblem.staleProposal();
    } else if (action == RequestDeadline.Action.CONFIRM_REQUESTED_DUE
        && request.initialPromisedDueAt() != null) {
      throw ApiProblem.notAllowedState();
    }
    var asOf = checkedWriteTime(request, false);
    if (decision) {
      if (proposal.statusAt(asOf) == Status.EXPIRED) throw ApiProblem.proposalExpired();
    } else if (!action.available(request, asOf)) {
      throw ApiProblem.notAllowedState();
    }

    var audit = new LinkedHashMap<String, Object>();
    var previousDue = request.effectiveDueAt();
    audit.put("previousDueAt", CreateRequest.timestamp(previousDue));
    audit.put("previousDueKind", request.dueKind());
    UUID proposalId = null;
    UUID closedProposalId = null;
    Instant agreedDue = null;
    switch (action) {
      case CONFIRM_REQUESTED_DUE -> {
        closedProposalId = closePendingProposal(request, asOf, currentActor.id(), audit);
        agreedDue = request.requestedDueAt();
      }
      case PROPOSE_DUE -> {
        var offered = input.proposedDueAt();
        if (!offered.isAfter(asOf) || offered.equals(previousDue)) {
          throw ApiProblem.validation(
              "proposedDueAt", "Укажите будущий срок, отличный от действующего.");
        }
        closedProposalId = closePendingProposal(request, asOf, currentActor.id(), audit);
        proposalId = entityId;
        store.proposeDue(requestId, proposalId, currentActor.id(), asOf, input);
        audit.put("proposedDueAt", CreateRequest.timestamp(offered));
        audit.put("reason", input.reason());
      }
      case APPROVE_DUE, REJECT_DUE -> {
        proposalId = proposal.id();
        boolean approved = action == RequestDeadline.Action.APPROVE_DUE;
        store.closeProposal(
            proposalId, approved ? Status.APPROVED : Status.REJECTED, currentActor.id(), asOf);
        audit.put("reason", proposal.reason());
        audit.put("proposedById", proposal.proposedBy());
        audit.put("proposedByName", proposal.proposedByName());
        audit.put("proposedDueAt", CreateRequest.timestamp(proposal.dueAt()));
        if (approved) {
          agreedDue = proposal.dueAt();
          if (asOf.isAfter(previousDue)) {
            audit.put("overdueFrom", CreateRequest.timestamp(previousDue));
            audit.put("overdueUntil", CreateRequest.timestamp(asOf));
          }
        }
      }
    }
    if (agreedDue != null) audit.put("newDueAt", CreateRequest.timestamp(agreedDue));
    if (proposalId != null) audit.put("proposalId", proposalId);
    store.updateDue(requestId, agreedDue);
    store.event(
        currentActor,
        receipt,
        action.eventType,
        asOf,
        serialize(audit),
        correlationId,
        new RequestStore.EventLinks(null, null, null, proposalId, closedProposalId));
    return mutation(receipt, currentActor, store.detail(currentActor, requestId), asOf, false);
  }

  // Deadline commands reach this only after checking that no active proposal blocks the action.
  private UUID closePendingProposal(
      RequestViews.Snapshot request, Instant now, UUID actor, Map<String, Object> audit) {
    var proposal = request.proposal();
    if (proposal == null || proposal.status() != Status.PENDING) return null;
    boolean expired = proposal.statusAt(now) == Status.EXPIRED;
    var status = expired ? Status.EXPIRED : Status.SUPERSEDED;
    var closedAt = expired ? proposal.dueAt() : now;
    store.closeProposal(proposal.id(), status, expired ? null : actor, closedAt);
    audit.put("closedProposalId", proposal.id());
    audit.put("closedProposalStatus", status);
    audit.put("closedProposalAt", CreateRequest.timestamp(closedAt));
    return proposal.id();
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public RequestViews.Mutation comment(
      Account actor, UUID requestId, UUID key, RequestComment input, UUID correlationId) {
    var receipt =
        new RequestStore.Receipt(
            requestId,
            UUID.randomUUID(),
            fingerprint(serialize(input.canonical(requestId))),
            UUID.randomUUID());
    if (!store.reserve(actor, COMMENT, key, receipt)) {
      return replay(actor, COMMENT, key, receipt);
    }

    store.lock(actor, requestId);
    var currentActor = current(actor);
    var request = store.detail(currentActor, requestId);
    if (!input.allowedFor(currentActor.role()))
      throw new AccessDeniedException("Comment forbidden");
    if (request.outcome() != null) throw ApiProblem.notAllowedState();
    var asOf = checkedWriteTime(request, "INTERNAL".equals(input.visibility()));

    store.comment(
        currentActor,
        receipt,
        input,
        asOf,
        serialize(
            Map.of(
                "commentId",
                receipt.entityId(),
                "visibility",
                input.visibility(),
                "text",
                input.text())),
        correlationId);
    return mutation(receipt, currentActor, request, asOf, false);
  }

  private RequestViews.Mutation replay(
      Account actor, String operation, UUID key, RequestStore.Receipt proposed) {
    var committed = store.receipt(actor, operation, key);
    store.lock(actor, committed.requestId());
    var currentActor = current(actor);
    var request = store.detail(currentActor, committed.requestId());
    if (!store.visibleEvent(currentActor, committed)) throw ApiProblem.notFound();
    // RG-06: the incoming target must also be readable before reporting a conflicting key.
    if (!CREATE.equals(operation) && !proposed.requestId().equals(committed.requestId())) {
      store.detail(currentActor, proposed.requestId());
    }
    if (!proposed.fingerprint().equals(committed.fingerprint()))
      throw ApiProblem.idempotencyConflict();
    return mutation(committed, currentActor, request, now(), true);
  }

  private Account current(Account actor) {
    return accounts
        .current(actor.id())
        .orElseThrow(
            () ->
                new AuthenticationCredentialsNotFoundException(
                    "The session account is no longer active"));
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public RequestViews.Page<RequestViews.Row> list(Account actor, RequestQuery query) {
    return store.list(actor, query, now());
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public RequestViews.Detail detail(Account actor, UUID id) {
    var snapshot = store.detail(actor, id);
    return detail(actor, snapshot, now());
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public RequestViews.Page<RequestViews.Event> history(Account actor, UUID id, RequestQuery query) {
    store.detail(actor, id);
    return store.history(actor, id, query);
  }

  private RequestViews.Mutation mutation(
      RequestStore.Receipt receipt,
      Account actor,
      RequestViews.Snapshot request,
      Instant asOf,
      boolean replay) {
    return new RequestViews.Mutation(
        receipt.requestId(),
        receipt.eventId(),
        receipt.entityId(),
        replay,
        detail(actor, request, asOf));
  }

  private RequestViews.Detail detail(Account actor, RequestViews.Snapshot snapshot, Instant asOf) {
    long clarificationMs =
        actor.role() == Account.Role.REQUESTER
            ? 0
            : store.clarificationMillis(snapshot.id(), snapshot.stopAt(asOf));
    return snapshot.detail(actor, asOf, read(snapshot.detailsJson()), clarificationMs);
  }

  private Instant now() {
    return clock.instant().truncatedTo(ChronoUnit.MILLIS);
  }

  // Called with the request row locked. Public writes must not disclose internal discussion.
  private Instant checkedWriteTime(RequestViews.Snapshot request, boolean includeInternal) {
    var at = now();
    if (at.isBefore(request.createdAt())
        || store.hasEventAfter(request.id(), at, includeInternal)) {
      throw ApiProblem.clockRollback();
    }
    return at;
  }

  private String serialize(Object value) {
    try {
      return canonical.writeValueAsString(value);
    } catch (JsonProcessingException failure) {
      throw new IllegalStateException("Could not encode the validated request", failure);
    }
  }

  private JsonNode read(String value) {
    try {
      return json.readTree(value);
    } catch (JsonProcessingException failure) {
      throw new IllegalStateException("Could not decode stored request details", failure);
    }
  }

  private static String fingerprint(String input) {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      return HexFormat.of().formatHex(digest.digest(input.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException failure) {
      throw new IllegalStateException("SHA-256 unavailable", failure);
    }
  }
}

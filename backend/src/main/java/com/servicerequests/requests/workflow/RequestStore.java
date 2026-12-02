package com.servicerequests.requests.workflow;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.servicerequests.auth.access.Account;
import com.servicerequests.web.ApiProblem;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class RequestStore {
  static final String OPEN = "r.terminal_at IS NULL";
  static final String DUE_PASSED = "coalesce(r.current_due_at, r.requested_due_at) < :asOf";
  private static final String FROM_REQUESTS =
      """
      FROM requests r
      JOIN projects p ON p.id = r.project_id
      JOIN services s ON s.id = r.service_id
      JOIN users u ON u.id = r.author_id
      LEFT JOIN users assigned ON assigned.id = r.assignee_id
      """;
  private static final String SELECT_REQUEST =
      """
      SELECT r.*, p.name AS project_name, s.name AS service_name, s.code AS service_code,
          s.department_name, s.email AS department_email, u.display_name AS author_name,
          u.email AS author_email, assigned.display_name AS assignee_name,
          assigned.email AS assignee_email,
          (SELECT c.start_at FROM clarification_intervals c
           WHERE c.request_id = r.id AND c.end_at IS NULL) AS clarification_started_at,
          (SELECT max(e.occurred_at) FROM request_events e
           WHERE r.status = 'IN_PROGRESS' AND e.request_id = r.id AND e.type = 'RETURNED') AS returned_at,
          result.result_text, result.submitted_at,
          EXISTS (SELECT 1 FROM result_revisions prior WHERE prior.request_id = r.id) AS has_results,
          proposal.id AS latest_proposal_id, proposal.status AS proposal_status, proposal.proposed_by,
          proposal.proposed_at, proposal.proposed_due_at, proposal.reason,
          proposer.display_name AS proposer_name,
          EXISTS (SELECT 1 FROM request_events confirmation
                  WHERE confirmation.request_id = r.id AND confirmation.type = 'DUE_CONFIRMED'
                    AND confirmation.occurred_at >= proposal.proposed_due_at) AS confirmed_after_expiry
      """
          + FROM_REQUESTS
          + """
          LEFT JOIN result_revisions result ON result.id = r.result_id
          LEFT JOIN LATERAL (
            SELECT d.* FROM deadline_proposals d WHERE d.request_id = r.id
            ORDER BY d.sequence_no DESC LIMIT 1
          ) proposal ON true
          LEFT JOIN users proposer ON proposer.id = proposal.proposed_by
          """;
  private static final String HISTORY_SCOPE =
      """
      FROM request_events e JOIN users a ON a.id = e.actor_id
      WHERE e.request_id = :request AND (:includeInternal OR e.visibility = 'PUBLIC')
      """;

  private final JdbcClient jdbc;
  private final ObjectMapper json;

  RequestStore(JdbcClient jdbc, ObjectMapper json) {
    this.jdbc = jdbc;
    this.json = json;
  }

  boolean reserve(Account actor, String operation, UUID key, Receipt proposed) {
    return jdbc.sql(
                """
        INSERT INTO idempotency_records
            (actor_id, operation, key, fingerprint, request_id, event_id, entity_id)
        VALUES (:actor, :operation, :key, :fingerprint, :request, :event, :entity)
        ON CONFLICT (actor_id, operation, key) DO NOTHING
        """)
            .param("actor", actor.id())
            .param("operation", operation)
            .param("key", key)
            .param("fingerprint", proposed.fingerprint())
            .param("request", proposed.requestId())
            .param("event", proposed.eventId())
            .param("entity", proposed.entityId())
            .update()
        == 1;
  }

  Receipt receipt(Account actor, String operation, UUID key) {
    return jdbc.sql(
            """
        SELECT request_id, event_id, fingerprint, entity_id
        FROM idempotency_records WHERE actor_id = :actor AND operation = :operation AND key = :key
        """)
        .param("actor", actor.id())
        .param("operation", operation)
        .param("key", key)
        .query(Receipt.class)
        .single();
  }

  UUID route(Account actor, CreateRequest input) {
    boolean canCreate =
        jdbc.sql(
                """
        SELECT p.id FROM projects p JOIN project_members m ON m.project_id = p.id
        WHERE p.id = :project AND p.active AND m.user_id = :actor
        FOR SHARE OF p, m
        """)
            .param("project", input.projectId())
            .param("actor", actor.id())
            .query(UUID.class)
            .optional()
            .isPresent();
    if (!canCreate) {
      throw ApiProblem.validation("projectId", "Проект недоступен для создания заявки.");
    }
    return jdbc.sql("SELECT id FROM services WHERE code = :code AND active FOR SHARE")
        .param("code", input.serviceCode())
        .query(UUID.class)
        .optional()
        .orElseThrow(() -> ApiProblem.validation("serviceCode", "Услуга недоступна."));
  }

  void insert(
      Account actor,
      CreateRequest input,
      Receipt receipt,
      UUID service,
      Instant now,
      String detailsJson,
      UUID correlationId) {
    jdbc.sql(
            """
        INSERT INTO requests (id, author_id, project_id, service_id, description, details,
            status, version, created_at, requested_due_at)
        VALUES (:id, :author, :project, :service, :description, CAST(:details AS jsonb),
            'NEW', 1, :created, :due)
        """)
        .param("id", receipt.requestId())
        .param("author", actor.id())
        .param("project", input.projectId())
        .param("service", service)
        .param("description", input.description())
        .param("details", detailsJson)
        .param("created", databaseTime(now))
        .param("due", databaseTime(input.requestedDueAt()))
        .update();
    event(actor, receipt, "CREATED", now, "{\"status\":\"NEW\"}", correlationId);
  }

  void assign(UUID requestId, UUID assigneeId) {
    jdbc.sql(
            """
        UPDATE requests
        SET assignee_id = :assignee,
            status = CASE WHEN status = 'NEW' THEN 'IN_PROGRESS' ELSE status END,
            version = version + 1
        WHERE id = :id
        """)
        .param("assignee", assigneeId)
        .param("id", requestId)
        .update();
  }

  void event(
      Account actor,
      Receipt receipt,
      String type,
      Instant now,
      String details,
      UUID correlationId) {
    event(
        actor,
        receipt,
        type,
        now,
        details,
        correlationId,
        new EventLinks(null, null, null, null, null));
  }

  void event(
      Account actor,
      Receipt receipt,
      String type,
      Instant now,
      String details,
      UUID correlationId,
      EventLinks links) {
    event(actor, receipt, type, "PUBLIC", now, details, correlationId, links);
  }

  private void event(
      Account actor,
      Receipt receipt,
      String type,
      String visibility,
      Instant now,
      String details,
      UUID correlationId,
      EventLinks links) {
    jdbc.sql(
            """
        INSERT INTO request_events (id, request_id, actor_id, type, visibility, occurred_at,
            details, correlation_id, clarification_id, result_id, comment_id, proposal_id, closed_proposal_id)
        VALUES (:id, :request, :actor, :type, :visibility, :created,
            CAST(:details AS jsonb), :correlation, :clarification, :result, :comment, :proposal, :closedProposal)
        """)
        .param("id", receipt.eventId())
        .param("request", receipt.requestId())
        .param("actor", actor.id())
        .param("type", type)
        .param("visibility", visibility)
        .param("created", databaseTime(now))
        .param("details", details)
        .param("correlation", correlationId)
        .param("clarification", links.clarificationId())
        .param("result", links.resultId())
        .param("comment", links.commentId())
        .param("proposal", links.proposalId())
        .param("closedProposal", links.closedProposalId())
        .update();
  }

  void comment(
      Account actor,
      Receipt receipt,
      RequestComment comment,
      Instant now,
      String details,
      UUID correlationId) {
    jdbc.sql(
            """
        INSERT INTO comments (id, request_id, author_id, comment_text, visibility, created_at)
        VALUES (:id, :request, :author, :text, :visibility, :now)
        """)
        .param("id", receipt.entityId())
        .param("request", receipt.requestId())
        .param("author", actor.id())
        .param("text", comment.text())
        .param("visibility", comment.visibility())
        .param("now", databaseTime(now))
        .update();
    event(
        actor,
        receipt,
        "COMMENT_ADDED",
        comment.visibility(),
        now,
        details,
        correlationId,
        new EventLinks(null, null, receipt.entityId(), null, null));
  }

  void updateDue(UUID requestId, Instant agreedDue) {
    jdbc.sql(
            """
        UPDATE requests SET version = version + 1,
          initial_promised_due_at = coalesce(initial_promised_due_at, :due),
          current_due_at = coalesce(:due, current_due_at)
        WHERE id = :id
        """)
        .param("id", requestId)
        .param("due", agreedDue == null ? null : databaseTime(agreedDue))
        .update();
  }

  void proposeDue(UUID requestId, UUID id, UUID proposer, Instant now, RequestDeadline input) {
    jdbc.sql(
            """
        INSERT INTO deadline_proposals
            (id, request_id, proposed_by, proposed_at, proposed_due_at, reason, status)
        VALUES (:id, :request, :proposer, :now, :due, :reason, 'PENDING')
        """)
        .param("id", id)
        .param("request", requestId)
        .param("proposer", proposer)
        .param("now", databaseTime(now))
        .param("due", databaseTime(input.proposedDueAt()))
        .param("reason", input.reason())
        .update();
  }

  void closeProposal(UUID id, RequestDeadline.Status status, UUID closedBy, Instant at) {
    int updated =
        jdbc.sql(
                """
            UPDATE deadline_proposals SET status = :status, closed_by = :actor, closed_at = :at
            WHERE id = :id AND status = 'PENDING'
            """)
            .param("id", id)
            .param("status", status.name())
            .param("actor", closedBy)
            .param("at", databaseTime(at))
            .update();
    if (updated != 1)
      throw new IllegalStateException("Proposal is no longer pending under request lock");
  }

  void openClarification(UUID requestId, UUID id, UUID actorId, Instant now) {
    jdbc.sql(
            """
        INSERT INTO clarification_intervals (request_id, id, asked_by, start_at)
        VALUES (:request, :id, :actor, :now)
        """)
        .param("request", requestId)
        .param("id", id)
        .param("actor", actorId)
        .param("now", databaseTime(now))
        .update();
  }

  UUID closeClarification(UUID requestId, UUID answeredBy, UUID refusedBy, Instant now) {
    return jdbc.sql(
            """
        UPDATE clarification_intervals SET answered_by = :author, refused_by = :manager, end_at = :now
        WHERE request_id = :request AND end_at IS NULL RETURNING id
        """)
        .param("request", requestId)
        .param("author", answeredBy)
        .param("manager", refusedBy)
        .param("now", databaseTime(now))
        .query(UUID.class)
        .single();
  }

  long clarificationMillis(UUID requestId, Instant stopAt) {
    return jdbc.sql(
            """
        SELECT coalesce(sum(extract(epoch FROM (coalesce(end_at, :stopAt) - start_at)) * 1000), 0)
        FROM clarification_intervals WHERE request_id = :request
        """)
        .param("request", requestId)
        .param("stopAt", databaseTime(stopAt))
        .query(Long.class)
        .single();
  }

  int submitResult(UUID requestId, UUID id, UUID actorId, Instant now, String text) {
    return jdbc.sql(
            """
        INSERT INTO result_revisions
            (request_id, id, submitted_by, submitted_at, result_text, revision_number)
        SELECT :request, :id, :actor, :now, :text, coalesce(max(revision_number), 0) + 1
        FROM result_revisions WHERE request_id = :request
        RETURNING revision_number
        """)
        .param("request", requestId)
        .param("id", id)
        .param("actor", actorId)
        .param("now", databaseTime(now))
        .param("text", text)
        .query(Integer.class)
        .single();
  }

  void transition(UUID requestId, String status, UUID resultId, RequestViews.Outcome outcome) {
    jdbc.sql(
            """
        UPDATE requests SET status = :status, result_id = :result, version = version + 1,
            terminal_at = :terminalAt, terminal_effective_due_at = :effectiveDueAt,
            terminal_due_kind = :dueKind, terminal_late = :late, refusal_reason = :reason
        WHERE id = :id
        """)
        .param("status", status)
        .param("result", resultId)
        .param("terminalAt", outcome == null ? null : databaseTime(outcome.at()))
        .param("effectiveDueAt", outcome == null ? null : databaseTime(outcome.effectiveDueAt()))
        .param("dueKind", outcome == null ? null : outcome.dueKind())
        .param("late", outcome == null ? null : outcome.late())
        .param("reason", outcome == null ? null : outcome.refusalReason())
        .param("id", requestId)
        .update();
  }

  void lock(Account actor, UUID id) {
    var params = new LinkedHashMap<String, Object>();
    String scope = scope(actor, params);
    params.put("id", id);
    jdbc.sql("SELECT r.id FROM requests r WHERE r.id = :id AND " + scope + " FOR UPDATE OF r")
        .params(params)
        .query(UUID.class)
        .optional()
        .orElseThrow(ApiProblem::notFound);
  }

  RequestViews.Snapshot detail(Account actor, UUID id) {
    var params = new LinkedHashMap<String, Object>();
    String scope = scope(actor, params);
    params.put("id", id);
    return jdbc.sql(SELECT_REQUEST + " WHERE r.id = :id AND " + scope)
        .params(params)
        .query(RequestStore::snapshot)
        .optional()
        .orElseThrow(ApiProblem::notFound);
  }

  RequestViews.Page<RequestViews.Row> list(Account actor, RequestQuery query, Instant asOf) {
    return page(actor, query, asOf, null);
  }

  RequestViews.Page<RequestViews.Row> overviewRows(
      Account actor, RequestQuery.Overview query, Instant asOf) {
    return page(actor, query.rows(), asOf, query.view());
  }

  private RequestViews.Page<RequestViews.Row> page(
      Account actor, RequestQuery query, Instant asOf, RequestQuery.View view) {
    var params = new LinkedHashMap<String, Object>();
    var where = new StringBuilder(" WHERE ").append(scope(actor, params));
    filterProjectAndService(where, params, query);
    filter(where, params, "r.status", "status", query.status());
    if (view == RequestQuery.View.OPEN || query.openLate() != null) {
      where.append(" AND ").append(OPEN);
    } else if (view != null) {
      where.append(" AND r.terminal_at IS NOT NULL");
      if (view == RequestQuery.View.LATE_COMPLETED) where.append(" AND r.terminal_late");
    }
    if (query.openLate() != null) {
      where.append(query.openLate() ? " AND (" : " AND NOT (").append(DUE_PASSED).append(")");
      params.put("asOf", databaseTime(asOf));
    }
    long total =
        jdbc.sql("SELECT count(*) " + FROM_REQUESTS + where)
            .params(params)
            .query(Long.class)
            .single();
    var items =
        jdbc.sql(
                SELECT_REQUEST
                    + where
                    + " ORDER BY r.created_at DESC, r.id DESC LIMIT :limit OFFSET :offset")
            .params(params)
            .param("limit", query.size())
            .param("offset", query.offset())
            .query((row, index) -> snapshot(row, index).row(actor, asOf))
            .list();
    return new RequestViews.Page<>(items, query.page(), query.size(), total);
  }

  static void filterProjectAndService(
      StringBuilder where, Map<String, Object> params, RequestQuery query) {
    filter(where, params, "r.project_id", "project", query.project());
    filter(where, params, "s.code", "serviceCode", query.service());
  }

  RequestViews.Page<RequestViews.Event> history(Account viewer, UUID id, RequestQuery query) {
    boolean includeInternal = RequestComment.canReadInternal(viewer.role());
    long total =
        jdbc.sql("SELECT count(*) " + HISTORY_SCOPE)
            .param("request", id)
            .param("includeInternal", includeInternal)
            .query(Long.class)
            .single();
    var items =
        jdbc.sql(
                """
        SELECT e.id, e.type, e.occurred_at, a.display_name, e.details
        """
                    + HISTORY_SCOPE
                    + " ORDER BY e.occurred_at, e.sequence_no LIMIT :limit OFFSET :offset")
            .param("request", id)
            .param("includeInternal", includeInternal)
            .param("limit", query.size())
            .param("offset", query.offset())
            .query(this::mapEvent)
            .list();
    return new RequestViews.Page<>(items, query.page(), query.size(), total);
  }

  boolean visibleEvent(Account viewer, Receipt receipt) {
    return jdbc.sql(
            """
        SELECT true FROM request_events WHERE request_id = :request
        AND id = :event AND (:includeInternal OR visibility = 'PUBLIC')
        AND CASE type
            WHEN 'CLARIFICATION_ASKED' THEN clarification_id = :entity
            WHEN 'RESULT_SUBMITTED' THEN result_id = :entity
            WHEN 'COMMENT_ADDED' THEN comment_id = :entity
            WHEN 'DUE_PROPOSED' THEN proposal_id = :entity
            ELSE CAST(:entity AS uuid) IS NULL
        END
        """)
        .param("request", receipt.requestId())
        .param("event", receipt.eventId())
        .param("entity", receipt.entityId())
        .param("includeInternal", RequestComment.canReadInternal(viewer.role()))
        .query(Boolean.class)
        .optional()
        .isPresent();
  }

  private static String scope(Account actor, Map<String, Object> params) {
    return switch (actor.role()) {
      case REQUESTER -> {
        params.put("actor", actor.id());
        yield "r.author_id = :actor";
      }
      case SERVICE_MANAGER -> {
        if (actor.serviceId() == null) yield "false";
        params.put("service", actor.serviceId());
        yield "r.service_id = :service";
      }
      case EXECUTOR -> {
        if (actor.serviceId() == null) yield "false";
        params.put("service", actor.serviceId());
        params.put("actor", actor.id());
        yield "r.service_id = :service AND r.assignee_id = :actor";
      }
      case ORG_MANAGER -> "true";
    };
  }

  private static void filter(
      StringBuilder where, Map<String, Object> params, String column, String name, Object value) {
    if (value != null) {
      where.append(" AND ").append(column).append(" = :").append(name);
      params.put(name, value);
    }
  }

  private static RequestViews.Snapshot snapshot(ResultSet row, int index) throws SQLException {
    UUID assigneeId = row.getObject("assignee_id", UUID.class);
    UUID resultId = row.getObject("result_id", UUID.class);
    UUID proposalId = row.getObject("latest_proposal_id", UUID.class);
    Instant terminalAt = instant(row, "terminal_at");
    return new RequestViews.Snapshot(
        row.getObject("id", UUID.class),
        new RequestViews.Project(
            row.getObject("project_id", UUID.class), row.getString("project_name")),
        new RequestViews.Service(row.getString("service_code"), row.getString("service_name")),
        row.getString("status"),
        row.getString("description"),
        row.getString("details"),
        row.getInt("version"),
        instant(row, "created_at"),
        instant(row, "requested_due_at"),
        instant(row, "initial_promised_due_at"),
        instant(row, "current_due_at"),
        proposalId == null
            ? null
            : new RequestDeadline.Proposal(
                proposalId,
                RequestDeadline.Status.valueOf(row.getString("proposal_status")),
                instant(row, "proposed_due_at"),
                row.getString("reason"),
                instant(row, "proposed_at"),
                row.getObject("proposed_by", UUID.class),
                row.getString("proposer_name"),
                row.getBoolean("confirmed_after_expiry")),
        new RequestViews.Contact(row.getString("author_name"), row.getString("author_email")),
        new RequestViews.Contact(
            row.getString("department_name"), row.getString("department_email")),
        assigneeId,
        assigneeId == null
            ? null
            : new RequestViews.Contact(
                row.getString("assignee_name"), row.getString("assignee_email")),
        resultId == null
            ? null
            : new RequestViews.Revision(
                resultId,
                row.getString("result_text"),
                CreateRequest.timestamp(instant(row, "submitted_at"))),
        row.getBoolean("has_results"),
        instant(row, "clarification_started_at"),
        instant(row, "returned_at"),
        terminalAt == null
            ? null
            : new RequestViews.Outcome(
                terminalAt,
                instant(row, "terminal_effective_due_at"),
                row.getString("terminal_due_kind"),
                row.getBoolean("terminal_late"),
                row.getString("refusal_reason")));
  }

  private RequestViews.Event mapEvent(ResultSet row, int index) throws SQLException {
    String type = row.getString("type");
    var fields =
        switch (type) {
          case "CREATED" -> List.of("status");
          case "ASSIGNED", "REASSIGNED" -> List.of("previousAssigneeName", "newAssigneeName");
          case "CLARIFICATION_ASKED", "CLARIFICATION_ANSWERED" -> List.of("intervalId", "text");
          case "RESULT_SUBMITTED" ->
              List.of(
                  "resultId",
                  "revisionNumber",
                  "text",
                  "closedProposalId",
                  "closedProposalStatus",
                  "closedProposalAt");
          case "RETURNED" -> List.of("resultId", "reason");
          case "ACCEPTED" -> List.of("resultId", "effectiveDueAt", "dueKind", "terminalLate");
          case "REFUSED" ->
              List.of(
                  "reason",
                  "intervalId",
                  "effectiveDueAt",
                  "dueKind",
                  "terminalLate",
                  "closedProposalId",
                  "closedProposalStatus",
                  "closedProposalAt");
          case "DUE_CONFIRMED" ->
              List.of(
                  "previousDueAt",
                  "newDueAt",
                  "previousDueKind",
                  "closedProposalId",
                  "closedProposalStatus",
                  "closedProposalAt");
          case "DUE_PROPOSED" ->
              List.of(
                  "proposalId",
                  "previousDueAt",
                  "proposedDueAt",
                  "reason",
                  "closedProposalId",
                  "closedProposalStatus",
                  "closedProposalAt");
          case "DUE_APPROVED" ->
              List.of(
                  "proposalId",
                  "previousDueAt",
                  "newDueAt",
                  "previousDueKind",
                  "reason",
                  "proposedByName",
                  "overdueFrom",
                  "overdueUntil");
          case "DUE_REJECTED" ->
              List.of("proposalId", "previousDueAt", "proposedDueAt", "reason", "proposedByName");
          case "COMMENT_ADDED" -> List.of("commentId", "visibility", "text");
          default -> throw new IllegalStateException("Unknown request event " + type);
        };
    var details = json.createObjectNode();
    try {
      var audit = json.readTree(row.getString("details"));
      for (String field : fields) {
        if (audit.has(field)) details.set(field, audit.get(field));
      }
    } catch (JsonProcessingException failure) {
      throw new IllegalStateException("Could not decode the request event", failure);
    }
    return new RequestViews.Event(
        row.getObject("id", UUID.class),
        type,
        CreateRequest.timestamp(instant(row, "occurred_at")),
        row.getString("display_name"),
        details);
  }

  private static Instant instant(ResultSet row, String column) throws SQLException {
    var time = row.getObject(column, OffsetDateTime.class);
    return time == null ? null : time.toInstant();
  }

  private static OffsetDateTime databaseTime(Instant instant) {
    return instant.atOffset(ZoneOffset.UTC);
  }

  record Receipt(UUID requestId, UUID eventId, String fingerprint, UUID entityId) {}

  record EventLinks(
      UUID clarificationId,
      UUID resultId,
      UUID commentId,
      UUID proposalId,
      UUID closedProposalId) {}
}

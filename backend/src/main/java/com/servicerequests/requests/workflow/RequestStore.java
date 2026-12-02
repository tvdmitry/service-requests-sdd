package com.servicerequests.requests.workflow;

import com.servicerequests.auth.access.Account;
import com.servicerequests.web.ApiProblem;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class RequestStore {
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
          assigned.email AS assignee_email
      """
          + FROM_REQUESTS;
  private static final String VISIBLE_EVENTS =
      """
      FROM request_events e JOIN users a ON a.id = e.actor_id
      WHERE e.request_id = :request AND e.visibility = 'PUBLIC'
      """;

  private final JdbcClient jdbc;

  RequestStore(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  boolean reserve(Account actor, String operation, UUID key, Receipt proposed) {
    return jdbc.sql(
                """
        INSERT INTO idempotency_records (actor_id, operation, key, fingerprint, request_id, event_id)
        VALUES (:actor, :operation, :key, :fingerprint, :request, :event)
        ON CONFLICT (actor_id, operation, key) DO NOTHING
        """)
            .param("actor", actor.id())
            .param("operation", operation)
            .param("key", key)
            .param("fingerprint", proposed.fingerprint())
            .param("request", proposed.requestId())
            .param("event", proposed.eventId())
            .update()
        == 1;
  }

  Receipt receipt(Account actor, String operation, UUID key) {
    return jdbc.sql(
            """
        SELECT request_id, event_id, fingerprint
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
    jdbc.sql(
            """
        INSERT INTO request_events (id, request_id, actor_id, type, visibility, occurred_at,
            details, correlation_id)
        VALUES (:id, :request, :actor, :type, 'PUBLIC', :created,
            CAST(:details AS jsonb), :correlation)
        """)
        .param("id", receipt.eventId())
        .param("request", receipt.requestId())
        .param("actor", actor.id())
        .param("type", type)
        .param("created", databaseTime(now))
        .param("details", details)
        .param("correlation", correlationId)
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
    var params = new LinkedHashMap<String, Object>();
    var where = new StringBuilder(" WHERE ").append(scope(actor, params));
    filter(where, params, "r.project_id", "project", query.project());
    filter(where, params, "s.code", "serviceCode", query.service());
    filter(where, params, "r.status", "status", query.status());
    if (query.openLate() != null) {
      where.append(
          query.openLate()
              ? " AND r.requested_due_at < :asOf"
              : " AND r.requested_due_at >= :asOf");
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

  RequestViews.Page<RequestViews.Event> history(UUID id, RequestQuery query) {
    long total =
        jdbc.sql("SELECT count(*) " + VISIBLE_EVENTS)
            .param("request", id)
            .query(Long.class)
            .single();
    var items =
        jdbc.sql(
                """
        SELECT e.id, e.type, e.occurred_at, a.display_name, e.details ->> 'status' AS status,
            e.details ->> 'previousAssigneeName' AS previous_assignee_name,
            e.details ->> 'newAssigneeName' AS new_assignee_name
        """
                    + VISIBLE_EVENTS
                    + " ORDER BY e.occurred_at, e.sequence_no LIMIT :limit OFFSET :offset")
            .param("request", id)
            .param("limit", query.size())
            .param("offset", query.offset())
            .query(RequestStore::visibleEvent)
            .list();
    return new RequestViews.Page<>(items, query.page(), query.size(), total);
  }

  boolean visibleEvent(Receipt receipt) {
    return jdbc.sql(
            "SELECT true FROM request_events WHERE request_id = :request "
                + "AND id = :event AND visibility = 'PUBLIC'")
        .param("request", receipt.requestId())
        .param("event", receipt.eventId())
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
        new RequestViews.Contact(row.getString("author_name"), row.getString("author_email")),
        new RequestViews.Contact(
            row.getString("department_name"), row.getString("department_email")),
        assigneeId,
        assigneeId == null
            ? null
            : new RequestViews.Contact(
                row.getString("assignee_name"), row.getString("assignee_email")));
  }

  private static RequestViews.Event visibleEvent(ResultSet row, int index) throws SQLException {
    String type = row.getString("type");
    Map<String, String> details = new LinkedHashMap<>();
    switch (type) {
      case "CREATED" -> details.put("status", row.getString("status"));
      case "ASSIGNED", "REASSIGNED" -> {
        details.put("previousAssigneeName", row.getString("previous_assignee_name"));
        details.put("newAssigneeName", row.getString("new_assignee_name"));
      }
      default -> throw new IllegalStateException("Unknown public event " + type);
    }
    return new RequestViews.Event(
        row.getObject("id", UUID.class),
        type,
        CreateRequest.timestamp(instant(row, "occurred_at")),
        row.getString("display_name"),
        details);
  }

  private static Instant instant(ResultSet row, String column) throws SQLException {
    return row.getObject(column, OffsetDateTime.class).toInstant();
  }

  private static OffsetDateTime databaseTime(Instant instant) {
    return instant.atOffset(ZoneOffset.UTC);
  }

  record Receipt(UUID requestId, UUID eventId, String fingerprint) {}
}

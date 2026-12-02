package com.servicerequests.catalog;

import com.servicerequests.web.ApiProblem;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class AssigneeCatalog {
  private static final String ACTIVE_EXECUTORS =
      """
      SELECT u.id, u.display_name
      FROM users u
      JOIN service_members m ON m.user_id = u.id
      WHERE m.service_id = :service AND u.active AND u.role = 'EXECUTOR'
      """;

  private final JdbcClient jdbc;

  AssigneeCatalog(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  List<Assignee> list(UUID service) {
    return jdbc.sql(ACTIVE_EXECUTORS + " ORDER BY u.display_name, u.id")
        .param("service", service)
        .query(Assignee.class)
        .list();
  }

  public Assignee requireForAssignment(UUID service, UUID assignee) {
    return jdbc.sql(ACTIVE_EXECUTORS + " AND u.id = :assignee FOR SHARE OF u, m")
        .param("service", service)
        .param("assignee", assignee)
        .query(Assignee.class)
        .optional()
        .orElseThrow(
            () ->
                ApiProblem.validation(
                    "assigneeId", "Выберите активного исполнителя своей службы."));
  }

  public record Assignee(UUID id, String displayName) {}
}

package com.servicerequests.catalog;

import com.servicerequests.web.ApiProblem;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class RequestCatalog {
  private static final String AVAILABLE_PROJECTS =
      """
      FROM projects p
      JOIN project_members m ON m.project_id = p.id
      WHERE m.user_id = :requester AND p.active
      """;
  private static final String ACTIVE_SERVICES = "FROM services s WHERE s.active";

  private final JdbcClient jdbc;

  RequestCatalog(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  Catalog list(UUID requester) {
    var projects =
        jdbc.sql("SELECT p.id, p.name " + AVAILABLE_PROJECTS + " ORDER BY p.name, p.id")
            .param("requester", requester)
            .query(Project.class)
            .list();
    var services =
        jdbc.sql("SELECT s.code, s.name " + ACTIVE_SERVICES + " ORDER BY s.code")
            .query(Service.class)
            .list();
    return new Catalog(projects, services);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public UUID requireRouteForCreation(UUID requester, UUID project, String serviceCode) {
    jdbc.sql("SELECT p.id " + AVAILABLE_PROJECTS + " AND p.id = :project FOR SHARE OF p, m")
        .param("requester", requester)
        .param("project", project)
        .query(UUID.class)
        .optional()
        .orElseThrow(
            () -> ApiProblem.validation("projectId", "Проект недоступен для создания заявки."));
    return jdbc.sql("SELECT s.id " + ACTIVE_SERVICES + " AND s.code = :code FOR SHARE OF s")
        .param("code", serviceCode)
        .query(UUID.class)
        .optional()
        .orElseThrow(() -> ApiProblem.validation("serviceCode", "Услуга недоступна."));
  }

  record Catalog(List<Project> projects, List<Service> services) {}

  record Project(UUID id, String name) {}

  record Service(String code, String name) {}
}

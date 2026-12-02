package com.servicerequests.catalog;

import com.servicerequests.auth.access.Account;
import java.util.List;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class CatalogController {
  private final JdbcClient jdbc;
  private final AssigneeCatalog assigneeCatalog;

  CatalogController(JdbcClient jdbc, AssigneeCatalog assigneeCatalog) {
    this.jdbc = jdbc;
    this.assigneeCatalog = assigneeCatalog;
  }

  @GetMapping("/api/catalog")
  ResponseEntity<Catalog> catalog(@AuthenticationPrincipal Account requester) {
    var projects =
        jdbc.sql(
                """
                SELECT p.id, p.name
                FROM projects p
                JOIN project_members m ON m.project_id = p.id
                WHERE m.user_id = :user AND p.active
                ORDER BY p.name, p.id
                """)
            .param("user", requester.id())
            .query(Project.class)
            .list();
    var services =
        jdbc.sql("SELECT code, name FROM services WHERE active ORDER BY code")
            .query(Service.class)
            .list();
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(new Catalog(projects, services));
  }

  @GetMapping("/api/catalog/assignees")
  ResponseEntity<Assignees> assignees(@AuthenticationPrincipal Account manager) {
    if (manager.serviceId() == null) {
      throw new AccessDeniedException("The account has no active service");
    }
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(new Assignees(assigneeCatalog.list(manager.serviceId())));
  }

  record Catalog(List<Project> projects, List<Service> services) {}

  record Project(UUID id, String name) {}

  record Service(String code, String name) {}

  record Assignees(List<AssigneeCatalog.Assignee> assignees) {}
}

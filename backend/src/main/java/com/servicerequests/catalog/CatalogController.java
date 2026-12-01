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

  CatalogController(JdbcClient jdbc) {
    this.jdbc = jdbc;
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
    var assignees =
        jdbc.sql(
                """
                SELECT u.id, u.display_name
                FROM users u
                JOIN service_members m ON m.user_id = u.id
                WHERE m.service_id = :service AND u.active AND u.role = 'EXECUTOR'
                ORDER BY u.display_name, u.id
                """)
            .param("service", manager.serviceId())
            .query(Assignee.class)
            .list();
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new Assignees(assignees));
  }

  record Catalog(List<Project> projects, List<Service> services) {}

  record Project(UUID id, String name) {}

  record Service(String code, String name) {}

  record Assignees(List<Assignee> assignees) {}

  record Assignee(UUID id, String displayName) {}
}

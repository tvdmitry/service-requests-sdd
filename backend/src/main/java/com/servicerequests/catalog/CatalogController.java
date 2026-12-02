package com.servicerequests.catalog;

import com.servicerequests.auth.access.Account;
import java.util.List;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class CatalogController {
  private final RequestCatalog requestCatalog;
  private final AssigneeCatalog assigneeCatalog;

  CatalogController(RequestCatalog requestCatalog, AssigneeCatalog assigneeCatalog) {
    this.requestCatalog = requestCatalog;
    this.assigneeCatalog = assigneeCatalog;
  }

  @GetMapping("/api/catalog")
  ResponseEntity<RequestCatalog.Catalog> catalog(@AuthenticationPrincipal Account requester) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(requestCatalog.list(requester.id()));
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

  record Assignees(List<AssigneeCatalog.Assignee> assignees) {}
}

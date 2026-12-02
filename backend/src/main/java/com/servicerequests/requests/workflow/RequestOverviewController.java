package com.servicerequests.requests.workflow;

import com.servicerequests.auth.access.Account;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
class RequestOverviewController {
  private final RequestOverview overview;

  RequestOverviewController(RequestOverview overview) {
    this.overview = overview;
  }

  @GetMapping("/api/reports/overview")
  ResponseEntity<RequestOverview.Overview> read(
      @AuthenticationPrincipal Account account, @RequestParam MultiValueMap<String, String> query) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(overview.read(account, RequestQuery.overview(query)));
  }
}

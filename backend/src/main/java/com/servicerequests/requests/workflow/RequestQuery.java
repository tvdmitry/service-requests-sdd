package com.servicerequests.requests.workflow;

import com.servicerequests.web.ApiProblem;
import java.util.Set;
import java.util.UUID;
import org.springframework.util.MultiValueMap;

record RequestQuery(
    int page, int size, UUID project, String service, String status, Boolean openLate) {
  private static final Set<String> TERMINAL_STATUSES = Set.of("ACCEPTED", "REFUSED");
  private static final Set<String> STATUSES =
      Set.of(
          "NEW",
          "IN_PROGRESS",
          "WAITING_CLARIFICATION",
          "WAITING_ACCEPTANCE",
          "ACCEPTED",
          "REFUSED");

  static RequestQuery list(MultiValueMap<String, String> values) {
    validateKeys(values, Set.of("page", "size", "projectId", "serviceCode", "status", "openLate"));
    return filters(values);
  }

  static Overview overview(MultiValueMap<String, String> values) {
    validateKeys(
        values, Set.of("view", "page", "size", "projectId", "serviceCode", "status", "openLate"));
    String mode = values.getFirst("view");
    View view;
    try {
      view = mode == null ? View.OPEN : View.valueOf(mode);
    } catch (IllegalArgumentException unknown) {
      throw invalid("view");
    }
    if (view != View.OPEN && values.containsKey("openLate")) throw invalid("openLate");
    RequestQuery query = filters(values);
    if (query.status() != null
        && TERMINAL_STATUSES.contains(query.status()) == (view == View.OPEN)) {
      throw invalid("status");
    }
    return new Overview(view, query);
  }

  private static RequestQuery filters(MultiValueMap<String, String> values) {
    String project = values.getFirst("projectId");
    String service = values.getFirst("serviceCode");
    String status = values.getFirst("status");
    String late = values.getFirst("openLate");
    if (service != null && !CreateRequest.SERVICES.contains(service)) {
      throw invalid("serviceCode");
    }
    if (status != null && !STATUSES.contains(status)) {
      throw invalid("status");
    }
    if (late != null && !Set.of("true", "false").contains(late)) {
      throw invalid("openLate");
    }
    return new RequestQuery(
        page(values),
        size(values),
        project == null ? null : CreateRequest.parseId(project),
        service,
        status,
        late == null ? null : Boolean.valueOf(late));
  }

  static RequestQuery history(MultiValueMap<String, String> values) {
    validateKeys(values, Set.of("page", "size"));
    return new RequestQuery(page(values), size(values), null, null, null, null);
  }

  long offset() {
    return (long) page * size;
  }

  private static int page(MultiValueMap<String, String> values) {
    return integer(values, "page", 0, 0, Integer.MAX_VALUE);
  }

  private static int size(MultiValueMap<String, String> values) {
    return integer(values, "size", 20, 1, 100);
  }

  private static int integer(
      MultiValueMap<String, String> values, String name, int fallback, int min, int max) {
    String value = values.getFirst(name);
    if (value == null) return fallback;
    try {
      int number = Integer.parseInt(value);
      if (number >= min && number <= max) return number;
    } catch (NumberFormatException ignored) {
      // Invalid number syntax and range share the same response.
    }
    throw invalid(name);
  }

  private static void validateKeys(MultiValueMap<String, String> values, Set<String> allowed) {
    values.forEach(
        (name, entries) -> {
          if (!allowed.contains(name) || entries.size() != 1) {
            throw invalid(name);
          }
        });
  }

  private static ApiProblem invalid(String field) {
    return ApiProblem.validation(field, "Недопустимый параметр.");
  }

  enum View {
    OPEN,
    LATE_COMPLETED,
    COMPLETED
  }

  record Overview(View view, RequestQuery rows) {}
}

package com.servicerequests;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doAnswer;

import com.fasterxml.jackson.databind.JsonNode;
import com.servicerequests.demo.DemoSeed;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

@Testcontainers
@ActiveProfiles("demo")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class RequestOverviewIT {
  private static final String OVERVIEW = "/api/reports/overview";
  private static final String P1 = "00000000-0000-4000-8000-000000000101";
  private static final String P2 = "00000000-0000-4000-8000-000000000102";
  private static final String PILOT = "00000000-0000-4000-8000-000000000103";
  private static final Instant F = Instant.parse("2026-02-28T00:00:00Z");
  private static final DateTimeFormatter TIMESTAMP =
      new DateTimeFormatterBuilder().appendInstant(3).toFormatter();
  private static volatile Instant time = F;

  @Container
  private static final PostgreSQLContainer<?> DATABASE =
      new PostgreSQLContainer<>(
          DockerImageName.parse(
              "postgres@sha256:c7526c0f6c3f30260a563d7bcf8ad778effac59a44f8ffa86678c35418338609"));

  @DynamicPropertySource
  static void databaseProperties(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", DATABASE::getJdbcUrl);
    registry.add("spring.datasource.username", DATABASE::getUsername);
    registry.add("spring.datasource.password", DATABASE::getPassword);
  }

  @TestConfiguration
  static class FixedTime {
    @Bean
    @Primary
    Clock overviewClock() {
      return new Clock() {
        @Override
        public ZoneId getZone() {
          return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
          return Clock.fixed(time, zone);
        }

        @Override
        public Instant instant() {
          return time;
        }
      };
    }
  }

  @Autowired private TestRestTemplate http;
  @MockitoSpyBean private JdbcClient jdbc;

  @BeforeAll
  static void installDemoDataset(@Autowired DemoSeed seed) {
    assertThat(seed.load()).isTrue();
  }

  @Test
  @Order(1)
  void matchesTheApprovedRowsCohortsAndDurationOracles() {
    String org = login("org.manager");
    // Fail on the missing HTTP capability before constructing the control dataset.
    report(org, "");
    String author = login("requester");
    String it = login("manager.it");
    String transport = login("manager.transport");

    var one = create(author, F, P1, false, 12);
    one.assign(it, false);
    one.act(it, "ask", Map.of("text", "Первый вопрос"));
    at(F, 1);
    one.act(author, "answer", Map.of("text", "Первый ответ"));
    at(F, 4);
    one.act(it, "ask", Map.of("text", "Второй вопрос"));
    at(F, 5);
    var duration = get(it, one.path()).path("durations");
    fields(
        duration,
        "calendarMs",
        18_000_000L,
        "clarificationMs",
        7_200_000L,
        "calendarWithoutClarificationMs",
        10_800_000L);
    assertThat(get(author, one.path()).path("durations").isNull()).isTrue();

    var two = create(author, F, P1, false, 12);
    two.confirm(it);
    two.assign(it, false);
    at(F, 5);
    two.reschedule(it, author, F.plus(24, ChronoUnit.HOURS));
    at(F, 30);
    two.reschedule(it, author, F.plus(96, ChronoUnit.HOURS));
    at(F, 40);
    two.submit(it);

    var three = create(author, F, P1, false, 12);
    three.confirm(it);
    three.assign(it, false);
    three.comment(author, "PUBLIC");
    three.comment(it, "INTERNAL");
    three.submit(it);
    at(F, 12);
    three.accept(author);

    var four = create(author, F, P2, false, 12);
    four.confirm(it);
    four.assign(it, false);
    for (int i = 0; i < 2; i++) {
      four.submit(it);
      four.act(author, "return", Map.of("resultId", four.resultId, "reason", "Доработка"));
    }
    four.submit(it);
    at(F, 30);
    four.accept(author);

    var five = create(author, F, P1, true, 12);
    five.confirm(transport);
    at(F, 24);
    five.refuse(transport);
    var six = create(author, F, P2, true, 12);
    six.confirm(transport);
    at(F, 6);
    six.refuse(transport);
    var seven = create(author, F, P2, true, 9);
    seven.assign(transport, true);
    seven.submit(transport);
    at(F, 10);
    seven.accept(author);
    Instant march = F.plus(24, ChronoUnit.HOURS);
    var eight = create(author, march.minusMillis(1), P2, false, 9);
    at(march.minusMillis(1), 6);
    eight.refuse(it);
    var nine = create(author, march, P2, true, 24);

    at(F, 72);
    var open = report(org, "");
    assertThat(open.path("asOf").asText()).isEqualTo("2026-03-03T00:00:00.000Z");
    rows(open, one, two, nine);
    fields(open.path("openTotals"), "all", 3, "late", 2);
    var feb = open.at("/cohorts/0");
    assertThat(feb.path("month").asText()).isEqualTo("2026-02");
    fields(
        feb,
        "total",
        8,
        "open",
        2,
        "promised",
        5,
        "afterFirstPromise",
        3,
        "accepted",
        3,
        "acceptedLate",
        2,
        "refused",
        3,
        "refusedLate",
        1,
        "returns",
        2,
        "reschedules",
        2,
        "onTimeAcceptedWithPromise",
        1,
        "acceptedWithPromise",
        2);
    assertThat(feb.path("medianAcceptedHours").asDouble()).isEqualTo(12.0);
    assertThat(feb.path("medianRefusedHours").asDouble()).isEqualTo(6.0);
    var marchCohort = open.at("/cohorts/1");
    assertThat(marchCohort.path("month").asText()).isEqualTo("2026-03");
    fields(marchCohort, "total", 1, "open", 1, "promised", 0, "acceptedWithPromise", 0);
    assertThat(marchCohort.path("medianAcceptedHours").isNull()).isTrue();
    assertThat(marchCohort.path("medianRefusedHours").isNull()).isTrue();

    var complete = report(org, "?view=COMPLETED");
    var late = report(org, "?view=LATE_COMPLETED");
    rows(complete, three, four, five, six, seven, eight);
    rows(late, four, five, seven);
    assertThat(row(complete, three).path("terminalLate").asBoolean()).isFalse();
    assertThat(row(complete, four).path("terminalLate").asBoolean()).isTrue();
    assertThat(row(open, two).path("dueKind").asText()).isEqualTo("PROMISED");
    assertThat(row(open, one).path("dueKind").asText()).isEqualTo("REQUESTED");
    assertThat(row(open, two).path("acceptanceOver24h").asBoolean()).isTrue();
    assertThat(get(org, two.path()).path("currentDueAt").asText())
        .isEqualTo("2026-03-04T00:00:00.000Z");
    assertThat(get(org, two.path()).path("initialPromisedDueAt").asText())
        .isEqualTo("2026-02-28T12:00:00.000Z");
    fields(
        get(org, three.path()).path("durations"),
        "calendarMs",
        43_200_000L,
        "clarificationMs",
        0,
        "calendarWithoutClarificationMs",
        43_200_000L);
    assertThat(get(org, three.path()).path("availableActions")).isEmpty();
    assertThat(get(org, three.path() + "/history").toString()).contains("PUBLIC", "INTERNAL");
    assertThat(get(author, three.path() + "/history").toString()).doesNotContain("INTERNAL");
    assertThat(row(complete, three).toString())
        .doesNotContain("INTERNAL", "PUBLIC", "contacts", "description");
    assertThat(
            three
                .command(org, "/comments", Map.of("text", "Запись", "visibility", "PUBLIC"))
                .getStatusCode()
                .value())
        .isEqualTo(403);

    rows(report(org, "?openLate=true"), one, nine);
    rows(report(org, "?openLate=false"), two);
    assertThat(report(org, "?openLate=false").path("openTotals"))
        .isEqualTo(open.path("openTotals"));
    var waiting = report(org, "?status=WAITING_ACCEPTANCE");
    rows(waiting, two);
    fields(waiting.path("openTotals"), "all", 1, "late", 0);
    assertThat(waiting.path("cohorts")).isEqualTo(open.path("cohorts"));

    String transportP2 = "&serviceCode=TRANSPORT&projectId=" + P2;
    for (String view : List.of("COMPLETED", "LATE_COMPLETED")) {
      String path = "?view=" + view;
      var selected = report(org, path + transportP2);
      rows(selected, view.equals("COMPLETED") ? new Work[] {six, seven} : new Work[] {seven});
      rows(
          report(org, path + "&status=ACCEPTED"),
          view.equals("COMPLETED") ? new Work[] {three, four, seven} : new Work[] {four, seven});
      rows(
          report(org, path + "&status=REFUSED"),
          view.equals("COMPLETED") ? new Work[] {five, six, eight} : new Work[] {five});
      var accepted = report(org, path + transportP2 + "&status=ACCEPTED");
      rows(accepted, seven);
      assertThat(accepted.path("openTotals")).isEqualTo(selected.path("openTotals"));
      assertThat(accepted.path("cohorts")).isEqualTo(selected.path("cohorts"));
      fields(selected.at("/cohorts/0"), "total", 2, "refused", 1, "accepted", 1);
      fields(selected.path("openTotals"), "all", 1, "late", 1);
      invalid(org, path + "&openLate=false", "openLate");
      invalid(org, path + "&status=NEW", "status");
    }
    assertThat(late.path("cohorts")).isEqualTo(complete.path("cohorts"));
    assertThat(late.path("openTotals")).isEqualTo(complete.path("openTotals"));
    var empty = report(org, "?projectId=" + UUID.randomUUID());
    rows(empty);
    fields(empty.path("openTotals"), "all", 0, "late", 0);
    assertThat(empty.path("cohorts")).isEmpty();
    invalid(org, "?size=101", "size");
    invalid(org, "?size=0", "size");
    invalid(org, "?view=OPEN&status=ACCEPTED", "status");
    invalid(org, "?view=UNKNOWN", "view");
    invalid(org, "?q=текст", "q");
    invalid(org, "?view=OPEN&view=COMPLETED", "view");
    assertThat(report(org, "?size=100").at("/rows/size").asInt()).isEqualTo(100);
    var first = report(org, "?size=2").path("rows");
    var second = report(org, "?size=2&page=1").path("rows");
    assertThat(first.path("total").asInt()).isEqualTo(3);
    assertThat(pageIds(first)).hasSize(2).startsWith(nine.id);
    assertThat(pageIds(second)).hasSize(1);
    var tied = List.of(first.at("/items/1/id").asText(), second.at("/items/0/id").asText());
    assertThat(tied)
        .containsExactlyInAnyOrder(one.id, two.id)
        .isSortedAccordingTo(java.util.Comparator.reverseOrder());
    assertThat(report(org, "?size=2&page=2").at("/rows/items")).isEmpty();

    for (String view : List.of("OPEN", "LATE_COMPLETED", "COMPLETED")) {
      assertThat(exchange("GET", OVERVIEW + "?view=" + view, null, null).getStatusCode().value())
          .isEqualTo(401);
      for (String forbidden : List.of(author, it, transport, login("executor.it"))) {
        assertThat(
                exchange("GET", OVERVIEW + "?view=" + view, forbidden, null)
                    .getStatusCode()
                    .value())
            .isEqualTo(403);
      }
    }

    Instant april = Instant.parse("2026-04-01T00:00:00Z");
    var beforeFirstPromise = create(author, april, P1, true, 12);
    beforeFirstPromise.confirm(transport);
    beforeFirstPromise.assign(transport, true);
    at(april, 11);
    beforeFirstPromise.reschedule(transport, author, april.plus(15, ChronoUnit.HOURS));
    beforeFirstPromise.submit(transport);
    at(april, 14);
    beforeFirstPromise.accept(author);

    var firstAgreement = create(author, april, P1, true, 12);
    firstAgreement.reschedule(transport, author, april.plus(20, ChronoUnit.HOURS));
    firstAgreement.assign(transport, true);
    firstAgreement.submit(transport);
    time = april.plus(14, ChronoUnit.HOURS).plus(6, ChronoUnit.MINUTES);
    firstAgreement.accept(author);
    var earlyReschedules = report(org, "?view=COMPLETED&serviceCode=TRANSPORT&projectId=" + P1);
    var aprilCohort = earlyReschedules.at("/cohorts/1");
    assertThat(aprilCohort.path("month").asText()).isEqualTo("2026-04");
    fields(
        aprilCohort,
        "acceptedWithPromise",
        2,
        "onTimeAcceptedWithPromise",
        2,
        "afterFirstPromise",
        1,
        "reschedules",
        2,
        "acceptedLate",
        0);
    assertThat(aprilCohort.path("medianAcceptedHours").asDouble()).isEqualTo(14.1);
    assertThat(row(earlyReschedules, beforeFirstPromise).path("terminalLate").asBoolean())
        .isFalse();
  }

  @Test
  @Order(2)
  void keepsOneSnapshotAcrossConcurrentTerminalCommit() throws Exception {
    String org = login("org.manager");
    String author = login("requester.other");
    String manager = login("manager.it");
    String filter = "?projectId=" + PILOT;
    report(org, filter);
    Instant start = Instant.parse("2026-07-01T00:00:00Z");
    var work = create(author, start, PILOT, false, 12);
    at(start, 12);
    assertThat(report(org, filter).at("/openTotals/late").asInt()).isZero();
    time = time.plusMillis(1);
    var reachedAggregation = new CountDownLatch(1);
    var allowAggregation = new CountDownLatch(1);
    // Pause before the real aggregate SQL. The service has already read its page.
    doAnswer(
            invocation -> {
              reachedAggregation.countDown();
              assertThat(allowAggregation.await(10, TimeUnit.SECONDS)).isTrue();
              return invocation.callRealMethod();
            })
        .when(jdbc)
        .sql(argThat(sql -> sql != null && sql.startsWith("WITH scoped AS")));

    try (var pool = Executors.newSingleThreadExecutor()) {
      var inFlight = pool.submit(() -> report(org, filter));
      try {
        assertThat(reachedAggregation.await(10, TimeUnit.SECONDS)).isTrue();
        work.refuse(manager);
      } finally {
        allowAggregation.countDown();
      }
      var result = inFlight.get(10, TimeUnit.SECONDS);
      rows(result, work);
      fields(result.path("openTotals"), "all", 1, "late", 1);
      fields(result.at("/cohorts/0"), "open", 1, "refused", 0);
    }
    rows(report(org, filter));
    var next = report(org, filter + "&view=LATE_COMPLETED");
    rows(next, work);
    fields(next.path("openTotals"), "all", 0, "late", 0);
    fields(next.at("/cohorts/0"), "open", 0, "refused", 1, "refusedLate", 1);
  }

  private static void at(Instant start, int hours) {
    time = start.plus(hours, ChronoUnit.HOURS);
  }

  private Work create(String author, Instant start, String project, boolean transport, int due) {
    time = start;
    return new Work(
        ok(
                exchange(
                    "POST",
                    "/api/requests",
                    author,
                    Map.of(
                        "projectId",
                        project,
                        "serviceCode",
                        transport ? "TRANSPORT" : "IT_SUPPORT",
                        "description",
                        "Синтетическая заявка для сводки",
                        "requestedDueAt",
                        TIMESTAMP.format(start.plus(due, ChronoUnit.HOURS)),
                        "details",
                        transport
                            ? Map.of(
                                "pickup",
                                "Офис",
                                "destination",
                                "Стенд",
                                "tripAt",
                                TIMESTAMP.format(start.plus(200, ChronoUnit.HOURS)),
                                "passengerCount",
                                4)
                            : Map.of(
                                "issueType",
                                "ACCESS",
                                "locationOrSystem",
                                "Стенд",
                                "impact",
                                "Проверка"))),
                201)
            .path("requestId")
            .asText());
  }

  private final class Work {
    private final String id;
    private int version = 1;
    private String resultId;

    private Work(String id) {
      this.id = id;
    }

    String path() {
      return "/api/requests/" + id;
    }

    ResponseEntity<JsonNode> command(String actor, String endpoint, Map<String, Object> input) {
      return exchange("POST", path() + endpoint, actor, input);
    }

    JsonNode act(String actor, String action, Map<String, Object> input) {
      var fields = new LinkedHashMap<>(input);
      fields.put("expectedVersion", version);
      var outcome = ok(command(actor, "/actions/" + action, fields), 200);
      version = outcome.at("/request/version").asInt();
      return outcome;
    }

    void assign(String manager, boolean transport) {
      act(
          manager,
          "assign",
          Map.of(
              "assigneeId",
              transport
                  ? "00000000-0000-4000-8000-000000000004"
                  : "00000000-0000-4000-8000-000000000003"));
    }

    void confirm(String manager) {
      act(manager, "confirm_requested_due", Map.of());
    }

    void reschedule(String manager, String author, Instant newDate) {
      String proposal =
          act(
                  manager,
                  "propose_due",
                  Map.of("proposedDueAt", TIMESTAMP.format(newDate), "reason", "Новый срок"))
              .path("entityId")
              .asText();
      act(author, "approve_due", Map.of("proposalId", proposal));
    }

    void submit(String manager) {
      resultId =
          act(manager, "submit_result", Map.of("text", "Результат")).path("entityId").asText();
    }

    void accept(String author) {
      act(author, "accept", Map.of("resultId", resultId));
    }

    void refuse(String manager) {
      act(manager, "refuse", Map.of("reason", "Причина отказа"));
    }

    void comment(String actor, String visibility) {
      version =
          ok(
                  command(
                      actor,
                      "/comments",
                      Map.of("text", "Обсуждение " + visibility, "visibility", visibility)),
                  201)
              .at("/request/version")
              .asInt();
    }
  }

  private JsonNode report(String org, String query) {
    return get(org, OVERVIEW + query);
  }

  private JsonNode get(String cookie, String url) {
    return ok(exchange("GET", url, cookie, null), 200);
  }

  private void invalid(String org, String query, String field) {
    var error = ok(exchange("GET", OVERVIEW + query, org, null), 422);
    assertThat(error.path("code").asText()).isEqualTo("VALIDATION_FAILED");
    assertThat(error.path("fieldErrors").path(field).asText()).isNotBlank();
  }

  private String login(String username) {
    var csrf = exchange("GET", "/api/auth/csrf", null, null);
    var login =
        post(
            "/api/auth/login",
            cookie(csrf),
            ok(csrf, 200).path("token").asText(),
            Map.of("username", username, "password", "Demo-T02-2026!"));
    ok(login, 200);
    return cookie(login);
  }

  private ResponseEntity<JsonNode> exchange(
      String method, String path, String cookie, Object data) {
    if (method.equals("POST")) {
      return post(path, cookie, get(cookie, "/api/auth/csrf").path("token").asText(), data);
    }
    return http.exchange(path, HttpMethod.GET, new HttpEntity<>(headers(cookie)), JsonNode.class);
  }

  private ResponseEntity<JsonNode> post(String path, String cookie, String csrf, Object data) {
    var headers = headers(cookie);
    headers.set("X-CSRF-Token", csrf);
    headers.set("Idempotency-Key", UUID.randomUUID().toString());
    return http.exchange(path, HttpMethod.POST, new HttpEntity<>(data, headers), JsonNode.class);
  }

  private static HttpHeaders headers(String cookie) {
    var headers = new HttpHeaders();
    if (cookie != null) headers.set(HttpHeaders.COOKIE, cookie);
    return headers;
  }

  private static String cookie(ResponseEntity<JsonNode> response) {
    return response.getHeaders().getFirst(HttpHeaders.SET_COOKIE).split(";", 2)[0];
  }

  private static JsonNode ok(ResponseEntity<JsonNode> response, int status) {
    assertThat(response.getStatusCode().value()).as("%s", response.getBody()).isEqualTo(status);
    return response.getBody();
  }

  private static void fields(JsonNode node, Object... pairs) {
    for (int i = 0; i < pairs.length; i += 2) {
      String name = (String) pairs[i];
      assertThat(node.path(name).longValue())
          .as(name)
          .isEqualTo(((Number) pairs[i + 1]).longValue());
      assertThat(node.path(name).isIntegralNumber()).as(name).isTrue();
    }
  }

  private static void rows(JsonNode result, Work... expected) {
    assertThat(pageIds(result.path("rows")))
        .containsExactlyInAnyOrder(
            java.util.Arrays.stream(expected).map(work -> work.id).toArray(String[]::new));
    assertThat(result.at("/rows/total").asInt()).isEqualTo(expected.length);
  }

  private static List<String> pageIds(JsonNode page) {
    var ids = new ArrayList<String>();
    page.path("items").forEach(row -> ids.add(row.path("id").asText()));
    return ids;
  }

  private static JsonNode row(JsonNode result, Work work) {
    for (var item : result.at("/rows/items")) {
      if (item.path("id").asText().equals(work.id)) return item;
    }
    throw new AssertionError("Missing row " + work.id);
  }
}

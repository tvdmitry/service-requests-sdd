package com.servicerequests;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.servicerequests.demo.DemoSeed;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

@Testcontainers
@ActiveProfiles("demo")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class RequestCreationIT {
  private static final String REQUESTS = "/api/requests";
  private static final String FORUM = "00000000-0000-4000-8000-000000000101";
  private static final String PILOT = "00000000-0000-4000-8000-000000000103";
  private static final String ARCHIVE = "00000000-0000-4000-8000-000000000104";
  private static final String NOW = "2026-12-02T12:00:00.000Z";
  private static final String DUE = "2026-12-03T22:00:00.000Z";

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
    Clock fixedRequestTime() {
      return Clock.fixed(Instant.parse(NOW), ZoneOffset.UTC);
    }
  }

  @Autowired private TestRestTemplate http;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private DataSource dataSource;
  @Autowired private ObjectMapper json;

  @BeforeAll
  static void installDemoDataset(@Autowired DemoSeed seed) {
    assertThat(seed.load()).isTrue();
  }

  @Test
  void bothFormsReachTheirServiceAndExposeTheInitialProjection() {
    var author = signIn("requester");
    var it = create(author, UUID.randomUUID(), it("  Проверка доступа  "));
    var van = create(author, UUID.randomUUID(), transport("Поездка", 50));
    assertThat(it.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    assertThat(van.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    assertThat(it.getHeaders().getCacheControl()).isEqualTo("no-store");
    String itId = body(it).path("requestId").asText();
    String vanId = body(van).path("requestId").asText();
    assertThat(it.getHeaders().getLocation()).hasToString(REQUESTS + "/" + itId);
    var detail = body(it).path("request");
    assertThat(detail.path("status").asText()).isEqualTo("NEW");
    assertThat(detail.path("version").asInt()).isEqualTo(1);
    assertThat(detail.path("description").asText()).isEqualTo("Проверка доступа");
    assertThat(detail.path("details").path("locationOrSystem").asText()).isEqualTo("Стенд");
    assertThat(detail.path("project").path("id").asText()).isEqualTo(FORUM);
    assertThat(detail.path("responsible").asText()).isEqualTo("ИТ-служба");
    assertThat(detail.path("effectiveDueAt").asText()).isEqualTo(DUE);
    assertThat(detail.path("asOf").asText()).isEqualTo(NOW);
    assertThat(detail.path("dueKind").asText()).isEqualTo("REQUESTED");
    assertThat(detail.path("nextAction").path("code").asText()).isEqualTo("ASSIGN");
    assertThat(detail.path("nextAction").path("role").asText()).isEqualTo("SERVICE_MANAGER");
    assertThat(detail.path("blockedReason").asText()).isEqualTo("UNASSIGNED");
    assertThat(detail.path("attention").isEmpty()).isTrue();
    assertThat(detail.path("availableActions").isEmpty()).isTrue();
    assertThat(detail.path("contacts").path("author").path("email").asText())
        .isEqualTo("requester@demo.invalid");
    assertThat(detail.path("durations").isNull()).isTrue();
    assertThat(body(van).at("/request/details/passengerCount").asInt()).isEqualTo(50);
    assertThat(body(van).at("/request/details/tripAt").asText()).isEqualTo(DUE);
    assertThat(body(van).at("/request/responsible").asText()).isEqualTo("Транспортная служба");

    var itManager = signIn("manager.it");
    var transportManager = signIn("manager.transport");
    assertThat(ids(get(REQUESTS, itManager))).contains(itId).doesNotContain(vanId);
    assertThat(ids(get(REQUESTS, transportManager))).contains(vanId).doesNotContain(itId);
    assertThat(
            ids(
                get(
                    REQUESTS
                        + "?serviceCode=TRANSPORT&projectId="
                        + FORUM
                        + "&status=NEW&openLate=false&page=0&size=100",
                    author)))
        .contains(vanId)
        .doesNotContain(itId);
    assertThat(ids(get(REQUESTS + "?openLate=true", author))).doesNotContain(vanId, itId);
    var managerDetail = body(get(REQUESTS + "/" + itId, itManager));
    assertThat(managerDetail.at("/attention/0/code").asText()).isEqualTo("ASSIGN");
    assertThat(managerDetail.at("/attention/0/since").asText()).isEqualTo(NOW);
    assertThat(managerDetail.at("/durations/calendarMs").asLong()).isZero();

    var history = body(get(REQUESTS + "/" + itId + "/history", author));
    assertThat(history.path("total").asLong()).isEqualTo(1);
    var event = history.at("/items/0");
    assertThat(event.path("id").asText()).isEqualTo(body(it).path("eventId").asText());
    assertThat(event.path("type").asText()).isEqualTo("CREATED");
    assertThat(event.path("actorName").asText()).isEqualTo("Демо-заявитель");
    assertThat(event.at("/details/status").asText()).isEqualTo("NEW");
    assertThat(event.has("correlationId")).isFalse();
  }

  @Test
  void rejectsInvalidFieldsAndAllowsTheirCorrectedIntent() {
    var author = signIn("requester");
    var cases =
        List.of(
            new Invalid("description", "   ", "description"),
            new Invalid("description", "🚌".repeat(2001), "description"),
            new Invalid("description", 123, "description"),
            new Invalid("requestedDueAt", NOW, "requestedDueAt"),
            new Invalid("requestedDueAt", "2026-12-03T22:00:00Z", "requestedDueAt"),
            new Invalid("projectId", PILOT, "projectId"),
            new Invalid("projectId", ARCHIVE, "projectId"),
            new Invalid("serviceCode", "UNKNOWN", "serviceCode"),
            new Invalid("authorId", UUID.randomUUID().toString(), "authorId"),
            new Invalid("serviceId", UUID.randomUUID().toString(), "serviceId"),
            new Invalid("details", Map.of("issueType", "NETWORK"), "details.issueType"),
            new Invalid("details", "лишнее", "details"),
            new Invalid(
                "details",
                Map.of(
                    "issueType",
                    "ACCESS",
                    "locationOrSystem",
                    "x".repeat(201),
                    "impact",
                    "Работа остановлена"),
                "details.locationOrSystem"),
            new Invalid(
                "details",
                Map.of(
                    "issueType",
                    "ACCESS",
                    "locationOrSystem",
                    "Стенд",
                    "impact",
                    "Работа остановлена",
                    "pickup",
                    "Чужое поле"),
                "details.pickup"));
    for (var invalid : cases) {
      var input = it("Проверка границ");
      input.put(invalid.field(), invalid.value());
      var response = create(author, UUID.randomUUID(), input);
      assertFieldError(response, invalid.errorField());
    }
    for (Object passengers : List.of(-1, 0, 51, 1.5, 1.0, "4")) {
      assertFieldError(
          create(author, UUID.randomUUID(), transport("Границы мест", passengers)),
          "details.passengerCount");
    }
    for (var details :
        List.of(
            Map.of(
                "pickup",
                "Площадка",
                "destination",
                "  пЛОЩАДКА  ",
                "tripAt",
                DUE,
                "passengerCount",
                1),
            Map.of(
                "pickup",
                "Площадка",
                "destination",
                "Выставка",
                "tripAt",
                NOW,
                "passengerCount",
                1))) {
      var input = transport("Границы маршрута", 1);
      input.put("details", details);
      assertFieldError(
          create(author, UUID.randomUUID(), input),
          details.get("tripAt").equals(NOW) ? "details.tripAt" : "details.destination");
    }
    assertError(create(author, null, it("Без ключа")), HttpStatus.BAD_REQUEST, "BAD_REQUEST");
    assertError(
        create(author, UUID.fromString(FORUM.replace("4000", "1000")), it("Не v4")),
        HttpStatus.BAD_REQUEST,
        "BAD_REQUEST");
    assertError(create(author, UUID.randomUUID(), "{"), HttpStatus.BAD_REQUEST, "BAD_REQUEST");
    assertError(
        create(
            author,
            UUID.randomUUID(),
            "{\"serviceCode\":\"IT_SUPPORT\",\"serviceCode\":\"TRANSPORT\"}"),
        HttpStatus.BAD_REQUEST,
        "BAD_REQUEST");
    assertError(
        create(author, UUID.randomUUID(), Map.of("projectId", "b-a-d")),
        HttpStatus.BAD_REQUEST,
        "BAD_REQUEST");
    assertError(
        get(REQUESTS + "?search=текст", author),
        HttpStatus.UNPROCESSABLE_ENTITY,
        "VALIDATION_FAILED");
    assertError(
        get(REQUESTS + "?size=101", author), HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED");

    UUID key = UUID.randomUUID();
    assertFieldError(create(author, key, transport("Исправление", 51)), "details.passengerCount");
    assertThat(count("SELECT count(*) FROM idempotency_records WHERE key = ?", key)).isZero();
    assertThat(create(author, key, transport("🚌".repeat(2000), 1)).getStatusCode())
        .isEqualTo(HttpStatus.CREATED);
  }

  @Test
  void rejectsNonUtf8RequestsBeforeWritingAndAcceptsUtf8WithTheSameKey() throws Exception {
    var author = signIn("requester");
    var key = UUID.randomUUID();
    String description = "Проверка UTF-8 🚌";
    String document = json.writeValueAsString(it(description));
    var utf8 = new MediaType("application", "json", StandardCharsets.UTF_8);
    var utf16 = new MediaType("application", "json", StandardCharsets.UTF_16);
    byte[] malformed = document.getBytes(StandardCharsets.UTF_8);
    int utf8Label =
        document.substring(0, document.indexOf("UTF-8")).getBytes(StandardCharsets.UTF_8).length;
    malformed[utf8Label] = (byte) 0xc3; // The following ASCII T is not a continuation byte.
    var before = createRecordCounts();
    for (var input :
        List.of(
            new EncodedBody(utf16, document.getBytes(StandardCharsets.UTF_16)),
            new EncodedBody(MediaType.APPLICATION_JSON, document.getBytes(StandardCharsets.UTF_16)),
            new EncodedBody(utf8, document.getBytes(StandardCharsets.UTF_16LE)),
            new EncodedBody(utf16, document.getBytes(StandardCharsets.UTF_8)),
            new EncodedBody(utf8, malformed))) {
      var rejection = createEncoded(author, key, input);
      assertError(rejection, HttpStatus.BAD_REQUEST, "BAD_REQUEST");
      assertThat(body(rejection).path("message").asText()).isNotBlank();
      assertThat(createRecordCounts()).isEqualTo(before);
    }

    var valid =
        createEncoded(
            author, key, new EncodedBody(utf8, document.getBytes(StandardCharsets.UTF_8)));
    assertThat(valid.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    assertThat(body(valid).at("/request/description").asText()).isEqualTo(description);
    var after = before.stream().map(count -> count + 1).toList();
    assertThat(createRecordCounts()).isEqualTo(after);

    var withBom = new EncodedBody(utf8, ("\ufeff" + document).getBytes(StandardCharsets.UTF_8));
    var replay = createEncoded(author, key, withBom);
    assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(body(replay).path("requestId")).isEqualTo(body(valid).path("requestId"));
    assertThat(body(replay).path("eventId")).isEqualTo(body(valid).path("eventId"));
    assertThat(createRecordCounts()).isEqualTo(after);
  }

  @Test
  void appliesObjectScopeToListsCardsAndHistory() {
    var owner = signIn("requester");
    var other = signIn("requester.other");
    var org = signIn("org.manager");
    var executor = signIn("executor.it");
    var wrongManager = signIn("manager.transport");
    var key = UUID.randomUUID();
    var own = create(owner, key, it("Одна проблема"));
    assertThat(own.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    String id = body(own).path("requestId").asText();
    var otherInput = it("Одна проблема");
    otherInput.put("projectId", PILOT);
    var otherRequest = create(other, key, otherInput);
    assertThat(otherRequest.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    assertThat(body(otherRequest).path("requestId").asText()).isNotEqualTo(id);
    String path = REQUESTS + "/" + id;
    for (var unauthorized : List.of(other, executor, wrongManager)) {
      var absent = get(REQUESTS + "/" + UUID.randomUUID(), unauthorized);
      var hidden = get(path, unauthorized);
      assertError(hidden, HttpStatus.NOT_FOUND, "NOT_FOUND");
      assertError(absent, HttpStatus.NOT_FOUND, "NOT_FOUND");
      assertThat(body(hidden).path("message")).isEqualTo(body(absent).path("message"));
      assertThat(body(hidden).size()).isEqualTo(body(absent).size());
      assertError(get(path + "/history", unauthorized), HttpStatus.NOT_FOUND, "NOT_FOUND");
      assertThat(ids(get(REQUESTS + "?size=100", unauthorized))).doesNotContain(id);
    }
    assertThat(body(get(REQUESTS + "?projectId=" + FORUM, other)).path("total").asInt()).isZero();
    assertThat(get(path, org).getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(body(get(path, org)).path("availableActions").isEmpty()).isTrue();
    assertThat(ids(get(REQUESTS + "?size=100", org))).contains(id);
    assertError(create(org, key, it("Запрещено")), HttpStatus.FORBIDDEN, "FORBIDDEN");
    assertError(
        create(new Client(owner.cookie(), null), UUID.randomUUID(), it("Без CSRF")),
        HttpStatus.FORBIDDEN,
        "CSRF_INVALID");
    assertError(get(path, new Client(null, null)), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");

    UUID project = UUID.fromString(FORUM);
    UUID ownerId = UUID.fromString("00000000-0000-4000-8000-000000000001");
    jdbc.update(
        "DELETE FROM project_members WHERE user_id = ? AND project_id = ?", ownerId, project);
    try {
      assertThat(get(path, owner).getStatusCode()).isEqualTo(HttpStatus.OK);
      assertThat(create(owner, key, it("Одна проблема")).getStatusCode()).isEqualTo(HttpStatus.OK);
      assertFieldError(create(owner, UUID.randomUUID(), it("Новая")), "projectId");
    } finally {
      jdbc.update(
          "INSERT INTO project_members (user_id, project_id) VALUES (?, ?)", ownerId, project);
    }
  }

  @Test
  void rejectsSubmissionBoundToAnotherAccountBeforeReservingKey() {
    var owner = signIn("requester");
    var other = signIn("requester.other");
    String ownerId = body(get("/api/me", owner)).path("id").asText();
    UUID otherId = UUID.fromString(body(get("/api/me", other)).path("id").asText());
    UUID projectId = UUID.fromString(FORUM);
    UUID key = UUID.randomUUID();
    String description = "Повтор из сеанса другого автора";
    var input = it(description);
    jdbc.update(
        "INSERT INTO project_members (user_id, project_id) VALUES (?, ?)", otherId, projectId);
    try {
      var original = create(owner, key, input, ownerId);
      assertThat(original.getStatusCode()).isEqualTo(HttpStatus.CREATED);
      var foreignSession = new Client(other.cookie(), owner.csrf());
      assertError(
          create(foreignSession, key, input, ownerId), HttpStatus.FORBIDDEN, "CSRF_INVALID");
      assertError(create(other, key, input, ownerId), HttpStatus.FORBIDDEN, "FORBIDDEN");
      assertThat(count("SELECT count(*) FROM requests WHERE description = ?", description))
          .isEqualTo(1);
      assertThat(count("SELECT count(*) FROM idempotency_records WHERE key = ?", key)).isEqualTo(1);

      var replay = create(owner, key, input, ownerId);
      assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.OK);
      assertThat(body(replay).path("replayed").asBoolean()).isTrue();
      assertThat(body(replay).path("requestId")).isEqualTo(body(original).path("requestId"));
      assertThat(body(replay).path("eventId")).isEqualTo(body(original).path("eventId"));
      assertThat(
              count(
                  "SELECT count(*) FROM request_events WHERE request_id = ?",
                  UUID.fromString(body(replay).path("requestId").asText())))
          .isEqualTo(1);
    } finally {
      jdbc.update(
          "DELETE FROM project_members WHERE user_id = ? AND project_id = ?", otherId, projectId);
    }
  }

  @Test
  void concurrentAndSequentialRetriesReturnTheOriginalEffect() throws Exception {
    var author = signIn("requester");
    var key = UUID.randomUUID();
    var input = it("  Конкурентный запрос  ");
    String requestId;
    jdbc.execute(
        """
        CREATE FUNCTION wait_for_create_test() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN
            PERFORM pg_advisory_xact_lock(3071);
            RETURN NEW;
        END;
        $$;
        CREATE TRIGGER wait_for_create_test BEFORE INSERT ON request_events
        FOR EACH ROW EXECUTE FUNCTION wait_for_create_test();
        """);
    try (var pool = Executors.newFixedThreadPool(2);
        Connection barrier = dataSource.getConnection()) {
      barrier.setAutoCommit(false);
      try {
        try (var statement = barrier.createStatement()) {
          statement.execute("SELECT pg_advisory_xact_lock(3071)");
        }
        var first = pool.submit(() -> create(author, key, input));
        awaitWait("advisory");
        var secondStarted = new CountDownLatch(1);
        var second =
            pool.submit(
                () -> {
                  secondStarted.countDown();
                  return create(author, key, it("Конкурентный запрос"));
                });
        assertThat(secondStarted.await(5, TimeUnit.SECONDS)).isTrue();
        awaitWait("transactionid");
        assertThat(first.isDone()).isFalse();
        assertThat(second.isDone()).isFalse();
        barrier.commit();
        var original = first.get(10, TimeUnit.SECONDS);
        var replay = second.get(10, TimeUnit.SECONDS);
        assertThat(original.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(body(original).path("replayed").asBoolean()).isFalse();
        assertThat(body(replay).path("replayed").asBoolean()).isTrue();
        assertThat(body(original).path("eventId")).isEqualTo(body(replay).path("eventId"));
        assertThat(body(original).path("entityId").isNull()).isTrue();
        assertThat(body(original).path("requestId")).isEqualTo(body(replay).path("requestId"));
        requestId = body(original).path("requestId").asText();
      } finally {
        barrier.rollback();
      }
    } finally {
      jdbc.execute(
          "DROP TRIGGER wait_for_create_test ON request_events; DROP FUNCTION wait_for_create_test()");
    }
    var reordered = new LinkedHashMap<String, Object>();
    reordered.put(
        "details",
        Map.of(
            "impact",
            "  Не начать проверку  ",
            "issueType",
            "ACCESS",
            "locationOrSystem",
            "Стенд"));
    reordered.put("requestedDueAt", DUE);
    reordered.put("description", "Конкурентный запрос");
    reordered.put("serviceCode", "IT_SUPPORT");
    reordered.put("projectId", FORUM);
    var sequential = create(author, key, reordered);
    assertThat(sequential.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(body(sequential).path("requestId").asText()).isEqualTo(requestId);
    assertError(
        create(author, key, it("Другое намерение")), HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT");
    assertThat(count("SELECT count(*) FROM idempotency_records WHERE key = ?", key)).isEqualTo(1);
    assertThat(count("SELECT count(*) FROM requests WHERE description = ?", "Конкурентный запрос"))
        .isEqualTo(1);
    assertThat(
            count(
                "SELECT count(*) FROM request_events WHERE request_id = ?",
                UUID.fromString(requestId)))
        .isEqualTo(1);
  }

  @Test
  void aFailureAtCommitRollsBackRequestAuditAndReservation() {
    var author = signIn("requester");
    var input = it("Откат при коммите");
    UUID key = UUID.randomUUID();
    jdbc.execute(
        """
        CREATE FUNCTION fail_create_test() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN
            RAISE EXCEPTION 'synthetic commit failure';
        END;
        $$;
        CREATE CONSTRAINT TRIGGER fail_create_test AFTER INSERT ON requests
        DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
        WHEN (NEW.description = 'Откат при коммите') EXECUTE FUNCTION fail_create_test();
        """);
    int auditBefore = count("SELECT count(*) FROM request_events");
    try {
      assertError(create(author, key, input), HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR");
      assertThat(count("SELECT count(*) FROM requests WHERE description = ?", "Откат при коммите"))
          .isZero();
      assertThat(count("SELECT count(*) FROM idempotency_records WHERE key = ?", key)).isZero();
      assertThat(count("SELECT count(*) FROM request_events")).isEqualTo(auditBefore);
    } finally {
      jdbc.execute("DROP TRIGGER fail_create_test ON requests; DROP FUNCTION fail_create_test()");
    }
    assertThat(create(author, key, input).getStatusCode()).isEqualTo(HttpStatus.CREATED);
  }

  private void awaitWait(String event) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
    while (System.nanoTime() < deadline) {
      if (count("SELECT count(*) FROM pg_stat_activity WHERE wait_event = ?", event) > 0) {
        return;
      }
      Thread.sleep(25);
    }
    fail("Expected a PostgreSQL connection waiting on " + event);
  }

  private int count(String sql, Object... args) {
    return jdbc.queryForObject(sql, Integer.class, args);
  }

  private List<Integer> createRecordCounts() {
    return List.of(
        count("SELECT count(*) FROM requests"),
        count("SELECT count(*) FROM request_events"),
        count("SELECT count(*) FROM idempotency_records"));
  }

  private static Map<String, Object> it(String description) {
    return new LinkedHashMap<>(
        Map.of(
            "projectId",
            FORUM,
            "serviceCode",
            "IT_SUPPORT",
            "description",
            description,
            "requestedDueAt",
            DUE,
            "details",
            Map.of(
                "issueType",
                "ACCESS",
                "locationOrSystem",
                " Стенд ",
                "impact",
                "Не начать проверку")));
  }

  private static Map<String, Object> transport(String description, Object count) {
    return new LinkedHashMap<>(
        Map.of(
            "projectId",
            FORUM,
            "serviceCode",
            "TRANSPORT",
            "description",
            description,
            "requestedDueAt",
            DUE,
            "details",
            Map.of(
                "pickup",
                "Площадка",
                "destination",
                "Выставка",
                "tripAt",
                DUE,
                "passengerCount",
                count)));
  }

  private Client signIn(String username) {
    var anonymous = get("/api/auth/csrf", new Client(null, null));
    var login =
        http.exchange(
            "/api/auth/login",
            HttpMethod.POST,
            new HttpEntity<>(
                Map.of("username", username, "password", "Demo-T02-2026!"),
                headers(new Client(cookie(anonymous), body(anonymous).path("token").asText()))),
            JsonNode.class);
    assertThat(login.getStatusCode()).isEqualTo(HttpStatus.OK);
    var csrf = get("/api/auth/csrf", new Client(cookie(login), null));
    return new Client(cookie(login), body(csrf).path("token").asText());
  }

  private ResponseEntity<JsonNode> create(Client client, UUID key, Object input) {
    return create(client, key, input, null);
  }

  private ResponseEntity<JsonNode> create(
      Client client, UUID key, Object input, String expectedAccount) {
    var headers = headers(client);
    if (key != null) headers.set("Idempotency-Key", key.toString());
    if (expectedAccount != null) headers.set("X-Expected-Account", expectedAccount);
    return http.exchange(
        REQUESTS, HttpMethod.POST, new HttpEntity<>(input, headers), JsonNode.class);
  }

  private ResponseEntity<JsonNode> createEncoded(Client client, UUID key, EncodedBody input) {
    var headers = headers(client);
    headers.set("Idempotency-Key", key.toString());
    headers.setContentType(input.contentType());
    return http.exchange(
        REQUESTS, HttpMethod.POST, new HttpEntity<>(input.bytes(), headers), JsonNode.class);
  }

  private ResponseEntity<JsonNode> get(String path, Client client) {
    return http.exchange(path, HttpMethod.GET, new HttpEntity<>(headers(client)), JsonNode.class);
  }

  private static HttpHeaders headers(Client client) {
    var headers = new HttpHeaders();
    headers.setContentType(MediaType.APPLICATION_JSON);
    if (client.cookie() != null) headers.set(HttpHeaders.COOKIE, client.cookie());
    if (client.csrf() != null) headers.set("X-CSRF-Token", client.csrf());
    return headers;
  }

  private static String cookie(ResponseEntity<?> response) {
    var header = response.getHeaders().getFirst(HttpHeaders.SET_COOKIE);
    assertThat(header).isNotNull();
    return header.split(";", 2)[0];
  }

  private static JsonNode body(ResponseEntity<JsonNode> response) {
    assertThat(response.getBody()).isNotNull();
    return response.getBody();
  }

  private static List<String> ids(ResponseEntity<JsonNode> response) {
    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    var ids = new ArrayList<String>();
    body(response).path("items").forEach(row -> ids.add(row.path("id").asText()));
    return ids;
  }

  private static void assertFieldError(ResponseEntity<JsonNode> response, String field) {
    assertError(response, HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED");
    assertThat(body(response).path("fieldErrors").path(field).asText()).isNotBlank();
  }

  private static void assertError(
      ResponseEntity<JsonNode> response, HttpStatus status, String code) {
    assertThat(response.getStatusCode()).isEqualTo(status);
    assertThat(body(response).path("code").asText()).isEqualTo(code);
    assertThat(body(response).path("correlationId").asText()).isNotBlank();
  }

  private record Client(String cookie, String csrf) {}

  private record EncodedBody(MediaType contentType, byte[] bytes) {}

  private record Invalid(String field, Object value, String errorField) {}
}

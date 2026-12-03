package com.servicerequests;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import com.fasterxml.jackson.core.json.JsonWriteFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.servicerequests.demo.DemoSeed;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
  private static final String CATALOG = "/api/catalog";
  private static final int CREATE_BODY_LIMIT = 65_536;
  private static final String FORUM = "00000000-0000-4000-8000-000000000101";
  private static final String PILOT = "00000000-0000-4000-8000-000000000103";
  private static final String ARCHIVE = "00000000-0000-4000-8000-000000000104";
  private static final String NOW = "2026-12-02T12:00:00.000Z";
  private static final String DUE = "2026-12-03T22:00:00.000Z";
  private static final String WORKFLOW_DUE = "2026-12-02T15:00:00.000Z";
  private static final String IT_EXECUTOR = "00000000-0000-4000-8000-000000000003";
  private static final String TRANSPORT_EXECUTOR = "00000000-0000-4000-8000-000000000004";
  private static final String SECOND_IT_EXECUTOR = "00000000-0000-4000-8000-000000000008";
  private static final AtomicReference<Instant> BUSINESS_TIME =
      new AtomicReference<>(Instant.parse(NOW));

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
      return new Clock() {
        @Override
        public ZoneId getZone() {
          return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
          return Clock.fixed(instant(), zone);
        }

        @Override
        public Instant instant() {
          return BUSINESS_TIME.get();
        }
      };
    }
  }

  @AfterEach
  void resetBusinessTime() {
    BUSINESS_TIME.set(Instant.parse(NOW));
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
    assertThat(detail.path("availableActions"))
        .extracting(JsonNode::asText)
        .containsExactly("comment");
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
  void t03TransportAddressEqualityDoesNotChangeTheCreateFingerprint() {
    var author = signIn("requester");
    var key = UUID.randomUUID();
    var before = createRecordCounts();
    var input = transport("Проверка регистра адресов", 1);
    var details = new LinkedHashMap<String, Object>();
    details.put("tripAt", DUE);
    details.put("passengerCount", 1);
    input.put("details", details);

    for (var pair :
        List.of(
            List.of("\u00a0ΟΣ ", "Οσ"),
            List.of("Οσ", "Ος"),
            List.of("I", "ı"),
            List.of("İ", "i"),
            List.of("ß", "ẞ"),
            List.of("𐐀".repeat(200), "𐐨".repeat(200)))) {
      details.put("pickup", pair.get(0));
      details.put("destination", pair.get(1));
      assertFieldError(create(author, key, input), "details.destination");
      assertThat(createRecordCounts()).isEqualTo(before);
    }

    details.put("pickup", " İ ");
    details.put("destination", " i\u0307 ");
    var created = create(author, key, input);
    assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    assertThat(body(created).at("/request/details/pickup").asText()).isEqualTo("İ");
    assertThat(body(created).at("/request/details/destination").asText()).isEqualTo("i\u0307");

    var replay = create(author, key, input);
    assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(body(replay).path("requestId")).isEqualTo(body(created).path("requestId"));
    assertThat(body(replay).path("eventId")).isEqualTo(body(created).path("eventId"));
    assertThat(body(replay).path("replayed").asBoolean()).isTrue();

    details.put("pickup", "i");
    assertError(create(author, key, input), HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT");
    assertThat(createRecordCounts()).isEqualTo(before.stream().map(count -> count + 1).toList());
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

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void enforcesRawCreateBodyLimitWithOrWithoutContentLength(boolean chunked) throws Exception {
    var author = signIn("requester");
    var key = UUID.randomUUID();
    String description = "🚌".repeat(1999) + "Я";
    var input = it(description);
    input.put(
        "details",
        Map.of(
            "issueType",
            "ACCESS",
            "locationOrSystem",
            "🚌".repeat(200),
            "impact",
            "🚌".repeat(500)));
    String document = json.writeValueAsString(input);
    String escaped =
        json.writer()
            .with(JsonWriteFeature.ESCAPE_NON_ASCII.mappedFeature())
            .writeValueAsString(input);
    assertThat(document).contains("🚌", "Я");
    assertThat(escaped).containsIgnoringCase("\\uD83D\\uDE8C");

    try (var client = HttpClient.newHttpClient()) {
      var before = createRecordCounts();
      var rejected =
          postRawCreate(client, author, key, paddedJson(escaped, CREATE_BODY_LIMIT + 1), chunked);
      assertThat(rejected.statusCode()).isEqualTo(400);
      assertThat(rejected.headers().firstValue(HttpHeaders.CONTENT_TYPE))
          .hasValueSatisfying(
              value -> assertThat(value).startsWith(MediaType.APPLICATION_JSON_VALUE));
      var error = json.readTree(rejected.body());
      assertThat(error.path("code").asText()).isEqualTo("BAD_REQUEST");
      assertThat(error.path("message").asText()).isEqualTo("Не удалось обработать запрос.");
      assertThat(error.path("correlationId").asText()).isNotBlank();
      assertThat(error.has("fieldErrors")).isFalse();
      assertThat(createRecordCounts()).isEqualTo(before);
      assertThat(count("SELECT count(*) FROM idempotency_records WHERE key = ?", key)).isZero();

      var atLimit =
          postRawCreate(client, author, key, paddedJson(escaped, CREATE_BODY_LIMIT), chunked);
      var belowLimit =
          postRawCreate(
              client,
              author,
              UUID.randomUUID(),
              paddedJson(document, CREATE_BODY_LIMIT - 1),
              chunked);
      for (var accepted : List.of(atLimit, belowLimit)) {
        assertThat(accepted.statusCode()).isEqualTo(201);
        assertThat(json.readTree(accepted.body()).at("/request/description").asText())
            .isEqualTo(description);
      }
      assertThat(createRecordCounts()).isEqualTo(before.stream().map(count -> count + 2).toList());
    }
  }

  @Test
  void catalogAndCreationAgreeAfterProjectOrServiceDeactivation() throws Exception {
    var author = signIn("requester");
    var key = UUID.randomUUID();
    var input = it("Доступность каталога");
    var before = createRecordCounts();
    var catalog = get(CATALOG, author);
    assertThat(catalog.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(body(catalog).path("projects").findValuesAsText("id")).contains(FORUM);
    assertThat(body(catalog).path("services").findValuesAsText("code")).contains("IT_SUPPORT");

    try (var pool = Executors.newSingleThreadExecutor();
        var barrier = dataSource.getConnection()) {
      barrier.setAutoCommit(false);
      try {
        try (var update =
            barrier.prepareStatement("UPDATE projects SET active = false WHERE id = ?")) {
          update.setObject(1, UUID.fromString(FORUM));
          assertThat(update.executeUpdate()).isEqualTo(1);
        }
        var pending = pool.submit(() -> create(author, key, input));
        awaitWait("transactionid");
        assertThat(pending.isDone()).isFalse();
        barrier.commit();
        assertFieldError(pending.get(10, TimeUnit.SECONDS), "projectId");
        assertThat(body(get(CATALOG, author)).path("projects").findValuesAsText("id"))
            .doesNotContain(FORUM);
        assertThat(createRecordCounts()).isEqualTo(before);
      } finally {
        barrier.rollback();
        jdbc.update("UPDATE projects SET active = true WHERE id = ?", UUID.fromString(FORUM));
      }
    }

    jdbc.update("UPDATE services SET active = false WHERE code = ?", "IT_SUPPORT");
    try {
      catalog = get(CATALOG, author);
      assertThat(catalog.getStatusCode()).isEqualTo(HttpStatus.OK);
      assertThat(body(catalog).path("projects").findValuesAsText("id")).contains(FORUM);
      assertThat(body(catalog).path("services").findValuesAsText("code"))
          .containsExactly("TRANSPORT");
      assertFieldError(create(author, key, input), "serviceCode");
      assertThat(createRecordCounts()).isEqualTo(before);
      assertThat(
              create(author, UUID.randomUUID(), transport("Доступна другая услуга", 1))
                  .getStatusCode())
          .isEqualTo(HttpStatus.CREATED);
    } finally {
      jdbc.update("UPDATE services SET active = true WHERE code = ?", "IT_SUPPORT");
    }
    assertThat(create(author, key, input).getStatusCode()).isEqualTo(HttpStatus.CREATED);
    assertThat(createRecordCounts()).isEqualTo(before.stream().map(count -> count + 2).toList());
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
    var beforeRemoval = createRecordCounts();
    jdbc.update(
        "DELETE FROM project_members WHERE user_id = ? AND project_id = ?", ownerId, project);
    try {
      var catalog = get(CATALOG, owner);
      assertThat(catalog.getStatusCode()).isEqualTo(HttpStatus.OK);
      assertThat(body(catalog).path("projects").findValuesAsText("id")).doesNotContain(FORUM);
      assertThat(get(path, owner).getStatusCode()).isEqualTo(HttpStatus.OK);
      var replay = create(owner, key, it("Одна проблема"));
      assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.OK);
      assertThat(body(replay).path("replayed").asBoolean()).isTrue();
      assertThat(body(replay).path("requestId")).isEqualTo(body(own).path("requestId"));
      assertThat(body(replay).path("eventId")).isEqualTo(body(own).path("eventId"));
      assertFieldError(create(owner, UUID.randomUUID(), it("Новая")), "projectId");
      assertThat(createRecordCounts()).isEqualTo(beforeRemoval);
    } finally {
      jdbc.update(
          "INSERT INTO project_members (user_id, project_id) VALUES (?, ?)", ownerId, project);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void t08CreationRechecksTheCurrentAccountAfterWaitingForTheCatalog(boolean deactivate)
      throws Exception {
    var author = signIn("requester");
    var key = UUID.randomUUID();
    var input = it("Проверка полномочий после ожидания каталога");
    var before = createRecordCounts();
    try (var pool = Executors.newSingleThreadExecutor();
        var barrier = dataSource.getConnection();
        var lock = barrier.prepareStatement("SELECT id FROM projects WHERE id = ? FOR UPDATE")) {
      barrier.setAutoCommit(false);
      lock.setObject(1, UUID.fromString(FORUM));
      try {
        lock.executeQuery().close();
        var pending = pool.submit(() -> create(author, key, input));
        awaitWait("transactionid");
        assertThat(pending.isDone()).isFalse();
        if (deactivate) {
          jdbc.update("UPDATE users SET active = false WHERE username = 'requester'");
        } else {
          jdbc.update("UPDATE users SET role = 'ORG_MANAGER' WHERE username = 'requester'");
        }
        barrier.commit();
        assertError(
            pending.get(10, TimeUnit.SECONDS),
            deactivate ? HttpStatus.UNAUTHORIZED : HttpStatus.FORBIDDEN,
            deactivate ? "UNAUTHENTICATED" : "FORBIDDEN");
        assertThat(createRecordCounts()).isEqualTo(before);
      } finally {
        barrier.rollback();
        jdbc.update(
            "UPDATE users SET active = true, role = 'REQUESTER' WHERE username = 'requester'");
      }
    }
    var recovered = create(signIn("requester"), key, input);
    assertThat(recovered.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    assertThat(body(recovered).path("replayed").asBoolean()).isFalse();
    assertThat(createRecordCounts()).isEqualTo(before.stream().map(count -> count + 1).toList());
  }

  @Test
  void t08AppliesTheSameAccessMatrixToListTotalsCardsHistoryAndWrites() {
    var author = signIn("requester");
    var other = signIn("requester.other");
    var manager = signIn("manager.it");
    var executor = signIn("executor.it");
    var successor = signIn("executor.it.second");
    var transportManager = signIn("manager.transport");
    var transportExecutor = signIn("executor.transport");
    var org = signIn("org.manager");
    var readers = List.of(author, manager, executor, org);
    var excluded = List.of(other, successor, transportManager, transportExecutor);
    var filter =
        REQUESTS + "?projectId=" + FORUM + "&serviceCode=IT_SUPPORT&status=IN_PROGRESS&size=100";
    var totalsBefore = new LinkedHashMap<Client, Integer>();
    for (var viewers : List.of(readers, excluded)) {
      for (var viewer : viewers) {
        totalsBefore.put(viewer, body(get(filter, viewer)).path("total").asInt());
      }
    }
    String id = assignedIt(author, manager);
    String path = REQUESTS + "/" + id;
    String absentId = UUID.randomUUID().toString();
    String absent = REQUESTS + "/" + absentId;
    var publicKey = UUID.randomUUID();
    var publicBody = Map.<String, Object>of("text", "Публичный контекст", "visibility", "PUBLIC");
    var publicReceipt = comment(author, id, publicKey, publicBody);
    assertThat(publicReceipt.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    var publicHistory = body(get(path + "/history?size=1&page=2", author));
    var publicList = body(get(filter, author));
    var internalText = "Внутренний контекст " + id;
    var internalReceipt =
        comment(
            executor,
            id,
            UUID.randomUUID(),
            Map.of("text", internalText, "visibility", "INTERNAL"));
    assertThat(internalReceipt.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    assertThat(body(get(path + "/history?size=1&page=2", author))).isEqualTo(publicHistory);
    assertThat(body(get(filter, author))).isEqualTo(publicList);
    var replay = comment(author, id, publicKey, publicBody);
    assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(body(replay).path("replayed").asBoolean()).isTrue();
    assertThat(body(replay).path("eventId")).isEqualTo(body(publicReceipt).path("eventId"));
    assertThat(body(replay).path("entityId")).isEqualTo(body(publicReceipt).path("entityId"));
    assertThat(body(replay).path("request")).isEqualTo(body(publicReceipt).path("request"));

    for (var viewer : readers) {
      var list = get(filter, viewer);
      int position = ids(list).indexOf(id);
      assertThat(position).isNotNegative();
      assertThat(body(list).path("total").asInt()).isEqualTo(totalsBefore.get(viewer) + 1);
      var row = body(list).path("items").get(position);
      assertThat(row.fieldNames())
          .toIterable()
          .containsExactlyInAnyOrder(
              "id",
              "project",
              "service",
              "status",
              "responsible",
              "createdAt",
              "effectiveDueAt",
              "dueKind",
              "openLate",
              "terminalLate",
              "acceptanceOver24h",
              "nextAction",
              "blockedReason",
              "attention");
      var card = get(path, viewer);
      assertThat(card.getStatusCode()).isEqualTo(HttpStatus.OK);
      assertThat(card.getHeaders().getCacheControl()).contains("no-store");
      assertThat(body(card).path("contacts").fieldNames())
          .toIterable()
          .containsExactlyInAnyOrder("author", "assignee", "service");
      for (JsonNode contact : body(card).path("contacts")) {
        assertThat(contact.fieldNames())
            .toIterable()
            .containsExactlyInAnyOrder("displayName", "email");
      }
      boolean seesInternal = !viewer.equals(author);
      var history = body(get(path + "/history?size=1&page=3", viewer));
      assertThat(history.path("total").asInt()).isEqualTo(seesInternal ? 4 : 3);
      assertThat(history.path("items").size()).isEqualTo(seesInternal ? 1 : 0);
      if (seesInternal) {
        var event = history.at("/items/0");
        assertThat(event.fieldNames())
            .toIterable()
            .containsExactlyInAnyOrder("id", "type", "at", "actorName", "details");
        assertThat(event.path("id")).isEqualTo(body(internalReceipt).path("eventId"));
        assertThat(event.at("/details/text").asText()).isEqualTo(internalText);
      }
    }
    for (var viewer : excluded) {
      var list = get(filter, viewer);
      assertThat(ids(list)).doesNotContain(id);
      assertThat(body(list).path("total").asInt()).isEqualTo(totalsBefore.get(viewer));
      assertSameNotFound(get(path, viewer), get(absent, viewer));
      assertSameNotFound(get(path + "/history", viewer), get(absent + "/history", viewer));
      var key = UUID.randomUUID();
      assertSameNotFound(
          comment(viewer, id, key, publicBody), comment(viewer, absentId, key, publicBody));
      assertThat(count("SELECT count(*) FROM idempotency_records WHERE key = ?", key)).isZero();
    }
    for (var viewer : List.of(author, other, manager, executor, transportManager)) {
      for (String view : List.of("OPEN", "LATE_COMPLETED", "COMPLETED")) {
        assertError(
            get("/api/reports/overview?view=" + view, viewer), HttpStatus.FORBIDDEN, "FORBIDDEN");
      }
    }
    for (var viewer : readers) {
      assertFieldError(get(filter + "&search=контекст", viewer), "search");
    }
    assertThat(body(get(path, org)).path("availableActions").isEmpty()).isTrue();
    var denied = UUID.randomUUID();
    assertError(comment(org, id, denied, publicBody), HttpStatus.FORBIDDEN, "FORBIDDEN");
    assertError(
        action(org, id, "reassign", denied, assignment(SECOND_IT_EXECUTOR, 2)),
        HttpStatus.FORBIDDEN,
        "FORBIDDEN");
    assertError(
        action(org, id, "submit_result", denied, Map.of("expectedVersion", 2, "text", "Ответ")),
        HttpStatus.FORBIDDEN,
        "FORBIDDEN");
    assertError(
        action(org, id, "confirm_requested_due", denied, Map.of("expectedVersion", 2)),
        HttpStatus.FORBIDDEN,
        "FORBIDDEN");
    assertThat(count("SELECT count(*) FROM idempotency_records WHERE key = ?", denied)).isZero();
  }

  @Test
  void t08ReplayChecksBothObjectsAndTheCurrentVisibilityOfTheOriginalEvent() {
    var author = signIn("requester");
    var other = signIn("requester.other");
    var id = createItForAssignment(author);
    var visible = createItForAssignment(author);
    var input = it("Чужая карточка той же службы");
    input.put("projectId", PILOT);
    var otherCreated = create(other, UUID.randomUUID(), input);
    assertThat(otherCreated.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    var hidden = body(otherCreated).path("requestId").asText();
    var missing = UUID.randomUUID().toString();
    var key = UUID.randomUUID();
    var comment = Map.<String, Object>of("text", "Доступ к событию", "visibility", "INTERNAL");
    UUID authorId = UUID.fromString(body(get("/api/me", author)).path("id").asText());
    jdbc.update(
        "INSERT INTO service_members (user_id, service_id) SELECT ?, id FROM services WHERE code = 'IT_SUPPORT'",
        authorId);
    try {
      jdbc.update("UPDATE users SET role = 'SERVICE_MANAGER' WHERE id = ?", authorId);
      var original = comment(author, id, key, comment);
      assertThat(original.getStatusCode()).isEqualTo(HttpStatus.CREATED);
      var absent = comment(author, missing, UUID.randomUUID(), comment);
      assertSameNotFound(comment(author, missing, key, comment), absent);
      assertError(
          comment(author, visible, key, comment), HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT");
      assertError(
          comment(author, hidden, key, comment), HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT");

      jdbc.update("UPDATE users SET role = 'REQUESTER' WHERE id = ?", authorId);
      assertThat(get(REQUESTS + "/" + id, author).getStatusCode()).isEqualTo(HttpStatus.OK);
      assertThat(get(REQUESTS + "/" + visible, author).getStatusCode()).isEqualTo(HttpStatus.OK);
      for (String target : List.of(id, visible, hidden, missing)) {
        assertSameNotFound(comment(author, target, key, comment), absent);
      }
      var history = body(get(REQUESTS + "/" + id + "/history", author));
      assertThat(history.path("total").asInt()).isEqualTo(1);
      assertThat(history.toString()).doesNotContain(body(original).path("eventId").asText());
      assertThat(count("SELECT count(*) FROM idempotency_records WHERE key = ?", key)).isEqualTo(1);
    } finally {
      jdbc.update("UPDATE users SET role = 'REQUESTER' WHERE id = ?", authorId);
      jdbc.update("DELETE FROM service_members WHERE user_id = ?", authorId);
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

  @Test
  void assignmentTransfersScopeAndHistoryWithinTheService() {
    var author = signIn("requester");
    var manager = signIn("manager.it");
    var originalExecutor = signIn("executor.it");
    String id = createItForAssignment(author);
    String path = REQUESTS + "/" + id;
    UUID key = UUID.randomUUID();
    int initialExecutorTotal =
        body(get(REQUESTS + "?size=1", originalExecutor)).path("total").asInt();

    var assigned = action(manager, id, "assign", key, assignment(IT_EXECUTOR, 1));
    assertThat(assigned.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(assigned.getHeaders().getCacheControl()).isEqualTo("no-store");
    assertThat(body(assigned).at("/request/status").asText()).isEqualTo("IN_PROGRESS");
    assertThat(body(assigned).at("/request/responsible").asText()).isEqualTo("ИТ-исполнитель");
    assertThat(body(assigned).at("/request/version").asInt()).isEqualTo(2);
    assertThat(body(assigned).at("/request/effectiveDueAt").asText()).isEqualTo(DUE);
    assertThat(body(assigned).at("/request/nextAction/role").asText()).isEqualTo("EXECUTOR");
    assertThat(body(assigned).at("/request/blockedReason").isNull()).isTrue();
    assertThat(body(assigned).at("/request/attention").isEmpty()).isTrue();
    assertThat(body(assigned).at("/request/availableActions/0").asText()).isEqualTo("reassign");
    assertThat(body(assigned).at("/entityId").isNull()).isTrue();
    assertThat(body(get(path, originalExecutor)).path("availableActions"))
        .extracting(JsonNode::asText)
        .containsExactly("ask", "submit_result", "comment");
    assertThat(ids(get(REQUESTS + "?status=IN_PROGRESS&size=100", originalExecutor))).contains(id);
    assertError(
        action(
            originalExecutor, id, "reassign", UUID.randomUUID(), assignment(SECOND_IT_EXECUTOR, 2)),
        HttpStatus.FORBIDDEN,
        "FORBIDDEN");

    var reassigned =
        action(manager, id, "reassign", UUID.randomUUID(), assignment(SECOND_IT_EXECUTOR, 2));
    assertThat(reassigned.getStatusCode()).isEqualTo(HttpStatus.OK);
    var nextExecutor = signIn("executor.it.second");
    assertThat(body(get(path, nextExecutor)).path("version").asInt()).isEqualTo(3);
    assertThat(body(get(path, author)).at("/contacts/assignee/email").asText())
        .isEqualTo("executor.it.second@demo.invalid");
    assertError(get(path, originalExecutor), HttpStatus.NOT_FOUND, "NOT_FOUND");
    assertError(get(path + "/history", originalExecutor), HttpStatus.NOT_FOUND, "NOT_FOUND");
    assertError(
        action(originalExecutor, id, "reassign", UUID.randomUUID(), assignment(IT_EXECUTOR, 3)),
        HttpStatus.NOT_FOUND,
        "NOT_FOUND");
    assertThat(body(get(REQUESTS + "?size=1", originalExecutor)).path("total").asInt())
        .isEqualTo(initialExecutorTotal);
    assertThat(ids(get(REQUESTS + "?size=100", originalExecutor))).doesNotContain(id);
    assertThat(ids(get(REQUESTS + "?size=100", nextExecutor))).contains(id);

    var history = body(get(path + "/history?size=2", nextExecutor));
    assertThat(history.path("total").asInt()).isEqualTo(3);
    assertThat(history.at("/items/0/type").asText()).isEqualTo("CREATED");
    assertThat(history.at("/items/1/id")).isEqualTo(body(assigned).path("eventId"));
    assertThat(history.at("/items/1/type").asText()).isEqualTo("ASSIGNED");
    assertThat(history.at("/items/1/details/previousAssigneeName").isNull()).isTrue();
    assertThat(history.at("/items/1/details/newAssigneeName").asText()).isEqualTo("ИТ-исполнитель");
    var last = body(get(path + "/history?page=1&size=2", nextExecutor)).at("/items/0");
    assertThat(last.path("type").asText()).isEqualTo("REASSIGNED");
    assertThat(last.path("id")).isEqualTo(body(reassigned).path("eventId"));
    assertThat(last.at("/details/previousAssigneeName").asText()).isEqualTo("ИТ-исполнитель");
    assertThat(last.at("/details/newAssigneeName").asText()).isEqualTo("Второй ИТ-исполнитель");
    assertThat(last.path("details").size()).isEqualTo(2);
    assertThat(last.has("correlationId")).isFalse();
    assertThat(body(get(path + "/history?page=1&size=2", author)).at("/items/0")).isEqualTo(last);

    var replay = action(manager, id, "assign", key, assignment(IT_EXECUTOR.toUpperCase(), 1));
    assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(body(replay).path("replayed").asBoolean()).isTrue();
    assertThat(body(replay).path("eventId")).isEqualTo(body(assigned).path("eventId"));
    assertThat(body(replay).at("/request/version").asInt()).isEqualTo(3);
    assertThat(body(replay).at("/request/responsible").asText())
        .isEqualTo(last.at("/details/newAssigneeName").asText());
  }

  @Test
  void assignmentValidatesRolesTargetsVersionAndIdempotencyWithoutLeakingHiddenRequests() {
    var author = signIn("requester");
    var manager = signIn("manager.it");
    var wrongManager = signIn("manager.transport");
    var org = signIn("org.manager");
    String id = createItForAssignment(author);
    String anotherIt = createItForAssignment(author);
    var transport = create(author, UUID.randomUUID(), transport("Чужая очередь", 1));
    assertThat(transport.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    String hiddenId = body(transport).path("requestId").asText();
    String missingId = UUID.randomUUID().toString();
    var key = UUID.randomUUID();
    var input = assignment(IT_EXECUTOR, 1);
    assertError(action(wrongManager, id, "assign", key, input), HttpStatus.NOT_FOUND, "NOT_FOUND");
    for (var reader : List.of(author, org)) {
      assertError(action(reader, id, "assign", key, input), HttpStatus.FORBIDDEN, "FORBIDDEN");
    }
    assertError(
        action(new Client(manager.cookie(), null), id, "assign", key, input),
        HttpStatus.FORBIDDEN,
        "CSRF_INVALID");
    assertError(action(manager, id, "assign", null, input), HttpStatus.BAD_REQUEST, "BAD_REQUEST");
    assertError(
        action(manager, id, "assign", key, assignment("not-a-uuid", 1)),
        HttpStatus.BAD_REQUEST,
        "BAD_REQUEST");
    assertFieldError(
        action(manager, id, "assign", key, assignment(IT_EXECUTOR, 0)), "expectedVersion");
    assertFieldError(
        action(
            manager,
            id,
            "assign",
            key,
            Map.of("assigneeId", IT_EXECUTOR, "expectedVersion", 1, "status", "IN_PROGRESS")),
        "status");
    assertFieldError(
        action(manager, id, "assign", key, assignment(TRANSPORT_EXECUTOR, 1)), "assigneeId");
    jdbc.update("UPDATE users SET active = false WHERE id = ?", UUID.fromString(IT_EXECUTOR));
    try {
      assertThat(body(get("/api/catalog/assignees", manager)).path("assignees").toString())
          .doesNotContain(IT_EXECUTOR, TRANSPORT_EXECUTOR);
      assertFieldError(action(manager, id, "assign", key, input), "assigneeId");
    } finally {
      jdbc.update("UPDATE users SET active = true WHERE id = ?", UUID.fromString(IT_EXECUTOR));
    }
    assertError(
        action(manager, id, "reassign", key, input), HttpStatus.CONFLICT, "NOT_ALLOWED_STATE");
    assertThat(count("SELECT count(*) FROM idempotency_records WHERE key = ?", key)).isZero();
    assertThat(action(manager, id, "assign", key, input).getStatusCode()).isEqualTo(HttpStatus.OK);
    for (String concealed : List.of(hiddenId, missingId)) {
      var first = action(manager, concealed, "assign", UUID.randomUUID(), input);
      var reused = action(manager, concealed, "assign", key, input);
      assertError(first, HttpStatus.NOT_FOUND, "NOT_FOUND");
      assertError(reused, HttpStatus.NOT_FOUND, "NOT_FOUND");
      assertThat(body(reused).path("message")).isEqualTo(body(first).path("message"));
      assertThat(body(reused).size()).isEqualTo(body(first).size());
    }
    assertError(
        action(manager, anotherIt, "assign", key, input),
        HttpStatus.CONFLICT,
        "IDEMPOTENCY_CONFLICT");
    assertError(
        action(manager, id, "assign", key, assignment(SECOND_IT_EXECUTOR, 1)),
        HttpStatus.CONFLICT,
        "IDEMPOTENCY_CONFLICT");
    var rejectedKey = UUID.randomUUID();
    assertError(
        action(manager, id, "assign", rejectedKey, input), HttpStatus.CONFLICT, "STALE_VERSION");
    assertError(
        action(manager, id, "assign", rejectedKey, assignment(IT_EXECUTOR, 2)),
        HttpStatus.CONFLICT,
        "NOT_ALLOWED_STATE");
    assertFieldError(
        action(manager, id, "reassign", rejectedKey, assignment(IT_EXECUTOR, 2)), "assigneeId");
    assertThat(count("SELECT count(*) FROM idempotency_records WHERE key = ?", rejectedKey))
        .isZero();
    assertThat(body(get(REQUESTS + "/" + id + "/history", manager)).path("total").asInt())
        .isEqualTo(2);
    jdbc.update(
        "UPDATE service_members SET service_id = (SELECT id FROM services WHERE code = 'TRANSPORT') "
            + "WHERE user_id = (SELECT id FROM users WHERE username = 'manager.it')");
    try {
      assertThat(get(REQUESTS + "/" + hiddenId, manager).getStatusCode()).isEqualTo(HttpStatus.OK);
      assertError(
          action(manager, hiddenId, "assign", key, input), HttpStatus.NOT_FOUND, "NOT_FOUND");
      assertError(action(manager, id, "assign", key, input), HttpStatus.NOT_FOUND, "NOT_FOUND");
    } finally {
      jdbc.update(
          "UPDATE service_members SET service_id = (SELECT id FROM services WHERE code = 'IT_SUPPORT') "
              + "WHERE user_id = (SELECT id FROM users WHERE username = 'manager.it')");
    }
  }

  @Test
  void assignmentSerializesRetriesAndCompetingVersionsOnPostgres() throws Exception {
    var manager = signIn("manager.it");
    var author = signIn("requester");
    jdbc.execute(
        """
        CREATE FUNCTION wait_for_assign_test() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN
            PERFORM pg_advisory_xact_lock(4071);
            RETURN NEW;
        END;
        $$;
        CREATE TRIGGER wait_for_assign_test BEFORE INSERT ON request_events
        FOR EACH ROW WHEN (NEW.type = 'ASSIGNED') EXECUTE FUNCTION wait_for_assign_test();
        """);
    try (var pool = Executors.newFixedThreadPool(2);
        Connection barrier = dataSource.getConnection()) {
      barrier.setAutoCommit(false);
      for (boolean sameIntent : List.of(true, false)) {
        String id = createItForAssignment(author);
        var firstKey = UUID.randomUUID();
        var secondKey = sameIntent ? firstKey : UUID.randomUUID();
        var secondAssignee = sameIntent ? IT_EXECUTOR : SECOND_IT_EXECUTOR;
        try {
          try (var statement = barrier.createStatement()) {
            statement.execute("SELECT pg_advisory_xact_lock(4071)");
          }
          var first =
              pool.submit(
                  () -> action(manager, id, "assign", firstKey, assignment(IT_EXECUTOR, 1)));
          awaitWait("advisory");
          var second =
              pool.submit(
                  () -> action(manager, id, "assign", secondKey, assignment(secondAssignee, 1)));
          awaitWait("transactionid");
          assertThat(first.isDone()).isFalse();
          assertThat(second.isDone()).isFalse();
          barrier.commit();
          var original = first.get(10, TimeUnit.SECONDS);
          var repeated = second.get(10, TimeUnit.SECONDS);
          assertThat(original.getStatusCode()).isEqualTo(HttpStatus.OK);
          if (sameIntent) {
            assertThat(repeated.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(body(repeated).path("replayed").asBoolean()).isTrue();
            assertThat(body(repeated).path("eventId")).isEqualTo(body(original).path("eventId"));
          } else {
            assertError(repeated, HttpStatus.CONFLICT, "STALE_VERSION");
            assertThat(count("SELECT count(*) FROM idempotency_records WHERE key = ?", secondKey))
                .isZero();
          }
          assertThat(body(get(REQUESTS + "/" + id, manager)).path("version").asInt()).isEqualTo(2);
          assertThat(body(get(REQUESTS + "/" + id + "/history", manager)).path("total").asInt())
              .isEqualTo(2);
        } finally {
          barrier.rollback();
        }
      }
    } finally {
      jdbc.execute(
          "DROP TRIGGER wait_for_assign_test ON request_events; DROP FUNCTION wait_for_assign_test()");
    }
  }

  @Test
  void assignmentCommitFailureRollsBackVersionAuditAndKey() {
    var manager = signIn("manager.it");
    String id = createItForAssignment(signIn("requester"));
    String path = REQUESTS + "/" + id;
    var key = UUID.randomUUID();
    jdbc.execute(
        """
        CREATE FUNCTION fail_assign_test() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN
            RAISE EXCEPTION 'synthetic assignment commit failure';
        END;
        $$;
        CREATE CONSTRAINT TRIGGER fail_assign_test AFTER INSERT ON request_events
        DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
        WHEN (NEW.type = 'ASSIGNED') EXECUTE FUNCTION fail_assign_test();
        """);
    try {
      assertError(
          action(manager, id, "assign", key, assignment(IT_EXECUTOR, 1)),
          HttpStatus.INTERNAL_SERVER_ERROR,
          "INTERNAL_ERROR");
      assertThat(body(get(path, manager)).path("version").asInt()).isEqualTo(1);
      assertThat(body(get(path, manager)).at("/contacts/assignee").isNull()).isTrue();
      assertThat(body(get(path + "/history", manager)).path("total").asInt()).isEqualTo(1);
      assertThat(count("SELECT count(*) FROM idempotency_records WHERE key = ?", key)).isZero();
    } finally {
      jdbc.execute(
          "DROP TRIGGER fail_assign_test ON request_events; DROP FUNCTION fail_assign_test()");
    }
    assertThat(action(manager, id, "assign", key, assignment(IT_EXECUTOR, 1)).getStatusCode())
        .isEqualTo(HttpStatus.OK);
  }

  @Test
  void t05ClarificationMeasuresTwoIntervalsAndKeepsTheDeadlineDuringReassignment() {
    var author = signIn("requester");
    var manager = signIn("manager.it");
    var executor = signIn("executor.it");
    var successor = signIn("executor.it.second");
    String id = assignedIt(author, manager);
    String path = REQUESTS + "/" + id;
    advance(1, ChronoUnit.HOURS);
    var asked = transition(executor, id, "ask", Map.of("expectedVersion", 2, "text", "Площадка?"));
    assertThat(asked.at("/request/status").asText()).isEqualTo("WAITING_CLARIFICATION");
    assertThat(asked.at("/request/blockedReason").asText()).isEqualTo("CLARIFICATION_REQUIRED");
    assertError(
        action(
            executor,
            id,
            "submit_result",
            UUID.randomUUID(),
            Map.of("expectedVersion", 3, "text", "Решение")),
        HttpStatus.CONFLICT,
        "NOT_ALLOWED_STATE");
    assertError(
        action(
            manager,
            id,
            "answer",
            UUID.randomUUID(),
            Map.of("expectedVersion", 3, "text", "Ответ")),
        HttpStatus.FORBIDDEN,
        "FORBIDDEN");
    advance(1, ChronoUnit.HOURS);
    transition(author, id, "answer", Map.of("expectedVersion", 3, "text", "Стенд"));
    var key = UUID.randomUUID();
    advance(2, ChronoUnit.HOURS);
    var second =
        action(manager, id, "ask", key, Map.of("expectedVersion", 4, "text", "  Какой вход?  "));
    assertThat(second.getStatusCode()).isEqualTo(HttpStatus.OK);
    var replay =
        action(manager, id, "ask", key, Map.of("text", "Какой вход?", "expectedVersion", 4));
    assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.OK);
    for (String field : List.of("eventId", "entityId")) {
      assertThat(body(replay).path(field)).isEqualTo(body(second).path(field));
      assertThat(body(second).path(field).isTextual()).isTrue();
    }
    assertThat(body(replay).path("replayed").asBoolean()).isTrue();
    var transfer = transition(manager, id, "reassign", assignment(SECOND_IT_EXECUTOR, 5));
    assertThat(transfer.at("/request/status").asText()).isEqualTo("WAITING_CLARIFICATION");
    assertError(get(path + "/history", executor), HttpStatus.NOT_FOUND, "NOT_FOUND");
    advance(1, ChronoUnit.HOURS);
    var waiting = body(get(path, successor));
    assertThat(waiting.at("/durations/calendarMs").asLong()).isEqualTo(18_000_000);
    assertThat(waiting.at("/durations/clarificationMs").asLong()).isEqualTo(7_200_000);
    assertThat(waiting.at("/durations/calendarWithoutClarificationMs").asLong())
        .isEqualTo(10_800_000);
    assertThat(waiting.path("openLate").asBoolean()).isTrue();
    assertThat(waiting.path("effectiveDueAt").asText()).isEqualTo("2026-12-02T15:00:00.000Z");
    var answered =
        transition(author, id, "answer", Map.of("expectedVersion", 6, "text", "Тестовый"));
    assertThat(answered.path("entityId").isNull()).isTrue();
    assertError(
        action(
            author, id, "answer", UUID.randomUUID(), Map.of("expectedVersion", 7, "text", "Ещё")),
        HttpStatus.CONFLICT,
        "NOT_ALLOWED_STATE");
    assertThat(body(get(path + "/history", successor)).at("/items/6/details/intervalId"))
        .isEqualTo(body(second).path("entityId"));
  }

  @Test
  void t05ReassignmentPreservesAcceptanceClockAndReturnRequiresTheCurrentRevision() {
    var author = signIn("requester");
    var manager = signIn("manager.it");
    var executor = signIn("executor.it");
    var successor = signIn("executor.it.second");
    var director = signIn("org.manager");
    String id = assignedIt(author, manager);
    String path = REQUESTS + "/" + id;
    var key = UUID.randomUUID();
    var input = Map.<String, Object>of("expectedVersion", 2, "text", "Доступ восстановлен");
    var sent = action(executor, id, "submit_result", key, input);
    assertThat(sent.getStatusCode()).isEqualTo(HttpStatus.OK);
    var revision = body(sent).at("/request/result");
    String resultId = revision.path("id").asText();
    assertThat(body(sent).path("entityId").asText()).isEqualTo(resultId);
    for (int seconds : List.of(-1, 0, 1)) {
      BUSINESS_TIME.set(Instant.parse(NOW).plus(24, ChronoUnit.HOURS).plusSeconds(seconds));
      var waiting = body(get(path, director));
      assertThat(waiting.path("acceptanceOver24h").asBoolean()).isEqualTo(seconds >= 0);
      assertThat(waiting.path("status").asText()).isEqualTo("WAITING_ACCEPTANCE");
      assertThat(waiting.path("openLate").asBoolean()).isTrue();
      assertThat(waiting.path("availableActions").isEmpty()).isTrue();
      assertThat(waiting.path("result")).isEqualTo(revision);
      assertThat(body(get(path + "/history", author)).path("total").asInt())
          .isEqualTo(seconds == -1 ? 3 : 4);
      if (seconds != 0) {
        var target = seconds == -1 ? SECOND_IT_EXECUTOR : IT_EXECUTOR;
        var transfer =
            transition(manager, id, "reassign", assignment(target, seconds == -1 ? 3 : 4));
        assertThat(transfer.at("/request/result")).isEqualTo(revision);
        assertThat(transfer.at("/request/acceptanceOver24h"))
            .isEqualTo(waiting.path("acceptanceOver24h"));
        assertThat(transfer.at("/request/effectiveDueAt"))
            .isEqualTo(waiting.path("effectiveDueAt"));
        var former = seconds == -1 ? executor : successor;
        assertError(get(path, former), HttpStatus.NOT_FOUND, "NOT_FOUND");
        if (seconds == -1) {
          assertError(
              action(executor, id, "submit_result", key, input), HttpStatus.NOT_FOUND, "NOT_FOUND");
        }
      }
    }
    var resolution = Map.<String, Object>of("expectedVersion", 5, "resultId", resultId);
    for (Client forbidden : List.of(executor, manager, director)) {
      assertError(
          action(forbidden, id, "accept", UUID.randomUUID(), resolution),
          HttpStatus.FORBIDDEN,
          "FORBIDDEN");
    }
    for (Client hidden :
        List.of(successor, signIn("requester.other"), signIn("manager.transport"))) {
      assertError(
          action(hidden, id, "accept", UUID.randomUUID(), resolution),
          HttpStatus.NOT_FOUND,
          "NOT_FOUND");
    }
    assertFieldError(
        action(
            author,
            id,
            "return",
            UUID.randomUUID(),
            Map.of("expectedVersion", 5, "resultId", resultId, "reason", "  ")),
        "reason");
    var returned =
        transition(
            author,
            id,
            "return",
            Map.of("expectedVersion", 5, "resultId", resultId, "reason", "Нужна инструкция"));
    assertThat(returned.at("/request/result").isNull()).isTrue();
    assertThat(returned.at("/request/nextAction/code").asText()).isEqualTo("REWORK_RESULT");
    assertThat(returned.at("/request/acceptanceOver24h").asBoolean()).isFalse();
    transition(manager, id, "ask", Map.of("expectedVersion", 6, "text", "Какая система?"));
    var answered = transition(author, id, "answer", Map.of("expectedVersion", 7, "text", "Стенд"));
    assertThat(answered.at("/request/nextAction/code").asText()).isEqualTo("REWORK_RESULT");
    var next =
        transition(
            manager,
            id,
            "submit_result",
            Map.of("expectedVersion", 8, "text", "Инструкция для стенда"));
    String nextId = next.at("/request/result/id").asText();
    assertThat(nextId).isNotEqualTo(resultId);
    assertThat(next.at("/request/acceptanceOver24h").asBoolean()).isFalse();
    assertError(
        action(
            author,
            id,
            "accept",
            UUID.randomUUID(),
            Map.of("expectedVersion", 9, "resultId", resultId)),
        HttpStatus.CONFLICT,
        "STALE_TARGET");
    advance(24, ChronoUnit.HOURS);
    assertThat(body(get(path, executor)).at("/attention/0/code").asText())
        .isEqualTo("ACCEPTANCE_OVER_24H");
    var accepted =
        transition(author, id, "accept", Map.of("expectedVersion", 9, "resultId", nextId));
    assertThat(accepted.at("/request/status").asText()).isEqualTo("ACCEPTED");
    assertThat(accepted.at("/request/result/id").asText()).isEqualTo(nextId);
    assertThat(accepted.at("/request/terminalLate").asBoolean()).isTrue();
    assertThat(accepted.at("/request/openLate").asBoolean()).isFalse();
    assertThat(accepted.at("/request/attention").isEmpty()).isTrue();
    assertThat(accepted.at("/request/nextAction").isNull()).isTrue();
    assertError(
        action(
            author,
            id,
            "return",
            UUID.randomUUID(),
            Map.of("expectedVersion", 10, "resultId", nextId, "reason", "Поздно")),
        HttpStatus.CONFLICT,
        "NOT_ALLOWED_STATE");
    assertError(
        action(manager, id, "reassign", UUID.randomUUID(), assignment(SECOND_IT_EXECUTOR, 10)),
        HttpStatus.CONFLICT,
        "NOT_ALLOWED_STATE");
    var history = body(get(path + "/history", director));
    assertThat(history.at("/items/2/details/revisionNumber").asInt()).isEqualTo(1);
    assertThat(history.at("/items/5/details/reason").asText()).isEqualTo("Нужна инструкция");
    assertThat(history.at("/items/8/details/revisionNumber").asInt()).isEqualTo(2);
    assertThat(history.at("/items/9/details/terminalLate").asBoolean()).isTrue();
  }

  @ParameterizedTest
  @ValueSource(longs = {-3_600_001, -1})
  void t10RejectsAcceptanceBeforeTheSubmittedResultWithoutConsumingTheKey(long offsetMillis) {
    var author = signIn("requester");
    var manager = signIn("manager.it");
    var executor = signIn("executor.it");
    var other = signIn("requester.other");
    String id = assignedIt(author, manager);
    String path = REQUESTS + "/" + id;
    Instant submittedAt = Instant.parse(NOW).plus(1, ChronoUnit.HOURS);
    BUSINESS_TIME.set(submittedAt.plusNanos(900_000));
    var submitKey = UUID.randomUUID();
    var submit = Map.<String, Object>of("expectedVersion", 2, "text", "Решение");
    var sent = body(action(executor, id, "submit_result", submitKey, submit));
    var accept =
        Map.<String, Object>of("expectedVersion", 3, "resultId", sent.path("entityId").asText());
    var acceptKey = UUID.randomUUID();
    var before = createRecordCounts();
    var history = body(get(path + "/history", author));
    var stored = requestRow(id);
    BUSINESS_TIME.set(submittedAt.plusMillis(offsetMillis).plusNanos(999_999));

    assertError(
        action(author, id, "accept", acceptKey, accept),
        HttpStatus.SERVICE_UNAVAILABLE,
        "CLOCK_ROLLBACK");
    assertThat(requestRow(id)).isEqualTo(stored);
    assertThat(body(get(path + "/history", author))).isEqualTo(history);
    assertThat(createRecordCounts()).isEqualTo(before);
    assertThat(count("SELECT count(*) FROM idempotency_records WHERE key = ?", acceptKey)).isZero();
    assertError(action(other, id, "accept", acceptKey, accept), HttpStatus.NOT_FOUND, "NOT_FOUND");
    var replayedSubmission = action(executor, id, "submit_result", submitKey, submit);
    assertThat(replayedSubmission.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(body(replayedSubmission).path("replayed").asBoolean()).isTrue();
    assertThat(body(replayedSubmission).path("eventId")).isEqualTo(sent.path("eventId"));

    BUSINESS_TIME.set(submittedAt.plusNanos(100_000));
    var accepted = action(author, id, "accept", acceptKey, accept);
    assertThat(accepted.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(body(accepted).at("/request/version").asInt()).isEqualTo(4);
    assertThat(body(accepted).at("/request/terminalAt"))
        .isEqualTo(sent.at("/request/result/submittedAt"));
    var events = body(get(path + "/history", author)).path("items");
    assertThat(events).hasSize(4);
    assertThat(events.get(2).path("type").asText()).isEqualTo("RESULT_SUBMITTED");
    assertThat(events.get(3).path("type").asText()).isEqualTo("ACCEPTED");

    BUSINESS_TIME.set(submittedAt.minusMillis(1));
    var replay = action(author, id, "accept", acceptKey, accept);
    assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(body(replay).path("replayed").asBoolean()).isTrue();
    assertThat(body(replay).path("eventId")).isEqualTo(body(accepted).path("eventId"));
    assertThat(body(get(path + "/history", author)).path("items")).isEqualTo(events);
    assertThat(createRecordCounts())
        .isEqualTo(List.of(before.get(0), before.get(1) + 1, before.get(2) + 1));
  }

  @Test
  void t10PreservesCommentVisibilityAndGuardsOtherCommands() {
    var author = signIn("requester");
    var manager = signIn("manager.it");
    var executor = signIn("executor.it");
    String id = assignedIt(author, manager);
    advance(2, ChronoUnit.HOURS);
    var internal = Map.<String, Object>of("text", "Внутреннее", "visibility", "INTERNAL");
    var internalKey = UUID.randomUUID();
    assertThat(comment(executor, id, internalKey, internal).getStatusCode())
        .isEqualTo(HttpStatus.CREATED);
    advance(-1, ChronoUnit.HOURS);
    assertError(
        comment(manager, id, UUID.randomUUID(), internal),
        HttpStatus.SERVICE_UNAVAILABLE,
        "CLOCK_ROLLBACK");
    var publicText = Map.<String, Object>of("text", "Публичное", "visibility", "PUBLIC");
    assertThat(comment(author, id, UUID.randomUUID(), publicText).getStatusCode())
        .isEqualTo(HttpStatus.CREATED);
    advance(-1, ChronoUnit.MILLIS);
    assertError(
        action(manager, id, "reassign", UUID.randomUUID(), assignment(SECOND_IT_EXECUTOR, 1)),
        HttpStatus.CONFLICT,
        "STALE_VERSION");
    assertError(
        action(manager, id, "reassign", UUID.randomUUID(), assignment(SECOND_IT_EXECUTOR, 2)),
        HttpStatus.SERVICE_UNAVAILABLE,
        "CLOCK_ROLLBACK");
    var offered = dueProposal(2, "2026-12-02T16:00:00.000Z");
    assertError(
        action(manager, id, "propose_due", UUID.randomUUID(), offered),
        HttpStatus.SERVICE_UNAVAILABLE,
        "CLOCK_ROLLBACK");
    var key = UUID.randomUUID();
    advance(1, ChronoUnit.MILLIS);
    assertThat(
            action(manager, id, "reassign", key, assignment(SECOND_IT_EXECUTOR, 2)).getStatusCode())
        .isEqualTo(HttpStatus.OK);
    advance(-1, ChronoUnit.MILLIS);
    assertError(
        action(manager, id, "reassign", key, assignment(IT_EXECUTOR, 2)),
        HttpStatus.CONFLICT,
        "IDEMPOTENCY_CONFLICT");
    assertError(
        action(manager, UUID.randomUUID().toString(), "reassign", key, assignment(IT_EXECUTOR, 2)),
        HttpStatus.NOT_FOUND,
        "NOT_FOUND");
    assertError(comment(executor, id, internalKey, internal), HttpStatus.NOT_FOUND, "NOT_FOUND");
  }

  @Test
  void t10ChecksTheTimeAgainstTheEventCommittedWhileWaitingForTheRequestLock() throws Exception {
    var author = signIn("requester");
    var manager = signIn("manager.it");
    String id = assignedIt(author, manager);
    jdbc.execute(
        """
        CREATE FUNCTION wait_for_clock_test() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN
            PERFORM pg_advisory_xact_lock(4324);
            RETURN NEW;
        END;
        $$;
        CREATE TRIGGER wait_for_clock_test BEFORE INSERT ON request_events
        FOR EACH ROW WHEN (NEW.type = 'COMMENT_ADDED') EXECUTE FUNCTION wait_for_clock_test();
        """);
    var key = UUID.randomUUID();
    var input = Map.<String, Object>of("expectedVersion", 2, "text", "Готово");
    try (var pool = Executors.newFixedThreadPool(2);
        var barrier = dataSource.getConnection();
        var statement = barrier.createStatement()) {
      barrier.setAutoCommit(false);
      statement.execute("SELECT pg_advisory_xact_lock(4324)");
      try {
        advance(1, ChronoUnit.HOURS);
        var first =
            pool.submit(
                () ->
                    comment(
                        author,
                        id,
                        UUID.randomUUID(),
                        Map.of("text", "Публичное", "visibility", "PUBLIC")));
        awaitWait("advisory");
        var second = pool.submit(() -> action(manager, id, "submit_result", key, input));
        awaitWait("transactionid");
        advance(-1, ChronoUnit.MILLIS);
        barrier.commit();
        assertThat(first.get(10, TimeUnit.SECONDS).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertError(
            second.get(10, TimeUnit.SECONDS), HttpStatus.SERVICE_UNAVAILABLE, "CLOCK_ROLLBACK");
      } finally {
        barrier.rollback();
      }
    } finally {
      jdbc.execute(
          "DROP TRIGGER wait_for_clock_test ON request_events; DROP FUNCTION wait_for_clock_test()");
    }
    assertThat(count("SELECT count(*) FROM idempotency_records WHERE key = ?", key)).isZero();
    advance(1, ChronoUnit.MILLIS);
    assertThat(action(manager, id, "submit_result", key, input).getStatusCode())
        .isEqualTo(HttpStatus.OK);
  }

  private String requestRow(String id) {
    return jdbc.queryForObject(
        "SELECT to_jsonb(r)::text FROM requests r WHERE id = ?", String.class, UUID.fromString(id));
  }

  @ParameterizedTest
  @ValueSource(strings = {"reject_due", "approve_due", "confirm_requested_due"})
  void t10p2ChecksCommittedDeadlineStateBeforeTheClock(String command) {
    var author = signIn("requester");
    var manager = signIn("manager.it");
    var id = assignedIt(author, manager);
    var proposed =
        transition(manager, id, "propose_due", dueProposal(2, "2026-12-02T16:00:00.000Z"));
    var proposalId = proposed.path("entityId").asText();
    advance(1, ChronoUnit.HOURS);
    transition(author, id, "approve_due", Map.of("expectedVersion", 3, "proposalId", proposalId));
    var before = storedWorkflow(id);
    advance(-1, ChronoUnit.MILLIS);

    boolean confirmation = "confirm_requested_due".equals(command);
    var input =
        confirmation
            ? Map.<String, Object>of("expectedVersion", 4)
            : Map.<String, Object>of("expectedVersion", 4, "proposalId", proposalId);
    assertError(
        action(confirmation ? manager : author, id, command, UUID.randomUUID(), input),
        HttpStatus.CONFLICT,
        confirmation ? "NOT_ALLOWED_STATE" : "STALE_TARGET");
    assertThat(storedWorkflow(id)).isEqualTo(before);
  }

  @Test
  void t10p2PrioritizesStoredExpiryAndPreservesDeadlineRetryAndReplay() {
    var author = signIn("requester");
    var manager = signIn("manager.it");
    var other = signIn("requester.other");
    var id = assignedIt(author, manager);
    var expiresAt = "2026-12-02T13:00:00.000Z";
    var first = transition(manager, id, "propose_due", dueProposal(2, expiresAt));
    var proposalId = first.path("entityId").asText();
    BUSINESS_TIME.set(Instant.parse(expiresAt));
    var confirmKey = UUID.randomUUID();
    var confirm = Map.<String, Object>of("expectedVersion", 3);
    var confirmed = action(manager, id, "confirm_requested_due", confirmKey, confirm);
    assertThat(confirmed.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(proposalStatus(proposalId)).isEqualTo("EXPIRED");
    var before = storedWorkflow(id);
    var history = dueHistory(author, id);
    advance(-1, ChronoUnit.MILLIS);

    var decision = Map.<String, Object>of("expectedVersion", 4, "proposalId", proposalId);
    assertError(
        action(other, id, "reject_due", UUID.randomUUID(), decision),
        HttpStatus.NOT_FOUND,
        "NOT_FOUND");
    assertError(
        action(manager, id, "reject_due", UUID.randomUUID(), decision),
        HttpStatus.FORBIDDEN,
        "FORBIDDEN");
    assertError(
        action(
            author,
            id,
            "reject_due",
            UUID.randomUUID(),
            Map.of("expectedVersion", 3, "proposalId", proposalId)),
        HttpStatus.CONFLICT,
        "STALE_VERSION");
    assertError(
        action(
            author,
            id,
            "reject_due",
            UUID.randomUUID(),
            Map.of("expectedVersion", 4, "proposalId", UUID.randomUUID())),
        HttpStatus.CONFLICT,
        "STALE_TARGET");
    assertError(
        action(author, id, "reject_due", UUID.randomUUID(), decision),
        HttpStatus.CONFLICT,
        "PROPOSAL_EXPIRED");

    var retryKey = UUID.randomUUID();
    var next = dueProposal(4, "2026-12-02T16:00:00.000Z");
    assertError(
        action(manager, id, "propose_due", retryKey, next),
        HttpStatus.SERVICE_UNAVAILABLE,
        "CLOCK_ROLLBACK");
    var confirmationReplay = action(manager, id, "confirm_requested_due", confirmKey, confirm);
    assertThat(confirmationReplay.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(body(confirmationReplay).path("replayed").asBoolean()).isTrue();
    assertThat(body(confirmationReplay).path("eventId")).isEqualTo(body(confirmed).path("eventId"));
    assertError(
        action(manager, id, "confirm_requested_due", confirmKey, Map.of("expectedVersion", 4)),
        HttpStatus.CONFLICT,
        "IDEMPOTENCY_CONFLICT");
    assertThat(storedWorkflow(id)).isEqualTo(before);
    assertThat(dueHistory(author, id)).isEqualTo(history);

    advance(1, ChronoUnit.MILLIS);
    var created = action(manager, id, "propose_due", retryKey, next);
    assertThat(created.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(body(created).path("replayed").asBoolean()).isFalse();
    assertThat(body(created).at("/request/version").asInt()).isEqualTo(5);
    var after = storedWorkflow(id);
    var replay = action(manager, id, "propose_due", retryKey, next);
    assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(body(replay).path("replayed").asBoolean()).isTrue();
    assertThat(body(replay).path("eventId")).isEqualTo(body(created).path("eventId"));
    assertThat(body(replay).path("entityId")).isEqualTo(body(created).path("entityId"));
    assertThat(dueHistory(author, id)).hasSize(history.size() + 1);
    assertThat(storedWorkflow(id)).isEqualTo(after);
  }

  private String storedWorkflow(String id) {
    return jdbc.queryForObject(
        """
        WITH target AS (SELECT CAST(? AS uuid) AS id)
        SELECT jsonb_build_array(
          (SELECT to_jsonb(r) FROM requests r WHERE r.id = target.id),
          (SELECT jsonb_agg(e ORDER BY e.id) FROM request_events e WHERE e.request_id = target.id),
          (SELECT jsonb_agg(r ORDER BY r.id) FROM result_revisions r WHERE r.request_id = target.id),
          (SELECT jsonb_agg(c ORDER BY c.id) FROM clarification_intervals c WHERE c.request_id = target.id),
          (SELECT jsonb_agg(d ORDER BY d.id) FROM deadline_proposals d WHERE d.request_id = target.id),
          (SELECT jsonb_agg(c ORDER BY c.id) FROM comments c WHERE c.request_id = target.id),
          (SELECT jsonb_agg(i ORDER BY i.actor_id, i.operation, i.key)
            FROM idempotency_records i WHERE i.request_id = target.id)
        )::text FROM target
        """,
        String.class,
        UUID.fromString(id));
  }

  @Test
  void t05AcceptAndReturnSerializeInBothOrdersAndAcceptanceAtDeadlineIsOnTime() throws Exception {
    var author = signIn("requester");
    var manager = signIn("manager.it");
    jdbc.execute(
        """
        CREATE FUNCTION wait_for_resolution_test() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN
            PERFORM pg_advisory_xact_lock(4072);
            RETURN NEW;
        END;
        $$;
        CREATE TRIGGER wait_for_resolution_test BEFORE INSERT ON request_events
        FOR EACH ROW WHEN (NEW.type IN ('ACCEPTED', 'RETURNED')) EXECUTE FUNCTION wait_for_resolution_test();
        """);
    try (var pool = Executors.newFixedThreadPool(2);
        Connection barrier = dataSource.getConnection()) {
      barrier.setAutoCommit(false);
      for (boolean acceptFirst : List.of(true, false)) {
        BUSINESS_TIME.set(Instant.parse(NOW));
        String id = assignedIt(author, manager);
        advance(1, ChronoUnit.HOURS);
        var sent =
            transition(
                manager, id, "submit_result", Map.of("expectedVersion", 2, "text", "Решение"));
        String resultId = sent.at("/request/result/id").asText();
        var accept = Map.<String, Object>of("expectedVersion", 3, "resultId", resultId);
        var returned =
            Map.<String, Object>of(
                "expectedVersion", 3, "resultId", resultId, "reason", "Доработка");
        advance(2, ChronoUnit.HOURS);
        var winnerKey = UUID.randomUUID();
        var loserKey = UUID.randomUUID();
        try {
          try (var statement = barrier.createStatement()) {
            statement.execute("SELECT pg_advisory_xact_lock(4072)");
          }
          var first =
              pool.submit(
                  () ->
                      action(
                          author,
                          id,
                          acceptFirst ? "accept" : "return",
                          winnerKey,
                          acceptFirst ? accept : returned));
          awaitWait("advisory");
          var second =
              pool.submit(
                  () ->
                      action(
                          author,
                          id,
                          acceptFirst ? "return" : "accept",
                          loserKey,
                          acceptFirst ? returned : accept));
          awaitWait("transactionid");
          assertThat(first.isDone()).isFalse();
          assertThat(second.isDone()).isFalse();
          barrier.commit();
          assertThat(first.get(10, TimeUnit.SECONDS).getStatusCode()).isEqualTo(HttpStatus.OK);
          assertError(second.get(10, TimeUnit.SECONDS), HttpStatus.CONFLICT, "STALE_VERSION");
        } finally {
          barrier.rollback();
        }
        var request = body(get(REQUESTS + "/" + id, manager));
        assertThat(request.path("version").asInt()).isEqualTo(4);
        assertThat(request.path("status").asText())
            .isEqualTo(acceptFirst ? "ACCEPTED" : "IN_PROGRESS");
        if (acceptFirst) {
          assertThat(request.path("terminalLate").asBoolean(true)).isFalse();
          advance(1, ChronoUnit.HOURS);
          assertThat(body(get(REQUESTS + "/" + id, manager)).at("/durations/calendarMs").asLong())
              .isEqualTo(10_800_000);
          for (boolean late : List.of(true, false)) {
            assertThat(ids(get(REQUESTS + "?status=ACCEPTED&openLate=" + late, manager)))
                .doesNotContain(id);
          }
        }
        assertThat(body(get(REQUESTS + "/" + id + "/history", manager)).path("total").asInt())
            .isEqualTo(4);
        assertThat(count("SELECT count(*) FROM idempotency_records WHERE key = ?", loserKey))
            .isZero();
      }
    } finally {
      jdbc.execute(
          "DROP TRIGGER wait_for_resolution_test ON request_events; DROP FUNCTION wait_for_resolution_test()");
    }
  }

  @Test
  void t05SubmissionRacesReassignmentAndRetryOnPostgres() throws Exception {
    var author = signIn("requester");
    var manager = signIn("manager.it");
    var executor = signIn("executor.it");
    jdbc.execute(
        """
        CREATE FUNCTION wait_for_submission_test() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN
            PERFORM pg_advisory_xact_lock(4073);
            RETURN NEW;
        END;
        $$;
        CREATE TRIGGER wait_for_submission_test BEFORE INSERT ON request_events
        FOR EACH ROW WHEN (NEW.type IN ('RESULT_SUBMITTED', 'REASSIGNED'))
        EXECUTE FUNCTION wait_for_submission_test();
        """);
    try (var pool = Executors.newFixedThreadPool(2);
        Connection barrier = dataSource.getConnection()) {
      barrier.setAutoCommit(false);
      for (String scenario : List.of("transfer", "submit", "retry")) {
        String id = assignedIt(author, manager);
        boolean transferFirst = scenario.equals("transfer");
        boolean retry = scenario.equals("retry");
        var firstKey = UUID.randomUUID();
        var secondKey = retry ? firstKey : UUID.randomUUID();
        var submission = Map.<String, Object>of("expectedVersion", 2, "text", "Проверьте доступ");
        var reassignment = assignment(SECOND_IT_EXECUTOR, 2);
        try {
          try (var statement = barrier.createStatement()) {
            statement.execute("SELECT pg_advisory_xact_lock(4073)");
          }
          var first =
              pool.submit(
                  () ->
                      transferFirst
                          ? action(manager, id, "reassign", firstKey, reassignment)
                          : action(executor, id, "submit_result", firstKey, submission));
          awaitWait("advisory");
          var second =
              pool.submit(
                  () ->
                      transferFirst || retry
                          ? action(executor, id, "submit_result", secondKey, submission)
                          : action(manager, id, "reassign", secondKey, reassignment));
          awaitWait("transactionid");
          barrier.commit();
          var winner = first.get(10, TimeUnit.SECONDS);
          var follower = second.get(10, TimeUnit.SECONDS);
          assertThat(winner.getStatusCode()).isEqualTo(HttpStatus.OK);
          if (retry) {
            assertThat(follower.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(body(follower).path("replayed").asBoolean()).isTrue();
            assertThat(body(follower).path("eventId")).isEqualTo(body(winner).path("eventId"));
            assertThat(body(follower).path("entityId")).isEqualTo(body(winner).path("entityId"));
          } else {
            assertError(
                follower,
                transferFirst ? HttpStatus.NOT_FOUND : HttpStatus.CONFLICT,
                transferFirst ? "NOT_FOUND" : "STALE_VERSION");
            assertThat(count("SELECT count(*) FROM idempotency_records WHERE key = ?", secondKey))
                .isZero();
          }
        } finally {
          barrier.rollback();
        }
        assertThat(
                count(
                    "SELECT count(*) FROM result_revisions WHERE request_id = ?",
                    UUID.fromString(id)))
            .isEqualTo(transferFirst ? 0 : 1);
        assertThat(body(get(REQUESTS + "/" + id, manager)).path("version").asInt()).isEqualTo(3);
        assertThat(body(get(REQUESTS + "/" + id + "/history", manager)).path("total").asInt())
            .isEqualTo(3);
      }
    } finally {
      jdbc.execute(
          "DROP TRIGGER wait_for_submission_test ON request_events; DROP FUNCTION wait_for_submission_test()");
    }
  }

  @Test
  void t05SameProblemHasIndependentAcceptancesAndValidatesTransitionBodies() {
    var firstAuthor = signIn("requester");
    var secondAuthor = signIn("requester.other");
    var manager = signIn("manager.it");
    var form = it("Одна проблема с доступом");
    var key = UUID.randomUUID();
    var first = create(firstAuthor, key, form);
    assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    String firstId = body(first).path("requestId").asText();
    form.put("projectId", PILOT);
    var second = create(secondAuthor, key, form);
    assertThat(second.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    String secondId = body(second).path("requestId").asText();
    assertThat(secondId).isNotEqualTo(firstId);
    var retry = create(secondAuthor, key, form);
    assertThat(retry.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(body(retry).path("requestId").asText()).isEqualTo(secondId);
    assertThat(ids(get(REQUESTS, secondAuthor))).contains(secondId).doesNotContain(firstId);
    assertError(get(REQUESTS + "/" + secondId, firstAuthor), HttpStatus.NOT_FOUND, "NOT_FOUND");
    for (String id : List.of(firstId, secondId)) {
      transition(manager, id, "assign", assignment(IT_EXECUTOR, 1));
    }
    assertFieldError(
        action(
            manager,
            firstId,
            "submit_result",
            UUID.randomUUID(),
            Map.of("expectedVersion", 2, "text", "Решение", "status", "ACCEPTED")),
        "status");
    assertFieldError(
        action(
            manager,
            firstId,
            "submit_result",
            UUID.randomUUID(),
            Map.of("expectedVersion", 2, "text", "x".repeat(2001))),
        "text");
    String firstResult =
        transition(
                manager,
                firstId,
                "submit_result",
                Map.of("expectedVersion", 2, "text", "Доступ восстановлен"))
            .at("/entityId")
            .asText();
    String secondResult =
        transition(
                manager,
                secondId,
                "submit_result",
                Map.of("expectedVersion", 2, "text", "Доступ восстановлен"))
            .at("/entityId")
            .asText();
    var secondAcceptance = Map.<String, Object>of("expectedVersion", 3, "resultId", secondResult);
    assertError(
        action(firstAuthor, secondId, "accept", UUID.randomUUID(), secondAcceptance),
        HttpStatus.NOT_FOUND,
        "NOT_FOUND");
    assertError(
        action(
            secondAuthor,
            secondId,
            "accept",
            UUID.randomUUID(),
            Map.of("expectedVersion", 3, "resultId", firstResult)),
        HttpStatus.CONFLICT,
        "STALE_TARGET");
    assertError(
        action(
            new Client(secondAuthor.cookie(), null),
            secondId,
            "accept",
            UUID.randomUUID(),
            secondAcceptance),
        HttpStatus.FORBIDDEN,
        "CSRF_INVALID");
    transition(
        firstAuthor, firstId, "accept", Map.of("expectedVersion", 3, "resultId", firstResult));
    assertThat(body(get(REQUESTS + "/" + secondId, secondAuthor)).path("status").asText())
        .isEqualTo("WAITING_ACCEPTANCE");
    transition(secondAuthor, secondId, "accept", secondAcceptance);
  }

  @Test
  void t05CommitFailureRollsBackRevisionAndAllowsTheSameIntentToRetry() {
    var author = signIn("requester");
    var manager = signIn("manager.it");
    String id = assignedIt(author, manager);
    var key = UUID.randomUUID();
    var input = Map.<String, Object>of("expectedVersion", 2, "text", "Готово");
    jdbc.execute(
        """
        CREATE FUNCTION fail_result_test() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN
            RAISE EXCEPTION 'synthetic result commit failure';
        END;
        $$;
        CREATE CONSTRAINT TRIGGER fail_result_test AFTER INSERT ON request_events
        DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
        WHEN (NEW.type = 'RESULT_SUBMITTED') EXECUTE FUNCTION fail_result_test();
        """);
    try {
      assertError(
          action(manager, id, "submit_result", key, input),
          HttpStatus.INTERNAL_SERVER_ERROR,
          "INTERNAL_ERROR");
      assertThat(body(get(REQUESTS + "/" + id, manager)).path("version").asInt()).isEqualTo(2);
      assertThat(body(get(REQUESTS + "/" + id + "/history", manager)).path("total").asInt())
          .isEqualTo(2);
      assertThat(count("SELECT count(*) FROM idempotency_records WHERE key = ?", key)).isZero();
      assertThat(
              count(
                  "SELECT count(*) FROM result_revisions WHERE request_id = ?",
                  UUID.fromString(id)))
          .isZero();
    } finally {
      jdbc.execute(
          "DROP TRIGGER fail_result_test ON request_events; DROP FUNCTION fail_result_test()");
    }
    var sent = action(manager, id, "submit_result", key, input);
    assertThat(sent.getStatusCode()).isEqualTo(HttpStatus.OK);
    String resultId = body(sent).at("/request/result/id").asText();
    transition(author, id, "accept", Map.of("expectedVersion", 3, "resultId", resultId));
    var replay = action(manager, id, "submit_result", key, input);
    assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(body(replay).path("eventId")).isEqualTo(body(sent).path("eventId"));
    assertThat(body(replay).path("entityId").asText()).isEqualTo(resultId);
    assertThat(body(replay).at("/request/status").asText()).isEqualTo("ACCEPTED");
    assertError(
        action(manager, id, "submit_result", key, Map.of("expectedVersion", 2, "text", "Другое")),
        HttpStatus.CONFLICT,
        "IDEMPOTENCY_CONFLICT");
  }

  @Test
  void t05bRefusalUsesTheEffectiveDeadlineAndClosesClarificationAtTheSameInstant() {
    var author = signIn("requester");
    var manager = signIn("manager.it");
    var due = Instant.parse("2026-12-02T15:00:00.000Z");
    for (long offset : List.of(-1L, 0L, 1L)) {
      BUSINESS_TIME.set(Instant.parse(NOW));
      String id = assignedIt(author, manager);
      advance(1, ChronoUnit.HOURS);
      String interval =
          transition(manager, id, "ask", Map.of("expectedVersion", 2, "text", "Вопрос"))
              .path("entityId")
              .asText();
      assertThat(
              comment(
                      author,
                      id,
                      UUID.randomUUID(),
                      Map.of("text", "Реплика", "visibility", "PUBLIC"))
                  .getStatusCode())
          .isEqualTo(HttpStatus.CREATED);
      assertThat(body(get(REQUESTS + "/" + id, manager)).path("version").asInt()).isEqualTo(3);
      assertThat(
              count(
                  "SELECT count(*) FROM clarification_intervals WHERE id = ? AND end_at IS NULL",
                  UUID.fromString(interval)))
          .isEqualTo(1);
      BUSINESS_TIME.set(due.plusMillis(offset));
      var key = UUID.randomUUID();
      var input = Map.<String, Object>of("expectedVersion", 3, "reason", "  Нет запчастей  ");
      var refused = action(manager, id, "refuse", key, input);
      assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.OK);
      var detail = body(get(REQUESTS + "/" + id, author));
      assertThat(detail.path("status").asText()).isEqualTo("REFUSED");
      assertThat(detail.path("version").asInt()).isEqualTo(4);
      assertThat(detail.path("refusalReason").asText()).isEqualTo("Нет запчастей");
      assertThat(Instant.parse(detail.path("terminalAt").asText()))
          .isEqualTo(due.plusMillis(offset));
      assertThat(detail.path("terminalLate").booleanValue()).isEqualTo(offset > 0);
      assertThat(detail.path("openLate").asBoolean()).isFalse();
      assertThat(detail.path("nextAction").isNull()).isTrue();
      assertThat(detail.path("availableActions").isEmpty()).isTrue();
      assertThat(
              count(
                  """
          SELECT count(*) FROM clarification_intervals c JOIN requests r ON r.id = c.request_id
          WHERE c.id = ? AND c.end_at = r.terminal_at AND c.answered_by IS NULL
          """,
                  UUID.fromString(interval)))
          .isEqualTo(1);
      advance(8, ChronoUnit.HOURS);
      var durations = body(get(REQUESTS + "/" + id, manager)).path("durations");
      assertThat(durations.path("calendarMs").asLong()).isEqualTo(10_800_000 + offset);
      assertThat(durations.path("clarificationMs").asLong()).isEqualTo(7_200_000 + offset);
      assertThat(durations.path("calendarWithoutClarificationMs").asLong()).isEqualTo(3_600_000);
      var history = body(get(REQUESTS + "/" + id + "/history", author));
      assertThat(history.path("total").asInt()).isEqualTo(5);
      assertThat(history.at("/items/4/type").asText()).isEqualTo("REFUSED");
      assertThat(history.at("/items/4/details/intervalId").asText()).isEqualTo(interval);
      assertThat(history.at("/items/4/details/reason").asText()).isEqualTo("Нет запчастей");
      assertThat(history.at("/items/4/details/dueKind").asText()).isEqualTo("REQUESTED");
      assertThat(history.at("/items/4/details/terminalLate").booleanValue()).isEqualTo(offset > 0);
      var replay =
          action(
              manager, id, "refuse", key, Map.of("reason", "Нет запчастей", "expectedVersion", 3));
      assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.OK);
      assertThat(body(replay).path("replayed").asBoolean()).isTrue();
      assertThat(body(replay).path("eventId")).isEqualTo(body(refused).path("eventId"));
      assertThat(body(replay).path("entityId").isNull()).isTrue();
      assertThat(ids(get(REQUESTS + "?status=REFUSED", manager))).contains(id);
      assertThat(ids(get(REQUESTS + "?status=REFUSED&openLate=true", manager))).doesNotContain(id);
      assertError(
          comment(author, id, UUID.randomUUID(), Map.of("text", "Поздно", "visibility", "PUBLIC")),
          HttpStatus.CONFLICT,
          "NOT_ALLOWED_STATE");
      assertError(
          action(
              author,
              id,
              "answer",
              UUID.randomUUID(),
              Map.of("text", "Поздно", "expectedVersion", 4)),
          HttpStatus.CONFLICT,
          "NOT_ALLOWED_STATE");
    }
  }

  @Test
  void t05bRefusalRequiresTheServiceManagerAndNoPriorResult() {
    var author = signIn("requester");
    var manager = signIn("manager.it");
    var executor = signIn("executor.it");
    var org = signIn("org.manager");
    var foreign = signIn("manager.transport");
    String id = assignedIt(author, manager);
    var input = Map.<String, Object>of("expectedVersion", 2, "reason", "Причина");
    assertError(
        action(foreign, id, "refuse", UUID.randomUUID(), input), HttpStatus.NOT_FOUND, "NOT_FOUND");
    for (var client : List.of(author, executor, org)) {
      assertError(
          action(client, id, "refuse", UUID.randomUUID(), input),
          HttpStatus.FORBIDDEN,
          "FORBIDDEN");
    }
    for (String invalid : List.of("  ", "🔧".repeat(2001))) {
      assertFieldError(
          action(
              manager,
              id,
              "refuse",
              UUID.randomUUID(),
              Map.of("expectedVersion", 2, "reason", invalid)),
          "reason");
    }
    String revision =
        transition(manager, id, "submit_result", Map.of("expectedVersion", 2, "text", "Решение"))
            .path("entityId")
            .asText();
    assertError(
        action(
            manager,
            id,
            "refuse",
            UUID.randomUUID(),
            Map.of("expectedVersion", 3, "reason", "Причина")),
        HttpStatus.CONFLICT,
        "NOT_ALLOWED_STATE");
    transition(
        author,
        id,
        "return",
        Map.of("expectedVersion", 3, "resultId", revision, "reason", "Доработка"));
    assertError(
        action(
            manager,
            id,
            "refuse",
            UUID.randomUUID(),
            Map.of("expectedVersion", 4, "reason", "Причина")),
        HttpStatus.CONFLICT,
        "NOT_ALLOWED_STATE");
    assertThat(body(get(REQUESTS + "/" + id, manager)).path("availableActions").toString())
        .doesNotContain("refuse");
    var activeRefusal = transition(manager, assignedIt(author, manager), "refuse", input);
    assertThat(activeRefusal.at("/request/status").asText()).isEqualTo("REFUSED");
    String newRequest = createItForAssignment(author);
    var refused =
        transition(
            manager,
            newRequest,
            "refuse",
            Map.of("expectedVersion", 1, "reason", "🔧".repeat(2000)));
    assertThat(refused.at("/request/status").asText()).isEqualTo("REFUSED");
    assertThat(refused.at("/request/contacts/assignee").isNull()).isTrue();
    assertThat(refused.at("/request/refusalReason").asText()).isEqualTo("🔧".repeat(2000));
  }

  @Test
  void t05bCommentVisibilityAppliesBeforePaginationAndOnReplayAfterReassignment() {
    var author = signIn("requester");
    var manager = signIn("manager.it");
    var executor = signIn("executor.it");
    var successor = signIn("executor.it.second");
    var org = signIn("org.manager");
    var foreign = signIn("manager.transport");
    String id = assignedIt(author, manager);
    String path = REQUESTS + "/" + id;
    var authorDetail = body(get(path, author));
    var authorHistory = body(get(path + "/history?size=1&page=2", author));
    var key = UUID.randomUUID();
    var internal =
        Map.<String, Object>of("text", "  Внутренняя реплика  ", "visibility", "INTERNAL");
    assertError(
        comment(author, id, UUID.randomUUID(), internal), HttpStatus.FORBIDDEN, "FORBIDDEN");
    assertError(comment(org, id, UUID.randomUUID(), internal), HttpStatus.FORBIDDEN, "FORBIDDEN");
    assertError(
        comment(foreign, id, UUID.randomUUID(), internal), HttpStatus.NOT_FOUND, "NOT_FOUND");
    assertError(
        comment(new Client(executor.cookie(), null), id, UUID.randomUUID(), internal),
        HttpStatus.FORBIDDEN,
        "CSRF_INVALID");
    assertError(comment(executor, id, null, internal), HttpStatus.BAD_REQUEST, "BAD_REQUEST");
    assertFieldError(
        comment(executor, id, UUID.randomUUID(), Map.of("text", "Текст", "visibility", "private")),
        "visibility");
    assertFieldError(
        comment(
            executor,
            id,
            UUID.randomUUID(),
            Map.of("text", "Текст", "visibility", "PUBLIC", "expectedVersion", 2)),
        "expectedVersion");
    assertFieldError(
        comment(executor, id, UUID.randomUUID(), Map.of("text", " ", "visibility", "PUBLIC")),
        "text");
    var created = comment(executor, id, key, internal);
    assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    var receipt = body(created);
    assertThat(receipt.path("replayed").asBoolean()).isFalse();
    assertThat(receipt.at("/request/version").asInt()).isEqualTo(2);
    assertThat(body(get(path, author))).isEqualTo(authorDetail);
    assertThat(body(get(path + "/history?size=1&page=2", author))).isEqualTo(authorHistory);
    for (var reader : List.of(executor, manager, org)) {
      var event = body(get(path + "/history?size=1&page=2", reader));
      assertThat(event.path("total").asInt()).isEqualTo(3);
      assertThat(event.at("/items/0/type").asText()).isEqualTo("COMMENT_ADDED");
      assertThat(event.at("/items/0/id")).isEqualTo(receipt.path("eventId"));
      var visible = event.at("/items/0/details");
      assertThat(visible.size()).isEqualTo(3);
      assertThat(visible.path("commentId")).isEqualTo(receipt.path("entityId"));
      assertThat(visible.path("text").asText()).isEqualTo("Внутренняя реплика");
      assertThat(visible.path("visibility").asText()).isEqualTo("INTERNAL");
    }
    assertThat(body(get(path, org)).path("availableActions").isEmpty()).isTrue();
    var normalized = Map.<String, Object>of("visibility", "INTERNAL", "text", "Внутренняя реплика");
    var retry = comment(executor, id, key, normalized);
    assertThat(retry.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(body(retry).path("replayed").asBoolean()).isTrue();
    assertThat(body(retry).path("eventId")).isEqualTo(receipt.path("eventId"));
    assertThat(body(retry).path("entityId")).isEqualTo(receipt.path("entityId"));
    assertError(
        comment(executor, id, key, Map.of("text", "Внутренняя реплика", "visibility", "PUBLIC")),
        HttpStatus.CONFLICT,
        "IDEMPOTENCY_CONFLICT");
    assertError(
        comment(executor, createItForAssignment(author), key, normalized),
        HttpStatus.NOT_FOUND,
        "NOT_FOUND");
    var publicKey = UUID.randomUUID();
    var publicBody = Map.<String, Object>of("text", "Публичная реплика", "visibility", "PUBLIC");
    assertThat(comment(author, id, publicKey, publicBody).getStatusCode())
        .isEqualTo(HttpStatus.CREATED);
    var publicPage = body(get(path + "/history?size=1&page=2", author));
    assertThat(publicPage.path("total").asInt()).isEqualTo(3);
    assertThat(publicPage.at("/items/0/details/text").asText()).isEqualTo("Публичная реплика");
    transition(manager, id, "reassign", assignment(SECOND_IT_EXECUTOR, 2));
    assertError(comment(executor, id, key, normalized), HttpStatus.NOT_FOUND, "NOT_FOUND");
    assertError(get(path + "/history", executor), HttpStatus.NOT_FOUND, "NOT_FOUND");
    assertThat(body(get(path + "/history", successor)).at("/items/2/details/commentId"))
        .isEqualTo(receipt.path("entityId"));
    transition(manager, id, "refuse", Map.of("expectedVersion", 3, "reason", "Закрываем"));
    var terminalReplay = comment(author, id, publicKey, publicBody);
    assertThat(terminalReplay.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(body(terminalReplay).at("/request/status").asText()).isEqualTo("REFUSED");
    assertThat(body(terminalReplay).toString()).doesNotContain(receipt.path("entityId").asText());
  }

  @Test
  void t05bCommitFailureRollsBackCommentAndRefusalAndAllowsRetry() {
    var author = signIn("requester");
    var manager = signIn("manager.it");
    String id = assignedIt(author, manager);
    var interval =
        transition(manager, id, "ask", Map.of("expectedVersion", 2, "text", "Вопрос"))
            .path("entityId")
            .asText();
    var commentKey = UUID.randomUUID();
    var refusalKey = UUID.randomUUID();
    var commentBody = Map.<String, Object>of("text", "Ответ в обсуждении", "visibility", "PUBLIC");
    var reason = Map.<String, Object>of("reason", "Закрываем", "expectedVersion", 3);
    jdbc.execute(
        """
        CREATE FUNCTION fail_discussion_test() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN
            RAISE EXCEPTION 'synthetic discussion commit failure';
        END;
        $$;
        CREATE CONSTRAINT TRIGGER fail_discussion_test AFTER INSERT ON request_events
        DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
        WHEN (NEW.type IN ('COMMENT_ADDED', 'REFUSED')) EXECUTE FUNCTION fail_discussion_test();
        """);
    try {
      assertError(
          comment(author, id, commentKey, commentBody),
          HttpStatus.INTERNAL_SERVER_ERROR,
          "INTERNAL_ERROR");
      assertError(
          action(manager, id, "refuse", refusalKey, reason),
          HttpStatus.INTERNAL_SERVER_ERROR,
          "INTERNAL_ERROR");
      assertThat(count("SELECT count(*) FROM comments WHERE request_id = ?", UUID.fromString(id)))
          .isZero();
      assertThat(
              count(
                  "SELECT count(*) FROM idempotency_records WHERE key IN (?, ?)",
                  commentKey,
                  refusalKey))
          .isZero();
      assertThat(
              count(
                  "SELECT count(*) FROM clarification_intervals WHERE id = ? AND end_at IS NULL",
                  UUID.fromString(interval)))
          .isEqualTo(1);
      var persisted = body(get(REQUESTS + "/" + id, manager));
      assertThat(persisted.path("version").asInt()).isEqualTo(3);
      assertThat(persisted.path("status").asText()).isEqualTo("WAITING_CLARIFICATION");
      assertThat(body(get(REQUESTS + "/" + id + "/history", manager)).path("total").asInt())
          .isEqualTo(3);
    } finally {
      jdbc.execute(
          "DROP TRIGGER fail_discussion_test ON request_events; DROP FUNCTION fail_discussion_test()");
    }
    assertThat(comment(author, id, commentKey, commentBody).getStatusCode())
        .isEqualTo(HttpStatus.CREATED);
    assertThat(action(manager, id, "refuse", refusalKey, reason).getStatusCode())
        .isEqualTo(HttpStatus.OK);
    assertThat(body(get(REQUESTS + "/" + id + "/history", manager)).path("total").asInt())
        .isEqualTo(5);
  }

  @Test
  void t05bSerializesDiscussionWithAnswerRefusalAndReassignmentInBothOrders() throws Exception {
    var author = signIn("requester");
    var manager = signIn("manager.it");
    var executor = signIn("executor.it");
    jdbc.execute(
        """
        CREATE FUNCTION wait_for_discussion_test() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN
            PERFORM pg_advisory_xact_lock(4074);
            RETURN NEW;
        END;
        $$;
        CREATE TRIGGER wait_for_discussion_test BEFORE INSERT ON request_events
        FOR EACH ROW WHEN (NEW.type IN ('CLARIFICATION_ANSWERED', 'REFUSED', 'ACCEPTED', 'COMMENT_ADDED', 'REASSIGNED'))
        EXECUTE FUNCTION wait_for_discussion_test();
        """);
    try (var pool = Executors.newFixedThreadPool(2);
        Connection barrier = dataSource.getConnection()) {
      barrier.setAutoCommit(false);
      for (var pair :
          List.of(
              List.of("answer", "refuse"),
              List.of("comment", "refuse"),
              List.of("comment", "accept"),
              List.of("comment", "reassign"),
              List.of("comment", "comment"))) {
        int orders = pair.getFirst().equals(pair.getLast()) ? 1 : 2;
        for (int order = 0; order < orders; order++) {
          String first = pair.get(order);
          String second = pair.get(1 - order);
          String id = assignedIt(author, manager);
          String resultId =
              pair.contains("accept")
                  ? transition(
                          manager,
                          id,
                          "submit_result",
                          Map.of("expectedVersion", 2, "text", "Ответ"))
                      .path("entityId")
                      .asText()
                  : null;
          if (resultId == null) {
            transition(manager, id, "ask", Map.of("expectedVersion", 2, "text", "Вопрос"));
          }
          var key = UUID.randomUUID();
          boolean retry = first.equals(second);
          var followerKey = retry ? key : UUID.randomUUID();
          try {
            try (var statement = barrier.createStatement()) {
              statement.execute("SELECT pg_advisory_xact_lock(4074)");
            }
            var winner =
                pool.submit(
                    () -> discussionCommand(first, id, key, author, manager, executor, resultId));
            awaitWait("advisory");
            var follower =
                pool.submit(
                    () ->
                        discussionCommand(
                            second, id, followerKey, author, manager, executor, resultId));
            awaitWait("transactionid");
            barrier.commit();
            var won = winner.get(10, TimeUnit.SECONDS);
            assertThat(won.getStatusCode())
                .isEqualTo(first.equals("comment") ? HttpStatus.CREATED : HttpStatus.OK);
            var followed = follower.get(10, TimeUnit.SECONDS);
            if (retry) {
              assertThat(followed.getStatusCode()).isEqualTo(HttpStatus.OK);
              assertThat(body(followed).path("replayed").asBoolean()).isTrue();
              assertThat(body(followed).path("eventId")).isEqualTo(body(won).path("eventId"));
              assertThat(body(followed).path("entityId")).isEqualTo(body(won).path("entityId"));
            } else if (first.equals("comment")) {
              assertThat(followed.getStatusCode()).isEqualTo(HttpStatus.OK);
            } else {
              boolean lostAccess = first.equals("reassign");
              assertError(
                  followed,
                  lostAccess ? HttpStatus.NOT_FOUND : HttpStatus.CONFLICT,
                  lostAccess
                      ? "NOT_FOUND"
                      : second.equals("comment") ? "NOT_ALLOWED_STATE" : "STALE_VERSION");
              assertThat(
                      count("SELECT count(*) FROM idempotency_records WHERE key = ?", followerKey))
                  .isZero();
            }
            var stored = body(get(REQUESTS + "/" + id, manager));
            assertThat(stored.path("version").asInt()).isEqualTo(retry ? 3 : 4);
            if (resultId != null) {
              assertThat(stored.path("status").asText()).isEqualTo("ACCEPTED");
              assertThat(stored.at("/result/id").asText()).isEqualTo(resultId);
            }
            assertThat(body(get(REQUESTS + "/" + id + "/history", manager)).path("total").asInt())
                .isEqualTo(first.equals("comment") && !retry ? 5 : 4);
            assertThat(
                    count(
                        "SELECT count(*) FROM comments WHERE request_id = ?", UUID.fromString(id)))
                .isEqualTo(first.equals("comment") ? 1 : 0);
            assertThat(
                    count(
                        "SELECT count(*) FROM clarification_intervals WHERE request_id = ? AND end_at IS NOT NULL",
                        UUID.fromString(id)))
                .isEqualTo(pair.contains("refuse") ? 1 : 0);
          } finally {
            barrier.rollback();
          }
        }
      }
    } finally {
      jdbc.execute(
          "DROP TRIGGER wait_for_discussion_test ON request_events; DROP FUNCTION wait_for_discussion_test()");
    }
  }

  @Test
  void t06ProposalExpiresAtItsDeadlineWithoutWritingUntilASuccessfulCommand() {
    var author = signIn("requester");
    var manager = signIn("manager.it");
    var id = createItForAssignment(author);
    String offered = "2026-12-02T13:00:00.000Z";
    var proposed = transition(manager, id, "propose_due", dueProposal(1, offered));
    String proposal = proposed.path("entityId").asText();
    assertThat(proposed.at("/request/proposal/id").asText()).isEqualTo(proposal);
    assertThat(proposed.at("/request/effectiveDueAt").asText()).isEqualTo(DUE);
    assertThat(proposed.at("/request/initialPromisedDueAt").isNull()).isTrue();
    assertThat(body(get(REQUESTS + "/" + id, author)).path("availableActions").toString())
        .contains("approve_due", "reject_due");
    assertError(
        action(
            manager,
            id,
            "propose_due",
            UUID.randomUUID(),
            dueProposal(2, "2026-12-02T14:00:00.000Z")),
        HttpStatus.CONFLICT,
        "NOT_ALLOWED_STATE");

    BUSINESS_TIME.set(Instant.parse(offered));
    var before = createRecordCounts();
    var read = body(get(REQUESTS + "/" + id, author));
    assertThat(read.at("/proposal/status").asText()).isEqualTo("EXPIRED");
    assertThat(read.path("attention").toString()).contains("PROPOSAL_EXPIRED");
    assertThat(read.path("availableActions").toString())
        .doesNotContain("approve_due", "reject_due");
    var decision = Map.<String, Object>of("expectedVersion", 2, "proposalId", proposal);
    var key = UUID.randomUUID();
    assertError(
        action(author, id, "approve_due", key, decision), HttpStatus.CONFLICT, "PROPOSAL_EXPIRED");
    advance(1, ChronoUnit.MILLIS);
    assertError(
        action(author, id, "reject_due", key, decision), HttpStatus.CONFLICT, "PROPOSAL_EXPIRED");
    assertThat(createRecordCounts()).isEqualTo(before);
    assertThat(proposalStatus(proposal)).isEqualTo("PENDING");
    assertFieldError(
        action(manager, id, "propose_due", key, dueProposal(2, offered)), "proposedDueAt");
    assertThat(proposalStatus(proposal)).isEqualTo("PENDING");

    var confirmed = transition(manager, id, "confirm_requested_due", Map.of("expectedVersion", 2));
    assertThat(confirmed.at("/request/initialPromisedDueAt").asText()).isEqualTo(DUE);
    assertThat(confirmed.at("/request/currentDueAt").asText()).isEqualTo(DUE);
    assertThat(confirmed.at("/request/proposal/status").asText()).isEqualTo("EXPIRED");
    assertThat(confirmed.at("/request/attention").toString()).doesNotContain("PROPOSAL_EXPIRED");
    assertThat(proposalStatus(proposal)).isEqualTo("EXPIRED");
    var event = dueHistory(author, id).get(2);
    assertThat(event.path("type").asText()).isEqualTo("DUE_CONFIRMED");
    assertClosure(event, proposal, "EXPIRED", offered);
  }

  @Test
  void t06ApprovalKeepsTheFirstPromiseAndRecordsThePriorOverduePeriod() {
    var author = signIn("requester");
    var manager = signIn("manager.it");
    var id = assignedIt(author, manager);
    String first = "2026-12-02T13:00:00.000Z";
    String second = "2026-12-02T16:00:00.000Z";
    var proposed = transition(manager, id, "propose_due", dueProposal(2, first));
    BUSINESS_TIME.set(Instant.parse(first).minusMillis(1));
    String proposalId = proposed.path("entityId").asText();
    var approved =
        transition(
            author, id, "approve_due", Map.of("expectedVersion", 3, "proposalId", proposalId));
    assertThat(approved.at("/request/initialPromisedDueAt").asText()).isEqualTo(first);
    assertThat(approved.at("/request/currentDueAt").asText()).isEqualTo(first);
    assertThat(approved.at("/request/dueKind").asText()).isEqualTo("PROMISED");
    var asked =
        transition(manager, id, "ask", Map.of("expectedVersion", 4, "text", "Уточните место"));
    assertThat(asked.at("/request/currentDueAt").asText()).isEqualTo(first);
    BUSINESS_TIME.set(Instant.parse(first));
    assertThat(body(get(REQUESTS + "/" + id, author)).path("openLate").asBoolean()).isFalse();
    advance(1, ChronoUnit.MILLIS);
    assertThat(ids(get(REQUESTS + "?openLate=true&size=100", author))).contains(id);
    assertThat(ids(get(REQUESTS + "?openLate=false&size=100", author))).doesNotContain(id);
    var future = transition(manager, id, "propose_due", dueProposal(5, second));
    var waiting = body(get(REQUESTS + "/" + id, author));
    assertThat(waiting.path("attention").findValuesAsText("code"))
        .containsExactly("ANSWER_CLARIFICATION", "REVIEW_DUE_PROPOSAL", "OPEN_LATE");
    var reassigned = transition(manager, id, "reassign", assignment(SECOND_IT_EXECUTOR, 6));
    assertThat(reassigned.at("/request/proposal/id").asText())
        .isEqualTo(future.path("entityId").asText());
    BUSINESS_TIME.set(Instant.parse("2026-12-02T14:00:00.000Z"));
    var moved =
        transition(
            author,
            id,
            "approve_due",
            Map.of("expectedVersion", 7, "proposalId", future.path("entityId").asText()));
    assertThat(moved.at("/request/requestedDueAt").asText()).isEqualTo(WORKFLOW_DUE);
    assertThat(moved.at("/request/initialPromisedDueAt").asText()).isEqualTo(first);
    assertThat(moved.at("/request/currentDueAt").asText()).isEqualTo(second);
    assertThat(moved.at("/request/status").asText()).isEqualTo("WAITING_CLARIFICATION");
    assertThat(moved.at("/request/openLate").asBoolean()).isFalse();
    assertThat(ids(get(REQUESTS + "?openLate=true&size=100", author))).doesNotContain(id);
    var event = dueHistory(author, id).get(7);
    assertThat(event.path("type").asText()).isEqualTo("DUE_APPROVED");
    assertThat(event.at("/details/previousDueAt").asText()).isEqualTo(first);
    assertThat(event.at("/details/newDueAt").asText()).isEqualTo(second);
    assertThat(event.at("/details/previousDueKind").asText()).isEqualTo("PROMISED");
    assertThat(event.at("/details/overdueFrom").asText()).isEqualTo(first);
    assertThat(event.at("/details/overdueUntil").asText()).isEqualTo("2026-12-02T14:00:00.000Z");
    assertThat(event.at("/details/proposedByName").asText()).isNotBlank();
    assertThat(event.at("/details/reason").asText()).isEqualTo("Проверка срока");
    assertThat(event.path("actorName").asText())
        .isNotEqualTo(event.at("/details/proposedByName").asText());

    transition(author, id, "answer", Map.of("expectedVersion", 8, "text", "Уточнение"));
    var result =
        transition(manager, id, "submit_result", Map.of("expectedVersion", 9, "text", "Готово"));
    BUSINESS_TIME.set(Instant.parse(second));
    var accepted =
        transition(
            author,
            id,
            "accept",
            Map.of("expectedVersion", 10, "resultId", result.path("entityId").asText()));
    assertThat(accepted.at("/request/terminalLate").asBoolean()).isFalse();
    assertThat(accepted.at("/request/effectiveDueAt").asText()).isEqualTo(second);
    assertThat(accepted.at("/request/dueKind").asText()).isEqualTo("PROMISED");
  }

  private static Map<String, Object> dueProposal(int version, String due) {
    return Map.of("expectedVersion", version, "proposedDueAt", due, "reason", "Проверка срока");
  }

  @Test
  void t06EnforcesRoleScopeTargetsAndDecisionReplay() {
    var author = signIn("requester");
    var manager = signIn("manager.it");
    var executor = signIn("executor.it");
    var foreign = signIn("manager.transport");
    var otherAuthor = signIn("requester.other");
    var org = signIn("org.manager");
    var id = assignedIt(author, manager);
    String offered = "2026-12-02T13:00:00.000Z";
    var input = dueProposal(2, offered);
    var key = UUID.randomUUID();
    for (var reader : List.of(author, executor, org)) {
      assertError(action(reader, id, "propose_due", key, input), HttpStatus.FORBIDDEN, "FORBIDDEN");
    }
    for (var outsider : List.of(foreign, otherAuthor)) {
      assertError(
          action(outsider, id, "propose_due", key, input), HttpStatus.NOT_FOUND, "NOT_FOUND");
      assertError(
          get(REQUESTS + "/" + id + "/history", outsider), HttpStatus.NOT_FOUND, "NOT_FOUND");
    }
    assertError(
        action(new Client(null, null), id, "propose_due", key, input),
        HttpStatus.UNAUTHORIZED,
        "UNAUTHENTICATED");
    assertError(
        action(new Client(manager.cookie(), null), id, "propose_due", key, input),
        HttpStatus.FORBIDDEN,
        "CSRF_INVALID");
    assertFieldError(
        action(manager, id, "propose_due", key, dueProposal(2, WORKFLOW_DUE)), "proposedDueAt");
    assertFieldError(
        action(
            manager,
            id,
            "propose_due",
            key,
            Map.of("expectedVersion", 2, "proposedDueAt", offered, "reason", "  ")),
        "reason");
    assertFieldError(
        action(
            manager,
            id,
            "propose_due",
            key,
            Map.of("expectedVersion", 2, "proposedDueAt", offered, "reason", "я".repeat(2001))),
        "reason");
    assertFieldError(
        action(
            manager,
            id,
            "propose_due",
            key,
            Map.of(
                "expectedVersion",
                2,
                "proposedDueAt",
                offered,
                "reason",
                "График",
                "proposedBy",
                "author")),
        "proposedBy");
    var posted = action(manager, id, "propose_due", key, input);
    assertThat(posted.getStatusCode()).isEqualTo(HttpStatus.OK);
    var proposed = body(posted);
    var proposal = proposed.path("entityId").asText();
    var decision = Map.<String, Object>of("expectedVersion", 3, "proposalId", proposal);
    assertError(
        action(
            manager, id, "confirm_requested_due", UUID.randomUUID(), Map.of("expectedVersion", 3)),
        HttpStatus.CONFLICT,
        "NOT_ALLOWED_STATE");
    for (var reader : List.of(manager, executor, org)) {
      assertError(
          action(reader, id, "approve_due", UUID.randomUUID(), decision),
          HttpStatus.FORBIDDEN,
          "FORBIDDEN");
    }
    assertError(
        action(otherAuthor, id, "reject_due", UUID.randomUUID(), decision),
        HttpStatus.NOT_FOUND,
        "NOT_FOUND");
    var orgCard = body(get(REQUESTS + "/" + id, org));
    assertThat(orgCard.path("availableActions").isEmpty()).isTrue();
    assertThat(orgCard.at("/proposal/reason").asText()).isEqualTo("Проверка срока");
    assertThat(orgCard.path("proposal").properties())
        .extracting(Map.Entry::getKey)
        .containsExactlyInAnyOrder("id", "status", "proposedDueAt", "reason", "proposedAt");
    assertError(
        action(
            author,
            id,
            "reject_due",
            key,
            Map.of("expectedVersion", 3, "proposalId", UUID.randomUUID())),
        HttpStatus.CONFLICT,
        "STALE_TARGET");
    var rejected = action(author, id, "reject_due", key, decision);
    assertThat(rejected.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(body(rejected).at("/request/proposal/status").asText()).isEqualTo("REJECTED");
    assertThat(body(rejected).at("/request/effectiveDueAt").asText()).isEqualTo(WORKFLOW_DUE);
    assertThat(body(rejected).at("/request/initialPromisedDueAt").isNull()).isTrue();

    transition(manager, id, "confirm_requested_due", Map.of("expectedVersion", 4));
    var replay = action(author, id, "reject_due", key, decision);
    assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(body(replay).path("replayed").asBoolean()).isTrue();
    assertThat(body(replay).path("eventId")).isEqualTo(body(rejected).path("eventId"));
    assertThat(body(replay).at("/request/version").asInt()).isEqualTo(5);
    var proposalReplay = action(manager, id, "propose_due", key, input);
    assertThat(proposalReplay.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(body(proposalReplay).path("eventId")).isEqualTo(proposed.path("eventId"));
    assertThat(body(proposalReplay).path("entityId")).isEqualTo(proposed.path("entityId"));
    assertError(
        action(manager, id, "propose_due", key, dueProposal(2, "2026-12-02T14:00:00.000Z")),
        HttpStatus.CONFLICT,
        "IDEMPOTENCY_CONFLICT");
    assertError(
        action(manager, UUID.randomUUID().toString(), "propose_due", key, input),
        HttpStatus.NOT_FOUND,
        "NOT_FOUND");
    var events = dueHistory(author, id);
    assertThat(events.findValuesAsText("type"))
        .containsExactly("CREATED", "ASSIGNED", "DUE_PROPOSED", "DUE_REJECTED", "DUE_CONFIRMED");
    assertThat(events.toString()).doesNotContain("proposedById", "correlationId");
    assertThat(events.get(4).at("/details/previousDueAt"))
        .isEqualTo(events.get(4).at("/details/newDueAt"));
  }

  @Test
  void t06ReplacementAndTerminalCommandsCloseProposalsWithTheCorrectTime() {
    var author = signIn("requester");
    var manager = signIn("manager.it");
    var id = assignedIt(author, manager);
    String first = "2026-12-02T13:00:00.000Z";
    String second = "2026-12-02T14:00:00.000Z";
    String third = "2026-12-02T15:00:00.000Z";
    var agreedOffer = transition(manager, id, "propose_due", dueProposal(2, first));
    transition(
        author,
        id,
        "approve_due",
        Map.of("expectedVersion", 3, "proposalId", agreedOffer.path("entityId").asText()));
    var expiredOffer = transition(manager, id, "propose_due", dueProposal(4, second));
    var expiredId = expiredOffer.path("entityId").asText();
    BUSINESS_TIME.set(Instant.parse(second).plusMillis(1));
    var replacement = transition(manager, id, "propose_due", dueProposal(5, third));
    var replacementId = replacement.path("entityId").asText();
    assertThat(replacementId).isNotEqualTo(expiredId);
    assertClosure(dueHistory(author, id).get(5), expiredId, "EXPIRED", second);
    assertThat(proposalStatus(expiredId)).isEqualTo("EXPIRED");
    assertError(
        action(
            author,
            id,
            "approve_due",
            UUID.randomUUID(),
            Map.of("expectedVersion", 6, "proposalId", expiredId)),
        HttpStatus.CONFLICT,
        "STALE_TARGET");
    transition(manager, id, "ask", Map.of("expectedVersion", 6, "text", "Проверьте"));
    var refused =
        transition(manager, id, "refuse", Map.of("expectedVersion", 7, "reason", "Недоступно"));
    assertThat(refused.at("/request/proposal/status").asText()).isEqualTo("SUPERSEDED");
    assertThat(refused.at("/request/terminalLate").asBoolean()).isTrue();
    assertThat(refused.at("/request/dueKind").asText()).isEqualTo("PROMISED");
    assertThat(refused.at("/request/effectiveDueAt").asText()).isEqualTo(first);
    assertThat(refused.at("/request/attention").isEmpty()).isTrue();
    var event = dueHistory(author, id).get(7);
    assertClosure(event, replacementId, "SUPERSEDED", "2026-12-02T14:00:00.001Z");
    assertThat(event.at("/details/intervalId").asText()).isNotBlank();
    assertThat(
            count(
                "SELECT count(*) FROM clarification_intervals WHERE request_id = ?::uuid AND end_at IS NOT NULL",
                id))
        .isEqualTo(1);

    for (String code : List.of("submit_result", "refuse")) {
      for (boolean expired : List.of(false, true)) {
        BUSINESS_TIME.set(Instant.parse(NOW));
        id = assignedIt(author, manager);
        var proposed = transition(manager, id, "propose_due", dueProposal(2, first));
        var proposedId = proposed.path("entityId").asText();
        if (expired) BUSINESS_TIME.set(Instant.parse(first));
        var result =
            transition(
                manager,
                id,
                code,
                Map.of("expectedVersion", 3, code.equals("refuse") ? "reason" : "text", "Решение"));
        var status = expired ? "EXPIRED" : "SUPERSEDED";
        assertClosure(dueHistory(author, id).get(3), proposedId, status, expired ? first : NOW);
        assertThat(proposalStatus(proposedId)).isEqualTo(status);
        assertThat(result.at("/request/effectiveDueAt").asText()).isEqualTo(WORKFLOW_DUE);
        assertThat(result.at("/request/attention").toString()).doesNotContain("PROPOSAL_EXPIRED");
        assertError(
            action(
                author,
                id,
                "approve_due",
                UUID.randomUUID(),
                Map.of("expectedVersion", 4, "proposalId", proposedId)),
            HttpStatus.CONFLICT,
            "NOT_ALLOWED_STATE");
        assertError(
            action(manager, id, "propose_due", UUID.randomUUID(), dueProposal(4, second)),
            HttpStatus.CONFLICT,
            "NOT_ALLOWED_STATE");
        if (code.equals("submit_result")) {
          var returned =
              transition(
                  author,
                  id,
                  "return",
                  Map.of(
                      "expectedVersion",
                      4,
                      "resultId",
                      result.path("entityId").asText(),
                      "reason",
                      "Дополните"));
          assertThat(returned.at("/request/availableActions").toString())
              .doesNotContain("approve_due");
          var reopened = body(get(REQUESTS + "/" + id, manager));
          assertThat(reopened.path("availableActions").toString())
              .contains("propose_due", "confirm_requested_due");
          if (expired)
            assertThat(reopened.path("attention").toString()).contains("PROPOSAL_EXPIRED");
          transition(manager, id, "confirm_requested_due", Map.of("expectedVersion", 5));
          assertThat(body(get(REQUESTS + "/" + id, manager)).path("attention").toString())
              .doesNotContain("PROPOSAL_EXPIRED");
        }
      }
    }
  }

  @Test
  void t06SerializesDeadlineCommandsAgainstOneAnotherAndLifecycleTransitions() throws Exception {
    var author = signIn("requester");
    var manager = signIn("manager.it");
    jdbc.execute(
        """
        CREATE FUNCTION wait_for_deadline_test() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN
            PERFORM pg_advisory_xact_lock(4075);
            RETURN NEW;
        END;
        $$;
        CREATE TRIGGER wait_for_deadline_test BEFORE INSERT ON request_events
        FOR EACH ROW WHEN (NEW.type IN ('DUE_APPROVED', 'DUE_REJECTED', 'REFUSED',
            'RESULT_SUBMITTED', 'REASSIGNED', 'CLARIFICATION_ANSWERED'))
        EXECUTE FUNCTION wait_for_deadline_test();
        """);
    try (var pool = Executors.newFixedThreadPool(2);
        Connection barrier = dataSource.getConnection()) {
      barrier.setAutoCommit(false);
      for (var pair :
          List.of(
              List.of("approve_due", "reject_due"),
              List.of("approve_due", "refuse"),
              List.of("approve_due", "submit_result"),
              List.of("approve_due", "reassign"),
              List.of("approve_due", "answer"),
              List.of("reject_due", "refuse"),
              List.of("reject_due", "submit_result"))) {
        String decisionAction = pair.getFirst();
        String rival = pair.getLast();
        for (boolean decisionFirst : List.of(true, false)) {
          String id = assignedIt(author, manager);
          int version = 2;
          if (rival.equals("answer") || rival.equals("refuse")) {
            transition(manager, id, "ask", Map.of("expectedVersion", version, "text", "Вопрос"));
            version++;
          }
          String offered = "2026-12-02T13:00:00.000Z";
          String proposal =
              transition(manager, id, "propose_due", dueProposal(version, offered))
                  .path("entityId")
                  .asText();
          int expected = version + 1;
          var decision =
              Map.<String, Object>of("expectedVersion", expected, "proposalId", proposal);
          var rivalInput =
              switch (rival) {
                case "reject_due" -> decision;
                case "refuse" ->
                    Map.<String, Object>of("expectedVersion", expected, "reason", "Недоступно");
                case "reassign" -> assignment(SECOND_IT_EXECUTOR, expected);
                default -> Map.<String, Object>of("expectedVersion", expected, "text", "Готово");
              };
          var rivalActor = rival.equals("reject_due") || rival.equals("answer") ? author : manager;
          var firstKey = UUID.randomUUID();
          var secondKey = UUID.randomUUID();
          try {
            try (var statement = barrier.createStatement()) {
              statement.execute("SELECT pg_advisory_xact_lock(4075)");
            }
            var winner =
                pool.submit(
                    () ->
                        decisionFirst
                            ? action(author, id, decisionAction, firstKey, decision)
                            : action(rivalActor, id, rival, firstKey, rivalInput));
            awaitWait("advisory");
            var follower =
                pool.submit(
                    () ->
                        decisionFirst
                            ? action(rivalActor, id, rival, secondKey, rivalInput)
                            : action(author, id, decisionAction, secondKey, decision));
            awaitWait("transactionid");
            barrier.commit();
            var win = winner.get(10, TimeUnit.SECONDS);
            String winningAction = decisionFirst ? decisionAction : rival;
            assertThat(win.getStatusCode())
                .as("%s vs %s, winner %s", decisionAction, rival, winningAction)
                .isEqualTo(HttpStatus.OK);
            assertError(follower.get(10, TimeUnit.SECONDS), HttpStatus.CONFLICT, "STALE_VERSION");
            assertThat(count("SELECT count(*) FROM idempotency_records WHERE key = ?", secondKey))
                .isZero();
            assertThat(body(win).at("/request/version").asInt()).isEqualTo(expected + 1);
            assertThat(dueHistory(author, id).size()).isEqualTo(expected + 1);
            String proposalState =
                switch (winningAction) {
                  case "approve_due" -> "APPROVED";
                  case "reject_due" -> "REJECTED";
                  case "refuse", "submit_result" -> "SUPERSEDED";
                  default -> "PENDING";
                };
            assertThat(proposalStatus(proposal)).isEqualTo(proposalState);
            assertThat(body(win).at("/request/effectiveDueAt").asText())
                .isEqualTo(winningAction.equals("approve_due") ? offered : WORKFLOW_DUE);
          } finally {
            barrier.rollback();
          }
        }
      }
    } finally {
      jdbc.execute(
          "DROP TRIGGER wait_for_deadline_test ON request_events; DROP FUNCTION wait_for_deadline_test()");
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void t06MeasuresProposalExpiryAfterAcquiringThePostgresLock(boolean replacementWaits)
      throws Exception {
    var author = signIn("requester");
    var manager = signIn("manager.it");
    var id = createItForAssignment(author);
    String offered = "2026-12-02T13:00:00.000Z";
    String proposal =
        transition(manager, id, "propose_due", dueProposal(1, offered)).path("entityId").asText();
    var replacement = dueProposal(2, "2026-12-02T14:00:00.000Z");
    var replacementKey = UUID.randomUUID();
    var decisionKey = UUID.randomUUID();
    var decision = Map.<String, Object>of("expectedVersion", 2, "proposalId", proposal);
    BUSINESS_TIME.set(Instant.parse(offered).minusMillis(1));
    assertError(
        action(manager, id, "propose_due", replacementKey, replacement),
        HttpStatus.CONFLICT,
        "NOT_ALLOWED_STATE");
    try (var pool = Executors.newSingleThreadExecutor();
        var barrier = dataSource.getConnection();
        var lock = barrier.prepareStatement("SELECT id FROM requests WHERE id = ? FOR UPDATE")) {
      barrier.setAutoCommit(false);
      lock.setObject(1, UUID.fromString(id));
      try {
        lock.executeQuery().close();
        var waiting =
            pool.submit(
                () ->
                    replacementWaits
                        ? action(manager, id, "propose_due", replacementKey, replacement)
                        : action(author, id, "approve_due", decisionKey, decision));
        awaitWait("transactionid");
        advance(1, ChronoUnit.MILLIS);
        barrier.commit();
        var response = waiting.get(10, TimeUnit.SECONDS);
        if (replacementWaits) {
          assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
          assertError(
              action(
                  author,
                  id,
                  "approve_due",
                  decisionKey,
                  Map.of("expectedVersion", 3, "proposalId", proposal)),
              HttpStatus.CONFLICT,
              "STALE_TARGET");
        } else {
          assertError(response, HttpStatus.CONFLICT, "PROPOSAL_EXPIRED");
          assertThat(proposalStatus(proposal)).isEqualTo("PENDING");
          assertThat(
                  action(manager, id, "propose_due", replacementKey, replacement).getStatusCode())
              .isEqualTo(HttpStatus.OK);
        }
      } finally {
        barrier.rollback();
      }
    }
    assertThat(proposalStatus(proposal)).isEqualTo("EXPIRED");
    assertThat(count("SELECT count(*) FROM idempotency_records WHERE key = ?", decisionKey))
        .isZero();
    assertClosure(dueHistory(author, id).get(2), proposal, "EXPIRED", offered);
  }

  @Test
  void t06CommitFailureRestoresTheProposalClarificationAndIdempotencyKey() {
    var author = signIn("requester");
    var manager = signIn("manager.it");
    String id = assignedIt(author, manager);
    transition(manager, id, "ask", Map.of("expectedVersion", 2, "text", "Вопрос"));
    var first = "2026-12-02T13:00:00.000Z";
    String proposal =
        transition(manager, id, "propose_due", dueProposal(3, first)).path("entityId").asText();
    BUSINESS_TIME.set(Instant.parse(first));
    var command = Map.<String, Object>of("expectedVersion", 4, "reason", "Отказ после уточнения");
    var key = UUID.randomUUID();
    jdbc.execute(
        """
        CREATE FUNCTION fail_deadline_test() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN
            RAISE EXCEPTION 'synthetic deadline commit failure';
        END;
        $$;
        CREATE CONSTRAINT TRIGGER fail_deadline_test AFTER INSERT ON request_events
        DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
        WHEN (NEW.type = 'REFUSED') EXECUTE FUNCTION fail_deadline_test();
        """);
    try {
      assertError(
          action(manager, id, "refuse", key, command),
          HttpStatus.INTERNAL_SERVER_ERROR,
          "INTERNAL_ERROR");
      assertThat(proposalStatus(proposal)).isEqualTo("PENDING");
      assertThat(
              count(
                  "SELECT count(*) FROM clarification_intervals WHERE request_id = ?::uuid AND end_at IS NULL",
                  id))
          .isEqualTo(1);
      assertThat(count("SELECT count(*) FROM idempotency_records WHERE key = ?", key)).isZero();
      assertThat(dueHistory(author, id).size()).isEqualTo(4);
      assertThat(body(get(REQUESTS + "/" + id, author)).path("version").asInt()).isEqualTo(4);
    } finally {
      jdbc.execute(
          "DROP TRIGGER fail_deadline_test ON request_events; DROP FUNCTION fail_deadline_test()");
    }
    var recovered = action(manager, id, "refuse", key, command);
    assertThat(recovered.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertClosure(dueHistory(author, id).get(4), proposal, "EXPIRED", first);
    var replay = action(manager, id, "refuse", key, command);
    assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(body(replay).path("eventId")).isEqualTo(body(recovered).path("eventId"));
    assertThat(body(replay).path("replayed").asBoolean()).isTrue();
  }

  private String proposalStatus(String id) {
    return jdbc.queryForObject(
        "SELECT status FROM deadline_proposals WHERE id = ?::uuid", String.class, id);
  }

  private JsonNode dueHistory(Client viewer, String id) {
    var response = get(REQUESTS + "/" + id + "/history?size=100", viewer);
    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    return body(response).path("items");
  }

  private static void assertClosure(JsonNode event, String id, String status, String at) {
    assertThat(event.at("/details/closedProposalId").asText()).isEqualTo(id);
    assertThat(event.at("/details/closedProposalStatus").asText()).isEqualTo(status);
    assertThat(event.at("/details/closedProposalAt").asText()).isEqualTo(at);
  }

  private ResponseEntity<JsonNode> discussionCommand(
      String command,
      String id,
      UUID key,
      Client author,
      Client manager,
      Client executor,
      String resultId) {
    return switch (command) {
      case "accept" ->
          action(author, id, command, key, Map.of("expectedVersion", 3, "resultId", resultId));
      case "answer" ->
          action(author, id, command, key, Map.of("expectedVersion", 3, "text", "Ответ"));
      case "refuse" ->
          action(manager, id, command, key, Map.of("expectedVersion", 3, "reason", "Отказ"));
      case "reassign" -> action(manager, id, command, key, assignment(SECOND_IT_EXECUTOR, 3));
      case "comment" ->
          comment(executor, id, key, Map.of("text", "Комментарий", "visibility", "INTERNAL"));
      default -> throw new IllegalArgumentException(command);
    };
  }

  private ResponseEntity<JsonNode> comment(
      Client actor, String id, UUID key, Map<String, Object> input) {
    var headers = headers(actor);
    if (key != null) headers.set("Idempotency-Key", key.toString());
    return http.exchange(
        REQUESTS + "/" + id + "/comments",
        HttpMethod.POST,
        new HttpEntity<>(input, headers),
        JsonNode.class);
  }

  private String assignedIt(Client author, Client manager) {
    var form = it("Проверка рабочего процесса");
    form.put("requestedDueAt", WORKFLOW_DUE);
    var created = create(author, UUID.randomUUID(), form);
    assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    String id = body(created).path("requestId").asText();
    transition(manager, id, "assign", assignment(IT_EXECUTOR, 1));
    return id;
  }

  private JsonNode transition(Client client, String id, String code, Map<String, Object> input) {
    var response = action(client, id, code, UUID.randomUUID(), input);
    assertThat(response.getStatusCode())
        .as("%s: %s", code, response.getBody())
        .isEqualTo(HttpStatus.OK);
    return body(response);
  }

  private void advance(long amount, ChronoUnit unit) {
    BUSINESS_TIME.updateAndGet(current -> current.plus(amount, unit));
  }

  private String createItForAssignment(Client author) {
    var created = create(author, UUID.randomUUID(), it("Назначение исполнителя"));
    assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    return body(created).path("requestId").asText();
  }

  private static Map<String, Object> assignment(String assignee, int version) {
    return Map.of("assigneeId", assignee, "expectedVersion", version);
  }

  private ResponseEntity<JsonNode> action(
      Client actor, String id, String action, UUID key, Map<String, Object> input) {
    var headers = headers(actor);
    if (key != null) headers.set("Idempotency-Key", key.toString());
    return http.exchange(
        REQUESTS + "/" + id + "/actions/" + action,
        HttpMethod.POST,
        new HttpEntity<>(input, headers),
        JsonNode.class);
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

  private static byte[] paddedJson(String document, int size) {
    int byteLength = document.getBytes(StandardCharsets.UTF_8).length;
    return (document + " ".repeat(size - byteLength)).getBytes(StandardCharsets.UTF_8);
  }

  private HttpResponse<byte[]> postRawCreate(
      HttpClient httpClient, Client author, UUID key, byte[] bytes, boolean chunked)
      throws Exception {
    var publisher =
        chunked
            ? HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(bytes))
            : HttpRequest.BodyPublishers.ofByteArray(bytes);
    var request =
        HttpRequest.newBuilder(URI.create(http.getRootUri() + REQUESTS))
            .version(HttpClient.Version.HTTP_1_1)
            .timeout(Duration.ofSeconds(10))
            .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
            .header(HttpHeaders.COOKIE, author.cookie())
            .header("X-CSRF-Token", author.csrf())
            .header("Idempotency-Key", key.toString())
            .POST(publisher)
            .build();
    return httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray());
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

  private static void assertSameNotFound(
      ResponseEntity<JsonNode> response, ResponseEntity<JsonNode> missing) {
    assertError(response, HttpStatus.NOT_FOUND, "NOT_FOUND");
    assertError(missing, HttpStatus.NOT_FOUND, "NOT_FOUND");
    ObjectNode hiddenBody = body(response).deepCopy();
    ObjectNode missingBody = body(missing).deepCopy();
    hiddenBody.remove("correlationId");
    missingBody.remove("correlationId");
    assertThat(hiddenBody).isEqualTo(missingBody);
  }

  private record Client(String cookie, String csrf) {}

  private record EncodedBody(MediaType contentType, byte[] bytes) {}

  private record Invalid(String field, Object value, String errorField) {}
}

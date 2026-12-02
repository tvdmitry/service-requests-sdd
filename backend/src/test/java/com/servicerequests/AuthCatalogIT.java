package com.servicerequests;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.servicerequests.demo.DemoSeed;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.web.embedded.tomcat.TomcatWebServer;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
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
class AuthCatalogIT {
  private static final String DEMO_PASSWORD = "Demo-T02-2026!";
  private static final String CSRF = "/api/auth/csrf";
  private static final String LOGIN = "/api/auth/login";
  private static final String LOGOUT = "/api/auth/logout";
  private static final String ME = "/api/me";
  private static final String CATALOG = "/api/catalog";
  private static final String ASSIGNEES = "/api/catalog/assignees";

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

  @Autowired private TestRestTemplate http;
  @Autowired private DemoSeed seed;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private ServletWebServerApplicationContext server;

  @BeforeAll
  static void installDemoDataset(@Autowired JdbcTemplate jdbc, @Autowired DemoSeed seed) {
    assertThat(jdbc.queryForObject("SELECT count(*) FROM users", Integer.class)).isZero();
    assertThat(seed.load()).isTrue();
  }

  @Test
  void anonymousClientReceivesSessionCsrfWithoutCaching() {
    var response = http.getForEntity(CSRF, JsonNode.class);
    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
    String cookie = response.getHeaders().getFirst(HttpHeaders.SET_COOKIE);
    assertThat(cookie != null && cookie.contains("HttpOnly") && cookie.contains("SameSite=Lax"))
        .isTrue();
    assertThat(response.getBody()).isNotNull();
    assertThat(response.getBody().path("token").asText()).isNotBlank();
  }

  @ParameterizedTest
  @CsvSource({
    "requester, REQUESTER, OK, FORBIDDEN",
    "executor.it, EXECUTOR, FORBIDDEN, FORBIDDEN",
    "manager.it, SERVICE_MANAGER, FORBIDDEN, OK",
    "org.manager, ORG_MANAGER, FORBIDDEN, FORBIDDEN"
  })
  void everyRoleUsesTheSameLoginAndMayReadOnlyItsCatalog(
      String username, String role, HttpStatus catalogStatus, HttpStatus assigneesStatus) {
    Client client = signIn(username);
    var me = get(ME, client.cookie());
    assertThat(me.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(me.getHeaders().getCacheControl()).isEqualTo("no-store");
    assertThat(body(me).size()).isEqualTo(3);
    assertThat(body(me).path("id").asText()).matches("[0-9a-f-]{36}");
    assertThat(body(me).path("displayName").asText()).isNotBlank();
    assertThat(body(me).path("role").asText()).isEqualTo(role);
    assertRoleResult(get(CATALOG, client.cookie()), catalogStatus);
    assertRoleResult(get(ASSIGNEES, client.cookie()), assigneesStatus);
  }

  @Test
  void loginRotatesTheSessionAndCsrfAndLogoutInvalidatesTheSession() {
    Client anonymous = csrf(null);
    var loggedIn = post(LOGIN, anonymous, loginData("requester", DEMO_PASSWORD));
    assertThat(loggedIn.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(loggedIn.getHeaders().getCacheControl()).isEqualTo("no-store");
    assertThat(body(loggedIn).path("role").asText()).isEqualTo("REQUESTER");
    String authenticated = cookie(loggedIn);
    assertThat(authenticated.equals(anonymous.cookie())).isFalse();
    assertError(get(ME, anonymous.cookie()), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");

    assertError(
        post(LOGOUT, new Client(authenticated, anonymous.token()), null),
        HttpStatus.FORBIDDEN,
        "CSRF_INVALID");
    Client fresh = csrf(authenticated);
    assertError(
        post(LOGOUT, new Client(authenticated, null), null), HttpStatus.FORBIDDEN, "CSRF_INVALID");
    var loggedOut = post(LOGOUT, fresh, null);
    assertThat(loggedOut.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
    String deletion = loggedOut.getHeaders().getFirst(HttpHeaders.SET_COOKIE);
    assertThat(
            deletion != null
                && deletion.startsWith("JSESSIONID=")
                && deletion.contains("Max-Age=0"))
        .isTrue();
    assertError(get(ME, authenticated), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
    assertError(post(LOGOUT, fresh, null), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
  }

  @Test
  void deniesAnonymousCrossSessionAndInvalidLoginRequests() {
    for (String endpoint : new String[] {ME, CATALOG, ASSIGNEES}) {
      assertError(get(endpoint, null), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
    }
    Client one = csrf(null);
    Client two = csrf(null);
    var body = loginData("requester", DEMO_PASSWORD);
    assertError(
        post(LOGIN, new Client(one.cookie(), two.token()), body),
        HttpStatus.FORBIDDEN,
        "CSRF_INVALID");
    assertError(
        post(LOGIN, new Client(one.cookie(), null), body), HttpStatus.FORBIDDEN, "CSRF_INVALID");
    assertError(
        post(LOGIN, one, loginData("requester", "wrong")),
        HttpStatus.UNAUTHORIZED,
        "UNAUTHENTICATED");
    assertError(
        post(LOGIN, one, loginData("unknown", DEMO_PASSWORD)),
        HttpStatus.UNAUTHORIZED,
        "UNAUTHENTICATED");
    assertError(
        post(
            LOGIN,
            one,
            Map.of("username", "requester", "password", DEMO_PASSWORD, "role", "ORG_MANAGER")),
        HttpStatus.BAD_REQUEST,
        "BAD_REQUEST");
    assertError(get(ME, one.cookie()), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
  }

  @Test
  void expiredTomcatSessionIsRejectedOnTheNextRequest() throws Exception {
    Client client = signIn("requester");
    var tomcat = (TomcatWebServer) server.getWebServer();
    var context = (org.apache.catalina.Context) tomcat.getTomcat().getHost().findChild("");
    var session = context.getManager().findSession(client.cookie().split("=", 2)[1]);
    assertThat(session).isNotNull();
    assertThat(session.getMaxInactiveInterval()).isEqualTo(30 * 60);
    session.expire();
    assertError(get(ME, client.cookie()), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
  }

  @Test
  void requesterCatalogFiltersActiveMembershipAndServicesAtReadTime() {
    Client requester = signIn("requester");
    var catalog = body(get(CATALOG, requester.cookie()));
    assertThat(catalog.path("projects").findValuesAsText("name"))
        .containsExactlyInAnyOrder("Технический форум", "Обучение команд");
    assertThat(catalog.path("services").findValuesAsText("code"))
        .containsExactly("IT_SUPPORT", "TRANSPORT");
    var other = body(get(CATALOG, signIn("requester.other").cookie()));
    assertThat(other.path("projects").findValuesAsText("name"))
        .containsExactly("Логистический пилот");

    jdbc.update("UPDATE services SET active = false WHERE code = 'TRANSPORT'");
    try {
      assertThat(body(get(CATALOG, requester.cookie())).path("services").findValuesAsText("code"))
          .containsExactly("IT_SUPPORT");
    } finally {
      jdbc.update("UPDATE services SET active = true WHERE code = 'TRANSPORT'");
    }
  }

  @Test
  void assignmentCatalogRechecksTheManagersServiceAndEmployeeActivity() {
    Client manager = signIn("manager.it");
    assertThat(assigneeNames(manager)).containsExactly("Второй ИТ-исполнитель", "ИТ-исполнитель");
    assertThat(assigneeNames(signIn("manager.transport")))
        .containsExactly("Исполнитель транспорта");

    jdbc.update("UPDATE users SET active = false WHERE username = 'executor.it'");
    try {
      assertThat(assigneeNames(manager)).containsExactly("Второй ИТ-исполнитель");
      assertError(
          post(LOGIN, csrf(null), loginData("executor.it", DEMO_PASSWORD)),
          HttpStatus.UNAUTHORIZED,
          "UNAUTHENTICATED");
    } finally {
      jdbc.update("UPDATE users SET active = true WHERE username = 'executor.it'");
    }
    changeService("manager.it", "TRANSPORT");
    try {
      assertThat(assigneeNames(manager)).containsExactly("Исполнитель транспорта");
    } finally {
      changeService("manager.it", "IT_SUPPORT");
    }
  }

  @Test
  void rechecksRoleAndRevokesDisabledAccountsWithExistingCookies() {
    Client client = signIn("requester");
    jdbc.update("UPDATE users SET role = 'ORG_MANAGER' WHERE username = 'requester'");
    try {
      assertThat(body(get(ME, client.cookie())).path("role").asText()).isEqualTo("ORG_MANAGER");
      assertError(get(CATALOG, client.cookie()), HttpStatus.FORBIDDEN, "FORBIDDEN");
      jdbc.update("UPDATE users SET active = false WHERE username = 'requester'");
      assertError(get(ME, client.cookie()), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
    } finally {
      jdbc.update(
          "UPDATE users SET active = true, role = 'REQUESTER' WHERE username = 'requester'");
    }
    assertError(get(ME, client.cookie()), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
  }

  @Test
  void repeatSeedPreservesModifiedRowsAndDoesNotDuplicateAccounts() {
    jdbc.update("UPDATE users SET display_name = 'Проверка seed' WHERE username = 'requester'");
    try {
      assertThat(seed.load()).isFalse();
      assertThat(body(get(ME, signIn("requester").cookie())).path("displayName").asText())
          .isEqualTo("Проверка seed");
      assertThat(jdbc.queryForObject("SELECT count(*) FROM users", Integer.class)).isEqualTo(8);
    } finally {
      jdbc.update("UPDATE users SET display_name = 'Демо-заявитель' WHERE username = 'requester'");
    }
  }

  private void changeService(String manager, String service) {
    jdbc.update(
        """
        UPDATE service_members SET service_id = (SELECT id FROM services WHERE code = ?)
        WHERE user_id = (SELECT id FROM users WHERE username = ?)
        """,
        service,
        manager);
  }

  private List<String> assigneeNames(Client client) {
    var response = get(ASSIGNEES, client.cookie());
    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    return body(response).path("assignees").findValuesAsText("displayName");
  }

  private Client signIn(String username) {
    var response = post(LOGIN, csrf(null), loginData(username, DEMO_PASSWORD));
    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    return new Client(cookie(response), null);
  }

  private Client csrf(String cookie) {
    var response = get(CSRF, cookie);
    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    return new Client(
        cookie == null ? cookie(response) : cookie, body(response).path("token").asText());
  }

  private ResponseEntity<JsonNode> get(String path, String cookie) {
    return http.exchange(path, HttpMethod.GET, new HttpEntity<>(headers(cookie)), JsonNode.class);
  }

  private ResponseEntity<JsonNode> post(String path, Client client, Object body) {
    var headers = headers(client.cookie());
    if (client.token() != null) {
      headers.set("X-CSRF-Token", client.token());
    }
    if (body != null) {
      headers.setContentType(MediaType.APPLICATION_JSON);
    }
    return http.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers), JsonNode.class);
  }

  private static HttpHeaders headers(String cookie) {
    var headers = new HttpHeaders();
    if (cookie != null) {
      headers.set(HttpHeaders.COOKIE, cookie);
    }
    return headers;
  }

  private static Map<String, String> loginData(String username, String password) {
    return Map.of("username", username, "password", password);
  }

  private static String cookie(ResponseEntity<?> response) {
    var header = response.getHeaders().getFirst(HttpHeaders.SET_COOKIE);
    assertThat(header != null && header.startsWith("JSESSIONID=")).isTrue();
    return header.split(";", 2)[0];
  }

  private static JsonNode body(ResponseEntity<JsonNode> response) {
    assertThat(response.getBody()).isNotNull();
    return response.getBody();
  }

  private static void assertRoleResult(ResponseEntity<JsonNode> response, HttpStatus expected) {
    assertThat(response.getStatusCode()).isEqualTo(expected);
    if (expected == HttpStatus.FORBIDDEN) {
      assertError(response, expected, "FORBIDDEN");
    }
  }

  private static void assertError(
      ResponseEntity<JsonNode> response, HttpStatus status, String code) {
    assertThat(response.getStatusCode()).isEqualTo(status);
    assertThat(body(response).path("code").asText()).isEqualTo(code);
  }

  private record Client(String cookie, String token) {}
}

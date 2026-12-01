package com.servicerequests;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class FoundationIT {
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

  @Autowired private JdbcTemplate jdbc;
  @Autowired private TestRestTemplate http;

  @Test
  void startupAppliesTheVersionedMigrationToRealPostgresBeforeReadiness() {
    assertThat(
            jdbc.queryForObject(
                """
                SELECT success FROM service_requests.flyway_schema_history
                WHERE version = '1'
                """,
                Boolean.class))
        .isTrue();
    assertThat(jdbc.queryForObject("SELECT current_schema()", String.class))
        .isEqualTo("service_requests");

    for (String probe : new String[] {"liveness", "readiness"}) {
      var response = http.getForEntity("/actuator/health/" + probe, JsonNode.class);
      assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
      assertThat(response.getBody()).isNotNull();
      assertThat(response.getBody().path("status").asText()).isEqualTo("UP");
      assertThat(response.getBody().has("components")).isFalse();
    }
  }

  @Test
  void anonymousRequestsCannotReachApiOrDetailedHealthAndGetCorrelatedErrors() {
    for (String route : new String[] {"/api/me", "/actuator/health/readiness/db"}) {
      var response = http.getForEntity(route, JsonNode.class);
      assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
      assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
      assertThat(response.getHeaders().getFirst("X-Correlation-Id")).isNotBlank();
      assertThat(response.getBody()).isNotNull();
      assertThat(response.getBody().path("code").asText()).isEqualTo("UNAUTHENTICATED");
      assertThat(response.getBody().path("correlationId").asText())
          .isEqualTo(response.getHeaders().getFirst("X-Correlation-Id"));
    }
  }

  @Test
  void unsafeRequestsRequireCsrf() {
    var response = http.postForEntity("/api/auth/login", null, JsonNode.class);
    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    assertThat(response.getBody()).isNotNull();
    assertThat(response.getBody().path("code").asText()).isEqualTo("CSRF_INVALID");
  }

  @Test
  void defaultProfileUsesSecureSessionCookiesAndDoesNotInstallDemoAccounts() {
    var response = http.getForEntity("/api/auth/csrf", JsonNode.class);
    String cookie = response.getHeaders().getFirst(HttpHeaders.SET_COOKIE);
    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(
            cookie != null
                && cookie.contains("Secure")
                && cookie.contains("HttpOnly")
                && cookie.contains("SameSite=Lax"))
        .isTrue();
    assertThat(jdbc.queryForObject("SELECT count(*) FROM users", Integer.class)).isZero();
  }
}

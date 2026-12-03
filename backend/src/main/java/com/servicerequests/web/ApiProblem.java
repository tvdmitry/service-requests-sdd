package com.servicerequests.web;

import java.io.Serial;
import java.util.Map;
import org.springframework.http.HttpStatus;

public final class ApiProblem extends RuntimeException {
  @Serial private static final long serialVersionUID = 1L;
  private final HttpStatus status;
  private final String code;
  private final transient Map<String, String> fields;

  private ApiProblem(HttpStatus status, String code, String message, Map<String, String> fields) {
    super(message);
    this.status = status;
    this.code = code;
    this.fields = fields;
  }

  public static ApiProblem badRequest() {
    return new ApiProblem(
        HttpStatus.BAD_REQUEST, "BAD_REQUEST", "Не удалось обработать запрос.", null);
  }

  public static ApiProblem notFound() {
    return new ApiProblem(HttpStatus.NOT_FOUND, "NOT_FOUND", "Ресурс не найден.", null);
  }

  public static ApiProblem idempotencyConflict() {
    return new ApiProblem(
        HttpStatus.CONFLICT,
        "IDEMPOTENCY_CONFLICT",
        "Ключ отправки уже связан с другим запросом.",
        null);
  }

  public static ApiProblem staleVersion() {
    return new ApiProblem(HttpStatus.CONFLICT, "STALE_VERSION", "Заявка была изменена.", null);
  }

  public static ApiProblem notAllowedState() {
    return new ApiProblem(
        HttpStatus.CONFLICT,
        "NOT_ALLOWED_STATE",
        "Действие недоступно в текущем состоянии заявки.",
        null);
  }

  public static ApiProblem staleTarget() {
    return new ApiProblem(
        HttpStatus.CONFLICT,
        "STALE_TARGET",
        "Выбранная ревизия результата уже не актуальна.",
        null);
  }

  public static ApiProblem staleProposal() {
    return new ApiProblem(
        HttpStatus.CONFLICT, "STALE_TARGET", "Выбранное предложение срока уже не актуально.", null);
  }

  public static ApiProblem proposalExpired() {
    return new ApiProblem(
        HttpStatus.CONFLICT, "PROPOSAL_EXPIRED", "Предложение срока истекло.", null);
  }

  public static ApiProblem clockRollback() {
    return new ApiProblem(
        HttpStatus.SERVICE_UNAVAILABLE,
        "CLOCK_ROLLBACK",
        "Операция временно недоступна. Повторите отправку позже.",
        null);
  }

  public static ApiProblem validation(Map<String, String> fields) {
    return new ApiProblem(
        HttpStatus.UNPROCESSABLE_ENTITY,
        "VALIDATION_FAILED",
        "Проверьте значения полей.",
        Map.copyOf(fields));
  }

  public static ApiProblem validation(String field, String message) {
    return validation(Map.of(field, message));
  }

  HttpStatus status() {
    return status;
  }

  ApiError body(String correlationId) {
    return new ApiError(code, getMessage(), fields, correlationId);
  }
}

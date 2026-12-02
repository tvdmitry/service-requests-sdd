package com.servicerequests.web;

import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

@RestControllerAdvice
class ApiExceptionHandler extends ResponseEntityExceptionHandler {
  private static final Logger LOG = LoggerFactory.getLogger(ApiExceptionHandler.class);

  @Override
  protected ResponseEntity<Object> handleMethodArgumentNotValid(
      MethodArgumentNotValidException exception,
      HttpHeaders headers,
      HttpStatusCode status,
      WebRequest request) {
    Map<String, String> fields = new LinkedHashMap<>();
    for (FieldError field : exception.getBindingResult().getFieldErrors()) {
      String message =
          switch (String.valueOf(field.getCode())) {
            case "NotBlank", "NotEmpty", "NotNull" -> "Поле обязательно.";
            case "Size", "Min", "Max" -> "Значение вне допустимого диапазона.";
            default -> "Недопустимое значение.";
          };
      fields.putIfAbsent(field.getField(), message);
    }
    ApiError error =
        new ApiError(
            "VALIDATION_FAILED",
            "Проверьте значения полей.",
            fields.isEmpty() ? null : fields,
            correlationId(request));
    return super.handleExceptionInternal(
        exception, error, headers, HttpStatus.UNPROCESSABLE_ENTITY, request);
  }

  @Override
  protected ResponseEntity<Object> handleExceptionInternal(
      Exception exception,
      Object body,
      HttpHeaders headers,
      HttpStatusCode status,
      WebRequest request) {
    String id = correlationId(request);
    ApiError error;
    if (status.is5xxServerError()) {
      error = internalError(exception, id);
    } else if (status.value() == HttpStatus.NOT_FOUND.value()) {
      error = new ApiError("NOT_FOUND", "Ресурс не найден.", null, id);
    } else {
      error = new ApiError("BAD_REQUEST", "Не удалось обработать запрос.", null, id);
    }
    return super.handleExceptionInternal(exception, error, headers, status, request);
  }

  @ExceptionHandler(ApiProblem.class)
  ResponseEntity<ApiError> problem(ApiProblem problem, HttpServletRequest request) {
    return ResponseEntity.status(problem.status())
        .body(problem.body(CorrelationIdFilter.id(request)));
  }

  @ExceptionHandler(Exception.class)
  ResponseEntity<ApiError> unexpected(Exception exception, HttpServletRequest request)
      throws Exception {
    if (exception instanceof AccessDeniedException
        || exception instanceof AuthenticationException) {
      throw exception;
    }
    return ResponseEntity.internalServerError()
        .body(internalError(exception, CorrelationIdFilter.id(request)));
  }

  private static ApiError internalError(Exception exception, String id) {
    LOG.atError()
        .addKeyValue("exceptionType", exception.getClass().getName())
        .log("Unexpected application error");
    return new ApiError("INTERNAL_ERROR", "Внутренняя ошибка сервера.", null, id);
  }

  private static String correlationId(WebRequest request) {
    return CorrelationIdFilter.id(((ServletWebRequest) request).getRequest());
  }
}

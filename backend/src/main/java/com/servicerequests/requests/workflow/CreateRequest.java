package com.servicerequests.requests.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.servicerequests.web.ApiProblem;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

record CreateRequest(
    UUID projectId,
    String serviceCode,
    String description,
    Instant requestedDueAt,
    Details details) {
  static final Set<String> SERVICES = Set.of("IT_SUPPORT", "TRANSPORT");
  private static final Set<String> FIELDS =
      Set.of("projectId", "serviceCode", "description", "requestedDueAt", "details");
  private static final Pattern UUID_FORMAT =
      Pattern.compile("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");
  private static final Pattern UTC_FORMAT =
      Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}\\.[0-9]{3}Z");
  private static final DateTimeFormatter TIMESTAMP =
      new DateTimeFormatterBuilder().appendInstant(3).toFormatter();
  private static final Pattern OUTER_WHITESPACE =
      Pattern.compile("^\\s+|\\s+$", Pattern.UNICODE_CHARACTER_CLASS);

  static CreateRequest parse(JsonNode root) {
    if (!root.isObject()) {
      throw ApiProblem.validation("body", "Ожидается объект заявки.");
    }
    var errors = new LinkedHashMap<String, String>();
    var fields = new Fields(root, "", errors);
    fields.closed(FIELDS);
    String projectValue = root.path("projectId").textValue();
    UUID project = null;
    if (projectValue == null || projectValue.isEmpty()) {
      fields.error("projectId", "Выберите проект.");
    } else {
      project = parseId(projectValue);
    }
    String service = fields.choice("serviceCode", SERVICES);
    String description = fields.text("description", 2000);
    Instant due = fields.date("requestedDueAt");
    JsonNode input = root.path("details");
    Details details = null;
    if (!input.isObject()) {
      errors.put("details", "Укажите реквизиты услуги.");
    } else if (service != null) {
      var serviceFields = new Fields(input, "details.", errors);
      details =
          switch (service) {
            case "IT_SUPPORT" -> parseIt(serviceFields);
            case "TRANSPORT" -> parseTransport(serviceFields, due);
            default -> throw new IllegalStateException("Unknown service");
          };
    }
    if (!errors.isEmpty()) {
      throw ApiProblem.validation(errors);
    }
    return new CreateRequest(project, service, description, due, details);
  }

  private static ItDetails parseIt(Fields fields) {
    fields.closed(Set.of("issueType", "locationOrSystem", "impact"));
    return new ItDetails(
        fields.choice("issueType", Set.of("HARDWARE", "SOFTWARE", "ACCESS")),
        fields.text("locationOrSystem", 200),
        fields.text("impact", 500));
  }

  private static TransportDetails parseTransport(Fields fields, Instant due) {
    fields.closed(Set.of("pickup", "destination", "tripAt", "passengerCount"));
    String pickup = fields.text("pickup", 200);
    String destination = fields.text("destination", 200);
    if (pickup != null && pickup.equalsIgnoreCase(destination)) {
      fields.error("destination", "Адреса отправления и назначения должны различаться.");
    }
    Instant trip = fields.date("tripAt");
    if (due != null && trip != null && trip.isBefore(due)) {
      fields.error("tripAt", "Поездка должна начаться в срок готовности или позже.");
    }
    var passengers = fields.input().path("passengerCount");
    if (!passengers.isIntegralNumber()
        || !passengers.canConvertToInt()
        || passengers.intValue() < 1
        || passengers.intValue() > 50) {
      fields.error("passengerCount", "Укажите целое число от 1 до 50.");
    }
    return new TransportDetails(
        pickup, destination, trip == null ? null : timestamp(trip), passengers.asInt());
  }

  void checkTime(Instant now) {
    if (!requestedDueAt.isAfter(now)) {
      throw ApiProblem.validation("requestedDueAt", "Укажите будущий срок готовности.");
    }
  }

  static UUID parseId(String input) {
    if (!UUID_FORMAT.matcher(input).matches()) {
      throw ApiProblem.badRequest();
    }
    return UUID.fromString(input);
  }

  static String timestamp(Instant instant) {
    return TIMESTAMP.format(instant);
  }

  sealed interface Details permits ItDetails, TransportDetails {}

  record ItDetails(String issueType, String locationOrSystem, String impact) implements Details {}

  record TransportDetails(String pickup, String destination, String tripAt, int passengerCount)
      implements Details {}

  record Fields(JsonNode input, String prefix, Map<String, String> errors) {
    void closed(Set<String> allowed) {
      input
          .fieldNames()
          .forEachRemaining(
              name -> {
                if (!allowed.contains(name)) {
                  error(name, "Неизвестное поле.");
                }
              });
    }

    void error(String field, String message) {
      errors.put(prefix + field, message);
    }

    UUID id(String field, String missing) {
      String value = input.path(field).textValue();
      if (value == null || value.isEmpty()) {
        error(field, missing);
        return null;
      }
      return parseId(value);
    }

    int version() {
      var value = input.path("expectedVersion");
      if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < 1) {
        error("expectedVersion", "Укажите положительную целую версию.");
      }
      return value.intValue();
    }

    String text(String field, int limit) {
      JsonNode value = input.path(field);
      if (!value.isTextual()) {
        error(field, "Введите текст.");
        return null;
      }
      String text = OUTER_WHITESPACE.matcher(value.textValue()).replaceAll("");
      if (text.isEmpty() || text.codePointCount(0, text.length()) > limit) {
        error(field, "Введите от 1 до " + limit + " символов.");
        return null;
      }
      if (text.codePoints()
          .anyMatch(
              point ->
                  point == 0
                      || point >= Character.MIN_SURROGATE && point <= Character.MAX_SURROGATE)) {
        error(field, "Текст содержит недопустимый символ.");
        return null;
      }
      return text;
    }

    String choice(String field, Set<String> allowed) {
      String value = input.path(field).textValue();
      if (value == null || !allowed.contains(value)) {
        error(field, "Выберите допустимое значение.");
        return null;
      }
      return value;
    }

    Instant date(String field) {
      String text = input.path(field).textValue();
      if (text != null && UTC_FORMAT.matcher(text).matches() && !text.startsWith("0000")) {
        try {
          Instant value = Instant.parse(text);
          if (timestamp(value).equals(text)) {
            return value;
          }
        } catch (DateTimeParseException ignored) {
          // A syntactically valid string may still have an invalid calendar date.
        }
      }
      error(field, "Укажите действительную дату и время в UTC с миллисекундами.");
      return null;
    }
  }
}

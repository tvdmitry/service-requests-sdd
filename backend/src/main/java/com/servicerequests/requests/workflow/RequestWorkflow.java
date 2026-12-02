package com.servicerequests.requests.workflow;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.servicerequests.auth.access.Account;
import com.servicerequests.web.ApiProblem;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
class RequestWorkflow {
  private final RequestStore store;
  private final Clock clock;
  private final ObjectMapper json;
  private final ObjectWriter canonical;

  RequestWorkflow(RequestStore store, Clock clock, ObjectMapper json) {
    this.store = store;
    this.clock = clock;
    this.json = json;
    this.canonical = json.writer().with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public RequestViews.Mutation create(
      Account actor, UUID key, CreateRequest input, UUID correlationId) {
    Object details = json.convertValue(input.details(), Object.class);
    String fingerprint =
        fingerprint(
            serialize(
                Map.of(
                    "projectId",
                    input.projectId().toString(),
                    "serviceCode",
                    input.serviceCode(),
                    "description",
                    input.description(),
                    "requestedDueAt",
                    CreateRequest.timestamp(input.requestedDueAt()),
                    "details",
                    details)));
    var receipt = new RequestStore.Receipt(UUID.randomUUID(), UUID.randomUUID(), fingerprint);
    if (!store.reserve(actor, key, receipt)) {
      var committed = store.receipt(actor, key);
      var request = store.detail(actor, committed.requestId(), true);
      if (!store.visibleEvent(committed)) throw ApiProblem.notFound();
      if (!fingerprint.equals(committed.fingerprint())) throw ApiProblem.idempotencyConflict();
      return mutation(committed, actor, request, now(), true);
    }

    var service = store.route(actor, input);
    var asOf = now();
    input.checkTime(asOf);
    store.insert(actor, input, receipt, service, asOf, serialize(details), correlationId);
    return mutation(receipt, actor, store.detail(actor, receipt.requestId(), false), asOf, false);
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public RequestViews.Page<RequestViews.Row> list(Account actor, RequestQuery query) {
    return store.list(actor, query, now());
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public RequestViews.Detail detail(Account actor, UUID id) {
    var snapshot = store.detail(actor, id, false);
    return snapshot.detail(actor, now(), read(snapshot.detailsJson()));
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public RequestViews.Page<RequestViews.Event> history(Account actor, UUID id, RequestQuery query) {
    store.detail(actor, id, false);
    return store.history(id, query);
  }

  private RequestViews.Mutation mutation(
      RequestStore.Receipt receipt,
      Account actor,
      RequestViews.Snapshot request,
      Instant asOf,
      boolean replay) {
    return new RequestViews.Mutation(
        receipt.requestId(),
        receipt.eventId(),
        null,
        replay,
        request.detail(actor, asOf, read(request.detailsJson())));
  }

  private Instant now() {
    return clock.instant().truncatedTo(ChronoUnit.MILLIS);
  }

  private String serialize(Object value) {
    try {
      return canonical.writeValueAsString(value);
    } catch (JsonProcessingException failure) {
      throw new IllegalStateException("Could not encode the validated request", failure);
    }
  }

  private JsonNode read(String value) {
    try {
      return json.readTree(value);
    } catch (JsonProcessingException failure) {
      throw new IllegalStateException("Could not decode stored request details", failure);
    }
  }

  private static String fingerprint(String input) {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      return HexFormat.of().formatHex(digest.digest(input.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException failure) {
      throw new IllegalStateException("SHA-256 unavailable", failure);
    }
  }
}

package com.servicerequests.requests.workflow;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.servicerequests.auth.access.Account;
import com.servicerequests.web.ApiProblem;
import com.servicerequests.web.CorrelationIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/requests")
class RequestController {
  private static final int CREATE_BODY_LIMIT = 65_536;

  private final RequestWorkflow workflow;
  private final ObjectReader input;

  RequestController(RequestWorkflow workflow, ObjectMapper json) {
    this.workflow = workflow;
    input =
        json.readerFor(JsonNode.class)
            .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
  }

  @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<RequestViews.Mutation> create(
      @AuthenticationPrincipal Account actor,
      @RequestHeader("Idempotency-Key") String key,
      @RequestHeader(name = "X-Expected-Account", required = false) String expectedAccount,
      @RequestHeader(HttpHeaders.CONTENT_TYPE) MediaType contentType,
      HttpServletRequest request) {
    byte[] body = readCreateBody(request);
    UUID uuid = submissionKey(actor, key, expectedAccount);
    var result =
        workflow.create(
            actor,
            uuid,
            CreateRequest.parse(readBody(contentType, body)),
            UUID.fromString(CorrelationIdFilter.id(request)));
    var response =
        result.replayed()
            ? ResponseEntity.ok()
            : ResponseEntity.created(URI.create("/api/requests/" + result.requestId()));
    return response.cacheControl(CacheControl.noStore()).body(result);
  }

  @PostMapping(
      path = "/{id}/actions/{action:assign|reassign}",
      consumes = MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<RequestViews.Mutation> assignment(
      @AuthenticationPrincipal Account actor,
      @PathVariable String id,
      @PathVariable String action,
      @RequestHeader("Idempotency-Key") String key,
      @RequestHeader(name = "X-Expected-Account", required = false) String expectedAccount,
      @RequestHeader(HttpHeaders.CONTENT_TYPE) MediaType contentType,
      @RequestBody byte[] body,
      HttpServletRequest request) {
    UUID uuid = submissionKey(actor, key, expectedAccount);
    return noStore(
        workflow.assignment(
            actor,
            CreateRequest.parseId(id),
            RequestAssignment.Action.fromPath(action),
            uuid,
            RequestAssignment.parse(readBody(contentType, body)),
            UUID.fromString(CorrelationIdFilter.id(request))));
  }

  @PostMapping(
      path = "/{id}/actions/{action:ask|answer|submit_result|accept|return|refuse}",
      consumes = MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<RequestViews.Mutation> transition(
      @AuthenticationPrincipal Account actor,
      @PathVariable String id,
      @PathVariable String action,
      @RequestHeader("Idempotency-Key") String key,
      @RequestHeader(name = "X-Expected-Account", required = false) String expectedAccount,
      @RequestHeader(HttpHeaders.CONTENT_TYPE) MediaType contentType,
      @RequestBody byte[] body,
      HttpServletRequest request) {
    UUID uuid = submissionKey(actor, key, expectedAccount);
    var command = RequestTransition.Action.fromPath(action);
    return noStore(
        workflow.transition(
            actor,
            CreateRequest.parseId(id),
            command,
            uuid,
            RequestTransition.parse(command, readBody(contentType, body)),
            UUID.fromString(CorrelationIdFilter.id(request))));
  }

  @PostMapping(
      path = "/{id}/actions/{action:confirm_requested_due|propose_due|approve_due|reject_due}",
      consumes = MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<RequestViews.Mutation> deadline(
      @AuthenticationPrincipal Account actor,
      @PathVariable String id,
      @PathVariable String action,
      @RequestHeader("Idempotency-Key") String key,
      @RequestHeader(name = "X-Expected-Account", required = false) String expectedAccount,
      @RequestHeader(HttpHeaders.CONTENT_TYPE) MediaType contentType,
      @RequestBody byte[] body,
      HttpServletRequest request) {
    UUID uuid = submissionKey(actor, key, expectedAccount);
    var command = RequestDeadline.Action.fromPath(action);
    return noStore(
        workflow.deadline(
            actor,
            CreateRequest.parseId(id),
            command,
            uuid,
            RequestDeadline.parse(command, readBody(contentType, body)),
            UUID.fromString(CorrelationIdFilter.id(request))));
  }

  @PostMapping(path = "/{id}/comments", consumes = MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<RequestViews.Mutation> comment(
      @AuthenticationPrincipal Account actor,
      @PathVariable String id,
      @RequestHeader("Idempotency-Key") String key,
      @RequestHeader(name = "X-Expected-Account", required = false) String expectedAccount,
      @RequestHeader(HttpHeaders.CONTENT_TYPE) MediaType contentType,
      @RequestBody byte[] body,
      HttpServletRequest request) {
    UUID uuid = submissionKey(actor, key, expectedAccount);
    var result =
        workflow.comment(
            actor,
            CreateRequest.parseId(id),
            uuid,
            RequestComment.parse(readBody(contentType, body)),
            UUID.fromString(CorrelationIdFilter.id(request)));
    return ResponseEntity.status(result.replayed() ? HttpStatus.OK : HttpStatus.CREATED)
        .cacheControl(CacheControl.noStore())
        .body(result);
  }

  @GetMapping
  ResponseEntity<RequestViews.Page<RequestViews.Row>> list(
      @AuthenticationPrincipal Account actor, @RequestParam MultiValueMap<String, String> query) {
    return noStore(workflow.list(actor, RequestQuery.list(query)));
  }

  @GetMapping("/{id}")
  ResponseEntity<RequestViews.Detail> detail(
      @AuthenticationPrincipal Account actor, @PathVariable String id) {
    return noStore(workflow.detail(actor, CreateRequest.parseId(id)));
  }

  @GetMapping("/{id}/history")
  ResponseEntity<RequestViews.Page<RequestViews.Event>> history(
      @AuthenticationPrincipal Account actor,
      @PathVariable String id,
      @RequestParam MultiValueMap<String, String> query) {
    return noStore(workflow.history(actor, CreateRequest.parseId(id), RequestQuery.history(query)));
  }

  private static byte[] readCreateBody(HttpServletRequest request) {
    if (request.getContentLengthLong() > CREATE_BODY_LIMIT) throw ApiProblem.badRequest();
    try {
      // Read one extra byte to detect overflow even without Content-Length.
      byte[] body = request.getInputStream().readNBytes(CREATE_BODY_LIMIT + 1);
      if (body.length == 0 || body.length > CREATE_BODY_LIMIT) throw ApiProblem.badRequest();
      return body;
    } catch (IOException failure) {
      throw ApiProblem.badRequest();
    }
  }

  private JsonNode readBody(MediaType contentType, byte[] body) {
    var charset = contentType.getCharset();
    if (charset != null && !UTF_8.equals(charset)) throw ApiProblem.badRequest();
    try {
      String json = UTF_8.newDecoder().decode(ByteBuffer.wrap(body)).toString();
      return input.readValue(json.startsWith("\ufeff") ? json.substring(1) : json);
    } catch (IOException failure) {
      throw ApiProblem.badRequest();
    }
  }

  private static UUID submissionKey(Account actor, String key, String expectedAccount) {
    if (expectedAccount != null && !actor.id().toString().equals(expectedAccount)) {
      throw new AccessDeniedException("The session account changed before submission");
    }
    UUID uuid = CreateRequest.parseId(key);
    if (uuid.version() != 4 || uuid.variant() != 2) throw ApiProblem.badRequest();
    return uuid;
  }

  private static <T> ResponseEntity<T> noStore(T value) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value);
  }
}

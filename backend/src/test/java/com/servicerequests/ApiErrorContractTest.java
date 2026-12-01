package com.servicerequests;

import static org.hamcrest.Matchers.matchesPattern;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Profile;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@WebMvcTest(ApiErrorContractTest.ContractFixture.class)
@Import(ApiErrorContractTest.ContractFixture.class)
@ActiveProfiles("error-contract-test")
@WithMockUser
class ApiErrorContractTest {
  private static final String UUID = "[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}";

  @Autowired private MockMvc http;

  @Test
  void malformedJsonReturnsAReadableBadRequest() throws Exception {
    http.perform(
            post("/api/contract-test")
                .with(csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{"))
        .andExpect(status().isBadRequest())
        .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
        .andExpect(jsonPath("$.code").value("BAD_REQUEST"))
        .andExpect(jsonPath("$.correlationId").value(matchesPattern(UUID)))
        .andExpect(jsonPath("$.fieldErrors").doesNotExist());
  }

  @Test
  void semanticValidationReturnsSafeMessagesByField() throws Exception {
    http.perform(
            post("/api/contract-test")
                .with(csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\" \"}"))
        .andExpect(status().isUnprocessableEntity())
        .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
        .andExpect(jsonPath("$.fieldErrors.name").isNotEmpty())
        .andExpect(jsonPath("$.correlationId").value(matchesPattern(UUID)));
  }

  @Test
  void unexpectedFailureHidesExceptionDetails() throws Exception {
    http.perform(
            post("/api/contract-test")
                .with(csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"sensitive fixture text\"}"))
        .andExpect(status().isInternalServerError())
        .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
        .andExpect(jsonPath("$.message").value("Внутренняя ошибка сервера."))
        .andExpect(jsonPath("$.correlationId").value(matchesPattern(UUID)));
  }

  @Profile("error-contract-test")
  @RestController
  static class ContractFixture {
    @PostMapping("/api/contract-test")
    void submit(@Valid @RequestBody Input input) {
      throw new IllegalStateException(input.name());
    }

    record Input(@NotBlank String name) {}
  }
}

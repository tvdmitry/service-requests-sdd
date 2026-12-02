package com.servicerequests.auth.access;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.servicerequests.web.ApiError;
import com.servicerequests.web.CorrelationIdFilter;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.SecurityContextHolderFilter;
import org.springframework.security.web.csrf.CsrfException;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.CsrfTokenRequestHandler;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.security.web.csrf.XorCsrfTokenRequestAttributeHandler;
import org.springframework.web.filter.OncePerRequestFilter;

@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication
class SecurityConfiguration {
  private static final Logger LOG = LoggerFactory.getLogger(SecurityConfiguration.class);
  private static final String LOGIN = "/api/auth/login";
  private static final String[] PUBLIC_READS = {
    "/",
    "/index.html",
    "/requests",
    "/requests/{page}",
    "/reports/overview",
    "/assets/**",
    "/actuator/health/liveness",
    "/actuator/health/readiness",
    "/api/auth/csrf"
  };

  @Bean
  HttpSessionCsrfTokenRepository csrfTokens() {
    var tokens = new HttpSessionCsrfTokenRepository();
    tokens.setHeaderName("X-CSRF-Token");
    return tokens;
  }

  @Bean
  SecurityFilterChain securityFilters(
      HttpSecurity http,
      ObjectMapper json,
      HttpSessionCsrfTokenRepository tokens,
      Accounts accounts)
      throws Exception {
    return http.authorizeHttpRequests(
            access ->
                access
                    .dispatcherTypeMatchers(DispatcherType.ERROR)
                    .permitAll()
                    .requestMatchers(HttpMethod.GET, PUBLIC_READS)
                    .permitAll()
                    .requestMatchers(HttpMethod.HEAD, PUBLIC_READS)
                    .permitAll()
                    .requestMatchers(HttpMethod.POST, LOGIN)
                    .permitAll()
                    .requestMatchers(HttpMethod.POST, "/api/auth/logout")
                    .authenticated()
                    .requestMatchers(HttpMethod.GET, "/api/me")
                    .authenticated()
                    .requestMatchers(HttpMethod.GET, "/api/catalog")
                    .hasRole(Account.Role.REQUESTER.name())
                    .requestMatchers(HttpMethod.GET, "/api/catalog/assignees")
                    .hasRole(Account.Role.SERVICE_MANAGER.name())
                    .requestMatchers(HttpMethod.GET, "/api/reports/overview")
                    .hasRole(Account.Role.ORG_MANAGER.name())
                    .requestMatchers(HttpMethod.POST, "/api/requests")
                    .hasRole(Account.Role.REQUESTER.name())
                    .requestMatchers(
                        HttpMethod.POST,
                        "/api/requests/{id}/actions/assign",
                        "/api/requests/{id}/actions/reassign",
                        "/api/requests/{id}/actions/ask",
                        "/api/requests/{id}/actions/answer",
                        "/api/requests/{id}/actions/submit_result",
                        "/api/requests/{id}/actions/accept",
                        "/api/requests/{id}/actions/return",
                        "/api/requests/{id}/actions/refuse",
                        "/api/requests/{id}/actions/confirm_requested_due",
                        "/api/requests/{id}/actions/propose_due",
                        "/api/requests/{id}/actions/approve_due",
                        "/api/requests/{id}/actions/reject_due",
                        "/api/requests/{id}/comments")
                    .authenticated()
                    .requestMatchers(
                        HttpMethod.GET,
                        "/api/requests",
                        "/api/requests/{id}",
                        "/api/requests/{id}/history")
                    .authenticated()
                    .anyRequest()
                    .denyAll())
        .addFilterAfter(new CurrentAccountFilter(accounts, json), SecurityContextHolderFilter.class)
        .requestCache(AbstractHttpConfigurer::disable)
        .logout(AbstractHttpConfigurer::disable)
        .csrf(
            csrf ->
                csrf.csrfTokenRepository(tokens)
                    .csrfTokenRequestHandler(headerOnlyCsrf())
                    .requireCsrfProtectionMatcher(
                        request ->
                            CsrfFilter.DEFAULT_CSRF_MATCHER.matches(request)
                                && (LOGIN.equals(request.getServletPath())
                                    || SecurityContextHolder.getContext().getAuthentication()
                                        != null)))
        .exceptionHandling(
            errors ->
                errors
                    .authenticationEntryPoint(
                        (request, response, failure) ->
                            writeError(
                                request,
                                response,
                                json,
                                HttpStatus.UNAUTHORIZED,
                                "UNAUTHENTICATED",
                                "Требуется вход."))
                    .accessDeniedHandler(
                        (request, response, failure) -> {
                          boolean csrfFailure = failure instanceof CsrfException;
                          writeError(
                              request,
                              response,
                              json,
                              HttpStatus.FORBIDDEN,
                              csrfFailure ? "CSRF_INVALID" : "FORBIDDEN",
                              csrfFailure ? "Недействительный CSRF-токен." : "Доступ запрещён.");
                        }))
        .build();
  }

  private static CsrfTokenRequestHandler headerOnlyCsrf() {
    var maskedTokens = new XorCsrfTokenRequestAttributeHandler();
    return new CsrfTokenRequestHandler() {
      @Override
      public void handle(
          HttpServletRequest request, HttpServletResponse response, Supplier<CsrfToken> token) {
        maskedTokens.handle(request, response, token);
      }

      @Override
      public String resolveCsrfTokenValue(HttpServletRequest request, CsrfToken token) {
        return request.getHeader(token.getHeaderName()) == null
            ? null
            : maskedTokens.resolveCsrfTokenValue(request, token);
      }
    };
  }

  private static final class CurrentAccountFilter extends OncePerRequestFilter {
    private final Accounts accounts;
    private final ObjectMapper json;

    private CurrentAccountFilter(Accounts accounts, ObjectMapper json) {
      this.accounts = accounts;
      this.json = json;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
      return !request.getServletPath().startsWith("/api/");
    }

    @Override
    protected void doFilterInternal(
        HttpServletRequest request, HttpServletResponse response, FilterChain chain)
        throws ServletException, IOException {
      var session = request.getSession(false);
      if (session != null
          && session.getAttribute(SessionController.ACCOUNT_ID) instanceof UUID id) {
        try {
          var current = accounts.current(id);
          if (current.isPresent()) {
            Account account = current.get();
            var context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(
                    account, null, List.of(new SimpleGrantedAuthority("ROLE_" + account.role()))));
            SecurityContextHolder.setContext(context);
          } else {
            session.invalidate();
          }
        } catch (DataAccessException failure) {
          LOG.atError()
              .addKeyValue("exceptionType", failure.getClass().getName())
              .log("Could not read the current account");
          writeError(
              request,
              response,
              json,
              HttpStatus.INTERNAL_SERVER_ERROR,
              "INTERNAL_ERROR",
              "Внутренняя ошибка сервера.");
          return;
        }
      }
      chain.doFilter(request, response);
    }
  }

  private static void writeError(
      HttpServletRequest request,
      HttpServletResponse response,
      ObjectMapper json,
      HttpStatus status,
      String code,
      String message)
      throws IOException {
    response.setStatus(status.value());
    response.setContentType(MediaType.APPLICATION_JSON_VALUE);
    response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
    json.writeValue(
        response.getOutputStream(),
        new ApiError(code, message, null, CorrelationIdFilter.id(request)));
  }
}

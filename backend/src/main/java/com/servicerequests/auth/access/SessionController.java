package com.servicerequests.auth.access;

import com.servicerequests.web.ApiError;
import com.servicerequests.web.CorrelationIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnWebApplication
class SessionController {
  static final String ACCOUNT_ID = SessionController.class.getName() + ".accountId";

  private final Accounts accounts;
  private final HttpSessionCsrfTokenRepository csrfTokens;

  SessionController(Accounts accounts, HttpSessionCsrfTokenRepository csrfTokens) {
    this.accounts = accounts;
    this.csrfTokens = csrfTokens;
  }

  @GetMapping("/api/auth/csrf")
  ResponseEntity<Map<String, String>> csrf(CsrfToken token) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(Map.of("token", token.getToken()));
  }

  @PostMapping("/api/auth/login")
  ResponseEntity<?> login(
      @Valid @RequestBody Login input, HttpServletRequest request, HttpServletResponse response) {
    var account = accounts.authenticate(input.username(), input.password());
    if (account.isEmpty()) {
      return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
          .cacheControl(CacheControl.noStore())
          .body(
              new ApiError(
                  "UNAUTHENTICATED",
                  "Неверный логин или пароль.",
                  null,
                  CorrelationIdFilter.id(request)));
    }

    request.changeSessionId();
    request.getSession(false).setAttribute(ACCOUNT_ID, account.get().id());
    csrfTokens.saveToken(null, request, response);
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Me.from(account.get()));
  }

  @PostMapping("/api/auth/logout")
  ResponseEntity<Void> logout(HttpServletRequest request) {
    request.getSession(false).invalidate();
    var config = request.getServletContext().getSessionCookieConfig();
    String path = config.getPath() != null ? config.getPath() : request.getContextPath();
    var expiredCookie =
        ResponseCookie.from(config.getName() == null ? "JSESSIONID" : config.getName(), "")
            .path(path.isEmpty() ? "/" : path)
            .httpOnly(true)
            .sameSite("Lax")
            .secure(config.isSecure() || request.isSecure())
            .maxAge(Duration.ZERO)
            .build();
    return ResponseEntity.noContent()
        .cacheControl(CacheControl.noStore())
        .header(HttpHeaders.SET_COOKIE, expiredCookie.toString())
        .build();
  }

  @GetMapping("/api/me")
  ResponseEntity<Me> me(@AuthenticationPrincipal Account account) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Me.from(account));
  }

  record Login(
      @NotBlank @Size(max = 100) String username, @NotBlank @Size(max = 72) String password) {}

  record Me(UUID id, String displayName, Account.Role role) {
    static Me from(Account account) {
      return new Me(account.id(), account.displayName(), account.role());
    }
  }
}

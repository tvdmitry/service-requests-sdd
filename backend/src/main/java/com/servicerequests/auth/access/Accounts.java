package com.servicerequests.auth.access;

import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Repository;

@Repository
public class Accounts {
  private static final String ACTIVE_ACCOUNTS =
      """
      SELECT u.id, u.display_name, u.role, u.password_hash,
          CASE WHEN s.active THEN s.id END AS service_id
      FROM users u
      LEFT JOIN service_members m ON m.user_id = u.id
      LEFT JOIN services s ON s.id = m.service_id
      WHERE u.active
      """;

  private final JdbcClient jdbc;
  private final BCryptPasswordEncoder passwords = new BCryptPasswordEncoder();
  private final String dummyHash = passwords.encode(UUID.randomUUID().toString());

  Accounts(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  public Optional<Account> current(UUID id) {
    return jdbc.sql(ACTIVE_ACCOUNTS + "AND u.id = :id")
        .param("id", id)
        .query((row, index) -> account(row))
        .optional();
  }

  Optional<Account> authenticate(String username, String password) {
    var credentials =
        jdbc.sql(ACTIVE_ACCOUNTS + "AND u.username = :username")
            .param("username", username)
            .query((row, index) -> new Credentials(account(row), row.getString("password_hash")))
            .optional();
    String hash = credentials.map(Credentials::hash).orElse(dummyHash);
    boolean matches =
        password.getBytes(StandardCharsets.UTF_8).length <= 72 && passwords.matches(password, hash);
    return matches ? credentials.map(Credentials::account) : Optional.empty();
  }

  private static Account account(ResultSet row) throws SQLException {
    return new Account(
        row.getObject("id", UUID.class),
        row.getString("display_name"),
        Account.Role.valueOf(row.getString("role")),
        row.getObject("service_id", UUID.class));
  }

  private record Credentials(Account account, String hash) {}
}

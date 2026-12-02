package com.servicerequests.demo;

import javax.sql.DataSource;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Profile("demo")
public class DemoSeed {
  private final JdbcClient jdbc;
  private final DataSource database;

  DemoSeed(JdbcClient jdbc, DataSource database) {
    this.jdbc = jdbc;
    this.database = database;
  }

  @Transactional
  public boolean load() {
    boolean catalogInstalled = install("access-catalog-v1", "demo/access-catalog.sql");
    boolean assignmentInstalled = install("assignment-v1", "demo/assignment.sql");
    return catalogInstalled || assignmentInstalled;
  }

  private boolean install(String name, String resource) {
    int inserted =
        jdbc.sql(
                """
                INSERT INTO demo_seed_sets(name) VALUES (:name)
                ON CONFLICT DO NOTHING
                """)
            .param("name", name)
            .update();
    if (inserted == 0) {
      return false;
    }

    var data = new ResourceDatabasePopulator(new ClassPathResource(resource));
    data.setSqlScriptEncoding("UTF-8");
    data.execute(database);
    return true;
  }
}

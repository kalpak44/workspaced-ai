package io.github.kalpak44.workspacedai.api;

import jakarta.persistence.EntityManager;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.transaction.PlatformTransactionManager;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** The major the homelab server runs, so the tests see the same server behaviour. */
@TestConfiguration(proxyBeanMethods = false)
public class TestDatabase {

  @Bean
  JpaFixtures jpaFixtures(EntityManager entities, PlatformTransactionManager manager) {
    return new JpaFixtures(entities, manager);
  }

  @Bean
  @ServiceConnection
  PostgreSQLContainer postgres() {
    return new PostgreSQLContainer("postgres:18-alpine");
  }
}

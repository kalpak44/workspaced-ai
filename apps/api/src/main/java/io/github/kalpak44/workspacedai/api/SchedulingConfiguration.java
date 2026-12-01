package io.github.kalpak44.workspacedai.api;

import javax.sql.DataSource;
import net.javacrumbs.shedlock.core.LockProvider;
import net.javacrumbs.shedlock.provider.jdbctemplate.JdbcTemplateLockProvider;
import net.javacrumbs.shedlock.spring.annotation.EnableSchedulerLock;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Every API instance schedules the same jobs; a lock in the database lets one run each at a time.
 * Locks are timed by the database's clock, so instances whose clocks differ still agree on them.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@EnableSchedulerLock(defaultLockAtMostFor = "PT30M")
public class SchedulingConfiguration {

  @Bean(destroyMethod = "close")
  WorkspaceJobExecutor workspaceJobExecutor(
      @Value("${workspaced.tasks.parallelism:8}") int parallelism,
      @Value("${spring.datasource.hikari.maximum-pool-size:10}") int databasePoolSize) {
    return new WorkspaceJobExecutor(parallelism, databasePoolSize);
  }

  @Bean
  LockProvider lockProvider(DataSource dataSource) {
    return new JdbcTemplateLockProvider(
        JdbcTemplateLockProvider.Configuration.builder()
            .withJdbcTemplate(new JdbcTemplate(dataSource))
            .usingDbTime()
            .build());
  }
}

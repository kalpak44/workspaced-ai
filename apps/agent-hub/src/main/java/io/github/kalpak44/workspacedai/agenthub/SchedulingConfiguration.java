package io.github.kalpak44.workspacedai.agenthub;

import javax.sql.DataSource;
import net.javacrumbs.shedlock.core.LockProvider;
import net.javacrumbs.shedlock.provider.jdbc.JdbcLockProvider;
import net.javacrumbs.shedlock.spring.annotation.EnableSchedulerLock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** ShedLock alone uses the datasource directly; business persistence stays in JPA repositories. */
@Configuration(proxyBeanMethods = false)
@EnableSchedulerLock(defaultLockAtMostFor = "PT30M")
public class SchedulingConfiguration {
  @Bean
  LockProvider lockProvider(DataSource dataSource) {
    return new JdbcLockProvider(
        JdbcLockProvider.Configuration.builder(dataSource).usingDbTime().build());
  }
}

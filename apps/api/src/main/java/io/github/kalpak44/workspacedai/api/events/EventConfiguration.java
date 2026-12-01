package io.github.kalpak44.workspacedai.api.events;

import java.time.Clock;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(EventFeatures.class)
class EventConfiguration {
  @Bean
  Clock eventClock() {
    return Clock.systemUTC();
  }
}

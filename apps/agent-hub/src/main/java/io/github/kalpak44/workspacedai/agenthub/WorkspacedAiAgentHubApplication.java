package io.github.kalpak44.workspacedai.agenthub;

import java.security.Security;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

@EnableScheduling
@SpringBootApplication
@ConfigurationPropertiesScan
public class WorkspacedAiAgentHubApplication {

  public static void main(String[] args) {
    // Peers are found by DNS, and the JVM otherwise keeps an answer for 30 s, which would keep
    // asking a pod that has gone. Set before the first lookup, which reads it once.
    Security.setProperty("networkaddress.cache.ttl", "5");
    SpringApplication.run(WorkspacedAiAgentHubApplication.class, args);
  }
}

package io.github.kalpak44.workspacedai.api;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("workspaced.tasks")
public record TaskExecutionProperties(
    @DefaultValue("8") int parallelism, @DefaultValue("10") int databasePoolSize) {}

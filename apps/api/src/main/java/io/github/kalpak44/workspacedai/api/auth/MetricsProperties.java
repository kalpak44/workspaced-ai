package io.github.kalpak44.workspacedai.api.auth;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("workspaced.metrics")
public record MetricsProperties(@DefaultValue("") String scrapeHost) {}

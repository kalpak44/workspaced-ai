package io.github.kalpak44.workspacedai.agenthub.control;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("workspaced.agent-hub.control")
public record ControlProperties(@DefaultValue("local") String pod) {}

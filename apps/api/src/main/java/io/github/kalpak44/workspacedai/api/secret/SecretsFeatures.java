package io.github.kalpak44.workspacedai.api.secret;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("workspaced.features")
public record SecretsFeatures(@DefaultValue("false") boolean secretsV1) {}

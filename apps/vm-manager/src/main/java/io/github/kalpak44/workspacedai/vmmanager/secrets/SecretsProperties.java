package io.github.kalpak44.workspacedai.vmmanager.secrets;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("workspaced.secrets")
public record SecretsProperties(@DefaultValue("false") boolean migrate) {}

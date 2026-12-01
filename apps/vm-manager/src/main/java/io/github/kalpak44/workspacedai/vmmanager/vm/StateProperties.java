package io.github.kalpak44.workspacedai.vmmanager.vm;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("workspaced.features")
public record StateProperties(@DefaultValue("false") boolean stateV1) {}

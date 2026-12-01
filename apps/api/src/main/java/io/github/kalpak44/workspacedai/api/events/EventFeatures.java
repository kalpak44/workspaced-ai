package io.github.kalpak44.workspacedai.api.events;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("workspaced.features")
public record EventFeatures(
    @DefaultValue("false") boolean eventsV1, @DefaultValue("false") boolean harnessEventsV1) {}

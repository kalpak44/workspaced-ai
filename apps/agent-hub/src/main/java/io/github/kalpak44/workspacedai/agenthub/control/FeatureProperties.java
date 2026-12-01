package io.github.kalpak44.workspacedai.agenthub.control;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("workspaced.features")
public record FeatureProperties(
    @DefaultValue("false") boolean controlV1,
    @DefaultValue("false") boolean eventsV1,
    @DefaultValue("false") boolean tasksV1,
    @DefaultValue("false") boolean stateV1,
    @DefaultValue("false") boolean streamsV1,
    @DefaultValue("false") boolean harnessEventsV1,
    @DefaultValue("false") boolean secretsV1) {}

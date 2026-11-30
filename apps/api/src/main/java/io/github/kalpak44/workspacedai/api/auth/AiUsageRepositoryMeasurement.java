package io.github.kalpak44.workspacedai.api.auth;

import io.github.kalpak44.workspacedai.api.harness.UsageMessage;
import java.time.Instant;

record AiUsageRepositoryMeasurement(String model, Instant completed, UsageMessage.Tokens tokens) {}

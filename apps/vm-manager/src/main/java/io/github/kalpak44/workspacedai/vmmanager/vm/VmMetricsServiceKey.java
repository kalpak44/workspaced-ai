package io.github.kalpak44.workspacedai.vmmanager.vm;

import java.util.UUID;

record VmMetricsServiceKey(UUID vmId, MetricsRange range) {}

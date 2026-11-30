package io.github.kalpak44.workspacedai.vmmanager.vm;

import java.time.Instant;
import java.util.List;
import java.util.Map;

record VmMetricsServiceCached(
    List<Instant> timestamps, Map<String, List<Double>> series, Instant takenAt) {}

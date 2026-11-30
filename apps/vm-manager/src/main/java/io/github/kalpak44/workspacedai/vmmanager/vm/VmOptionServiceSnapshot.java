package io.github.kalpak44.workspacedai.vmmanager.vm;







import java.time.Instant;
import java.util.List;

record VmOptionServiceSnapshot(List<VmOption> options, Instant takenAt) {}

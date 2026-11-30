package io.github.kalpak44.workspacedai.vmmanager.vm;

import io.github.kalpak44.workspacedai.vmmanager.hetzner.HetznerClient;
import io.github.kalpak44.workspacedai.vmmanager.hetzner.ServerType;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

/**
 * A VM's metrics: CPU, disk and network from Hetzner, memory from the VM's own heartbeat. The
 * memory reading lives in memory only, because the next heartbeat replaces it within 30 seconds.
 */
@Service
public class VmMetricsService {

  /** Our series name for each of Hetzner's, in the order they are answered. */
  static final Map<String, String> SERIES = seriesMapping();

  // Two missed heartbeats; an older reading would show a VM that stopped reporting as healthy.
  static final Duration MEMORY_FRESH_FOR = Duration.ofSeconds(75);

  private final VmService vms;
  private final VmOptionService options;
  private final HetznerClient hetzner;
  private final VmReportRepository reports;
  private final Clock clock;
  private final Map<VmMetricsServiceKey, VmMetricsServiceCached> cache = new ConcurrentHashMap<>();

  public VmMetricsService(
      VmService vms,
      VmOptionService options,
      HetznerClient hetzner,
      VmReportRepository reports,
      Clock clock) {
    this.vms = vms;
    this.options = options;
    this.hetzner = hetzner;
    this.reports = reports;
    this.clock = clock;
  }

  static Map<String, String> seriesMapping() {
    var series = new LinkedHashMap<String, String>();
    series.put("cpu", "cpu");
    series.put("disk.0.bandwidth.read", "diskReadBytes");
    series.put("disk.0.bandwidth.write", "diskWriteBytes");
    series.put("disk.0.iops.read", "diskReadIops");
    series.put("disk.0.iops.write", "diskWriteIops");
    series.put("network.0.bandwidth.in", "networkInBytes");
    series.put("network.0.bandwidth.out", "networkOutBytes");
    series.put("network.0.pps.in", "networkInPackets");
    series.put("network.0.pps.out", "networkOutPackets");
    return Collections.unmodifiableMap(series);
  }

  /** Keeps the VM's latest memory reading, replacing the one before it. */
  public void report(UUID vmId, long totalBytes, long availableBytes) {
    reports.saveMemory(vmId, new VmMemory(totalBytes, availableBytes, clock.instant()));
  }

  /**
   * CPU is a percentage of all the VM's cores, where Hetzner counts 100 per core.
   *
   * @throws VmNotFoundException when there is no such VM
   */
  public VmMetrics metrics(UUID vmId, MetricsRange range) {
    var vm = vms.get(vmId);
    var type = serverType(vm.serverType());
    var now = clock.instant();
    var key = new VmMetricsServiceKey(vmId, range);
    var cached = cache.get(key);
    if (cached == null || !now.isBefore(cached.takenAt().plus(range.cacheFor()))) {
      var raw = hetzner.metrics(vm.serverId(), now.minus(range.span()), now, range.step());
      cached =
          new VmMetricsServiceCached(
              raw.timestamps(),
              translate(raw.series(), raw.timestamps().size(), type.cores()),
              now);
      cache.put(key, cached);
    }
    var reading =
        reports
            .memory(vmId)
            .filter(memory -> now.isBefore(memory.reportedAt().plus(MEMORY_FRESH_FOR)))
            .orElse(null);
    return new VmMetrics(
        type.cores(), type.memoryGb(), cached.timestamps(), cached.series(), reading);
  }

  /** Every instance caches; its memory reading goes with the VM's row. */
  @EventListener
  void forget(VmEventReceived received) {
    if (received.event() instanceof VmEvent.Deleted(var id)) {
      cache.keySet().removeIf(key -> key.vmId().equals(id));
    }
  }

  // A type no longer offered is still the size of the VMs created as it, so Hetzner is asked.
  private VmMetricsServiceSize serverType(String name) {
    return options.list().stream()
        .filter(option -> option.serverType().equals(name))
        .findFirst()
        .map(option -> new VmMetricsServiceSize(option.cores(), option.memoryGb()))
        .or(
            () ->
                hetzner.serverTypes().stream()
                    .filter(type -> type.name().equals(name))
                    .findFirst()
                    .map(VmMetricsService::size))
        .orElseThrow(() -> new IllegalStateException("Hetzner has no server type " + name));
  }

  static VmMetricsServiceSize size(ServerType type) {
    return new VmMetricsServiceSize(type.cores(), type.memoryGb());
  }

  // A series Hetzner left out is answered as all gaps, so every chart has the same timestamps.
  static Map<String, List<Double>> translate(
      Map<String, List<Double>> raw, int samples, int cores) {
    var translated = new LinkedHashMap<String, List<Double>>();
    SERIES.forEach(
        (hetznerName, name) -> {
          var values = raw.get(hetznerName);
          var out = new ArrayList<Double>(samples);
          for (var i = 0; i < samples; i++) {
            var value = values == null || i >= values.size() ? null : values.get(i);
            out.add(value != null && name.equals("cpu") ? Double.valueOf(value / cores) : value);
          }
          translated.put(name, Collections.unmodifiableList(out));
        });
    return Collections.unmodifiableMap(translated);
  }
}

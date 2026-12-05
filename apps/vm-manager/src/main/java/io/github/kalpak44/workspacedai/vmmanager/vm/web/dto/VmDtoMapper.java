package io.github.kalpak44.workspacedai.vmmanager.vm.web.dto;

import io.github.kalpak44.workspacedai.vmmanager.vm.Vm;
import io.github.kalpak44.workspacedai.vmmanager.vm.VmDnsService;
import io.github.kalpak44.workspacedai.vmmanager.vm.VmMetrics;
import io.github.kalpak44.workspacedai.vmmanager.vm.VmOption;
import io.github.kalpak44.workspacedai.vmmanager.vm.VmStatus;
import org.springframework.stereotype.Component;

/** The one place the domain model turns into what the API answers. */
@Component
public class VmDtoMapper {

  private final VmDnsService dns;

  public VmDtoMapper(VmDnsService dns) {
    this.dns = dns;
  }

  public VmDto toDto(Vm vm) {
    return new VmDto(
        vm.id(),
        vm.workspaceId(),
        vm.userId(),
        vm.provider().id(),
        vm.serverType(),
        vm.serverId(),
        vm.status().name(),
        vm.ipv4(),
        vm.ipv6(),
        dns.hostname(vm.id()).orElse(null),
        vm.createdAt(),
        vm.lastSeenAt(),
        startupStep(vm));
  }

  // A step left from a start that has since finished would read as a start still going on.
  private static String startupStep(Vm vm) {
    var starting = vm.status() == VmStatus.PROVISIONING || vm.status() == VmStatus.RESTARTING;
    return starting && vm.startupStep() != null ? vm.startupStep().name() : null;
  }

  public VmMetricsDto toDto(VmMetrics metrics) {
    var memory = metrics.memory();
    return new VmMetricsDto(
        metrics.cores(),
        metrics.memoryGb(),
        metrics.timestamps(),
        metrics.series(),
        memory == null
            ? null
            : new VmMemoryDto(memory.totalBytes(), memory.availableBytes(), memory.reportedAt()));
  }

  public VmOptionDto toDto(VmOption option) {
    return new VmOptionDto(
        option.provider().id(),
        option.serverType(),
        option.isDefault(),
        option.cores(),
        option.memoryGb(),
        option.diskGb(),
        option.cpuType(),
        option.architecture(),
        option.location(),
        option.monthlyNet(),
        option.monthlyGross(),
        option.recommended(),
        option.available(),
        option.costs().stream()
            .map(cost -> new VmCostDto(cost.item(), cost.monthlyNet(), cost.monthlyGross()))
            .toList());
  }
}

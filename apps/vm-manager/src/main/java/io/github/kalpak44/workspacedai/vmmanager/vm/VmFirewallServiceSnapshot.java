package io.github.kalpak44.workspacedai.vmmanager.vm;

import io.github.kalpak44.workspacedai.vmmanager.hetzner.FirewallRule;
import java.util.List;

public record VmFirewallServiceSnapshot(List<FirewallRule> rules, String applicationStatus) {}

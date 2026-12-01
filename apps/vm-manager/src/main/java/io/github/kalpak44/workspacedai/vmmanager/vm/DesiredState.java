package io.github.kalpak44.workspacedai.vmmanager.vm;

import java.util.List;
import java.util.Map;

/** A complete nonsecret snapshot; its revision belongs only to desired state. */
public record DesiredState(long revision, Harness harness, Firewall firewall, Tasks tasks) {
  public record Harness(String image, Map<String, String> environment, long restartGeneration) {
    public Harness {
      environment = Map.copyOf(environment);
    }
  }

  public record Firewall(List<Rule> rules) {
    public Firewall {
      rules = List.copyOf(rules);
    }
  }

  public record Rule(String protocol, String port, List<String> sourceIps) {
    public Rule {
      sourceIps = List.copyOf(sourceIps);
    }
  }

  public record Tasks(boolean enabled) {}
}

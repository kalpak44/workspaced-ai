package io.github.kalpak44.workspacedai.vmmanager.vm;

import java.util.Optional;

/**
 * How far a VM that is not ready yet has got. The manager sets the first ones itself; the VM's
 * supervisor reports the rest as it brings its harness up.
 */
public enum VmStartupStep {
  /** Its server is requested or powered on, and its supervisor has not reported yet. */
  BOOTING,
  /** A restart is requested, and its supervisor has not picked it up yet. */
  RESTARTING,
  /** Its supervisor is enrolled and fetches what to run. */
  SUPERVISOR_CHECK,
  /** Its supervisor installs a newer approved release of itself. */
  SUPERVISOR_UPDATE,
  /** The harness image is being pulled. */
  HARNESS_INSTALL,
  /** The harness container starts, and is waited on until it answers. */
  HARNESS_PREPARE,
  /** The harness answers, and its AI connector profile is being checked. */
  PROFILE_CHECK;

  /** Empty for a name this version does not know, so a newer supervisor is never refused. */
  public static Optional<VmStartupStep> parse(String name) {
    for (var step : values()) {
      if (step.name().equals(name)) {
        return Optional.of(step);
      }
    }
    return Optional.empty();
  }
}

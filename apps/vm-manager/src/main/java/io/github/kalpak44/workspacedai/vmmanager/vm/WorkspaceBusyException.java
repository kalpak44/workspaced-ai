package io.github.kalpak44.workspacedai.vmmanager.vm;

/** Another create for the same workspace held its lock for longer than a create may wait. */
public class WorkspaceBusyException extends RuntimeException {

  public WorkspaceBusyException() {
    super("another create for this workspace is still running; try again shortly");
  }
}

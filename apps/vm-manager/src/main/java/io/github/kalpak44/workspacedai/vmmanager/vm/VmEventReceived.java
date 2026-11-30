package io.github.kalpak44.workspacedai.vmmanager.vm;

/**
 * A {@link VmEvent} as {@link VmEventChannel} delivers it to every instance, whichever one made the
 * change. What acts on another instance's changes listens for this, not for the event itself.
 */
public record VmEventReceived(VmEvent event) {}

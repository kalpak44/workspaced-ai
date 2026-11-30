package io.github.kalpak44.workspacedai.vmmanager.vm;

/** {@link VmEventChannel} lost its connection, so events sent meanwhile never reach this one. */
public record VmEventsMissed() {}

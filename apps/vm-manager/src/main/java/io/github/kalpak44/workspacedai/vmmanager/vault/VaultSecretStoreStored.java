package io.github.kalpak44.workspacedai.vmmanager.vault;

import java.util.Map;

record VaultSecretStoreStored(Map<String, String> data, int version) {

  // Names only, so a stray log line cannot carry a value.
  @Override
  public String toString() {
    return "Stored[names=" + data.keySet() + ", version=" + version + "]";
  }
}

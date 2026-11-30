package io.github.kalpak44.workspacedai.api.auth;

import java.util.*;

record ProviderBindingsDispatch(UUID workspace, long revision, String provider, String sealedKey) {

  @Override
  public String toString() {
    return "ProviderDispatch[workspace="
        + workspace
        + ", revision="
        + revision
        + ", provider="
        + provider
        + "]";
  }
}

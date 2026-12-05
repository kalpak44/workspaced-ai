package io.github.kalpak44.workspacedai.api.events;

import io.github.kalpak44.workspacedai.api.auth.ProviderBindings;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** Notifications trigger trusted reads; event payloads never activate providers. */
@Component
class HarnessEvents {
  private final ProviderBindings bindings;

  HarnessEvents(ProviderBindings bindings) {
    this.bindings = bindings;
  }

  void profile(UUID workspace) {
    bindings.reconcile(workspace);
  }
}

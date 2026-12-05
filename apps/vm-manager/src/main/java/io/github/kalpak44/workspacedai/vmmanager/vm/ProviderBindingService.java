package io.github.kalpak44.workspacedai.vmmanager.vm;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** One Vault CAS write binds the desired profile, credential and monotonic restart revision. */
@Service
public class ProviderBindingService {
  static final String DEEPSEEK = "deepseek";
  static final String REVISION = "revision";
  static final String READY = "ready";
  static final String RESTARTED_BY = "restartedBy";
  static final String OPENROUTER = "openrouter";
  static final String PROVIDER_VALUE = "provider";

  private final SecretStore store;
  private final VmRepository vms;

  public ProviderBindingService(SecretStore store, VmRepository vms) {
    this.store = store;
    this.vms = vms;
  }

  private void requireVm(UUID id) {
    if (vms.findById(id).isEmpty()) throw new VmNotFoundException(id);
  }

  public ProviderBindingServiceReceipt receipt(UUID id) {
    requireVm(id);
    var data = store.read(id, SecretStore.Entry.PROVIDER);
    return new ProviderBindingServiceReceipt(number(data.get(REVISION)), number(data.get(READY)));
  }

  private Long number(String value) {
    return value == null ? null : Long.valueOf(value);
  }

  public void request(UUID id, long revision, String provider, String key) {
    requireVm(id);
    if (revision < 1
        || !Set.of(OPENROUTER, "openai", "openai-chatgpt", DEEPSEEK).contains(provider)
        || key == null
        || key.isBlank())
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid provider binding");
    store.update(
        id,
        SecretStore.Entry.PROVIDER,
        current -> {
          var previous = number(current.get(REVISION));
          if (previous != null
              && (previous > revision
                  || (previous == revision
                      && (!provider.equals(current.get(PROVIDER_VALUE))
                          || !key.equals(current.get("key"))))))
            throw new ResponseStatusException(
                HttpStatus.CONFLICT, "Provider revision has been superseded");
          if (previous != null && previous == revision) return current;
          return Map.of(REVISION, Long.toString(revision), PROVIDER_VALUE, provider, "key", key);
        });
  }

  /**
   * Whether the binding at {@code revision} still needs its harness restarted. The API re-sends a
   * binding until it is ready, and restarting again on each copy would recreate a harness that is
   * still starting, so it would never become ready.
   */
  public boolean needsRestart(UUID id, long revision) {
    var data = store.read(id, SecretStore.Entry.PROVIDER);
    return Objects.equals(number(data.get(REVISION)), revision)
        && !Objects.equals(number(data.get(READY)), revision)
        && data.get(RESTARTED_BY) == null;
  }

  public boolean ready(UUID id, Long revision) {
    requireVm(id);
    var updated =
        store.update(
            id,
            SecretStore.Entry.PROVIDER,
            current -> {
              if (revision == null || !Objects.equals(number(current.get(REVISION)), revision))
                return current;
              var next = new HashMap<>(current);
              next.put(READY, Long.toString(revision));
              return next;
            });
    return revision != null
        && Objects.equals(number(updated.get(REVISION)), revision)
        && Objects.equals(number(updated.get(READY)), revision);
  }

  /** The desired state revision that restarts the harness with this binding revision. */
  public void restarted(UUID id, long revision, long desiredRevision) {
    store.update(
        id,
        SecretStore.Entry.PROVIDER,
        current -> {
          // A newer binding written meanwhile needs a restart of its own.
          if (!Objects.equals(number(current.get(REVISION)), revision)
              || Objects.equals(number(current.get(READY)), revision)) return current;
          var next = new HashMap<>(current);
          next.put(RESTARTED_BY, Long.toString(desiredRevision));
          return next;
        });
  }

  /** A VM on desired state applied {@code desiredRevision}, so its harness passed health checks. */
  public void applied(UUID id, long desiredRevision) {
    var data = store.read(id, SecretStore.Entry.PROVIDER);
    var restartedBy = number(data.get(RESTARTED_BY));
    if (restartedBy != null && desiredRevision >= restartedBy)
      ready(id, number(data.get(REVISION)));
  }

  public ProviderBindingServiceConfiguration configuration(UUID id, Map<String, String> original) {
    var data = store.read(id, SecretStore.Entry.PROVIDER);
    if (data.isEmpty()) return new ProviderBindingServiceConfiguration(original, null);
    var next = new HashMap<>(original);
    next.remove("OPENROUTER_API_KEY");
    next.remove("OPENAI_API_KEY");
    next.remove("OPENAI_BASE_URL");
    next.remove("DEEPSEEK_API_KEY");
    next.remove("DEEPSEEK_BASE_URL");
    var provider = data.get(PROVIDER_VALUE);
    if (!provider.equals(OPENROUTER)) next.remove("OPENROUTER_BASE_URL");
    next.put("WORKSPACED_AI_PROVIDER", provider);
    if (!provider.equals("openai-chatgpt"))
      next.put(
          switch (provider) {
            case "openai" -> "OPENAI_API_KEY";
            case DEEPSEEK -> "DEEPSEEK_API_KEY";
            default -> "OPENROUTER_API_KEY";
          },
          data.get("key"));
    if (provider.equals(OPENROUTER))
      next.putIfAbsent("OPENROUTER_BASE_URL", "https://openrouter.ai/api/v1");
    if (provider.equals(DEEPSEEK)) next.put("DEEPSEEK_BASE_URL", "https://api.deepseek.com");
    return new ProviderBindingServiceConfiguration(Map.copyOf(next), number(data.get(REVISION)));
  }
}

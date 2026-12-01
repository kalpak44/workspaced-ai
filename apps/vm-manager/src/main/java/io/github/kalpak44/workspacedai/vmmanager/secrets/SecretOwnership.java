package io.github.kalpak44.workspacedai.vmmanager.secrets;

import java.time.Clock;
import java.time.Duration;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
@Transactional
public class SecretOwnership {
  private final VmSecretStateRepository states;
  private final Clock clock;

  SecretOwnership(VmSecretStateRepository states, Clock clock) {
    this.states = states;
    this.clock = clock;
  }

  public void rememberCapability(UUID id) {
    states.rememberCapability(id);
  }

  @Transactional(readOnly = true)
  public Status status(UUID id) {
    return states
        .findById(id)
        .map(state -> new Status(true, state.isMigrated(), state.names()))
        .orElse(new Status(false, false, Set.of()));
  }

  public record Status(boolean known, boolean migrated, Set<String> names) {}

  @Transactional(readOnly = true)
  public boolean known(UUID id) {
    return states.existsById(id);
  }

  @Transactional(readOnly = true)
  public boolean migrated(UUID id) {
    return states.findById(id).map(VmSecretState::isMigrated).orElse(false);
  }

  @Transactional(readOnly = true)
  public Set<String> names(UUID id) {
    return states.findById(id).map(VmSecretState::names).orElse(Set.of());
  }

  public UUID acquire(UUID id) {
    var state = states.findLockedById(id).orElseThrow();
    if (state.leased(clock.instant()))
      throw new ResponseStatusException(
          HttpStatus.CONFLICT, "secret operation in progress; retry shortly");
    var token = UUID.randomUUID();
    // At most fifty ten-second writes plus a list and Vault cleanup fit within this lease.
    state.acquire(token, clock.instant().plus(Duration.ofMinutes(15)));
    return token;
  }

  public void release(UUID id, UUID token) {
    states.findLockedById(id).filter(s -> s.owned(token)).ifPresent(VmSecretState::release);
  }

  public void remember(UUID id, UUID token, String name) {
    owned(id, token).remember(name);
  }

  public void forget(UUID id, UUID token, String name) {
    owned(id, token).forget(name);
  }

  public void migrated(UUID id, UUID token, Set<String> names) {
    owned(id, token).migrated(names);
  }

  public void delete(UUID id) {
    states.deleteById(id);
  }

  private VmSecretState owned(UUID id, UUID token) {
    var state = states.findLockedById(id).orElseThrow();
    if (!state.owned(token) || !state.leased(clock.instant()))
      throw new ResponseStatusException(
          HttpStatus.CONFLICT, "secret operation lease expired; retry");
    return state;
  }
}
